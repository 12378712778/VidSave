package com.vidsave.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.FfmpegCheck
import com.vidsave.app.util.WebViewExtractor
import com.vidsave.app.util.YtDlpRunner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * 守卫 yt-dlp 命令行参数构造：杜绝再次混入 yt-dlp 不识别的无效参数（如 --proto）导致全通道退出码 1。
 */
@RunWith(RobolectricTestRunner::class)
class YtDlpRunnerTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val allowedLongFlags = setOf(
        "--merge-output-format",
        "--downloader",
        "--no-mtime",
        "--no-playlist",
        "--no-warnings",
        "--retries",
        "--socket-timeout",
        "--concurrent-fragments",
        "--buffer-size",
        "--fragment-retries",
        "--extractor-retries",
        "--user-agent",
        "--add-header",
        "--cookies"
    )

    private fun assertAllLongFlagsAllowed(cmd: List<String>) {
        assertFalse("严禁包含 yt-dlp 不存在的 --proto 参数：$cmd", "--proto" in cmd)
        assertFalse("不应包含已废弃的 --hls-prefer-native 参数：$cmd", "--hls-prefer-native" in cmd)
        val longFlags = cmd.filter { it.startsWith("--") }
        val unknown = longFlags.filterNot { it in allowedLongFlags }
        assertTrue("存在未在白名单登记的 yt-dlp 参数：$unknown (完整命令=$cmd)", unknown.isEmpty())
    }

    @Test
    fun buildRequest_andVariants_emitOnlyValidYtDlpOptions() = runBlocking {
        FfmpegCheck.markReady()
        val runner = YtDlpRunner(context)
        val outDir = File.createTempFile("vs_ytdlp_", "").apply { delete(); mkdirs() }
        try {
            val r1 = runner.buildRequest(
                url = "https://example.com/watch?v=1",
                outDir = outDir,
                stem = "demo",
                referer = "https://example.com/",
                useCookies = false,
                preferBest = true
            )
            assertAllLongFlagsAllowed(r1.buildCommand())

            val r2 = runner.buildStreamRequest(
                url = "https://example.com/watch?v=1",
                outDir = outDir,
                stem = "demo",
                referer = "https://example.com/",
                useCookies = false,
                kind = "v"
            )
            assertAllLongFlagsAllowed(r2.buildCommand())

            val r3 = runner.buildSimpleRequest(
                url = "https://example.com/watch?v=1",
                outDir = outDir,
                stem = "demo",
                referer = "https://example.com/",
                useCookies = false
            )
            assertAllLongFlagsAllowed(r3.buildCommand())

            val r4 = runner.buildHlsRequest(
                found = WebViewExtractor.Found(
                    url = "https://cdn.example.com/hls/playlist.m3u8",
                    referer = "https://example.com/video/1",
                    cookie = null,
                    title = null
                ),
                outDir = outDir,
                base = "hls_demo"
            )
            val hlsCmd = r4.buildCommand()
            assertAllLongFlagsAllowed(hlsCmd)
            val dlIdx = hlsCmd.indexOf("--downloader")
            if (dlIdx >= 0) {
                assertTrue("HLS 降级应传 m3u8:native：$hlsCmd", dlIdx + 1 < hlsCmd.size && hlsCmd[dlIdx + 1] == "m3u8:native")
            }
        } finally {
            runCatching { outDir.deleteRecursively() }
        }
    }
}
