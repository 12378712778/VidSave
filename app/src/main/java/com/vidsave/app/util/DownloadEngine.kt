package com.vidsave.app.util

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import android.webkit.CookieManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 单任务下载流水线：直连快通道 → yt-dlp 主通道 → 嗅探兜底。
 *
 * 从原 `DownloadService.runOne` 整体搬出，Service 只保留生命周期与调度，
 * 方便单测和后续替换执行层。
 */
class DownloadEngine(
    private val context: Context,
    private val queue: DownloadQueue,
    private val runner: YtDlpRunner,
    private val host: Host
) {

    interface Host {
        fun log(text: String)
        fun progress(url: String, percent: Float, eta: Long, detail: String)
        fun done(fileName: String, galleryUri: String?, sizeBytes: Long, mime: String, vaulted: Boolean)
        fun failed(message: String)
        fun queued(remaining: Int)
        fun updateNotification(progress: Float, hint: String?, detail: String)
        fun launchWorkers()
        fun activeWorkers(): Int
    }

    private val webViewMutex = Mutex()
    private val staleWorkCleaned = AtomicBoolean(false)
    private val deliveredTaskIds = ConcurrentHashMap.newKeySet<Int>()

    fun isDelivered(taskId: Int): Boolean = deliveredTaskIds.contains(taskId)

    fun consumeDelivered(taskId: Int): Boolean = deliveredTaskIds.remove(taskId)
    private val isDebuggable: Boolean by lazy {
        runCatching {
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "VidSave"
        private const val STALE_WORK_TTL_MS = 48L * 60L * 60L * 1000L
        private const val MIN_VALID_VIDEO_BYTES = 16L * 1024L
        private const val MIN_VALID_VIDEO_SECONDS = 0.5
        private val DL_LINE_RE = Regex("""^\[download]\s*(.+)""")
        private val SANITIZE_RE = Regex("""[\\/:*?"<>|\n\r\t]""")
        private val ERR_CODE_RE = Regex("\\berr_[a-z0-9_]{3,}\\b")

        private data class PausedCleanupMeta(
            val outDir: File?,
            val hlsBase: String?,
            val hlsSourceKey: String?,
            val hlsCacheDirName: String? = null
        )

        private val pausedCleanupMeta = ConcurrentHashMap<Int, PausedCleanupMeta>()

        fun procIdOf(taskId: Int): String = "vidsave_task_$taskId"

        internal fun stableWorkHash(url: String, directUrl: String? = null): String {
            val key = if (directUrl.isNullOrBlank()) {
                LinkParser.dedupKey(url)
            } else {
                "${LinkParser.dedupKey(url)}|${LinkParser.dedupKey(directUrl)}"
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(16)
            for (i in 0 until 8) {
                sb.append("%02x".format(digest[i].toInt() and 0xFF))
            }
            return sb.toString()
        }

        internal fun stableWorkDirName(url: String, directUrl: String? = null): String =
            "work_${stableWorkHash(url, directUrl)}"

        private val INVALID_TITLE_PHRASES = arrayOf(
            "网页无法打开",
            "无法访问此网站",
            "找不到网页",
            "页面无法加载",
            "webpage not available",
            "this site can't be reached",
            "just a moment",
            "attention required",
            "checking your browser",
            "access denied",
            "403 forbidden",
            "404 not found",
            "500 internal server error",
            "502 bad gateway",
            "503 service",
            "504 gateway",
            "| cloudflare",
            "cloudflare challenge"
        )

        private val GENERIC_PATH_SEGMENTS = hashSetOf(
            "index", "watch", "video", "videos", "play", "embed", "player",
            "v", "view", "detail", "details", "movie", "clip", "media", "stream",
            "home", "default", "main", "page", "error"
        )

        /**
         * 统一过滤浏览器/Chromium 错误页、HTTP/拦截页与纯 URL 标题，
         * 避免「网页无法打开」等系统占位文案污染文件名、历史记录或私密空间标题。
         */
        internal fun isInvalidPageTitle(raw: String?): Boolean {
            if (raw.isNullOrBlank()) return true
            val normalized = raw
                .trim()
                .replace('’', '\'')
                .replace('‘', '\'')
                .lowercase(Locale.ROOT)
            if (normalized.isEmpty()) return true
            if (normalized == "cloudflare" ||
                normalized.startsWith("http://") ||
                normalized.startsWith("https://") ||
                normalized.startsWith("data:") ||
                normalized.startsWith("about:blank") ||
                ERR_CODE_RE.containsMatchIn(normalized)
            ) {
                return true
            }
            return INVALID_TITLE_PHRASES.any { normalized.contains(it) }
        }

        /** 从页面 URL 路径末段提取合法视频 ID（去除 query/fragment/扩展名并排除泛化段） */
        internal fun extractPathVideoId(pageUrl: String?): String? {
            if (pageUrl.isNullOrBlank()) return null
            val trimmedUrl = pageUrl.trim()
            val rawPath = runCatching { java.net.URI(trimmedUrl).path }.getOrNull() ?: run {
                val noQuery = trimmedUrl.substringBefore('#').substringBefore('?')
                val schemeIdx = noQuery.indexOf("://")
                if (schemeIdx >= 0) {
                    val slashIdx = noQuery.indexOf('/', schemeIdx + 3)
                    if (slashIdx < 0) "" else noQuery.substring(slashIdx)
                } else {
                    noQuery
                }
            }
            val path = rawPath.trimEnd('/')
            if (path.isEmpty()) return null
            val lastSeg = path.substringAfterLast('/').trim()
            if (lastSeg.isEmpty()) return null
            val dot = lastSeg.lastIndexOf('.')
            val stem = (if (dot >= 0) lastSeg.substring(0, dot) else lastSeg).trim()
            if (stem.length < 2) return null
            if (stem.lowercase(Locale.ROOT) in GENERIC_PATH_SEGMENTS) return null
            if (isInvalidPageTitle(stem)) return null
            return stem
        }

        /**
         * 统一清洗并回退视频标题：
         * 1. 合法原始标题
         * 2. 合法 fallbackHint（队列/历史原标题）
         * 3. LinkParser.extractVideoCode(pageUrl)
         * 4. pageUrl 路径末段合法视频 ID
         * 5. "video"
         */
        internal fun resolveCleanTitle(
            rawTitle: String?,
            pageUrl: String,
            fallbackHint: String? = null
        ): String {
            rawTitle?.trim()?.takeUnless { isInvalidPageTitle(it) }?.let { return it }
            fallbackHint?.trim()?.takeUnless { isInvalidPageTitle(it) }?.let { return it }
            LinkParser.extractVideoCode(pageUrl)?.trim()?.takeUnless { isInvalidPageTitle(it) }?.let { return it }
            extractPathVideoId(pageUrl)?.let { return it }
            return "video"
        }

        /** 统一收拢嗅探结果的标题清洗与安全回退 */
        internal fun enrichCleanTitle(
            found: WebViewExtractor.Found,
            pageUrl: String,
            fallbackHint: String? = null
        ): WebViewExtractor.Found {
            val resolved = resolveCleanTitle(found.title, pageUrl, fallbackHint)
            return if (found.title == resolved) found else found.copy(title = resolved)
        }
    }

    private fun debugLogUrl(label: String, url: String) {
        if (isDebuggable) {
            Log.d(TAG, "$label: ${FormatUtil.redactUrl(url)}")
        }
    }

    // ------------------------------------------------------------------ 入口

    suspend fun runTask(task: DownloadQueue.Task) = withContext(Dispatchers.IO) {
        deliveredTaskIds.remove(task.id)
        if (staleWorkCleaned.compareAndSet(false, true)) {
            runCatching { cleanStaleWorkDirs() }
        }
        val url = task.url
        val referer = task.referer
        val useCookies = task.useCookies

        // Telegram 频道链接：先把历史帖子列出来，带视频的逐条排进队列
        val tgChannel = TelegramChannel.channelOf(url)
        if (tgChannel != null) {
            try {
                if (expandTelegramChannel(task, url, tgChannel)) {
                    queue.markDone(task.id)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "tg expand failed", t)
                queue.markFailed(task.id, t.message ?: t.javaClass.simpleName)
                host.failed("Telegram 频道列不出来：${t.message ?: t.javaClass.simpleName}")
            }
            return@withContext
        }

        if (FastExtractors.isPrivateTelegramUrl(url)) {
            val msg = "Telegram 私有群组/频道链接（/c/ 或邀请链）无法通过网页端直连，请在 TG 客户端内保存后导入私密空间"
            host.log("⚡ $msg")
            HistoryStore.markStatus(
                context,
                url,
                HistoryStore.STATUS_FAILED,
                title = task.hint.orEmpty(),
                pageUrl = task.referer.orEmpty(),
                vaulted = Prefs.saveToVault(context)
            )
            queue.markFailed(task.id, msg)
            host.failed(msg)
            return@withContext
        }

        val started = System.currentTimeMillis()
        val procId = procIdOf(task.id)

        // 开关一开，yt-dlp 就直接往私密目录里写，中间不经过任何公开位置。
        // 这样不存在「搬进私密空间失败 → 退回相册」这件事。
        // 暂停后继续必须复用同一个 vaultId，否则 .part 前缀对不上，会从零重下。
        val vaultId = queue.entryOf(task.id)?.task?.vaultId ?: task.vaultId ?: if (Prefs.saveToVault(context)) {
            VaultStore.newId().also { queue.setVaultId(task.id, it) }
        } else {
            null
        }
        var outDir: File? = null
        val activeHlsBase = AtomicReference<String?>(null)
        val activeHlsSourceKey = AtomicReference<String?>(null)
        val activeHlsCacheDirName = AtomicReference<String?>(
            queue.entryOf(task.id)?.task?.hlsCacheDirName ?: task.hlsCacheDirName
        )
        val recordHlsCacheDir: (String) -> Unit = { dirName ->
            DownloadQueue.sanitizeHlsCacheDirName(dirName)?.let { clean ->
                activeHlsCacheDirName.set(clean)
                queue.setHlsCacheDirName(task.id, clean)
            }
        }
        val inPagePuller = AtomicBoolean(false)
        val inPagePullerCacheMode = AtomicBoolean(false)
        val lastHlsFailInfo = AtomicReference<HlsDownloader.FailInfo?>(null)
        var delivered = false

        try {
            host.log("目标：${task.hint ?: FormatUtil.redactUrl(url)}")
            HistoryStore.markStatus(
                context,
                url,
                HistoryStore.STATUS_DOWNLOADING,
                title = task.hint.orEmpty(),
                pageUrl = task.referer.orEmpty(),
                vaulted = vaultId != null
            )

            // 每个阶段都写日志 + 刷新通知，避免卡住时只剩一句「准备中…」
            fun stage(text: String) {
                val sec = (System.currentTimeMillis() - started) / 1000
                host.log("[$sec s] $text")
                host.updateNotification(-1f, text, "")
            }

            val dir = if (vaultId != null) {
                VaultStore.dir(context).also {
                    if (host.activeWorkers() <= 1) {
                        VaultStore.cleanPartials(context, activeVaultIds(vaultId))
                    }
                }
            } else {
                // 基于 LinkParser.dedupKey(url) 的稳定哈希目录，进程重启后仍可命中续传且并发不串扰
                File(workDir(), stableWorkDirName(url, task.directUrl)).apply { mkdirs() }
            }
            outDir = dir

            val stem = if (vaultId != null) "$vaultId.%(title).50s" else "%(title).70s"
            val before = dir.listFiles()?.map { it.name }?.toHashSet() ?: HashSet()

            if (vaultId != null) {
                host.log("直下私密空间（不进相册/下载目录）")
            }

            if (useCookies) {
                val summary = CookieStore.summary(context)
                if (summary == "未导入") {
                    host.log(
                        "⚠ 没带 cookies —— X 会把请求当访客，直接返回「没有视频」。" +
                            "先进「浏览器嗅探」打开 x.com 登录一次即可自动同步。"
                    )
                } else {
                    host.log("带上 cookies：$summary")
                }
            }

            val lastEmit = AtomicLong(0L)
            val lastError = AtomicReference<String?>(null)

            fun handleLine(progress: Float, eta: Long, line: String?) {
                if (line.isNullOrBlank()) return
                val clean = line.trim()
                val rawDetail = DL_LINE_RE.find(clean)?.groupValues?.getOrNull(1)?.trim() ?: ""
                val isErrLine = clean.contains("ERROR", ignoreCase = true) ||
                    rawDetail.startsWith("Got error:", ignoreCase = true)
                val detail = if (isErrLine) "" else rawDetail

                if (clean.contains("ERROR", ignoreCase = true)) lastError.set(clean)
                if (detail.isEmpty()) host.log(clean.take(180))

                if (progress >= 0f) {
                    val now = System.currentTimeMillis()
                    val prev = lastEmit.get()
                    if ((now - prev > 300 || progress >= 100f) && lastEmit.compareAndSet(prev, now)) {
                        queue.markProgress(task.id, progress, detail)
                        host.progress(url, progress, eta, detail)
                        host.updateNotification(progress, task.hint, detail)
                    }
                } else if (detail.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val prev = lastEmit.get()
                    if (now - prev > 800 && lastEmit.compareAndSet(prev, now)) {
                        host.progress(url, -1f, -1, detail)
                    }
                }
            }

            // X / Telegram / 单文件直链：先走纯 Kotlin 直连快通道（跳过 Python/yt-dlp 启动 + 4~6 路并发 Range）
            val hardFailReason = AtomicReference<String?>(null)
            var finalFile: File? = fastNativeDownload(
                task = task,
                outDir = dir,
                vaultId = vaultId,
                before = before,
                procId = procId,
                activeHlsBase = activeHlsBase,
                onHlsCacheDir = recordHlsCacheDir,
                onHardFail = { reason -> hardFailReason.compareAndSet(null, reason) },
                stage = { t -> stage(t) }
            ) { p, eta, line ->
                handleLine(p, eta, line)
            }

            if (finalFile == null && hardFailReason.get() == null) {
                val outcome = runner.downloadPrimary(
                    url = url,
                    outDir = dir,
                    stem = stem,
                    vaultId = vaultId,
                    before = before,
                    useCookies = useCookies,
                    referer = referer,
                    procId = procId,
                    parallelWorkers = host.activeWorkers(),
                    log = { host.log(it) },
                    stage = { stage(it) },
                    onLine = { p, eta, line -> handleLine(p, eta, line) },
                    keepVaultIds = activeVaultIds(vaultId)
                )
                if (outcome.lastError.isNotBlank()) lastError.compareAndSet(null, outcome.lastError)
                finalFile = outcome.file?.let { candidate ->
                    validateMedia(candidate) ?: run {
                        host.log("主通道产物未通过三道关校验，丢弃残片并尝试兜底")
                        runCatching { candidate.delete() }
                        lastError.compareAndSet(null, "主通道产物校验未通过")
                        null
                    }
                }
            }

            // 页面型站点：HTML 里没有现成直链，yt-dlp 的 generic 提取器只能报 Unsupported URL。
            // 兜底顺序：先扒页面源码找流地址（快），再起不可见 WebView 真跑一遍（慢但通用）。
            if (finalFile == null && hardFailReason.get() == null) {
                val sniffed = sniffFallback(
                    url = url,
                    outDir = dir,
                    vaultId = vaultId,
                    before = before,
                    procId = procId,
                    activeHlsBase = activeHlsBase,
                    onStage = { t -> stage(t) },
                    onLine = { p, eta, line -> handleLine(p, eta, line) },
                    fallbackToPagePuller = true,
                    fallbackHint = task.hint,
                    onHlsCacheDir = recordHlsCacheDir,
                    inPagePuller = inPagePuller,
                    inPagePullerCacheMode = inPagePullerCacheMode,
                    lastHlsFailInfo = lastHlsFailInfo
                )
                if (sniffed == null) {
                    stage("嗅探兜底未拿到文件，放弃这一条")
                }
                finalFile = sniffed
            }

            if (finalFile == null) {
                val hardFail = hardFailReason.get()?.trim().orEmpty()
                val raw = lastError.get().orEmpty().trim()
                val message = when {
                    hardFail.isNotBlank() -> hardFail
                    raw.isNotBlank() -> runner.friendlyError(raw, useCookies)
                    else -> "这一条没产出文件（可能被拦了）"
                }
                pausedCleanupMeta.remove(task.id)
                host.failed(message)
                HistoryStore.markStatus(
                    context,
                    url,
                    HistoryStore.STATUS_FAILED,
                    title = task.hint.orEmpty(),
                    pageUrl = task.referer.orEmpty(),
                    vaulted = vaultId != null
                )
                queue.markFailed(task.id, message)
                return@withContext
            }

            delivered = deliver(
                task = task,
                finalFile = finalFile,
                outDir = dir,
                vaultId = vaultId,
                started = started,
                activeHlsBase = activeHlsBase,
                activeHlsSourceKey = activeHlsSourceKey,
                activeHlsCacheDirName = activeHlsCacheDirName
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 若交付阶段已完成落盘入库/导出，绝不再按取消清理成品或覆写历史状态
            if (delivered || deliveredTaskIds.contains(task.id)) {
                queue.clearCancelled(task.id)
                return@withContext
            }
            // 暂停：保留 .part / .part.meta，继续时直接续传；取消：连残片一起清掉
            val resolvedHlsCacheDir = activeHlsCacheDirName.get()
                ?: queue.entryOf(task.id)?.task?.hlsCacheDirName
                ?: task.hlsCacheDirName
            if (queue.isCancelled(task.id)) {
                cleanupPartial(vaultId, outDir, activeHlsBase.get(), activeHlsSourceKey.get(), resolvedHlsCacheDir)
                pausedCleanupMeta.remove(task.id)
                HistoryStore.markStatus(
                    context,
                    url,
                    HistoryStore.STATUS_FAILED,
                    title = task.hint.orEmpty(),
                    pageUrl = task.referer.orEmpty(),
                    vaulted = vaultId != null
                )
                host.log("已取消，未完成的残片已清理")
            } else {
                if (inPagePuller.get() && !inPagePullerCacheMode.get()) {
                    pausedCleanupMeta.remove(task.id)
                    queue.updatePausedDetail(task.id, "已暂停（不支持断点，继续将重拉）", -1f)
                    host.log("已暂停（页内兜底暂不支持断点续传，点「继续」将重新拉取）")
                } else {
                    pausedCleanupMeta[task.id] = PausedCleanupMeta(
                        outDir = outDir,
                        hlsBase = activeHlsBase.get(),
                        hlsSourceKey = activeHlsSourceKey.get(),
                        hlsCacheDirName = resolvedHlsCacheDir
                    )
                    host.log("已暂停，断点已保留（点「继续」从上次位置接着下）")
                }
                host.updateNotification(-1f, "已暂停", "")
            }
            throw e
        } catch (e: Throwable) {
            if (delivered || deliveredTaskIds.contains(task.id)) {
                queue.clearCancelled(task.id)
                return@withContext
            }
            Log.e(TAG, "download failed", e)
            pausedCleanupMeta.remove(task.id)
            HistoryStore.markStatus(
                context,
                url,
                HistoryStore.STATUS_FAILED,
                title = task.hint.orEmpty(),
                pageUrl = task.referer.orEmpty(),
                vaulted = vaultId != null
            )
            val message = runner.friendlyError(e.message ?: e.javaClass.simpleName, useCookies)
            queue.markFailed(task.id, message)
            host.failed(message)
        }
    }

    /**
     * 原子交付阶段：
     * 在真正落盘入库/公开导出前校验取消与暂停状态；一旦加密入库或导出成功，
     * 在 NonCancellable 上下文内立刻标记已交付并清理取消 tombstone，防止并发取消误删 `$vaultId.vse` 或覆写公开历史。
     */
    private suspend fun deliver(
        task: DownloadQueue.Task,
        finalFile: File,
        outDir: File,
        vaultId: String?,
        started: Long,
        activeHlsBase: AtomicReference<String?>,
        activeHlsSourceKey: AtomicReference<String?>,
        activeHlsCacheDirName: AtomicReference<String?>
    ): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        val url = task.url
        val resolvedHlsCacheDir = activeHlsCacheDirName.get()
            ?: queue.entryOf(task.id)?.task?.hlsCacheDirName
            ?: task.hlsCacheDirName
        if (queue.isCancelled(task.id)) {
            runCatching { finalFile.delete() }
            cleanupPartial(vaultId, outDir, activeHlsBase.get(), activeHlsSourceKey.get(), resolvedHlsCacheDir)
            pausedCleanupMeta.remove(task.id)
            HistoryStore.markStatus(
                context,
                url,
                HistoryStore.STATUS_FAILED,
                title = task.hint.orEmpty(),
                pageUrl = task.referer.orEmpty(),
                vaulted = vaultId != null
            )
            host.log("任务已取消，已中止交付并清理残片")
            return@withContext false
        }
        if (queue.entryOf(task.id)?.state == DownloadQueue.State.PAUSED) {
            pausedCleanupMeta[task.id] = PausedCleanupMeta(
                outDir = outDir,
                hlsBase = activeHlsBase.get(),
                hlsSourceKey = activeHlsSourceKey.get(),
                hlsCacheDirName = resolvedHlsCacheDir
            )
            host.log("任务已暂停，已中止交付并保留断点文件")
            host.updateNotification(-1f, "已暂停", "")
            return@withContext false
        }

        var deliveredFile = finalFile
        val rawBaseName = if (vaultId != null) {
            finalFile.name.removePrefix("$vaultId.").ifBlank { finalFile.name }
        } else {
            finalFile.name
        }
        val rawExt = finalFile.extension.ifBlank { "mp4" }
        val rawStem = rawBaseName.substringBeforeLast('.', rawBaseName)
        if (isInvalidPageTitle(rawStem)) {
            val cleanStem = sanitizeName(resolveCleanTitle(null, url, task.hint))
            val cleanFileName = if (vaultId != null) "$vaultId.$cleanStem.$rawExt" else "$cleanStem.$rawExt"
            val renamed = File(finalFile.parentFile, cleanFileName)
            if (renamed != finalFile && finalFile.renameTo(renamed)) {
                deliveredFile = renamed
            }
        }

        val sizeBytes = deliveredFile.length()
        val outMime = MediaExport.mimeOf(deliveredFile)
        var outUri: android.net.Uri? = null
        var vaulted = false
        val candidateShownName = if (vaultId != null) {
            deliveredFile.name.removePrefix("$vaultId.").ifBlank { deliveredFile.name }
        } else {
            deliveredFile.name
        }
        val candidateStem = candidateShownName.substringBeforeLast('.', candidateShownName)
        var shownName = if (isInvalidPageTitle(candidateStem)) {
            "${sanitizeName(resolveCleanTitle(null, url, task.hint))}.$rawExt"
        } else {
            candidateShownName
        }

        if (vaultId != null) {
            // 文件本来就躺在私密目录里，这里只登记元数据，一个字节都不用搬
            val item = VaultStore.register(context, vaultId, deliveredFile, shownName)
            vaulted = true
            deliveredTaskIds.add(task.id)
            queue.markDone(task.id)
            queue.clearCancelled(task.id)
            pausedCleanupMeta.remove(task.id)
            HistoryStore.markStatus(
                context,
                url,
                HistoryStore.STATUS_DONE,
                fileName = "",
                sizeBytes = sizeBytes,
                title = task.hint.orEmpty(),
                pageUrl = task.referer.orEmpty(),
                vaulted = true
            )

            host.log("已存入私密空间（${item.sizeText()}）")
            host.log("这里看不到：去左下角「🔒 私密」")
        } else {
            outUri = MediaExport.toDownloads(context, deliveredFile)
            if (outUri != null) {
                deliveredTaskIds.add(task.id)
                queue.markDone(task.id)
                queue.clearCancelled(task.id)
                pausedCleanupMeta.remove(task.id)
                HistoryStore.markStatus(
                    context,
                    url,
                    HistoryStore.STATUS_DONE,
                    fileName = shownName,
                    sizeBytes = sizeBytes,
                    title = task.hint.orEmpty(),
                    pageUrl = task.referer.orEmpty(),
                    vaulted = false
                )
                host.log("已存到 下载/VidSave")
            } else {
                val failMsg = "导出到 下载/VidSave 失败，成品文件已保留，请重试"
                host.log("落到下载目录失败，已保留成品文件：${deliveredFile.absolutePath}")
                pausedCleanupMeta.remove(task.id)
                HistoryStore.markStatus(context, url, HistoryStore.STATUS_FAILED)
                queue.markFailed(task.id, failMsg)
                host.failed(failMsg)
                return@withContext false
            }
        }

        host.done(
            fileName = shownName,
            galleryUri = outUri?.toString(),
            sizeBytes = sizeBytes,
            mime = outMime,
            vaulted = vaulted
        )
        host.log("耗时 ${(System.currentTimeMillis() - started) / 1000} 秒")

        // 私密模式下文件就是数据本体，不能删；公开模式才是搬运完清理中转文件与任务临时目录
        if (!vaulted) {
            runCatching { deliveredFile.delete() }
            if (vaultId == null) runCatching { outDir.deleteRecursively() }
        }
        true
    }

    /** 收集队列中仍处于 RUNNING / QUEUED / PAUSED / FAILED 状态的 vaultId，避免误删待重试断点残片 */
    private fun activeVaultIds(currentVaultId: String? = null): Set<String> {
        val ids = HashSet<String>()
        if (!currentVaultId.isNullOrBlank()) ids.add(currentVaultId)
        queue.snapshot().forEach { entry ->
            if (entry.state == DownloadQueue.State.RUNNING ||
                entry.state == DownloadQueue.State.QUEUED ||
                entry.state == DownloadQueue.State.PAUSED ||
                entry.state == DownloadQueue.State.FAILED
            ) {
                entry.task.vaultId?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
            }
        }
        return ids
    }

    /** 暂停态任务被直接取消时（无活跃协程），主动清理对应残片、工作目录与 HLS 缓存 */
    fun cleanupPausedCancelled(task: DownloadQueue.Task, markHistoryFailed: Boolean = true) {
        if (deliveredTaskIds.contains(task.id)) return
        val meta = pausedCleanupMeta.remove(task.id)
        val vaultId = task.vaultId
        val outDir = meta?.outDir ?: if (vaultId != null) {
            VaultStore.dir(context)
        } else {
            File(workDir(), stableWorkDirName(task.url, task.directUrl))
        }
        val hlsCacheDirName = meta?.hlsCacheDirName ?: task.hlsCacheDirName
        cleanupPartial(
            vaultId = vaultId,
            outDir = outDir,
            hlsBase = meta?.hlsBase,
            hlsSourceKey = meta?.hlsSourceKey,
            hlsCacheDirName = hlsCacheDirName
        )
        if (markHistoryFailed) {
            HistoryStore.markStatus(
                context,
                task.url,
                HistoryStore.STATUS_FAILED,
                title = task.hint.orEmpty(),
                pageUrl = task.referer.orEmpty(),
                vaulted = vaultId != null
            )
        }
    }

    /** 取消时清残片：先清理对应 HLS 分片缓存（含重启后按持久化的 hlsCacheDirName 精准清理），再私密目录按 `$vaultId.` 前缀清，公开目录直接删整个任务临时目录 */
    private fun cleanupPartial(
        vaultId: String?,
        outDir: File?,
        hlsBase: String? = null,
        hlsSourceKey: String? = null,
        hlsCacheDirName: String? = null
    ) {
        if (outDir != null && (!hlsBase.isNullOrBlank() || !hlsSourceKey.isNullOrBlank())) {
            HlsDownloader.clearCache(outDir, hlsBase.orEmpty(), hlsSourceKey)
        }
        val safeCacheName = DownloadQueue.sanitizeHlsCacheDirName(hlsCacheDirName)
        if (safeCacheName != null) {
            outDir?.let { dir ->
                HlsDownloader.clearCacheByDirName(dir, safeCacheName)
            }
            if (vaultId != null) {
                val vaultDir = VaultStore.dir(context)
                if (outDir == null || vaultDir.absolutePath != outDir.absolutePath) {
                    HlsDownloader.clearCacheByDirName(vaultDir, safeCacheName)
                }
            }
        }
        if (vaultId != null) {
            VaultStore.dir(context).listFiles()
                ?.filter { it.name.startsWith("$vaultId.") }
                ?.forEach { runCatching { it.deleteRecursively() } }
        } else {
            outDir?.let { runCatching { it.deleteRecursively() } }
        }
    }

    // ------------------------------------------------------------------ X / TG / 直链快通道

    /**
     * X / Telegram / 直链 MP4 原生快通道：
     * 跳过 Python yt-dlp 启动，直接用纯 Kotlin 提取最高码率 MP4 + 4~6 路 Range 并发下载。
     * 任何无法直连的情况（受限内容需登录、多视频、超大文件未内嵌等）返回 null，无缝回落到 yt-dlp。
     */
    private suspend fun fastNativeDownload(
        task: DownloadQueue.Task,
        outDir: File,
        vaultId: String?,
        before: Set<String>,
        procId: String,
        activeHlsBase: AtomicReference<String?>,
        onHlsCacheDir: ((String) -> Unit)? = null,
        onHardFail: ((String) -> Unit)? = null,
        stage: (String) -> Unit,
        onLine: (Float, Long, String?) -> Unit
    ): File? {
        val url = task.url
        var cookieHeader: String? = null
        val resolved: FastExtractors.FastMedia = when {
            !task.directUrl.isNullOrBlank() -> {
                stage("TG 频道直连快通道")
                FastExtractors.FastMedia(
                    mediaUrl = task.directUrl,
                    title = (task.hint ?: "tg_video").replace('/', '_'),
                    referer = url
                )
            }
            FastExtractors.isDirectSingleMedia(url) -> {
                stage("单文件直连快通道")
                FastExtractors.FastMedia(
                    mediaUrl = url,
                    title = task.hint ?: url.substringAfterLast('/').substringBefore('?').substringBeforeLast('.').ifBlank { "video" },
                    referer = task.referer ?: url
                )
            }
            FastExtractors.parseTelegramPost(url) != null -> {
                stage("TG 直连快通道解析")
                when (val res = FastExtractors.extractTelegramPostDetailedCancellable(url)) {
                    is FastExtractors.TelegramExtractResult.Hit -> res.media
                    is FastExtractors.TelegramExtractResult.Blocked -> {
                        stage("⚡ ${res.reason}")
                        onHardFail?.invoke(res.reason)
                        null
                    }
                    FastExtractors.TelegramExtractResult.Miss -> null
                }
            }
            FastExtractors.parseXStatusId(url) != null -> {
                stage("X 直连快通道解析")
                val xAuth = if (task.useCookies) CookieStore.readXAuth(context) else null
                cookieHeader = xAuth?.cookieHeader?.takeIf { it.isNotBlank() }
                val all = FastExtractors.extractXPostAllCancellable(
                    url,
                    xAuth = xAuth,
                    graphqlQueryId = Prefs.xGraphqlQueryId(context)
                )
                if (all.size > 1) {
                    val existingActive = queue.activeUrls(includePaused = true)
                    var addedCount = 0
                    all.drop(1).forEach { extra ->
                        if (extra.mediaUrl !in existingActive) {
                            queue.enqueue(
                                url = url,
                                referer = extra.referer,
                                useCookies = task.useCookies,
                                hint = extra.title,
                                directUrl = extra.mediaUrl
                            )
                            addedCount++
                        }
                    }
                    if (addedCount > 0) {
                        host.queued(queue.queuedCount())
                        host.log("检测到多视频推文（共 ${all.size} 个），其余 $addedCount 个已加入并发队列")
                        host.launchWorkers()
                    }
                }
                all.firstOrNull()
            }
            else -> null
        } ?: return null

        // 同源 Cookie 隔离：仅当媒体直链与原页面同主机且同端口时才复用原页面 Cookie / X 登录态，
        // 发往 video.twimg.com 等跨域 CDN 时绝不附加 x.com 的 auth_token / ct0（多视频推文第 1..N 条一致）
        val sameOriginAsPage = NetClient.isSameHostAndPort(url, resolved.mediaUrl)
        val taskCookie = if (task.useCookies) {
            val sameOriginXAuth = if (sameOriginAsPage) {
                cookieHeader ?: if (FastExtractors.parseXStatusId(url) != null) {
                    CookieStore.readXAuth(context)?.cookieHeader?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            } else {
                null
            }
            sameOriginXAuth
                ?: runCatching { CookieManager.getInstance().getCookie(resolved.mediaUrl) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                ?: if (sameOriginAsPage) {
                    runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
        } else {
            null
        }

        val safeTitle = sanitizeName(resolveCleanTitle(resolved.title, url, task.hint)).ifBlank { "video" }
        val base = if (vaultId != null) "$vaultId.$safeTitle" else safeTitle
        val found = WebViewExtractor.Found(
            url = resolved.mediaUrl,
            referer = resolved.referer,
            cookie = taskCookie,
            title = safeTitle
        )
        activeHlsBase.set(base)
        debugLogUrl("fastNativeDownload hit", resolved.mediaUrl)
        host.log("直连快通道命中，开始并发下载…")
        var redirectedToHls = false
        val file = httpFetch(found, outDir, base, before, procId, onLine, vaultId, onHlsCacheDir = onHlsCacheDir) {
            redirectedToHls = true
        } ?: return null
        val checked = validateMedia(file, allowShortClip = !redirectedToHls)
        if (checked != null) return checked
        host.log("直连快通道未通过三道关校验，自动回落 yt-dlp…")
        return null
    }

    private suspend fun expandTelegramChannel(
        task: DownloadQueue.Task,
        originalUrl: String,
        channel: String
    ): Boolean {
        host.log("Telegram 频道：$channel，开始列历史帖子…")
        host.log("只支持开着网页预览的公开频道；私密频道 / 群组列不出东西")
        host.updateNotification(-1f, "列 Telegram 频道历史…", "")

        val streamedVideos = AtomicInteger(0)
        val foundVideos = AtomicInteger(0)
        val skippedDuplicates = AtomicInteger(0)
        val seenUrls = HashSet<String>(queue.activeUrls(includePaused = true))
        val posts = TelegramChannel.collect(
            channel = channel,
            onPageVideos = { pageVideos ->
                foundVideos.addAndGet(pageVideos.size)
                seenUrls.addAll(queue.activeUrls(includePaused = true))
                val freshVideos = pageVideos.filter { v ->
                    val dupUrl = v.url in seenUrls
                    val dupDirect = !v.videoUrl.isNullOrBlank() && v.videoUrl in seenUrls
                    if (dupUrl || dupDirect) {
                        false
                    } else {
                        seenUrls.add(v.url)
                        if (!v.videoUrl.isNullOrBlank()) seenUrls.add(v.videoUrl)
                        true
                    }
                }
                skippedDuplicates.addAndGet(pageVideos.size - freshVideos.size)
                if (freshVideos.isNotEmpty()) {
                    queue.enqueueBatch(
                        freshVideos.map {
                            DownloadQueue.Task(
                                id = 0,
                                url = it.url,
                                hint = "TG $channel/${it.id}",
                                directUrl = it.videoUrl
                            )
                        }
                    )
                    val totalEnqueued = streamedVideos.addAndGet(freshVideos.size)
                    host.queued(queue.queuedCount())
                    if (totalEnqueued == freshVideos.size) {
                        host.log("首屏已入队 ${freshVideos.size} 条，边翻页边启用 ${queue.maxConcurrent} 路并发下载…")
                    }
                    host.launchWorkers()
                }
            }
        ) { host.log(it) }

        val privateMode = task.vaultId != null || Prefs.saveToVault(context)
        if (posts.isEmpty()) {
            val msg = "这个频道列不出帖子（私密频道、关了网页预览，或者没挂代理）"
            HistoryStore.markStatus(
                context,
                originalUrl,
                HistoryStore.STATUS_FAILED,
                title = task.hint.orEmpty(),
                pageUrl = task.referer.orEmpty(),
                vaulted = privateMode
            )
            queue.markFailed(task.id, msg)
            host.failed(msg)
            return false
        }

        val totalVideos = streamedVideos.get()
        val totalFound = foundVideos.get()
        val skipped = skippedDuplicates.get()
        val dupSuffix = if (skipped > 0) "（跳过 $skipped 条已在队列中的重复视频）" else ""
        host.log("翻页完成：共 ${posts.size} 条帖子，已流式入队 $totalVideos 条视频$dupSuffix")
        if (totalFound == 0) {
            val msg = "这个频道最近的帖子里没有视频"
            HistoryStore.markStatus(
                context,
                originalUrl,
                HistoryStore.STATUS_FAILED,
                title = task.hint.orEmpty(),
                pageUrl = task.referer.orEmpty(),
                vaulted = privateMode
            )
            queue.markFailed(task.id, msg)
            host.failed(msg)
            return false
        }

        HistoryStore.markStatus(
            context,
            originalUrl,
            HistoryStore.STATUS_DONE,
            title = task.hint.orEmpty(),
            pageUrl = task.referer.orEmpty(),
            vaulted = privateMode
        )
        host.launchWorkers()
        return true
    }

    // ------------------------------------------------------------------ 嗅探兜底

    /**
     * yt-dlp 没产出文件时的两级兜底。
     *
     * 1. [PageSniffer]：HTTP 拉 HTML，正则找 mp4/m3u8。SSR 站点（Next/Nuxt 系）经常
     *    把播放器配置直接写在 HTML 里，这一步几十毫秒就有结果。
     * 2. [WebViewExtractor]：页面真是纯 CSR、HTML 里啥都没有，才起一个不可见 WebView
     *    把 JS 跑起来，从网络请求里截地址。
     */
    private suspend fun sniffFallback(
        url: String,
        outDir: File,
        vaultId: String?,
        before: Set<String>,
        procId: String,
        activeHlsBase: AtomicReference<String?>,
        onStage: (String) -> Unit,
        onLine: (Float, Long, String?) -> Unit,
        hlsOnly: Boolean = false,
        fallbackToPagePuller: Boolean = false,
        fallbackHint: String? = null,
        onHlsCacheDir: ((String) -> Unit)? = null,
        inPagePuller: AtomicBoolean = AtomicBoolean(false),
        inPagePullerCacheMode: AtomicBoolean = AtomicBoolean(false),
        lastHlsFailInfo: AtomicReference<HlsDownloader.FailInfo?> = AtomicReference(null)
    ): File? {
        onStage("扒页面源码找流地址")
        host.log("页面里没有现成直链，先扒源码找流地址…")
        val page = try {
            PageSniffer.fetchCancellable(context, url, hlsOnly = hlsOnly)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "page sniff failed", t)
            null
        }

        val pageHit = page?.hit
        val hit = if (pageHit != null) {
            debugLogUrl("page sniff hit", pageHit.url)
            host.log("源码里找到（${page?.note ?: ""}）：${FormatUtil.redactUrl(pageHit.url).take(150)}")
            pageHit
        } else {
            host.log("源码没扒到（${page?.note ?: "抓不到页面"}），改用内置浏览器嗅…")
            onStage("内置浏览器嗅探中")

            val outcome = withTimeoutOrNull(90_000) {
                try {
                    webViewMutex.withLock { WebViewExtractor.extract(context, url, hlsOnly = hlsOnly) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "webview extract failed", t)
                    null
                }
            }

            val found = outcome?.found
            if (found == null) {
                host.log("内置浏览器也没拿到：${outcome?.message ?: "调用异常"}")
                outcome?.requests?.take(8)?.forEach { host.log("  · ${FormatUtil.redactUrl(it).take(150)}") }
                return null
            }

            debugLogUrl("webview fallback hit", found.url)
            host.log("嗅到媒体地址（${outcome?.message ?: ""}）：${FormatUtil.redactUrl(found.url).take(150)}")
            found
        }
        val cleanHit = enrichCleanTitle(hit, url, fallbackHint)
        val resolvedHlsPlaylist = AtomicReference<String?>(null)
        val got = downloadSniffed(
            cleanHit, outDir, vaultId, before, procId, activeHlsBase, onLine,
            onHlsCacheDir = onHlsCacheDir,
            onHlsFailInfo = { lastHlsFailInfo.set(it) },
            onResolvedHlsPlaylist = { resolvedHlsPlaylist.set(it) }
        )
        val hlsPlaylistUrl = resolvedHlsPlaylist.get()
        if (got != null || !fallbackToPagePuller || hlsPlaylistUrl == null) return got
        return pullInPageFallback(
            url, cleanHit, outDir, vaultId, activeHlsBase, onStage, onLine,
            inPagePuller = inPagePuller,
            inPagePullerCacheMode = inPagePullerCacheMode,
            lastHlsFailInfo = lastHlsFailInfo,
            playlistUrl = hlsPlaylistUrl
        )
    }

    /** 从已存在的 `.hls_cache_*` 构造 PagePuller 共享续传上下文；无有效断点时返回 null */
    private fun buildPagePullerResumeSpec(cacheDir: File?): PagePuller.ResumeCacheSpec? {
        if (cacheDir == null || !cacheDir.isDirectory) return null
        val meta = HlsDownloader.readManifestMeta(cacheDir) ?: return null
        if (meta.count <= 0) return null
        val existing = HlsDownloader.listCompletedSegIndices(cacheDir, meta.count)
        if (existing.isEmpty()) return null
        var existingBytes = 0L
        for (idx in existing) {
            val f = File(cacheDir, "%06d.seg".format(idx))
            if (f.isFile) existingBytes += f.length().coerceAtLeast(0L)
        }
        return PagePuller.ResumeCacheSpec(
            cacheDir = cacheDir,
            variant = meta.variant,
            count = meta.count,
            firstSeg = meta.firstSeg,
            lastSeg = meta.lastSeg,
            byteRange = meta.byteRange,
            existingIndices = existing,
            existingBytes = existingBytes
        )
    }

    /** 统一执行 PagePuller（普通单文件模式或共享 `.hls_cache_*` 续传模式）并完成封装与三道关校验 */
    private suspend fun runPagePullerAndFinalize(
        pageUrl: String,
        playlistUrls: List<String>,
        outDir: File,
        base: String,
        vaultId: String?,
        resumeCache: PagePuller.ResumeCacheSpec?,
        onLine: (Float, Long, String?) -> Unit,
        inPagePuller: AtomicBoolean,
        inPagePullerCacheMode: AtomicBoolean
    ): File? {
        val cacheResultRef = AtomicReference<PagePuller.CachePullResult?>(null)
        inPagePuller.set(true)
        inPagePullerCacheMode.set(resumeCache != null)
        val pulled = webViewMutex.withLock {
            PagePuller.pull(
                context = context,
                pageUrl = pageUrl,
                playlistUrls = playlistUrls,
                out = File(outDir, "$base.ts"),
                onLog = { host.log(it) },
                onProgress = { p, line -> onLine(p, -1L, line) },
                resumeCache = resumeCache,
                qualityPref = Prefs.qualityPref(context),
                onCacheFallbackReset = {
                    inPagePullerCacheMode.set(false)
                },
                onCacheComplete = { res ->
                    cacheResultRef.set(res)
                }
            )
        }
        inPagePuller.set(false)
        inPagePullerCacheMode.set(false)
        val cacheRes = cacheResultRef.get()
        if (cacheRes != null && !cacheRes.fallbackToSingleFile && pulled != null) {
            val finalized = HlsDownloader.finalizeCachedSegments(
                context = context,
                outDir = outDir,
                baseName = base,
                cacheDir = cacheRes.cacheDir,
                totalSegs = cacheRes.totalSegs,
                isFmp4 = cacheRes.isFmp4,
                hasInitMap = cacheRes.hasInitMap,
                onLog = { host.log(it) },
                onProgress = { p, line -> onLine(p, -1L, line) },
                faststart = (vaultId == null)
            )
            return validateMedia(finalized)
        }
        val remuxCtx = currentCoroutineContext()
        return validateMedia(
            runner.maybeRemuxTs(
                f = pulled,
                outDir = outDir,
                base = base,
                log = { host.log(it) },
                isCancelled = { !remuxCtx.isActive }
            )
        )
    }

    /** 外部 HlsDownloader 携带真实 Referer 仍拿不到首片或遇 401/403 鉴权拦截时，衔接 PagePuller 页内拉流/共享缓存续传 */
    private suspend fun pullInPageFallback(
        pageUrl: String,
        found: WebViewExtractor.Found,
        outDir: File,
        vaultId: String?,
        activeHlsBase: AtomicReference<String?>,
        onStage: (String) -> Unit,
        onLine: (Float, Long, String?) -> Unit,
        inPagePuller: AtomicBoolean = AtomicBoolean(false),
        inPagePullerCacheMode: AtomicBoolean = AtomicBoolean(false),
        lastHlsFailInfo: AtomicReference<HlsDownloader.FailInfo?> = AtomicReference(null),
        playlistUrl: String = found.url
    ): File? {
        val failInfo = lastHlsFailInfo.get()
        if (failInfo?.kind == HlsDownloader.FailKind.SECURITY_BLOCKED) {
            host.log("安全拦截已终止下载，跳过页内拉流兜底")
            return null
        }
        if (failInfo?.kind == HlsDownloader.FailKind.DISK_FULL) {
            host.log("磁盘空间不足已终止下载，跳过页内拉流兜底")
            return null
        }
        if (failInfo?.httpCode == 404 || failInfo?.httpCode == 410) {
            host.log("直连 HLS 返回 HTTP ${failInfo.httpCode}（资源已失效），跳过页内拉流兜底")
            return null
        }
        val rawTitle = resolveCleanTitle(found.title, pageUrl)
        val base = if (vaultId != null) "$vaultId.${sanitizeName(rawTitle)}" else sanitizeName(rawTitle)
        val effectiveBase = activeHlsBase.get()?.takeIf { it.isNotBlank() } ?: base
        val hasSaved = HlsDownloader.hasSavedProgress(outDir, effectiveBase, playlistUrl = playlistUrl) ||
            (effectiveBase != base && HlsDownloader.hasSavedProgress(outDir, base, playlistUrl = playlistUrl))
        val authCacheDir = if (hasSaved && failInfo?.kind == HlsDownloader.FailKind.AUTH_FORBIDDEN) {
            failInfo.cacheDir ?: HlsDownloader.cacheDirFor(
                outDir,
                effectiveBase,
                HlsDownloader.normalizeCacheKey(playlistUrl, effectiveBase)
            )
        } else {
            null
        }
        val resumeSpec = if (authCacheDir != null) buildPagePullerResumeSpec(authCacheDir) else null
        if (hasSaved && resumeSpec == null) {
            if (failInfo?.kind == HlsDownloader.FailKind.AUTH_FORBIDDEN) {
                val cleared = authCacheDir?.let { HlsDownloader.clearCacheByDirName(outDir, it.name) } ?: false
                if (!cleared) {
                    HlsDownloader.clearCache(outDir, effectiveBase)
                    if (effectiveBase != base) {
                        HlsDownloader.clearCache(outDir, base)
                        HlsDownloader.clearCache(outDir, base, HlsDownloader.normalizeCacheKey(playlistUrl, base))
                    }
                }
                host.log("直连 HLS 遭 ${failInfo.httpCode.takeIf { it > 0 } ?: 403} 拦截且无完整分片可续传，已清理残留临时缓存，转入页内单文件拉流…")
            } else {
                host.log("已保留直连 HLS 断点分片，跳过页内拉流（避免从 0 重下），网络恢复后重试可续传")
                return null
            }
        }
        activeHlsBase.set(base)
        if (resumeSpec != null) {
            onStage("页内共享缓存续传")
            host.log("直连 HLS 遭 ${failInfo?.httpCode ?: 403} 拦截，保留已下 ${resumeSpec.existingIndices.size}/${resumeSpec.count} 片，切换页内 PagePuller 共享缓存续传…")
        } else {
            onStage("页内浏览器拉流兜底")
            host.log("外部直连未拿到分片，切换页内 PagePuller 拉流…")
        }
        val pullTargetPage = found.referer?.takeIf { NetClient.isPublicHttpUrl(it) } ?: pageUrl
        return runPagePullerAndFinalize(
            pageUrl = pullTargetPage,
            playlistUrls = listOf(playlistUrl),
            outDir = outDir,
            base = base,
            vaultId = vaultId,
            resumeCache = resumeSpec,
            onLine = onLine,
            inPagePuller = inPagePuller,
            inPagePullerCacheMode = inPagePullerCacheMode
        )
    }

    /**
     * 拿到嗅探结果后真正把文件弄下来。
     *
     * m3u8 还是交给 yt-dlp（分片拼接它擅长），直链（mp4）自己用 HTTP 拉 ——
     * 很多 CDN 只认浏览器的 UA + Referer + Cookie，yt-dlp 的默认头容易被 403。
     */
    private suspend fun downloadSniffed(
        found: WebViewExtractor.Found,
        outDir: File,
        vaultId: String?,
        before: Set<String>,
        procId: String,
        activeHlsBase: AtomicReference<String?>,
        onLine: (Float, Long, String?) -> Unit,
        sourceKey: String? = null,
        onHlsCacheDir: ((String) -> Unit)? = null,
        onHlsFailInfo: ((HlsDownloader.FailInfo) -> Unit)? = null,
        onResolvedHlsPlaylist: ((String) -> Unit)? = null
    ): File? {
        val rawTitle = resolveCleanTitle(found.title, found.referer ?: found.url)
        val title = sanitizeName(rawTitle)
        val base = if (vaultId != null) "$vaultId.$title" else title
        activeHlsBase.set(base)

        // 明确是 HLS 播放列表路径时直接跳过冗余 peek，省去一次额外网络往返
        val lowerPath = found.url.substringBefore('?').lowercase()
        val obviousPlaylist = found.url.contains(".m3u8", true) ||
            found.url.contains("/api/hls/", true) ||
            (lowerPath.contains("/hls/") && (
                lowerPath.contains("index") || lowerPath.contains("master") || lowerPath.contains("playlist")
                ))
        val isPlaylist = obviousPlaylist ||
            NetClient.peekAsciiCancellable(
                url = found.url,
                referer = found.referer,
                cookie = found.cookie,
                connectMs = 8_000L,
                readMs = 8_000L,
                maxBytes = 4096
            )?.contains("#EXTM3U") == true
        val playlist = when {
            isPlaylist -> found.url
            FastExtractors.isDirectSingleMedia(found.url) -> null
            else -> probePlaylist(found.url, found.referer, found.cookie)
        }

        if (!isPlaylist && playlist == null && looksLikeSegment(found.url)) {
            host.log("只嗅到单个分片（${FormatUtil.redactUrl(found.url).takeLast(60)}），推不出播放列表，放弃")
            return null
        }

        var redirectedToHls = false
        val got = if (playlist != null) {
            onResolvedHlsPlaylist?.invoke(playlist)
            downloadHlsWithFallback(found, playlist, outDir, base, before, procId, onLine, vaultId, sourceKey, onHlsCacheDir, onHlsFailInfo)
        } else {
            httpFetch(found, outDir, base, before, procId, onLine, vaultId, sourceKey, onHlsCacheDir, onHlsFailInfo) {
                redirectedToHls = true
                onResolvedHlsPlaylist?.invoke(found.url)
            }
        }
        val allowShortClip = playlist == null && !redirectedToHls && FastExtractors.isDirectSingleMedia(found.url)
        return validateMedia(got, allowShortClip = allowShortClip)
    }

    /**
     * 直链下载。关键在**下之前先看头几个字节**：
     * 这类站的 CDN 在没有有效 Referer/Cookie 时会回一个 200 的 HTML 拦截页，
     * 长度几十 KB。以前直接写盘，就成了「77KB 的 .mp4」，播放器报解密失败。
     */
    private suspend fun httpFetch(
        found: WebViewExtractor.Found,
        outDir: File,
        base: String,
        before: Set<String>,
        procId: String,
        onLine: (Float, Long, String?) -> Unit,
        vaultId: String? = null,
        sourceKey: String? = null,
        onHlsCacheDir: ((String) -> Unit)? = null,
        onHlsFailInfo: ((HlsDownloader.FailInfo) -> Unit)? = null,
        onRedirectToHls: (() -> Unit)? = null
    ): File? = when (
        val res = DirectDownloader.download(
            url = found.url,
            referer = found.referer,
            cookie = found.cookie,
            outDir = outDir,
            baseName = base,
            onLog = { msg -> host.log(msg) },
            onProgress = onLine
        )
    ) {
        is DirectDownloader.Result.Success -> res.file
        is DirectDownloader.Result.RedirectToHls -> {
            onRedirectToHls?.invoke()
            downloadHlsWithFallback(found, found.url, outDir, base, before, procId, onLine, vaultId, sourceKey, onHlsCacheDir, onHlsFailInfo)
        }
        is DirectDownloader.Result.Failed -> null
    }

    private suspend fun downloadHlsWithFallback(
        found: WebViewExtractor.Found,
        playlistUrl: String,
        outDir: File,
        base: String,
        before: Set<String>,
        procId: String,
        onLine: (Float, Long, String?) -> Unit,
        vaultId: String? = null,
        sourceKey: String? = null,
        onHlsCacheDir: ((String) -> Unit)? = null,
        onHlsFailInfo: ((HlsDownloader.FailInfo) -> Unit)? = null
    ): File? {
        val effectiveKey = sourceKey?.takeIf { it.isNotBlank() } ?: HlsDownloader.normalizeCacheKey(playlistUrl, base)
        val cacheDirName = HlsDownloader.cacheDirFor(outDir, base, effectiveKey).name
        onHlsCacheDir?.invoke(cacheDirName)
        val failRef = AtomicReference<HlsDownloader.FailInfo?>(null)
        val hlsFile = try {
            HlsDownloader.download(
                playlistUrl = playlistUrl,
                referer = found.referer,
                cookie = found.cookie,
                outDir = outDir,
                baseName = base,
                onLog = { host.log(it) },
                onProgress = onLine,
                qualityPref = Prefs.qualityPref(context),
                sourceKey = sourceKey,
                context = context,
                faststart = (vaultId == null),
                onFailInfo = { info ->
                    failRef.set(info)
                    onHlsFailInfo?.invoke(info)
                }
            )
        } catch (e: HlsDownloader.SecurityBlockedException) {
            val secInfo = HlsDownloader.FailInfo(
                kind = HlsDownloader.FailKind.SECURITY_BLOCKED,
                cacheDir = HlsDownloader.cacheDirFor(outDir, base, effectiveKey)
            )
            failRef.set(secInfo)
            onHlsFailInfo?.invoke(secInfo)
            Log.w(TAG, "HLS download blocked by security policy: ${e.message}")
            host.log("安全拦截：${e.message ?: "HLS 清单或分片指向非公网地址，已终止下载"}")
            return null
        }
        return when {
            hlsFile != null -> hlsFile
            HlsDownloader.hasSavedProgress(outDir, base, sourceKey = sourceKey, playlistUrl = playlistUrl) -> {
                val fail = failRef.get()
                if (fail?.kind == HlsDownloader.FailKind.AUTH_FORBIDDEN) {
                    host.log("直连 HLS 触发 ${fail.httpCode} 限流/鉴权拦截，保留断点跳过 yt-dlp，交由页内共享缓存续传…")
                } else {
                    host.log("已保留直连 HLS 断点分片，跳过备用通道（避免从 0 重下），网络恢复后重试可续传")
                }
                null
            }
            else -> {
                val target = if (playlistUrl == found.url) found else found.copy(url = playlistUrl)
                runner.downloadHls(
                    target, outDir, base, before, procId, { host.log(it) }, onLine, vaultId = vaultId
                )
            }
        }
    }

    /**
     * 下完再验一遍。三道关，过不了就删：
     *  1. 有没有音视频轨（挡 HTML 拦截页、空壳）
     *  2. 体积是不是小得像碎片（挡「只下到一个 HLS 分片」）
     *  3. 时长读得出时是不是太短（挡「能解码但只有 1 秒」）
     */
    fun validateMedia(f: File?, allowShortClip: Boolean = false): File? {
        if (f == null) return null
        val size = f.length()
        if (size < MIN_VALID_VIDEO_BYTES) {
            host.log("${f.name} 只有 ${FormatUtil.humanSize(size)}，小于有效媒体阈值，已删除")
            runCatching { f.delete() }
            return null
        }
        val info = Mp4Mux.inspect(f)
        if (!info.hasVideo && !info.hasAudio) {
            host.log("${f.name} 里没有音视频轨（${FormatUtil.humanSize(size)}），已删除")
            runCatching { f.delete() }
            return null
        }
        val secs = info.durationSeconds
        if (allowShortClip && info.hasVideo) {
            if (secs >= 0.0 && secs < MIN_VALID_VIDEO_SECONDS) {
                host.log("${f.name} 只有 ${String.format("%.1f", secs)} 秒（${FormatUtil.humanSize(size)}），是碎片，已删除")
                runCatching { f.delete() }
                return null
            }
            return f
        }
        if (size < YtDlpRunner.MIN_PLAUSIBLE_BYTES) {
            host.log("${f.name} 只有 ${FormatUtil.humanSize(size)}，是下载中断留下的分片，已删除")
            runCatching { f.delete() }
            return null
        }
        if (secs >= 0.0 && secs < YtDlpRunner.MIN_PLAUSIBLE_SECONDS) {
            host.log("${f.name} 只有 ${String.format("%.1f", secs)} 秒（${FormatUtil.humanSize(size)}），是碎片，已删除")
            runCatching { f.delete() }
            return null
        }
        return f
    }

    // ------------------------------------------------------------------ 小工具

    /** 单个分片不算视频 */
    private fun looksLikeSegment(url: String): Boolean {
        val p = url.substringBefore('?').lowercase()
        return p.endsWith(".ts") || p.endsWith(".m4s") || p.contains("/seg-") || p.contains("/segment")
    }

    /**
     * 播放器里最常见的情况：嗅到的是某个分片或带签名的裸地址，真正的播放列表在同一个目录下。
     * 拿几个常见文件名挨个试一下，谁的响应体以 #EXTM3U 开头，谁就是播放列表。
     */
    private suspend fun probePlaylist(mediaUrl: String, referer: String?, cookie: String?): String? = coroutineScope {
        val uri = runCatching { java.net.URI(mediaUrl) }.getOrNull() ?: return@coroutineScope null
        val path = uri.path ?: return@coroutineScope null
        val base = "${uri.scheme}://${uri.authority}"
        val q = uri.query?.let { "?$it" } ?: ""

        val dir = path.substringBeforeLast('/', "")
        val parent = dir.substringBeforeLast('/', "")
        val names = listOf("index.m3u8", "playlist.m3u8", "video.m3u8", "master.m3u8", "manifest.m3u8")

        val cands = buildList {
            names.forEach { add("$base$dir/$it$q") }
            names.forEach { add("$base$parent/$it$q") }
        }.distinct()

        if (cands.isEmpty()) return@coroutineScope null

        val hit = CompletableDeferred<String?>()
        val remaining = AtomicInteger(cands.size)
        val jobs = cands.map { c ->
            launch(Dispatchers.IO) {
                val head = NetClient.peekAsciiCancellable(
                    url = c,
                    referer = referer,
                    cookie = cookie,
                    timeoutMs = 8_000L
                )
                val clean = head
                    ?.removePrefix("\u00EF\u00BB\u00BF")
                    ?.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                if (clean != null && clean.startsWith("#EXTM3U")) {
                    hit.complete(c)
                } else if (remaining.decrementAndGet() == 0) {
                    hit.complete(null)
                }
            }
        }
        val winner = hit.await()
        jobs.forEach { it.cancel() }
        if (winner != null) {
            debugLogUrl("probed playlist hit", winner)
            host.log("从地址推出了播放列表：${FormatUtil.redactUrl(winner).take(130)}")
        }
        winner
    }

    private fun sanitizeName(raw: String): String {
        if (isInvalidPageTitle(raw)) return "video"
        val s = raw.replace(SANITIZE_RE, "_").trim().trim('.')
        return s.take(80).ifBlank { "video" }
    }

    internal fun cleanStaleWorkDirs(nowMs: Long = System.currentTimeMillis()) {
        staleWorkCleaned.set(true)
        val root = workDir()
        val children = root.listFiles() ?: return
        val activeDirNames = HashSet<String>()
        queue.snapshot().forEach { entry ->
            if (entry.task.vaultId == null && (
                    entry.state == DownloadQueue.State.RUNNING ||
                    entry.state == DownloadQueue.State.QUEUED ||
                    entry.state == DownloadQueue.State.PAUSED ||
                    entry.state == DownloadQueue.State.FAILED
                )
            ) {
                activeDirNames.add(stableWorkDirName(entry.task.url, entry.task.directUrl))
            }
        }
        children.forEach { dir ->
            if (!dir.isDirectory) return@forEach
            if (!dir.name.startsWith("work_") && !dir.name.startsWith("vidsave_task_")) return@forEach
            if (dir.name in activeDirNames) return@forEach
            val latestMod = runCatching {
                dir.walkTopDown().maxOfOrNull { it.lastModified() } ?: dir.lastModified()
            }.getOrElse { dir.lastModified() }
            if (nowMs - latestMod > STALE_WORK_TTL_MS) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    private fun workDir(): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "work").apply { mkdirs() }
    }
}
