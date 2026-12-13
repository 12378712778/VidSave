package com.vidsave.app

import com.vidsave.app.util.DirectDownloader
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Collections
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

    @Test
    fun download_resumesFromPersistedPartAndMeta() = runBlocking {
        val payload = fakeMp4(128 * 1024)
        // 预先写入前两块完整内容到 .part，并在 .part.meta 标记前 2 个 worker 已完成
        val partFile = File(tmpDir, "resumed.mp4.part")
        val metaFile = File(tmpDir, "resumed.mp4.part.meta")
        val workers = 4
        val partSize = (payload.size + workers - 1) / workers
        val partial = ByteArray(payload.size)
        System.arraycopy(payload, 0, partial, 0, partSize * 2)
        partFile.writeBytes(partial)
        metaFile.writeText("${payload.size}|$workers|${partSize};${partSize * 2};${partSize * 2};${partSize * 3}")

        val rangeRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Length", payload.size)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("Content-Type", "video/mp4")
                }
                rangeRequests.incrementAndGet()
                val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(400)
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
            url = server.url("/resumed.mp4").toString(),
            referer = null,
            cookie = null,
            outDir = tmpDir,
            baseName = "resumed",
            onLog = { logs += it },
            onProgress = { _, _, _ -> },
            rangeThresholdBytes = 32 * 1024L
        )

        assertTrue("断点续传应成功，实际 $res", res is DirectDownloader.Result.Success)
        val out = (res as DirectDownloader.Result.Success).file
        assertArrayEquals(payload, out.readBytes())
        assertEquals("应只请求剩余 2 个分片", 2, rangeRequests.get())
        assertTrue(logs.any { it.contains("断点进度") })
        assertTrue("完成后应清理 meta 文件", !metaFile.exists())
    }

    @Test
    fun directDownloader_parallelWeakNetworkRetryFallback_preservesPartAndMeta() = runBlocking {
        val payload = fakeMp4(128 * 1024)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Length", payload.size)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("Content-Type", "video/mp4")
                }
                val range = request.getHeader("Range")
                if (range != null && range.startsWith("bytes=0-")) {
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
                // 模拟弱网下其余分片持续 503（非 200，rangeUnsupported = false）
                return MockResponse().setResponseCode(503)
            }
        }

        val res = DirectDownloader.download(
            url = server.url("/weak_video.mp4").toString(),
            referer = null,
            cookie = null,
            outDir = tmpDir,
            baseName = "weak_clip",
            onLog = {},
            onProgress = { _, _, _ -> },
            rangeThresholdBytes = 32 * 1024L
        )

        assertTrue("弱网分片失败应返回 Failed，实际 $res", res is DirectDownloader.Result.Failed)
        val partFile = File(tmpDir, "weak_clip.mp4.part")
        val metaFile = File(tmpDir, "weak_clip.mp4.part.meta")
        assertTrue("RetryFallback(rangeUnsupported = false) 不应删除 .part", partFile.isFile)
        assertTrue("RetryFallback(rangeUnsupported = false) 不应删除 .part.meta", metaFile.isFile)
    }

    @Test
    fun directDownloader_isNoSpaceError_identifiesEnospcAndIgnoresNetworkErrors() {
        assertTrue(
            "ENOSPC 应识别为磁盘空间不足",
            DirectDownloader.isNoSpaceError(IOException("write failed: ENOSPC (No space left on device)"))
        )
        assertFalse(
            "普通网络错误不应误判为磁盘空间不足",
            DirectDownloader.isNoSpaceError(IOException("Connection reset"))
        )
    }

    @Test
    fun download_chunk0DisconnectUnder64Bytes_doesNotFlushOrAdvanceAndSucceedsOnRetry() = runBlocking {
        val payload = fakeMp4(128 * 1024)
        val chunk0Attempts = AtomicInteger(0)
        val chunk0Ranges = Collections.synchronizedList(mutableListOf<String>())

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
                val parts = range.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt()

                if (start == 0) {
                    chunk0Ranges += range
                    // 第 1 次 Chunk 0 仅返回不足 64 字节的未校验残片并断开，验证不会落盘也不会推进断点
                    if (chunk0Attempts.incrementAndGet() == 1) {
                        val truncatedGarbage = ByteArray(32) { 0xEE.toByte() }
                        return MockResponse()
                            .setResponseCode(206)
                            .addHeader("Content-Range", "bytes 0-$end/${payload.size}")
                            .setBody(Buffer().write(truncatedGarbage))
                            .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                    }
                }

                val slice = payload.copyOfRange(start, end + 1)
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .addHeader("Content-Length", slice.size)
                    .setBody(Buffer().write(slice))
            }
        }

        val res = DirectDownloader.download(
            url = server.url("/short_chunk0.mp4").toString(),
            referer = null,
            cookie = null,
            outDir = tmpDir,
            baseName = "short_chunk0",
            onLog = {},
            onProgress = { _, _, _ -> },
            rangeThresholdBytes = 32 * 1024L
        )

        assertTrue("重试后应完整下载成功，实际 $res", res is DirectDownloader.Result.Success)
        val out = (res as DirectDownloader.Result.Success).file
        assertArrayEquals("未校验残片不得写入目标文件", payload, out.readBytes())
        assertEquals("Chunk 0 应经历 1 次不足 64B 断连 + 1 次从 0 重试", 2, chunk0Attempts.get())
        assertTrue(
            "Chunk 0 重试必须仍从 bytes=0- 开始（不得推进断点），实际: $chunk0Ranges",
            chunk0Ranges.size == 2 && chunk0Ranges.all { it.startsWith("bytes=0-") }
        )
    }

    @Test
    fun directDownloader_looksLikeMedia_strictlyValidates0x47MpegTsHeader() {
        // GIF89a 以 'G'(0x47) 开头，含非打印二进制字节，仍必须被拒绝
        val gif89a = byteArrayOf(
            'G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(),
            '9'.code.toByte(), 'a'.code.toByte(), 0x01, 0x00, 0x01, 0x00, 0x80.toByte(), 0x00, 0x00
        )
        assertFalse("GIF89a 不应误判为 MPEG-TS", DirectDownloader.looksLikeMedia(gif89a))

        // 以 'G'(0x47) 开头的纯文本 HTTP 请求/错误页必须返回 false
        assertFalse(
            "纯文本 HTTP 请求行不应误判为媒体",
            DirectDownloader.looksLikeMedia("GET / HTTP/1.1\r\nHost: example.com\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        )
        assertFalse(
            "纯文本 Gateway Timeout 不应误判为媒体",
            DirectDownloader.looksLikeMedia("Gateway Timeout".toByteArray(Charsets.ISO_8859_1))
        )

        // 合法 188 字节对齐的 MPEG-TS 包应返回 true
        val validTs = ByteArray(188 * 2)
        validTs[0] = 0x47
        validTs[1] = 0x40 // TEI=0, PUSI=1
        validTs[2] = 0x00
        validTs[3] = 0x10 // AFC=01 (payload only)
        validTs[188] = 0x47
        validTs[189] = 0x00
        validTs[190] = 0x01
        validTs[191] = 0x10
        assertTrue("合法 188 字节对齐 MPEG-TS 应返回 true", DirectDownloader.looksLikeMedia(validTs))

        // 长度 >= 189 但第 188 字节不是 0x47 同步字节时应返回 false
        val misalignedTs = validTs.copyOf().apply { this[188] = 0x00 }
        assertFalse("188 字节处缺少 0x47 同步字节应返回 false", DirectDownloader.looksLikeMedia(misalignedTs))
    }

    @Test
    fun download_classifyHeader_detectsUtf8BomPrefixedExtm3uAsHls() = runBlocking {
        val bomM3u8 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:4.0,\nseg0.ts\n".toByteArray(Charsets.UTF_8)

        server.enqueue(MockResponse().setResponseCode(405)) // HEAD 不支持，触发 GET 200 首包分类
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(bomM3u8))
        )

        val res = DirectDownloader.download(
            url = server.url("/bom_playlist").toString(),
            referer = null,
            cookie = null,
            outDir = tmpDir,
            baseName = "bom_hls",
            onLog = {},
            onProgress = { _, _, _ -> }
        )
        assertEquals(
            "带 UTF-8 BOM 的 #EXTM3U 应识别为 HLS 播放列表",
            DirectDownloader.Result.RedirectToHls,
            res
        )
    }
}
