package com.vidsave.app.util

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 先把页面 HTML 拉下来，直接在源码里找流地址 —— 不依赖 WebView。
 *
 * 这类站（video.example.com 一系）多半是 Next/Nuxt 之类的 SSR 框架，播放器配置经常以
 * `__NEXT_DATA__` / `window.__INITIAL_STATE__` / 内联 JSON 的形式直接吐在 HTML 里，
 * 只是被 `\/` 转义过、被包在引号里，肉眼看不见。正则兜一遍比跑 WebView 快得多。
 */
object PageSniffer {

    private const val TAG = "VidSave"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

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
            .map { it.trim().trimEnd('\\', '"', '\'') }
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

    private fun score(url: String): Int {
        val u = url.lowercase()
        return when {
            u.contains(".m3u8") -> 96
            u.contains(".mp4") -> 92
            u.contains(".webm") -> 70
            else -> 50
        }
    }

    private fun get(pageUrl: String): String {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(pageUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                runCatching {
                    CookieManager.getInstance().getCookie(pageUrl)?.let {
                        setRequestProperty("Cookie", it)
                    }
                }
            }
            if (conn.responseCode !in 200..299) {
                return ""
            }
            // 一次性字节缓冲再解码 UTF-8，避免按 8KB 分片解码产生多字节字符截断与多余字符串分配
            val maxBytes = 4 * 1024 * 1024
            val baos = ByteArrayOutputStream(64 * 1024)
            val buf = ByteArray(32 * 1024)
            conn.inputStream.use { ins ->
                var total = 0
                while (total < maxBytes) {
                    val n = ins.read(buf, 0, minOf(buf.size, maxBytes - total))
                    if (n <= 0) break
                    baos.write(buf, 0, n)
                    total += n
                }
            }
            return baos.toString(Charsets.UTF_8.name())
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
