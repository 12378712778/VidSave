package com.vidsave.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.PageSniffer
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 页面源码嗅探（不依赖 WebView）。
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

        val snap = PageSniffer.fetch(context, server.url("/v/abc").toString())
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

        val snap = PageSniffer.fetch(context, server.url("/v/abc").toString())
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

        val snap = PageSniffer.fetch(context, server.url("/v/abc").toString())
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

        val snap = PageSniffer.fetch(context, server.url("/status/123").toString())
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

        val snap = PageSniffer.fetch(context, server.url("/v/abc").toString())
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

        val snap = PageSniffer.fetch(context, server.url("/v/abc").toString())
        assertNull("页面自身地址不该被当成视频：${snap.hit?.url}", snap.hit)
        assertTrue(snap.note.contains("媒体候选 0") || snap.note.contains("http "))
    }

    @Test
    fun fetch_reportsTinyPage() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>x</html>"))
        val snap = PageSniffer.fetch(context, server.url("/v/abc").toString())
        assertNull(snap.hit)
        assertTrue(snap.note.contains("页面只有"))
    }

    @Test
    fun fetch_returnsNullOnHttpError() {
        server.enqueue(MockResponse().setResponseCode(503))
        val snap = PageSniffer.fetch(context, server.url("/v/abc").toString())
        assertNull(snap.hit)
        assertTrue(snap.note.contains("页面只有") || snap.note.contains("抓页面失败"))
    }

    @Test
    fun fetch_returnsNullWhenNoMediaAtAll() {
        serve(pad("<html><body><p>这里什么都没有，只有文字。</p></body></html>"))
        val snap = PageSniffer.fetch(context, server.url("/v/abc").toString())
        assertNull(snap.hit)
        assertTrue(snap.note.contains("媒体候选 0"))
    }
}
