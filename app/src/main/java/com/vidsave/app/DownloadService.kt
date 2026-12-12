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
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.vidsave.app.util.DownloadEngine
import com.vidsave.app.util.DownloadQueue
import com.vidsave.app.util.LinkParser
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.YtDlpRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 前台服务：只保留 Service 生命周期、前台通知、协程作用域与调度。
 *
 * 任务状态机在 [DownloadQueue]，单任务执行流水线在 [DownloadEngine]，
 * yt-dlp 封装在 [YtDlpRunner]。UI 通过 [events] 订阅日志/进度，通过 [queue] 操作单任务。
 */
class DownloadService : Service(), DownloadEngine.Host {


    data class BatchItem(
        val url: String,
        val referer: String? = null,
        val useCookies: Boolean = false,
        val hint: String? = null
    )

    companion object {
        private const val TAG = "VidSave"
        private const val CHANNEL_ID = "vidsave_download"
        private const val NOTIF_ID = 41

        const val ACTION_START = "com.vidsave.app.action.START"
        const val ACTION_START_BATCH = "com.vidsave.app.action.START_BATCH"
        const val ACTION_CANCEL = "com.vidsave.app.action.CANCEL"
        const val ACTION_PAUSE = "com.vidsave.app.action.PAUSE"
        const val ACTION_RESUME = "com.vidsave.app.action.RESUME"
        const val ACTION_CANCEL_TASK = "com.vidsave.app.action.CANCEL_TASK"

        private const val EXTRA_URL = "extra_url"
        private const val EXTRA_REFERER = "extra_referer"
        private const val EXTRA_COOKIES = "extra_cookies"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_TASK_ID = "extra_task_id"
        private const val EXTRA_URLS = "extra_urls"
        private const val EXTRA_REFERERS = "extra_referers"
        private const val EXTRA_COOKIES_ARR = "extra_cookies_arr"
        private const val EXTRA_TITLES = "extra_titles"
        private const val EXTRA_BATCH_ADDED = "extra_batch_added"


        const val MAX_CONCURRENT_TASKS = 3

        /** 全局唯一队列：Service 重启后 UI 仍能看到暂停/已完成的任务 */
        val queue = DownloadQueue(MAX_CONCURRENT_TASKS)

        fun syncMaxConcurrent(context: Context) {
            queue.maxConcurrent = Prefs.maxConcurrentTasks(context)
        }

        val events = MutableSharedFlow<Event>(
            replay = 0,
            extraBufferCapacity = 512,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        data class LogRecord(val seq: Long, val formatted: String)

        private val logLock = Any()
        private val logHistory = ArrayDeque<LogRecord>()
        private var logSeq = 0L
        private val logTimeFmt = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        }

        private fun recordLog(line: String) {
            val stamp = logTimeFmt.get()!!.format(Date())
            synchronized(logLock) {
                logHistory.addLast(LogRecord(++logSeq, "[$stamp] $line"))
                while (logHistory.size > 400) logHistory.removeFirst()
            }
        }

        fun logsAfter(lastSeq: Long): List<LogRecord> = synchronized(logLock) {
            val last = logHistory.peekLast() ?: return emptyList()
            if (last.seq <= lastSeq) return emptyList()
            val rev = ArrayList<LogRecord>()
            val it = logHistory.descendingIterator()
            while (it.hasNext()) {
                val rec = it.next()
                if (rec.seq <= lastSeq) break
                rev.add(rec)
            }
            rev.reverse()
            rev
        }

        fun clearLogs() = synchronized(logLock) {
            logHistory.clear()
        }

        fun isBusy(): Boolean = queue.hasWork()

        fun pendingCount(): Int = queue.queuedCount()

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

        /**
         * 直接在进程内批量入队到 [queue]（对当前处于 QUEUED/RUNNING 的相同 (url, directUrl) 去重跳过），
         * 再仅发一条轻量唤醒 Intent，彻底消除长 URL 塞进 Intent extras 触发 Binder 1MB 超限风险。
         */
        fun startBatch(context: Context, items: List<BatchItem>) {
            if (items.isEmpty()) return
            if (items.size == 1) {
                val it = items[0]
                start(context, it.url, it.referer, it.useCookies, it.hint)
                return
            }
            val activeKeys = activeDedupKeys()
            val toEnqueue = ArrayList<DownloadQueue.Task>(items.size)
            items.forEach { item ->
                val normalized = LinkParser.normalize(item.url)
                if (normalized.isNotBlank() && activeKeys.add(LinkParser.dedupKey(normalized) to null)) {
                    toEnqueue += DownloadQueue.Task(
                        id = 0,
                        url = normalized,
                        referer = item.referer?.takeIf { it.isNotBlank() },
                        useCookies = item.useCookies,
                        hint = item.hint?.takeIf { it.isNotBlank() }
                    )
                }
            }
            val added = queue.enqueueBatch(toEnqueue).size
            if (added == 0 && !queue.hasWork()) return
            val i = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START_BATCH
                putExtra(EXTRA_BATCH_ADDED, added)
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

        fun pauseTask(context: Context, taskId: Int) {
            context.startService(
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_PAUSE
                    putExtra(EXTRA_TASK_ID, taskId)
                }
            )
        }

        fun resumeTask(context: Context, taskId: Int) {
            val i = Intent(context, DownloadService::class.java).apply {
                action = ACTION_RESUME
                putExtra(EXTRA_TASK_ID, taskId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        private fun activeDedupKeys(): HashSet<Pair<String, String?>> {
            val keys = HashSet<Pair<String, String?>>()
            queue.snapshot().forEach { entry ->
                if (entry.state == DownloadQueue.State.QUEUED || entry.state == DownloadQueue.State.RUNNING) {
                    keys.add(LinkParser.dedupKey(entry.task.url) to entry.task.directUrl)
                }
            }
            return keys
        }

        fun cancelTask(context: Context, taskId: Int) {
            context.startService(
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_CANCEL_TASK
                    putExtra(EXTRA_TASK_ID, taskId)
                }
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
    private val taskJobs = ConcurrentHashMap<Int, Job>()
    private val cancelledTaskSnapshots = ConcurrentHashMap<Int, DownloadQueue.Task>()
    private val activeWorkers = AtomicInteger(0)
    private val workerLock = Any()

    @Volatile
    private var destroyed = false

    private var lastStartId = -1

    private lateinit var runner: YtDlpRunner
    private lateinit var engine: DownloadEngine
    private var notifManager: NotificationManager? = null
    private var openPendingIntent: PendingIntent? = null
    private val notifLock = Any()
    private var lastNotifAtMs = 0L
    private var lastNotifText = ""
    private var lastNotifPct = Int.MIN_VALUE

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        notifManager = getSystemService(NotificationManager::class.java)
        openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        ensureChannel()
        runner = YtDlpRunner(applicationContext)
        engine = DownloadEngine(applicationContext, queue, runner, this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                synchronized(workerLock) {
                    lastStartId = startId
                    val snapshotBefore = queue.snapshot()
                    // 与 ACTION_CANCEL_TASK 对齐：凡仍有活跃协程（无论队列处于 RUNNING 还是 PAUSED 退场中），
                    // 统一交给 cancelledTaskSnapshots + invokeOnCompletion 等协程完全退出后再清残片与 tombstone，
                    // 避免提前删 .part 与 finally 刷盘互相踩踏。
                    val entriesWithJob = snapshotBefore.filter { taskJobs.containsKey(it.id) }
                    val pausedWithoutJob = snapshotBefore.filter {
                        !taskJobs.containsKey(it.id) && it.state == DownloadQueue.State.PAUSED
                    }
                    val nonActiveIds = snapshotBefore
                        .filter { !taskJobs.containsKey(it.id) && it.state != DownloadQueue.State.PAUSED }
                        .map { it.id }
                    entriesWithJob.forEach { entry ->
                        cancelledTaskSnapshots[entry.id] = entry.task
                    }
                    queue.cancelAll()
                    nonActiveIds.forEach {
                        queue.clearCancelled(it)
                        runner.clearCancelled(DownloadEngine.procIdOf(it))
                    }
                    runner.killAll()
                    val jobs = taskJobs.values.toList()
                    taskJobs.clear()
                    jobs.forEach { it.cancel() }
                    if (pausedWithoutJob.isNotEmpty()) {
                        val cleanupScope = runCatching { App.instance.io }.getOrElse { CoroutineScope(Dispatchers.IO) }
                        cleanupScope.launch(Dispatchers.IO) {
                            pausedWithoutJob.forEach { entry ->
                                runCatching { engine.cleanupPausedCancelled(entry.task) }
                                    .onFailure { Log.w(TAG, "cleanupPausedCancelled failed", it) }
                                queue.clearCancelled(entry.id)
                                runner.clearCancelled(DownloadEngine.procIdOf(entry.id))
                            }
                        }
                    }
                    emit(Event.Log("已请求中断，队列也清空了"))
                    stopForegroundCompat()
                    stopSelfSafely(startId)
                }
                return START_NOT_STICKY
            }

            ACTION_PAUSE -> {
                val id = intent.getIntExtra(EXTRA_TASK_ID, -1)
                synchronized(workerLock) {
                    lastStartId = startId
                    if (id > 0 && queue.pause(id)) {
                        runner.kill(DownloadEngine.procIdOf(id))
                        taskJobs[id]?.cancel()
                        emit(Event.Log("已暂停这一条（断点保留）"))
                        if (queue.runningCount() == 0) {
                            updateNotification(-1f, "已暂停", "")
                        }
                    }
                    if (activeWorkers.get() == 0 && !queue.hasWork()) {
                        stopForegroundCompat()
                        stopSelfSafely(lastStartId)
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_RESUME -> {
                val id = intent.getIntExtra(EXTRA_TASK_ID, -1)
                synchronized(workerLock) {
                    lastStartId = startId
                    if (id > 0 && queue.resume(id)) {
                        runner.clearCancelled(DownloadEngine.procIdOf(id))
                        startForegroundCompat("继续下载…")
                        emit(Event.Log("已继续这一条"))
                        launchWorkersIfNeeded()
                    } else {
                        if (activeWorkers.get() == 0 && !queue.hasWork()) {
                            startForegroundCompat("准备中…")
                            stopForegroundCompat()
                            stopSelfSafely(startId)
                        } else {
                            startForegroundCompat("并发下载中（队列 ${queue.queuedCount()}）")
                        }
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_CANCEL_TASK -> {
                val id = intent.getIntExtra(EXTRA_TASK_ID, -1)
                synchronized(workerLock) {
                    lastStartId = startId
                    val entryBefore = if (id > 0) queue.entryOf(id) else null
                    if (id > 0 && queue.cancel(id)) {
                        runner.kill(DownloadEngine.procIdOf(id))
                        val runningJob = taskJobs[id]
                        if (runningJob != null) {
                            if (entryBefore != null) {
                                cancelledTaskSnapshots[id] = entryBefore.task
                            }
                            runningJob.cancel()
                        } else if (entryBefore?.state == DownloadQueue.State.PAUSED) {
                            val cleanupScope = runCatching { App.instance.io }.getOrElse { CoroutineScope(Dispatchers.IO) }
                            cleanupScope.launch(Dispatchers.IO) {
                                runCatching { engine.cleanupPausedCancelled(entryBefore.task) }
                                    .onFailure { Log.w(TAG, "cleanupPausedCancelled failed", it) }
                                queue.clearCancelled(id)
                                runner.clearCancelled(DownloadEngine.procIdOf(id))
                            }
                        } else {
                            queue.clearCancelled(id)
                            runner.clearCancelled(DownloadEngine.procIdOf(id))
                        }
                        emit(Event.Log("已取消这一条"))
                    }
                    if (activeWorkers.get() == 0 && !queue.hasWork()) {
                        stopForegroundCompat()
                        stopSelfSafely(lastStartId)
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_START_BATCH -> {
                val urls = intent.getStringArrayListExtra(EXTRA_URLS).orEmpty()
                val referers = if (urls.isNotEmpty()) intent.getStringArrayListExtra(EXTRA_REFERERS).orEmpty() else emptyList()
                val cookiesArr = if (urls.isNotEmpty()) intent.getBooleanArrayExtra(EXTRA_COOKIES_ARR) else null
                val titles = if (urls.isNotEmpty()) intent.getStringArrayListExtra(EXTRA_TITLES).orEmpty() else emptyList()
                var added = intent.getIntExtra(EXTRA_BATCH_ADDED, 0)

                synchronized(workerLock) {
                    lastStartId = startId
                    if (urls.isNotEmpty()) {
                        val activeKeys = activeDedupKeys()
                        val toEnqueue = ArrayList<DownloadQueue.Task>(urls.size)
                        urls.forEachIndexed { idx, rawUrl ->
                            val normalized = LinkParser.normalize(rawUrl)
                            if (normalized.isNotBlank() && activeKeys.add(LinkParser.dedupKey(normalized) to null)) {
                                val ref = referers.getOrNull(idx)?.takeIf { it.isNotBlank() }
                                val ck = cookiesArr?.getOrNull(idx) ?: false
                                val title = titles.getOrNull(idx)?.takeIf { it.isNotBlank() }
                                toEnqueue += DownloadQueue.Task(
                                    id = 0,
                                    url = normalized,
                                    referer = ref,
                                    useCookies = ck,
                                    hint = title
                                )
                            }
                        }
                        added += queue.enqueueBatch(toEnqueue).size
                    }
                    if (added == 0 && !queue.hasWork()) {
                        if (activeWorkers.get() == 0) {
                            startForegroundCompat("准备中…")
                            stopForegroundCompat()
                            stopSelfSafely(startId)
                        } else {
                            startForegroundCompat("并发下载中（队列 ${queue.queuedCount()}）")
                        }
                        return START_NOT_STICKY
                    }
                    val firstStart = activeWorkers.get() == 0 && queue.runningCount() == 0
                    val countForNotif = if (added > 0) added else queue.queuedCount()
                    startForegroundCompat(
                        if (firstStart) "准备批量下载（$countForNotif 个）…" else "并发下载中（队列 ${queue.queuedCount()}）"
                    )
                    if (added > 0) {
                        emit(Event.Queued(queue.queuedCount()))
                        emit(Event.Log("已批量入队 $added 个任务（待处理 ${queue.queuedCount()} 个，最多 ${queue.maxConcurrent} 路并发）"))
                    }
                    launchWorkersIfNeeded()
                }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val url = LinkParser.normalize(intent.getStringExtra(EXTRA_URL).orEmpty())
                synchronized(workerLock) {
                    lastStartId = startId
                    if (url.isBlank()) {
                        if (activeWorkers.get() == 0 && !queue.hasWork()) {
                            startForegroundCompat("准备中…")
                            stopForegroundCompat()
                            stopSelfSafely(startId)
                        } else {
                            startForegroundCompat("并发下载中（队列 ${queue.queuedCount()}）")
                        }
                        return START_NOT_STICKY
                    }

                    if ((LinkParser.dedupKey(url) to null) in activeDedupKeys()) {
                        startForegroundCompat("并发下载中（队列 ${queue.queuedCount()}）")
                        emit(Event.Log("该链接已在队列或下载中，已跳过重复入队"))
                        launchWorkersIfNeeded()
                        if (activeWorkers.get() == 0 && !queue.hasWork()) {
                            stopForegroundCompat()
                            stopSelfSafely(startId)
                        }
                        return START_NOT_STICKY
                    }

                    queue.enqueue(
                        url = url,
                        referer = intent.getStringExtra(EXTRA_REFERER),
                        useCookies = intent.getBooleanExtra(EXTRA_COOKIES, false),
                        hint = intent.getStringExtra(EXTRA_TITLE)
                    )

                    val firstStart = activeWorkers.get() == 0 && queue.runningCount() == 0
                    startForegroundCompat(
                        if (firstStart) "准备中…" else "并发下载中（队列 ${queue.queuedCount()}）"
                    )
                    if (!firstStart) {
                        emit(Event.Queued(queue.queuedCount()))
                        emit(Event.Log("已入队（待处理 ${queue.queuedCount()} 个，最多 ${queue.maxConcurrent} 路并发）"))
                    }
                    launchWorkersIfNeeded()
                }
                return START_NOT_STICKY
            }

            else -> {
                synchronized(workerLock) {
                    lastStartId = startId
                    if (activeWorkers.get() == 0 && !queue.hasWork()) {
                        stopSelfSafely(startId)
                    }
                }
                return START_NOT_STICKY
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        synchronized(workerLock) {
            destroyed = true
            queue.pauseAllRunning()
            if (::runner.isInitialized) {
                runCatching { runner.killAll() }
            }
            val jobs = taskJobs.values.toList()
            taskJobs.clear()
            jobs.forEach { it.cancel() }
            emit(Event.Log("前台下载已达系统时长上限，运行中任务已自动暂停（断点保留）"))
            synchronized(notifLock) { lastNotifAtMs = 0L }
            updateNotification(-1f, "后台下载超时已暂停，打开应用继续", "")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching { stopForeground(STOP_FOREGROUND_DETACH) }
            }
            stopSelfSafely()
        }
    }

    override fun onDestroy() {
        destroyed = true
        if (::runner.isInitialized) {
            runCatching { runner.killAll() }
        }
        queue.pauseAllRunning()
        val jobs = taskJobs.values.toList()
        taskJobs.clear()
        jobs.forEach { it.cancel() }
        activeWorkers.set(0)
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 调度

    private fun launchWorkersIfNeeded() {
        synchronized(workerLock) {
            if (destroyed) return
            queue.maxConcurrent = Prefs.maxConcurrentTasks(this)
            while (activeWorkers.get() < queue.maxConcurrent) {
                val task = queue.takeNext() ?: break
                activeWorkers.incrementAndGet()
                val released = AtomicBoolean(false)
                lateinit var job: Job
                job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        engine.runTask(task)
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // 暂停/取消：DownloadEngine 已经写好日志并区分是否清残片
                    } catch (t: Throwable) {
                        Log.e(TAG, "task failed", t)
                    }
                }
                job.invokeOnCompletion {
                    if (released.compareAndSet(false, true)) {
                        taskJobs.remove(task.id)
                        val cleanupTask = cancelledTaskSnapshots.remove(task.id) ?: task
                        if (queue.isCancelled(task.id)) {
                            // 关闭「暂停退场窗口内点取消导致残片漏清」竞态：
                            // 在清掉 cancelled tombstone 之前，先在 IO 协程补清一次残片
                            val cleanupScope = runCatching { App.instance.io }.getOrElse { CoroutineScope(Dispatchers.IO) }
                            cleanupScope.launch(Dispatchers.IO) {
                                runCatching { engine.cleanupPausedCancelled(cleanupTask) }
                                    .onFailure { Log.w(TAG, "cleanupPausedCancelled failed", it) }
                                queue.clearCancelled(task.id)
                            }
                        } else {
                            queue.clearCancelled(task.id)
                        }
                        runner.clearCancelled(DownloadEngine.procIdOf(task.id))
                        activeWorkers.decrementAndGet()
                        onWorkerIdle()
                    }
                }
                taskJobs[task.id] = job
                job.start()
            }
        }
    }

    private fun onWorkerIdle() {
        synchronized(workerLock) {
            if (destroyed) return
            if (queue.hasWork()) {
                launchWorkersIfNeeded()
                return
            }
            if (activeWorkers.get() > 0) return

            val paused = queue.snapshot().any { it.state == DownloadQueue.State.PAUSED }
            if (paused) {
                emit(Event.Log("队列已暂停，点任务上的「继续」恢复"))
                updateNotification(-1f, "已暂停", "")
            } else {
                emit(Event.Finished)
            }
            stopForegroundCompat()
            stopSelfSafely(lastStartId)
        }
    }

    // ---------------------------------------------------------------- DownloadEngine.Host

    override fun log(text: String) {
        emit(Event.Log(text))
    }

    override fun progress(url: String, percent: Float, eta: Long, detail: String) {
        emit(Event.Progress(url, percent, eta, detail))
    }

    override fun done(fileName: String, galleryUri: String?, sizeBytes: Long, mime: String, vaulted: Boolean) {
        emit(Event.Done(fileName, galleryUri, sizeBytes, mime, vaulted))
    }

    override fun failed(message: String) {
        emit(Event.Failed(message))
    }

    override fun queued(remaining: Int) {
        emit(Event.Queued(remaining))
    }

    override fun launchWorkers() {
        launchWorkersIfNeeded()
    }

    override fun activeWorkers(): Int = activeWorkers.get()

    override fun updateNotification(progress: Float, hint: String?, detail: String) {
        val nm = notifManager ?: getSystemService(NotificationManager::class.java)?.also { notifManager = it } ?: return
        val pending = queue.queuedCount()
        val suffix = if (pending > 0) "  (队列 $pending)" else ""
        val body = detail.ifBlank { hint ?: "" }

        val pct = if (progress > 0f) progress.toInt().coerceIn(0, 100) else -1
        val text = if (progress >= 0f) {
            "${progress.toInt()}%  $body$suffix".trim()
        } else {
            "$body$suffix".trim()
        }

        val now = SystemClock.elapsedRealtime()
        synchronized(notifLock) {
            if (text == lastNotifText && pct == lastNotifPct) return
            // 对所有 pct < 100 统一 500ms 节流，减少 AMS/NMS Binder IPC 与 SystemUI 重绘；完成立即放行
            if (lastNotifAtMs > 0L && pct < 100 && now - lastNotifAtMs < 500L) return
            lastNotifAtMs = now
            lastNotifText = text
            lastNotifPct = pct
        }

        runCatching { nm.notify(NOTIF_ID, buildNotification(text, progress)) }
    }

    // ---------------------------------------------------------------- 通知

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = notifManager ?: getSystemService(NotificationManager::class.java) ?: return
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
        val open = openPendingIntent ?: PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        ).also { openPendingIntent = it }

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

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun stopSelfSafely(startId: Int? = null) {
        runCatching {
            if (startId != null && startId > 0) stopSelf(startId) else stopSelf()
        }
    }

    private fun emit(e: Event) {
        when (e) {
            is Event.Log -> recordLog(e.text)
            is Event.Done -> recordLog(
                if (e.vaulted) "🔒 已加密存入私密空间：${e.fileName}" else "✅ 完成：${e.fileName}"
            )
            is Event.Failed -> recordLog("❌ ${e.message}")
            is Event.Queued -> recordLog("已排队，前面还有 ${e.remaining} 个")
            Event.Finished -> recordLog("队列跑完了")
            is Event.Progress -> Unit
        }
        events.tryEmit(e)
    }
}
