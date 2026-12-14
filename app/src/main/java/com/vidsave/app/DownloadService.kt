package com.vidsave.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.vidsave.app.util.DownloadEngine
import com.vidsave.app.util.DownloadQueue
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.HlsDownloader
import com.vidsave.app.util.LinkParser
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.VaultStore
import com.vidsave.app.util.YtDlpRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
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
        private const val LEGACY_CHANNEL_ID = "vidsave_download"
        private const val CHANNEL_ID = "vidsave_download_v2"
        private const val NOTIF_ID = 41
        internal const val QUEUE_STORE_FILE = "download_queue.json"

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
        private const val EXTRA_VAULT_ID = "extra_vault_id"
        private const val EXTRA_TASK_ID = "extra_task_id"
        private const val EXTRA_BATCH_ADDED = "extra_batch_added"
        private const val EXTRA_BATCH_IDS = "extra_batch_ids"
        private const val EXTRA_RESUMED_IDS = "extra_resumed_ids"
        private const val EXTRA_TRACKED_START = "extra_tracked_start"

        const val MAX_CONCURRENT_TASKS = 3
        private const val WAKELOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 30L * 60L * 1000L
        private const val NOTIF_THROTTLE_MS = 1200L

        @Volatile
        private var liveInstance: DownloadService? = null

        /** 已发出前台启动但尚未被 onStartCommand 消费的计数，保护新入队任务不被旧实例 onDestroy 误暂停 */
        private val pendingStartCount = AtomicInteger(0)
        private val terminalCleanupMutex = Mutex()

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

        fun start(
            context: Context,
            url: String,
            referer: String? = null,
            useCookies: Boolean = false,
            hint: String? = null,
            vaultId: String? = null
        ): Boolean {
            val i = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TRACKED_START, true)
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_REFERER, referer)
                putExtra(EXTRA_COOKIES, useCookies)
                putExtra(EXTRA_TITLE, hint)
                if (!vaultId.isNullOrBlank()) putExtra(EXTRA_VAULT_ID, vaultId)
            }
            pendingStartCount.incrementAndGet()
            val ok = startForegroundServiceCompat(context, i)
            if (!ok) {
                pendingStartCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                val msg = "系统限制后台启动下载服务，请回到应用重试"
                recordLog(msg)
                events.tryEmit(Event.Log(msg))
            }
            return ok
        }

        /**
         * 单条同步入队并走受 pendingStartCount 保护的 ACTION_START_BATCH 唤醒服务：
         * 保留既有 vaultId / hlsCacheDirName，消除异步入队与服务退场/清盘竞态。
         */
        fun enqueueAndStartSingle(
            context: Context,
            url: String,
            referer: String?,
            useCookies: Boolean,
            hint: String?,
            directUrl: String? = null,
            vaultId: String? = null,
            hlsCacheDirName: String? = null
        ): Boolean {
            val normalized = LinkParser.normalize(url).ifBlank { url }
            if (normalized.isBlank()) return false
            pendingStartCount.incrementAndGet()
            var handedOff = false
            try {
                val newTask = queue.enqueue(
                    url = normalized,
                    referer = referer,
                    useCookies = useCookies,
                    hint = hint,
                    directUrl = directUrl,
                    vaultId = vaultId,
                    hlsCacheDirName = hlsCacheDirName
                )
                val i = Intent(context, DownloadService::class.java).apply {
                    action = ACTION_START_BATCH
                    putExtra(EXTRA_TRACKED_START, true)
                    putExtra(EXTRA_BATCH_ADDED, 1)
                    putExtra(EXTRA_BATCH_IDS, intArrayOf(newTask.id))
                }
                if (startForegroundServiceCompat(context, i)) {
                    handedOff = true
                    return true
                }
                if (queue.stateOf(newTask.id) == DownloadQueue.State.QUEUED) {
                    queue.cancel(newTask.id)
                    queue.clearCancelled(newTask.id)
                }
                val msg = "系统限制后台启动下载服务，请回到应用重试"
                recordLog(msg)
                events.tryEmit(Event.Log(msg))
                return false
            } finally {
                if (!handedOff) {
                    pendingStartCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                }
            }
        }

        /**
         * 后台清理被「清除已结束」移出队列的 FAILED 条目残片与 `.hls_cache_*`，
         * 自动过滤仍被队列其他条目引用的 vaultId / hlsCacheDirName / 公开工作目录。
         */
        fun cleanupRemovedFailedTasks(context: Context, removed: List<DownloadQueue.Entry>) {
            val failedTasks = removed
                .filter { it.state == DownloadQueue.State.FAILED }
                .map { it.task }
            if (failedTasks.isEmpty()) return

            val remaining = queue.snapshot()
            val refVaultIds = remaining.mapNotNull { it.task.vaultId?.takeIf(String::isNotBlank) }.toHashSet()
            val refCacheDirs = remaining.mapNotNull { it.task.hlsCacheDirName?.takeIf(String::isNotBlank) }.toHashSet()
            val refPublicWorkDirs = remaining
                .filter { it.task.vaultId.isNullOrBlank() }
                .map { DownloadEngine.stableWorkDirName(it.task.url, it.task.directUrl) }
                .toHashSet()

            val toClean = ArrayList<DownloadQueue.Task>()
            val orphanVaultCachesOnly = ArrayList<String>()
            for (t in failedTasks) {
                val origVaultId = t.vaultId?.takeIf { it.isNotBlank() }
                val origCacheDir = t.hlsCacheDirName?.takeIf { it.isNotBlank() }
                if (origVaultId == null) {
                    if (DownloadEngine.stableWorkDirName(t.url, t.directUrl) in refPublicWorkDirs) continue
                    val safeCache = origCacheDir?.takeIf { it !in refCacheDirs }
                    toClean.add(t.copy(hlsCacheDirName = safeCache))
                } else {
                    val safeVault = origVaultId.takeIf { it !in refVaultIds }
                    val safeCache = origCacheDir?.takeIf { it !in refCacheDirs }
                    if (safeVault != null) {
                        toClean.add(t.copy(vaultId = safeVault, hlsCacheDirName = safeCache))
                    } else if (safeCache != null) {
                        // vaultId 仍被活跃条目引用时，仅定向清掉不再被引用的私密 .hls_cache_*，避免误按公开目录清理
                        orphanVaultCachesOnly.add(safeCache)
                    }
                }
            }
            if (toClean.isEmpty() && orphanVaultCachesOnly.isEmpty()) return

            val appCtx = context.applicationContext
            val cleanupScope = runCatching { App.instance.io }.getOrElse { CoroutineScope(Dispatchers.IO) }
            if (orphanVaultCachesOnly.isNotEmpty()) {
                cleanupScope.launch(Dispatchers.IO) {
                    terminalCleanupMutex.withLock {
                        val vaultDir = VaultStore.dir(appCtx)
                        orphanVaultCachesOnly.forEach { dirName ->
                            runCatching { HlsDownloader.clearCacheByDirName(vaultDir, dirName) }
                        }
                    }
                }
            }
            if (toClean.isEmpty()) return

            val svc = liveInstance
            if (svc != null && svc.tryLaunchPausedCleanup(toClean, clearRunner = false, markHistoryFailed = false)) {
                return
            }

            cleanupScope.launch(Dispatchers.IO) {
                terminalCleanupMutex.withLock {
                    val engine = DownloadEngine(
                        context = appCtx,
                        queue = queue,
                        runner = YtDlpRunner(appCtx),
                        host = object : DownloadEngine.Host {
                            override fun log(text: String) {}
                            override fun progress(url: String, percent: Float, eta: Long, detail: String) {}
                            override fun done(fileName: String, galleryUri: String?, sizeBytes: Long, mime: String, vaulted: Boolean) {}
                            override fun failed(message: String) {}
                            override fun queued(remaining: Int) {}
                            override fun updateNotification(progress: Float, hint: String?, detail: String) {}
                            override fun launchWorkers() {}
                            override fun activeWorkers(): Int = 0
                        }
                    )
                    toClean.forEach { task ->
                        runCatching { engine.cleanupPausedCancelled(task, markHistoryFailed = false) }
                            .onFailure { Log.w(TAG, "cleanupRemovedFailedTasks failed", it) }
                    }
                }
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
            // 先挂起在途启动保护计数，防止退场中的旧实例 onDestroy() 在入队后把新 QUEUED 误翻为 PAUSED
            pendingStartCount.incrementAndGet()
            var handedOff = false
            try {
                val activeKeys = activeDedupKeys()
                val pausedByKey = HashMap<String, DownloadQueue.Entry>()
                queue.snapshot().forEach { entry ->
                    if (entry.state == DownloadQueue.State.PAUSED) {
                        pausedByKey.putIfAbsent(LinkParser.dedupKey(entry.task.url), entry)
                    }
                }
                val toEnqueue = ArrayList<DownloadQueue.Task>(items.size)
                val resumedIds = ArrayList<Int>()
                items.forEach { item ->
                    val normalized = LinkParser.normalize(item.url)
                    if (normalized.isBlank()) return@forEach
                    val dedupKey = LinkParser.dedupKey(normalized)
                    if ((dedupKey to null) in activeKeys) return@forEach
                    val paused = pausedByKey.remove(dedupKey)
                    if (paused != null && queue.resume(paused.id)) {
                        activeKeys.add(dedupKey to null)
                        resumedIds.add(paused.id)
                    } else if (activeKeys.add(dedupKey to null)) {
                        toEnqueue += DownloadQueue.Task(
                            id = 0,
                            url = normalized,
                            referer = item.referer?.takeIf { it.isNotBlank() },
                            useCookies = item.useCookies,
                            hint = item.hint?.takeIf { it.isNotBlank() }
                        )
                    }
                }
                val addedEntries = queue.enqueueBatch(toEnqueue)
                val added = addedEntries.size
                if (added == 0 && resumedIds.isEmpty() && !queue.hasWork()) return
                val i = Intent(context, DownloadService::class.java).apply {
                    action = ACTION_START_BATCH
                    putExtra(EXTRA_TRACKED_START, true)
                    putExtra(EXTRA_BATCH_ADDED, added)
                    if (addedEntries.isNotEmpty()) {
                        putExtra(EXTRA_BATCH_IDS, addedEntries.map { it.id }.toIntArray())
                    }
                    if (resumedIds.isNotEmpty()) {
                        putExtra(EXTRA_RESUMED_IDS, resumedIds.toIntArray())
                    }
                }
                if (startForegroundServiceCompat(context, i)) {
                    handedOff = true
                } else {
                    addedEntries.forEach { queue.pause(it.id) }
                    resumedIds.forEach { queue.pause(it) }
                    val msg = "系统限制后台启动下载服务，请回到应用重试"
                    recordLog(msg)
                    events.tryEmit(Event.Log(msg))
                }
            } finally {
                if (!handedOff) {
                    pendingStartCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                }
            }
        }

        fun cancel(context: Context) {
            val svc = liveInstance
            if (svc != null) {
                svc.handleCancel()
                return
            }
            val sent = runCatching {
                context.startService(
                    Intent(context, DownloadService::class.java).apply { action = ACTION_CANCEL }
                )
            }.isSuccess
            if (!sent) {
                val snapshotBefore = queue.snapshot()
                queue.cancelAll()
                snapshotBefore.forEach { queue.clearCancelled(it.id) }
                recordLog("已请求中断，队列也清空了")
                events.tryEmit(Event.Log("已请求中断，队列也清空了"))
            }
        }

        fun pauseTask(context: Context, taskId: Int) {
            val svc = liveInstance
            if (svc != null) {
                svc.handlePauseTask(taskId)
                return
            }
            val sent = runCatching {
                context.startService(
                    Intent(context, DownloadService::class.java).apply {
                        action = ACTION_PAUSE
                        putExtra(EXTRA_TASK_ID, taskId)
                    }
                )
            }.isSuccess
            if (!sent && taskId > 0 && queue.pause(taskId)) {
                recordLog("已暂停这一条（断点保留）")
                events.tryEmit(Event.Log("已暂停这一条（断点保留）"))
            }
        }

        fun resumeTask(context: Context, taskId: Int) {
            val i = Intent(context, DownloadService::class.java).apply {
                action = ACTION_RESUME
                putExtra(EXTRA_TRACKED_START, true)
                putExtra(EXTRA_TASK_ID, taskId)
            }
            pendingStartCount.incrementAndGet()
            if (!startForegroundServiceCompat(context, i)) {
                pendingStartCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                val msg = "系统限制后台启动下载服务，请回到应用重试"
                recordLog(msg)
                events.tryEmit(Event.Log(msg))
            }
        }

        private fun startForegroundServiceCompat(context: Context, intent: Intent): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "startForegroundService failed", e)
                false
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

        private fun findPausedTaskByUrl(normalizedUrl: String): DownloadQueue.Entry? {
            val key = LinkParser.dedupKey(normalizedUrl)
            return queue.snapshot().firstOrNull { entry ->
                entry.state == DownloadQueue.State.PAUSED &&
                    LinkParser.dedupKey(entry.task.url) == key
            }
        }

        fun cancelTask(context: Context, taskId: Int) {
            val svc = liveInstance
            if (svc != null) {
                svc.handleCancelTask(taskId)
                return
            }
            val sent = runCatching {
                context.startService(
                    Intent(context, DownloadService::class.java).apply {
                        action = ACTION_CANCEL_TASK
                        putExtra(EXTRA_TASK_ID, taskId)
                    }
                )
            }.isSuccess
            if (!sent && taskId > 0 && queue.cancel(taskId)) {
                queue.clearCancelled(taskId)
                recordLog("已取消这一条")
                events.tryEmit(Event.Log("已取消这一条"))
            }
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
    private val inFlightTaskJobs = ConcurrentHashMap<Int, MutableList<Job>>()
    private val cancelledTaskSnapshots = ConcurrentHashMap<Int, DownloadQueue.Task>()
    private val cleanupMutex = Mutex()
    private val activeWorkers = AtomicInteger(0)
    private val workerLock = Any()
    private val powerLockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile
    private var lastPowerLockAcquiredAtMs = 0L

    @Volatile
    private var destroyed = false

    @Volatile
    private var timedOut = false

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
        timedOut = false
        liveInstance = this
        // 幂等兜底：正常冷启动已由 App.onCreate() 提前挂载并恢复队列，此处防止测试直接启动 Service 时未挂载且不覆盖已恢复队列
        queue.attachPersistence(File(filesDir, QUEUE_STORE_FILE))
        val restoredCount = queue.restorePersisted()
        if (restoredCount > 0) {
            emit(Event.Log("已恢复上次未完成的 $restoredCount 个下载任务"))
        }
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
        scope.launch(Dispatchers.IO) {
            runCatching { engine.cleanStaleWorkDirs() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (runCatching { intent?.getBooleanExtra(EXTRA_TRACKED_START, false) == true }.getOrDefault(false)) {
            pendingStartCount.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
        // 修复 onTimeout() 置 destroyed=true 后系统复用同一 Service 实例导致 launchWorkersIfNeeded() 永久拦截
        synchronized(workerLock) {
            destroyed = false
            timedOut = false
        }
        when (intent?.action) {
            ACTION_CANCEL -> {
                handleCancel(startId)
                return START_NOT_STICKY
            }

            ACTION_PAUSE -> {
                val id = intent.getIntExtra(EXTRA_TASK_ID, -1)
                handlePauseTask(id, startId)
                return START_NOT_STICKY
            }

            ACTION_RESUME -> {
                val id = intent.getIntExtra(EXTRA_TASK_ID, -1)
                synchronized(workerLock) {
                    lastStartId = startId
                    if (id > 0 && queue.resume(id)) {
                        runner.clearCancelled(DownloadEngine.procIdOf(id))
                        if (!startForegroundCompat("继续下载…")) return START_NOT_STICKY
                        emit(Event.Log("已继续这一条"))
                        launchWorkersIfNeeded()
                        if (activeWorkers.get() == 0 && !queue.hasWork()) {
                            releasePowerLocks()
                            stopForegroundCompat()
                            stopSelfSafely(startId)
                        }
                    } else {
                        finishIfIdleOrKeepForeground(startId)
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_CANCEL_TASK -> {
                val id = intent.getIntExtra(EXTRA_TASK_ID, -1)
                handleCancelTask(id, startId)
                return START_NOT_STICKY
            }

            ACTION_START_BATCH -> {
                val added = intent.getIntExtra(EXTRA_BATCH_ADDED, 0)
                val batchIds = intent.getIntArrayExtra(EXTRA_BATCH_IDS)
                val resumedIds = intent.getIntArrayExtra(EXTRA_RESUMED_IDS)
                val resumedCount = resumedIds?.size ?: 0

                synchronized(workerLock) {
                    lastStartId = startId
                    // 兜底恢复被前一个退场实例（如 onTimeout）误暂停的同批新任务
                    batchIds?.forEach { id ->
                        if (queue.stateOf(id) == DownloadQueue.State.PAUSED) {
                            queue.resume(id)
                        }
                    }
                    resumedIds?.forEach { id ->
                        if (queue.stateOf(id) == DownloadQueue.State.PAUSED) {
                            queue.resume(id)
                        }
                        runner.clearCancelled(DownloadEngine.procIdOf(id))
                    }
                    if (!queue.hasWork() && activeWorkers.get() == 0) {
                        finishIfIdleOrKeepForeground(startId)
                        return START_NOT_STICKY
                    }
                    val firstStart = activeWorkers.get() == 0 && queue.runningCount() == 0
                    val countForNotif = if (added + resumedCount > 0) added + resumedCount else queue.queuedCount()
                    val fgOk = startForegroundCompat(
                        if (firstStart) "准备批量下载（$countForNotif 个）…" else "并发下载中（队列 ${queue.queuedCount()}）"
                    )
                    if (!fgOk) return START_NOT_STICKY
                    if (resumedCount > 0) {
                        emit(Event.Log("已恢复 $resumedCount 个暂停任务"))
                    }
                    if (added > 0 || resumedCount > 0) {
                        emit(Event.Queued(queue.queuedCount()))
                    }
                    if (added > 0) {
                        emit(Event.Log("已批量入队 $added 个任务（待处理 ${queue.queuedCount()} 个，最多 ${queue.maxConcurrent} 路并发）"))
                    }
                    val queuedTasks = buildList {
                        batchIds?.forEach { id -> queue.entryOf(id)?.task?.let { add(it) } }
                        resumedIds?.forEach { id -> queue.entryOf(id)?.task?.let { add(it) } }
                    }
                    if (queuedTasks.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) {
                            queuedTasks.forEach { task ->
                                val st = queue.stateOf(task.id)
                                if (st == DownloadQueue.State.QUEUED || st == DownloadQueue.State.RUNNING) {
                                    runCatching {
                                        HistoryStore.markStatusIfExists(
                                            context = applicationContext,
                                            url = task.url,
                                            status = HistoryStore.STATUS_DOWNLOADING,
                                            pageUrl = task.referer
                                        )
                                    }
                                }
                            }
                        }
                    }
                    launchWorkersIfNeeded()
                    if (activeWorkers.get() == 0 && !queue.hasWork()) {
                        releasePowerLocks()
                        stopForegroundCompat()
                        stopSelfSafely(startId)
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val url = LinkParser.normalize(intent.getStringExtra(EXTRA_URL).orEmpty())
                synchronized(workerLock) {
                    lastStartId = startId
                    if (url.isBlank()) {
                        finishIfIdleOrKeepForeground(startId)
                        return START_NOT_STICKY
                    }

                    if ((LinkParser.dedupKey(url) to null) in activeDedupKeys()) {
                        if (!startForegroundCompat("并发下载中（队列 ${queue.queuedCount()}）")) {
                            return START_NOT_STICKY
                        }
                        emit(Event.Log("该链接已在队列或下载中，已跳过重复入队"))
                        launchWorkersIfNeeded()
                        if (activeWorkers.get() == 0 && !queue.hasWork()) {
                            releasePowerLocks()
                            stopForegroundCompat()
                            stopSelfSafely(startId)
                        }
                        return START_NOT_STICKY
                    }

                    val paused = findPausedTaskByUrl(url)
                    if (paused != null && queue.resume(paused.id)) {
                        runner.clearCancelled(DownloadEngine.procIdOf(paused.id))
                        if (!startForegroundCompat("继续下载…")) return START_NOT_STICKY
                        emit(Event.Log("该链接已有暂停任务，已直接继续下载"))
                        launchWorkersIfNeeded()
                        if (activeWorkers.get() == 0 && !queue.hasWork()) {
                            releasePowerLocks()
                            stopForegroundCompat()
                            stopSelfSafely(startId)
                        }
                        return START_NOT_STICKY
                    }

                    val referer = intent.getStringExtra(EXTRA_REFERER)
                    val enqueuedTask = queue.enqueue(
                        url = url,
                        referer = referer,
                        useCookies = intent.getBooleanExtra(EXTRA_COOKIES, false),
                        hint = intent.getStringExtra(EXTRA_TITLE),
                        vaultId = intent.getStringExtra(EXTRA_VAULT_ID)?.takeIf { it.isNotBlank() }
                    )

                    val firstStart = activeWorkers.get() == 0 && queue.runningCount() == 0
                    val fgOk = startForegroundCompat(
                        if (firstStart) "准备中…" else "并发下载中（队列 ${queue.queuedCount()}）"
                    )
                    if (!fgOk) return START_NOT_STICKY
                    emit(Event.Queued(queue.queuedCount()))
                    if (!firstStart) {
                        emit(Event.Log("已入队（待处理 ${queue.queuedCount()} 个，最多 ${queue.maxConcurrent} 路并发）"))
                    }
                    val enqueuedTaskId = enqueuedTask.id
                    scope.launch(Dispatchers.IO) {
                        val st = queue.stateOf(enqueuedTaskId)
                        if (st == DownloadQueue.State.QUEUED || st == DownloadQueue.State.RUNNING) {
                            runCatching {
                                HistoryStore.markStatusIfExists(
                                    context = applicationContext,
                                    url = url,
                                    status = HistoryStore.STATUS_DOWNLOADING,
                                    pageUrl = referer
                                )
                            }
                        }
                    }
                    launchWorkersIfNeeded()
                    if (activeWorkers.get() == 0 && !queue.hasWork()) {
                        releasePowerLocks()
                        stopForegroundCompat()
                        stopSelfSafely(startId)
                    }
                }
                return START_NOT_STICKY
            }

            else -> {
                synchronized(workerLock) {
                    lastStartId = startId
                    finishIfIdleOrKeepForeground(startId)
                }
                return START_NOT_STICKY
            }
        }
    }

    private fun finishIfIdleOrKeepForeground(startId: Int) {
        if (activeWorkers.get() == 0 && !queue.hasWork()) {
            if (startForegroundCompat("准备中…")) {
                stopForegroundCompat()
                stopSelfSafely(startId)
            }
        } else {
            startForegroundCompat("并发下载中（队列 ${queue.queuedCount()}）")
        }
    }

    internal fun handleCancel(startId: Int? = null) {
        synchronized(workerLock) {
            if (startId != null) lastStartId = startId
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
                if (::runner.isInitialized) runner.clearCancelled(DownloadEngine.procIdOf(it))
            }
            if (::runner.isInitialized) runner.killAll()
            val jobs = HashSet<Job>(taskJobs.values).apply {
                inFlightTaskJobs.values.forEach { addAll(it) }
            }
            jobs.forEach { it.cancel() }
            val waitJobsForPaused = pausedWithoutJob.flatMap { entry ->
                inFlightTaskJobs[entry.id]?.toList().orEmpty()
            }
            launchPausedCleanup(pausedWithoutJob.map { it.task }, waitForJobs = waitJobsForPaused)
            emit(Event.Log("已请求中断，队列也清空了"))
            if (activeWorkers.get() == 0) releasePowerLocks()
            stopForegroundCompat()
            stopSelfSafely(startId ?: lastStartId.takeIf { it > 0 })
        }
    }

    internal fun handlePauseTask(id: Int, startId: Int? = null) {
        synchronized(workerLock) {
            if (startId != null) lastStartId = startId
            if (id > 0 && queue.pause(id)) {
                if (::runner.isInitialized) runner.kill(DownloadEngine.procIdOf(id))
                taskJobs[id]?.cancel()
                emit(Event.Log("已暂停这一条（断点保留）"))
                if (queue.runningCount() == 0) {
                    updateNotification(-1f, "已暂停", "")
                }
            }
            if (activeWorkers.get() == 0 && !queue.hasWork()) {
                releasePowerLocks()
                stopForegroundCompat()
                stopSelfSafely(lastStartId.takeIf { it > 0 })
            }
        }
    }

    internal fun handleCancelTask(id: Int, startId: Int? = null) {
        synchronized(workerLock) {
            if (startId != null) lastStartId = startId
            val entryBefore = if (id > 0) queue.entryOf(id) else null
            if (id > 0 && queue.cancel(id)) {
                if (::runner.isInitialized) runner.kill(DownloadEngine.procIdOf(id))
                val runningJob = taskJobs[id]
                if (runningJob != null) {
                    if (entryBefore != null) {
                        cancelledTaskSnapshots[id] = entryBefore.task
                    }
                    runningJob.cancel()
                } else if (entryBefore?.state == DownloadQueue.State.PAUSED && ::engine.isInitialized) {
                    val waitJobs = inFlightTaskJobs[id]?.toList().orEmpty()
                    launchPausedCleanup(listOf(entryBefore.task), waitForJobs = waitJobs)
                } else {
                    queue.clearCancelled(id)
                    if (::runner.isInitialized) runner.clearCancelled(DownloadEngine.procIdOf(id))
                }
                emit(Event.Log("已取消这一条"))
            }
            if (activeWorkers.get() == 0 && !queue.hasWork()) {
                releasePowerLocks()
                stopForegroundCompat()
                stopSelfSafely(lastStartId.takeIf { it > 0 })
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        synchronized(workerLock) {
            destroyed = true
            timedOut = true
            queue.pauseAllActive()
            if (::runner.isInitialized) {
                runCatching { runner.killAll() }
            }
            val jobs = taskJobs.values.toList()
            jobs.forEach { it.cancel() }
            emit(Event.Log("前台下载已达系统时长上限，活跃任务已自动暂停（断点保留）"))
            releasePowerLocks()
            runCatching { stopForeground(STOP_FOREGROUND_DETACH) }
            val nm = notifManager ?: getSystemService(NotificationManager::class.java)?.also { notifManager = it }
            val open = openPendingIntent ?: PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            ).also { openPendingIntent = it }
            val timeoutNotif = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("VidSave")
                .setContentText("后台下载超时已暂停，打开应用继续")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setOngoing(false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build()
            synchronized(notifLock) {
                lastNotifAtMs = 0L
                lastNotifText = ""
                lastNotifPct = Int.MIN_VALUE
            }
            runCatching { nm?.notify(NOTIF_ID, timeoutNotif) }
            stopSelfSafely(startId)
        }
    }

    override fun onDestroy() {
        synchronized(workerLock) {
            destroyed = true
            if (liveInstance === this) {
                liveInstance = null
            }
            if (::runner.isInitialized) {
                runCatching { runner.killAll() }
            }
            if (pendingStartCount.get() > 0) {
                // 有新一批启动请求在途，仅暂停运行中任务，保留新入队的 QUEUED 任务给新实例接管
                queue.pauseAllRunning()
            } else {
                queue.pauseAllActive()
            }
            val jobs = HashSet<Job>(taskJobs.values).apply {
                inFlightTaskJobs.values.forEach { addAll(it) }
            }
            jobs.forEach { it.cancel() }
            inFlightTaskJobs.clear()
            activeWorkers.set(0)
            releasePowerLocks()
            if (!timedOut) {
                synchronized(notifLock) {
                    runCatching { notifManager?.cancel(NOTIF_ID) }
                    lastNotifAtMs = 0L
                    lastNotifText = ""
                    lastNotifPct = Int.MIN_VALUE
                }
            }
        }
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
                val prevJob = taskJobs[task.id]
                val released = AtomicBoolean(false)
                lateinit var job: Job
                job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        // 若同任务旧协程仍在暂停/超时退场，串行等待其刷盘与释放进程后再启动，避免并发踩踏断点文件
                        if (prevJob != null && prevJob.isActive) {
                            try {
                                prevJob.join()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                            }
                        }
                        engine.runTask(task)
                    } catch (_: CancellationException) {
                        // 暂停/取消：DownloadEngine 已经写好日志并区分是否清残片
                    } catch (t: Throwable) {
                        Log.e(TAG, "task failed", t)
                    }
                }
                job.invokeOnCompletion {
                    if (released.compareAndSet(false, true)) {
                        val remainingJobs = synchronized(workerLock) {
                            val list = inFlightTaskJobs[task.id]
                            if (list != null) {
                                list.remove(job)
                                if (list.isEmpty()) {
                                    inFlightTaskJobs.remove(task.id)
                                    emptyList()
                                } else {
                                    list.toList()
                                }
                            } else {
                                emptyList()
                            }
                        }
                        val isLatestForTask = taskJobs.remove(task.id, job)
                        val cleanupTask = if (isLatestForTask) cancelledTaskSnapshots.remove(task.id) ?: task else task
                        val alreadyDelivered = ::engine.isInitialized && engine.consumeDelivered(task.id)
                        if (isLatestForTask) {
                            if (!alreadyDelivered && queue.isCancelled(task.id)) {
                                // 关闭「暂停→继续→取消」清盘竞态：等待同任务旧协程全部退场后再串行清残片
                                launchPausedCleanup(
                                    tasks = listOf(cleanupTask),
                                    clearRunner = false,
                                    waitForJobs = remainingJobs
                                )
                            } else {
                                queue.clearCancelled(task.id)
                            }
                            runner.clearCancelled(DownloadEngine.procIdOf(task.id))
                        }
                        activeWorkers.updateAndGet { (it - 1).coerceAtLeast(0) }
                        onWorkerIdle()
                    }
                }
                taskJobs[task.id] = job
                inFlightTaskJobs.getOrPut(task.id) { ArrayList() }.add(job)
                job.start()
            }
            if (activeWorkers.get() > 0) {
                acquirePowerLocks()
            }
        }
    }

    private fun onWorkerIdle() {
        synchronized(workerLock) {
            if (destroyed) {
                if (activeWorkers.get() == 0) releasePowerLocks()
                return
            }
            if (queue.hasWork()) {
                launchWorkersIfNeeded()
                return
            }
            if (activeWorkers.get() > 0) return

            releasePowerLocks()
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
        if (destroyed || !queue.hasWork()) return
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
        renewPowerLocksIfNeeded(now)
        synchronized(notifLock) {
            if (destroyed || !queue.hasWork()) return
            if (text == lastNotifText && pct == lastNotifPct) return
            // 对所有 pct < 100 统一 1200ms 节流，避免 Android NMS 限流丢通知；完成立即放行
            if (lastNotifAtMs > 0L && pct < 100 && now - lastNotifAtMs < NOTIF_THROTTLE_MS) return
            lastNotifAtMs = now
            lastNotifText = text
            lastNotifPct = pct
            runCatching { nm.notify(NOTIF_ID, buildNotification(text, progress)) }
        }
    }

    // ---------------------------------------------------------------- 通知

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = notifManager ?: getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        val ch = NotificationChannel(
            CHANNEL_ID,
            "视频下载",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "下载进度"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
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
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSilent(true)
            .setContentIntent(open)

        if (progress > 0f) {
            builder.setProgress(100, progress.toInt().coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun startForegroundCompat(text: String): Boolean {
        val n = buildNotification(text, 0f)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, n)
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "startForeground failed", e)
            val msg = "无法启动前台下载服务（系统后台限制），请回到应用内重试"
            synchronized(workerLock) {
                destroyed = true
                if (::runner.isInitialized) {
                    runCatching { runner.killAll() }
                }
                val jobs = taskJobs.values.toList()
                jobs.forEach { it.cancel() }
                queue.failAllActive(msg)
                releasePowerLocks()
            }
            emit(Event.Failed(msg))
            stopSelfSafely()
            false
        }
    }

    private fun tryLaunchPausedCleanup(
        tasks: List<DownloadQueue.Task>,
        clearRunner: Boolean = true,
        markHistoryFailed: Boolean = true
    ): Boolean {
        if (!::engine.isInitialized) return false
        launchPausedCleanup(tasks, clearRunner = clearRunner, markHistoryFailed = markHistoryFailed)
        return true
    }

    private fun launchPausedCleanup(
        tasks: List<DownloadQueue.Task>,
        clearRunner: Boolean = true,
        waitForJobs: List<Job> = emptyList(),
        markHistoryFailed: Boolean = true
    ) {
        if (tasks.isEmpty() || !::engine.isInitialized) return
        val cleanupScope = runCatching { App.instance.io }.getOrElse { CoroutineScope(Dispatchers.IO) }
        cleanupScope.launch(Dispatchers.IO) {
            waitForJobs.forEach { job ->
                runCatching { job.join() }
            }
            cleanupMutex.withLock {
                tasks.forEach { task ->
                    if (!engine.isDelivered(task.id)) {
                        runCatching { engine.cleanupPausedCancelled(task, markHistoryFailed = markHistoryFailed) }
                            .onFailure { Log.w(TAG, "cleanupPausedCancelled failed", it) }
                    }
                    queue.clearCancelled(task.id)
                    if (clearRunner && ::runner.isInitialized) {
                        runner.clearCancelled(DownloadEngine.procIdOf(task.id))
                    }
                }
            }
        }
    }

    private fun stopForegroundCompat() {
        synchronized(notifLock) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            runCatching {
                val nm = notifManager ?: getSystemService(NotificationManager::class.java)?.also { notifManager = it }
                nm?.cancel(NOTIF_ID)
            }
            lastNotifAtMs = 0L
            lastNotifText = ""
            lastNotifPct = Int.MIN_VALUE
        }
    }

    private fun renewPowerLocksIfNeeded(nowMs: Long) {
        if (destroyed || activeWorkers.get() <= 0 || !queue.hasWork()) return
        val last = lastPowerLockAcquiredAtMs
        if (last == 0L || nowMs - last >= WAKELOCK_RENEW_INTERVAL_MS) {
            acquirePowerLocks()
        }
    }

    private fun acquirePowerLocks() {
        synchronized(powerLockGuard) {
            runCatching {
                val wl = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VidSave:DownloadWakeLock")
                    ?.apply { setReferenceCounted(false) }
                    ?.also { wakeLock = it }
                wl?.acquire(WAKELOCK_TIMEOUT_MS)
            }.onFailure { Log.w(TAG, "acquire wakeLock failed", it) }
            runCatching {
                val wf = wifiLock ?: (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                    ?.let { wm ->
                        @Suppress("DEPRECATION")
                        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        } else {
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF
                        }
                        wm.createWifiLock(mode, "VidSave:DownloadWifiLock").apply {
                            setReferenceCounted(false)
                        }
                    }
                    ?.also { wifiLock = it }
                if (wf != null && !wf.isHeld) {
                    wf.acquire()
                }
            }.onFailure { Log.w(TAG, "acquire wifiLock failed", it) }
            lastPowerLockAcquiredAtMs = SystemClock.elapsedRealtime()
        }
    }

    private fun releasePowerLocks() {
        synchronized(powerLockGuard) {
            runCatching {
                wakeLock?.let { if (it.isHeld) it.release() }
            }.onFailure { Log.w(TAG, "release wakeLock failed", it) }
            runCatching {
                wifiLock?.let { if (it.isHeld) it.release() }
            }.onFailure { Log.w(TAG, "release wifiLock failed", it) }
            lastPowerLockAcquiredAtMs = 0L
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
