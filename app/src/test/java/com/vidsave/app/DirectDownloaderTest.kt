package com.vidsave.app

import com.vidsave.app.util.DirectDownloader
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class DirectDownloaderTest {

    private lateinit var server: MockWebServer
    private lateinit var tmpDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tmpDir = Files.createTempDirectory("dd_test").toFile()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        runCatching { tmpDir.deleteRecursively() }
    }

    /** 构造带标准 MP4 ftyp 文件头的假媒体负载 */
    private fun fakeMp4(size: Int): ByteArray {
        val b = ByteArray(size) { ((it * 31) and 0xFF).toByte() }
        // 00 00 00 18 'f' 't' 'y' 'p'
        b[0] = 0; b[1] = 0; b[2] = 0; b[3] = 0x18
        b[4] = 'f'.code.toByte(); b[5] = 't'.code.toByte()
        b[6] = 'y'.code.toByte(); b[7] = 'p'.code.toByte()
        return b
    }

    @Test
    fun download_parallelRangeWithWorkerRetry_reassemblesExactBytes() = runBlocking {
        val payload = fakeMp4(128 * 1024)
        val rangeCalls = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Length", payload.size)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("Content-Type", "video/mp4")
                }
                val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(400)
                // 故意让第 2 次 Range 请求返回 503，验证分片自动重试
                if (rangeCalls.incrementAndGet() == 2) {
                    return MockResponse().setResponseCode(503)
                }
                val parts = range.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt()
                val slice = payload.copyOfRange(start, end + 1)
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .addHeader("Content-Length", slice.size)
                    .setBody(Buffer().write(slice))
            }
        }

        val logs = mutableListOf<String>()
        val res = DirectDownloader.download(
            url = server.url("/video.mp4").toString(),
            referer = "https://x.com/",
            cookie = null,
            outDir = tmpDir,
            baseName = "clip",
            onLog = { logs += it },
            onProgress = { _, _, _ -> },
            rangeThresholdBytes = 32 * 1024L
        )

        assertTrue("应并发下载成功，实际 $res", res is DirectDownloader.Result.Success)
        val out = (res as DirectDownloader.Result.Success).file
        assertArrayEquals(payload, out.readBytes())
        assertTrue(logs.any { it.contains("并发") })
    }

    @Test
    fun download_detectsHlsRedirect() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(405)) // HEAD 不支持
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                .setBody("#EXTM3U\n#EXT-X-VERSION:3\n")
        )

        val res = DirectDownloader.download(
            url = server.url("/stream").toString(),
            referer = null,
            cookie = null,
            outDir = tmpDir,
            baseName = "hls",
            onLog = {},
            onProgress = { _, _, _ -> }
        )
        assertEquals(DirectDownloader.Result.RedirectToHls, res)
    }

    @Test
    fun download_rejectsHtmlInterceptPage() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "video/mp4")
                .setBody("<html><body>403 blocked</body></html>")
        )

        val res = DirectDownloader.download(
            url = server.url("/fake.mp4").toString(),
            referer = null,
            cookie = null,
            outDir = tmpDir,
            baseName = "blocked",
            onLog = {},
            onProgress = { _, _, _ -> }
        )
        assertTrue(res is DirectDownloader.Result.Failed)
        assertEquals(0, tmpDir.listFiles()?.size ?: 0)
    }
}
