package com.vidsave.app

import com.vidsave.app.util.TelegramChannel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Telegram 公开频道列表。
 *
 * t.me/s/<频道> 的 HTML 里每条消息带 `data-post="频道/号"`，往前翻页用 `?before=<本页最小号>`。
 * 这里用 MockWebServer 真跑一遍「两页 → 去重 → 停止」和「HTTP 500 安全退出」。
 */
class TelegramChannelTest {

    private lateinit var server: MockWebServer

    /** 一个最小的「一页」HTML：两条消息，一条带视频 */
    private fun pageHtml(channel: String, ids: List<Int>) = buildString {
        append("<html><body>")
        for (id in ids) {
            append("""<div class="tgme_widget_message" data-post="$channel/$id">""")
            if (id % 2 == 0) {
                append("""<video class="tgme_widget_message_video" src="https://cdn/$id.mp4"></video>""")
            } else {
                append("""<div class="tgme_widget_message_text">纯文字 $id</div>""")
            }
            append("</div>")
        }
        append("</body></html>")
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    // ---------------------------------------------------------------- channelOf

    @Test
    fun channelOf_acceptsChannelForms() {
        assertEquals("durov", TelegramChannel.channelOf("https://t.me/durov"))
        assertEquals("durov", TelegramChannel.channelOf("https://t.me/s/durov"))
        assertEquals("durov", TelegramChannel.channelOf("@durov"))
        assertEquals("durov", TelegramChannel.channelOf("t.me/durov"))
        assertEquals("my_channel_01", TelegramChannel.channelOf("https://telegram.me/my_channel_01"))
    }

    @Test
    fun channelOf_rejectsNonChannelLinks() {
        assertNull(TelegramChannel.channelOf(""))
        assertNull(TelegramChannel.channelOf("https://t.me/durov/123"))      // 单条帖子
        assertNull(TelegramChannel.channelOf("https://t.me/joinchat/abcdef")) // 私密邀请
        assertNull(TelegramChannel.channelOf("https://t.me/s"))               // 功能路径
        assertNull(TelegramChannel.channelOf("https://t.me/ab"))              // 太短
        assertNull(TelegramChannel.channelOf("https://example.com/durov"))    // 不是 t.me
        assertNull(TelegramChannel.channelOf("https://t.me/login"))
        assertNull(TelegramChannel.channelOf("随便一句没有链接的话"))
    }

    // ---------------------------------------------------------------- collect

    @Test
    fun collect_walksTwoPagesAndStops() = runBlocking {
        val channel = "testchan"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                return when {
                    // 第二页：?before=100
                    path == "/s/$channel?before=100" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(pageHtml(channel, listOf(98, 99, 100)))
                    path == "/s/$channel" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(pageHtml(channel, listOf(100, 101, 102)))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val logs = mutableListOf<String>()
        val posts = TelegramChannel.collect(
            channel = channel,
            maxPosts = 100,
            maxPages = 5,
            baseUrl = server.url("/").toString().trimEnd('/')
        ) { logs += it }

        // 两页一共 5 个不同的号（100 重复）
        assertEquals(5, posts.size)
        assertEquals(listOf(102L, 101L, 100L, 99L, 98L), posts.map { it.id })
        // 偶数号带视频：102 / 100 / 98
        assertEquals(3, posts.count { it.hasVideo })
        assertTrue(posts.first { it.id == 102L }.hasVideo)
        assertTrue(!posts.first { it.id == 101L }.hasVideo)

        // 第二次请求必须带 ?before=<本页最小号>
        val first = server.takeRequest()
        val second = server.takeRequest()
        assertEquals("/s/$channel", first.path)
        assertTrue(
            "第二页应带 before=100，实际是 ${second.path}",
            second.path!!.contains("before=100")
        )

        // 去重停止：第 2 页只有 2 条新的，但仍会继续请求第 3 页（因为新增>0）；
        // 这里只断言日志说了两页
        assertTrue(logs.any { it.contains("第 1 页") })
        assertTrue(logs.any { it.contains("第 2 页") })
    }

    @Test
    fun collect_stopsWhenPageRepeatsEverything() = runBlocking {
        val channel = "dupchan"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(pageHtml(channel, listOf(10, 11, 12)))
        }

        val logs = mutableListOf<String>()
        val posts = TelegramChannel.collect(
            channel = channel,
            maxPosts = 100,
            maxPages = 10,
            baseUrl = server.url("/").toString().trimEnd('/')
        ) { logs += it }

        assertEquals(3, posts.size)
        // 第 2 页一条新的都没有 → 立刻停，只请求了 2 次
        assertEquals(2, server.requestCount)
        assertTrue(logs.any { it.contains("没有新帖子") })
    }

    @Test
    fun collect_survivesHttp500() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val logs = mutableListOf<String>()
        val posts = TelegramChannel.collect(
            channel = "broken",
            baseUrl = server.url("/").toString().trimEnd('/')
        ) { logs += it }

        assertTrue("HTTP 500 时应安全返回空列表，不抛异常", posts.isEmpty())
        assertTrue(logs.any { it.contains("拉不下来") })
    }

    @Test
    fun collect_survivesUnreachableHost() = runBlocking {
        val port = server.port
        server.shutdown() // 端口直接关掉，模拟断网

        val posts = TelegramChannel.collect(
            channel = "gone",
            baseUrl = "http://127.0.0.1:$port"
        ) { }
        assertTrue(posts.isEmpty())
    }

    @Test
    fun collect_ignoresPostsOfOtherChannels() = runBlocking {
        val html = pageHtml("someone_else", listOf(1, 2)) +
            """<div data-post="mine/5"><video class="tgme_widget_message_video"/></div>"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(html))

        val posts = TelegramChannel.collect(
            channel = "mine",
            baseUrl = server.url("/").toString().trimEnd('/')
        ) { }

        assertEquals(1, posts.size)
        assertEquals(5L, posts[0].id)
        assertTrue(posts[0].hasVideo)
    }
}
