package com.vidsave.app

import com.vidsave.app.util.DownloadQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 4.4.8 补丁单测：
 * 1. DownloadQueue 暂停转取消 tombstone 状态与清理逻辑；
 * 2. SniffActivity.isAllowedXHost HTTPS 与严格域名校验；
 * 3. MainActivity.upgradeHttpToHttps 外部 HTTP 自动升级与本机跳过。
 */
class Patch448Test {

    // ---------------------------------------------------------------- DownloadQueue 暂停转取消与 tombstone

    @Test
    fun downloadQueue_pausedToCancelledLeavesTombstoneUntilCleared() {
        val queue = DownloadQueue(maxConcurrent = 2)
        val task = queue.enqueue(url = "https://example.com/video/1.mp4", hint = "v1")
        assertEquals(DownloadQueue.State.QUEUED, queue.stateOf(task.id))

        val running = queue.takeNext()
        assertEquals(task.id, running?.id)
        assertEquals(DownloadQueue.State.RUNNING, queue.stateOf(task.id))

        assertTrue("运行中任务应可暂停", queue.pause(task.id))
        assertEquals(DownloadQueue.State.PAUSED, queue.stateOf(task.id))
        assertFalse("仅暂停不应产生 cancelled tombstone", queue.isCancelled(task.id))

        // 在暂停退场窗口内或暂停态下点击取消：队列移除该项，并打上 cancelled tombstone
        assertTrue("暂停态任务应可取消", queue.cancel(task.id))
        assertNull("取消后条目应从队列移除", queue.entryOf(task.id))
        assertTrue("取消后必须保留 tombstone 供退场协程识别并补清残片", queue.isCancelled(task.id))

        // 补清残片后清理 tombstone
        queue.clearCancelled(task.id)
        assertFalse("clearCancelled 后 tombstone 必须被移除", queue.isCancelled(task.id))
    }

    @Test
    fun downloadQueue_cancelAllTombstonesOnlyRetainedForRunningAndPaused() {
        val queue = DownloadQueue(maxConcurrent = 2)
        val tRunning = queue.enqueue("https://example.com/1.mp4")
        val tPaused = queue.enqueue("https://example.com/2.mp4")
        val tQueued = queue.enqueue("https://example.com/3.mp4")
        val tDone = queue.enqueue("https://example.com/4.mp4")
        val tFailed = queue.enqueue("https://example.com/5.mp4")

        // 先让 tRunning 与 tPaused 进入 RUNNING
        assertEquals(tRunning.id, queue.takeNext()?.id)
        assertEquals(tPaused.id, queue.takeNext()?.id)
        // tPaused 暂停，释放一个槽位给 tDone
        assertTrue(queue.pause(tPaused.id))

        // tQueued 还在队头，先让它保持 QUEUED，改用独立队列构造 DONE / FAILED 更直观
        val queue2 = DownloadQueue(maxConcurrent = 3)
        val r = queue2.enqueue("https://example.com/r.mp4")
        val p = queue2.enqueue("https://example.com/p.mp4")
        val d = queue2.enqueue("https://example.com/d.mp4")
        val f = queue2.enqueue("https://example.com/f.mp4")
        val q = queue2.enqueue("https://example.com/q.mp4")

        queue2.takeNext() // r -> RUNNING
        queue2.takeNext() // p -> RUNNING
        queue2.takeNext() // d -> RUNNING
        queue2.markDone(d.id) // d -> DONE
        queue2.takeNext() // f -> RUNNING
        queue2.markFailed(f.id, "boom") // f -> FAILED
        queue2.pause(p.id) // p -> PAUSED
        // 此时状态：r=RUNNING, p=PAUSED, d=DONE, f=FAILED, q=QUEUED
        assertEquals(DownloadQueue.State.RUNNING, queue2.stateOf(r.id))
        assertEquals(DownloadQueue.State.PAUSED, queue2.stateOf(p.id))
        assertEquals(DownloadQueue.State.DONE, queue2.stateOf(d.id))
        assertEquals(DownloadQueue.State.FAILED, queue2.stateOf(f.id))
        assertEquals(DownloadQueue.State.QUEUED, queue2.stateOf(q.id))

        // 复现 DownloadService ACTION_CANCEL 清理逻辑：
        val snapshotBefore = queue2.snapshot()
        val nonActiveIds = snapshotBefore
            .filter { it.state != DownloadQueue.State.RUNNING && it.state != DownloadQueue.State.PAUSED }
            .map { it.id }
        queue2.cancelAll()
        nonActiveIds.forEach { queue2.clearCancelled(it) }

        assertTrue("RUNNING 任务应保留 tombstone 等待退场清理", queue2.isCancelled(r.id))
        assertTrue("PAUSED 任务应保留 tombstone 等待异步清理", queue2.isCancelled(p.id))
        assertFalse("QUEUED 任务不应泄漏 tombstone", queue2.isCancelled(q.id))
        assertFalse("DONE 任务不应泄漏 tombstone", queue2.isCancelled(d.id))
        assertFalse("FAILED 任务不应泄漏 tombstone", queue2.isCancelled(f.id))

        // 模拟清理完成后释放 RUNNING / PAUSED tombstone
        queue2.clearCancelled(r.id)
        queue2.clearCancelled(p.id)
        assertFalse(queue2.isCancelled(r.id))
        assertFalse(queue2.isCancelled(p.id))
        assertTrue(queue2.snapshot().isEmpty())
        assertTrue(tQueued.id > 0 && tDone.id > 0 && tFailed.id > 0)
    }

    // ---------------------------------------------------------------- SniffActivity.isAllowedXHost

    @Test
    fun sniffActivity_isAllowedXHost_acceptsHttpsXAndTwitter() {
        assertTrue(SniffActivity.isAllowedXHost("https://x.com"))
        assertTrue(SniffActivity.isAllowedXHost("https://x.com/user/status/123456"))
        assertTrue(SniffActivity.isAllowedXHost("https://mobile.x.com/home"))
        assertTrue(SniffActivity.isAllowedXHost("https://twitter.com/i/flow/login"))
        assertTrue(SniffActivity.isAllowedXHost("https://api.twitter.com/graphql/abc"))
        assertTrue(SniffActivity.isAllowedXHost("HTTPS://X.COM/explore"))
    }

    @Test
    fun sniffActivity_isAllowedXHost_rejectsHttpAndSpoofedDomains() {
        // 必须拒绝非 HTTPS
        assertFalse(SniffActivity.isAllowedXHost("http://x.com"))
        assertFalse(SniffActivity.isAllowedXHost("http://x.com/user/status/123456"))
        assertFalse(SniffActivity.isAllowedXHost("http://twitter.com/home"))
        assertFalse(SniffActivity.isAllowedXHost("http://mobile.x.com/home"))

        // 必须拒绝伪造子串域名与无关域名
        assertFalse(SniffActivity.isAllowedXHost("https://evil-x.com/user"))
        assertFalse(SniffActivity.isAllowedXHost("https://notx.com/user"))
        assertFalse(SniffActivity.isAllowedXHost("https://x.com.evil.com/user"))
        assertFalse(SniffActivity.isAllowedXHost("https://faketwitter.com/home"))
        assertFalse(SniffActivity.isAllowedXHost("https://twitter.com.attacker.org/home"))
        assertFalse(SniffActivity.isAllowedXHost("https://example.com/?next=https://x.com"))

        // 必须拒绝非法协议或空值
        assertFalse(SniffActivity.isAllowedXHost("javascript:alert(1)"))
        assertFalse(SniffActivity.isAllowedXHost("file:///etc/hosts"))
        assertFalse(SniffActivity.isAllowedXHost(""))
        assertFalse(SniffActivity.isAllowedXHost("   "))
        assertFalse(SniffActivity.isAllowedXHost(null))
    }

    // ---------------------------------------------------------------- MainActivity HTTP 升级 HTTPS

    @Test
    fun mainActivity_upgradeHttpToHttps_upgradesExternalAndSkipsLocalhost() {
        assertEquals(
            "https://example.com/video/1.mp4",
            MainActivity.upgradeHttpToHttps("http://example.com/video/1.mp4")
        )
        assertEquals(
            "https://already.secure.com/a",
            MainActivity.upgradeHttpToHttps("https://already.secure.com/a")
        )
        assertEquals(
            "http://localhost:8080/test.mp4",
            MainActivity.upgradeHttpToHttps("http://localhost:8080/test.mp4")
        )
        assertEquals(
            "http://127.0.0.1:8080/test.mp4",
            MainActivity.upgradeHttpToHttps("http://127.0.0.1:8080/test.mp4")
        )
    }
}
