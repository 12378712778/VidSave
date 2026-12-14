package com.vidsave.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.DomainTrustStore
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.LinkParser
import com.vidsave.app.util.LinkParser.VideoConfidence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 四层本地视频链接分类器 + 本地域名正负向自学习测试。
 */
@RunWith(RobolectricTestRunner::class)
class LinkClassifierTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        HistoryStore.clear(context)
        DomainTrustStore.clear(context)
    }

    @Test
    fun l1_negativeVeto_blocksNonVideoSitesAndStaticFiles() {
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://item.taobao.com/item.htm?id=123"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://mp.weixin.qq.com/s/abcdef"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://github.com/user/repo/blob/main/README.md"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://example.com/photo.jpg?token=1"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://example.com/doc.pdf"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://example.com/"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("http://192.168.1.1/v/admin"))
    }

    @Test
    fun l3_majorPlatforms_requireVideoPathAndRejectHomepages() {
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://x.com/user/status/1234567890123456789"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://x.com/home"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://x.com/search?q=kotlin"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://x.com/elonmusk"))

        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://t.me/somechannel/1234"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://t.me/somechannel"))

        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://b23.tv/abc123"))
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://cdn.site.com/stream/index.m3u8?token=xyz"))
    }

    @Test
    fun l3_extendedPlatformsAndSubdomains_matchVideoPaths() {
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://t.me/s/chan/123"))
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://t.me/c/12345/678"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://t.me/c/12345"))

        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://www.facebook.com/reel/987654321"))
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://m.facebook.com/watch/?v=123456"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://www.facebook.com/groups/123456"))

        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://weibo.com/tv/show/1034:4987654321"))
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://video.weibo.com/show?fid=1034:4987654321"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://weibo.com/u/123456789"))

        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://vxtwitter.com/user/status/123456789"))
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://fxtwitter.com/user/status/123456789"))
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://fixupx.com/user/status/123456789"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://vxtwitter.com/home"))

        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://clips.twitch.tv/FunnyClipSlug-abc"))
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://old.reddit.com/r/videos/comments/abc123/title/"))
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://music.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("https://player.vimeo.com/video/76979871"))
    }

    @Test
    fun l4_nicheVideoSites_matchBalancedHeuristics() {
        assertEquals(VideoConfidence.LIKELY, LinkParser.classify("https://video.example.org/v/abcdefgh12"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://unknown-site.org/watch/9988"))
        assertEquals(VideoConfidence.LIKELY, LinkParser.classify("https://unknown-site.org/watch?v=9988"))
        assertEquals(VideoConfidence.LIKELY, LinkParser.classify("https://myvod.example.org/watch/9988"))
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify("https://unknown-blog.org/about/team"))
    }

    @Test
    fun l2_domainTrustStore_learnsPositiveAndNegativeFeedback() {
        val nicheUrl = "https://niche-site.org/p/998877"
        assertEquals(VideoConfidence.IGNORE, LinkParser.classify(nicheUrl))

        // 手动下载成功后自动学习为 HIGH
        DomainTrustStore.recordSuccess(context, nicheUrl)
        assertEquals(
            VideoConfidence.HIGH,
            LinkParser.classify(nicheUrl, trustedHosts = DomainTrustStore.trustedHosts(context))
        )

        // 泛内容大站（如 x.com）不会写入信任表，防止首页误放行
        DomainTrustStore.recordSuccess(context, "https://x.com/user/status/12345")
        assertFalse(DomainTrustStore.trustedHosts(context).contains("x.com"))

        // 未知 LIKELY 域名点取消 2 次后自动静默拉黑
        val noisyUrl = "https://noisy-site.org/video/123"
        assertEquals(VideoConfidence.LIKELY, LinkParser.classify(noisyUrl))
        DomainTrustStore.recordDismiss(context, noisyUrl)
        assertEquals(
            VideoConfidence.LIKELY,
            LinkParser.classify(noisyUrl, mutedHosts = DomainTrustStore.mutedHosts(context))
        )
        DomainTrustStore.recordDismiss(context, noisyUrl)
        assertEquals(
            VideoConfidence.IGNORE,
            LinkParser.classify(noisyUrl, mutedHosts = DomainTrustStore.mutedHosts(context))
        )
    }

    @Test
    fun urlExtractionAndNormalization_handleChinesePunctuationAndUppercaseScheme() {
        assertEquals(
            "https://video.example.org/v/123",
            LinkParser.firstUrl("看这个（https://video.example.org/v/123）")
        )
        assertEquals(
            listOf("https://video.example.org/v/101", "https://video.example.org/v/102"),
            LinkParser.allUrls("地址：https://video.example.org/v/101；还有`https://video.example.org/v/102`")
        )

        assertEquals("https://EXAMPLE.COM/v/abc", LinkParser.normalize("HTTPS://EXAMPLE.COM/v/abc"))
        assertEquals("http://EXAMPLE.COM/v/abc", LinkParser.normalize("HTTP://EXAMPLE.COM/v/abc"))
        assertEquals(
            listOf("https://x.com/user/status/999999"),
            LinkParser.allUrls("HTTPS://x.com/user/status/999999")
        )
        assertEquals(VideoConfidence.HIGH, LinkParser.classify("HTTPS://x.com/user/status/999999"))
    }

    @Test
    fun dedupKey_preservesGenericQueryIdsAndStripsPlatformTrackingParams() {
        assertNotEquals(
            LinkParser.dedupKey("https://video.example.org/watch?t=101"),
            LinkParser.dedupKey("https://video.example.org/watch?t=102")
        )
        assertEquals(
            2,
            LinkParser.allUrls(
                "https://video.example.org/watch?t=101\nhttps://video.example.org/watch?t=102"
            ).size
        )

        assertEquals(
            LinkParser.dedupKey("https://x.com/a/status/1001?s=20&t=abc"),
            LinkParser.dedupKey("https://x.com/a/status/1001")
        )
        assertEquals(
            LinkParser.dedupKey("https://youtu.be/dQw4w9WgXcQ?t=42&si=xyz"),
            LinkParser.dedupKey("https://youtu.be/dQw4w9WgXcQ")
        )
    }

    @Test
    fun clipboardBatch_filtersNoiseDedupsTrackingAndSuppressesLongArticles() {
        val mixed = """
            https://x.com/a/status/1001?s=20&t=abc
            https://x.com/a/status/1001?utm_source=share
            https://video.example.org/v/abc123】快看
            https://item.taobao.com/item.htm?id=999
            https://x.com/home
        """.trimIndent()
        val batch = LinkParser.classifyClipboard(mixed)
        assertEquals(1, batch.high.size)
        assertEquals(1, batch.likely.size)
        assertEquals("https://video.example.org/v/abc123", batch.likely[0])
        assertEquals(2, batch.ignoredCount)

        // 220 字以上纯新闻长文里夹带 1 条含 /video/ 的模糊链接（仅 URL 本身含 video 字样）→ 剥离 URL 后无关键词，降噪忽略
        val longArticle = "今天财经市场发生重大波动，多家机构发布季度研报分析宏观走势。".repeat(12) +
            " 详情见 https://news-site.org/video/2026-report"
        val articleBatch = LinkParser.classifyClipboard(longArticle)
        assertTrue(articleBatch.isEmpty)

        // 若纯文本本身含视频上下文关键词，则保留
        val longVideoPost = "今天财经市场发生重大波动，多家机构发布季度研报分析宏观走势。".repeat(12) +
            " 完整视频回放见 https://news-site.org/video/2026-report"
        val videoBatch = LinkParser.classifyClipboard(longVideoPost)
        assertEquals(1, videoBatch.likely.size)
    }
}
