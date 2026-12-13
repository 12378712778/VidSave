package com.vidsave.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.PageSniffer
import com.vidsave.app.util.WebViewExtractor
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 页面源码嗅探（不依赖 WebView）与 WebViewExtractor 候选合并/导航安全校验。
 *
 * 这里守两条老坑：
 *  1. JSON 里的 `\/` 和 `\u002F` 必须先还原，否则一条都匹配不到；
 *  2. 配置里的 `"url"` 可能是页面自身的 canonical 地址，不过滤就会把整页 HTML
 *     当一个 77KB 的「视频」下下来。
 */
@RunWith(RobolectricTestRunner::class)
class PageSnifferTest {

    private lateinit var server: MockWebServer
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun serve(html: String) {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setBody(html)
        )
    }

    /** 页面主体凑够 200 字节，避免被判成「页面太小」 */
    private fun pad(body: String): String =
        body + "\n<!-- " + "x".repeat(300) + " -->"

    @Test
    fun fetch_unescapesJsonSlashes() {
        serve(
            pad(
                """
                <html><head><title>片子</title></head><body>
                <script>window.__DATA__ = {"playUrl":"https:\/\/cdn.example.com\/hls\/v1\/index.m3u8"};</script>
                </body></html>
                """.trimIndent()
            )
        )

        val snap = runBlocking { PageSniffer.fetchCancellable(context, server.url("/v/abc").toString()) }
        val hit = requireNotNull(snap.hit) { "应该嗅到地址：${snap.note}" }
        assertEquals("https://cdn.example.com/hls/v1/index.m3u8", hit.url)
        assertEquals("片子", hit.title)
        assertEquals(server.url("/v/abc").toString(), hit.referer)
    }

    @Test
    fun fetch_unescapesUnicodeSlash() {
        serve(
            pad(
                """
                <html><body>
                <script>var cfg = {"video_url":"https:\u002F\u002Fcdn.example.com\u002Fv\u002Fmovie.mp4"};</script>
                </body></html>
                """.trimIndent()
            )
        )

        val snap = runBlocking { PageSniffer.fetchCancellable(context, server.url("/v/abc").toString()) }
        assertNotNull("\\u002F 也必须还原：${snap.note}", snap.hit)
        assertEquals("https://cdn.example.com/v/movie.mp4", snap.hit!!.url)
    }

    @Test
    fun fetch_prefersM3u8OverMp4() {
        serve(
            pad(
                """
                <html><body>
                <script>
                  var a = {"url":"https://cdn.example.com/v/clip.mp4"};
                  var b = {"hls":"https://cdn.example.com/v/master.m3u8"};
                </script>
                </body></html>
                """.trimIndent()
            )
        )

        val snap = runBlocking { PageSniffer.fetchCancellable(context, server.url("/v/abc").toString()) }
        assertNotNull(snap.hit)
        assertEquals("https://cdn.example.com/v/master.m3u8", snap.hit!!.url)
    }

    @Test
    fun fetch_prefersHighestMp4OverM3u8OnTwimg() {
        serve(
            pad(
                """
                <html><body>
                <script>
                  var hls = {"url":"https://video.twimg.com/amplify_video/123/pl/abc.m3u8?tag=14"};
                  var low = {"url":"https://video.twimg.com/amplify_video/123/vid/avc1/640x360/low.mp4?tag=14"};
                  var hd  = {"url":"https://video.twimg.com/amplify_video/123/vid/avc1/1280x720/hd.mp4?tag=14"};
                </script>
                </body></html>
                """.trimIndent()
            )
        )

        val snap = runBlocking { PageSniffer.fetchCancellable(context, server.url("/status/123").toString()) }
        assertNotNull(snap.hit)
        assertEquals(
            "https://video.twimg.com/amplify_video/123/vid/avc1/1280x720/hd.mp4?tag=14",
            snap.hit!!.url
        )
    }

    @Test
    fun fetch_dropsPosterCoverPreview() {
        serve(
            pad(
                """
                <html><body>
                <script>
                  var cover = {"url":"https://cdn.example.com/cover/main.mp4"};
                  var real  = {"url":"https://cdn.example.com/main.mp4"};
                </script>
                </body></html>
                """.trimIndent()
            )
        )

        val snap = runBlocking { PageSniffer.fetchCancellable(context, server.url("/v/abc").toString()) }
        assertNotNull(snap.hit)
        assertEquals("https://cdn.example.com/main.mp4", snap.hit!!.url)
    }

    @Test
    fun fetch_rejectsCanonicalPageUrlAsFakeVideo() {
        // 配置里的 "url" 是页面自己 → 不能当成视频，否则会把整页 HTML 下成 77KB 的假 mp4
        val padded = pad(
            """
            <html><head><link rel="canonical" href="https://example.com/watch/abcdef"></head>
            <body><script>var meta = {"url":"https://example.com/watch/abcdef"};</script></body></html>
            """.trimIndent()
        )
        serve(padded)

        val snap = runBlocking { PageSniffer.fetchCancellable(context, server.url("/v/abc").toString()) }
        assertNull("页面自身地址不该被当成视频：${snap.hit?.url}", snap.hit)
        assertTrue(snap.note.contains("媒体候选 0") || snap.note.contains("http "))
    }

    @Test
    fun fetch_reportsTinyPage() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>x</html>"))
        val snap = runBlocking { PageSniffer.fetchCancellable(context, server.url("/v/abc").toString()) }
        assertNull(snap.hit)
        assertTrue(snap.note.contains("页面只有"))
    }

    @Test
    fun fetch_returnsNullOnHttpError() {
        server.enqueue(MockResponse().setResponseCode(503))
        val snap = runBlocking { PageSniffer.fetchCancellable(context, server.url("/v/abc").toString()) }
        assertNull(snap.hit)
        assertTrue(snap.note.contains("页面只有") || snap.note.contains("抓页面失败"))
    }

    @Test
    fun fetch_returnsNullWhenNoMediaAtAll() {
        serve(pad("<html><body><p>这里什么都没有，只有文字。</p></body></html>"))
        val snap = runBlocking { PageSniffer.fetchCancellable(context, server.url("/v/abc").toString()) }
        assertNull(snap.hit)
        assertTrue(snap.note.contains("媒体候选 0"))
    }

    // ---------------------------------------------------------------- SSRF 拦截与 WebViewExtractor 候选合并（4.5.3 / 4.5.5）

    @Test
    fun pageSnifferAndWebViewExtractor_blockPrivateLoopbackAndIpv6MappedTargets() {
        val pageUrl = "https://media.example.org/cn/v/fc2-ppv-4413473"
        val badTargets = listOf(
            "http://127.0.0.1:8080/player",
            "http://192.168.1.1/embed/video",
            "http://[::ffff:7f00:1]/player",
            "https://[::ffff:7f00:1]/embed",
            "http://10.0.0.1/player"
        )
        for (target in badTargets) {
            assertFalse(
                "PageSniffer 必须拦截内网单跳: $target",
                PageSniffer.isAllowedSingleHopTarget(target, pageUrl, checkDns = false)
            )
            assertTrue(
                "WebViewExtractor 必须拦截内网导航: $target",
                WebViewExtractor.shouldBlockNavigation(
                    targetUrl = target,
                    pageHost = "media.example.org",
                    isForMainFrame = true,
                    isRedirect = false
                )
            )
            assertTrue(
                "WebViewExtractor 即使是 redirect 也必须拦截内网导航: $target",
                WebViewExtractor.shouldBlockNavigation(
                    targetUrl = target,
                    pageHost = "media.example.org",
                    isForMainFrame = true,
                    isRedirect = true
                )
            )
        }

        // HTTPS 页面禁止降级跟进 HTTP 单跳
        assertFalse(
            PageSniffer.isAllowedSingleHopTarget(
                "http://player.example.com/embed/1",
                pageUrl,
                checkDns = false
            )
        )

        // 合法公网跨 TLD 镜像主帧重定向放行（media.example.org -> media.example.net）
        assertFalse(
            WebViewExtractor.shouldBlockNavigation(
                targetUrl = "https://media.example.net/cn/v/fc2-ppv-4413473",
                pageHost = "media.example.org",
                isForMainFrame = true,
                isRedirect = true
            )
        )

        // 二级公共后缀隔离：不同子域下的 pages.dev 不应误判同站
        assertFalse(WebViewExtractor.isSameSiteHost("a.pages.dev", "b.pages.dev"))
        assertTrue(WebViewExtractor.isSameSiteHost("www.example.co.uk", "m.example.co.uk"))
    }

    @Test
    fun webViewExtractor_mergeCandidate_preservesCapturedRefererAndCookieOnHighScoreOverride() {
        val m3u8Url = "https://cdn.player.example/hls/master.m3u8?token=abc"
        val iframeRef = "https://embed.player.example/e/xyz"
        val mediaCookie = "cf_clearance=ok123"

        // 1. shouldInterceptRequest 先以 94 分捕获真实跨域 iframe Referer 与 Cookie
        val (afterIntercept, upgraded1) = WebViewExtractor.mergeCandidate(
            current = WebViewExtractor.CandidateState(),
            url = m3u8Url,
            score = 94,
            reqReferer = iframeRef,
            reqCookie = mediaCookie
        )
        assertTrue(upgraded1)
        assertEquals(iframeRef, afterIntercept.referer)
        assertEquals(mediaCookie, afterIntercept.cookie)

        // 2. SCAN_JS 对同一 URL 以 force = 120 上报（无 Referer / 无 Cookie）不得清空已捕获值
        val (afterScan, upgraded2) = WebViewExtractor.mergeCandidate(
            current = afterIntercept,
            url = m3u8Url,
            score = 120,
            reqReferer = null,
            reqCookie = null
        )
        assertTrue(upgraded2)
        assertEquals(120, afterScan.score)
        assertEquals(iframeRef, afterScan.referer)
        assertEquals(mediaCookie, afterScan.cookie)

        // 3. 同 host 新 URL 高分上报（无 Referer）保留已有 Referer，不混用旧 Cookie
        val subPlaylist = "https://cdn.player.example/hls/1080p.m3u8?token=abc"
        val (afterSameHost, upgraded3) = WebViewExtractor.mergeCandidate(
            current = afterScan,
            url = subPlaylist,
            score = 125,
            reqReferer = null,
            reqCookie = null
        )
        assertTrue(upgraded3)
        assertEquals(iframeRef, afterSameHost.referer)
        assertNull(afterSameHost.cookie)
    }

    @Test
    fun webViewExtractor_mediaScore_rejectsWebManifestAndScoresM3u8High() {
        assertEquals(
            0,
            WebViewExtractor.mediaScore("https://example.com/manifest.json", hlsOnly = false)
        )
        assertEquals(
            0,
            WebViewExtractor.mediaScore("https://example.com/app.webmanifest", hlsOnly = false)
        )
        assertEquals(
            0,
            WebViewExtractor.mediaScore("https://example.com/manifest.json?v=1", hlsOnly = true)
        )
        assertTrue(
            "真正的 .m3u8 仍应返回高分",
            WebViewExtractor.mediaScore("https://cdn.example.com/hls/master.m3u8", hlsOnly = false) >= 90
        )
        assertTrue(
            "hlsOnly 模式下真正的 .m3u8 仍应返回高分",
            WebViewExtractor.mediaScore("https://cdn.example.com/hls/master.m3u8?token=abc", hlsOnly = true) >= 90
        )
    }

    @Test
    fun webViewExtractor_isStaticNonMedia_exemptsStreamPaths() {
        assertFalse(
            "带 /stream/ 路径的伪图后缀播放列表不得被静态后缀过滤误杀",
            WebViewExtractor.isStaticNonMedia("https://cdn.example.com/stream/playlist.png")
        )
        assertTrue(
            "普通静态图片路径仍应被过滤",
            WebViewExtractor.isStaticNonMedia("https://cdn.example.com/static/poster.png")
        )
    }

    @Test
    fun webViewExtractor_hookAndProbeJs_handleBomPrefixedExtm3u() {
        val hookField = WebViewExtractor::class.java.getDeclaredField("HOOK_JS").apply { isAccessible = true }
        val hookJs = hookField.get(WebViewExtractor) as String
        val probeMethod = WebViewExtractor::class.java.getDeclaredMethod("probeJs", List::class.java)
            .apply { isAccessible = true }
        val probeJs = probeMethod.invoke(WebViewExtractor, listOf("https://cdn.example.com/live/m")) as String

        val expected = "t.replace(/^[\\uFEFF\\s]+/, '').indexOf('#EXTM3U') === 0"
        assertTrue("HOOK_JS 应兼容 BOM 与前导空白 m3u8", hookJs.contains(expected))
        assertTrue("probeJs 应兼容 BOM 与前导空白 m3u8", probeJs.contains(expected))
    }

    @Test
    fun webViewExtractor_shouldBlockNavigation_blocksHttpsToHttpDowngradeEvenOnRedirect() {
        assertTrue(
            "HTTPS 页面即使主帧 redirect 也必须拦截降级到 HTTP",
            WebViewExtractor.shouldBlockNavigation(
                targetUrl = "http://media.example.net/cn/v/fc2-ppv-4413473",
                pageHost = "media.example.org",
                isForMainFrame = true,
                isRedirect = true,
                pageScheme = "https"
            )
        )
        assertFalse(
            "HTTPS 页面重定向到同协议 HTTPS 公网镜像应放行",
            WebViewExtractor.shouldBlockNavigation(
                targetUrl = "https://media.example.net/cn/v/fc2-ppv-4413473",
                pageHost = "media.example.org",
                isForMainFrame = true,
                isRedirect = true,
                pageScheme = "https"
            )
        )
    }
}
