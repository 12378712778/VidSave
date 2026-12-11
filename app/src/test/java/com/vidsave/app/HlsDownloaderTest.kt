package com.vidsave.app

import com.vidsave.app.util.HlsDownloader
import com.vidsave.app.util.Prefs
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HlsDownloaderTest {

    private lateinit var server: MockWebServer
    private lateinit var outDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        outDir = Files.createTempDirectory("hls_dl_test_").toFile()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        outDir.deleteRecursively()
    }

    @Test
    fun download_handlesMasterPlaylistAndAes128Segments() = runBlocking {
        val key = ByteArray(16) { (it + 1).toByte() }
        val plain0 = ByteArray(188 * 2) { 0x47 }
        val plain1 = ByteArray(188 * 2) { 0x48 }

        fun enc(raw: ByteArray, seq: Int): ByteArray {
            val iv = ByteArray(16).apply { this[15] = seq.toByte() }
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            return c.doFinal(raw)
        }

        val enc0 = enc(plain0, 10)
        val enc1 = enc(plain1, 11)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/master.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-STREAM-INF:BANDWIDTH=800000
                        low.m3u8
                        #EXT-X-STREAM-INF:BANDWIDTH=2500000
                        hd/index.m3u8
                        """.trimIndent()
                    )
                    "/hd/index.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-MEDIA-SEQUENCE:10
                        #EXT-X-KEY:METHOD=AES-128,URI="enc.key"
                        #EXTINF:4.0,
                        seg0.ts
                        #EXTINF:4.0,
                        seg1.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/hd/enc.key" -> MockResponse().setBody(Buffer().write(key))
                    "/hd/seg0.ts" -> MockResponse().setBody(Buffer().write(enc0))
                    "/hd/seg1.ts" -> MockResponse().setBody(Buffer().write(enc1))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val logs = ArrayList<String>()
        val progressLines = ArrayList<String>()
        val file = HlsDownloader.download(
            playlistUrl = server.url("/master.m3u8").toString(),
            referer = "https://media-cdn-example.com/",
            cookie = null,
            outDir = outDir,
            baseName = "test_video",
            onLog = { logs += it },
            onProgress = { _, _, line -> if (line != null) progressLines += line }
        )

        assertNotNull("应下载成功：${logs.joinToString()}", file)
        assertTrue(file!!.exists())
        assertEquals("test_video.ts", file.name)
        assertArrayEquals(plain0 + plain1, file.readBytes())
        assertTrue(progressLines.all { it.startsWith("[download] ") })
    }

    @Test
    fun download_unwrapsJsonAndStripsFakePngHeaderFromTsSegments() = runBlocking {
        // 构造伪装 PNG 头部（80 字节）+ 3 个合法 188 字节 TS 包
        val fakePng = ByteArray(80) { 0x00 }.apply {
            this[0] = 0x89.toByte()
            this[1] = 'P'.code.toByte()
            this[2] = 'N'.code.toByte()
            this[3] = 'G'.code.toByte()
        }
        val cleanTs = ByteArray(188 * 3) { 0x11 }.apply {
            this[0] = 0x47
            this[188] = 0x47
            this[376] = 0x47
        }
        val disguisedSeg = fakePng + cleanTs

        val playlistUrl = server.url("/hls/vid1/index.png?v=6&auth=abc").toString()
        val segUrl = server.url("/hls/vid1/C-000.png?v=6&auth=xyz").toString()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/hls/vid1" -> MockResponse().setBody(
                        """{"video":{"videoUrl":"${playlistUrl.replace("/", "\\/")}"}}"""
                    )
                    "/hls/vid1/index.png?v=6&auth=abc" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXTINF:10.0,
                        $segUrl
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/hls/vid1/C-000.png?v=6&auth=xyz" -> MockResponse().setBody(Buffer().write(disguisedSeg))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val logs = ArrayList<String>()
        val file = HlsDownloader.download(
            playlistUrl = server.url("/api/hls/vid1").toString(),
            referer = "https://media-cdn-example.com/v/vid1",
            cookie = null,
            outDir = outDir,
            baseName = "png_disguised",
            onLog = { logs += it },
            onProgress = { _, _, _ -> }
        )

        assertNotNull("应自动解包 JSON 并下完伪 PNG 分片：${logs.joinToString()}", file)
        assertArrayEquals(cleanTs, file!!.readBytes())
        assertTrue(logs.any { it.contains("已自动对齐 TS 包") })
    }

    @Test
    fun download_handlesMixedAes128AndNoneKeys() = runBlocking {
        val key = ByteArray(16) { (it + 5).toByte() }
        val plain0 = ByteArray(188 * 2) { 0x47 }
        val plain1 = ByteArray(188 * 2) { 0x47 }
        val iv0 = ByteArray(16)
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv0))
        val enc0 = c.doFinal(plain0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/mixed.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-MEDIA-SEQUENCE:0
                        #EXT-X-KEY:METHOD=AES-128,URI="k.key"
                        #EXTINF:4.0,
                        s0.ts
                        #EXT-X-KEY:METHOD=NONE
                        #EXTINF:4.0,
                        s1.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/k.key" -> MockResponse().setBody(Buffer().write(key))
                    "/s0.ts" -> MockResponse().setBody(Buffer().write(enc0))
                    "/s1.ts" -> MockResponse().setBody(Buffer().write(plain1))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val file = HlsDownloader.download(
            playlistUrl = server.url("/mixed.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "mixed_key",
            onLog = {},
            onProgress = { _, _, _ -> }
        )

        assertNotNull(file)
        assertArrayEquals(plain0 + plain1, file!!.readBytes())
    }

    @Test
    fun download_returnsNullAndCleansPartialWhenSegment401() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/index.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXTINF:4.0,
                        seg0.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    else -> MockResponse().setResponseCode(401)
                }
            }
        }

        val logs = ArrayList<String>()
        val file = HlsDownloader.download(
            playlistUrl = server.url("/index.m3u8").toString(),
            referer = "https://media-cdn-example.com/",
            cookie = null,
            outDir = outDir,
            baseName = "fail_video",
            onLog = { logs += it },
            onProgress = { _, _, _ -> }
        )

        assertNull(file)
        assertEquals(0, outDir.listFiles()?.size ?: 0)
        assertTrue("失败日志应包含 HTTP 401：${logs.joinToString()}", logs.any { it.contains("HTTP 401") })
    }

    @Test
    fun download_resumesFromSavedSegmentsWithoutRedownloadingCompletedOnes() = runBlocking {
        val seg0 = ByteArray(188 * 2) { 0x47 }
        val seg1 = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x01 }
        val seg2 = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x02 }
        var failSeg2 = true
        val hits = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path ?: ""
                hits.computeIfAbsent(p) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
                return when (p) {
                    "/resume.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXTINF:4.0,
                        s0.ts
                        #EXTINF:4.0,
                        s1.ts
                        #EXTINF:4.0,
                        s2.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/s0.ts" -> MockResponse().setBody(Buffer().write(seg0))
                    "/s1.ts" -> MockResponse().setBody(Buffer().write(seg1))
                    "/s2.ts" -> if (failSeg2) MockResponse().setResponseCode(403) else MockResponse().setBody(Buffer().write(seg2))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        // 第 1 次：s0、s1 下完，s2 失败 -> 应保留断点分片
        val first = HlsDownloader.download(
            playlistUrl = server.url("/resume.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "vault1.resume_video",
            onLog = {},
            onProgress = { _, _, _ -> }
        )
        assertNull(first)
        assertTrue("应保留已下分片断点", HlsDownloader.hasSavedProgress(outDir, "vault2.resume_video"))
        val s0HitsBefore = hits["/s0.ts"]?.get() ?: 0
        val s1HitsBefore = hits["/s1.ts"]?.get() ?: 0

        // 第 2 次（模拟新建任务 / 换了新 vaultId 重下同一视频）：只补 s2，绝不重下 s0、s1
        failSeg2 = false
        val logs = ArrayList<String>()
        val second = HlsDownloader.download(
            playlistUrl = server.url("/resume.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "vault2.resume_video",
            onLog = { logs += it },
            onProgress = { _, _, _ -> }
        )
        assertNotNull("续传应成功：${logs.joinToString()}", second)
        assertArrayEquals(seg0 + seg1 + seg2, second!!.readBytes())
        assertEquals("s0 不应重复下载", s0HitsBefore, hits["/s0.ts"]?.get() ?: 0)
        assertEquals("s1 不应重复下载", s1HitsBefore, hits["/s1.ts"]?.get() ?: 0)
        assertTrue("完成后应自动清理断点目录", !HlsDownloader.hasSavedProgress(outDir, "vault2.resume_video"))
    }

    @Test
    fun cleanM3u_stripsFakePngHeaderBeforeExtm3u() {
        val fakeWrapped = "\u0089PNG\r\n\u001a\nIHDRxxxxIDAT#EXTM3U\n#EXTINF:4.0,\ns0.png\n#EXT-X-ENDLIST"
        val cleaned = HlsDownloader.cleanM3u(fakeWrapped)
        assertTrue(cleaned.startsWith("#EXTM3U"))
    }

    @Test
    fun pickVariant_respectsQualityPreference() {
        val variants = listOf(
            HlsDownloader.Variant("https://a.com/480.m3u8", 900_000L, 480),
            HlsDownloader.Variant("https://a.com/720.m3u8", 2_000_000L, 720),
            HlsDownloader.Variant("https://a.com/1080.m3u8", 5_000_000L, 1080)
        )
        assertEquals("https://a.com/1080.m3u8", HlsDownloader.pickVariant(variants, Prefs.QUALITY_BEST).uri)
        assertEquals("https://a.com/720.m3u8", HlsDownloader.pickVariant(variants, Prefs.QUALITY_720).uri)
        assertEquals("https://a.com/480.m3u8", HlsDownloader.pickVariant(variants, Prefs.QUALITY_480).uri)
    }
}
