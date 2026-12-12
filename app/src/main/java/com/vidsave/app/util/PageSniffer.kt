package com.vidsave.app.util

import android.content.Context
import android.util.Log
import android.webkit.CookieManager

/**
 * 先把页面 HTML 拉下来，直接在源码里找流地址 —— 不依赖 WebView。
 *
 * 这类站（video.example.com 一系）多半是 Next/Nuxt 之类的 SSR 框架，播放器配置经常以
 * `__NEXT_DATA__` / `window.__INITIAL_STATE__` / 内联 JSON 的形式直接吐在 HTML 里，
 * 只是被 `\/` 转义过、被包在引号里，肉眼看不见。正则兜一遍比跑 WebView 快得多。
 */
object PageSniffer {

    private const val TAG = "VidSave"

    /** 裸的媒体地址；容忍 \/ 转义和 query string */
    private val MEDIA_RE = Regex(
        """https?://[^\s"'<>\\]{6,400}?\.(?:mp4|m3u8|webm|mov)(?:\?[^\s"'<>\\]{0,600})?""",
        RegexOption.IGNORE_CASE
    )

    /** 配置里的字段：url / src / playUrl / video_url / hls / file ... */
    private val KEY_RE = Regex(
        """"(?:url|src|playUrl|play_url|videoUrl|video_url|hls|m3u8|file|stream|source)"\s*:\s*"([^"]{8,800})"""",
        RegexOption.IGNORE_CASE
    )

    private val TITLE_RE = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val HTTP_URL_RE = Regex("""https?://[^\s"'<>\\]{6,300}""")

    /** 明显是封面/广告/试看片段的，直接扔 */
    private val JUNK = listOf("logo", "poster", "thumb", "cover", "preview", "trailer", "sample", "advert", "banner")

    data class Snapshot(val hit: WebViewExtractor.Found?, val note: String)

    private fun decodeUrlEntities(url: String): String {
        var out = url
        if (out.contains("&amp;")) out = out.replace("&amp;", "&")
        if (out.contains("\\u0026")) out = out.replace("\\u0026", "&")
        return out
    }

    fun fetch(context: Context, pageUrl: String): Snapshot {
        val html = runCatching { get(pageUrl) }.getOrElse {
            Log.w(TAG, "page fetch failed", it)
            return Snapshot(null, "抓页面失败 ${it.javaClass.simpleName}")
        }
        if (html.length < 200) return Snapshot(null, "页面只有 ${html.length} 字节")

        // 仅在存在转义序列时才做替换，避免无谓复制数 MB HTML 字符串
        var text = html
        if (text.contains("\\/")) text = text.replace("\\/", "/")
        if (text.contains("\\u002F")) text = text.replace("\\u002F", "/")
        if (text.contains("\\u002f")) text = text.replace("\\u002f", "/")
        if (text.contains("\\u0026")) text = text.replace("\\u0026", "&")

        val candidates = LinkedHashSet<String>()
        MEDIA_RE.findAll(text).forEach { candidates.add(it.value) }
        KEY_RE.findAll(text).forEach { m ->
            val v = m.groupValues[1].trim()
            val abs = when {
                v.startsWith("//") -> "https:$v"
                v.startsWith("http") -> v
                else -> return@forEach
            }
            candidates.add(abs)
        }

        val cleaned = candidates
            .map { decodeUrlEntities(it.trim().trimEnd('\\', '"', '\'')) }
            .filter { it.length in 20..900 }
            .filter { c -> JUNK.none { c.contains(it, true) } }
            // 关键：配置里的 "url" 可能是页面自身的地址（分享链接、canonical），
            // 不过滤的话就会把整页 HTML 当成视频下下来（77KB 的假 mp4 就是这么来的）
            .filter { c -> looksLikeMediaUrl(c) }
            .distinct()

        if (cleaned.isEmpty()) {
            // 给出足够诊断信息，但不把页面内容倒进日志
            val allUrls = HTTP_URL_RE.findAll(text).count()
            val flags = buildList {
                if (text.contains("__NEXT_DATA__")) add("NEXT")
                if (text.contains("__NUXT__")) add("NUXT")
                if (text.contains("m3u8", true)) add("提到m3u8")
                if (text.contains("player", true)) add("player")
                if (text.contains("cloudflare", true) || text.contains("Just a moment", true)) add("CF拦截")
            }.joinToString(",")
            return Snapshot(
                null,
                "源码 ${html.length / 1024}KB｜http ${allUrls} 个｜媒体候选 0｜$flags"
            )
        }

        // m3u8 一般是正片（自适应码率），mp4 常常是试看片段，所以 m3u8 优先
        val best = cleaned.maxByOrNull { score(it) }!!
        val title = TITLE_RE.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }

        Log.i(TAG, "page sniff ${cleaned.size} candidates -> $best")
        return Snapshot(
            WebViewExtractor.Found(
                url = best,
                referer = pageUrl,
                cookie = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull(),
                title = title
            ),
            "源码 ${html.length / 1024}KB 里 ${cleaned.size} 个候选"
        )
    }

    private fun looksLikeMediaUrl(u: String): Boolean {
        val p = u.substringBefore('?').lowercase()
        return p.endsWith(".mp4") || p.endsWith(".m3u8") || p.endsWith(".webm") ||
            p.endsWith(".mov") || p.endsWith(".m4v") || p.endsWith(".ts") ||
            p.contains(".m3u8") || p.contains("/hls/") || p.contains("/mp4/")
    }

    private val RES_RE = Regex("""/(\d{3,4})x(\d{3,4})/""")

    private fun score(url: String): Int {
        val u = url.lowercase()
        // X/Twitter 的 video.twimg.com 直链 mp4 就是完整正片，比塞回 yt-dlp 跑 HLS 稳得多
        if (u.contains("twimg.com") && u.contains(".mp4")) {
            val resBonus = RES_RE.find(u)?.let { m ->
                val w = m.groupValues[1].toLongOrNull() ?: 0L
                val h = m.groupValues[2].toLongOrNull() ?: 0L
                ((w * h) / 100_000L).toInt().coerceIn(0, 30)
            } ?: 0
            return 110 + resBonus
        }
        return when {
            u.contains(".m3u8") -> 96
            u.contains(".mp4") -> 92
            u.contains(".webm") -> 70
            else -> 50
        }
    }

    /**
     * 复用 NetClient 全局 OkHttpClient（HTTP/2 多路复用 + 48 连接池 + 透明 GZIP + 5 分钟 DNS 缓存），
     * 避免裸 HttpURLConnection 每次建连/TLS 握手带来的额外延迟。
     */
    private fun get(pageUrl: String): String {
        val cookie = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()
        return NetClient.getText(
            url = pageUrl,
            connectMs = 15_000L,
            readMs = 20_000L,
            maxBytes = 4 * 1024 * 1024,
            accept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            cookie = cookie
        ) ?: ""
    }
}
