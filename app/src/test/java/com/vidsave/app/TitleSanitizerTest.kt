package com.vidsave.app

import com.vidsave.app.util.DownloadEngine
import com.vidsave.app.util.WebViewExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 标题清洗与系统错误页/拦截页过滤单元测试：
 * 覆盖 [DownloadEngine.isInvalidPageTitle] 与 [DownloadEngine.enrichCleanTitle] 全链路回退优先级。
 */
class TitleSanitizerTest {

    // ---------------------------------------------------------------- isInvalidPageTitle

    @Test
    fun isInvalidPageTitle_rejectsBlankAndNull() {
        assertTrue(DownloadEngine.isInvalidPageTitle(null))
        assertTrue(DownloadEngine.isInvalidPageTitle(""))
        assertTrue(DownloadEngine.isInvalidPageTitle("   \t\n  "))
    }

    @Test
    fun isInvalidPageTitle_rejectsBrowserAndChromiumErrorPages() {
        val cases = listOf(
            "网页无法打开",
            "  网页无法打开  ",
            "无法访问此网站",
            "找不到网页",
            "页面无法加载",
            "Webpage not available",
            "  WEBPAGE NOT AVAILABLE ",
            "This site can’t be reached",
            "This site can't be reached",
            "  THIS SITE CAN’T BE REACHED  ",
            "ERR_CONNECTION_TIMED_OUT",
            "ERR_CONNECTION_REFUSED",
            "err_name_not_resolved",
            "  ERR_SSL_PROTOCOL_ERROR  ",
            "Site error: ERR_NAME_NOT_RESOLVED",
            "about:blank",
            "  ABOUT:BLANK  ",
            "data:text/html,<h1>Error</h1>",
            "DATA:text/plain;base64,SGVsbG8="
        )
        for (title in cases) {
            assertTrue("应拦截错误页标题：$title", DownloadEngine.isInvalidPageTitle(title))
        }
    }

    @Test
    fun isInvalidPageTitle_rejectsHttpAndInterstitialPages() {
        val cases = listOf(
            "Just a moment",
            "  Just a moment... ",
            "Attention Required",
            "Attention Required! | Cloudflare",
            "Checking your browser",
            "Checking your browser before accessing example.com",
            "Access Denied",
            "  ACCESS DENIED  ",
            "403 Forbidden",
            "403 forbidden - nginx",
            "404 Not Found",
            "404 NOT FOUND",
            "500 Internal Server Error",
            "502 Bad Gateway",
            "503 Service",
            "503 Service Unavailable",
            "504 Gateway",
            "504 Gateway Time-out",
            "Cloudflare",
            "Cloudflare Challenge",
            "  cloudflare challenge  "
        )
        for (title in cases) {
            assertTrue("应拦截 HTTP/拦截页标题：$title", DownloadEngine.isInvalidPageTitle(title))
        }
    }

    @Test
    fun isInvalidPageTitle_rejectsPureUrls() {
        val cases = listOf(
            "http://example.com/video/123",
            "https://media.example.net/v/abcdefgh12",
            "  HTTP://EXAMPLE.COM/watch?v=1  ",
            "HTTPS://cdn.example.org/hls/index.m3u8"
        )
        for (title in cases) {
            assertTrue("应拦截纯 URL 标题：$title", DownloadEngine.isInvalidPageTitle(title))
        }
    }

    @Test
    fun isInvalidPageTitle_allowsNormalVideoTitles() {
        val cases = listOf(
            "我的Vlog 2026",
            "How to build a website",
            "404号房间的秘密",
            "503路公交车夜行实拍",
            "How to fix error in Kotlin",
            "Cloudflare tutorial",
            "How Cloudflare Workers work",
            "data analysis 101",
            "普通中文视频标题 - 1080P",
            "测试标题 - Example"
        )
        for (title in cases) {
            assertFalse("不应误杀正常标题：$title", DownloadEngine.isInvalidPageTitle(title))
        }
    }

    // ---------------------------------------------------------------- enrichCleanTitle

    private fun sampleFound(title: String?): WebViewExtractor.Found = WebViewExtractor.Found(
        url = "https://cdn.example.com/hls/index.m3u8",
        referer = "https://example.com/page",
        cookie = null,
        title = title
    )

    @Test
    fun enrichCleanTitle_keepsValidFoundTitle() {
        val found = sampleFound("我的Vlog 2026")
        val enriched = DownloadEngine.enrichCleanTitle(
            found = found,
            pageUrl = "https://media.example.net/v/clip-1001",
            fallbackHint = "备用队列标题"
        )
        assertEquals("我的Vlog 2026", enriched.title)
    }

    @Test
    fun enrichCleanTitle_fallsBackToValidHintWhenTitleIsErrorPage() {
        val found = sampleFound("网页无法打开")
        val enriched = DownloadEngine.enrichCleanTitle(
            found = found,
            pageUrl = "https://media.example.net/v/clip-1001",
            fallbackHint = "收藏的旅行记录"
        )
        assertEquals("收藏的旅行记录", enriched.title)
    }

    @Test
    fun enrichCleanTitle_fallsBackToVideoCodeWhenHintAlsoInvalid() {
        val found = sampleFound("网页无法打开")
        val enriched = DownloadEngine.enrichCleanTitle(
            found = found,
            pageUrl = "https://media.example.net/v/clip-1001?from=share",
            fallbackHint = "403 Forbidden"
        )
        assertEquals("clip-1001", enriched.title)
    }

    @Test
    fun enrichCleanTitle_fallsBackToPathVideoIdWhenNoVideoCode() {
        val found = sampleFound("This site can’t be reached")
        val enrichedPath = DownloadEngine.enrichCleanTitle(
            found = found,
            pageUrl = "https://media.example.net/v/abcdefgh12?utm_source=test#t=10",
            fallbackHint = "Just a moment..."
        )
        assertEquals("abcdefgh12", enrichedPath.title)

        val enrichedHtml = DownloadEngine.enrichCleanTitle(
            found = sampleFound(null),
            pageUrl = "https://example.com/clips/my_clip_9981.html?ref=home",
            fallbackHint = null
        )
        assertEquals("my_clip_9981", enrichedHtml.title)
    }

    @Test
    fun enrichCleanTitle_fallsBackToVideoWhenAllSourcesInvalidOrGeneric() {
        val genericUrls = listOf(
            "https://example.com/index.html",
            "https://example.com/watch?v=1",
            "https://example.com/video",
            "https://example.com/play/",
            "https://example.com/embed.php",
            "https://example.com/player",
            "https://example.com/"
        )
        for (url in genericUrls) {
            val enriched = DownloadEngine.enrichCleanTitle(
                found = sampleFound("网页无法打开"),
                pageUrl = url,
                fallbackHint = "https://example.com/invalid"
            )
            assertEquals("泛化路径 $url 应兜底为 video", "video", enriched.title)
        }
    }
}
