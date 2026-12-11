package com.vidsave.app

import com.vidsave.app.util.VideoJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * X（Twitter）GraphQL 响应解析。
 *
 * 关键点：结构会随 X 改版，所以不能写死路径；而且要「在 mp4 里挑码率最高的」，
 * m3u8 那种变体必须跳过（yt-dlp 拿到分片列表反而更容易失败）。
 */
class VideoJsonTest {

    private val nested = """
        {
          "data": {
            "threaded_conversation_with_injections_v2": {
              "instructions": [
                {
                  "entries": [
                    {
                      "content": {
                        "itemContent": {
                          "tweet_results": {
                            "result": {
                              "legacy": {
                                "extended_entities": {
                                  "media": [
                                    {
                                      "video_info": {
                                        "variants": [
                                          {
                                            "bitrate": 832000,
                                            "content_type": "video/mp4",
                                            "url": "https://video.twimg.com/ext_tw_video/low_832.mp4?tag=12"
                                          },
                                          {
                                            "bitrate": 2176000,
                                            "content_type": "video/mp4",
                                            "url": "https://video.twimg.com/ext_tw_video/high_2176.mp4?tag=12"
                                          },
                                          {
                                            "content_type": "application/x-mpegURL",
                                            "url": "https://video.twimg.com/ext_tw_video/pl.m3u8?tag=12"
                                          }
                                        ]
                                      }
                                    }
                                  ]
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  ]
                }
              ]
            }
          }
        }
    """.trimIndent()

    @Test
    fun extract_picksHighestBitrateMp4FromNestedJson() {
        val hits = VideoJson.extract(nested)
        assertEquals(1, hits.size)
        assertEquals("https://video.twimg.com/ext_tw_video/high_2176.mp4?tag=12", hits[0].url)
        assertEquals(2176000, hits[0].bitrate)
    }

    @Test
    fun extract_skipsM3u8Variants() {
        val hits = VideoJson.extract(nested)
        assertTrue(hits.none { it.url.contains(".m3u8") })
    }

    @Test
    fun extract_findsMultipleVideos() {
        val two = """
            [
              {"video_info":{"variants":[
                 {"bitrate":1000,"content_type":"video/mp4","url":"https://video.twimg.com/a.mp4"}]}},
              {"video_info":{"variants":[
                 {"bitrate":2000,"content_type":"video/mp4","url":"https://video.twimg.com/b.mp4"}]}}
            ]
        """.trimIndent()
        val hits = VideoJson.extract(two)
        assertEquals(2, hits.size)
        assertEquals(setOf("https://video.twimg.com/a.mp4", "https://video.twimg.com/b.mp4"), hits.map { it.url }.toSet())
    }

    @Test
    fun extract_dedupesSameUrl() {
        val dup = """
            {"a":{"video_info":{"variants":[
                {"bitrate":10,"content_type":"video/mp4","url":"https://video.twimg.com/same.mp4"}]}},
             "b":{"video_info":{"variants":[
                {"bitrate":10,"content_type":"video/mp4","url":"https://video.twimg.com/same.mp4"}]}}}
        """.trimIndent()
        assertEquals(1, VideoJson.extract(dup).size)
    }

    @Test
    fun extract_survivesBrokenJson() {
        assertTrue(VideoJson.extract("").isEmpty())
        assertTrue(VideoJson.extract("   ").isEmpty())
        // 完全不是 JSON，但内容里有 video_info 字样
        assertTrue(VideoJson.extract("garbage ... video_info ... }{ broken").isEmpty())
        // 截断的 JSON
        assertTrue(VideoJson.extract("""{"video_info": {"variants": [""").isEmpty())
        // JSON 合法但没有 video_info
        assertTrue(VideoJson.extract("""{"data":{"x":1}}""").isEmpty())
    }

    @Test
    fun extract_ignoresVariantsWithoutUrl() {
        val noUrl = """
            {"video_info":{"variants":[{"bitrate":5000,"content_type":"video/mp4"}]}}
        """.trimIndent()
        assertTrue(VideoJson.extract(noUrl).isEmpty())
    }

    @Test
    fun extract_handlesBracesInsideStringsAndLargePayload() {
        val noise = "x".repeat(50_000)
        val payload = """
            {
              "padding": "$noise",
              "tweet": {
                "full_text": "hello \"video_info\": { fake } } world",
                "video_info": {
                  "aspect_ratio": [16, 9],
                  "note": "brace } inside string",
                  "variants": [
                    {"bitrate": 432000, "content_type": "video/mp4", "url": "https://video.twimg.com/low.mp4"},
                    {"bitrate": 2176000, "content_type": "video/mp4", "url": "https://video.twimg.com/best.mp4"}
                  ]
                }
              }
            }
        """.trimIndent()
        val hits = VideoJson.extract(payload)
        assertEquals(1, hits.size)
        assertEquals("https://video.twimg.com/best.mp4", hits[0].url)
        assertEquals(2176000, hits[0].bitrate)
    }
}
