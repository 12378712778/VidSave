package com.vidsave.app

import com.vidsave.app.util.LinkParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 链接识别：把用户粘进来的一整段话（分享文案、中文标点、协议相对地址、裸域名）
 * 收敛成「能直接丢给下载器的 URL」，并判断该走哪条通道。
 */
class LinkParserTest {

    // ---------------------------------------------------------------- firstUrl

    @Test
    fun firstUrl_picksLinkOutOfShareText() {
        val text = "快来看这个 https://x.com/someone/status/1234567890?s=20 笑死我了"
        assertEquals("https://x.com/someone/status/1234567890?s=20", LinkParser.firstUrl(text))
    }

    @Test
    fun firstUrl_stripsChinesePunctuation() {
        assertEquals(
            "https://video.example.com/v/abcdefgh12",
            LinkParser.firstUrl("链接在这里：https://video.example.com/v/abcdefgh12。赶紧的")
        )
        assertEquals(
            "https://video.example.com/v/abcdefgh12",
            LinkParser.firstUrl("（https://video.example.com/v/abcdefgh12）")
        )
        assertEquals(
            "https://video.example.com/v/abcdefgh12",
            LinkParser.firstUrl("【https://video.example.com/v/abcdefgh12】")
        )
    }

    @Test
    fun firstUrl_acceptsProtocolRelative() {
        assertEquals(
            "https://cdn.example.com/a.mp4",
            LinkParser.firstUrl("//cdn.example.com/a.mp4")
        )
    }

    @Test
    fun firstUrl_acceptsBareDomain() {
        assertEquals(
            "https://example.com/v/abcdefgh12",
            LinkParser.firstUrl("example.com/v/abcdefgh12")
        )
    }

    @Test
    fun firstUrl_rejectsGarbage() {
        assertNull(LinkParser.firstUrl(null))
        assertNull(LinkParser.firstUrl("   "))
        assertNull(LinkParser.firstUrl("就是一段没有任何链接的话"))
        assertNull(LinkParser.firstUrl("a b c d"))
    }

    // ---------------------------------------------------------------- normalize

    @Test
    fun normalize_addsSchemeOnlyWhenMissing() {
        assertEquals("https://a.com/x", LinkParser.normalize("https://a.com/x"))
        assertEquals("http://a.com/x", LinkParser.normalize("http://a.com/x"))
        assertEquals("https://a.com/x", LinkParser.normalize("//a.com/x"))
        assertEquals("https://a.com/x", LinkParser.normalize("a.com/x"))
        assertEquals("随便吧", LinkParser.normalize("随便吧"))
    }

    // ---------------------------------------------------------------- kindOf

    @Test
    fun kindOf_routesByHost() {
        assertEquals(LinkParser.Kind.X, LinkParser.kindOf("https://x.com/a/status/1"))
        assertEquals(LinkParser.Kind.X, LinkParser.kindOf("https://api.x.com/2/graphql"))
        assertEquals(LinkParser.Kind.X, LinkParser.kindOf("https://twitter.com/a/status/1"))
        assertEquals(LinkParser.Kind.X, LinkParser.kindOf("https://t.co/abc"))
        assertEquals(LinkParser.Kind.TELEGRAM, LinkParser.kindOf("https://t.me/durov"))
        assertEquals(LinkParser.Kind.TELEGRAM, LinkParser.kindOf("https://telegram.me/durov"))
        assertEquals(LinkParser.Kind.STREAM, LinkParser.kindOf("https://cdn.a.com/v/x.mp4"))
        assertEquals(LinkParser.Kind.STREAM, LinkParser.kindOf("https://cdn.a.com/v/x.M3U8?token=1"))
        assertEquals(LinkParser.Kind.WEB, LinkParser.kindOf("https://video.example.com/v/abcdefgh12"))
        // 不能把「看起来像」的域名认成 X
        assertEquals(LinkParser.Kind.WEB, LinkParser.kindOf("https://notx.com/a"))
        assertEquals(LinkParser.Kind.WEB, LinkParser.kindOf("https://x.com.evil.cn/a"))
    }

    @Test
    fun label_isHumanReadable() {
        assertEquals("X / Twitter", LinkParser.label(LinkParser.Kind.X))
        assertEquals("Telegram", LinkParser.label(LinkParser.Kind.TELEGRAM))
        assertEquals("直链 / 流媒体", LinkParser.label(LinkParser.Kind.STREAM))
        assertEquals("通用网页", LinkParser.label(LinkParser.Kind.WEB))
    }

    // ---------------------------------------------------------------- 直链 / 嗅探优先级

    @Test
    fun isDirectMedia_matchesKnownContainers() {
        assertTrue(LinkParser.isDirectMedia("https://a.com/x.mp4"))
        assertTrue(LinkParser.isDirectMedia("https://a.com/x.m3u8"))
        assertTrue(LinkParser.isDirectMedia("https://a.com/x.mpd"))
        assertTrue(LinkParser.isDirectMedia("https://a.com/x.mkv?sign=abc"))
        assertTrue(!LinkParser.isDirectMedia("https://a.com/watch?v=1"))
    }

    @Test
    fun sniffPriority_ordersByContainerUsefulness() {
        assertEquals(100, LinkParser.sniffPriority("https://a.com/x.mp4"))
        assertEquals(90, LinkParser.sniffPriority("https://a.com/x.m3u8"))
        assertEquals(80, LinkParser.sniffPriority("https://a.com/x.mpd"))
        assertEquals(70, LinkParser.sniffPriority("https://a.com/x.webm"))
        assertEquals(70, LinkParser.sniffPriority("https://a.com/x.mov"))
        assertEquals(10, LinkParser.sniffPriority("https://a.com/seg-1.ts"))
        assertEquals(10, LinkParser.sniffPriority("https://a.com/seg-1.m4s"))
        assertEquals(0, LinkParser.sniffPriority("https://a.com/page"))
        // query string 不影响判断
        assertEquals(100, LinkParser.sniffPriority("https://a.com/x.mp4?token=zzz"))
    }

    @Test
    fun twitterVideoHost_isRecognized() {
        assertTrue(LinkParser.isTwitterVideoHost("https://video.twimg.com/ext_tw_video/1.mp4"))
        assertTrue(!LinkParser.isTwitterVideoHost("https://pbs.twimg.com/media/1.jpg"))
    }
}
