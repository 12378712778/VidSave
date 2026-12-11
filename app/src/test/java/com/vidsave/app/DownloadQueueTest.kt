package com.vidsave.app

import com.vidsave.app.util.DownloadQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadQueueTest {

    @Test
    fun takeNext_respectsConcurrencySlots() {
        val q = DownloadQueue(maxConcurrent = 2)
        q.enqueue("https://example.com/1.mp4")
        q.enqueue("https://example.com/2.mp4")
        q.enqueue("https://example.com/3.mp4")

        val a = q.takeNext()
        val b = q.takeNext()
        assertNotNull(a)
        assertNotNull(b)
        assertNull("并发槽位满了，第三个不应该被取出", q.takeNext())
        assertEquals(2, q.runningCount())

        q.markDone(a!!.id)
        val c = q.takeNext()
        assertNotNull("空出槽位后应能取出第三个", c)
        assertEquals(3, c!!.id)
    }

    @Test
    fun pauseAndResume_queuedTask() {
        val q = DownloadQueue(maxConcurrent = 1)
        val first = q.enqueue("https://example.com/a.mp4")
        val second = q.enqueue("https://example.com/b.mp4")

        assertEquals(first.id, q.takeNext()?.id)
        assertTrue(q.pause(second.id))
        assertEquals(DownloadQueue.State.PAUSED, q.stateOf(second.id))
        assertNull("暂停的任务不能被调度", q.takeNext())

        q.markDone(first.id)
        assertNull(q.takeNext())

        assertTrue(q.resume(second.id))
        assertEquals(DownloadQueue.State.QUEUED, q.stateOf(second.id))
        assertEquals(second.id, q.takeNext()?.id)
    }

    @Test
    fun cancelRunning_leavesTombstoneAndFreesSlot() {
        val q = DownloadQueue(maxConcurrent = 1)
        val first = q.enqueue("https://example.com/x.mp4")
        val second = q.enqueue("https://example.com/y.mp4")

        assertEquals(first.id, q.takeNext()?.id)
        assertTrue(q.cancel(first.id))
        assertNull("取消后条目应从队列移除", q.stateOf(first.id))
        assertTrue("runner 需要靠 tombstone 判断要不要清残片", q.isCancelled(first.id))
        assertFalse(q.cancel(first.id))

        assertEquals("取消应立刻释放并发槽位", second.id, q.takeNext()?.id)
    }

    @Test
    fun progressAndFailure_areReflectedInSnapshot() {
        val q = DownloadQueue()
        val t = q.enqueue("https://example.com/p.mp4", hint = "测试视频")
        q.takeNext()

        q.markProgress(t.id, 42.5f, "1.2 MB / 3.0 MB")
        val running = q.snapshot().single()
        assertEquals(42.5f, running.progress, 0.001f)
        assertEquals("1.2 MB / 3.0 MB", running.detail)
        assertEquals("测试视频", running.title)

        q.markFailed(t.id, "网络断了")
        val failed = q.snapshot().single()
        assertEquals(DownloadQueue.State.FAILED, failed.state)
        assertEquals("网络断了", failed.error)
        assertFalse(q.hasWork())
    }

    @Test
    fun vaultId_survivesPauseAndResume() {
        val q = DownloadQueue(maxConcurrent = 1)
        val t = q.enqueue("https://example.com/v.mp4")
        q.takeNext()

        q.setVaultId(t.id, "vault_abc")
        q.pause(t.id)
        q.resume(t.id)

        assertEquals("vault_abc", q.entryOf(t.id)?.task?.vaultId)
        assertEquals("继续后必须复用同一个私密 id，断点才接得上", "vault_abc", q.takeNext()?.vaultId)
    }

    @Test
    fun cancelAll_clearsQueueAndMarksEveryTaskCancelled() {        val q = DownloadQueue(maxConcurrent = 2)
        val a = q.enqueue("https://example.com/1.mp4")
        val b = q.enqueue("https://example.com/2.mp4")
        q.takeNext()
        q.takeNext()

        val running = q.cancelAll()
        assertEquals(2, running.size)
        assertTrue(q.snapshot().isEmpty())
        assertTrue(q.isCancelled(a.id))
        assertTrue(q.isCancelled(b.id))
        assertNull(q.takeNext())
        assertFalse(q.hasWork())
    }

    @Test
    fun markProgress_deduplicatesIdenticalTicks() {
        val q = DownloadQueue(maxConcurrent = 1)
        val t = q.enqueue("https://example.com/dedup.mp4")
        q.takeNext()

        q.markProgress(t.id, 50f, "5.0 MB / 10.0 MB")
        val first = q.entryOf(t.id)
        // 完全相同的进度与文案不产生新 Entry 实例
        q.markProgress(t.id, 50f, "5.0 MB / 10.0 MB")
        val second = q.entryOf(t.id)
        assertTrue("重复进度节拍应直接跳过对象拷贝", first === second)

        q.markProgress(t.id, 51f, "5.1 MB / 10.0 MB")
        val third = q.entryOf(t.id)
        assertEquals(51f, third!!.progress, 0.001f)
    }
}
