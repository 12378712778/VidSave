package com.vidsave.app

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.DownloadEngine
import com.vidsave.app.util.DownloadQueue
import com.vidsave.app.util.YtDlpRunner
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadQueueTest {

    private lateinit var context: Context

    private fun resetGlobalDownloadServiceState() {
        val before = DownloadService.queue.snapshot()
        DownloadService.queue.cancelAll()
        before.forEach { DownloadService.queue.clearCancelled(it.id) }
        DownloadService.queue.maxConcurrent = DownloadService.MAX_CONCURRENT_TASKS
        DownloadService.queue.flushPersistenceForTest()
        runCatching { File(context.filesDir, DownloadService.QUEUE_STORE_FILE).delete() }
        DownloadService.clearLogs()
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        resetGlobalDownloadServiceState()
    }

    @After
    fun tearDown() {
        resetGlobalDownloadServiceState()
    }

    @Test
    fun takeNext_respectsConcurrencySlots() {
        val q = DownloadQueue(maxConcurrent = 2)
        q.enqueue("https://media.test/1.mp4")
        q.enqueue("https://media.test/2.mp4")
        q.enqueue("https://media.test/3.mp4")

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
        val first = q.enqueue("https://media.test/a.mp4")
        val second = q.enqueue("https://media.test/b.mp4")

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
        val first = q.enqueue("https://media.test/x.mp4")
        val second = q.enqueue("https://media.test/y.mp4")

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
        val t = q.enqueue("https://media.test/p.mp4", hint = "测试视频")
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
        val t = q.enqueue("https://media.test/v.mp4")
        q.takeNext()

        q.setVaultId(t.id, "vault_abc")
        q.pause(t.id)
        q.resume(t.id)

        assertEquals("vault_abc", q.entryOf(t.id)?.task?.vaultId)
        assertEquals("继续后必须复用同一个私密 id，断点才接得上", "vault_abc", q.takeNext()?.vaultId)
    }

    @Test
    fun cancelAll_clearsQueueAndMarksEveryTaskCancelled() {
        val q = DownloadQueue(maxConcurrent = 2)
        val a = q.enqueue("https://media.test/1.mp4")
        val b = q.enqueue("https://media.test/2.mp4")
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
        val t = q.enqueue("https://media.test/dedup.mp4")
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

    // ---------------------------------------------------------------- 暂停转取消与 tombstone（4.4.8）

    @Test
    fun downloadQueue_pausedToCancelledLeavesTombstoneUntilCleared() {
        val queue = DownloadQueue(maxConcurrent = 2)
        val task = queue.enqueue(url = "https://media.test/video/1.mp4", hint = "v1")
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
        val tRunning = queue.enqueue("https://media.test/1.mp4")
        val tPaused = queue.enqueue("https://media.test/2.mp4")
        val tQueued = queue.enqueue("https://media.test/3.mp4")
        val tDone = queue.enqueue("https://media.test/4.mp4")
        val tFailed = queue.enqueue("https://media.test/5.mp4")

        // 先让 tRunning 与 tPaused 进入 RUNNING
        assertEquals(tRunning.id, queue.takeNext()?.id)
        assertEquals(tPaused.id, queue.takeNext()?.id)
        // tPaused 暂停，释放一个槽位给 tDone
        assertTrue(queue.pause(tPaused.id))

        // tQueued 还在队头，先让它保持 QUEUED，改用独立队列构造 DONE / FAILED 更直观
        val queue2 = DownloadQueue(maxConcurrent = 3)
        val r = queue2.enqueue("https://media.test/r.mp4")
        val p = queue2.enqueue("https://media.test/p.mp4")
        val d = queue2.enqueue("https://media.test/d.mp4")
        val f = queue2.enqueue("https://media.test/f.mp4")
        val q = queue2.enqueue("https://media.test/q.mp4")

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

    // ---------------------------------------------------------------- YtDlpRunner tombstone（4.4.9）

    @Test
    fun ytDlpRunner_pauseThenResumeSameTaskIdIsNotFalselyKilled() {
        val runner = YtDlpRunner(context)
        val procId = DownloadEngine.procIdOf(42)

        // 模拟直连/HLS 阶段点暂停：DownloadService 调用 runner.kill(procId) 写入 tombstone
        runner.kill(procId)
        assertTrue("kill 后应记录 cancelledProcs tombstone", runner.isCancelled(procId))

        // 模拟 ACTION_RESUME 恢复同一 taskId：必须清理残留 tombstone
        runner.clearCancelled(procId)
        assertFalse("clearCancelled 后 tombstone 必须被移除", runner.isCancelled(procId))

        // 恢复后进入 yt-dlp run()：不得命中误杀抛出 CancellationException（传本地地址，零外网依赖）
        val runResult = try {
            runner.run(YoutubeDLRequest("http://127.0.0.1/video"), procId) { _, _, _ -> }
        } catch (e: CancellationException) {
            fail("pause 后 resume 同一 taskId 不应被 YtDlpRunner 误杀: ${e.message}")
            return
        }
        // 在 Robolectric 环境中 YoutubeDL 未初始化会由 run() 收成 exitCode=1 及具体异常文案，而不是误抛 CancellationException
        assertEquals("Robolectric 环境中 run() 应进入执行链路并收成 exitCode=1", 1, runResult.exitCode)
        assertTrue(
            "run() 应返回具体执行错误而非取消文案，实际: ${runResult.error}",
            runResult.error.isNotBlank() && !runResult.error.contains("已取消")
        )
        assertFalse("run() 结束后不应残留 cancelledProcs", runner.isCancelled(procId))
    }

    @Test
    fun ytDlpRunner_unClearedKillStillCancelsBeforeExecute() {
        val runner = YtDlpRunner(context)
        val procId = DownloadEngine.procIdOf(43)

        runner.kill(procId)
        var caughtCancel = false
        try {
            runner.run(YoutubeDLRequest("http://127.0.0.1/video"), procId) { _, _, _ -> }
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("未恢复的已取消任务在 run() 入口必须被拦截", caughtCancel)
        assertFalse("被拦截后应自动清理 tombstone 避免泄漏", runner.isCancelled(procId))
    }

    // ---------------------------------------------------------------- DownloadService onTimeout 重启调度（4.5.0）

    @Test
    fun downloadService_onStartCommandAfterOnTimeout_resetsDestroyedAndSchedules() {
        val server = MockWebServer()
        server.start()
        val controller = Robolectric.buildService(DownloadService::class.java).create()
        val service = controller.get()
        try {
            server.enqueue(MockResponse().setResponseCode(404).setBody("not found"))
            val destroyedField = DownloadService::class.java.getDeclaredField("destroyed").apply {
                isAccessible = true
            }
            assertFalse("初始 destroyed 应为 false", destroyedField.getBoolean(service))

            service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            assertTrue("onTimeout 后 destroyed 应置为 true", destroyedField.getBoolean(service))

            val targetUrl = server.url("/v450_after_timeout.mp4").toString()
            val restartIntent = Intent(context, DownloadService::class.java).apply {
                action = DownloadService.ACTION_START
                putExtra("extra_url", targetUrl)
            }
            service.onStartCommand(restartIntent, 0, 2)

            assertFalse("onTimeout 后再次 onStartCommand 应重置 destroyed = false", destroyedField.getBoolean(service))
            val scheduled = DownloadService.queue.snapshot().any { it.task.url == targetUrl }
            assertTrue("重启后新任务应正常入队并进入调度", scheduled)
        } finally {
            runCatching { service.handleCancel() }
            runCatching { controller.destroy() }
            resetGlobalDownloadServiceState()
            runCatching { server.shutdown() }
        }
    }

    // ---------------------------------------------------------------- 持久化恢复与并发入队（4.5.1）

    @Test
    fun downloadQueue_persistsVaultIdAndRestoresAcrossRestart_withoutLosingConcurrentTasks() {
        val tmpDir = Files.createTempDirectory("vidsave_451_queue").toFile()
        val storeFile = File(tmpDir, "download_queue.json")
        val pool = Executors.newFixedThreadPool(4)
        try {
            val queue = DownloadQueue(maxConcurrent = 3)
            queue.attachPersistence(storeFile)

            // 1a. 入队并设置 vaultId，验证 RUNNING/PAUSED 与 QUEUED 状态均能持久化
            val tRunning = queue.enqueue(
                url = "https://x.com/user/status/10001",
                referer = "https://x.com/",
                useCookies = true,
                hint = "私密视频 A",
                directUrl = "https://video.twimg.com/ext_tw_video/10001.mp4"
            )
            val taken = queue.takeNext()
            assertNotNull(taken)
            assertEquals(tRunning.id, taken!!.id)
            queue.setVaultId(tRunning.id, "vault_id_10001")
            queue.pause(tRunning.id)

            val tQueued = queue.enqueue(
                url = "https://media.test/v/10002.mp4",
                referer = "https://media.test/",
                useCookies = false,
                hint = "排队视频 B"
            )

            // 1b. 多线程并发入队与状态变更，确保不丢任务
            val threadCount = 4
            val perThread = 10
            val startLatch = CountDownLatch(1)
            val doneLatch = CountDownLatch(threadCount)
            for (t in 0 until threadCount) {
                pool.execute {
                    try {
                        startLatch.await(5, TimeUnit.SECONDS)
                        for (i in 0 until perThread) {
                            val idx = t * perThread + i
                            val task = queue.enqueue(
                                url = "https://cdn.media.test/concurrent/$idx.mp4",
                                hint = "并发任务 $idx"
                            )
                            if (idx % 3 == 0) {
                                queue.setVaultId(task.id, "vault_conc_$idx")
                                queue.pause(task.id)
                            }
                        }
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startLatch.countDown()
            assertTrue("并发入队应在超时前完成", doneLatch.await(10, TimeUnit.SECONDS))

            val expectedTotal = 2 + threadCount * perThread
            assertEquals("内存队列不应丢失任何并发任务", expectedTotal, queue.snapshot().size)

            queue.flushPersistenceForTest()
            assertTrue("持久化文件应已落盘且非空", storeFile.isFile && storeFile.length() > 0L)

            // 1c. 模拟进程重启：新建实例挂载同一文件并恢复
            val restarted = DownloadQueue(maxConcurrent = 3)
            restarted.attachPersistence(storeFile)
            val restoredCount = restarted.restorePersisted()
            assertEquals("重启后恢复任务数应与未完成任务一致", expectedTotal, restoredCount)

            val byUrl = restarted.snapshot().associateBy { it.task.url }
            val restoredA = byUrl["https://x.com/user/status/10001"]
            assertNotNull("任务 A 应恢复", restoredA)
            assertEquals("vault_id_10001", restoredA!!.task.vaultId)
            assertEquals(DownloadQueue.State.PAUSED, restoredA.state)
            assertEquals("https://video.twimg.com/ext_tw_video/10001.mp4", restoredA.task.directUrl)
            assertEquals("https://x.com/", restoredA.task.referer)
            assertTrue(restoredA.task.useCookies)
            assertEquals("私密视频 A", restoredA.task.hint)

            val restoredB = byUrl[tQueued.url]
            assertNotNull("任务 B 应恢复", restoredB)
            assertEquals(DownloadQueue.State.PAUSED, restoredB!!.state)

            // 验证并发任务的 vaultId 与状态完整恢复（冷启动恢复统一置为 PAUSED）
            for (idx in 0 until threadCount * perThread) {
                val entry = byUrl["https://cdn.media.test/concurrent/$idx.mp4"]
                assertNotNull("并发任务 $idx 应恢复", entry)
                if (idx % 3 == 0) {
                    assertEquals("vault_conc_$idx", entry!!.task.vaultId)
                }
                assertEquals(DownloadQueue.State.PAUSED, entry!!.state)
            }
        } finally {
            pool.shutdownNow()
            runCatching { tmpDir.deleteRecursively() }
        }
    }

    // ---------------------------------------------------------------- removeTerminal 边界（4.5.3）

    @Test
    fun downloadQueue_removeTerminal_removesFailedAndDone_refusesRunning() {
        val queue = DownloadQueue(maxConcurrent = 2)
        val runningTask = queue.enqueue("https://media.test/running.mp4")
        val failedTask = queue.enqueue("https://media.test/failed.mp4")
        val doneTask = queue.enqueue("https://media.test/done.mp4")

        val taken1 = queue.takeNext()
        assertEquals(runningTask.id, taken1?.id)
        val taken2 = queue.takeNext()
        assertEquals(failedTask.id, taken2?.id)

        queue.markFailed(failedTask.id, "network timeout")
        assertTrue(queue.removeTerminal(failedTask.id))
        assertFalse(queue.snapshot().any { it.id == failedTask.id })

        // 正在运行的任务不可被 removeTerminal 移除
        assertFalse(queue.removeTerminal(runningTask.id))
        assertTrue(queue.snapshot().any { it.id == runningTask.id && it.state == DownloadQueue.State.RUNNING })

        // 排队中的任务也不可被 removeTerminal 移除
        assertFalse(queue.removeTerminal(doneTask.id))
        val taken3 = queue.takeNext()
        assertEquals(doneTask.id, taken3?.id)
        queue.markDone(doneTask.id)
        assertTrue(queue.removeTerminal(doneTask.id))
        assertFalse(queue.snapshot().any { it.id == doneTask.id })
    }

    @Test
    fun downloadEngine_validateMedia_rejectsNullAndTinyFileAndDeletesIt() {
        val queue = DownloadQueue(maxConcurrent = 1)
        val runner = YtDlpRunner(context)
        val logs = mutableListOf<String>()
        val host = object : DownloadEngine.Host {
            override fun log(text: String) { logs += text }
            override fun progress(url: String, percent: Float, eta: Long, detail: String) {}
            override fun done(fileName: String, galleryUri: String?, sizeBytes: Long, mime: String, vaulted: Boolean) {}
            override fun failed(message: String) {}
            override fun queued(remaining: Int) {}
            override fun updateNotification(progress: Float, hint: String?, detail: String) {}
            override fun launchWorkers() {}
            override fun activeWorkers(): Int = 1
        }
        val engine = DownloadEngine(context, queue, runner, host)
        assertNull(engine.validateMedia(null))

        val tiny = File.createTempFile("vidsave_tiny_", ".mp4")
        tiny.writeBytes(ByteArray(128) { 0x55 })
        try {
            assertNull("过小残片必须被 validateMedia 拒绝并返回 null", engine.validateMedia(tiny))
            assertFalse("被拒绝的残片文件应被自动删除", tiny.exists())
        } finally {
            runCatching { tiny.delete() }
        }
    }

    // ---------------------------------------------------------------- 冷启动恢复统一 PAUSED（4.6.0）

    @Test
    fun downloadQueue_restorePersisted_restoresQueuedTasksAsPausedAndResumable() {
        val tmpDir = Files.createTempDirectory("vidsave_460_restore").toFile()
        val storeFile = File(tmpDir, "download_queue.json")
        try {
            val firstSession = DownloadQueue(maxConcurrent = 2)
            firstSession.attachPersistence(storeFile)
            val queuedTask = firstSession.enqueue(
                url = "https://media.test/v460/queued.mp4",
                hint = "待下载任务"
            )
            assertEquals(DownloadQueue.State.QUEUED, firstSession.stateOf(queuedTask.id))
            firstSession.flushPersistenceForTest()

            val restarted = DownloadQueue(maxConcurrent = 2)
            restarted.attachPersistence(storeFile)
            assertEquals(1, restarted.restorePersisted())

            val restored = restarted.snapshot().single()
            assertEquals("https://media.test/v460/queued.mp4", restored.task.url)
            assertEquals(
                "冷启动恢复的 QUEUED 任务应统一置为 PAUSED，避免无 Service 调度时卡死",
                DownloadQueue.State.PAUSED,
                restored.state
            )
            assertFalse("恢复后均为 PAUSED，不应被误判为有活跃任务", restarted.hasWork())

            assertTrue("恢复为 PAUSED 后应可正常 resume()", restarted.resume(restored.id))
            assertEquals(DownloadQueue.State.QUEUED, restarted.stateOf(restored.id))
            assertEquals(restored.id, restarted.takeNext()?.id)
            assertEquals(DownloadQueue.State.RUNNING, restarted.stateOf(restored.id))
        } finally {
            runCatching { tmpDir.deleteRecursively() }
        }
    }

    @Test
    fun enqueue_preservesExplicitVaultIdForRetryResume() {
        val q = DownloadQueue(maxConcurrent = 1)
        val task = q.enqueue(
            url = "https://media.example.org/cn/fc2-ppv-4413473",
            hint = "fc2-ppv-4413473",
            vaultId = "vault_keep_001"
        )
        assertEquals("vault_keep_001", task.vaultId)
        val snapshot = q.snapshot().single()
        assertEquals("vault_keep_001", snapshot.task.vaultId)
    }
}
