package com.vidsave.app

import com.vidsave.app.util.FastExtractors
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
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
        val res = runBlocking { FastExtractors.extractTelegramPostCancellable("https://t.me/demochan/99", base) }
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
        val res = runBlocking { FastExtractors.extractXPostCancellable("https://x.com/tester/status/1890123456789012345", base) }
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
        assertNull(runBlocking { FastExtractors.extractXPostCancellable("https://x.com/tester/status/1890123456789012345", base) })
    }

    @Test
    fun tweetResultUrl_containsQueryIdAndEncodedVariables() {
        val url = FastExtractors.tweetResultUrl("https://x.com/i/api/graphql", "QID_42", "1890123456789012345")
        assertTrue(url.contains("/QID_42/TweetResultByRestId"))
        assertTrue(url.contains("tweetId%22%3A%221890123456789012345"))
        assertTrue(url.contains("features="))
        assertTrue(url.contains("fieldToggles="))
    }

    @Test
    fun extractXPostAll_fallsBackToGraphqlWhenSyndicationMisses() {
        val graphql = """
            {
              "data": {
                "tweetResult": {
                  "result": {
                    "__typename": "TweetWithVisibilityResults",
                    "tweet": {
                      "legacy": {
                        "full_text": "Visibility restricted clip",
                        "extended_entities": {
                          "media": [{
                            "video_info": {
                              "variants": [
                                { "bitrate": 100, "content_type": "video/mp4", "url": "https://video.twimg.com/low.mp4" },
                                { "bitrate": 900, "content_type": "video/mp4", "url": "https://video.twimg.com/high.mp4" }
                              ]
                            }
                          }]
                        }
                      },
                      "core": {
                        "user_results": { "result": { "legacy": { "screen_name": "authuser" } } }
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return if (path.contains("/tweet-result")) {
                    MockResponse().setResponseCode(200).setBody("""{"data":{}}""")
                } else if (path.contains("/TweetResultByRestId")) {
                    MockResponse().setResponseCode(200).setBody(graphql)
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }

        val root = server.url("/").toString().trimEnd('/')
        val auth = com.vidsave.app.util.CookieStore.XAuth(
            authToken = "token",
            ct0 = "csrf",
            cookieHeader = "auth_token=token; ct0=csrf"
        )
        val res = runBlocking {
            FastExtractors.extractXPostAllCancellable(
                rawUrl = "https://x.com/authuser/status/1890123456789012345",
                baseUrlOverride = root,
                xAuth = auth,
                graphqlQueryId = "QID_42",
                graphqlBaseUrlOverride = root
            )
        }

        assertEquals(1, res.size)
        assertEquals("https://video.twimg.com/high.mp4", res[0].mediaUrl)
        assertEquals("authuser_Visibility restricted clip", res[0].title)
    }

    @Test
    fun extractXPostAll_graphql400FallsBackQuietly() {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("/tweet-result") ->
                        MockResponse().setResponseCode(200).setBody("""{"data":{}}""")
                    path.contains("/TweetResultByRestId") -> MockResponse().setResponseCode(400)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val root = server.url("/").toString().trimEnd('/')
        val auth = com.vidsave.app.util.CookieStore.XAuth("t", "c", "auth_token=t; ct0=c")
        val res = runBlocking {
            FastExtractors.extractXPostAllCancellable(
                rawUrl = "https://x.com/authuser/status/1890123456789012345",
                baseUrlOverride = root,
                xAuth = auth,
                graphqlQueryId = "OLD_QID",
                graphqlBaseUrlOverride = root
            )
        }
        assertTrue("400 不应抛异常，应静默回落", res.isEmpty())
    }

    @Test
    fun stripQuotedStatus_removesSyndicationV1AndGraphqlQuotedNodes() {
        val root = JSONObject(
            """
            {
              "text": "main tweet",
              "quoted_tweet": { "id": "1", "video": { "url": "https://video.twimg.com/qt.mp4" } },
              "quoted_status": { "id": "2", "extended_entities": { "media": [] } },
              "nested": [
                { "quoted_status_result": { "result": { "legacy": {} } }, "keep": true }
              ]
            }
            """.trimIndent()
        )
        FastExtractors.stripQuotedStatus(root)
        assertFalse(root.has("quoted_tweet"))
        assertFalse(root.has("quoted_status"))
        val nestedObj = root.getJSONArray("nested").getJSONObject(0)
        assertFalse(nestedObj.has("quoted_status_result"))
        assertTrue(nestedObj.getBoolean("keep"))
        assertEquals("main tweet", root.getString("text"))
    }

    @Test
    fun parseXResponseAll_keepsMainVideoAndStripsQuotedTweetAndQuotedStatus() {
        val syndicationJson = """
            {
              "text": "Main syndication clip",
              "user": { "screen_name": "mainuser" },
              "mediaDetails": [
                {
                  "video_info": {
                    "variants": [
                      { "bitrate": 1200000, "content_type": "video/mp4", "url": "https://video.twimg.com/main_syn.mp4" }
                    ]
                  }
                }
              ],
              "quoted_tweet": {
                "mediaDetails": [
                  {
                    "video_info": {
                      "variants": [
                        { "bitrate": 9999999, "content_type": "video/mp4", "url": "https://video.twimg.com/quoted_syn.mp4" }
                      ]
                    }
                  }
                ]
              }
            }
        """.trimIndent()
        val synRes = FastExtractors.parseXResponseAll("1001", syndicationJson)
        assertEquals(1, synRes.size)
        assertEquals("https://video.twimg.com/main_syn.mp4", synRes[0].mediaUrl)

        val v1Json = """
            {
              "full_text": "Main v1.1 clip",
              "user": { "screen_name": "v1user" },
              "extended_entities": {
                "media": [
                  {
                    "video_info": {
                      "variants": [
                        { "bitrate": 1500000, "content_type": "video/mp4", "url": "https://video.twimg.com/main_v1.mp4" }
                      ]
                    }
                  }
                ]
              },
              "quoted_status": {
                "extended_entities": {
                  "media": [
                    {
                      "video_info": {
                        "variants": [
                          { "bitrate": 9999999, "content_type": "video/mp4", "url": "https://video.twimg.com/quoted_v1.mp4" }
                        ]
                      }
                    }
                  ]
                }
              }
            }
        """.trimIndent()
        val v1Res = FastExtractors.parseXResponseAll("1002", v1Json)
        assertEquals(1, v1Res.size)
        assertEquals("https://video.twimg.com/main_v1.mp4", v1Res[0].mediaUrl)

        val gqlJson = """
            {
              "data": {
                "tweetResult": {
                  "result": {
                    "legacy": {
                      "full_text": "Main gql clip",
                      "extended_entities": {
                        "media": [{
                          "video_info": {
                            "variants": [
                              { "bitrate": 1800000, "content_type": "video/mp4", "url": "https://video.twimg.com/main_gql.mp4" }
                            ]
                          }
                        }]
                      }
                    },
                    "quoted_status_result": {
                      "result": {
                        "legacy": {
                          "extended_entities": {
                            "media": [{
                              "video_info": {
                                "variants": [
                                  { "bitrate": 9999999, "content_type": "video/mp4", "url": "https://video.twimg.com/quoted_gql.mp4" }
                                ]
                              }
                            }]
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val gqlRes = FastExtractors.parseGraphqlAll("1003", gqlJson)
        assertEquals(1, gqlRes.size)
        assertEquals("https://video.twimg.com/main_gql.mp4", gqlRes[0].mediaUrl)
    }
}
