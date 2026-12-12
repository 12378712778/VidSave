package com.vidsave.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.DownloadEngine
import com.vidsave.app.util.VaultStore
import com.vidsave.app.util.YtDlpRunner
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * 4.4.9 热修单测：
 * 1. pause 后 resume 同一 taskId 不会被 YtDlpRunner 残留 tombstone 误杀；
 * 2. 跳转 SubNova 导字幕时，活跃交接文件在切后台清理中被短暂豁免，其余缓存即时清空，回前台后即删。
 */
@RunWith(RobolectricTestRunner::class)
class Patch449Test {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        VaultStore.clearTransientCaches(context, includeHandoff = true)
    }

    @After
    fun tearDown() {
        VaultStore.clearTransientCaches(context, includeHandoff = true)
    }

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

        // 恢复后真正进入 yt-dlp run()：不得命中误杀抛出 CancellationException
        val runResult = try {
            runner.run(YoutubeDLRequest("https://example.com/video"), procId) { _, _, _ -> }
        } catch (e: CancellationException) {
            fail("pause 后 resume 同一 taskId 不应被 YtDlpRunner 误杀: ${e.message}")
            return
        }
        // 在 Robolectric 环境中 YoutubeDL 未初始化会由 run() 收成非 0 Run，而不是误抛 CancellationException
        assertTrue("run() 应正常进入执行链路而非被提前取消", runResult.exitCode != 0 || runResult.error.isEmpty())
        assertFalse("run() 结束后不应残留 cancelledProcs", runner.isCancelled(procId))
    }

    @Test
    fun ytDlpRunner_unClearedKillStillCancelsBeforeExecute() {
        val runner = YtDlpRunner(context)
        val procId = DownloadEngine.procIdOf(43)

        runner.kill(procId)
        var caughtCancel = false
        try {
            runner.run(YoutubeDLRequest("https://example.com/video"), procId) { _, _, _ -> }
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("未恢复的已取消任务在 run() 入口必须被拦截", caughtCancel)
        assertFalse("被拦截后应自动清理 tombstone 避免泄漏", runner.isCancelled(procId))
    }

    @Test
    fun vaultStore_clearTransientCachesExemptsActiveSubNovaHandoffUntilCleared() {
        val handoffFile = File(VaultStore.tmpDir(context), "subnova_handoff.mp4").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val normalTmp = File(VaultStore.tmpDir(context), "other_tmp.mp4").apply {
            writeBytes(byteArrayOf(5, 6, 7, 8))
        }
        val thumbFile = VaultStore.thumbFile(context, "vid001").apply {
            writeBytes(byteArrayOf(9, 10))
        }

        // 跳转 SubNova 前标记活跃交接文件
        VaultStore.markActiveHandoff(handoffFile)

        // 切后台触发常规瞬态缓存清理
        VaultStore.clearTransientCaches(context)
        assertTrue("活跃 SubNova 交接文件在切后台时应被豁免", handoffFile.exists())
        assertFalse("普通 vault_tmp 缓存必须立即删除", normalTmp.exists())
        assertFalse("vault_thumbs 缩略图缓存必须立即删除", thumbFile.exists())

        // 回到 VidSave 前台触发清理交接文件
        VaultStore.clearActiveHandoff(context)
        assertFalse("回到前台调用 clearActiveHandoff 后交接文件必须立即删除", handoffFile.exists())
    }
}
