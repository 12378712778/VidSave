package com.vidsave.app.util

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 下载任务队列 + 状态机（纯 JVM，可单测）。
 *
 * 职责：
 * - 维护 `QUEUED / RUNNING / PAUSED / DONE / FAILED` 五态与并发槽位（由 [maxConcurrent] 控制）
 * - 单任务暂停 / 继续 / 取消；取消后留下 tombstone，runner 靠 [isCancelled] 决定要不要清残片
 * - 每次状态变化都在锁内原子发射一份不可变快照，消除并发乱序覆盖 UI
 * - 可选轻量 JSON 持久化：将未完成的 `QUEUED / PAUSED`、带断点任务及近期 `FAILED`（含 `vaultId` 与 `hlsCacheDirName`）异步原子落盘，进程重启后可 [restorePersisted] 恢复断点
 *
 * 这里**不碰** Android API，也不负责真正下载；调度与执行分别由 Service / DownloadEngine 承担。
 */
class DownloadQueue(
    maxConcurrent: Int = 3,
    storeFile: File? = null
) {

    companion object {
        private const val FAILED_PERSIST_TTL_MS = 24L * 60L * 60L * 1000L
        private const val MAX_PERSISTED_NON_BREAKPOINT_FAILED = 20

        private val persistExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "vidsave-queue-io").apply { isDaemon = true }
        }

        internal fun sanitizeHlsCacheDirName(raw: String?): String? {
            val name = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (!name.startsWith(".hls_cache_")) return null
            if (name.contains('/') || name.contains('\\') || name.contains("..")) return null
            return name
        }

        private fun JSONObject.optNonBlankString(key: String): String? =
            if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }
    }

    @Volatile
    var maxConcurrent: Int = maxConcurrent.coerceIn(1, 3)
        set(value) {
            field = value.coerceIn(1, 3)
        }

    enum class State { QUEUED, RUNNING, PAUSED, DONE, FAILED }

    data class Task(
        val id: Int,
        val url: String,
        val referer: String? = null,
        val useCookies: Boolean = false,
        val hint: String? = null,
        val directUrl: String? = null,
        /** 私密下载首次执行时分配；暂停后继续必须复用，断点 .part 才接得上 */
        val vaultId: String? = null,
        /** HLS 断点缓存目录名（如 `.hls_cache_xxxx`）；持久化后进程重启取消 PAUSED 任务可精准清理孤儿缓存 */
        val hlsCacheDirName: String? = null
    )

    data class Entry(
        val task: Task,
        val state: State,
        val progress: Float = -1f,
        val detail: String = "",
        val error: String? = null,
        val failedAtMs: Long = 0L
    ) {
        val id: Int get() = task.id
        val title: String get() = task.hint?.takeIf { it.isNotBlank() } ?: task.url
    }

    private val lock = Any()
    private val entries = LinkedHashMap<Int, Entry>()
    private val cancelledIds = HashSet<Int>()
    private var nextId = 1
    private val persistGen = AtomicLong(0L)

    @Volatile
    private var storeFile: File? = storeFile
    private var restored = false

    /** replay = 1：新订阅者（比如旋转后的 Activity）能立刻拿到当前队列全貌 */
    val updates = MutableSharedFlow<List<Entry>>(
        replay = 1,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** 绑定持久化文件（供全局单例在 App.onCreate / Service.onCreate 时幂等挂载，不影响无参构造与纯内存单测） */
    fun attachPersistence(file: File) {
        synchronized(lock) {
            if (storeFile?.absolutePath != file.absolutePath) {
                storeFile = file
                restored = false
            }
        }
    }

    /**
     * 进程重启后从持久化文件恢复未完成的 QUEUED / PAUSED 任务以及带断点/近期 FAILED 任务（幂等：同一持久化文件仅首次恢复）。
     * 未完成任务统一恢复为 PAUSED 状态，避免冷启动重启后无调度器拉起导致任务永久卡在 QUEUED 无法 resume()；
     * FAILED 任务保留 FAILED 状态与错误信息供用户重试或清理。
     * @return 本次恢复的任务数量
     */
    fun restorePersisted(): Int = synchronized(lock) {
        val file = storeFile ?: return 0
        if (restored) return 0
        restored = true
        if (!file.isFile || file.length() == 0L) return 0
        val raw = runCatching { file.readText() }.getOrNull() ?: return 0
        if (raw.isBlank()) return 0

        val now = System.currentTimeMillis()
        val existingKeys = entries.values.mapTo(HashSet()) { it.task.url to it.task.directUrl }
        var added = 0
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optNonBlankString("url")?.trim().orEmpty()
                if (url.isBlank()) continue
                val directUrl = o.optNonBlankString("directUrl")
                if (!existingKeys.add(url to directUrl)) continue
                val vaultId = o.optNonBlankString("vaultId")
                val hlsCacheDirName = sanitizeHlsCacheDirName(o.optNonBlankString("hlsCacheDirName"))
                val persistedState = o.optNonBlankString("state")
                val isFailed = persistedState == State.FAILED.name
                val failedAtMs = if (isFailed) o.optLong("failedAtMs", 0L).coerceAtLeast(0L) else 0L
                val hasBreakpoint = !vaultId.isNullOrBlank() || !hlsCacheDirName.isNullOrBlank()
                if (isFailed && !hasBreakpoint && failedAtMs > 0L && (now - failedAtMs) > FAILED_PERSIST_TTL_MS) {
                    continue
                }
                val task = Task(
                    id = nextId++,
                    url = url,
                    referer = o.optNonBlankString("referer"),
                    useCookies = o.optBoolean("useCookies", false),
                    hint = o.optNonBlankString("hint"),
                    directUrl = directUrl,
                    vaultId = vaultId,
                    hlsCacheDirName = hlsCacheDirName
                )
                entries[task.id] = if (isFailed) {
                    val err = o.optNonBlankString("error")
                    val detail = o.optNonBlankString("detail") ?: err ?: "下载失败"
                    Entry(task, State.FAILED, detail = detail, error = err, failedAtMs = failedAtMs)
                } else {
                    Entry(task, State.PAUSED, detail = "已暂停")
                }
                added++
            }
        }
        if (added > 0) {
            updates.tryEmit(snapshotLocked())
        }
        added
    }

    fun enqueue(
        url: String,
        referer: String? = null,
        useCookies: Boolean = false,
        hint: String? = null,
        directUrl: String? = null,
        vaultId: String? = null,
        hlsCacheDirName: String? = null
    ): Task = synchronized(lock) {
        val task = Task(
            id = nextId++,
            url = url,
            referer = referer,
            useCookies = useCookies,
            hint = hint,
            directUrl = directUrl,
            vaultId = vaultId?.takeIf { it.isNotBlank() },
            hlsCacheDirName = sanitizeHlsCacheDirName(hlsCacheDirName)
        )
        entries[task.id] = Entry(task, State.QUEUED)
        cancelledIds.remove(task.id)
        updates.tryEmit(snapshotLocked())
        persistLocked()
        task
    }

    /** 批量入队：单次加锁、单次快照发射，避免批量导入时触发 N 次 UI 全量重绘 */
    fun enqueueBatch(tasks: List<Task>): List<Entry> {
        if (tasks.isEmpty()) return emptyList()
        return synchronized(lock) {
            val added = ArrayList<Entry>(tasks.size)
            for (raw in tasks) {
                val task = raw.copy(
                    id = nextId++,
                    vaultId = raw.vaultId?.takeIf { it.isNotBlank() },
                    hlsCacheDirName = sanitizeHlsCacheDirName(raw.hlsCacheDirName)
                )
                val entry = Entry(task, State.QUEUED)
                entries[task.id] = entry
                cancelledIds.remove(task.id)
                added += entry
            }
            if (added.isNotEmpty()) {
                updates.tryEmit(snapshotLocked())
                persistLocked()
            }
            added
        }
    }

    /**
     * 取下一个可执行任务并原子地标成 `RUNNING`。
     * 已满并发槽位或没有排队任务时返回 null —— 并发控制就在这里，不散落到调用方。
     */
    fun takeNext(): Task? = synchronized(lock) {
        if (runningCountLocked() >= maxConcurrent) return null
        val e = entries.values.firstOrNull { it.state == State.QUEUED } ?: return null
        entries[e.id] = e.copy(state = State.RUNNING, detail = "开始下载")
        updates.tryEmit(snapshotLocked())
        persistLocked()
        e.task
    }

    fun markProgress(id: Int, percent: Float, detail: String = "") {
        synchronized(lock) {
            val e = entries[id] ?: return
            if (e.state != State.RUNNING) return
            // 进度与文案完全未变时跳过拷贝与推送，避免高频进度节拍触发无意义 UI 重绘
            if (e.progress == percent && e.detail == detail) return
            entries[id] = e.copy(progress = percent, detail = detail)
            updates.tryEmit(snapshotLocked())
        }
    }

    /** 私密下载第一次真正开工时分配 id；暂停后继续要复用它，才能接到原来的 .part */
    fun setVaultId(id: Int, vaultId: String) {
        val clean = vaultId.trim()
        if (clean.isEmpty()) return
        synchronized(lock) {
            val e = entries[id] ?: return
            if (e.task.vaultId != null) return
            entries[id] = e.copy(task = e.task.copy(vaultId = clean))
            updates.tryEmit(snapshotLocked())
            persistLocked()
        }
    }

    /** 记录任务实际使用的 HLS 断点缓存目录名（如 `.hls_cache_xxxx`），落盘供进程重启后取消清理 */
    fun setHlsCacheDirName(id: Int, dirName: String) {
        val clean = sanitizeHlsCacheDirName(dirName) ?: return
        synchronized(lock) {
            val e = entries[id] ?: return
            if (e.task.hlsCacheDirName == clean) return
            entries[id] = e.copy(task = e.task.copy(hlsCacheDirName = clean))
            updates.tryEmit(snapshotLocked())
            persistLocked()
        }
    }

    fun markDone(id: Int) {
        synchronized(lock) {
            val e = entries[id] ?: return
            if (e.state != State.RUNNING) return
            entries[id] = e.copy(state = State.DONE, progress = 100f, detail = "已完成", failedAtMs = 0L)
            updates.tryEmit(snapshotLocked())
            persistLocked()
        }
    }

    fun markFailed(id: Int, message: String) {
        synchronized(lock) {
            val e = entries[id] ?: return
            if (e.state != State.RUNNING) return
            entries[id] = e.copy(
                state = State.FAILED,
                detail = message,
                error = message,
                failedAtMs = System.currentTimeMillis()
            )
            updates.tryEmit(snapshotLocked())
            persistLocked()
        }
    }

    /** 前台服务拉起失败等异常场景：将所有待跑/运行中任务统一标记失败 */
    fun failAllActive(message: String): Int = synchronized(lock) {
        var count = 0
        val now = System.currentTimeMillis()
        for ((id, e) in entries) {
            if (e.state == State.QUEUED || e.state == State.RUNNING) {
                entries[id] = e.copy(
                    state = State.FAILED,
                    detail = message,
                    error = message,
                    failedAtMs = now
                )
                count++
            }
        }
        if (count > 0) {
            updates.tryEmit(snapshotLocked())
            persistLocked()
        }
        count
    }

    /** 更新暂停态条目的卡片提示文案与进度（如页内兜底不支持断点续传时覆盖默认提示） */
    fun updatePausedDetail(id: Int, detail: String, progress: Float = -1f) {
        synchronized(lock) {
            val e = entries[id] ?: return
            if (e.state != State.PAUSED) return
            if (e.detail == detail && e.progress == progress) return
            entries[id] = e.copy(detail = detail, progress = progress)
            updates.tryEmit(snapshotLocked())
        }
    }

    /** 排队中或下载中的任务都能暂停；下载中的任务由 Service 断掉协程与 yt-dlp 进程 */
    fun pause(id: Int): Boolean = synchronized(lock) {
        val e = entries[id] ?: return false
        if (e.state != State.QUEUED && e.state != State.RUNNING) return false
        entries[id] = e.copy(state = State.PAUSED, detail = "已暂停")
        updates.tryEmit(snapshotLocked())
        persistLocked()
        true
    }

    /** 将所有 RUNNING 任务统一重置为 PAUSED，释放并发槽位并保留断点，杜绝 Service 重启后死锁 */
    fun pauseAllRunning(): List<Task> = synchronized(lock) {
        val paused = ArrayList<Task>()
        var changed = false
        for ((id, e) in entries) {
            if (e.state == State.RUNNING) {
                entries[id] = e.copy(state = State.PAUSED, detail = "已暂停")
                paused.add(e.task)
                changed = true
            }
        }
        if (changed) {
            updates.tryEmit(snapshotLocked())
            persistLocked()
        }
        paused
    }

    /** 将所有 RUNNING 与 QUEUED 任务一并转为 PAUSED，防止服务超时或销毁后遗留 QUEUED 孤儿任务 */
    fun pauseAllActive(): List<Task> = synchronized(lock) {
        val paused = ArrayList<Task>()
        var changed = false
        for ((id, e) in entries) {
            if (e.state == State.RUNNING || e.state == State.QUEUED) {
                entries[id] = e.copy(state = State.PAUSED, detail = "已暂停")
                paused.add(e.task)
                changed = true
            }
        }
        if (changed) {
            updates.tryEmit(snapshotLocked())
            persistLocked()
        }
        paused
    }

    fun resume(id: Int): Boolean = synchronized(lock) {
        val e = entries[id] ?: return false
        if (e.state != State.PAUSED) return false
        entries[id] = e.copy(state = State.QUEUED, detail = "等待继续")
        updates.tryEmit(snapshotLocked())
        persistLocked()
        true
    }

    /** 取消后从队列移除，并记下 tombstone，供 runner 区分「暂停」与「彻底取消」 */
    fun cancel(id: Int): Boolean = synchronized(lock) {
        val e = entries[id] ?: return false
        if (e.state == State.DONE || e.state == State.FAILED) return false
        entries.remove(id)
        cancelledIds.add(id)
        updates.tryEmit(snapshotLocked())
        persistLocked()
        true
    }

    /** 仅移除已终结（FAILED / DONE）的条目，供失败重试清僵尸项使用，不触碰活跃任务 */
    fun removeTerminal(id: Int): Boolean = synchronized(lock) {
        val e = entries[id] ?: return false
        if (e.state != State.FAILED && e.state != State.DONE) return false
        entries.remove(id)
        updates.tryEmit(snapshotLocked())
        persistLocked()
        true
    }

    /** 清空整个队列；返回当时正在跑的任务，方便 Service 逐个杀进程 */
    fun cancelAll(): List<Task> = synchronized(lock) {
        val running = ArrayList<Task>()
        entries.values.forEach {
            cancelledIds.add(it.id)
            if (it.state == State.RUNNING) running.add(it.task)
        }
        entries.clear()
        updates.tryEmit(snapshotLocked())
        persistLocked()
        running
    }

    /** 协程彻底退出后精准清理该任务的取消 tombstone */
    fun clearCancelled(id: Int) {
        synchronized(lock) {
            cancelledIds.remove(id)
        }
    }

    fun isCancelled(id: Int): Boolean = synchronized(lock) { id in cancelledIds }

    fun stateOf(id: Int): State? = synchronized(lock) { entries[id]?.state }

    fun entryOf(id: Int): Entry? = synchronized(lock) { entries[id] }

    fun snapshot(): List<Entry> = synchronized(lock) { snapshotLocked() }

    /**
     * 收集队列中活跃任务的源链接与非空直链。
     * @param includePaused 为 true 时包含 QUEUED / RUNNING / PAUSED；为 false 时仅包含 QUEUED / RUNNING。
     */
    fun activeUrls(includePaused: Boolean = true): Set<String> = synchronized(lock) {
        val urls = HashSet<String>()
        for (e in entries.values) {
            val isActive = e.state == State.QUEUED ||
                e.state == State.RUNNING ||
                (includePaused && e.state == State.PAUSED)
            if (isActive) {
                urls.add(e.task.url)
                e.task.directUrl?.let { urls.add(it) }
            }
        }
        urls
    }

    /** 仅收集当前在途（QUEUED / RUNNING）任务的源链接与非空直链，不包含 PAUSED */
    fun inFlightUrls(): Set<String> = activeUrls(includePaused = false)

    fun queuedCount(): Int = synchronized(lock) {
        entries.values.count { it.state == State.QUEUED }
    }

    fun runningCount(): Int = synchronized(lock) { runningCountLocked() }

    /** 还有排队或下载中的任务（暂停不算，避免 Service 为了暂停任务常驻） */
    fun hasWork(): Boolean = synchronized(lock) {
        entries.values.any { it.state == State.QUEUED || it.state == State.RUNNING }
    }

    fun removeFinished(): List<Entry> = synchronized(lock) {
        val removed = ArrayList<Entry>()
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (entry.state == State.DONE || entry.state == State.FAILED) {
                removed.add(entry)
                it.remove()
            }
        }
        if (removed.isEmpty()) return emptyList()
        updates.tryEmit(snapshotLocked())
        persistLocked()
        removed
    }

    /** 仅供单测等待异步持久化写盘全部完成 */
    internal fun flushPersistenceForTest() {
        persistExecutor.submit {}.get()
    }

    private fun runningCountLocked(): Int = entries.values.count { it.state == State.RUNNING }

    private fun snapshotLocked(): List<Entry> = ArrayList(entries.values)

    private fun hasBreakpointLocked(task: Task): Boolean =
        !task.vaultId.isNullOrBlank() || !task.hlsCacheDirName.isNullOrBlank()

    private fun isRecentFailureLocked(entry: Entry, nowMs: Long): Boolean =
        entry.failedAtMs == 0L || (nowMs - entry.failedAtMs) <= FAILED_PERSIST_TTL_MS

    /**
     * 非阻塞原子落盘：锁内仅完成 JSON 快照序列化，实际磁盘写入投递至单线程 IO 执行器，
     * 避免 UI 线程调用 startBatch/pause/cancel 时在锁内阻塞主线程。
     * 持久化未完成任务（RUNNING 记作 PAUSED）、带有效断点的任务以及近期 FAILED 任务（含 vaultId / hlsCacheDirName）。
     */
    private fun persistLocked() {
        val target = storeFile ?: return
        val now = System.currentTimeMillis()
        val recentNonBreakpointFailedIds = entries.values
            .filter { it.state == State.FAILED && !hasBreakpointLocked(it.task) && isRecentFailureLocked(it, now) }
            .takeLast(MAX_PERSISTED_NON_BREAKPOINT_FAILED)
            .mapTo(HashSet()) { it.id }

        val persistable = entries.values.filter { e ->
            when (e.state) {
                State.QUEUED, State.PAUSED, State.RUNNING -> true
                State.FAILED -> hasBreakpointLocked(e.task) || e.id in recentNonBreakpointFailedIds
                State.DONE -> false
            }
        }
        val json: String? = if (persistable.isEmpty()) {
            null
        } else {
            runCatching {
                val arr = JSONArray()
                for (e in persistable) {
                    val persistedState = when (e.state) {
                        State.QUEUED -> State.QUEUED
                        State.FAILED -> State.FAILED
                        else -> State.PAUSED
                    }
                    arr.put(
                        JSONObject().apply {
                            put("url", e.task.url)
                            if (e.task.referer != null) put("referer", e.task.referer)
                            put("useCookies", e.task.useCookies)
                            if (e.task.hint != null) put("hint", e.task.hint)
                            if (e.task.directUrl != null) put("directUrl", e.task.directUrl)
                            if (e.task.vaultId != null) put("vaultId", e.task.vaultId)
                            if (e.task.hlsCacheDirName != null) put("hlsCacheDirName", e.task.hlsCacheDirName)
                            put("state", persistedState.name)
                            if (persistedState == State.FAILED) {
                                if (e.error != null) put("error", e.error)
                                if (e.detail.isNotBlank()) put("detail", e.detail)
                                if (e.failedAtMs > 0L) put("failedAtMs", e.failedAtMs)
                            }
                        }
                    )
                }
                arr.toString()
            }.getOrNull() ?: return
        }
        val gen = persistGen.incrementAndGet()
        persistExecutor.execute {
            writeSnapshotAtomically(target, json, gen)
        }
    }

    private fun writeSnapshotAtomically(target: File, json: String?, expectedGen: Long) {
        if (persistGen.get() != expectedGen) return
        runCatching {
            if (json == null) {
                if (target.exists()) target.delete()
                return
            }
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp.${System.nanoTime()}")
            try {
                tmp.writeText(json)
                if (!tmp.renameTo(target)) {
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        target.writeText(json)
                        tmp.delete()
                    }
                }
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }
    }
}
