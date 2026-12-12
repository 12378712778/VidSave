package com.vidsave.app.util

import android.content.Context
import android.util.Log
import com.vidsave.app.util.DirectDownloader
import com.vidsave.app.util.DownloadQueue
import com.vidsave.app.util.FastExtractors
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.MediaExport
import com.vidsave.app.util.PagePuller
import com.vidsave.app.util.PageSniffer
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.TelegramChannel
import com.vidsave.app.util.VaultStore
import com.vidsave.app.util.WebViewExtractor
import com.vidsave.app.util.YtDlpRunner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 单任务下载流水线：直连快通道 → yt-dlp / rou 专用通道 → 嗅探兜底。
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

    companion object {
        private const val TAG = "VidSave"
        private val DL_LINE_RE = Regex("""^\[download]\s*(.+)""")
        private val SANITIZE_RE = Regex("""[\\/:*?"<>|\n\r\t]""")

        private data class PausedCleanupMeta(
            val outDir: File?,
            val hlsBase: String?,
            val hlsSourceKey: String?
        )

        private val pausedCleanupMeta = ConcurrentHashMap<Int, PausedCleanupMeta>()

        fun procIdOf(taskId: Int): String = "vidsave_task_$taskId"
    }

    // ------------------------------------------------------------------ 入口

    suspend fun runTask(task: DownloadQueue.Task) = withContext(Dispatchers.IO) {
        val url = task.url
        val referer = task.referer
        val useCookies = task.useCookies

        // Telegram 频道链接：先把历史帖子列出来，带视频的逐条排进队列
        val tgChannel = TelegramChannel.channelOf(url)
        if (tgChannel != null) {
            try {
                expandTelegramChannel(task, url, tgChannel)
                queue.markDone(task.id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "tg expand failed", t)
                queue.markFailed(task.id, t.message ?: t.javaClass.simpleName)
                host.failed("Telegram 频道列不出来：${t.message ?: t.javaClass.simpleName}")
            }
            return@withContext
        }

        val started = System.currentTimeMillis()
        val procId = procIdOf(task.id)

        // 开关一开，yt-dlp 就直接往私密目录里写，中间不经过任何公开位置。
        // 这样不存在「搬进私密空间失败 → 退回相册」这件事。
        // 暂停后继续必须复用同一个 vaultId，否则 .part 前缀对不上，会从零重下。
        val vaultId = queue.entryOf(task.id)?.task?.vaultId ?: if (Prefs.saveToVault(context)) {
            VaultStore.newId().also { queue.setVaultId(task.id, it) }
        } else {
            null
        }
        var outDir: File? = null
        val activeHlsBase = AtomicReference<String?>(null)
        val activeHlsSourceKey = AtomicReference<String?>(null)

        try {
            host.log("目标：${task.hint ?: url}")
            if (vaultId == null) {
                HistoryStore.markStatus(context, url, HistoryStore.STATUS_DOWNLOADING)
            }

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
                // 每个并发任务使用独立临时子目录，避免文件扫描互相串扰
                File(workDir(), procId).apply { mkdirs() }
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
                    if (now - prev > 300 && lastEmit.compareAndSet(prev, now)) {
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
            var finalFile: File? = if (!isCustomSite) {
                fastNativeDownload(task, dir, vaultId, before, procId, activeHlsBase, { t -> stage(t) }) { p, eta, line ->
                    handleLine(p, eta, line)
                }
            } else {
                null
            }

            if (finalFile == null) {
                finalFile = if (isCustomSite) {
                    // video.example.com 是纯前端站，yt-dlp 永远 Unsupported URL，直接走专用通道
                    // webViewMutex 下沉到仅锁 WebView 嗅探/取分片阶段，纯 HTTP 探测与视频下载完全并发
                    stage("video.example.com 专用通道")
                    customDownload(task.id, url, dir, vaultId, before, procId, activeHlsBase, activeHlsSourceKey) { p, eta, line ->
                        handleLine(p, eta, line)
                    }
                } else {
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
                    outcome.file
                }
            }

            // 页面型站点（video.example.com 这类）：HTML 里一个直链都没有，全是 JS 现拼的，
            // yt-dlp 的 generic 提取器只能报 Unsupported URL。
            // 兜底顺序：先扒页面源码找流地址（快），再起不可见 WebView 真跑一遍（慢但通用）。
            if (finalFile == null) {
                val sniffed = sniffFallback(url, dir, vaultId, before, procId, activeHlsBase, { t -> stage(t) }) { p, eta, line ->
                    handleLine(p, eta, line)
                }
                if (sniffed == null) {
                    stage("嗅探兜底未拿到文件，放弃这一条")
                }
                finalFile = sniffed
            }

            if (finalFile == null) {
                val raw = lastError.get().orEmpty().trim()
                val message = if (raw.isNotBlank()) runner.friendlyError(raw, useCookies)
                else "这一条没产出文件（可能被拦了）"
                pausedCleanupMeta.remove(task.id)
                host.failed(message)
                if (vaultId == null) {
                    HistoryStore.markStatus(context, url, HistoryStore.STATUS_FAILED)
                }
                queue.markFailed(task.id, message)
                return@withContext
            }

            // P0-3 二次校验：交付前若任务已被取消或暂停，立刻中止交付并按语义清理或保留残片
            if (queue.isCancelled(task.id)) {
                runCatching { finalFile.delete() }
                cleanupPartial(vaultId, outDir, activeHlsBase.get(), activeHlsSourceKey.get())
                pausedCleanupMeta.remove(task.id)
                if (vaultId == null) {
                    HistoryStore.markStatus(context, url, HistoryStore.STATUS_FAILED)
                }
                host.log("任务已取消，已中止交付并清理残片")
                return@withContext
            }
            if (queue.entryOf(task.id)?.state == DownloadQueue.State.PAUSED) {
                pausedCleanupMeta[task.id] = PausedCleanupMeta(outDir, activeHlsBase.get(), activeHlsSourceKey.get())
                host.log("任务已暂停，已中止交付并保留断点文件")
                host.updateNotification(-1f, "已暂停", "")
                return@withContext
            }

            val sizeBytes = finalFile.length()
            val outMime = MediaExport.mimeOf(finalFile)

            var outUri: android.net.Uri? = null
            var vaulted = false
            var shownName = finalFile.name

            if (vaultId != null) {
                // 文件本来就躺在私密目录里，这里只登记元数据，一个字节都不用搬
                shownName = finalFile.name.removePrefix("$vaultId.").ifBlank { finalFile.name }
                val item = VaultStore.register(context, vaultId, finalFile, shownName)
                vaulted = true

                host.log("已存入私密空间（${item.sizeText()}）")
                host.log("这里看不到：去左下角「🔒 私密」")
            } else {
                outUri = MediaExport.toDownloads(context, finalFile)
                if (outUri != null) {
                    host.log("已存到 下载/VidSave")
                } else {
                    val failMsg = "导出到 下载/VidSave 失败，成品文件已保留，请重试"
                    host.log("落到下载目录失败，已保留成品文件：${finalFile.absolutePath}")
                    pausedCleanupMeta.remove(task.id)
                    HistoryStore.markStatus(context, url, HistoryStore.STATUS_FAILED)
                    queue.markFailed(task.id, failMsg)
                    host.failed(failMsg)
                    return@withContext
                }
            }

            pausedCleanupMeta.remove(task.id)
            if (!vaulted) {
                HistoryStore.markStatus(
                    context,
                    url,
                    HistoryStore.STATUS_DONE,
                    fileName = shownName,
                    sizeBytes = sizeBytes
                )
            }

            queue.markDone(task.id)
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
                runCatching { finalFile.delete() }
                if (vaultId == null) runCatching { dir.deleteRecursively() }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 暂停：保留 .part / .part.meta，继续时直接续传；取消：连残片一起清掉
            if (queue.isCancelled(task.id)) {
                cleanupPartial(vaultId, outDir, activeHlsBase.get(), activeHlsSourceKey.get())
                pausedCleanupMeta.remove(task.id)
                if (vaultId == null) {
                    HistoryStore.markStatus(context, url, HistoryStore.STATUS_FAILED)
                }
                host.log("已取消，未完成的残片已清理")
            } else {
                pausedCleanupMeta[task.id] = PausedCleanupMeta(outDir, activeHlsBase.get(), activeHlsSourceKey.get())
                host.log("已暂停，断点已保留（点「继续」从上次位置接着下）")
                host.updateNotification(-1f, "已暂停", "")
            }
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "download failed", e)
            pausedCleanupMeta.remove(task.id)
            if (vaultId == null) {
                HistoryStore.markStatus(context, url, HistoryStore.STATUS_FAILED)
            }
            val message = runner.friendlyError(e.message ?: e.javaClass.simpleName, useCookies)
            queue.markFailed(task.id, message)
            host.failed(message)
        }
    }

    /** 收集队列中仍处于 RUNNING / QUEUED / PAUSED 状态的 vaultId，避免误删断点残片 */
    private fun activeVaultIds(currentVaultId: String? = null): Set<String> {
        val ids = HashSet<String>()
        if (!currentVaultId.isNullOrBlank()) ids.add(currentVaultId)
        queue.snapshot().forEach { entry ->
            if (entry.state == DownloadQueue.State.RUNNING ||
                entry.state == DownloadQueue.State.QUEUED ||
                entry.state == DownloadQueue.State.PAUSED
            ) {
                entry.task.vaultId?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
            }
        }
        return ids
    }

    /** 暂停态任务被直接取消时（无活跃协程），主动清理对应残片、工作目录与 HLS 缓存 */
    fun cleanupPausedCancelled(task: DownloadQueue.Task) {
        val meta = pausedCleanupMeta.remove(task.id)
        val vaultId = task.vaultId
        val outDir = meta?.outDir ?: if (vaultId != null) {
            VaultStore.dir(context)
        } else {
            File(workDir(), procIdOf(task.id))
        }
        val fallbackRouKey = if (CustomAdapter.isCustomSite(task.url)) {
            CustomAdapter.videoId(task.url)?.let { id ->
                if (vaultId != null) "$vaultId:rou:$id" else "rou:$id"
            }
        } else {
            null
        }
        cleanupPartial(
            vaultId = vaultId,
            outDir = outDir,
            hlsBase = meta?.hlsBase,
            hlsSourceKey = meta?.hlsSourceKey
        )
        if (vaultId == null) {
            HistoryStore.markStatus(context, task.url, HistoryStore.STATUS_FAILED)
        }
    }

    /** 取消时清残片：先清理对应 HLS 分片缓存，再私密目录按 `$vaultId.` 前缀清，公开目录直接删整个任务临时目录 */
    private fun cleanupPartial(
        vaultId: String?,
        outDir: File?,
        hlsBase: String? = null,
        hlsSourceKey: String? = null
    ) {
        if (outDir != null && (!hlsBase.isNullOrBlank() || !hlsSourceKey.isNullOrBlank())) {
            HlsDownloader.clearCache(outDir, hlsBase.orEmpty(), hlsSourceKey)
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
     * 任何无法直连的情况（18+ 需登录、多视频、超大文件未内嵌等）返回 null，无缝回落到 yt-dlp。
     */
    private suspend fun fastNativeDownload(
        task: DownloadQueue.Task,
        outDir: File,
        vaultId: String?,
        before: Set<String>,
        procId: String,
        activeHlsBase: AtomicReference<String?>,
        stage: (String) -> Unit,
        onLine: (Float, Long, String?) -> Unit
    ): File? {
        val url = task.url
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
                FastExtractors.extractTelegramPost(url)
            }
            FastExtractors.parseXStatusId(url) != null -> {
                stage("X 直连快通道解析")
                val xAuth = if (task.useCookies) CookieStore.readXAuth(context) else null
                val all = FastExtractors.extractXPostAll(
                    url,
                    xAuth = xAuth,
                    graphqlQueryId = Prefs.xGraphqlQueryId(context)
                )
                if (all.size > 1) {
                    all.drop(1).forEach { extra ->
                        queue.enqueue(
                            url = url,
                            referer = extra.referer,
                            useCookies = task.useCookies,
                            hint = extra.title,
                            directUrl = extra.mediaUrl
                        )
                    }
                    host.queued(queue.queuedCount())
                    host.log("检测到多视频推文（共 ${all.size} 个），其余 ${all.size - 1} 个已加入并发队列")
                    host.launchWorkers()
                }
                all.firstOrNull()
            }
            else -> null
        } ?: return null

        val safeTitle = sanitizeName(resolved.title).ifBlank { "video" }
        val base = if (vaultId != null) "$vaultId.$safeTitle" else safeTitle
        val found = WebViewExtractor.Found(
            url = resolved.mediaUrl,
            referer = resolved.referer,
            cookie = null,
            title = safeTitle
        )
        activeHlsBase.set(base)
        host.log("直连快通道命中，开始并发下载…")
        val file = httpFetch(found, outDir, base, before, procId, onLine, vaultId) ?: return null
        val checked = validateMedia(file)
        if (checked != null) return checked
        host.log("直连快通道未通过三道关校验，自动回落 yt-dlp…")
        return null
    }

    private suspend fun expandTelegramChannel(
        task: DownloadQueue.Task,
        originalUrl: String,
        channel: String
    ) {
        host.log("Telegram 频道：$channel，开始列历史帖子…")
        host.log("只支持开着网页预览的公开频道；私密频道 / 群组列不出东西")
        host.updateNotification(-1f, "列 Telegram 频道历史…", "")

        val streamedVideos = AtomicInteger(0)
        val posts = TelegramChannel.collect(
            channel = channel,
            onPageVideos = { pageVideos ->
                pageVideos.forEach {
                    queue.enqueue(
                        url = it.url,
                        hint = "TG $channel/${it.id}",
                        directUrl = it.videoUrl
                    )
                }
                val totalEnqueued = streamedVideos.addAndGet(pageVideos.size)
                host.queued(queue.queuedCount())
                if (totalEnqueued == pageVideos.size) {
                    host.log("首屏已入队 ${pageVideos.size} 条，边翻页边启用 ${queue.maxConcurrent} 路并发下载…")
                }
                host.launchWorkers()
            }
        ) { host.log(it) }

        val privateMode = Prefs.saveToVault(context)
        if (posts.isEmpty()) {
            if (!privateMode) {
                HistoryStore.markStatus(context, originalUrl, HistoryStore.STATUS_FAILED)
            }
            host.failed("这个频道列不出帖子（私密频道、关了网页预览，或者没挂代理）")
            return
        }

        val totalVideos = streamedVideos.get()
        host.log("翻页完成：共 ${posts.size} 条帖子，已流式入队 $totalVideos 条视频")
        if (totalVideos == 0) {
            if (!privateMode) {
                HistoryStore.markStatus(context, originalUrl, HistoryStore.STATUS_DONE)
            }
            host.failed("这个频道最近的帖子里没有视频")
            return
        }

        if (!privateMode) {
            HistoryStore.markStatus(context, originalUrl, HistoryStore.STATUS_DONE)
        }
        host.launchWorkers()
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
        onLine: (Float, Long, String?) -> Unit
    ): File? {
        onStage("扒页面源码找流地址")
        host.log("页面里没有现成直链，先扒源码找流地址…")
        val page = runCatching { PageSniffer.fetch(context, url) }
            .onFailure { Log.w(TAG, "page sniff failed", it) }
            .getOrNull()

        val pageHit = page?.hit
        if (pageHit != null) {
            host.log("源码里找到（${page?.note ?: ""}）：${pageHit.url.take(150)}")
            return downloadSniffed(pageHit, outDir, vaultId, before, procId, activeHlsBase, onLine)
        }
        host.log("源码没扒到（${page?.note ?: "抓不到页面"}），改用内置浏览器嗅…")
        onStage("内置浏览器嗅探中")

        val outcome = withTimeoutOrNull(90_000) {
            try {
                webViewMutex.withLock { WebViewExtractor.extract(context, url) }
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
            outcome?.requests?.take(8)?.forEach { host.log("  · ${it.take(150)}") }
            return null
        }

        host.log("嗅到媒体地址（${outcome?.message ?: ""}）：${found.url.take(150)}")
        return downloadSniffed(found, outDir, vaultId, before, procId, activeHlsBase, onLine)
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
        sourceKey: String? = null
    ): File? {
        val rawTitle = found.title?.takeIf { it.isNotBlank() }
            ?: urlIdOf(found.referer ?: found.url)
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
            peek(found.url, found.referer, found.cookie)?.contains("#EXTM3U") == true
        val playlist = when {
            isPlaylist -> found.url
            FastExtractors.isDirectSingleMedia(found.url) -> null
            else -> probePlaylist(found.url, found.referer, found.cookie)
        }

        if (!isPlaylist && playlist == null && looksLikeSegment(found.url)) {
            host.log("只嗅到单个分片（${found.url.takeLast(60)}），推不出播放列表，放弃")
            return null
        }

        val got = when {
            playlist != null -> {
                val hlsFile = HlsDownloader.download(
                    playlistUrl = playlist,
                    referer = found.referer,
                    cookie = found.cookie,
                    outDir = outDir,
                    baseName = base,
                    onLog = { host.log(it) },
                    onProgress = onLine,
                    qualityPref = Prefs.qualityPref(context),
                    sourceKey = sourceKey
                )
                when {
                    hlsFile != null -> hlsFile
                    HlsDownloader.hasSavedProgress(outDir, base, sourceKey = sourceKey) -> null
                    else -> runner.downloadHls(
                        found.copy(url = playlist), outDir, base, before, procId,
                        { host.log(it) }, onLine, vaultId = vaultId
                    )
                }
            }
            else -> httpFetch(found, outDir, base, before, procId, onLine, vaultId, sourceKey)
        }
        return validateMedia(got)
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
        sourceKey: String? = null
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
            val hlsFile = HlsDownloader.download(
                playlistUrl = found.url,
                referer = found.referer,
                cookie = found.cookie,
                outDir = outDir,
                baseName = base,
                onLog = { host.log(it) },
                onProgress = onLine,
                qualityPref = Prefs.qualityPref(context),
                sourceKey = sourceKey
            )
            when {
                hlsFile != null -> hlsFile
                HlsDownloader.hasSavedProgress(outDir, base, sourceKey = sourceKey) -> null
                else -> runner.downloadHls(
                    found, outDir, base, before, procId, { host.log(it) }, onLine, vaultId = vaultId
                )
            }
        }
        is DirectDownloader.Result.Failed -> null
    }

    /**
     * 下完再验一遍。三道关，过不了就删：
     *  1. 有没有音视频轨（挡 HTML 拦截页、空壳）
     *  2. 体积是不是小得像碎片（挡「只下到一个 HLS 分片」）
     *  3. 时长读得出时是不是太短（挡「能解码但只有 1 秒」）
     */
    fun validateMedia(f: File?): File? {
        if (f == null) return null
        val size = f.length()
        val info = Mp4Mux.inspect(f)
        if (!info.hasVideo && !info.hasAudio) {
            host.log("${f.name} 里没有音视频轨（${humanSize(size)}），已删除")
            runCatching { f.delete() }
            return null
        }
        if (size < YtDlpRunner.MIN_PLAUSIBLE_BYTES) {
            host.log("${f.name} 只有 ${humanSize(size)}，是下载中断留下的分片，已删除")
            runCatching { f.delete() }
            return null
        }
        val secs = info.durationSeconds
        if (secs >= 0.0 && secs < YtDlpRunner.MIN_PLAUSIBLE_SECONDS) {
            host.log("${f.name} 只有 ${String.format("%.1f", secs)} 秒（${humanSize(size)}），是碎片，已删除")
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
                if (head != null && head.startsWith("#EXTM3U")) {
                    hit.complete(c)
                } else if (remaining.decrementAndGet() == 0) {
                    hit.complete(null)
                }
            }
        }
        val winner = hit.await()
        jobs.forEach { it.cancel() }
        if (winner != null) {
            host.log("从地址推出了播放列表：${winner.take(130)}")
        }
        winner
    }

    private fun peek(url: String, referer: String?, cookie: String?): String? =
        NetClient.peekAscii(
            url = url,
            referer = referer,
            cookie = cookie,
            connectMs = 8_000L,
            readMs = 8_000L,
            maxBytes = 4096
        )

    private fun urlIdOf(url: String): String {
        val path = runCatching { java.net.URI(url).path }.getOrNull() ?: url
        val seg = path.trimEnd('/').substringAfterLast('/')
        return seg.ifBlank { "video" }
    }

    private fun sanitizeName(raw: String): String {
        val s = raw.replace(SANITIZE_RE, "_").trim().trim('.')
        return s.take(80).ifBlank { "video" }
    }

    private fun workDir(): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "work").apply { mkdirs() }
    }

    private fun originOf(referer: String): String = runCatching {
        val u = java.net.URI(referer)
        "${u.scheme}://${u.host}"
    }.getOrDefault(referer)

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024)
        bytes >= 1024 -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
