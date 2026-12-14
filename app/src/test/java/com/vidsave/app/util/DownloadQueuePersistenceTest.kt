package com.vidsave.app.util

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadQueuePersistenceTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun noopHost(): DownloadEngine.Host = object : DownloadEngine.Host {
        override fun log(text: String) {}
        override fun progress(url: String, percent: Float, eta: Long, detail: String) {}
        override fun done(fileName: String, galleryUri: String?, sizeBytes: Long, mime: String, vaulted: Boolean) {}
        override fun failed(message: String) {}
        override fun queued(remaining: Int) {}
        override fun updateNotification(progress: Float, hint: String?, detail: String) {}
        override fun launchWorkers() {}
        override fun activeWorkers(): Int = 1
    }

    @Test
    fun persistAndRestore_preservesPausedAndFailedVaultIdAndHlsCacheDirName() {
        val tmpDir = Files.createTempDirectory("vidsave_467_persist").toFile()
        val storeFile = File(tmpDir, "download_queue.json")
        try {
            val queue = DownloadQueue(maxConcurrent = 3)
            queue.attachPersistence(storeFile)

            // 1. PAUSED 私密 HLS 任务（同时携带 vaultId 与 hlsCacheDirName）
            val tPaused = queue.enqueue(
                url = "https://media.example.org/cn/v/paused-hls",
                referer = "https://media.example.org/",
                useCookies = false,
                hint = "暂停的私密 HLS"
            )
            assertEquals(tPaused.id, queue.takeNext()?.id)
            queue.setVaultId(tPaused.id, "vault_paused_01")
            queue.setHlsCacheDirName(tPaused.id, ".hls_cache_1122334455667788")
            assertTrue(queue.pause(tPaused.id))

            // 2. FAILED 带断点任务（vaultId + hlsCacheDirName）
            val tFailedBreakpoint = queue.enqueue(
                url = "https://video.example.com/v/failed-bp",
                hint = "失败带断点任务"
            )
            assertEquals(tFailedBreakpoint.id, queue.takeNext()?.id)
            queue.setVaultId(tFailedBreakpoint.id, "vault_failed_02")
            queue.setHlsCacheDirName(tFailedBreakpoint.id, ".hls_cache_aabbccddeeff0011")
            queue.markFailed(tFailedBreakpoint.id, "网络中断，断点已保留")

            // 3. FAILED 近期普通任务（无断点）
            val tFailedRecent = queue.enqueue(
                url = "https://media.test/recent-fail.mp4",
                hint = "近期失败任务"
            )
            assertEquals(tFailedRecent.id, queue.takeNext()?.id)
            queue.markFailed(tFailedRecent.id, "连接超时")

            // 4. DONE 已完成任务（不应持久化）
            val tDone = queue.enqueue(
                url = "https://media.test/done.mp4",
                hint = "已完成任务"
            )
            assertEquals(tDone.id, queue.takeNext()?.id)
            queue.markDone(tDone.id)

            queue.flushPersistenceForTest()
            assertTrue("持久化文件应存在且非空", storeFile.isFile && storeFile.length() > 0L)

            // 模拟进程重启恢复
            val restarted = DownloadQueue(maxConcurrent = 3)
            restarted.attachPersistence(storeFile)
            val restoredCount = restarted.restorePersisted()
            assertEquals("应恢复 PAUSED + 2 条 FAILED，跳过 DONE", 3, restoredCount)

            val byUrl = restarted.snapshot().associateBy { it.task.url }

            val restoredPaused = byUrl["https://media.example.org/cn/v/paused-hls"]
            assertNotNull(restoredPaused)
            assertEquals(DownloadQueue.State.PAUSED, restoredPaused!!.state)
            assertEquals("vault_paused_01", restoredPaused.task.vaultId)
            assertEquals(".hls_cache_1122334455667788", restoredPaused.task.hlsCacheDirName)

            val restoredFailedBp = byUrl["https://video.example.com/v/failed-bp"]
            assertNotNull(restoredFailedBp)
            assertEquals(DownloadQueue.State.FAILED, restoredFailedBp!!.state)
            assertEquals("vault_failed_02", restoredFailedBp.task.vaultId)
            assertEquals(".hls_cache_aabbccddeeff0011", restoredFailedBp.task.hlsCacheDirName)
            assertEquals("网络中断，断点已保留", restoredFailedBp.error)

            val restoredFailedRecent = byUrl["https://media.test/recent-fail.mp4"]
            assertNotNull(restoredFailedRecent)
            assertEquals(DownloadQueue.State.FAILED, restoredFailedRecent!!.state)
            assertNull(restoredFailedRecent.task.vaultId)
            assertNull(restoredFailedRecent.task.hlsCacheDirName)
            assertEquals("连接超时", restoredFailedRecent.error)

            assertNull("DONE 任务不应被恢复", byUrl["https://media.test/done.mp4"])
        } finally {
            runCatching { tmpDir.deleteRecursively() }
        }
    }

    @Test
    fun restorePersisted_legacyJsonWithoutVaultIdOrHlsCacheDirName_isBackwardCompatible() {
        val tmpDir = Files.createTempDirectory("vidsave_467_legacy").toFile()
        val storeFile = File(tmpDir, "download_queue.json")
        try {
            // 构造旧版 JSON：缺 vaultId / hlsCacheDirName / state，以及显式 JSON null 与非法路径遍历值
            storeFile.writeText(
                """
                [
                  {
                    "url": "https://media.test/legacy-minimal.mp4",
                    "useCookies": false,
                    "hint": "旧版条目"
                  },
                  {
                    "url": "https://media.test/legacy-nulls.mp4",
                    "referer": null,
                    "useCookies": true,
                    "hint": null,
                    "directUrl": null,
                    "vaultId": null,
                    "hlsCacheDirName": null,
                    "state": "PAUSED"
                  },
                  {
                    "url": "https://media.test/invalid-cache-name.mp4",
                    "hlsCacheDirName": "../escape",
                    "state": "PAUSED"
                  }
                ]
                """.trimIndent()
            )

            val restarted = DownloadQueue(maxConcurrent = 2)
            restarted.attachPersistence(storeFile)
            val restoredCount = restarted.restorePersisted()
            assertEquals(3, restoredCount)

            val byUrl = restarted.snapshot().associateBy { it.task.url }

            val minimal = byUrl["https://media.test/legacy-minimal.mp4"]
            assertNotNull(minimal)
            assertEquals(DownloadQueue.State.PAUSED, minimal!!.state)
            assertNull(minimal.task.vaultId)
            assertNull(minimal.task.hlsCacheDirName)
            assertEquals("旧版条目", minimal.task.hint)

            val nulls = byUrl["https://media.test/legacy-nulls.mp4"]
            assertNotNull(nulls)
            assertEquals(DownloadQueue.State.PAUSED, nulls!!.state)
            assertNull("显式 JSON null 不得解析为字符串 \"null\"", nulls.task.vaultId)
            assertNull("显式 JSON null 不得解析为字符串 \"null\"", nulls.task.hlsCacheDirName)
            assertNull(nulls.task.referer)
            assertNull(nulls.task.hint)
            assertTrue(nulls.task.useCookies)

            val invalidCache = byUrl["https://media.test/invalid-cache-name.mp4"]
            assertNotNull(invalidCache)
            assertNull("非法路径遍历目录名必须被丢弃", invalidCache!!.task.hlsCacheDirName)
        } finally {
            runCatching { tmpDir.deleteRecursively() }
        }
    }

    @Test
    fun restorePersisted_dropsExpiredNonBreakpointFailed_keepsBreakpointFailed() {
        val tmpDir = Files.createTempDirectory("vidsave_467_failed_ttl").toFile()
        val storeFile = File(tmpDir, "download_queue.json")
        try {
            val expiredTs = System.currentTimeMillis() - (48L * 60L * 60L * 1000L)
            storeFile.writeText(
                """
                [
                  {
                    "url": "https://media.test/expired-no-bp.mp4",
                    "state": "FAILED",
                    "error": "old error",
                    "failedAtMs": $expiredTs
                  },
                  {
                    "url": "https://media.test/expired-with-bp.mp4",
                    "hlsCacheDirName": ".hls_cache_9988776655443322",
                    "state": "FAILED",
                    "error": "network lost",
                    "failedAtMs": $expiredTs
                  }
                ]
                """.trimIndent()
            )

            val restarted = DownloadQueue(maxConcurrent = 2)
            restarted.attachPersistence(storeFile)
            assertEquals(1, restarted.restorePersisted())

            val entry = restarted.snapshot().single()
            assertEquals("https://media.test/expired-with-bp.mp4", entry.task.url)
            assertEquals(DownloadQueue.State.FAILED, entry.state)
            assertEquals(".hls_cache_9988776655443322", entry.task.hlsCacheDirName)
        } finally {
            runCatching { tmpDir.deleteRecursively() }
        }
    }

    @Test
    fun removeFinished_persistsRemovalOfFailedTasks() {
        val tmpDir = Files.createTempDirectory("vidsave_467_clear_failed").toFile()
        val storeFile = File(tmpDir, "download_queue.json")
        try {
            val queue = DownloadQueue(maxConcurrent = 1)
            queue.attachPersistence(storeFile)
            val t = queue.enqueue("https://media.test/fail-to-clear.mp4")
            queue.takeNext()
            queue.markFailed(t.id, "404")
            queue.flushPersistenceForTest()
            assertTrue(storeFile.isFile)

            val removed = queue.removeFinished()
            assertEquals("removeFinished 应返回被移除的 FAILED 条目", 1, removed.size)
            assertEquals(t.id, removed.single().id)
            queue.flushPersistenceForTest()

            val restarted = DownloadQueue(maxConcurrent = 1)
            restarted.attachPersistence(storeFile)
            assertEquals("清除已结束后重启不应复活旧 FAILED 任务", 0, restarted.restorePersisted())
        } finally {
            runCatching { tmpDir.deleteRecursively() }
        }
    }

    @Test
    fun cleanupPausedCancelled_afterRestart_deletesPersistedHlsCacheDirInVaultAndPublicDir() {
        val tmpDir = Files.createTempDirectory("vidsave_467_cleanup").toFile()
        val storeFile = File(tmpDir, "download_queue.json")
        val vaultDir = VaultStore.dir(context)
        val vaultId = "vault_restart_cleanup_01"
        val vaultCacheName = ".hls_cache_deadbeef00112233"
        val vaultCacheDir = File(vaultDir, vaultCacheName)
        val vaultPartFile = File(vaultDir, "$vaultId.sample.mp4.part")

        val publicUrl = "https://media.example.org/cn/v/public-restart-cleanup"
        val publicWorkRoot = File(context.getExternalFilesDir(null) ?: context.filesDir, "work")
        val publicWorkDir = File(publicWorkRoot, DownloadEngine.stableWorkDirName(publicUrl))
        val publicCacheName = ".hls_cache_cafebabe44556677"
        val publicCacheDir = File(publicWorkDir, publicCacheName)

        try {
            // 1. 准备私密目录与公开目录中的断点文件与 .hls_cache_* 目录
            vaultCacheDir.mkdirs()
            File(vaultCacheDir, "000000.seg").writeBytes(ByteArray(1024) { 1 })
            vaultPartFile.writeBytes(ByteArray(512) { 2 })

            publicCacheDir.mkdirs()
            File(publicCacheDir, "000000.seg").writeBytes(ByteArray(1024) { 3 })

            // 2. 第一会话：记录 vaultId 与 hlsCacheDirName 并暂停落盘
            val firstSession = DownloadQueue(maxConcurrent = 2)
            firstSession.attachPersistence(storeFile)

            val tVault = firstSession.enqueue(url = "https://media.example.org/cn/v/vault-restart-cleanup")
            firstSession.takeNext()
            firstSession.setVaultId(tVault.id, vaultId)
            firstSession.setHlsCacheDirName(tVault.id, vaultCacheName)
            firstSession.pause(tVault.id)

            val tPublic = firstSession.enqueue(url = publicUrl)
            firstSession.takeNext()
            firstSession.setHlsCacheDirName(tPublic.id, publicCacheName)
            firstSession.pause(tPublic.id)

            firstSession.flushPersistenceForTest()

            // 3. 模拟进程重启：新建队列恢复，并用全新 DownloadEngine（无内存 pausedCleanupMeta）执行取消清理
            val restarted = DownloadQueue(maxConcurrent = 2)
            restarted.attachPersistence(storeFile)
            assertEquals(2, restarted.restorePersisted())

            val restoredByUrl = restarted.snapshot().associateBy { it.task.url }
            val restoredVaultTask = restoredByUrl["https://media.example.org/cn/v/vault-restart-cleanup"]!!.task
            val restoredPublicTask = restoredByUrl[publicUrl]!!.task

            assertEquals(vaultCacheName, restoredVaultTask.hlsCacheDirName)
            assertEquals(publicCacheName, restoredPublicTask.hlsCacheDirName)

            val engine = DownloadEngine(context, restarted, YtDlpRunner(context), noopHost())
            engine.cleanupPausedCancelled(restoredVaultTask)
            engine.cleanupPausedCancelled(restoredPublicTask)

            assertFalse("重启后取消私密 PAUSED 任务必须删除持久化的 .hls_cache_* 目录", vaultCacheDir.exists())
            assertFalse("重启后取消私密 PAUSED 任务必须删除对应的 .part 残片", vaultPartFile.exists())
            assertFalse("重启后取消公开 PAUSED 任务必须删除 .hls_cache_* 目录", publicCacheDir.exists())
            assertFalse("重启后取消公开 PAUSED 任务必须删除对应工作目录", publicWorkDir.exists())
        } finally {
            runCatching { vaultCacheDir.deleteRecursively() }
            runCatching { vaultPartFile.delete() }
            runCatching { publicWorkDir.deleteRecursively() }
            runCatching { tmpDir.deleteRecursively() }
        }
    }

    @Test
    fun updatePausedDetail_updatesPausedEntryDetailAndResetsProgress() {
        val queue = DownloadQueue(maxConcurrent = 1)
        val t = queue.enqueue(url = "https://media.example.org/cn/v/pagepuller-pause", hint = "页内兜底")
        assertEquals(t.id, queue.takeNext()?.id)
        queue.markProgress(t.id, 42f, "拉取中")
        assertTrue(queue.pause(t.id))
        queue.updatePausedDetail(t.id, "已暂停（不支持断点，继续将重拉）", -1f)

        val entry = queue.entryOf(t.id)
        assertNotNull(entry)
        assertEquals(DownloadQueue.State.PAUSED, entry!!.state)
        assertEquals("已暂停（不支持断点，继续将重拉）", entry.detail)
        assertEquals(-1f, entry.progress, 0.001f)
    }
}
