package com.vidsave.app.util

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * 下载任务队列 + 状态机（纯 JVM，可单测）。
 *
 * 职责：
 * - 维护 `QUEUED / RUNNING / PAUSED / DONE / FAILED` 五态与并发槽位（由 [maxConcurrent] 控制）
 * - 单任务暂停 / 继续 / 取消；取消后留下 tombstone，runner 靠 [isCancelled] 决定要不要清残片
 * - 每次状态变化都发射一份不可变快照，UI 直接订阅 [updates]
 *
 * 这里**不碰** Android API，也不负责真正下载；调度与执行分别由 Service / DownloadEngine 承担。
 */
class DownloadQueue(maxConcurrent: Int = 3) {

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
        val vaultId: String? = null
    )

    data class Entry(
        val task: Task,
        val state: State,
        val progress: Float = -1f,
        val detail: String = "",
        val error: String? = null
    ) {
        val id: Int get() = task.id
        val title: String get() = task.hint?.takeIf { it.isNotBlank() } ?: task.url
    }

    private val lock = Any()
    private val entries = LinkedHashMap<Int, Entry>()
    private val cancelledIds = HashSet<Int>()
    private var nextId = 1

    /** replay = 1：新订阅者（比如旋转后的 Activity）能立刻拿到当前队列全貌 */
    val updates = MutableSharedFlow<List<Entry>>(
        replay = 1,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    fun enqueue(
        url: String,
        referer: String? = null,
        useCookies: Boolean = false,
        hint: String? = null,
        directUrl: String? = null
    ): Task {
        val task: Task
        val snap: List<Entry>
        synchronized(lock) {
            task = Task(nextId++, url, referer, useCookies, hint, directUrl)
            entries[task.id] = Entry(task, State.QUEUED)
            cancelledIds.remove(task.id)
            snap = snapshotLocked()
        }
        updates.tryEmit(snap)
        return task
    }

    /**
     * 取下一个可执行任务并原子地标成 `RUNNING`。
     * 已满并发槽位或没有排队任务时返回 null —— 并发控制就在这里，不散落到调用方。
     */
    fun takeNext(): Task? {
        val task: Task
        val snap: List<Entry>
        synchronized(lock) {
            if (runningCountLocked() >= maxConcurrent) return null
            val e = entries.values.firstOrNull { it.state == State.QUEUED } ?: return null
            entries[e.id] = e.copy(state = State.RUNNING, detail = "开始下载")
            task = e.task
            snap = snapshotLocked()
        }
        updates.tryEmit(snap)
        return task
    }

    fun markProgress(id: Int, percent: Float, detail: String = "") {
        val snap = synchronized(lock) {
            val e = entries[id] ?: return
            if (e.state != State.RUNNING) return
            // 进度与文案完全未变时跳过拷贝与推送，避免高频进度节拍触发无意义 UI 重绘
            if (e.progress == percent && e.detail == detail) return
            entries[id] = e.copy(progress = percent, detail = detail)
            snapshotLocked()
        }
        updates.tryEmit(snap)
    }

    /** 私密下载第一次真正开工时分配 id；暂停后继续要复用它，才能接到原来的 .part */
    fun setVaultId(id: Int, vaultId: String) {
        val snap = synchronized(lock) {
            val e = entries[id] ?: return
            if (e.task.vaultId != null) return
            entries[id] = e.copy(task = e.task.copy(vaultId = vaultId))
            snapshotLocked()
        }
        updates.tryEmit(snap)
    }

    /** 嗅探到真实页面标题后刷新队列卡片显示，避免一直显示乱码 ID */
    fun updateTitle(id: Int, title: String) {
        val clean = title.trim()
        if (clean.isBlank()) return
        val snap = synchronized(lock) {
            val e = entries[id] ?: return
            if (e.task.hint == clean) return
            entries[id] = e.copy(task = e.task.copy(hint = clean))
            snapshotLocked()
        }
        updates.tryEmit(snap)
    }

    fun markDone(id: Int) {
        val snap = synchronized(lock) {
            val e = entries[id] ?: return
            entries[id] = e.copy(state = State.DONE, progress = 100f, detail = "已完成")
            snapshotLocked()
        }
        updates.tryEmit(snap)
    }

    fun markFailed(id: Int, message: String) {
        val snap = synchronized(lock) {
            val e = entries[id] ?: return
            entries[id] = e.copy(state = State.FAILED, detail = message, error = message)
            snapshotLocked()
        }
        updates.tryEmit(snap)
    }

    /** 排队中或下载中的任务都能暂停；下载中的任务由 Service 断掉协程与 yt-dlp 进程 */
    fun pause(id: Int): Boolean {
        val snap = synchronized(lock) {
            val e = entries[id] ?: return false
            if (e.state != State.QUEUED && e.state != State.RUNNING) return false
            entries[id] = e.copy(state = State.PAUSED, detail = "已暂停")
            snapshotLocked()
        }
        updates.tryEmit(snap)
        return true
    }

    fun resume(id: Int): Boolean {
        val snap = synchronized(lock) {
            val e = entries[id] ?: return false
            if (e.state != State.PAUSED) return false
            entries[id] = e.copy(state = State.QUEUED, detail = "等待继续")
            snapshotLocked()
        }
        updates.tryEmit(snap)
        return true
    }

    /** 取消后从队列移除，并记下 tombstone，供 runner 区分「暂停」与「彻底取消」 */
    fun cancel(id: Int): Boolean {
        val snap = synchronized(lock) {
            val e = entries[id] ?: return false
            if (e.state == State.DONE || e.state == State.FAILED) return false
            entries.remove(id)
            cancelledIds.add(id)
            snapshotLocked()
        }
        updates.tryEmit(snap)
        return true
    }

    /** 清空整个队列；返回当时正在跑的任务，方便 Service 逐个杀进程 */
    fun cancelAll(): List<Task> {
        val running = ArrayList<Task>()
        val snap = synchronized(lock) {
            entries.values.forEach {
                cancelledIds.add(it.id)
                if (it.state == State.RUNNING) running.add(it.task)
            }
            entries.clear()
            snapshotLocked()
        }
        updates.tryEmit(snap)
        return running
    }

    fun isCancelled(id: Int): Boolean = synchronized(lock) { id in cancelledIds }

    fun stateOf(id: Int): State? = synchronized(lock) { entries[id]?.state }

    fun entryOf(id: Int): Entry? = synchronized(lock) { entries[id] }

    fun snapshot(): List<Entry> = synchronized(lock) { snapshotLocked() }

    fun queuedCount(): Int = synchronized(lock) {
        entries.values.count { it.state == State.QUEUED }
    }

    fun runningCount(): Int = synchronized(lock) { runningCountLocked() }

    /** 还有排队或下载中的任务（暂停不算，避免 Service 为了暂停任务常驻） */
    fun hasWork(): Boolean = synchronized(lock) {
        entries.values.any { it.state == State.QUEUED || it.state == State.RUNNING }
    }

    fun removeFinished() {
        val snap = synchronized(lock) {
            val removed = entries.entries.removeAll { it.value.state == State.DONE || it.value.state == State.FAILED }
            if (!removed) return
            snapshotLocked()
        }
        updates.tryEmit(snap)
    }

    private fun runningCountLocked(): Int = entries.values.count { it.state == State.RUNNING }

    private fun snapshotLocked(): List<Entry> = ArrayList(entries.values)
}
