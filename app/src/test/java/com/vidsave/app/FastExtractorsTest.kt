package com.vidsave.app

import com.vidsave.app.util.FastExtractors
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

class FastExtractorsTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test
    fun parseTelegramPost_matchesPublicPostsOnly() {
        assertEquals("durov" to 123L, FastExtractors.parseTelegramPost("https://t.me/durov/123"))
        assertEquals("durov" to 456L, FastExtractors.parseTelegramPost("https://t.me/s/durov/456"))
        assertNull(FastExtractors.parseTelegramPost("https://t.me/durov"))
        assertNull(FastExtractors.parseTelegramPost("https://t.me/c/12345/67"))
        assertNull(FastExtractors.parseTelegramPost("https://x.com/user/status/123"))
    }

    @Test
    fun parseXStatusId_extractsStatusId() {
        assertEquals("1890123456789012345", FastExtractors.parseXStatusId("https://x.com/elonmusk/status/1890123456789012345?s=20"))
        assertEquals("1890123456789012345", FastExtractors.parseXStatusId("https://twitter.com/i/web/status/1890123456789012345"))
        assertNull(FastExtractors.parseXStatusId("https://x.com/home"))
        assertNull(FastExtractors.parseXStatusId("https://t.me/durov/123"))
    }

    @Test
    fun isDirectSingleMedia_checksExtensions() {
        assertTrue(FastExtractors.isDirectSingleMedia("https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/abc.mp4?tag=12"))
        assertFalse(FastExtractors.isDirectSingleMedia("https://cdn.example.com/hls/index.m3u8"))
    }

    @Test
    fun extractTelegramPost_parsesEmbedHtml() {
        val html = """
            <html><body>
            <div class="tgme_widget_message_text">Hello <b>World</b> &amp; TG</div>
            <video class="tgme_widget_message_video" src="https://cdn4.telesco.pe/file/demo.mp4?a=1&amp;b=2"></video>
            </body></html>
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(html))

        val base = server.url("/").toString().trimEnd('/')
        val res = FastExtractors.extractTelegramPost("https://t.me/demochan/99", base)
        assertNotNull(res)
        assertEquals("https://cdn4.telesco.pe/file/demo.mp4?a=1&b=2", res!!.mediaUrl)
        assertTrue(res.title.contains("demochan_99"))
    }

    @Test
    fun extractXPost_picksHighestBitrateMp4() {
        val json = """
            {
              "text": "Cool clip https://t.co/xyz123",
              "user": { "screen_name": "tester" },
              "mediaDetails": [
                {
                  "type": "video",
                  "video_info": {
                    "variants": [
                      { "content_type": "application/x-mpegURL", "url": "https://video.twimg.com/a.m3u8" },
                      { "bitrate": 432000, "content_type": "video/mp4", "url": "https://video.twimg.com/low.mp4" },
                      { "bitrate": 2176000, "content_type": "video/mp4", "url": "https://video.twimg.com/high.mp4" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(json))

        val base = server.url("/").toString().trimEnd('/')
        val res = FastExtractors.extractXPost("https://x.com/tester/status/1890123456789012345", base)
        assertNotNull(res)
        assertEquals("https://video.twimg.com/high.mp4", res!!.mediaUrl)
        assertEquals("tester_Cool clip", res.title)
    }

    @Test
    fun extractXPost_returnsNullOnMultiVideoTweet() {
        val json = """
            {
              "text": "two videos",
              "mediaDetails": [
                { "video_info": { "variants": [{ "bitrate": 1000, "content_type": "video/mp4", "url": "https://video.twimg.com/1.mp4" }] } },
                { "video_info": { "variants": [{ "bitrate": 1000, "content_type": "video/mp4", "url": "https://video.twimg.com/2.mp4" }] } }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(json))

        val base = server.url("/").toString().trimEnd('/')
        assertNull(FastExtractors.extractXPost("https://x.com/tester/status/1890123456789012345", base))
    }
}
