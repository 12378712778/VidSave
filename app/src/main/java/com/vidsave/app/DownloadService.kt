package com.vidsave.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.vidsave.app.util.CookieStore
import com.vidsave.app.util.FastExtractors
import com.vidsave.app.util.FfmpegCheck
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.LinkParser
import com.vidsave.app.util.MediaExport
import com.vidsave.app.util.Mp4Mux
import com.vidsave.app.util.PageSniffer
import com.vidsave.app.util.PagePuller
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.TelegramChannel
import com.vidsave.app.util.VaultAuth
import com.vidsave.app.util.VaultStore
import com.vidsave.app.util.WebViewExtractor
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 前台服务：真正跑 yt-dlp 的地方。UI 通过 [events] 订阅日志和进度。
 *
 * 支持队列：同一个时间只跑一个任务，后来的排进去，一个下完自动接下一个。
 */
class DownloadService : Service() {

    companion object {
        private const val TAG = "VidSave"
        private const val CHANNEL_ID = "vidsave_download"
        private const val NOTIF_ID = 41
        private const val PROCESS_ID = "vidsave_main"

        const val ACTION_START = "com.vidsave.app.action.START"
        const val ACTION_CANCEL = "com.vidsave.app.action.CANCEL"

        private const val EXTRA_URL = "extra_url"
        private const val EXTRA_REFERER = "extra_referer"
        private const val EXTRA_COOKIES = "extra_cookies"
        private const val EXTRA_TITLE = "extra_title"

        /** 小于这个体积的不可能是完整视频，只会是 HLS 残片（以前 6KB 的“视频”就这么入库的） */
        private const val MIN_PLAUSIBLE_BYTES = 300_000L
        /** 时长读得出来时，短于这个也算残片 */
        private const val MIN_PLAUSIBLE_SECONDS = 4.0

        data class Task(
            val url: String,
            val referer: String? = null,
            val useCookies: Boolean = false,
            val hint: String? = null,
            val directUrl: String? = null
        )

        val events = MutableSharedFlow<Event>(
            replay = 0,
            extraBufferCapacity = 512,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        private const val MAX_CONCURRENT_TASKS = 2

        private val busy = AtomicBoolean(false)
        private val activeWorkers = AtomicInteger(0)
        private val taskSeq = AtomicInteger(0)
        private val activeProcs = ConcurrentHashMap.newKeySet<String>()
        private val webViewMutex = Mutex()
        private val queue = ConcurrentLinkedQueue<Task>()

        fun isBusy(): Boolean = busy.get()

        fun pendingCount(): Int = queue.size

        fun start(
            context: Context,
            url: String,
            referer: String? = null,
            useCookies: Boolean = false,
            hint: String? = null
        ) {
            val i = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_REFERER, referer)
                putExtra(EXTRA_COOKIES, useCookies)
                putExtra(EXTRA_TITLE, hint)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun cancel(context: Context) {
            context.startService(
                Intent(context, DownloadService::class.java).apply { action = ACTION_CANCEL }
            )
        }
    }

    sealed class Event {
        data class Log(val text: String) : Event()

        /** [url] 用于让历史页把进度对上具体某一条 */
        data class Progress(
            val url: String,
            val percent: Float,
            val etaSeconds: Long,
            val detail: String = ""
        ) : Event()
        data class Done(
            val fileName: String,
            val galleryUri: String?,
            val sizeBytes: Long,
            val mime: String,
            val vaulted: Boolean = false
        ) : Event()

        data class Queued(val remaining: Int) : Event()
        data class Failed(val message: String) : Event()
        data object Finished : Event()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workerJobs = ConcurrentHashMap.newKeySet<Job>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                queue.clear()
                emit(Event.Log("已请求中断，队列也清空了"))
                activeProcs.forEach { pid ->
                    runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
                }
                activeProcs.clear()
                runCatching { YoutubeDL.getInstance().destroyProcessById(PROCESS_ID) }
                workerJobs.forEach { it.cancel() }
                workerJobs.clear()
                activeWorkers.set(0)
                busy.set(false)
                stopForegroundCompat()
                stopSelfSafely()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val url = LinkParser.normalize(intent.getStringExtra(EXTRA_URL).orEmpty())
                if (url.isNullOrBlank()) {
                    stopSelfSafely()
                    return START_NOT_STICKY
                }

                val task = Task(
                    url = url,
                    referer = intent.getStringExtra(EXTRA_REFERER),
                    useCookies = intent.getBooleanExtra(EXTRA_COOKIES, false),
                    hint = intent.getStringExtra(EXTRA_TITLE)
                )

                queue.add(task)
                val firstStart = busy.compareAndSet(false, true)
                startForegroundCompat(
                    if (firstStart) "准备中…" else "并发下载中（队列 ${queue.size}）"
                )
                if (!firstStart) {
                    emit(Event.Queued(queue.size))
                    emit(Event.Log("已入队（待处理 ${queue.size} 个，最多 $MAX_CONCURRENT_TASKS 路并发）"))
                }
                launchWorkersIfNeeded()
                return START_NOT_STICKY
            }

            else -> {
                stopSelfSafely()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        workerJobs.forEach { it.cancel() }
        workerJobs.clear()
        activeWorkers.set(0)
        busy.set(false)
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 队列主循环（多路并发）

    private fun launchWorkersIfNeeded() {
        while (activeWorkers.get() < MAX_CONCURRENT_TASKS && queue.isNotEmpty()) {
            val cur = activeWorkers.get()
            if (cur >= MAX_CONCURRENT_TASKS) break
            if (!activeWorkers.compareAndSet(cur, cur + 1)) continue
            lateinit var j: Job
            j = scope.launch {
                try {
                    runWorkerLoop()
                } finally {
                    workerJobs.remove(j)
                    if (activeWorkers.decrementAndGet() == 0) {
                        if (queue.isNotEmpty()) {
                            launchWorkersIfNeeded()
                        } else {
                            busy.set(false)
                            emit(Event.Finished)
                            stopForegroundCompat()
                            stopSelfSafely()
                        }
                    }
                }
            }
            workerJobs.add(j)
        }
    }

    private suspend fun runWorkerLoop() = withContext(Dispatchers.IO) {
        try {
            while (isActive) {
                val task = queue.poll() ?: break
                runOne(task)
                if (!isActive) break
                val rem = queue.size
                if (rem > 0) {
                    emit(Event.Log("── 队列还剩 $rem 个，继续并发处理 ──"))
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "queue worker failed", e)
        }
    }

    // ---------------------------------------------------------------- 单个任务

    private suspend fun runOne(task: Task) = withContext(Dispatchers.IO) {
        val url = task.url
        val referer = task.referer
        val useCookies = task.useCookies
        val hint = task.hint

        // Telegram 频道链接：先把历史帖子列出来，带视频的逐条排进队列
        val tgChannel = TelegramChannel.channelOf(url)
        if (tgChannel != null) {
            expandTelegramChannel(url, tgChannel)
            return@withContext
        }

        val started = System.currentTimeMillis()
        val procId = "${PROCESS_ID}_${taskSeq.incrementAndGet()}"

        // 开关一开，yt-dlp 就直接往私密目录里写，中间不经过任何公开位置。
        // 这样不存在「搬进私密空间失败 → 退回相册」这件事。
        val wantVault = Prefs.saveToVault(applicationContext)
        val vaultId = if (wantVault) VaultStore.newId() else null

        try {
            emit(Event.Log("目标：${hint ?: url}"))
            HistoryStore.markStatus(applicationContext, url, HistoryStore.STATUS_DOWNLOADING)

            // 每个阶段都写日志 + 刷新通知，避免卡住时只剩一句「准备中…」
            fun stage(text: String) {
                val sec = (System.currentTimeMillis() - started) / 1000
                emit(Event.Log("[$sec s] $text"))
                updateNotification(-1f, text)
            }

            val outDir = if (vaultId != null) {
                VaultStore.dir(applicationContext).also {
                    if (activeWorkers.get() <= 1) VaultStore.cleanPartials(applicationContext)
                }
            } else {
                // 每个并发任务使用独立临时子目录，避免文件扫描互相串扰
                File(workDir(), procId).apply { mkdirs() }
            }

            val stem = if (vaultId != null) "$vaultId.%(title).50s" else "%(title).70s"
            val before = outDir.listFiles()?.map { it.name }?.toHashSet() ?: HashSet()

            if (vaultId != null) {
                emit(Event.Log("直下私密空间（不进相册/下载目录）"))
            }

            // 两套格式策略：
            //   preferBest = true  → 谁码率高用谁（X 的高码率常常只在 HLS 里）
            //   preferBest = false → 只选非 m3u8 单文件，牺牲码率换稳定
            fun buildRequest(preferBest: Boolean): YoutubeDLRequest =
                YoutubeDLRequest(url).apply {
                    addOption("-o", File(outDir, "$stem.%(ext)s").absolutePath)

                    if (preferBest) {
                        addOption("-f", "bv*+ba/b")
                    } else {
                        addOption(
                            "-f",
                            "bv*[protocol^=http]+ba[protocol^=http]/b[protocol^=http]/bv*+ba/b"
                        )
                    }

                    addOption("--no-mtime")
                    addOption("--no-playlist")
                    addOption("--no-warnings")
                    addOption("--merge-output-format", "mp4")
                    addOption("--hls-prefer-ffmpeg")
                    addOption("--concurrent-fragments", "8")
                    addOption("--buffer-size", "64K")
                    addOption("--retries", "10")
                    addOption("--fragment-retries", "20")
                    addOption("--socket-timeout", "30")
                    addOption("--extractor-retries", "3")

                    if (!referer.isNullOrBlank()) {
                        addOption("--add-header", "Referer:$referer")
                        addOption("--add-header", "Origin:${originOf(referer)}")
                    }

                    if (useCookies) {
                        val cf = CookieStore.file(applicationContext)
                        if (cf.isFile) addOption("--cookies", cf.absolutePath)
                    }
                }

            // 没有 ffmpeg 时走这条：画面、声音各下一遍，回来用系统 MediaMuxer 合并。
            // 不传 --merge-output-format / --hls-prefer-ffmpeg，那两个选项没有 ffmpeg 只会报错。
            fun buildStreamRequest(kind: String): YoutubeDLRequest =
                YoutubeDLRequest(url).apply {
                    val tag = if (kind == "v") "v" else "a"
                    addOption("-o", File(outDir, "$stem.$tag.%(ext)s").absolutePath)
                    addOption(
                        "-f",
                        if (kind == "v") {
                            "bv*[protocol^=http]/bv*/b[protocol^=http]/b"
                        } else {
                            "ba[protocol^=http]/ba/b"
                        }
                    )
                    addOption("--no-mtime")
                    addOption("--no-playlist")
                    addOption("--no-warnings")
                    addOption("--concurrent-fragments", "8")
                    addOption("--buffer-size", "64K")
                    addOption("--retries", "10")
                    addOption("--fragment-retries", "20")
                    addOption("--socket-timeout", "30")
                    addOption("--extractor-retries", "3")

                    if (!referer.isNullOrBlank()) {
                        addOption("--add-header", "Referer:$referer")
                        addOption("--add-header", "Origin:${originOf(referer)}")
                    }
                    if (useCookies) {
                        val cf = CookieStore.file(applicationContext)
                        if (cf.isFile) addOption("--cookies", cf.absolutePath)
                    }
                }

            // 兜底：只要一个自带声音的单文件（画质低一点，但一定能播）
            fun buildSimpleRequest(): YoutubeDLRequest =
                YoutubeDLRequest(url).apply {
                    addOption("-o", File(outDir, "$stem.%(ext)s").absolutePath)
                    addOption("-f", "b[protocol^=http]/b")
                    addOption("--no-mtime")
                    addOption("--no-playlist")
                    addOption("--no-warnings")
                    addOption("--retries", "10")
                    addOption("--socket-timeout", "30")

                    if (!referer.isNullOrBlank()) {
                        addOption("--add-header", "Referer:$referer")
                        addOption("--add-header", "Origin:${originOf(referer)}")
                    }
                    if (useCookies) {
                        val cf = CookieStore.file(applicationContext)
                        if (cf.isFile) addOption("--cookies", cf.absolutePath)
                    }
                }

            fun freshFiles(): List<File> = (outDir.listFiles() ?: emptyArray())
                .filter { it.isFile && it.length() > 0 && it.name !in before }
                .filter { vaultId == null || it.name.startsWith("$vaultId.") }
                .filter { !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }

            if (useCookies) {
                val summary = CookieStore.summary(applicationContext)
                if (summary == "未导入") {
                    emit(
                        Event.Log(
                            "⚠ 没带 cookies —— X 会把请求当访客，直接返回「没有视频」。" +
                                "先进「浏览器嗅探」打开 x.com 登录一次即可自动同步。"
                        )
                    )
                } else {
                    emit(Event.Log("带上 cookies：$summary"))
                }
            }

            val dlLine = Regex("""^\[download]\s*(.+)""")
            var lastEmit = 0L
            var lastError = ""

            fun handleLine(progress: Float, eta: Long, line: String?) {
                if (line.isNullOrBlank()) return
                val clean = line.trim()
                val detail = dlLine.find(clean)?.groupValues?.getOrNull(1)?.trim() ?: ""

                if (clean.contains("ERROR", ignoreCase = true)) lastError = clean
                if (detail.isEmpty()) emit(Event.Log(clean.take(180)))

                if (progress >= 0f) {
                    val now = System.currentTimeMillis()
                    if (now - lastEmit > 300) {
                        lastEmit = now
                        emit(Event.Progress(url, progress, eta, detail))
                        updateNotification(progress, hint, detail)
                    }
                } else if (detail.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    if (now - lastEmit > 800) {
                        lastEmit = now
                        emit(Event.Progress(url, -1f, -1, detail))
                    }
                }
            }


            // X / Telegram / 单文件直链：先走纯 Kotlin 直连快通道（跳过 Python/yt-dlp 启动 + 4~6 路并发 Range）
            var finalFile: File? = if (!isCustomSite) {
                fastNativeDownload(task, outDir, vaultId, before, procId, { t -> stage(t) }) { p, eta, line ->
                    handleLine(p, eta, line)
                }
            } else {
                null
            }

            if (finalFile == null) {
                stage("探测 ffmpeg")
                val ffmpeg = withTimeoutOrNull(12_000) {
                    withContext(Dispatchers.IO) { FfmpegCheck.status(applicationContext) }
                } ?: FfmpegCheck.Status(false, FfmpegCheck.pageSize(), "探测超时（12s）")
                if (!ffmpeg.usable) {
                    emit(Event.Log("ffmpeg 不可用（本机页大小 ${ffmpeg.pageSize}）：${ffmpeg.reason.take(170)}"))
                    emit(Event.Log("这一单改走「画面/声音分开下 + 本机合并」，不需要 ffmpeg"))
                }

                finalFile = if (isCustomSite) {
                // video.example.com 是纯前端站，yt-dlp 永远 Unsupported URL，直接走专用通道
                stage("video.example.com 专用通道")
                webViewMutex.withLock {
                    customDownload(url, outDir, vaultId, before, procId) { p, eta, line ->
                        handleLine(p, eta, line)
                    }
                }
            } else if (ffmpeg.usable) {
                stage("yt-dlp 开始解析并下载")
                var run = runYtDlp(buildRequest(true), procId) { p, eta, line ->
                    handleLine(p, eta, line)
                }

                // 最高画质那路是 HLS 分片，断流就换单文件重来 —— 宁可码率低点也要下完
                if (run.exitCode != 0 && needsMp4Fallback(lastError.ifBlank { run.error })) {
                    emit(Event.Log("最高画质走的是 HLS 分片，断流了。改用单文件 mp4 重试…"))
                    if (vaultId != null) {
                        if (activeWorkers.get() <= 1) VaultStore.cleanPartials(applicationContext)
                    } else {
                        MediaExport.cleanWorkDir(outDir)
                    }
                    lastEmit = 0L

                    run = runYtDlp(buildRequest(false), procId) { p, eta, line ->
                        handleLine(p, eta, line)
                    }
                }

                if (run.error.isNotBlank() && lastError.isBlank()) lastError = run.error
                emit(Event.Log("yt-dlp 退出码 = ${run.exitCode}"))
                freshFiles().maxByOrNull { it.length() }
            } else {
                // ---- 没有 ffmpeg：画面/声音分开下 + MediaMuxer 合流
                stage("下载画面流")
                val vRes = runYtDlp(buildStreamRequest("v"), procId) { p, eta, line ->
                    handleLine(p, eta, line)
                }
                if (vRes.error.isNotBlank() && lastError.isBlank()) lastError = vRes.error
                emit(Event.Log("画面流退出码 = ${vRes.exitCode}"))

                val vPart = freshFiles().filter { it.name.contains(".v.") }.maxByOrNull { it.length() }

                // 画面文件里已经有音轨（bv* 回落到了 b），就不用再下一遍声音
                val vHasAudio = vPart != null && Mp4Mux.hasAudio(vPart)
                var aPart: File? = null
                if (vPart != null && !vHasAudio) {
                    stage("下载声音流")
                    val aRes = runYtDlp(buildStreamRequest("a"), procId) { p, eta, line ->
                        handleLine(p, eta, line)
                    }
                    if (aRes.error.isNotBlank() && lastError.isBlank()) lastError = aRes.error
                    emit(Event.Log("声音流退出码 = ${aRes.exitCode}"))
                    aPart = freshFiles().filter { it.name.contains(".a.") }.maxByOrNull { it.length() }
                }

                if (vPart == null) {
                    emit(Event.Log("两遍都没拿到画面，这条大概被限流了"))
                    null
                } else {
                    val baseName = vPart.name.substringBefore(".v.")
                    if (vHasAudio) {
                        val dst = File(outDir, "$baseName.${vPart.extension}")
                        if (vPart.renameTo(dst)) dst else vPart
                    } else if (aPart != null) {
                        val dst = File(outDir, "$baseName.mp4")
                        emit(
                            Event.Log(
                                "画面 ${humanSize(vPart.length())} + 声音 ${humanSize(aPart.length())}，本机合并中…"
                            )
                        )
                        stage("本机合并中")
                        val r = Mp4Mux.mux(vPart, aPart, dst)
                        if (r.ok) {
                            emit(Event.Log("已合并成一个 mp4（${humanSize(dst.length())}）"))
                            runCatching { vPart.delete() }
                            runCatching { aPart.delete() }
                            dst
                        } else {
                            emit(Event.Log("本机合并失败：${r.message}。退回带声音的单文件…"))
                            runYtDlp(buildSimpleRequest(), procId) { p, eta, line ->
                                handleLine(p, eta, line)
                            }
                            freshFiles()
                                .filter { !it.name.contains(".v.") && !it.name.contains(".a.") }
                                .maxByOrNull { it.length() }
                        }
                    } else {
                        emit(Event.Log("这条只有画面、没有独立音轨，直接用画面文件"))
                        vPart
                    }
                }
            }
            }

            // 页面型站点（video.example.com 这类）：HTML 里一个直链都没有，全是 JS 现拼的，
            // yt-dlp 的 generic 提取器只能报 Unsupported URL。
            // 兜底顺序：先扒页面源码找流地址（快），再起不可见 WebView 真跑一遍（慢但通用）。
            if (finalFile == null) {
                val sniffed = withTimeoutOrNull(90_000) {
                    webViewMutex.withLock {
                        sniffFallback(url, outDir, vaultId, before, procId, { t -> stage(t) }) { p, eta, line ->
                            handleLine(p, eta, line)
                        }
                    }
                }
                if (sniffed == null) stage("嗅探超时（90s），放弃这一条")
                finalFile = sniffed
            }

            if (finalFile == null) {
                val raw = lastError.trim()
                emit(
                    Event.Failed(
                        if (raw.isNotBlank()) friendlyError(raw, useCookies)
                        else "这一条没产出文件（可能被拦了）"
                    )
                )
                HistoryStore.markStatus(applicationContext, url, HistoryStore.STATUS_FAILED)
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
                val item = VaultStore.register(applicationContext, vaultId, finalFile, shownName)
                vaulted = true

                emit(Event.Log("已存入私密空间（${item.sizeText()}）"))
                emit(Event.Log("这里看不到：去左下角「🔒 私密」"))
            } else {
                outUri = MediaExport.toDownloads(applicationContext, finalFile)
                if (outUri != null) {
                    emit(Event.Log("已存到 下载/VidSave"))
                } else {
                    emit(Event.Log("落到下载目录失败，文件还在：${finalFile.absolutePath}"))
                }
            }

            HistoryStore.markStatus(
                applicationContext,
                url,
                HistoryStore.STATUS_DONE,
                fileName = shownName,
                sizeBytes = sizeBytes
            )

            emit(
                Event.Done(
                    fileName = shownName,
                    galleryUri = outUri?.toString(),
                    sizeBytes = sizeBytes,
                    mime = outMime,
                    vaulted = vaulted
                )
            )
            emit(Event.Log("耗时 ${(System.currentTimeMillis() - started) / 1000} 秒"))

            // 私密模式下文件就是数据本体，不能删；公开模式才是搬运完清理中转文件与任务临时目录
            if (!vaulted) {
                runCatching { finalFile.delete() }
                if (vaultId == null) runCatching { outDir.deleteRecursively() }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            HistoryStore.markStatus(applicationContext, url, HistoryStore.STATUS_FAILED)
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "download failed", e)
            HistoryStore.markStatus(applicationContext, url, HistoryStore.STATUS_FAILED)
            emit(Event.Failed(friendlyError(e.message ?: e.javaClass.simpleName, useCookies)))
        }
    }

    /**
     * Telegram 频道链接：先把帖子列出来，带视频的逐条排进队列，
     * 每条交给 yt-dlp 的 `telegram:embed`（它能下 `t.me/<频道>/<帖子号>` 这条公开帖）。
     */
    /**
     * X / Telegram / 直链 MP4 原生快通道：
     * 跳过 Python yt-dlp 启动，直接用纯 Kotlin 提取最高码率 MP4 + 4~6 路 Range 并发下载。
     * 任何无法直连的情况（18+ 需登录、多视频、超大文件未内嵌等）返回 null，无缝回落到 yt-dlp。
     */
    private suspend fun fastNativeDownload(
        task: Task,
        outDir: File,
        vaultId: String?,
        before: Set<String>,
        procId: String,
        stage: (String) -> Unit,
        onLine: (Float, Long, String?) -> Unit
    ): File? {
        val url = task.url
        val resolved = when {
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
                FastExtractors.extractXPost(url)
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
        emit(Event.Log("直连快通道命中，开始并发下载…"))
        val file = httpFetch(found, outDir, base, before, procId, onLine) ?: return null
        val checked = validateMedia(file)
        if (checked != null) return checked
        emit(Event.Log("直连快通道未通过三道关校验，自动回落 yt-dlp…"))
        return null
    }

    private suspend fun expandTelegramChannel(originalUrl: String, channel: String) {
        emit(Event.Log("Telegram 频道：$channel，开始列历史帖子…"))
        emit(Event.Log("只支持开着网页预览的公开频道；私密频道 / 群组列不出东西"))
        updateNotification(-1f, "列 Telegram 频道历史…")

        val posts = TelegramChannel.collect(channel) { emit(Event.Log(it)) }
        if (posts.isEmpty()) {
            HistoryStore.markStatus(applicationContext, originalUrl, HistoryStore.STATUS_FAILED)
            emit(Event.Failed("这个频道列不出帖子（私密频道、关了网页预览，或者没挂代理）"))
            return
        }

        val videos = posts.filter { it.hasVideo }
        emit(Event.Log("共 ${posts.size} 条帖子，带视频 ${videos.size} 条"))
        if (videos.isEmpty()) {
            HistoryStore.markStatus(applicationContext, originalUrl, HistoryStore.STATUS_DONE)
            emit(Event.Failed("这个频道最近的帖子里没有视频"))
            return
        }

        videos.forEach { queue.add(Task(url = it.url, hint = "TG $channel/${it.id}", directUrl = it.videoUrl)) }
        HistoryStore.markStatus(applicationContext, originalUrl, HistoryStore.STATUS_DONE)
        emit(Event.Queued(queue.size))
        emit(Event.Log("已入队 ${videos.size} 条，启用 $MAX_CONCURRENT_TASKS 路并发下载"))
        launchWorkersIfNeeded()
    }


    /**
     * 是不是「HLS 分片这条路走不通」，值得换成单文件再试一次。
     */
    private fun needsMp4Fallback(err: String): Boolean {
        val e = err.lowercase()
        return e.contains("connection abort") ||
            e.contains("unable to download video data") ||
            e.contains("did not get any data blocks") ||
            e.contains("fragment") ||
            e.contains("timed out")
    }

    /**
     * 把 yt-dlp 的英文报错翻成人话，并且直接告诉用户下一步该干什么。
     *
     * [hadCookies] 表示这次有没有把 cookies 交给 yt-dlp，用来区分
     * 「本来就该带却没带」和「带了还是不行」。
     */
    private fun friendlyError(raw: String, hadCookies: Boolean): String = when {
        raw.contains("No video could be found", ignoreCase = true) ->
            if (hadCookies) {
                "带了登录态还是摸不到视频。多半是 cookies 过期了 —— 回「浏览器嗅探」里打开 x.com " +
                    "重新登录一次会自动同步；也可能这条推文本身就没有视频。"
            } else {
                "这条推文被 X 标成了敏感内容或年龄限制，访客身份只会拿到一个占位符（TweetTombstone），" +
                    "拿不到视频流。普通公开视频访客是能下的，这类不行 —— 去「Cookies」导入登录态即可。"
            }

        raw.contains("Software caused connection abort", ignoreCase = true) ||
            raw.contains("unable to download video data", ignoreCase = true) ->
            "下载被中途掐断了（网络掉线，或者 X 的 CDN 限流）。检查 VPN 是否稳定后重试；" +
                "如果反复在同一个位置断，多半是那条线路到 X 的 CDN 不稳。"

        raw.contains("Did not get any data blocks", ignoreCase = true) ->
            "HLS 分片一个都没下下来。已经优先走 mp4 直连了，还报这个说明 CDN 那边直接拒了。"

        raw.contains("Unable to download JSON metadata", ignoreCase = true) ->
            "抓不到推文数据，可能被限流或网络断了。等两分钟再试，或者换嗅探通道。"

        raw.contains("timed out", ignoreCase = true) || raw.contains("timeout", ignoreCase = true) ->
            "网络超时。X 必须走代理，检查 VPN 是不是全局模式（分流模式常常把 yt-dlp 漏掉）。"

        raw.contains("HTTP Error 429", ignoreCase = true) ->
            "被 X 限流了（429）。等几分钟，或者直接用嗅探通道。"

        raw.contains("HTTP Error 403", ignoreCase = true) ->
            "被拒（403）。多半是缺登录态，或者这条推文有访问限制。"

        raw.contains("HTTP Error 404", ignoreCase = true) ->
            "404，推文可能被删了或者链接不对。"

        raw.contains("Sign in to confirm", ignoreCase = true) ->
            "平台要求登录。去「Cookies」导入登录态。"

        raw.contains("Unsupported URL", ignoreCase = true) ->
            "yt-dlp 不认这个页面，内置浏览器也没嗅到视频流。先在「浏览器嗅探」里打开一次，" +
                "确认视频能正常播放再回来下载。"

        raw.contains("ffmpeg", ignoreCase = true) && raw.contains("not", ignoreCase = true) ->
            "这台机的 ffmpeg 二进制跑不起来，所以 yt-dlp 没法自己合并。启动时已经自动切到" +
                "「分开下 + 本机合并」了；如果还看到这句，把主页左上角那行「合并✗」截图发我。"

        else -> raw
    }

    // ---------------------------------------------------------------- 嗅探兜底

    /** yt-dlp 一次执行的结局：不抛异常，错误原文留给上层判断 */
    private data class YtRun(val exitCode: Int, val error: String)

    /**
     * 包一层 execute：youtubedl-android 在退出码 > 0 时**直接抛 YoutubeDLException**。
     * 一旦抛出去，runOne 立刻跳到 catch，后面所有兜底（换单文件、扒页面、WebView 嗅探、
     * 本机合并）全都不会执行 —— video.example.com 那次「3 秒就报 Unsupported URL」就是这么来的。
     * 所以这里把异常收成返回值，只有「用户主动取消」继续往上抛。
     */
    private fun runYtDlp(
        request: YoutubeDLRequest,
        procId: String = PROCESS_ID,
        onLine: (Float, Long, String?) -> Unit
    ): YtRun {
        activeProcs.add(procId)
        return try {
            val r = YoutubeDL.getInstance().execute(request, procId) { p, eta, line ->
                onLine(p, eta, line)
            }
            YtRun(r.exitCode, "")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: YoutubeDL.CanceledException) {
            throw kotlinx.coroutines.CancellationException("已取消")
        } catch (t: Throwable) {
            YtRun(1, t.message ?: t.javaClass.simpleName)
        } finally {
            activeProcs.remove(procId)
        }
    }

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
        onStage: (String) -> Unit,
        onLine: (Float, Long, String?) -> Unit
    ): File? {
        onStage("扒页面源码找流地址")
        emit(Event.Log("页面里没有现成直链，先扒源码找流地址…"))
        val page = runCatching { PageSniffer.fetch(applicationContext, url) }
            .onFailure { Log.w(TAG, "page sniff failed", it) }
            .getOrNull()

        val pageHit = page?.hit
        if (pageHit != null) {
            emit(Event.Log("源码里找到（${page?.note ?: ""}）：${pageHit.url.take(150)}"))
            return downloadSniffed(pageHit, outDir, vaultId, before, procId, onLine)
        }
        emit(Event.Log("源码没扒到（${page?.note ?: "抓不到页面"}），改用内置浏览器嗅…"))
        onStage("内置浏览器嗅探中")

        val outcome = runCatching { WebViewExtractor.extract(applicationContext, url) }
            .onFailure { Log.w(TAG, "webview extract failed", it) }
            .getOrNull()

        val found = outcome?.found
        if (found == null) {
            emit(Event.Log("内置浏览器也没拿到：${outcome?.message ?: "调用异常"}"))
            outcome?.requests?.take(8)?.forEach { emit(Event.Log("  · ${it.take(150)}")) }
            return null
        }

        emit(Event.Log("嗅到媒体地址（${outcome?.message ?: ""}）：${found.url.take(150)}"))
        return downloadSniffed(found, outDir, vaultId, before, procId, onLine)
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
        onLine: (Float, Long, String?) -> Unit
    ): File? {
        val rawTitle = found.title?.takeIf { it.isNotBlank() }
            ?: urlIdOf(found.referer ?: found.url)
        val title = sanitizeName(rawTitle)
        val base = if (vaultId != null) "$vaultId.$title" else title

        // 播放列表可能没有 .m3u8 后缀（带签名的裸地址），按响应体判断才靠谱
        val head = peek(found.url, found.referer, found.cookie)
        val isPlaylist = found.url.contains(".m3u8", true) || head?.startsWith("#EXTM3U") == true
        val playlist = if (isPlaylist) found.url else probePlaylist(found.url, found.referer, found.cookie)

        if (!isPlaylist && playlist == null && looksLikeSegment(found.url)) {
            emit(Event.Log("只嗅到单个分片（${found.url.takeLast(60)}），推不出播放列表，放弃"))
            return null
        }

        val got = when {
            playlist != null -> downloadHls(found.copy(url = playlist), outDir, base, before, procId, onLine)
            else -> httpFetch(found, outDir, base, before, procId, onLine)
        }
        return validateMedia(got)
    }

    /** HLS：交给 yt-dlp 拼分片，没有 ffmpeg 时落 .ts，再由本机重封装成 mp4 */
    private fun downloadHls(
        found: WebViewExtractor.Found,
        outDir: File,
        base: String,
        before: Set<String>,
        procId: String,
        onLine: (Float, Long, String?) -> Unit
    ): File? {
        emit(Event.Log("走 HLS：交给 yt-dlp 拼分片…"))
        val req = YoutubeDLRequest(found.url).apply {
            addOption("-o", File(outDir, "$base.%(ext)s").absolutePath)
            addOption("-f", "b")
            if (!FfmpegCheck.status(applicationContext).usable) {
                addOption("--hls-prefer-native")
            }
            addOption("--no-mtime")
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--concurrent-fragments", "8")
            addOption("--fragment-retries", "20")
            addOption("--buffer-size", "64K")
            addOption("--retries", "10")
            addOption("--socket-timeout", "30")

            found.referer?.let {
                addOption("--add-header", "Referer:$it")
                addOption("--add-header", "Origin:${originOf(it)}")
            }
            found.cookie?.let { addOption("--add-header", "Cookie:$it") }
        }
        val res = runYtDlp(req, procId) { p, eta, line ->
            onLine(p, eta, line)
        }
        emit(Event.Log("HLS 退出码 = ${res.exitCode}"))

        val got = pickNew(outDir, before)
        // yt-dlp 失败时会把已经收到的分片留在磁盘上。以前不管退出码直接 pickNew，
        // 于是 6KB 的残片被当成成品写进私密空间。现在残片一律丢弃。
        if (res.exitCode != 0) {
            val keep = got != null && got.length() >= MIN_PLAUSIBLE_BYTES
            if (!keep) {
                val what = got?.let { "${it.name}（${humanSize(it.length())}）" } ?: "没有产物"
                emit(Event.Log("下载没走完，丢弃残片：$what"))
                got?.let { runCatching { it.delete() } }
                return null
            }
            emit(Event.Log("退出码非 0，但产物有 ${humanSize(got!!.length())}，继续校验"))
        }
        return maybeRemuxTs(got, outDir, base)
    }

    /**
     * 直链下载。关键在**下之前先看头几个字节**：
     * 这类站的 CDN 在没有有效 Referer/Cookie 时会回一个 200 的 HTML 拦截页，
     * 长度几十 KB。以前直接写盘，就成了「77KB 的 .mp4」，播放器报解密失败。
     */
    private data class DirectMeta(val total: Long, val acceptRanges: Boolean, val contentType: String)

    private fun probeDirectMeta(found: WebViewExtractor.Found): DirectMeta? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = (java.net.URL(found.url).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                connectTimeout = 8_000
                readTimeout = 8_000
                browserize(found.referer, found.cookie)
            }
            if (conn.responseCode !in 200..299) return null
            val total = conn.contentLengthLong
            val ar = (conn.getHeaderField("Accept-Ranges") ?: "").contains("bytes", ignoreCase = true)
            val ctype = (conn.contentType ?: "").lowercase()
            DirectMeta(total, ar, ctype)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private suspend fun httpFetchParallel(
        found: WebViewExtractor.Found,
        out: File,
        total: Long,
        workers: Int,
        onLine: (Float, Long, String?) -> Unit
    ): Boolean = coroutineScope {
        val partSize = (total + workers - 1) / workers
        val doneBytes = AtomicLong(0L)
        val startedMs = System.currentTimeMillis()
        val lastEmitMs = AtomicLong(0L)
        val headerChecked = AtomicBoolean(false)
        val headerBadReason = java.util.concurrent.atomic.AtomicReference<String?>(null)

        RandomAccessFile(out, "rw").use { raf ->
            raf.setLength(total)
            val channel = raf.channel
            val jobs = (0 until workers).map { idx ->
                val start = idx * partSize
                val end = minOf(total - 1, start + partSize - 1)
                async(Dispatchers.IO) {
                    if (start > end) return@async true
                    var conn: java.net.HttpURLConnection? = null
                    try {
                        conn = (java.net.URL(found.url).openConnection() as java.net.HttpURLConnection).apply {
                            instanceFollowRedirects = true
                            connectTimeout = 20_000
                            readTimeout = 30_000
                            browserize(found.referer, found.cookie)
                            setRequestProperty("Range", "bytes=$start-$end")
                        }
                        if (conn.responseCode != 206) return@async false
                        conn.inputStream.use { ins ->
                            val buf = ByteArray(128 * 1024)
                            var pos = start
                            var firstChunk = (idx == 0)
                            while (pos <= end && headerBadReason.get() == null) {
                                val want = minOf(buf.size.toLong(), end - pos + 1).toInt()
                                val n = ins.read(buf, 0, want)
                                if (n <= 0) break
                                if (firstChunk) {
                                    firstChunk = false
                                    val head = buf.copyOf(minOf(n, 64))
                                    val ascii = String(head, Charsets.ISO_8859_1)
                                    when {
                                        ascii.startsWith("#EXTM3U") -> headerBadReason.compareAndSet(null, "M3U8")
                                        isTextual(head) -> headerBadReason.compareAndSet(null, "TEXT:${ascii.replace(Regex("\\s+"), " ").take(90)}")
                                        !looksLikeMedia(head) -> headerBadReason.compareAndSet(null, "HEX:${hexOf(head, 12)}")
                                    }
                                    headerChecked.set(true)
                                    if (headerBadReason.get() != null) return@async false
                                }
                                val bb = ByteBuffer.wrap(buf, 0, n)
                                while (bb.hasRemaining()) {
                                    pos += channel.write(bb, pos)
                                }
                                val done = doneBytes.addAndGet(n.toLong())
                                val now = System.currentTimeMillis()
                                val prev = lastEmitMs.get()
                                if (now - prev > 350 && lastEmitMs.compareAndSet(prev, now)) {
                                    val elapsedSec = maxOf(0.2, (now - startedMs) / 1000.0)
                                    val speed = maxOf(1.0, done / elapsedSec)
                                    val eta = ((total - done) / speed).toLong().coerceAtLeast(0L)
                                    onLine(done * 100f / total, eta, "${humanSize(done)} / ${humanSize(total)}")
                                }
                            }
                            pos > end
                        }
                    } catch (_: Throwable) {
                        false
                    } finally {
                        runCatching { conn?.disconnect() }
                    }
                }
            }
            val allOk = jobs.awaitAll().all { it }
            allOk && headerChecked.get() && headerBadReason.get() == null && doneBytes.get() >= total
        }
    }

    private suspend fun httpFetch(
        found: WebViewExtractor.Found,
        outDir: File,
        base: String,
        before: Set<String>,
        procId: String,
        onLine: (Float, Long, String?) -> Unit
    ): File? {
        // 大于 2MB 且支持 Range 的直链，按体积自动启用 4~6 路并发分片拉取
        val meta = probeDirectMeta(found)
        if (meta != null && meta.acceptRanges && meta.total >= 2L * 1024 * 1024) {
            val workers = if (meta.total >= 4L * 1024 * 1024) 6 else 4
            val out = File(outDir, "$base.${extFor(meta.contentType, found.url)}")
            emit(Event.Log("直链支持断点续传（${humanSize(meta.total)}），启用 $workers 路并发下载…"))
            val ok = runCatching { httpFetchParallel(found, out, meta.total, workers, onLine) }.getOrDefault(false)
            if (ok && out.length() > 0L) {
                emit(Event.Log("直链并发下完（${humanSize(out.length())}）"))
                return out
            }
            runCatching { out.delete() }
            emit(Event.Log("并发分片未通过，自动回落单连接直链下载…"))
        }

        var conn: java.net.HttpURLConnection? = null
        try {
            conn = (java.net.URL(found.url).openConnection() as java.net.HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20_000
                readTimeout = 30_000
                browserize(found.referer, found.cookie)
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                emit(Event.Log("直链返回 HTTP $code（可能被防盗链挡了）"))
                return null
            }

            val ctype = (conn.contentType ?: "").lowercase()
            val out = File(outDir, "$base.${extFor(ctype, found.url)}")
            val total = conn.contentLengthLong
            val startedMs = System.currentTimeMillis()
            var earlyReject: String? = null
            var redirectedToHls = false

            conn.inputStream.use { ins ->
                BufferedOutputStream(java.io.FileOutputStream(out), 256 * 1024).use { fos ->
                    val buf = ByteArray(128 * 1024)
                    var done = 0L
                    var lastEmit = 0L
                    var first = true
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        if (first) {
                            first = false
                            val h = buf.copyOf(minOf(n, 64))
                            val ascii = String(h, Charsets.ISO_8859_1)
                            if (ascii.startsWith("#EXTM3U")) {
                                redirectedToHls = true
                                break
                            }
                            if (isTextual(h)) {
                                earlyReject = "拿到的不是视频而是网页（已拦截）：${ascii.replace(Regex("\\s+"), " ").take(90)}"
                                break
                            }
                            if (!looksLikeMedia(h)) {
                                earlyReject = "文件头不认识（${hexOf(h, 12)}），按失败处理"
                                break
                            }
                        }
                        fos.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 350) {
                            lastEmit = now
                            val pct = if (total > 0) done * 100f / total else -1f
                            val elapsedSec = maxOf(0.2, (now - startedMs) / 1000.0)
                            val speed = maxOf(1.0, done / elapsedSec)
                            val eta = if (total > 0) ((total - done) / speed).toLong().coerceAtLeast(0L) else -1L
                            onLine(
                                pct, eta,
                                "${humanSize(done)} / ${if (total > 0) humanSize(total) else "?"}"
                            )
                        }
                    }
                }
            }

            if (redirectedToHls) {
                runCatching { out.delete() }
                emit(Event.Log("这个地址返回的是播放列表，改走 HLS"))
                return downloadHls(found, outDir, base, before, procId, onLine)
            }
            if (earlyReject != null) {
                runCatching { out.delete() }
                emit(Event.Log(earlyReject!!))
                return null
            }

            if (out.length() <= 0L) {
                runCatching { out.delete() }
                emit(Event.Log("直链下下来是空文件"))
                return null
            }

            emit(Event.Log("直链下完（${humanSize(out.length())}）"))
            return out
        } catch (t: Throwable) {
            Log.w(TAG, "direct fetch failed", t)
            emit(Event.Log("直链下载失败：${t.javaClass.simpleName}: ${t.message ?: ""}"))
            return null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun isTextual(head: ByteArray): Boolean {
        var i = 0
        while (i < head.size && (head[i] == 0x20.toByte() || head[i] == 0x0A.toByte() ||
                head[i] == 0x0D.toByte() || head[i] == 0x09.toByte())
        ) i++
        if (i >= head.size) return true
        val c = head[i].toInt().toChar()
        return c == '<' || c == '{' || c == '[' || c == '#'
    }

    private fun looksLikeMedia(head: ByteArray): Boolean {
        fun b(i: Int) = head[i].toInt() and 0xFF
        if (head.size < 4) return false
        if (b(0) == 0x1A && b(1) == 0x45 && b(2) == 0xDF && b(3) == 0xA3) return true // webm/mkv
        if (b(0) == 0x46 && b(1) == 0x4C && b(2) == 0x56) return true                  // FLV
        if (b(0) == 0x47) return true                                                  // MPEG-TS
        if (b(0) == 0x4F && b(1) == 0x67 && b(2) == 0x67 && b(3) == 0x53) return true   // OggS
        if (head.size >= 8 && b(4) == 0x66 && b(5) == 0x74 && b(6) == 0x79 && b(7) == 0x70) {
            return true                                                                // ftyp
        }
        return false
    }

    private fun hexOf(head: ByteArray, n: Int): String =
        head.take(n).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    /**
     * 下完再验一遍。三道关，过不了就删：
     *  1. 有没有音视频轨（挡 HTML 拦截页、空壳）
     *  2. 体积是不是小得像碎片（挡「只下到一个 HLS 分片」）
     *  3. 时长读得出时是不是太短（挡「能解码但只有 1 秒」）
     */
    private fun validateMedia(f: File?): File? {
        if (f == null) return null
        val size = f.length()
        val info = Mp4Mux.inspect(f)
        if (!info.hasVideo && !info.hasAudio) {
            emit(Event.Log("${f.name} 里没有音视频轨（${humanSize(size)}），已删除"))
            runCatching { f.delete() }
            return null
        }
        if (size < MIN_PLAUSIBLE_BYTES) {
            emit(
                Event.Log(
                    "${f.name} 只有 ${humanSize(size)}，是下载中断留下的分片，已删除"
                )
            )
            runCatching { f.delete() }
            return null
        }
        val secs = info.durationSeconds
        if (secs >= 0.0 && secs < MIN_PLAUSIBLE_SECONDS) {
            emit(
                Event.Log(
                    "${f.name} 只有 ${String.format("%.1f", secs)} 秒（${humanSize(size)}），是碎片，已删除"
                )
            )
            runCatching { f.delete() }
            return null
        }
        return f
    }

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
                val head = peek(c, referer, cookie)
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
            emit(Event.Log("从地址推出了播放列表：${winner.take(130)}"))
        }
        winner
    }

    private fun peek(url: String, referer: String?, cookie: String?): String? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 8_000
                readTimeout = 8_000
                browserize(referer, cookie)
                setRequestProperty("Range", "bytes=0-2047")
            }
            if (conn.responseCode !in 200..299) return null
            val buf = ByteArray(2048)
            val n = conn.inputStream.use { it.read(buf) }
            if (n <= 0) null else String(buf, 0, n, Charsets.ISO_8859_1)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun pickNew(outDir: File, before: Set<String>, ext: String? = null): File? =
        (outDir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.length() > 0 && it.name !in before }
            .filter { !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
            .filter { ext == null || it.extension.equals(ext, true) }
            .maxByOrNull { it.length() }

    /** 没有 ffmpeg 时 HLS 只能落成 .ts，这里顺手重封装成 mp4 */
    private fun maybeRemuxTs(f: File?, outDir: File, base: String): File? {
        if (f == null) return null
        if (!f.extension.equals("ts", true)) return f

        val dst = File(outDir, "$base.mp4")
        emit(Event.Log("HLS 落的是 TS 分片，正在重封装成 mp4…"))
        val r = Mp4Mux.remuxToMp4(f, dst)
        return if (r.ok) {
            emit(Event.Log("重封装完成（${humanSize(dst.length())}）"))
            runCatching { f.delete() }
            dst
        } else {
            emit(Event.Log("重封装失败：${r.message}，先保留 TS 原文件"))
            f
        }
    }

    private fun extFor(ctype: String, url: String): String {
        when {
            ctype.contains("video/mp4") -> return "mp4"
            ctype.contains("video/webm") -> return "webm"
            ctype.contains("quicktime") -> return "mov"
            ctype.contains("audio/mp4") -> return "m4a"
            ctype.contains("audio/mpeg") -> return "mp3"
            ctype.contains("mpegts") || ctype.contains("mp2t") -> return "ts"
        }
        val path = url.substringBefore('?').lowercase()
        val e = path.substringAfterLast('.', "")
        return if (e in setOf("mp4", "webm", "mov", "m4a", "mp3", "ts", "mkv", "flv")) e else "mp4"
    }

    private fun urlIdOf(url: String): String {
        val path = runCatching { java.net.URI(url).path }.getOrNull() ?: url
        val seg = path.trimEnd('/').substringAfterLast('/')
        return seg.ifBlank { "video" }
    }

    private fun sanitizeName(raw: String): String {
        val s = raw.replace(Regex("""[\\/:*?"<>|\n\r\t]"""), "_").trim().trim('.')
        return s.take(80).ifBlank { "video" }
    }

    private fun workDir(): File {
        val base = getExternalFilesDir(null) ?: filesDir
        return File(base, "work").apply { mkdirs() }
    }

    private fun originOf(referer: String): String = runCatching {
        val u = java.net.URI(referer)
        "${u.scheme}://${u.host}"
    }.getOrDefault(referer)

    /**
     * 补齐浏览器会发的头。
     *
     * Cloudflare 挡在 CDN 前面时，只带 UA/Referer 经常还是 401；
     * `Sec-Fetch-*` 是 fetch 必带的，按真实关系算 same-origin / cross-site ——
     * 值写错反而更可疑，所以只分这两种。
     */
    private fun java.net.HttpURLConnection.browserize(referer: String?, cookie: String?) {
        setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        )
        setRequestProperty("Accept", "*/*")
        setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        referer?.let {
            setRequestProperty("Referer", it)
            setRequestProperty("Origin", originOf(it))
            val refHost = runCatching { java.net.URI(it).host ?: "" }.getOrDefault("")
            val selfHost = runCatching { java.net.URI(url.toString()).host ?: "" }.getOrDefault("")
            setRequestProperty(
                "Sec-Fetch-Site",
                if (refHost.isNotBlank() && refHost.equals(selfHost, true)) "same-origin" else "cross-site"
            )
            setRequestProperty("Sec-Fetch-Mode", "cors")
            setRequestProperty("Sec-Fetch-Dest", "empty")
        }
        cookie?.let { setRequestProperty("Cookie", it) }
    }

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024)
        bytes >= 1024 -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    // ---------------------------------------------------------------- 通知

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "视频下载",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "下载进度"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(title: String, progress: Float): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VidSave")
            .setContentText(title)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)

        if (progress > 0f) {
            builder.setProgress(100, progress.toInt().coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun startForegroundCompat(text: String) {
        val n = buildNotification(text, 0f)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "startForeground failed", e)
        }
    }

    private fun updateNotification(progress: Float, hint: String?, detail: String = "") {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val pending = queue.size
        val suffix = if (pending > 0) "  (队列 $pending)" else ""
        val body = detail.ifBlank { hint ?: "" }

        val text = if (progress >= 0f) {
            "${progress.toInt()}%  $body$suffix".trim()
        } else {
            "$body$suffix".trim()
        }

        runCatching { nm.notify(NOTIF_ID, buildNotification(text, progress)) }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun stopSelfSafely() {
        runCatching { stopSelf() }
    }

    private fun emit(e: Event) {
        events.tryEmit(e)
    }
}
