package com.vidsave.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.FfmpegCheck
import com.vidsave.app.util.WebViewExtractor
import com.vidsave.app.util.YtDlpRunner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 守卫 yt-dlp 命令行参数构造、残片清理与 FfmpegCheck 负缓存/可中断锁逻辑：
 * 杜绝混入无效参数（如 --proto），确保 HLS 始终走 m3u8:native，模板 % 正确转义，失败残片完整清理。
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

    private fun optionValue(cmd: List<String>, flag: String): String? {
        val idx = cmd.indexOf(flag)
        return if (idx >= 0 && idx + 1 < cmd.size) cmd[idx + 1] else null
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
            assertTrue(
                "HLS 必须无条件传 --downloader m3u8:native：$hlsCmd",
                dlIdx >= 0 && dlIdx + 1 < hlsCmd.size && hlsCmd[dlIdx + 1] == "m3u8:native"
            )
        } finally {
            runCatching { outDir.deleteRecursively() }
        }
    }

    @Test
    fun buildHlsRequest_alwaysPassesNativeDownloader_whenFfmpegUsableAndUnusable() = runBlocking {
        FfmpegCheck.markReady()
        val runner = YtDlpRunner(context)
        val outDir = File.createTempFile("vs_hls_dl_", "").apply { delete(); mkdirs() }
        val fakeNativeDir = File.createTempFile("vs_native_", "").apply { delete(); mkdirs() }
        val libDir = File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib").apply { mkdirs() }
        val fakeBin = File(fakeNativeDir, "libffmpeg.so").apply { writeText("elf") }
        val fakeSo = File(libDir, "libavcodec.so").apply { writeText("so") }
        val prevNativeLibDir = context.applicationInfo.nativeLibraryDir
        val found = WebViewExtractor.Found(
            url = "https://cdn.example.com/hls/playlist.m3u8",
            referer = "https://example.com/video/1",
            cookie = null,
            title = null
        )
        try {
            // ffmpeg 可用时也必须传 --downloader m3u8:native，同时保留 --merge-output-format mp4
            context.applicationInfo.nativeLibraryDir = fakeNativeDir.absolutePath
            FfmpegCheck.setCachedForTest(FfmpegCheck.Status(true, 4096L, "ffmpeg version 7.1.1"))
            val cmdUsable = runner.buildHlsRequest(found, outDir, "hls_ok").buildCommand()
            assertAllLongFlagsAllowed(cmdUsable)
            assertEquals("m3u8:native", optionValue(cmdUsable, "--downloader"))
            assertEquals("mp4", optionValue(cmdUsable, "--merge-output-format"))

            // ffmpeg 不可用时同样传 --downloader m3u8:native，且不传 --merge-output-format
            FfmpegCheck.setCachedForTest(FfmpegCheck.Status(false, 4096L, "test unavailable"))
            val cmdUnusable = runner.buildHlsRequest(found, outDir, "hls_no_ff").buildCommand()
            assertAllLongFlagsAllowed(cmdUnusable)
            assertEquals("m3u8:native", optionValue(cmdUnusable, "--downloader"))
            assertFalse("--merge-output-format" in cmdUnusable)
        } finally {
            FfmpegCheck.setCachedForTest(null)
            context.applicationInfo.nativeLibraryDir = prevNativeLibDir
            runCatching { fakeBin.delete() }
            runCatching { fakeSo.delete() }
            runCatching { fakeNativeDir.deleteRecursively() }
            runCatching { outDir.deleteRecursively() }
        }
    }

    @Test
    fun buildRequest_preferBestFalse_prefersHttpProtocolFormats() {
        val runner = YtDlpRunner(context)
        val outDir = File.createTempFile("vs_pref_", "").apply { delete(); mkdirs() }
        try {
            val cmd = runner.buildRequest(
                url = "https://example.com/watch?v=2",
                outDir = outDir,
                stem = "fallback",
                referer = "https://example.com/",
                useCookies = false,
                preferBest = false
            ).buildCommand()
            assertAllLongFlagsAllowed(cmd)
            val fmt = optionValue(cmd, "-f")
            assertNotNull("应包含 -f 格式参数", fmt)
            assertTrue("preferBest=false 应优先选择 protocol^=http：$fmt", fmt!!.contains("[protocol^=http]"))
            assertEquals("mp4", optionValue(cmd, "--merge-output-format"))
        } finally {
            runCatching { outDir.deleteRecursively() }
        }
    }

    @Test
    fun buildStreamRequest_kindAudio_selectsAudioFormatAndTag() {
        val runner = YtDlpRunner(context)
        val outDir = File.createTempFile("vs_audio_", "").apply { delete(); mkdirs() }
        try {
            val cmd = runner.buildStreamRequest(
                url = "https://example.com/watch?v=3",
                outDir = outDir,
                stem = "track",
                referer = "https://example.com/",
                useCookies = false,
                kind = "a"
            ).buildCommand()
            assertAllLongFlagsAllowed(cmd)
            val outTpl = optionValue(cmd, "-o")
            assertNotNull("应包含 -o 输出模板", outTpl)
            assertTrue("纯音频输出模板应以 .a.%(ext)s 结尾：$outTpl", outTpl!!.endsWith("track.a.%(ext)s"))
            val fmt = optionValue(cmd, "-f")
            assertNotNull("应包含 -f 格式参数", fmt)
            assertTrue("纯音频格式应以 ba[acodec^=mp4a] 优先：$fmt", fmt!!.startsWith("ba[acodec^=mp4a]"))
        } finally {
            runCatching { outDir.deleteRecursively() }
        }
    }

    @Test
    fun buildRequests_useCookiesTrue_attachesCookiesFlag() = runBlocking {
        FfmpegCheck.markReady()
        val runner = YtDlpRunner(context)
        val outDir = File.createTempFile("vs_ck_", "").apply { delete(); mkdirs() }
        val cookieFile = File(outDir, "cookies.txt").apply {
            writeText("# Netscape HTTP Cookie File\nexample.com\tFALSE\t/\tTRUE\t0\tsid\tabc\n")
        }
        try {
            val r1 = runner.buildRequest(
                url = "https://example.com/watch?v=4",
                outDir = outDir,
                stem = "demo",
                referer = null,
                useCookies = true,
                preferBest = true,
                cookieFile = cookieFile
            ).buildCommand()
            assertAllLongFlagsAllowed(r1)
            assertEquals(cookieFile.absolutePath, optionValue(r1, "--cookies"))

            val r2 = runner.buildStreamRequest(
                url = "https://example.com/watch?v=4",
                outDir = outDir,
                stem = "demo",
                referer = null,
                useCookies = true,
                kind = "a",
                cookieFile = cookieFile
            ).buildCommand()
            assertAllLongFlagsAllowed(r2)
            assertEquals(cookieFile.absolutePath, optionValue(r2, "--cookies"))

            val r3 = runner.buildSimpleRequest(
                url = "https://example.com/watch?v=4",
                outDir = outDir,
                stem = "demo",
                referer = null,
                useCookies = true,
                cookieFile = cookieFile
            ).buildCommand()
            assertAllLongFlagsAllowed(r3)
            assertEquals(cookieFile.absolutePath, optionValue(r3, "--cookies"))

            val r4 = runner.buildHlsRequest(
                found = WebViewExtractor.Found(
                    url = "https://cdn.example.com/hls/playlist.m3u8",
                    referer = null,
                    cookie = null,
                    title = null
                ),
                outDir = outDir,
                base = "hls_ck",
                cookieFile = cookieFile
            ).buildCommand()
            assertAllLongFlagsAllowed(r4)
            assertEquals(cookieFile.absolutePath, optionValue(r4, "--cookies"))

            // useCookies=false 时即使传入 cookieFile 也不应附带 --cookies
            val rNoCookie = runner.buildRequest(
                url = "https://example.com/watch?v=4",
                outDir = outDir,
                stem = "demo",
                referer = null,
                useCookies = false,
                preferBest = true,
                cookieFile = cookieFile
            ).buildCommand()
            assertFalse("--cookies" in rNoCookie)
        } finally {
            runCatching { outDir.deleteRecursively() }
        }
    }

    @Test
    fun buildRequests_percentInBaseOrStem_escapesPercentForYtDlpTemplate() = runBlocking {
        FfmpegCheck.markReady()
        val runner = YtDlpRunner(context)
        val outDir = File.createTempFile("vs_pct_50%_", "").apply { delete(); mkdirs() }
        try {
            val hlsCmd = runner.buildHlsRequest(
                found = WebViewExtractor.Found(
                    url = "https://cdn.example.com/hls/playlist.m3u8",
                    referer = null,
                    cookie = null,
                    title = null
                ),
                outDir = outDir,
                base = "clip_100%_%(title)s"
            ).buildCommand()
            val hlsOut = optionValue(hlsCmd, "-o")
            assertNotNull(hlsOut)
            assertTrue(
                "HLS 输出模板应转义 outDir 中的 %：$hlsOut",
                hlsOut!!.contains("vs_pct_50%%_")
            )
            assertTrue(
                "HLS 输出模板应将字面 base 中的 % 转义为 %% 并保留末尾 .%(ext)s：$hlsOut",
                hlsOut.endsWith("${File.separator}clip_100%%_%%(title)s.%(ext)s")
            )

            val reqOut = optionValue(
                runner.buildRequest(
                    url = "https://example.com/watch?v=5",
                    outDir = outDir,
                    stem = "%(title).70s",
                    referer = null,
                    useCookies = false,
                    preferBest = true
                ).buildCommand(),
                "-o"
            )
            assertNotNull(reqOut)
            assertTrue("buildRequest 应转义 outDir 路径中的 %：$reqOut", reqOut!!.contains("vs_pct_50%%_"))
            assertTrue(
                "buildRequest 不应转义主通道 yt-dlp 模板 stem：$reqOut",
                reqOut.endsWith("${File.separator}%(title).70s.%(ext)s")
            )

            val streamOut = optionValue(
                runner.buildStreamRequest(
                    url = "https://example.com/watch?v=5",
                    outDir = outDir,
                    stem = "v1.%(title).50s",
                    referer = null,
                    useCookies = false,
                    kind = "v"
                ).buildCommand(),
                "-o"
            )
            assertNotNull(streamOut)
            assertTrue("buildStreamRequest 应转义 outDir 路径中的 %：$streamOut", streamOut!!.contains("vs_pct_50%%_"))
            assertTrue(
                "buildStreamRequest 不应转义主通道 yt-dlp 模板 stem：$streamOut",
                streamOut.endsWith("${File.separator}v1.%(title).50s.v.%(ext)s")
            )

            val simpleOut = optionValue(
                runner.buildSimpleRequest(
                    url = "https://example.com/watch?v=5",
                    outDir = outDir,
                    stem = "%(title).70s",
                    referer = null,
                    useCookies = false
                ).buildCommand(),
                "-o"
            )
            assertNotNull(simpleOut)
            assertTrue("buildSimpleRequest 应转义 outDir 路径中的 %：$simpleOut", simpleOut!!.contains("vs_pct_50%%_"))
            assertTrue(
                "buildSimpleRequest 不应转义主通道 yt-dlp 模板 stem：$simpleOut",
                simpleOut.endsWith("${File.separator}%(title).70s.%(ext)s")
            )
        } finally {
            runCatching { outDir.deleteRecursively() }
        }
    }

    @Test
    fun listAllAttemptFiles_capturesAllTempPartials_andSupportsFailureCleanup() {
        val runner = YtDlpRunner(context)
        val outDir = File.createTempFile("vs_partials_", "").apply { delete(); mkdirs() }
        try {
            val preExisting = File(outDir, "v1.old.mp4").apply { writeText("old") }
            val metaFile = File(outDir, "v1.meta").apply { writeText("{}") }
            val otherVault = File(outDir, "v2.mp4.part").apply { writeText("other") }

            val before = setOf(preExisting.name)

            val partZero = File(outDir, "v1.mp4.part").apply { createNewFile() }
            val partFrag = File(outDir, "v1.mp4.part-Frag7").apply { writeText("frag") }
            val ytdl = File(outDir, "v1.mp4.ytdl").apply { writeText("ytdl") }
            val temp = File(outDir, "v1.video.temp").apply { writeText("tmp") }
            val hlsTmp = File(outDir, "v1.hls_tmp.ts").apply { writeText("ts") }
            val normal = File(outDir, "v1.mp4").apply { writeText("mp4") }

            val captured = runner.listAllAttemptFiles(outDir, before, vaultId = "v1")
            val names = captured.map { it.name }.toSet()

            assertEquals(
                setOf(partZero.name, partFrag.name, ytdl.name, temp.name, hlsTmp.name, normal.name),
                names
            )
            assertFalse("前置快照文件不应被列为本次残片", preExisting.name in names)
            assertFalse(".meta 元数据不应被列为残片", metaFile.name in names)
            assertFalse("其他 vaultId 的文件不应被误抓", otherVault.name in names)

            // 模拟失败分支清理
            captured.forEach { it.delete() }
            assertFalse(partZero.exists())
            assertFalse(partFrag.exists())
            assertFalse(ytdl.exists())
            assertFalse(temp.exists())
            assertFalse(hlsTmp.exists())
            assertFalse(normal.exists())
            assertTrue("前置文件应保留", preExisting.exists())
            assertTrue(".meta 文件应保留", metaFile.exists())
            assertTrue("其他 vaultId 文件应保留", otherVault.exists())
        } finally {
            runCatching { outDir.deleteRecursively() }
        }
    }

    @Test
    fun ffmpegCheck_missingLibrary_onlyTransientBeforeInitFinished() {
        val notFound = FfmpegCheck.Status(
            usable = false,
            pageSize = 4096L,
            reason = "依赖库找不到（LD_LIBRARY_PATH 没生效？）（exit=1）library \"libavcodec.so\" not found"
        )
        val missingDir = FfmpegCheck.Status(
            usable = false,
            pageSize = 4096L,
            reason = "FFmpeg.init() 没解出依赖库：/data/lib 不存在"
        )
        val timeout = FfmpegCheck.Status(
            usable = false,
            pageSize = 4096L,
            reason = "libffmpeg.so -version 10 秒没返回（卡住了）"
        )

        assertFalse("初始化未完成时 not found 应视为瞬态不缓存", FfmpegCheck.isDeterministicIncompatibility(notFound, initFinished = false))
        assertTrue("初始化完成后 not found 应允许负缓存", FfmpegCheck.isDeterministicIncompatibility(notFound, initFinished = true))

        assertFalse("初始化未完成时目录不存在应视为瞬态不缓存", FfmpegCheck.isDeterministicIncompatibility(missingDir, initFinished = false))
        assertTrue("初始化完成后目录不存在应允许负缓存", FfmpegCheck.isDeterministicIncompatibility(missingDir, initFinished = true))

        assertFalse("超时在初始化前不应负缓存", FfmpegCheck.isDeterministicIncompatibility(timeout, initFinished = false))
        assertFalse("超时在初始化后也不应负缓存", FfmpegCheck.isDeterministicIncompatibility(timeout, initFinished = true))
    }

    @Test
    fun ffmpegCheck_status_lockIsInterruptible() {
        FfmpegCheck.setCachedForTest(null)
        FfmpegCheck.probeLock.lock()
        try {
            val started = CountDownLatch(1)
            val done = CountDownLatch(1)
            var result: FfmpegCheck.Status? = null
            var wasInterrupted = false

            val worker = Thread {
                started.countDown()
                result = FfmpegCheck.status(context)
                wasInterrupted = Thread.currentThread().isInterrupted
                done.countDown()
            }
            worker.start()
            assertTrue(started.await(2, TimeUnit.SECONDS))

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!FfmpegCheck.probeLock.hasQueuedThreads() && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue("工作线程应阻塞在 probeLock 上", FfmpegCheck.probeLock.hasQueuedThreads())

            worker.interrupt()
            assertTrue("中断应立即唤醒等待 probeLock 的线程", done.await(2, TimeUnit.SECONDS))
            worker.join(2_000)

            assertNotNull(result)
            assertFalse(result!!.usable)
            assertTrue("应返回中断原因：${result!!.reason}", result!!.reason.contains("中断"))
            assertTrue("中断标志位应被保留", wasInterrupted)
        } finally {
            FfmpegCheck.probeLock.unlock()
            FfmpegCheck.setCachedForTest(null)
        }
    }
}
