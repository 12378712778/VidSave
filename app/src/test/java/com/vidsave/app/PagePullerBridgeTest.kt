package com.vidsave.app

import android.util.Base64
import com.vidsave.app.util.PagePuller
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 页面内取分片的「JS 桥收尾端」：页面把 base64 分片交给 [PagePuller.Bridge]，
 * 这里负责解密、按序号落盘、失败清残片。
 *
 * 用真实 AES/CBC/PKCS5Padding 加密再喂进去，断言落盘字节与原始明文 100% 一致 ——
 * 这样才敢说「下载下来的 ts 没被解坏」。
 */
@RunWith(RobolectricTestRunner::class)
class PagePullerBridgeTest {

    private val keyBytes = ByteArray(16) { (it + 1).toByte() }
    private val explicitIv = ByteArray(16) { (0xA0 + it).toByte() }

    private fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun encrypt(plain: ByteArray, iv: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        return c.doFinal(plain)
    }

    /** HLS 没写 IV 时，用媒体序号当 16 字节大端 IV */
    private fun seqIv(seq: Int): ByteArray {
        val iv = ByteArray(16)
        iv[12] = (seq ushr 24).toByte()
        iv[13] = (seq ushr 16).toByte()
        iv[14] = (seq ushr 8).toByte()
        iv[15] = seq.toByte()
        return iv
    }

    private fun payload(n: Int, size: Int): ByteArray =
        ByteArray(size) { i -> ((n * 31 + i) and 0xFF).toByte() }

    private fun tmpFile(): File =
        File.createTempFile("vs_bridge_", ".ts").also { it.delete() }

    private fun diag(count: Int, duration: Double, endlist: Boolean = true, variant: String = ""): JSONObject =
        JSONObject().apply {
            put("url", "https://cdn.example.com/hls/v1/index.m3u8")
            put("head", "#EXTM3U #EXT-X-VERSION:3 #EXT-X-TARGETDURATION:4")
            put("endlist", endlist)
            put("type", "VOD")
            put("mediaSeq", "0")
            put("target", "4")
            put("count", count)
            put("duration", duration)
            put("variant", variant)
            put("bw", if (variant.isBlank()) 0 else 2176000)
        }

    // ---------------------------------------------------------------- 解密正确性

    @Test
    fun bridge_decryptsWithExplicitIvByteForByte() {
        val out = tmpFile()
        val logs = mutableListOf<String>()
        val progress = mutableListOf<Float>()
        val bridge = PagePuller.Bridge(out, { logs += it }, { p, _ -> progress += p })

        val plains = listOf(payload(1, 4096), payload(2, 8192), payload(3, 1024))
        val info = JSONObject().apply {
            put("count", plains.size)
            put(
                "key",
                JSONObject().apply {
                    put("method", "AES-128")
                    put("b64", b64(keyBytes))
                    put("iv", hex(explicitIv))
                }
            )
            put("diag", diag(plains.size, 12.0))
        }
        bridge.start(info.toString(), "")

        plains.forEachIndexed { i, plain ->
            val ct = encrypt(plain, explicitIv)
            bridge.seg(i, b64(ct), i.toLong(), 200, "")
        }
        bridge.done(plains.size, "")

        assertTrue("不应有错误：${bridge.error}", bridge.error == null)
        assertTrue(bridge.finished)
        assertEquals(3, bridge.segs)
        val expected = plains.reduce { a, b -> a + b }
        assertTrue("落盘字节必须和明文完全一致", expected.contentEquals(out.readBytes()))
        assertEquals(expected.size.toLong(), out.length())
        assertTrue(progress.isNotEmpty())
        out.delete()
    }

    @Test
    fun bridge_decryptsWithSeqDerivedIv() {
        val out = tmpFile()
        val bridge = PagePuller.Bridge(out, {}, { _, _ -> })

        val plains = listOf(payload(11, 2048), payload(12, 2048), payload(13, 2048))
        val info = JSONObject().apply {
            put("count", plains.size)
            put(
                "key",
                JSONObject().apply {
                    put("method", "AES-128")
                    put("b64", b64(keyBytes))
                    // 故意不给 iv：走 seqToIv
                }
            )
            put("diag", diag(plains.size, 12.0))
        }
        bridge.start(info.toString(), "")

        plains.forEachIndexed { i, plain ->
            bridge.seg(i, b64(encrypt(plain, seqIv(i))), i.toLong(), 200, "")
        }
        bridge.done(plains.size, "")

        assertTrue("应该没有错误：${bridge.error}", bridge.error == null)
        val expected = plains.reduce { a, b -> a + b }
        assertTrue(expected.contentEquals(out.readBytes()))
        out.delete()
    }

    @Test
    fun bridge_ignoresJsonNullInitAndNullIv() {
        val out = tmpFile()
        val bridge = PagePuller.Bridge(out, {}, { _, _ -> })

        val plains = listOf(payload(14, 1500), payload(15, 1500))
        // 复现 pullJs() 真实传参：无 EXT-X-MAP 且无 IV 时传 JSON null
        val info = JSONObject().apply {
            put("count", plains.size)
            put("init", JSONObject.NULL)
            put(
                "key",
                JSONObject().apply {
                    put("method", "AES-128")
                    put("b64", b64(keyBytes))
                    put("iv", JSONObject.NULL)
                }
            )
            put("diag", diag(plains.size, 12.0))
        }
        bridge.start(info.toString(), "")

        plains.forEachIndexed { i, plain ->
            bridge.seg(i, b64(encrypt(plain, seqIv(i))), i.toLong(), 200, "")
        }
        bridge.done(plains.size, "")

        assertTrue("JSON null 不应引发 NumberFormatException：${bridge.error}", bridge.error == null)
        val expected = plains.reduce { a, b -> a + b }
        assertTrue("无 init 时不能写进 \"null\" 解出的 9e e9 65 垃圾头", expected.contentEquals(out.readBytes()))
        out.delete()
    }

    @Test
    fun bridge_writesInitSegmentBeforeMedia() {
        val out = tmpFile()
        val bridge = PagePuller.Bridge(out, {}, { _, _ -> })

        val init = ByteArray(700) { 0x11 }
        val plains = listOf(payload(21, 1500))
        val info = JSONObject().apply {
            put("count", 1)
            put("init", b64(init))
            put("diag", diag(1, 4.0))
        }
        bridge.start(info.toString(), "")
        bridge.seg(0, b64(plains[0]), 0, 200, "")
        bridge.done(1, "")

        val expected = init + plains[0]
        assertTrue("EXT-X-MAP 初始化段要写在最前面", expected.contentEquals(out.readBytes()))
        // 初始化段不算分片，统计只按真正落盘的媒体分片
        assertEquals(1500, bridge.minSegBytes)
        out.delete()
    }

    @Test
    fun bridge_passesThroughWhenMethodNone() {
        val out = tmpFile()
        val bridge = PagePuller.Bridge(out, {}, { _, _ -> })

        val plains = listOf(payload(31, 999), payload(32, 512))
        val info = JSONObject().apply {
            put("count", 2)
            put("diag", diag(2, 8.0))
        }
        bridge.start(info.toString(), "")
        plains.forEachIndexed { i, p -> bridge.seg(i, b64(p), i.toLong(), 200, "") }
        bridge.done(2, "")

        assertTrue(bridge.error == null)
        val expected = plains.reduce { a, b -> a + b }
        assertTrue(expected.contentEquals(out.readBytes()))
        // 分片字节统计只算真正落盘的分片
        assertEquals(512, bridge.minSegBytes)
        assertEquals(999, bridge.maxSegBytes)
        out.delete()
    }

    // ---------------------------------------------------------------- 诊断日志

    @Test
    fun bridge_logsPlaylistDiagnostics() {
        val out = tmpFile()
        val logs = mutableListOf<String>()
        val bridge = PagePuller.Bridge(out, { logs += it }, { _, _ -> })

        val plains = listOf(payload(41, 300))
        val info = JSONObject().apply {
            put("count", 1)
            put("diag", diag(1, 6.0, endlist = false, variant = "https://cdn/hls/v1/1080p/index.m3u8"))
        }
        bridge.start(info.toString(), "")
        bridge.seg(0, b64(plains[0]), 0, 200, "")
        bridge.done(1, "")

        val all = logs.joinToString("\n")
        assertTrue("要打出 ENDLIST 诊断：\n$all", all.contains("ENDLIST="))
        assertTrue("要打出分片统计：\n$all", all.contains("分片统计："))
        assertTrue("要打出播放列表地址：\n$all", all.contains("播放列表地址："))
        assertTrue("要打出主列表 variant：\n$all", all.contains("主列表：选中最优 variant"))
        assertTrue("小列表要告警：\n$all", all.contains("这个播放列表只有"))
        out.delete()
    }

    @Test
    fun bridge_warnsWhenDiagMissing() {
        val out = tmpFile()
        val logs = mutableListOf<String>()
        val bridge = PagePuller.Bridge(out, { logs += it }, { _, _ -> })
        bridge.start("""{"count":0}""", "")
        bridge.done(0, "")
        assertTrue(logs.any { it.contains("页面没有回传") })
        out.delete()
    }

    // ---------------------------------------------------------------- 失败清理与滑动窗口跳号

    @Test
    fun bridge_seqGapFailsAndDeletesPartial() {
        val out = tmpFile()
        val logs = mutableListOf<String>()
        val bridge = PagePuller.Bridge(out, { logs += it }, { _, _ -> })

        bridge.start(JSONObject().apply { put("count", 3); put("diag", diag(3, 12.0, endlist = true)) }.toString(), "")
        bridge.seg(0, b64(payload(51, 1024)), 0, 200, "")
        assertTrue("第一片应已落盘", out.length() > 0)

        // VOD 模式下序号 1 丢了，直接来 2 -> 必须报错并清残片
        bridge.seg(1, b64(payload(52, 1024)), 2, 200, "")

        val err = bridge.error
        assertNotNull("序号不连续必须报错", err)
        assertTrue("错误里要说清期望/实际：$err", err!!.contains("分片序号不连续"))
        assertFalse("临时 .ts 必须删掉", out.exists())
        assertTrue(logs.any { it.contains("已删除未完成的临时文件") })
        assertTrue(bridge.finished)
    }

    @Test
    fun bridge_slidingWindowToleratesForwardSeqGap() {
        val out = tmpFile()
        val logs = mutableListOf<String>()
        val bridge = PagePuller.Bridge(out, { logs += it }, { _, _ -> })

        val seg0 = payload(55, 512)
        val seg3 = payload(56, 512)
        val seg4 = payload(57, 512)
        bridge.start(JSONObject().apply { put("count", 3); put("diag", diag(3, 12.0, endlist = false)) }.toString(), "")
        bridge.seg(0, b64(seg0), 0, 200, "")
        // 无 ENDLIST 滑动窗口下，seq=3 > expect=1：应记录日志并跳号续录，不删毁全片
        bridge.seg(1, b64(seg3), 3, 200, "")
        bridge.seg(2, b64(seg4), 4, 200, "")
        bridge.done(3, "")

        assertNull("滑动窗口前向跳号不应报错：${bridge.error}", bridge.error)
        assertTrue(bridge.finished)
        assertEquals(3, bridge.segs)
        assertTrue(logs.any { it.contains("滑动窗口分片跳号") })
        assertTrue((seg0 + seg3 + seg4).contentEquals(out.readBytes()))
        out.delete()
    }

    @Test
    fun bridge_failDeletesPartialAndKeepsMessage() {
        val out = tmpFile()
        val logs = mutableListOf<String>()
        val bridge = PagePuller.Bridge(out, { logs += it }, { _, _ -> })

        bridge.start(JSONObject().apply { put("count", 3); put("diag", diag(3, 12.0)) }.toString(), "")
        bridge.seg(0, b64(payload(61, 2048)), 0, 200, "")
        bridge.fail("第 2 片 401", "")

        assertEquals("第 2 片 401", bridge.error)
        assertFalse("失败后不能留残片", out.exists())
        assertTrue(bridge.finished)
        assertTrue(logs.any { it.contains("已删除未完成的临时文件") })
    }

    @Test
    fun bridge_dropPartialIsIdempotent() {
        val out = tmpFile()
        val bridge = PagePuller.Bridge(out, {}, { _, _ -> })
        bridge.start("""{"count":1}""", "")
        bridge.seg(0, b64(payload(71, 256)), 0, 200, "")
        bridge.dropPartial()
        bridge.dropPartial()
        assertFalse(out.exists())
    }

    @Test
    fun bridge_unsupportedKeyMethodFailsGracefully() {
        val out = tmpFile()
        val bridge = PagePuller.Bridge(out, {}, { _, _ -> })
        bridge.start(
            JSONObject().apply {
                put("count", 1)
                put(
                    "key",
                    JSONObject().apply {
                        put("method", "SAMPLE-AES")
                        put("b64", b64(keyBytes))
                    }
                )
            }.toString(),
            ""
        )
        bridge.seg(0, b64(ByteArray(64)), 0, 200, "")
        assertTrue(bridge.error!!.contains("不支持的加密方式"))
        assertFalse(out.exists())
    }

    // ---------------------------------------------------------------- Nonce 鉴权

    @Test
    fun bridge_rejectsMissingOrWrongNonceWithoutWritingFile() {
        val out = tmpFile()
        val logs = mutableListOf<String>()
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.let { hex(it) }
        val bridge = PagePuller.Bridge(
            out = out,
            onLog = { logs += it },
            onProgress = { _, _ -> },
            expectedNonce = nonce
        )

        val info = JSONObject().apply {
            put("count", 1)
            put("diag", diag(1, 4.0))
        }.toString()
        val segData = b64(payload(81, 512))

        // 空 nonce 调用必须静默拒绝且不写盘、不写日志、不改 total
        bridge.start(info, "")
        bridge.log("spoofed-empty", "")
        bridge.total(99, "")
        bridge.seg(0, segData, 0, 200, "")
        bridge.done(1, "")
        bridge.fail("injected", "")

        assertFalse("空 nonce 不应创建文件", out.exists())
        assertEquals(0L, bridge.written)
        assertEquals(0, bridge.segs)
        assertEquals(0, bridge.count)
        assertTrue("空 nonce 不应触发 onLog", logs.isEmpty())
        assertFalse("空 nonce 不应标记 finished", bridge.finished)
        assertNull("空 nonce 不应写入 error", bridge.error)

        // 错误 nonce 调用同样必须静默拒绝且不写盘、不写日志、不改 total
        bridge.start(info, "00000000000000000000000000000000")
        bridge.log("spoofed-wrong", "wrong-nonce")
        bridge.total(88, "wrong-nonce")
        bridge.seg(0, segData, 0, 200, "wrong-nonce")
        bridge.done(1, "wrong-nonce")
        bridge.fail("injected", "wrong-nonce")

        assertFalse("错误 nonce 不应创建文件", out.exists())
        assertEquals(0L, bridge.written)
        assertEquals(0, bridge.segs)
        assertEquals(0, bridge.count)
        assertTrue("错误 nonce 不应触发 onLog", logs.isEmpty())
        assertFalse("错误 nonce 不应标记 finished", bridge.finished)
        assertNull("错误 nonce 不应写入 error", bridge.error)
    }

    @Test
    fun bridge_acceptsValidNonceAndIgnoresSpoofedCalls() {
        val out = tmpFile()
        val logs = mutableListOf<String>()
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.let { hex(it) }
        val bridge = PagePuller.Bridge(
            out = out,
            onLog = { logs += it },
            onProgress = { _, _ -> },
            expectedNonce = nonce
        )

        val plain = payload(82, 1024)
        val info = JSONObject().apply {
            put("count", 1)
            put("diag", diag(1, 4.0))
        }.toString()

        bridge.start(info, nonce)
        // 混入伪造 fail/seg/log/total 应被静默忽略
        bridge.fail("spoofed", "bad-nonce")
        bridge.seg(0, b64(payload(99, 256)), 0, 200, "bad-nonce")
        bridge.log("spoofed-log", "bad-nonce")
        bridge.total(999, "bad-nonce")
        assertFalse(bridge.finished)
        assertNull(bridge.error)
        assertEquals(1, bridge.count)
        assertFalse(logs.contains("spoofed-log"))

        // 合法 nonce 的 log/total/seg/done 必须生效
        bridge.log("valid-log", nonce)
        bridge.total(5, nonce)
        assertEquals(5, bridge.count)
        assertTrue(logs.contains("valid-log"))

        bridge.seg(0, b64(plain), 0, 200, nonce)
        bridge.done(1, nonce)

        assertTrue(bridge.finished)
        assertNull(bridge.error)
        assertEquals(1, bridge.segs)
        assertTrue(plain.contentEquals(out.readBytes()))
        out.delete()
    }

    @Test
    fun pagePuller_isSameTargetSiteRejectsAdRedirectsAndDowngrade() {
        assertTrue(PagePuller.isSameTargetSite("https://video.example.com/v/abc", "https://video.example.com/v/abc"))
        assertTrue(PagePuller.isSameTargetSite("https://www.video.example.com/v/abc", "https://video.example.com/v/abc"))
        assertTrue(PagePuller.isSameTargetSite("https://m.video.example.com/v/abc", "https://video.example.com/v/abc"))
        assertFalse(PagePuller.isSameTargetSite("https://ad.adnet-a.com/pop", "https://video.example.com/v/abc"))
        assertFalse(PagePuller.isSameTargetSite("http://video.example.com/v/abc", "https://video.example.com/v/abc"))
        assertFalse(PagePuller.isSameTargetSite("about:blank", "https://video.example.com/v/abc"))
        assertFalse(PagePuller.isSameTargetSite(null, "https://video.example.com/v/abc"))
    }

    @Test
    fun pullJs_supportsUppercaseHexIvAndIpv6Guard() {
        val pullMethod = PagePuller::class.java.getDeclaredMethod(
            "pullJs",
            List::class.java,
            String::class.java
        ).apply { isAccessible = true }
        val js = pullMethod.invoke(PagePuller, listOf("https://cdn.example.com/a.m3u8"), "nonce123") as String
        assertTrue("EXT-X-KEY IV 正则应带 /i 兼容大写 0X", js.contains("/IV=0x([0-9a-fA-F]+)/i"))
        assertTrue("isPrivateHost 应保留 IPv6 冒号守卫", js.contains("h.indexOf(':') >= 0"))
    }

    @Test
    fun pagePuller_anchorInjectedAt_keepsFirstTimestampAcrossReinjects() {
        val first = PagePuller.anchorInjectedAt(0L, 10_000L)
        assertEquals(10_000L, first)
        // 8 秒后重复注入不得覆盖首次锚点，确保 90 秒 0 字节空闲超时能正常触发
        assertEquals(10_000L, PagePuller.anchorInjectedAt(first, 18_000L))
        assertEquals(10_000L, PagePuller.anchorInjectedAt(first, 105_000L))
    }

    @Test
    fun pagePuller_shouldRetryInject_throttlesWithin8sCapsAt2RetriesAndDecouplesTimestamps() {
        val injectedAt = 10_000L

        // 未满 8 秒（含恰好 8000ms）必须节流不重试
        assertFalse(
            PagePuller.shouldRetryInject(
                pageLoaded = true,
                bridgeCount = 0,
                injectedAt = injectedAt,
                lastInjectAttemptAt = 10_000L,
                injectRetries = 0,
                now = 17_999L
            )
        )
        assertFalse(
            PagePuller.shouldRetryInject(
                pageLoaded = true,
                bridgeCount = 0,
                injectedAt = injectedAt,
                lastInjectAttemptAt = 10_000L,
                injectRetries = 0,
                now = 18_000L
            )
        )

        // 超过 8 秒允许第 1 次重试
        assertTrue(
            PagePuller.shouldRetryInject(
                pageLoaded = true,
                bridgeCount = 0,
                injectedAt = injectedAt,
                lastInjectAttemptAt = 10_000L,
                injectRetries = 0,
                now = 18_001L
            )
        )

        // injectedAt 保持首次锚点（10_000L），但 lastInjectAttemptAt 已推进到 18_001L：
        // 即使 now - injectedAt > 8_000L，因距上次尝试不足 8 秒仍不得重试（两者解耦）
        assertFalse(
            PagePuller.shouldRetryInject(
                pageLoaded = true,
                bridgeCount = 0,
                injectedAt = injectedAt,
                lastInjectAttemptAt = 18_001L,
                injectRetries = 1,
                now = 22_000L
            )
        )

        // 距上次尝试超过 8 秒且未达重试上限（injectRetries = 1 < 2），允许第 2 次重试
        assertTrue(
            PagePuller.shouldRetryInject(
                pageLoaded = true,
                bridgeCount = 0,
                injectedAt = injectedAt,
                lastInjectAttemptAt = 18_001L,
                injectRetries = 1,
                now = 26_002L
            )
        )

        // 达到最大重试上限（2 次）后，即使超过 8 秒也必须返回 false
        assertFalse(
            PagePuller.shouldRetryInject(
                pageLoaded = true,
                bridgeCount = 0,
                injectedAt = injectedAt,
                lastInjectAttemptAt = 26_002L,
                injectRetries = 2,
                now = 100_000L
            )
        )

        // 前置条件不满足（页面未加载 / 已有分片计数 / 尚未首次注入）均不重试
        assertFalse(
            PagePuller.shouldRetryInject(
                pageLoaded = false,
                bridgeCount = 0,
                injectedAt = injectedAt,
                lastInjectAttemptAt = 10_000L,
                injectRetries = 0,
                now = 20_000L
            )
        )
        assertFalse(
            PagePuller.shouldRetryInject(
                pageLoaded = true,
                bridgeCount = 3,
                injectedAt = injectedAt,
                lastInjectAttemptAt = 10_000L,
                injectRetries = 0,
                now = 20_000L
            )
        )
        assertFalse(
            PagePuller.shouldRetryInject(
                pageLoaded = true,
                bridgeCount = 0,
                injectedAt = 0L,
                lastInjectAttemptAt = 0L,
                injectRetries = 0,
                now = 20_000L
            )
        )
    }

    @Test
    fun pagePuller_isAllowedMirrorRedirect_allowsSameSiteAndWhitelistedFamiliesOnly() {
        // 同主域及子域放行
        assertTrue(PagePuller.isAllowedMirrorRedirect("video.example.com", "video.example.com"))
        assertTrue(PagePuller.isAllowedMirrorRedirect("m.video.example.com", "www.video.example.com"))
        assertTrue(PagePuller.isAllowedMirrorRedirect("www.example.com", "example.com"))

        // 白名单镜像族放行（example-media.* 与 video.example.com / video.example.net / video.example.org）
        assertTrue(PagePuller.isAllowedMirrorRedirect("media.example.com", "media.example.net"))
        assertTrue(PagePuller.isAllowedMirrorRedirect("www.media.example.org", "m.media.example.net"))
        assertTrue(PagePuller.isAllowedMirrorRedirect("media.example.tv", "media.example.me"))
        assertTrue(PagePuller.isAllowedMirrorRedirect("video.example.net", "video.example.com"))
        assertTrue(PagePuller.isAllowedMirrorRedirect("m.video.example.org", "www.video.example.net"))

        // 无关第三方域名与跨家族重定向必须拒绝
        assertFalse(PagePuller.isAllowedMirrorRedirect("ad.adnet-a.com", "video.example.com"))
        assertFalse(PagePuller.isAllowedMirrorRedirect("media.example.com", "video.example.com"))
        assertFalse(PagePuller.isAllowedMirrorRedirect(null, "video.example.com"))
        assertFalse(PagePuller.isAllowedMirrorRedirect("video.example.com", ""))

        // 仅 SLD 相同但不在白名单中的域名必须拒绝
        assertFalse(PagePuller.isAllowedMirrorRedirect("example.evil.org", "example.com"))
        assertFalse(PagePuller.isAllowedMirrorRedirect("foo.net", "foo.com"))
        assertFalse(PagePuller.isAllowedMirrorRedirect("example-media.evil.org", "media.example.com"))
        assertFalse(PagePuller.isAllowedMirrorRedirect("rou.com", "video.example.com"))
    }

    @Test
    fun bridge_emitsDownloadPrefixedProgressWithSizeAndSpeed() {
        val out = tmpFile()
        val progressLines = mutableListOf<String>()
        val bridge = PagePuller.Bridge(out, {}, { _, line -> progressLines += line })

        val info = JSONObject().apply {
            put("count", 2)
            put("diag", diag(2, 8.0))
        }
        bridge.start(info.toString(), "")
        bridge.seg(0, b64(payload(1, 4096)), 0, 200, "")
        bridge.seg(1, b64(payload(2, 4096)), 1, 200, "")
        bridge.done(2, "")

        assertTrue("应发出至少一条进度行", progressLines.isNotEmpty())
        val lastLine = progressLines.last()
        assertTrue("进度行必须带 [download] 前缀以便卡片显示详情，实际=$lastLine", lastLine.startsWith("[download] 分片 "))
        assertTrue("进度行必须包含实时速率，实际=$lastLine", lastLine.contains("/s"))
        out.delete()
    }

    @Test
    fun pullJs_enforcesConcurrency4Timeout45sAndCachedCredsGuard() {
        val pullMethod = PagePuller::class.java.getDeclaredMethod(
            "pullJs",
            List::class.java,
            String::class.java
        ).apply { isAccessible = true }
        val js = pullMethod.invoke(PagePuller, listOf("https://cdn.example.com/a.m3u8"), "nonce123") as String
        assertTrue("SEG_CONC 应降为 4 避免大分片抢带宽", js.contains("var SEG_CONC = 4;"))
        assertTrue("SEG_TIMEOUT_MS 应提至 45000", js.contains("var SEG_TIMEOUT_MS = 45000;"))
        assertTrue(
            "credsByOrigin 缓存命中后遇断连不得回退 omit，且未缓存源回退须在剩余预算内",
            js.contains("if (!cached && first === 'include' && !isAbort && (!timeoutMs || remain > 1000))")
        )

        val timeoutMatch = Regex("""var\s+SEG_TIMEOUT_MS\s*=\s*(\d+)\s*;""").find(js)
        val triesMatch = Regex("""tryBytes\(\s*s\.uri\s*,\s*(\d+)\s*\)""").find(js)
        assertNotNull("应能从 pullJs 提取 SEG_TIMEOUT_MS", timeoutMatch)
        assertNotNull("应能从 pullJs 提取 tryBytes(s.uri, N)", triesMatch)

        val segTimeoutMs = timeoutMatch!!.groupValues[1].toLong()
        val tries = triesMatch!!.groupValues[1].toInt()
        assertEquals("分片最大尝试次数应为 3 以满足看门狗预算", 3, tries)

        // tryBytes 指数退避：400ms * 2^attempt（第 0 次失败后等 400ms，第 1 次失败后等 800ms）
        var backoffMs = 0L
        for (attempt in 0 until (tries - 1)) {
            backoffMs += 400L shl attempt
        }

        val idleField = PagePuller::class.java.getDeclaredField("IDLE_TIMEOUT_MS").apply {
            isAccessible = true
        }
        val idleTimeoutMs = idleField.getLong(null)
        val worstCaseMs = tries * segTimeoutMs + backoffMs
        assertTrue(
            "最坏单分片重试预算(${worstCaseMs}ms = ${tries}*${segTimeoutMs} + ${backoffMs}) 必须严格小于看门狗(${idleTimeoutMs}ms)",
            worstCaseMs < idleTimeoutMs
        )
    }

    @Test
    fun bridge_cancelAndDropWithCancelledReportsNoResumeAndBlocksLateSegs() {
        val out = tmpFile()
        val logs = mutableListOf<String>()
        val bridge = PagePuller.Bridge(out, { logs += it }, { _, _ -> })

        bridge.start(JSONObject().apply { put("count", 3); put("diag", diag(3, 12.0)) }.toString(), "")
        bridge.seg(0, b64(payload(91, 2048)), 0, 200, "")
        assertTrue("首片落盘后临时文件应存在", out.exists() && out.length() > 0)

        bridge.cancelAndDrop(cancelled = true)

        assertTrue("cancelAndDrop 必须标记 finished", bridge.finished)
        assertFalse("取消/暂停后必须删除未完成临时文件", out.exists())
        assertTrue(
            "日志应如实提示页内兜底暂不支持断点续传：${logs.joinToString(" | ")}",
            logs.any { it.contains("页内兜底暂不支持断点续传") }
        )
        assertFalse(
            "日志绝不能误报断点已保留",
            logs.any { it.contains("断点已保留") }
        )

        // 迟到的 JS 回调不得复活临时文件
        bridge.seg(1, b64(payload(92, 1024)), 1, 200, "")
        assertFalse("迟到的 seg 回调不得复活已清理的临时文件", out.exists())
    }

    // ---------------------------------------------------------------- 共享 .hls_cache_* 断点续传

    private fun tmpDir(): File =
        File.createTempFile("vs_cache_", "").apply {
            delete()
            mkdirs()
        }

    @Test
    fun bridge_cacheModeWritesMissingSegsOutOfOrderAtomicallyWithAes128AndTracksSessionSpeed() {
        val out = tmpFile()
        val cacheDir = tmpDir()
        try {
            val seg0 = payload(100, 1024)
            val seg1 = payload(101, 1024)
            val metaFile = File(cacheDir, "manifest.meta").apply { writeText("count=5\nbyterange=none") }
            File(cacheDir, "000000.seg").writeBytes(seg0)
            File(cacheDir, "000001.seg").writeBytes(seg1)

            // 模拟已复用 476 MB，验证网速计算仅计本次 sessionBytes，不把复用字节算成几百 MB/s
            val existingBytes = 476L * 1024 * 1024
            val progressLines = mutableListOf<String>()
            val bridge = PagePuller.Bridge(
                out = out,
                onLog = {},
                onProgress = { _, line -> progressLines += line },
                cacheDir = cacheDir,
                existingIndices = setOf(0, 1),
                existingBytes = existingBytes
            )

            val plain2 = payload(102, 4096)
            val plain3 = payload(103, 3072)
            val plain4 = payload(104, 2048)

            val info = JSONObject().apply {
                put("count", 5)
                put(
                    "key",
                    JSONObject().apply {
                        put("method", "AES-128")
                        put("b64", b64(keyBytes))
                        put("iv", JSONObject.NULL)
                    }
                )
                put("diag", diag(5, 20.0))
            }
            bridge.start(info.toString(), "")

            // 乱序按 origIdx（2, 4, 3）写入缺失分片，AES-128 按 seq 推 IV 解密
            bridge.seg(2, b64(encrypt(plain2, seqIv(2))), 2, 200, "")
            bridge.seg(4, b64(encrypt(plain4, seqIv(4))), 4, 200, "")
            bridge.seg(3, b64(encrypt(plain3, seqIv(3))), 3, 200, "")
            bridge.done(5, "")

            assertNull("共享缓存乱序写入不应报错：${bridge.error}", bridge.error)
            assertTrue(bridge.finished)
            assertTrue(bridge.isCacheMode)
            assertFalse("共享缓存模式不应写单文件 out", out.exists())

            assertTrue("000000.seg 应完好保留", seg0.contentEquals(File(cacheDir, "000000.seg").readBytes()))
            assertTrue("000001.seg 应完好保留", seg1.contentEquals(File(cacheDir, "000001.seg").readBytes()))
            assertTrue("manifest.meta 应完好保留", metaFile.isFile)
            assertTrue("000002.seg 解密字节必须 100% 一致", plain2.contentEquals(File(cacheDir, "000002.seg").readBytes()))
            assertTrue("000003.seg 解密字节必须 100% 一致", plain3.contentEquals(File(cacheDir, "000003.seg").readBytes()))
            assertTrue("000004.seg 解密字节必须 100% 一致", plain4.contentEquals(File(cacheDir, "000004.seg").readBytes()))

            val leftoverTmp = cacheDir.listFiles()?.filter { it.name.endsWith(".seg.tmp") || it.name == "init.mp4.tmp" }.orEmpty()
            assertTrue("原子落盘后不得残留 .tmp 文件：$leftoverTmp", leftoverTmp.isEmpty())

            val expectedSessionBytes = (plain2.size + plain3.size + plain4.size).toLong()
            assertEquals("doneCount 应包含已复用 2 片 + 新写入 3 片", 5, bridge.doneCount)
            assertEquals("segs 仅计本次新落盘 3 片", 3, bridge.segs)
            assertEquals("sessionBytes 仅计本次新写入字节", expectedSessionBytes, bridge.sessionBytes)
            assertEquals("written 应为已复用 + 本次新写入", existingBytes + expectedSessionBytes, bridge.written)

            assertTrue("应发出进度行", progressLines.isNotEmpty())
            val lastLine = progressLines.last()
            assertTrue("进度行应包含复用后的总片数 5/5，实际=$lastLine", lastLine.contains("5/5"))
            val speedPart = lastLine.substringAfterLast("·").trim()
            assertFalse("网速仅计 sessionBytes（~9KB），绝不能因 476MB 复用字节算出 MB/s：$lastLine", speedPart.contains("MB/s"))
        } finally {
            out.delete()
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun bridge_cacheModeCancelAndDropOnlyDeletesTmpFilesAndPreservesCache() {
        val out = tmpFile()
        val cacheDir = tmpDir()
        try {
            val seg0 = File(cacheDir, "000000.seg").apply { writeBytes(payload(110, 512)) }
            val seg1 = File(cacheDir, "000001.seg").apply { writeBytes(payload(111, 512)) }
            val initFile = File(cacheDir, "init.mp4").apply { writeBytes(ByteArray(128) { 0x22 }) }
            val metaFile = File(cacheDir, "manifest.meta").apply { writeText("count=4\nbyterange=none") }
            val segTmp = File(cacheDir, "000002.seg.tmp").apply { writeBytes(ByteArray(64)) }
            val initTmp = File(cacheDir, "init.mp4.tmp").apply { writeBytes(ByteArray(32)) }

            val bridge = PagePuller.Bridge(
                out = out,
                onLog = {},
                onProgress = { _, _ -> },
                cacheDir = cacheDir,
                existingIndices = setOf(0, 1),
                existingBytes = 1024L
            )
            bridge.start(JSONObject().apply { put("count", 4); put("diag", diag(4, 16.0)) }.toString(), "")

            bridge.cancelAndDrop(cancelled = true)

            assertTrue("cancelAndDrop 必须标记 finished", bridge.finished)
            assertFalse("*.seg.tmp 必须删除", segTmp.exists())
            assertFalse("init.mp4.tmp 必须删除", initTmp.exists())
            assertTrue("cacheDir 目录绝不能删除", cacheDir.isDirectory)
            assertTrue("已完成 000000.seg 绝不能删除", seg0.isFile && seg0.length() == 512L)
            assertTrue("已完成 000001.seg 绝不能删除", seg1.isFile && seg1.length() == 512L)
            assertTrue("已完成 init.mp4 绝不能删除", initFile.isFile && initFile.length() == 128L)
            assertTrue("manifest.meta 绝不能删除", metaFile.isFile)

            // 迟到的 seg 回调不得再写入新分片
            bridge.seg(2, b64(payload(112, 256)), 2, 200, "")
            assertFalse("迟到的 seg 回调不得写入 000002.seg", File(cacheDir, "000002.seg").exists())
        } finally {
            out.delete()
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun bridge_cacheResetClearsOldSegsAndFallsBackToSingleFile() {
        val out = tmpFile()
        val cacheDir = tmpDir()
        try {
            val oldSeg = File(cacheDir, "000000.seg").apply { writeBytes(payload(120, 512)) }
            val metaFile = File(cacheDir, "manifest.meta").apply { writeText("count=5") }
            var resetCalled = false

            val bridge = PagePuller.Bridge(
                out = out,
                onLog = {},
                onProgress = { _, _ -> },
                cacheDir = cacheDir,
                existingIndices = setOf(0),
                existingBytes = 512L,
                onCacheReset = { resetCalled = true }
            )

            bridge.cacheReset("分片总数不一致", "")

            assertTrue("应触发 onCacheReset 回调", resetCalled)
            assertTrue("cacheResetTriggered 应为 true", bridge.cacheResetTriggered)
            assertFalse("回退后应切出缓存模式", bridge.isCacheMode)
            assertFalse("旧分片应被清理", oldSeg.exists())
            assertFalse("旧 manifest.meta 应被清理", metaFile.exists())

            val plain = payload(121, 1024)
            bridge.start(JSONObject().apply { put("count", 1); put("diag", diag(1, 4.0)) }.toString(), "")
            bridge.seg(0, b64(plain), 0, 200, "")
            bridge.done(1, "")

            assertNull("回退单文件拉取不应报错：${bridge.error}", bridge.error)
            assertTrue("回退后应完整写入单文件 out", plain.contentEquals(out.readBytes()))
        } finally {
            out.delete()
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun pullJs_withResumeCacheAndQualityPrefIsStrictEs5() {
        val cacheDir = tmpDir()
        try {
            val spec = PagePuller.ResumeCacheSpec(
                cacheDir = cacheDir,
                variant = "https://cdn.example.com/hls/720p/index.m3u8",
                count = 6,
                firstSeg = "https://cdn.example.com/hls/720p/seg0.ts@-1:-1",
                lastSeg = "https://cdn.example.com/hls/720p/seg5.ts@-1:-1",
                byteRange = "none",
                existingIndices = setOf(0, 1, 4),
                existingBytes = 3072L
            )
            val pullMethod = PagePuller::class.java.getDeclaredMethod(
                "pullJs",
                List::class.java,
                String::class.java,
                PagePuller.ResumeCacheSpec::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val js = pullMethod.invoke(
                PagePuller,
                listOf("https://cdn.example.com/hls/master.m3u8"),
                "nonce123",
                spec,
                "720"
            ) as String

            assertTrue("应包含 origIdx 原始下标绑定", js.contains("origIdx"))
            assertTrue("应包含 cacheReset 回退通道", js.contains("cacheReset"))
            assertTrue("应包含 existing 跳过逻辑", js.contains("existingSet") && js.contains("RESUME.existing"))
            assertTrue("应包含 qualityPref 与 RESOLUTION 解析选流逻辑", js.contains("QUALITY_PREF") && js.contains("RESOLUTION="))
            assertTrue("应包含 stripMetaSegUrl 剥离 @-1:-1 后缀函数", js.contains("stripMetaSegUrl"))
            assertTrue("应包含延迟 vsCacheReset 并清零 RESUME 逻辑", js.contains("if (RESUME && !useResume)") && js.contains("RESUME = null;"))
            assertTrue("应包含 variant 归一化函数与 URL 规范化", js.contains("normalizeVariantUrl") && js.contains("new URL(s).href"))
            assertTrue("应注入带 @-1:-1 后缀及跳号 existing=[0,1,4] 的 resumeCache 数据",
                js.contains("\"count\":6") && js.contains("[0,1,4]") &&
                    js.contains("seg0.ts@-1:-1") && js.contains("seg5.ts@-1:-1"))
            assertTrue("应注入 qualityPref=\"720\"", js.contains("var QUALITY_PREF = \"720\";"))

            // 严守 ES5 语法检查：禁止 const / let / => / 模板字符串反引号
            assertFalse("pullJs 严禁出现 ES6 const 声明", Regex("""\bconst\s+""").containsMatchIn(js))
            assertFalse("pullJs 严禁出现 ES6 let 声明", Regex("""\blet\s+""").containsMatchIn(js))
            assertFalse("pullJs 严禁出现 ES6 箭头函数 =>", js.contains("=>"))
            assertFalse("pullJs 严禁出现 ES6 模板字符串反引号", js.contains("`"))
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun bridge_supportsLargeLongSeqAboveIntMax() {
        val out = tmpFile()
        try {
            val nonce = "long-seq-nonce"
            val bridge = PagePuller.Bridge(out, {}, { _, _ -> }, expectedNonce = nonce)
            val seq0 = 3_000_000_000L
            val seq1 = 3_000_000_001L

            fun seqIv64(seq: Long): ByteArray {
                val iv = ByteArray(16)
                for (b in 0..7) {
                    iv[8 + b] = (seq ushr ((7 - b) * 8)).toByte()
                }
                return iv
            }

            val p0 = payload(131, 1024)
            val p1 = payload(132, 1024)
            val info = JSONObject().apply {
                put("count", 2)
                put(
                    "key",
                    JSONObject().apply {
                        put("method", "AES-128")
                        put("b64", b64(keyBytes))
                    }
                )
                put("diag", diag(2, 8.0))
            }
            bridge.start(info.toString(), nonce)

            val msg0 = JSONObject().apply {
                put("op", "seg")
                put("nonce", nonce)
                put("index", 0)
                put("b64", b64(encrypt(p0, seqIv64(seq0))))
                put("seq", seq0)
                put("status", 200)
            }.toString()
            assertEquals("seg", bridge.dispatchMessageOp(msg0))
            bridge.seg(1, b64(encrypt(p1, seqIv64(seq1))), seq1, 200, nonce)
            bridge.done(2, nonce)

            assertNull("超过 Int.MAX_VALUE 的 Long seq 不应截断报错：${bridge.error}", bridge.error)
            assertTrue("大序号 AES-128 解密结果应与明文完全一致", (p0 + p1).contentEquals(out.readBytes()))
        } finally {
            out.delete()
        }
    }

    @Test
    fun bridge_cacheModeSparseGapExistingIndicesOnlyWritesMissingSegs() {
        val out = tmpFile()
        val cacheDir = tmpDir()
        try {
            val s0 = payload(140, 512)
            val s1 = payload(141, 512)
            val s2 = payload(142, 512)
            val s3 = payload(143, 512)
            val s4 = payload(144, 512)
            val s5 = payload(145, 512)
            File(cacheDir, "000000.seg").writeBytes(s0)
            File(cacheDir, "000001.seg").writeBytes(s1)
            File(cacheDir, "000004.seg").writeBytes(s4)

            val bridge = PagePuller.Bridge(
                out = out,
                onLog = {},
                onProgress = { _, _ -> },
                cacheDir = cacheDir,
                existingIndices = setOf(0, 1, 4),
                existingBytes = (s0.size + s1.size + s4.size).toLong()
            )
            bridge.start(JSONObject().apply {
                put("count", 6)
                put("resumeMode", true)
                put("diag", diag(6, 24.0))
            }.toString(), "")

            bridge.seg(2, b64(s2), 2L, 200, "")
            bridge.seg(3, b64(s3), 3L, 200, "")
            bridge.seg(5, b64(s5), 5L, 200, "")
            bridge.done(6, "")

            assertNull("中间跳号补拉不应报错：${bridge.error}", bridge.error)
            assertFalse("不应触发 cacheReset", bridge.cacheResetTriggered)
            assertEquals("总完成片数应为 6", 6, bridge.doneCount)
            assertEquals("本次新落盘片数应为 3", 3, bridge.segs)
            assertTrue(s2.contentEquals(File(cacheDir, "000002.seg").readBytes()))
            assertTrue(s3.contentEquals(File(cacheDir, "000003.seg").readBytes()))
            assertTrue(s5.contentEquals(File(cacheDir, "000005.seg").readBytes()))
        } finally {
            out.delete()
            cacheDir.deleteRecursively()
        }
    }
}
