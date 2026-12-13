package com.vidsave.app.util

/**
 * 进程级私密空间会话锁。
 *
 * 任何退到后台、熄屏或主动上锁的事件都会立刻把 [locked] 置为 true，
 * 防止绕过门禁直接恢复 [com.vidsave.app.VaultPlayerActivity] 或从外部选择器返回后免认证进入。
 */
object VaultSessionLock {

    @Volatile
    private var locked: Boolean = true

    fun markUnlocked() {
        locked = false
    }

    fun unlock() {
        locked = false
    }

    fun lock() {
        locked = true
    }

    fun isLocked(): Boolean = locked

    /** 兼容旧调用方（如 VaultPlayerActivity） */
    fun isRealUnlocked(): Boolean = !locked

    fun onAppBackgrounded() {
        locked = true
    }
}
