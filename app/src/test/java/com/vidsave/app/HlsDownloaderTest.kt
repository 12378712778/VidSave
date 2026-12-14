package com.vidsave.app

import com.vidsave.app.util.HlsDownloader
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import okhttp3.Protocol
import okhttp3.ConnectionPool
import com.vidsave.app.util.NetClient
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
        HlsDownloader.rateLimitCooldownStepsMs = longArrayOf(20L, 40L, 60L)
    }

    @After
    fun tearDown() {
        HlsDownloader.rateLimitCooldownStepsMs = longArrayOf(3_000L, 8_000L, 15_000L)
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

        val resumeUrl = server.url("/resume.m3u8").toString()

        // 第 1 次：s0、s1 下完，s2 失败 -> 应保留断点分片
        val first = HlsDownloader.download(
            playlistUrl = resumeUrl,
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "vault1.resume_video",
            onLog = {},
            onProgress = { _, _, _ -> }
        )
        assertNull(first)
        assertTrue("同任务应保留已下分片断点", HlsDownloader.hasSavedProgress(outDir, "vault1.resume_video"))
        assertTrue(
            "按相同 sourceKey 应命中断点",
            HlsDownloader.hasSavedProgress(outDir, "vault2.resume_video", sourceKey = resumeUrl)
        )
        val s0HitsBefore = hits["/s0.ts"]?.get() ?: 0
        val s1HitsBefore = hits["/s1.ts"]?.get() ?: 0

        // 第 2 次（模拟新建任务 / 换了新 vaultId 重下同一视频）：按归一化 URL 复用断点，只补 s2
        failSeg2 = false
        val logs = ArrayList<String>()
        val second = HlsDownloader.download(
            playlistUrl = resumeUrl,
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
        assertTrue(
            "完成后应自动清理断点目录",
            !HlsDownloader.hasSavedProgress(outDir, "vault2.resume_video", sourceKey = resumeUrl)
        )
    }

    @Test
    fun findFakeHeaderOffset_detectsFakeGif89aHeaderBeforeTsPackets() {
        // GIF89a 首字节 'G' == 0x47，绝不能被误判为合法 TS 包而返回 0
        val fakeGifHeader = ByteArray(43) { 0x20 }.apply {
            this[0] = 'G'.code.toByte() // 0x47
            this[1] = 'I'.code.toByte()
            this[2] = 'F'.code.toByte()
            this[3] = '8'.code.toByte()
            this[4] = '9'.code.toByte()
            this[5] = 'a'.code.toByte()
            this[42] = 0x3B
        }
        val cleanTs = ByteArray(188 * 3) { 0x1A }.apply {
            this[0] = 0x47
            this[188] = 0x47
            this[376] = 0x47
        }
        val disguised = fakeGifHeader + cleanTs

        assertEquals(
            "假 GIF89a 头后接合法 TS 包必须返回真实偏移量而非 0",
            fakeGifHeader.size,
            HlsDownloader.findFakeHeaderOffset(disguised)
        )
        assertArrayEquals(cleanTs, HlsDownloader.stripFakeHeaderIfTs(disguised))
    }

    @Test
    fun cacheDirFor_isolatesDifferentVaultIdsWithSameTitle() {
        val dirA = HlsDownloader.cacheDirFor(outDir, "vaultA.same_series_title_prefix")
        val dirB = HlsDownloader.cacheDirFor(outDir, "vaultB.same_series_title_prefix")
        assertNotEquals("不同 vaultId 即使标题相同也必须产出不同缓存目录", dirA.absolutePath, dirB.absolutePath)

        val sharedKey = "https://cdn.example.com/hls/vid999/index.m3u8"
        val keyedA = HlsDownloader.cacheDirFor(outDir, "vaultA.same", sourceKey = sharedKey)
        val keyedB = HlsDownloader.cacheDirFor(outDir, "vaultB.same", sourceKey = sharedKey)
        assertEquals("显式传入相同 sourceKey 时应复用同一缓存目录", keyedA.absolutePath, keyedB.absolutePath)
    }

    @Test
    fun normalizeCacheKey_stripsVolatileParamsAndIsolatesGenericUrl() {
        val k1 = HlsDownloader.normalizeCacheKey(
            "https://cdn.example.com/hls/vid42/index.m3u8?token=aaa&exp=111&sign=xxx",
            "vault1.title"
        )
        val k2 = HlsDownloader.normalizeCacheKey(
            "https://cdn.example.com/hls/vid42/index.m3u8?token=bbb&exp=222&sig=yyy",
            "vault2.title"
        )
        assertEquals("剥离动态签名参数后同视频 URL 缓存键应一致", k1, k2)

        val g1 = HlsDownloader.normalizeCacheKey(
            "https://cdn.example.com/hls/index.m3u8?token=aaa",
            "vault1.ep1"
        )
        val g2 = HlsDownloader.normalizeCacheKey(
            "https://cdn.example.com/hls/index.m3u8?token=bbb",
            "vault2.ep2"
        )
        assertNotEquals("通用路径 URL 必须拼接完整 baseName 防止撞车", g1, g2)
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

    @Test
    fun hlsDownloader_nonRangeCdnReturns200WithPartialTmp_recoversWithoutDeadlock() = runBlocking {
        val fullSeg = ByteArray(188 * 4) { idx -> ((idx * 13) and 0xFF).toByte() }.apply {
            this[0] = 0x47
            this[188] = 0x47
            this[376] = 0x47
            this[564] = 0x47
        }
        val sawRangeHeader = AtomicBoolean(false)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/hls/index.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXT-X-TARGETDURATION:4
                        #EXTINF:4.0,
                        seg0.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/hls/seg0.ts" -> {
                        if (!request.getHeader("Range").isNullOrBlank()) {
                            sawRangeHeader.set(true)
                        }
                        // 模拟非 Range CDN：忽略 Range 请求头，始终返回 200 与完整分片
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Length", fullSeg.size)
                            .setBody(Buffer().write(fullSeg))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseName = "non_range_video"
        val sourceKey = "patch455_non_range_source"
        val segUrl = server.url("/hls/seg0.ts").toString()
        val cacheDir = HlsDownloader.cacheDirFor(outDir, baseName, sourceKey).apply { mkdirs() }
        File(cacheDir, "manifest.meta").writeText(
            "count=1\nfirst=$segUrl\nlast=$segUrl",
            Charsets.UTF_8
        )
        // 预先写入半截 .seg.tmp 触发 existingOffset > 0
        File(cacheDir, "000000.seg.tmp").writeBytes(fullSeg.copyOfRange(0, 188))

        val logs = ArrayList<String>()
        val outFile = HlsDownloader.download(
            playlistUrl = server.url("/hls/index.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = baseName,
            onLog = { logs += it },
            onProgress = { _, _, _ -> },
            sourceKey = sourceKey
        )

        assertTrue("应先发起携带 Range 头的断点续传请求", sawRangeHeader.get())
        assertNotNull("非 Range CDN 返回 200 不应死锁失败：${logs.joinToString()}", outFile)
        assertTrue("产出文件应存在", outFile!!.isFile)
        assertArrayEquals("最终产出内容应与完整分片一致", fullSeg, outFile.readBytes())
    }

    @Test
    fun download_picksHighestBandwidthIgnoringAverageBandwidthPrefix() = runBlocking {
        val lowSeg = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x10 }
        val hdSeg = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x20 }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/master_avg.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=5000000,BANDWIDTH=800000
                        low.m3u8
                        #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=1500000,BANDWIDTH=2500000
                        hd.m3u8
                        """.trimIndent()
                    )
                    "/low.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXTINF:4.0,
                        low0.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/hd.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXTINF:4.0,
                        hd0.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/low0.ts" -> MockResponse().setBody(Buffer().write(lowSeg))
                    "/hd0.ts" -> MockResponse().setBody(Buffer().write(hdSeg))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val logs = ArrayList<String>()
        val file = HlsDownloader.download(
            playlistUrl = server.url("/master_avg.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "avg_bw_test",
            onLog = { logs += it },
            onProgress = { _, _, _ -> },
            qualityPref = Prefs.QUALITY_BEST
        )

        assertNotNull("应按真实 BANDWIDTH 选中高码率流：${logs.joinToString()}", file)
        assertArrayEquals("不应被 AVERAGE-BANDWIDTH 误导选成低码率流", hdSeg, file!!.readBytes())
        assertTrue(logs.any { it.contains("BANDWIDTH=2500000") })
    }

    @Test
    fun download_ignoresNonIdentityKeyFormatAfterAes128() = runBlocking {
        val key = ByteArray(16) { (it + 9).toByte() }
        val plain0 = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x33 }
        val iv0 = ByteArray(16)
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv0))
        val enc0 = c.doFinal(plain0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/multi_keyformat.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-MEDIA-SEQUENCE:0
                        #EXT-X-KEY:METHOD=AES-128,URI="k.key"
                        #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://fairplay.example/key",KEYFORMAT="com.apple.streamingkeydelivery"
                        #EXTINF:4.0,
                        s0.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/k.key" -> MockResponse().setBody(Buffer().write(key))
                    "/s0.ts" -> MockResponse().setBody(Buffer().write(enc0))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val logs = ArrayList<String>()
        val file = HlsDownloader.download(
            playlistUrl = server.url("/multi_keyformat.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "keyformat_test",
            onLog = { logs += it },
            onProgress = { _, _, _ -> }
        )

        assertNotNull("非 identity KEYFORMAT 不应覆盖已有 AES-128 密钥：${logs.joinToString()}", file)
        assertArrayEquals(plain0, file!!.readBytes())
    }

    @Test
    fun cookieForDerivedUrl_clearsCookieAcrossOriginsAndKeepsSameOrigin() {
        val origin = "https://video.example.com/hls/master.m3u8"
        val cookie = "session=secret123"

        assertEquals(
            "同源派生 URL 应保留 Cookie",
            cookie,
            HlsDownloader.cookieForDerivedUrl(origin, "https://video.example.com/hls/seg0.ts", cookie)
        )
        assertNull(
            "跨域名派生 URL 必须清空 Cookie",
            HlsDownloader.cookieForDerivedUrl(origin, "https://cdn.other.com/hls/seg0.ts", cookie)
        )
        assertNull(
            "跨端口派生 URL 必须清空 Cookie",
            HlsDownloader.cookieForDerivedUrl(origin, "https://video.example.com:8443/hls/seg0.ts", cookie)
        )
        assertNull(
            "协议变化时必须清空 Cookie",
            HlsDownloader.cookieForDerivedUrl(origin, "http://video.example.com/hls/seg0.ts", cookie)
        )
        assertNull(
            "空白 Cookie 应返回 null",
            HlsDownloader.cookieForDerivedUrl(origin, "https://video.example.com/hls/seg0.ts", "   ")
        )

        assertTrue(HlsDownloader.isAllowedDerivedUrl(origin, "https://cdn.other.com/hls/seg0.ts"))
        assertFalse(HlsDownloader.isAllowedDerivedUrl(origin, "http://video.example.com/hls/seg0.ts"))
        assertFalse(HlsDownloader.isAllowedDerivedUrl(origin, "https://192.168.1.10/hls/seg0.ts"))
    }

    // ---------------------------------------------------------------- SpeedRotationTracker & HTTP/1.1 重试断连（4.6.5）

    @Test
    fun speedRotationTracker_slidingWindowReportsRealtimeSpeedAndIgnoresWarmupBurst() {
        var nowMs = 10_000L
        val tracker = HlsDownloader.SpeedRotationTracker(clockMs = { nowMs })
        tracker.reset()

        var bytes = 0L
        tracker.sample(bytes, activeWorkers = 4)

        // 前 200ms 模拟突发 2MB 缓存倾泻（10 MB/s），处于 < 4s 预热期内不应污染 peakPerWorkerBps
        nowMs += 200L
        bytes += 2_000_000L
        val burstSample = tracker.sample(bytes, activeWorkers = 4)
        assertFalse("预热期突发不应触发轮换", burstSample.shouldRotate)

        // 随后切回稳定 150 KB/s 持续 40 秒
        val steadyBps = 150L * 1024L
        var speedAt5s = -1L
        nowMs += 800L
        bytes += (steadyBps * 800L) / 1_000L
        assertFalse(tracker.sample(bytes, activeWorkers = 4).shouldRotate)

        for (sec in 2..40) {
            nowMs += 1_000L
            bytes += steadyBps
            val sample = tracker.sample(bytes, activeWorkers = 4)
            if (sec == 5) {
                speedAt5s = sample.speedBps
            }
            assertFalse("稳定 150 KB/s 不应因早期 200ms 突发误触发轮换（sec=$sec）", sample.shouldRotate)
        }

        // 第 5 秒累计均值约 520 KB/s，滑动窗口实时网速应贴近 150 KB/s
        assertTrue(
            "滑动窗口应反映真实实时网速而非累计均值，实际 speedAt5s=$speedAt5s",
            speedAt5s in 110_000L..200_000L
        )
    }

    @Test
    fun speedRotationTracker_perWorkerNormalizationPreventsFalseRotationOnTailDrop() {
        var nowMs = 20_000L
        val tracker = HlsDownloader.SpeedRotationTracker(clockMs = { nowMs })
        tracker.reset()

        var bytes = 0L
        val perWorkerBps = 60L * 1024L
        tracker.sample(bytes, activeWorkers = 10)

        // 10 个并发协程各 60 KB/s（总计 600 KB/s）运行 18 秒建立稳定峰值
        for (sec in 1..18) {
            nowMs += 1_000L
            bytes += 10L * perWorkerBps
            val sample = tracker.sample(bytes, activeWorkers = 10)
            assertFalse("稳定阶段不应触发轮换（sec=$sec）", sample.shouldRotate)
        }

        // 收尾阶段活跃协程从 10 降至 3，总速降至 180 KB/s（< 35% 总峰值且 < 250 KB/s），但单协程速度仍为 60 KB/s
        for (sec in 19..42) {
            nowMs += 1_000L
            bytes += 3L * perWorkerBps
            val sample = tracker.sample(bytes, activeWorkers = 3)
            assertFalse("单协程速度未衰减时并发下降不应误触发轮换（sec=$sec）", sample.shouldRotate)
        }
    }

    @Test
    fun speedRotationTracker_sustainedDropTriggersOnceThenEnforcesExponentialBackoff() {
        var nowMs = 30_000L
        val tracker = HlsDownloader.SpeedRotationTracker(clockMs = { nowMs })
        tracker.reset()

        var bytes = 0L
        val highTotalBps = 1_200L * 1024L // 6 workers * 200 KB/s
        val lowTotalBps = 120L * 1024L    // 6 workers * 20 KB/s (10% of peak, < 250 KB/s)
        tracker.sample(bytes, activeWorkers = 6)

        // 16 秒高速预热建立峰值
        for (sec in 1..16) {
            nowMs += 1_000L
            bytes += highTotalBps
            val sample = tracker.sample(bytes, activeWorkers = 6)
            assertFalse("预热期高速下载不应触发轮换（sec=$sec）", sample.shouldRotate)
        }

        // 持续掉速至 120 KB/s，连续采样 130 秒以观测首次轮换与 20s -> 40s 指数退避冷却
        val dropStartMs = nowMs
        val rotateTimes = mutableListOf<Long>()
        for (sec in 1..130) {
            nowMs += 1_000L
            bytes += lowTotalBps
            val sample = tracker.sample(bytes, activeWorkers = 6)
            if (sample.shouldRotate) {
                rotateTimes += nowMs
            }
        }

        assertTrue("持续掉速应至少触发 3 次轮换以验证退避，实际次数=${rotateTimes.size}", rotateTimes.size >= 3)

        val firstDelay = rotateTimes[0] - dropStartMs
        assertTrue(
            "首次轮换应在持续掉速 >= 12s 后触发，实际 firstDelay=${firstDelay}ms",
            firstDelay >= 12_000L
        )

        val firstCooldown = rotateTimes[1] - rotateTimes[0]
        val secondCooldown = rotateTimes[2] - rotateTimes[1]
        assertTrue(
            "首次轮换后冷却间隔应 >= 20s，实际 firstCooldown=${firstCooldown}ms",
            firstCooldown >= 20_000L
        )
        assertTrue(
            "第二次轮换后应指数退避至 >= 40s，实际 secondCooldown=${secondCooldown}ms",
            secondCooldown >= 40_000L
        )
        assertTrue(
            "二次冷却应严格大于一次冷却（20s -> 40s 退避），实际 $firstCooldown -> $secondCooldown",
            secondCooldown > firstCooldown
        )
    }

    @Test
    fun speedRotationTracker_trueStallTriggersRotationOnlyWhenWorkersActive() {
        // 1. activeWorkers == 0 时 0 B/s 不属于停滞
        var idleNowMs = 40_000L
        val idleTracker = HlsDownloader.SpeedRotationTracker(clockMs = { idleNowMs })
        idleTracker.reset()
        idleTracker.sample(0L, activeWorkers = 0)
        for (sec in 1..25) {
            idleNowMs += 1_000L
            val sample = idleTracker.sample(0L, activeWorkers = 0)
            assertFalse("无活跃协程时零速率不应触发停滞轮换（sec=$sec）", sample.shouldRotate)
        }

        // 2. activeWorkers > 0 且 0 B/s 持续 >= 15s 应触发轮换
        var nowMs = 50_000L
        val tracker = HlsDownloader.SpeedRotationTracker(clockMs = { nowMs })
        tracker.reset()
        var bytes = 0L
        tracker.sample(bytes, activeWorkers = 4)

        // 先正常推进 2 秒，随后完全卡死（bytes 不再增长）
        for (sec in 1..2) {
            nowMs += 1_000L
            bytes += 100_000L
            assertFalse(tracker.sample(bytes, activeWorkers = 4).shouldRotate)
        }

        val stallStartMs = nowMs
        var firstStallRotateMs: Long? = null
        for (sec in 1..35) {
            nowMs += 1_000L
            val sample = tracker.sample(bytes, activeWorkers = 4)
            if (sample.shouldRotate && firstStallRotateMs == null) {
                firstStallRotateMs = nowMs
            }
        }

        assertNotNull("活跃协程持续 0 B/s >= 15s 必须触发轮换", firstStallRotateMs)
        val stallDuration = firstStallRotateMs!! - stallStartMs
        assertTrue(
            "停滞轮换应在 >= 15s 后触发，实际 stallDuration=${stallDuration}ms",
            stallDuration >= 15_000L
        )
    }

    @Test
    fun download_retryAfter503SendsConnectionCloseHeaderOnSecondAttemptOnly() = runBlocking {
        val segData = ByteArray(188 * 3) { 0x47 }.apply { this[1] = 0x55 }
        val segAttempts = java.util.concurrent.atomic.AtomicInteger(0)
        val segConnectionHeaders = java.util.Collections.synchronizedList(ArrayList<String?>())

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/retry_conn.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXTINF:4.0,
                        seg0.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/seg0.ts" -> {
                        segConnectionHeaders += request.getHeader("Connection")
                        if (segAttempts.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(503)
                        } else {
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(Buffer().write(segData))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val logs = ArrayList<String>()
        val file = HlsDownloader.download(
            playlistUrl = server.url("/retry_conn.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "retry_conn_close",
            onLog = { logs += it },
            onProgress = { _, _, _ -> }
        )

        assertNotNull("503 后重试应成功下载：${logs.joinToString()}", file)
        assertArrayEquals(segData, file!!.readBytes())
        assertEquals("分片应请求 2 次（首试 503 + 重试 200）", 2, segConnectionHeaders.size)
        assertFalse(
            "首次请求不应携带 Connection: close，实际=${segConnectionHeaders[0]}",
            segConnectionHeaders[0].equals("close", ignoreCase = true)
        )
        assertTrue(
            "重试请求必须携带 Connection: close，实际=${segConnectionHeaders[1]}",
            segConnectionHeaders[1].equals("close", ignoreCase = true)
        )
    }

    @Test
    fun hasSavedProgress_detectsDiskCacheByPlaylistUrlAfterColdStart() {
        val coldOutDir = File.createTempFile("vs_hls_cold_", "").apply { delete(); mkdirs() }
        try {
            val playlistUrl = "https://c.stream-cdn-example.com/d0af4747-ef20-4971-b2c3-7a5eb94fd2da/playlist.m3u8?token=abc"
            val baseName = "v999.fc2-ppv-4413473"
            val key = HlsDownloader.normalizeCacheKey(playlistUrl, baseName)
            val cacheDir = HlsDownloader.cacheDirFor(coldOutDir, baseName, key)
            cacheDir.mkdirs()
            File(cacheDir, "000000.seg").writeBytes(ByteArray(1024) { 0x47 })

            assertFalse(
                "未传 playlistUrl 且内存无映射时按 baseName 查不到独立哈希目录",
                HlsDownloader.hasSavedProgress(coldOutDir, baseName)
            )
            assertTrue(
                "传入 playlistUrl 后冷启动也必须直接命中硬盘断点目录",
                HlsDownloader.hasSavedProgress(coldOutDir, baseName, playlistUrl = playlistUrl)
            )
        } finally {
            runCatching { coldOutDir.deleteRecursively() }
        }
    }

    @Test
    fun download_retriesPlaylistFetchOnTransient503AndRecovers() = runBlocking {
        val segData = ByteArray(188 * 4) { idx -> if (idx % 188 == 0) 0x47 else ((idx * 7) and 0xFF).toByte() }
        val playlistHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.endsWith("/playlist.m3u8") -> {
                        if (playlistHits.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(503).setBody("transient")
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """
                                #EXTM3U
                                #EXT-X-VERSION:3
                                #EXT-X-TARGETDURATION:4
                                #EXTINF:4.0,
                                seg0.ts
                                #EXT-X-ENDLIST
                                """.trimIndent()
                            )
                        }
                    }
                    path.endsWith("/seg0.ts") -> {
                        MockResponse().setResponseCode(200).setBody(Buffer().write(segData))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val file = HlsDownloader.download(
            playlistUrl = server.url("/playlist.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "playlist_retry_ok",
            onLog = { logs += it },
            onProgress = { _, _, _ -> }
        )

        assertNotNull("播放列表首次 503 后重试必须恢复下载：${logs.joinToString()}", file)
        assertEquals("播放列表应命中 2 次（首试 503 + HTTP/1.1 重试 200）", 2, playlistHits.get())
        assertArrayEquals(segData, file!!.readBytes())
        assertTrue(
            "重试日志应提示切换 HTTP/1.1 独立连接",
            logs.any { it.contains("切换 HTTP/1.1 独立连接") }
        )
    }

    @Test
    fun download_preservesSavedSegmentsWhenVariantDynamicTokenChanges() = runBlocking {
        val seg0 = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x11 }
        val seg1 = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x22 }
        val seg2 = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x33 }
        var tokenVersion = 1
        var failSeg2 = true
        val segHits = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val pathNoQuery = (request.path ?: "").substringBefore('?')
                return when (pathNoQuery) {
                    "/hls/vid777/master.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1920x1080
                        hd/index.m3u8?res=1080&token=v${tokenVersion}&exp=${tokenVersion * 1000}&sign=sig${tokenVersion}
                        """.trimIndent()
                    )
                    "/hls/vid777/hd/index.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXTINF:4.0,
                        s0.ts?token=s${tokenVersion}&exp=${tokenVersion * 1000}
                        #EXTINF:4.0,
                        s1.ts?token=s${tokenVersion}&exp=${tokenVersion * 1000}
                        #EXTINF:4.0,
                        s2.ts?token=s${tokenVersion}&exp=${tokenVersion * 1000}
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/hls/vid777/hd/s0.ts" -> {
                        segHits.computeIfAbsent(pathNoQuery) { AtomicInteger(0) }.incrementAndGet()
                        MockResponse().setBody(Buffer().write(seg0))
                    }
                    "/hls/vid777/hd/s1.ts" -> {
                        segHits.computeIfAbsent(pathNoQuery) { AtomicInteger(0) }.incrementAndGet()
                        MockResponse().setBody(Buffer().write(seg1))
                    }
                    "/hls/vid777/hd/s2.ts" -> {
                        segHits.computeIfAbsent(pathNoQuery) { AtomicInteger(0) }.incrementAndGet()
                        if (failSeg2) {
                            MockResponse().setResponseCode(403)
                        } else {
                            MockResponse().setBody(Buffer().write(seg2))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val urlV1 = server.url("/hls/vid777/master.m3u8?token=m1&exp=1000&sign=ms1").toString()
        val first = HlsDownloader.download(
            playlistUrl = urlV1,
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "vault1.dynamic_token_resume",
            onLog = {},
            onProgress = { _, _, _ -> }
        )
        assertNull(first)
        assertTrue(
            "首次失败后应保留已下载分片断点",
            HlsDownloader.hasSavedProgress(outDir, "vault1.dynamic_token_resume", playlistUrl = urlV1)
        )
        val s0HitsBefore = segHits["/hls/vid777/hd/s0.ts"]?.get() ?: 0
        val s1HitsBefore = segHits["/hls/vid777/hd/s1.ts"]?.get() ?: 0
        assertEquals(1, s0HitsBefore)
        assertEquals(1, s1HitsBefore)

        // 更换动态 token/exp/sign 参数重试，manifest.meta 的 variant 校验必须命中缓存而非清空目录
        tokenVersion = 2
        failSeg2 = false
        val logs = ArrayList<String>()
        val urlV2 = server.url("/hls/vid777/master.m3u8?token=m2&exp=2000&sign=ms2").toString()
        val second = HlsDownloader.download(
            playlistUrl = urlV2,
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "vault2.dynamic_token_resume",
            onLog = { logs += it },
            onProgress = { _, _, _ -> }
        )

        assertNotNull("动态 token 刷新后应命中缓存续传成功：${logs.joinToString()}", second)
        assertArrayEquals(seg0 + seg1 + seg2, second!!.readBytes())
        assertEquals("s0 不应因动态 token 变化被清空重下", s0HitsBefore, segHits["/hls/vid777/hd/s0.ts"]?.get() ?: 0)
        assertEquals("s1 不应因动态 token 变化被清空重下", s1HitsBefore, segHits["/hls/vid777/hd/s1.ts"]?.get() ?: 0)
        assertTrue("日志应提示复用 2/3 个已下分片：${logs.joinToString()}", logs.any { it.contains("已复用 2/3 个分片") })
    }

    @Test
    fun download_keyFetchRetriesWithHttp1ConnectionCloseOn503() = runBlocking {
        val key = ByteArray(16) { (it + 3).toByte() }
        val plain0 = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x66 }
        val iv0 = ByteArray(16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv0))
        val enc0 = cipher.doFinal(plain0)

        val keyAttempts = AtomicInteger(0)
        val keyConnectionHeaders = java.util.Collections.synchronizedList(ArrayList<String?>())

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/key_retry.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-MEDIA-SEQUENCE:0
                        #EXT-X-KEY:METHOD=AES-128,URI="enc.key"
                        #EXTINF:4.0,
                        seg0.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/enc.key" -> {
                        keyConnectionHeaders += request.getHeader("Connection")
                        if (keyAttempts.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(503)
                        } else {
                            MockResponse().setResponseCode(200).setBody(Buffer().write(key))
                        }
                    }
                    "/seg0.ts" -> MockResponse().setResponseCode(200).setBody(Buffer().write(enc0))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val logs = ArrayList<String>()
        val file = HlsDownloader.download(
            playlistUrl = server.url("/key_retry.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "key_retry_503",
            onLog = { logs += it },
            onProgress = { _, _, _ -> }
        )

        assertNotNull("密钥首次 503 后切 HTTP/1.1 重试应成功：${logs.joinToString()}", file)
        assertArrayEquals(plain0, file!!.readBytes())
        assertEquals("密钥应请求 2 次（首试 503 + HTTP/1.1 重试 200）", 2, keyConnectionHeaders.size)
        assertFalse(
            "首次密钥请求不应携带 Connection: close，实际=${keyConnectionHeaders[0]}",
            keyConnectionHeaders[0].equals("close", ignoreCase = true)
        )
        assertTrue(
            "第 2 次密钥重试必须切 HTTP/1.1 并携带 Connection: close，实际=${keyConnectionHeaders[1]}",
            keyConnectionHeaders[1].equals("close", ignoreCase = true)
        )
    }

    @Test
    fun download_fetchBytesFastFailsWithoutRetryOn403And404() = runBlocking {
        val key403Hits = AtomicInteger(0)
        val map404Hits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/key403.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-MEDIA-SEQUENCE:0
                        #EXT-X-KEY:METHOD=AES-128,URI="forbidden.key"
                        #EXTINF:4.0,
                        seg0.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/forbidden.key" -> {
                        key403Hits.incrementAndGet()
                        MockResponse().setResponseCode(403)
                    }
                    "/map404.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:7
                        #EXT-X-MAP:URI="missing.mp4"
                        #EXTINF:4.0,
                        seg0.m4s
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/missing.mp4" -> {
                        map404Hits.incrementAndGet()
                        MockResponse().setResponseCode(404)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val logs403 = ArrayList<String>()
        val res403 = HlsDownloader.download(
            playlistUrl = server.url("/key403.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "key_403_fast_fail",
            onLog = { logs403 += it },
            onProgress = { _, _, _ -> }
        )
        assertNull("密钥返回 403 应失败回退", res403)
        assertEquals("非 408/429 的 403 必须快速失败不重试", 1, key403Hits.get())
        assertTrue("日志应包含 HTTP 403：${logs403.joinToString()}", logs403.any { it.contains("HTTP 403") })

        val logs404 = ArrayList<String>()
        val res404 = HlsDownloader.download(
            playlistUrl = server.url("/map404.m3u8").toString(),
            referer = null,
            cookie = null,
            outDir = outDir,
            baseName = "map_404_fast_fail",
            onLog = { logs404 += it },
            onProgress = { _, _, _ -> }
        )
        assertNull("EXT-X-MAP 返回 404 应失败回退", res404)
        assertEquals("非 408/429 的 404 必须快速失败不重试", 1, map404Hits.get())
        assertTrue("日志应包含 HTTP 404：${logs404.joinToString()}", logs404.any { it.contains("HTTP 404") })
    }

    // ---------------------------------------------------------------- 4.6.8: 403 限流自愈、结构化失败与共享缓存元数据

    @Test
    fun download_recoversFrom403WithRangeTmpAndHeaderDegradation() = runBlocking {
        fun makeTs(tag: Byte): ByteArray = ByteArray(188 * 2) { idx ->
            if (idx % 188 == 0) 0x47 else tag
        }
        val seg0 = makeTs(0x10)
        val seg1 = makeTs(0x20)
        val seg2 = makeTs(0x30)
        val seg3 = makeTs(0x40)
        val seg4 = makeTs(0x50)

        data class ReqHeaders(val range: String?, val referer: String?, val origin: String?)
        val s3Requests = java.util.Collections.synchronizedList(ArrayList<ReqHeaders>())

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/hls/recover403/index.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXTINF:4.0,
                        s0.ts
                        #EXTINF:4.0,
                        s1.ts
                        #EXTINF:4.0,
                        s2.ts
                        #EXTINF:4.0,
                        s3.ts
                        #EXTINF:4.0,
                        s4.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/hls/recover403/s0.ts" -> MockResponse().setBody(Buffer().write(seg0))
                    "/hls/recover403/s1.ts" -> MockResponse().setBody(Buffer().write(seg1))
                    "/hls/recover403/s2.ts" -> MockResponse().setBody(Buffer().write(seg2))
                    "/hls/recover403/s3.ts" -> {
                        val range = request.getHeader("Range")
                        val ref = request.getHeader("Referer")
                        val origin = request.getHeader("Origin")
                        s3Requests += ReqHeaders(range = range, referer = ref, origin = origin)
                        // 首次带 Range 或保留 Origin 头均返回 403，直至删 .seg.tmp + 降级去掉 Origin 头后恢复 200
                        if (range != null || origin != null) {
                            MockResponse().setResponseCode(403)
                        } else {
                            MockResponse().setResponseCode(200).setBody(Buffer().write(seg3))
                        }
                    }
                    "/hls/recover403/s4.ts" -> MockResponse().setBody(Buffer().write(seg4))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val playlistUrl = server.url("/hls/recover403/index.m3u8").toString()
        val firstSegUrl = server.url("/hls/recover403/s0.ts").toString()
        val lastSegUrl = server.url("/hls/recover403/s4.ts").toString()
        val baseName = "recover_403_video"
        val sourceKey = "stage1_recover_403_key"

        // 预先写入兼容 manifest.meta 与 s3 的半截 .seg.tmp，触发首次 Range 续传遇 403
        val cacheDir = HlsDownloader.cacheDirFor(outDir, baseName, sourceKey).apply { mkdirs() }
        File(cacheDir, "manifest.meta").writeText(
            "count=5\nfirst=$firstSegUrl\nlast=$lastSegUrl",
            Charsets.UTF_8
        )
        File(cacheDir, "000003.seg.tmp").writeBytes(seg3.copyOfRange(0, 188))

        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        var reportedFail: HlsDownloader.FailInfo? = null
        val outFile = HlsDownloader.download(
            playlistUrl = playlistUrl,
            referer = "https://cdn.example.com/watch/video-123?from=test",
            cookie = null,
            outDir = outDir,
            baseName = baseName,
            onLog = { logs += it },
            onProgress = { _, _, _ -> },
            sourceKey = sourceKey,
            onFailInfo = { reportedFail = it }
        )

        assertNotNull("403 限流降级探测后应恢复并完成下载：${logs.joinToString()}", outFile)
        assertTrue("输出文件应存在", outFile!!.isFile)
        assertArrayEquals(seg0 + seg1 + seg2 + seg3 + seg4, outFile.readBytes())
        assertNull("成功下载不应上报失败信息", reportedFail)
        assertTrue("s3 应经历多轮 403 探测（实际=${s3Requests.size}）", s3Requests.size >= 5)
        assertNotNull("s3 首次请求应携带 Range 续传头", s3Requests.first().range)
        assertTrue(
            "删掉 .seg.tmp 后所有重试请求均不应再携带 Range 头",
            s3Requests.drop(1).all { it.range == null }
        )
        assertTrue(
            "探测阶梯应包含裁切为 origin/ 的 Referer",
            s3Requests.any { it.referer == "https://cdn.example.com/" && it.origin != null }
        )
        assertEquals("https://cdn.example.com/", s3Requests.last().referer)
        assertNull("最终成功探测应去掉 Origin 头", s3Requests.last().origin)
    }

    @Test
    fun download_abortsOnPersistent403ReportsAuthForbiddenAndPreservesCache() = runBlocking {
        val seg0 = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x11 }
        val seg1 = ByteArray(188 * 2) { 0x47 }.apply { this[1] = 0x22 }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/hls/persist403/index.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXTINF:4.0,
                        s0.ts
                        #EXTINF:4.0,
                        s1.ts
                        #EXTINF:4.0,
                        s2.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/hls/persist403/s0.ts" -> MockResponse().setBody(Buffer().write(seg0))
                    "/hls/persist403/s1.ts" -> MockResponse().setBody(Buffer().write(seg1))
                    "/hls/persist403/s2.ts" -> MockResponse().setResponseCode(403)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        var failInfo: HlsDownloader.FailInfo? = null
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val result = HlsDownloader.download(
            playlistUrl = server.url("/hls/persist403/index.m3u8").toString(),
            referer = "https://cdn.example.com/v/999",
            cookie = null,
            outDir = outDir,
            baseName = "persist_403_video",
            onLog = { logs += it },
            onProgress = { _, _, _ -> },
            sourceKey = "stage1_persist_403_key",
            onFailInfo = { failInfo = it }
        )

        assertNull("持续 403 耗尽重试后应熔断返回 null", result)
        assertNotNull("熔断后必须回调 onFailInfo", failInfo)
        assertEquals(HlsDownloader.FailKind.AUTH_FORBIDDEN, failInfo!!.kind)
        assertEquals(403, failInfo!!.httpCode)
        val preservedDir = failInfo!!.cacheDir
        assertNotNull("有已完成分片时 cacheDir 不应为空", preservedDir)
        assertTrue("断点目录应被保留在磁盘上", preservedDir!!.isDirectory)
        assertTrue("断点目录名应以 .hls_cache_ 开头", preservedDir.name.startsWith(".hls_cache_"))
        assertEquals(
            "已完成分片 0 和 1 必须保留在缓存目录中",
            setOf(0, 1),
            HlsDownloader.listCompletedSegIndices(preservedDir, 3)
        )
    }

    @Test
    fun download_multiWorkerConcurrent403RecoversWithoutPrematureCircuitBreak() = runBlocking {
        fun makeTs(tag: Byte): ByteArray = ByteArray(188 * 2) { idx ->
            if (idx % 188 == 0) 0x47 else tag
        }
        val seg0 = makeTs(0x10)
        val seg1 = makeTs(0x20)
        val seg2 = makeTs(0x30)
        val seg3 = makeTs(0x40)
        val seg4 = makeTs(0x50)
        val seg5 = makeTs(0x60)

        data class SegReq(val path: String, val referer: String?, val origin: String?)
        val segRequests = java.util.Collections.synchronizedList(ArrayList<SegReq>())
        val s0Hits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                return when (path) {
                    "/hls/multi403/index.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXTINF:4.0,
                        s0.ts
                        #EXTINF:4.0,
                        s1.ts
                        #EXTINF:4.0,
                        s2.ts
                        #EXTINF:4.0,
                        s3.ts
                        #EXTINF:4.0,
                        s4.ts
                        #EXTINF:4.0,
                        s5.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/hls/multi403/s0.ts" -> {
                        s0Hits.incrementAndGet()
                        MockResponse().setBody(Buffer().write(seg0))
                    }
                    "/hls/multi403/s1.ts",
                    "/hls/multi403/s2.ts",
                    "/hls/multi403/s3.ts",
                    "/hls/multi403/s4.ts",
                    "/hls/multi403/s5.ts" -> {
                        val ref = request.getHeader("Referer")
                        val origin = request.getHeader("Origin")
                        segRequests += SegReq(path = path, referer = ref, origin = origin)
                        if (origin != null) {
                            MockResponse().setResponseCode(403)
                        } else {
                            val body = when (path) {
                                "/hls/multi403/s1.ts" -> seg1
                                "/hls/multi403/s2.ts" -> seg2
                                "/hls/multi403/s3.ts" -> seg3
                                "/hls/multi403/s4.ts" -> seg4
                                else -> seg5
                            }
                            MockResponse().setResponseCode(200).setBody(Buffer().write(body))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val playlistUrl = server.url("/hls/multi403/index.m3u8").toString()
        val firstSegUrl = server.url("/hls/multi403/s0.ts").toString()
        val lastSegUrl = server.url("/hls/multi403/s5.ts").toString()
        val baseName = "multi_worker_403_video"
        val sourceKey = "stage2_multi_worker_403_key"

        // 预置 000000.seg（触发 reusedCount > 0 起手 2 路并发）与兼容 manifest.meta
        val cacheDir = HlsDownloader.cacheDirFor(outDir, baseName, sourceKey).apply { mkdirs() }
        File(cacheDir, "manifest.meta").writeText(
            "count=6\nfirst=$firstSegUrl\nlast=$lastSegUrl",
            Charsets.UTF_8
        )
        File(cacheDir, "000000.seg").writeBytes(seg0)

        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        var reportedFail: HlsDownloader.FailInfo? = null
        val outFile = HlsDownloader.download(
            playlistUrl = playlistUrl,
            referer = "https://cdn.example.com/watch/multi-403?from=test",
            cookie = null,
            outDir = outDir,
            baseName = baseName,
            onLog = { logs += it },
            onProgress = { _, _, _ -> },
            sourceKey = sourceKey,
            onFailInfo = { reportedFail = it }
        )

        assertNotNull("多 worker 并发撞 403 不应提前熔断，应走到去 Origin 阶梯恢复：${logs.joinToString()}", outFile)
        assertTrue("输出文件应存在", outFile!!.isFile)
        assertArrayEquals(seg0 + seg1 + seg2 + seg3 + seg4 + seg5, outFile.readBytes())
        assertNull("成功恢复不应上报失败信息", reportedFail)
        assertEquals("预置的 s0 不应重复下载", 0, s0Hits.get())
        assertTrue(
            "日志应提示复用 1/6 个分片并起 2 路并发：${logs.joinToString()}",
            logs.any { it.contains("已复用 1/6 个分片") && it.contains("起 2 路") }
        )
        assertTrue("应先触发携带 Origin 头的 403 探测", segRequests.any { it.origin != null })
        assertTrue(
            "探测阶梯应经过裁切 Referer + 保留 Origin 阶段",
            segRequests.any { it.referer == "https://cdn.example.com/" && it.origin != null }
        )
        assertTrue(
            "走到去 Origin 阶梯后应成功拉取全部 5 个剩余分片",
            segRequests.count { it.origin == null && it.referer == "https://cdn.example.com/" } >= 5
        )
    }

    @Test
    fun readManifestMeta_andListCompletedSegIndices_parseAndFilterCorrectly() {
        val cacheDir = File(outDir, ".hls_cache_meta_test").apply { mkdirs() }
        File(cacheDir, "manifest.meta").writeText(
            """
            count=5
            first=https://cdn.example.com/hls/s0.ts@-1:-1
            last=https://cdn.example.com/hls/s4.ts@-1:-1
            variant=https://cdn.example.com/hls/hd/index.m3u8
            byterange=deadbeef12345678
            haskey=true
            mapurl=https://cdn.example.com/hls/init.mp4
            """.trimIndent(),
            Charsets.UTF_8
        )

        val meta = HlsDownloader.readManifestMeta(cacheDir)
        assertNotNull("应正确解析完整 manifest.meta", meta)
        assertEquals("https://cdn.example.com/hls/hd/index.m3u8", meta!!.variant)
        assertEquals(5, meta.count)
        assertEquals("https://cdn.example.com/hls/s0.ts@-1:-1", meta.firstSeg)
        assertEquals("https://cdn.example.com/hls/s4.ts@-1:-1", meta.lastSeg)
        assertTrue(meta.hasKey)
        assertEquals("https://cdn.example.com/hls/init.mp4", meta.mapUrl)
        assertEquals("deadbeef12345678", meta.byteRange)

        // 写入混合分片：有效 .seg、0 字节 .seg、非空 .seg.tmp、越界索引 .seg
        File(cacheDir, "000000.seg").writeBytes(ByteArray(188) { 0x47 })
        File(cacheDir, "000001.seg").writeBytes(ByteArray(0))
        File(cacheDir, "000002.seg.tmp").writeBytes(ByteArray(188) { 0x47 })
        File(cacheDir, "000003.seg").writeBytes(ByteArray(376) { 0x47 })
        File(cacheDir, "000005.seg").writeBytes(ByteArray(188) { 0x47 })

        val completed = HlsDownloader.listCompletedSegIndices(cacheDir, 5)
        assertEquals("仅统计 [0, 5) 内非空 .seg 文件", setOf(0, 3), completed)

        // 验证旧版 3 行 manifest.meta 向后兼容
        val legacyDir = File(outDir, ".hls_cache_legacy_meta").apply { mkdirs() }
        File(legacyDir, "manifest.meta").writeText(
            "count=3\nfirst=https://cdn.example.com/s0.ts\nlast=https://cdn.example.com/s2.ts",
            Charsets.UTF_8
        )
        val legacyMeta = HlsDownloader.readManifestMeta(legacyDir)
        assertNotNull("应兼容旧版 3 行 manifest.meta", legacyMeta)
        assertEquals(3, legacyMeta!!.count)
        assertEquals("", legacyMeta.variant)
        assertFalse(legacyMeta.hasKey)
        assertEquals("", legacyMeta.mapUrl)
        assertEquals("none", legacyMeta.byteRange)
    }

    @Test
    fun sessionRateLimiter_epochProtectsCooldownAndStageFromStaleSuccess() {
        HlsDownloader.rateLimitCooldownStepsMs = longArrayOf(500L, 1_000L, 2_000L)
        val dynamicLimit = AtomicInteger(6)
        val logs = ArrayList<String>()
        val limiter = HlsDownloader.SessionRateLimiter(dynamicLimit = dynamicLimit, onLog = { logs += it })

        val reqEpoch = limiter.epoch.get()
        assertEquals(0L, reqEpoch)

        // 记录 reqEpoch 后发生 403，推进 epoch、探测阶梯并建立冷却屏障
        val waitMs = limiter.onForbiddenLocked(observedStage = 0, deletedRangeTmp = false)
        assertTrue("403 应建立正冷却时间", waitMs > 0L)
        assertTrue("403 应推进 epoch", limiter.epoch.get() > reqEpoch)
        assertEquals(1, limiter.consecutiveForbidden.get())
        assertEquals(1, limiter.forbiddenProbeStage.get())
        assertTrue("stage>=1 应切入 HTTP/2 降级", limiter.useHttp2Fallback.get())
        val cooldownBeforeStale = limiter.rateLimitUntilMonoMs.get()
        assertTrue("冷却截止时间戳应已设置", cooldownBeforeStale > 0L)

        // 在途老请求携带旧 reqEpoch 返回 200：绝不能清零冷却时间、连续 403 计数或探测阶梯
        val clearedByStale = limiter.onSuccess(reqEpoch = reqEpoch)
        assertFalse("旧 epoch 的 onSuccess 不应清零限流状态", clearedByStale)
        assertEquals("冷却屏障不得被旧请求清零", cooldownBeforeStale, limiter.rateLimitUntilMonoMs.get())
        assertEquals("consecutiveForbidden 不得被旧请求清零", 1, limiter.consecutiveForbidden.get())
        assertEquals("forbiddenProbeStage 不得被旧请求清零", 1, limiter.forbiddenProbeStage.get())

        // 429 同样推进 epoch 并允许将并发降至 1 路
        val epochBefore429 = limiter.epoch.get()
        limiter.onRateLimited429()
        assertTrue("429 应推进 epoch", limiter.epoch.get() > epochBefore429)
        assertEquals("429 限流应允许并发降到 1 路", 1, dynamicLimit.get())
        assertFalse("过期的 epochBefore429 不应清零 429 冷却", limiter.onSuccess(reqEpoch = epochBefore429))

        // 使用最新 epoch 调用 onSuccess 才能正常清零
        val latestEpoch = limiter.epoch.get()
        val clearedByLatest = limiter.onSuccess(reqEpoch = latestEpoch)
        assertTrue("最新 epoch 的 onSuccess 应正常清零", clearedByLatest)
        assertEquals(0, limiter.consecutiveForbidden.get())
        assertEquals(0, limiter.forbiddenProbeStage.get())
        assertEquals(0L, limiter.rateLimitUntilMonoMs.get())
    }

    @Test
    fun http2MultiPoolDispatchRotationNoConnectionClose_andAdaptiveConcurrencyRules() = runBlocking {
        // 1. 验证 Http2PoolGroup：3 池按 workerIdx % 3 分发、默认保留 HTTP/2 协商、读超时 15s、单槽与全池轮换均驱逐旧池
        val evictedPools = ArrayList<ConnectionPool>()
        val h2Group = HlsDownloader.Http2PoolGroup(
            size = HlsDownloader.HTTP2_POOL_COUNT,
            evictPool = { evictedPools += it }
        )
        assertEquals(3, h2Group.size)

        val c0 = h2Group.clientFor(0)
        val c1 = h2Group.clientFor(1)
        val c2 = h2Group.clientFor(2)
        assertNotSame(c0, c1)
        assertNotSame(c1, c2)
        assertNotSame(c0, c2)
        assertSame("workerIdx=3 应映射到 slot 0", c0, h2Group.clientFor(3))
        assertSame("workerIdx=4 应映射到 slot 1", c1, h2Group.clientFor(4))
        assertSame("workerIdx=5 应映射到 slot 2", c2, h2Group.clientFor(5))

        val p0 = h2Group.poolFor(0)
        val p1 = h2Group.poolFor(1)
        val p2 = h2Group.poolFor(2)
        assertNotSame(p0, p1)
        assertNotSame(p1, p2)
        assertEquals("分片读超时应收紧为 15_000ms", 15_000, c0.readTimeoutMillis)
        assertTrue("H2 客户端必须保留 HTTP/2 协议协商", c0.protocols.contains(Protocol.HTTP_2))
        val h1Client = NetClient.withHttp1Pool(NetClient.newHttp1Pool(), 12_000L, 15_000L)
        assertEquals(listOf(Protocol.HTTP_1_1), h1Client.protocols)

        // 单槽掉速轮换（workerIdx=4 -> slot 1）
        val rotatedOld1 = h2Group.rotateSlot(4)
        assertSame(p1, rotatedOld1)
        assertNotSame("slot 1 client 应已替换", c1, h2Group.clientFor(1))
        assertNotSame("slot 1 pool 应已替换", p1, h2Group.poolFor(1))
        assertSame("未轮换的 slot 0 应保持不变", c0, h2Group.clientFor(0))
        assertSame("未轮换的 slot 2 应保持不变", c2, h2Group.clientFor(2))
        assertEquals(listOf(p1), evictedPools)

        // 全池轮换应替换全部 3 个槽位并驱逐全部旧池
        val beforeRotateAll = listOf(h2Group.poolFor(0), h2Group.poolFor(1), h2Group.poolFor(2))
        val rotatedAllOld = h2Group.rotateAll()
        assertEquals(beforeRotateAll, rotatedAllOld)
        for (slot in 0 until 3) {
            assertNotSame("全池轮换后 slot $slot 应为新池", beforeRotateAll[slot], h2Group.poolFor(slot))
        }
        assertEquals(4, evictedPools.size)
        h2Group.evictAll()
        assertEquals(7, evictedPools.size)

        // 2. MockWebServer 端到端验证：切入 HTTP/2 降级后即便触发重试（needFreshConn=true）也绝不携带 Connection: close
        val seg0 = ByteArray(188 * 2) { idx -> if (idx % 188 == 0) 0x47 else 0x31 }
        val seg1 = ByteArray(188 * 2) { idx -> if (idx % 188 == 0) 0x47 else 0x32 }
        val s0Attempt = AtomicInteger(0)
        val connHeadersAfterH2 = java.util.Collections.synchronizedList(ArrayList<String?>())

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/hls/h2noclose/index.m3u8" -> MockResponse().setBody(
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXTINF:4.0,
                        s0.ts
                        #EXTINF:4.0,
                        s1.ts
                        #EXT-X-ENDLIST
                        """.trimIndent()
                    )
                    "/hls/h2noclose/s0.ts" -> {
                        val n = s0Attempt.incrementAndGet()
                        if (n >= 2) {
                            connHeadersAfterH2 += request.getHeader("Connection")
                        }
                        when (n) {
                            1 -> MockResponse().setResponseCode(403) // 触发 useHttp2Fallback=true 与 needFreshConn=true
                            2 -> MockResponse().setResponseCode(500) // H2 模式下再触发 onThrottle 与 needFreshConn=true
                            else -> MockResponse().setResponseCode(200).setBody(Buffer().write(seg0))
                        }
                    }
                    "/hls/h2noclose/s1.ts" -> MockResponse().setResponseCode(200).setBody(Buffer().write(seg1))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val outFile = HlsDownloader.download(
            playlistUrl = server.url("/hls/h2noclose/index.m3u8").toString(),
            referer = "https://cdn.example.com/watch/h2test",
            cookie = null,
            outDir = outDir,
            baseName = "h2_no_conn_close",
            onLog = { logs += it },
            onProgress = { _, _, _ -> },
            sourceKey = "track1_h2_no_conn_close"
        )
        assertNotNull("切入 HTTP/2 并经历 500 重试后应下载成功：${logs.joinToString()}", outFile)
        assertArrayEquals(seg0 + seg1, outFile!!.readBytes())
        assertTrue("切入 HTTP/2 后应至少观测到 2 次重试请求", connHeadersAfterH2.size >= 2)
        assertTrue(
            "HTTP/2 模式下严禁发送 Connection: close 请求头，实际=$connHeadersAfterH2",
            connHeadersAfterH2.none { it.equals("close", ignoreCase = true) }
        )

        // 3. 验证 AdaptiveConcurrencyController：1 路连续 2 片升 2 路、H2 软上限 6 路、onSegThrottle 每次 -1 且下限 2 路
        val fakeNowMs = AtomicLong(10_000L)
        val h2FallbackFlag = AtomicBoolean(true)
        val dynLimit = AtomicInteger(1)
        val throttleEvictWorkers = ArrayList<Int>()
        val controller = HlsDownloader.AdaptiveConcurrencyController(
            dynamicLimit = dynLimit,
            maxConcurrencyCap = 16,
            isHttp2Fallback = { h2FallbackFlag.get() },
            onThrottleEvict = { w -> throttleEvictWorkers += w },
            clockMs = { fakeNowMs.get() }
        )

        // dynamicLimit == 1 时连续成功 2 片即升到 2 路
        controller.onSegSuccess(512 * 1024L)
        assertEquals("仅成功 1 片时仍为 1 路", 1, dynLimit.get())
        controller.onSegSuccess(512 * 1024L)
        assertEquals("dynamicLimit==1 连续成功 2 片应立即升到 2 路", 2, dynLimit.get())

        // H2 降级模式下软上限为 6 路（2 -> 4 -> 6，不再突破 6）
        repeat(4) {
            fakeNowMs.addAndGet(3_000L)
            repeat(4) { controller.onSegSuccess(512 * 1024L) }
        }
        assertEquals("HTTP/2 会话并发软上限应为 6 路", 6, dynLimit.get())

        // onSegThrottle 每次 -1 路，且保留下限 2 路
        val expectedDrops = listOf(5, 4, 3, 2, 2)
        expectedDrops.forEachIndexed { idx, expected ->
            fakeNowMs.addAndGet(2_000L)
            controller.onSegThrottle(workerIdx = idx)
            assertEquals("第 ${idx + 1} 次 onSegThrottle 后并发应为 $expected", expected, dynLimit.get())
        }
        assertTrue("onSegThrottle 应触发连接池驱逐/轮换回调", throttleEvictWorkers.isNotEmpty())
    }
}
