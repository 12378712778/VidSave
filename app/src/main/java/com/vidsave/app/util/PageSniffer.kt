package com.vidsave.app.util

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import kotlinx.coroutines.CancellationException
import java.net.URI
import java.util.Locale

/**
 * 先把页面 HTML 拉下来，直接在源码里找流地址 —— 不依赖 WebView。
 *
 * 这类 SPA 站点多半是 Next/Nuxt 之类的 SSR 框架，播放器配置经常以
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
    private val IFRAME_SRC_RE = Regex(
        """<iframe\b[^>]*\bsrc\s*=\s*["']([^"']{8,600})["']""",
        RegexOption.IGNORE_CASE
    )
    private val AJAX_VIDEO_RE = Regex(
        """["'](/ajax/[^"'\s]{3,200})["']""",
        RegexOption.IGNORE_CASE
    )
    private val EXTRA_NON_PLAYER_IFRAME_HOSTS = listOf(
        "facebook.com", "twitter.com", "platform.twitter",
        "disqus.com", "recaptcha", "hcaptcha", "challenges.cloudflare"
    )

    /** 明显是封面/广告/试看片段的，直接扔 */
    private val JUNK = listOf("logo", "poster", "thumb", "cover", "preview", "trailer", "sample", "advert", "banner")

    data class Snapshot(val hit: WebViewExtractor.Found?, val note: String)

    private fun decodeUrlEntities(url: String): String {
        var out = url
        if (out.contains("&amp;")) out = out.replace("&amp;", "&")
        if (out.contains("\\u0026")) out = out.replace("\\u0026", "&")
        return out
    }

    private fun extractMediaCandidates(text: String, hlsOnly: Boolean): List<String> {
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
        return candidates
            .map { decodeUrlEntities(it.trim().trimEnd('\\', '"', '\'')) }
            .filter { it.length in 20..900 }
            .filter { VideoJson.isSafeMediaUrl(it) }
            .filter { c -> JUNK.none { c.contains(it, true) } }
            .filter { c -> if (hlsOnly) looksLikeHlsUrl(c) else looksLikeMediaUrl(c) }
            .distinct()
    }

    private fun unescapeHtml(html: String): String {
        var text = html
        if (text.contains("\\/")) text = text.replace("\\/", "/")
        if (text.contains("\\u002F")) text = text.replace("\\u002F", "/")
        if (text.contains("\\u002f")) text = text.replace("\\u002f", "/")
        if (text.contains("\\u0026")) text = text.replace("\\u0026", "&")
        return text
    }

    private fun resolveRelativeUrl(baseUrl: String, raw: String): String? {
        val v = decodeUrlEntities(raw.trim())
        if (v.isEmpty() || v.startsWith("javascript:", true) || v.startsWith("about:", true) || v.startsWith("data:", true)) {
            return null
        }
        val abs = when {
            v.startsWith("http://", true) || v.startsWith("https://", true) -> v
            v.startsWith("//") -> "https:$v"
            else -> runCatching { URI(baseUrl).resolve(v).toString() }.getOrNull()
        } ?: return null
        return abs.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    /**
     * 校验单跳目标安全性：
     * 1) 必须通过公网 HTTP(S) 校验（拦截 loopback/私网/IPv6 映射地址）；
     * 2) 原页面为 https:// 时禁止降级跟进 http://；
     * 3) 可选执行 DNS 解析公网校验防止域名指向内网。
     */
    internal fun isAllowedSingleHopTarget(
        targetUrl: String,
        pageUrl: String,
        checkDns: Boolean = true
    ): Boolean {
        if (!NetClient.isPublicHttpUrl(targetUrl)) return false
        if (pageUrl.startsWith("https://", ignoreCase = true) &&
            targetUrl.startsWith("http://", ignoreCase = true)
        ) {
            return false
        }
        val host = runCatching { URI(targetUrl).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
        if (host.isBlank()) return false
        if (checkDns && !NetClient.isPublicHost(host)) return false
        return true
    }

    private fun iframePriority(url: String): Int {
        val l = url.lowercase(Locale.ROOT)
        var score = 0
        if (l.contains("embed")) score += 40
        if (l.contains("player")) score += 30
        if (l.contains("video")) score += 20
        if (l.contains("play")) score += 10
        return score
    }

    internal fun extractPlayerIframes(text: String, pageUrl: String): List<String> {
        val out = LinkedHashSet<String>()
        IFRAME_SRC_RE.findAll(text).forEach { m ->
            val abs = resolveRelativeUrl(pageUrl, m.groupValues[1]) ?: return@forEach
            if (!isAllowedSingleHopTarget(abs, pageUrl, checkDns = false)) return@forEach
            val lower = abs.lowercase(Locale.ROOT)
            val host = runCatching { URI(abs).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
            if (host.isBlank()) return@forEach
            if (WebViewExtractor.TRACKER_OR_AD_HOSTS.any { host.contains(it) } ||
                EXTRA_NON_PLAYER_IFRAME_HOSTS.any { host.contains(it) } ||
                WebViewExtractor.isStaticNonMedia(abs)
            ) return@forEach
            if (JUNK.any { lower.contains(it) }) return@forEach
            if (abs != pageUrl) out.add(abs)
        }
        return out.sortedByDescending { iframePriority(it) }
    }

    private fun extractAjaxVideoUrls(text: String, pageUrl: String): List<String> {
        val out = LinkedHashSet<String>()
        AJAX_VIDEO_RE.findAll(text).forEach { m ->
            val raw = m.groupValues[1]
            val lower = raw.lowercase(Locale.ROOT)
            if (lower.contains("video") || lower.contains("source") || lower.contains("play") ||
                lower.contains("stream") || lower.contains("hls") || lower.contains("embed")
            ) {
                resolveRelativeUrl(pageUrl, raw)?.let { out.add(it) }
            }
        }
        return out.toList()
    }

    suspend fun fetchCancellable(
        context: Context,
        pageUrl: String,
        hlsOnly: Boolean = false
    ): Snapshot {
        val html = try {
            getCancellable(pageUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "page fetch failed", t)
            return Snapshot(null, "抓页面失败 ${t.javaClass.simpleName}")
        }
        if (html.length < 200) return Snapshot(null, "页面只有 ${html.length} 字节")

        val text = unescapeHtml(html)
        val pageTitle = TITLE_RE.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
        val cleaned = extractMediaCandidates(text, hlsOnly)

        if (cleaned.isEmpty()) {
            // 主页面未直接命中媒体地址时，识别内嵌播放器 <iframe> 或 /ajax/ 视频源接口，依次最多尝试 2 个公网候选
            val iframes = extractPlayerIframes(text, pageUrl)
            val ajaxUrls = extractAjaxVideoUrls(text, pageUrl)
            val hopCandidates = buildList {
                iframes.firstOrNull()?.let { add(it to true) }
                ajaxUrls.firstOrNull()?.let { add(it to false) }
                if (size < 2) {
                    iframes.drop(1).firstOrNull()?.let { add(it to true) }
                }
            }.take(2)
            val pageHost = runCatching { URI(pageUrl).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
            for ((hopTarget, isIframe) in hopCandidates) {
                if (!isAllowedSingleHopTarget(hopTarget, pageUrl, checkDns = true)) continue
                val hopHost = runCatching { URI(hopTarget).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
                val attachCookie = pageHost.isNotBlank() && hopHost.isNotBlank() &&
                    WebViewExtractor.isSameSiteHost(pageHost, hopHost)
                val hopBody = try {
                    getCancellable(hopTarget, referer = pageUrl, attachCookie = attachCookie)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    ""
                }
                if (hopBody.length >= 32) {
                    val hopText = unescapeHtml(hopBody)
                    val hopCleaned = extractMediaCandidates(hopText, hlsOnly)
                    if (hopCleaned.isNotEmpty()) {
                        val best = hopCleaned.maxByOrNull { score(it) }!!
                        val hopReferer = if (isIframe) hopTarget else pageUrl
                        Log.i(TAG, "page sniff single-hop ${hopCleaned.size} candidates -> ${FormatUtil.redactUrl(best)}")
                        return Snapshot(
                            WebViewExtractor.Found(
                                url = best,
                                referer = hopReferer,
                                cookie = WebViewExtractor.cookieForMedia(best, hopReferer),
                                title = pageTitle
                            ),
                            "iframe/ajax 单跳命中 ${hopCleaned.size} 个候选"
                        )
                    }
                }
            }

            // 给出足够诊断信息，但不把页面原始内容倒进日志
            val allUrls = HTTP_URL_RE.findAll(text).count()
            val flags = buildList {
                if (text.contains("__NEXT_DATA__")) add("NEXT")
                if (text.contains("__NUXT__")) add("NUXT")
                if (text.contains("m3u8", true)) add("提到m3u8")
                if (text.contains("player", true)) add("player")
                if (iframes.isNotEmpty()) add("iframe=${iframes.size}")
                if (ajaxUrls.isNotEmpty()) add("ajax=${ajaxUrls.size}")
                if (text.contains("age-restricted", true)) add("age-restricted")
                if (text.contains("cloudflare", true) || text.contains("Just a moment", true)) add("CF拦截")
            }.joinToString(",")
            return Snapshot(
                null,
                "源码 ${html.length / 1024}KB｜http ${allUrls} 个｜媒体候选 0｜$flags"
            )
        }

        // m3u8 一般是正片（自适应码率），mp4 常常是试看片段，所以 m3u8 优先
        val best = cleaned.maxByOrNull { score(it) }!!
        Log.i(TAG, "page sniff ${cleaned.size} candidates -> ${FormatUtil.redactUrl(best)}")
        return Snapshot(
            WebViewExtractor.Found(
                url = best,
                referer = pageUrl,
                cookie = WebViewExtractor.cookieForMedia(best, pageUrl),
                title = pageTitle
            ),
            "源码 ${html.length / 1024}KB 里 ${cleaned.size} 个候选"
        )
    }

    private fun looksLikeHlsUrl(u: String): Boolean {
        val p = u.substringBefore('?').lowercase()
        return p.endsWith(".m3u8") || p.contains(".m3u8") || p.contains("/hls/")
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
     * 复用 NetClient 全局 OkHttpClient（HTTP/2 多路复用 + 48 连接池 + 透明 GZIP + 5 分钟 DNS 缓存 +
     * RedirectInterceptor 跨域自动剥离 Cookie/Authorization 并阻止 HTTPS→HTTP 降级）。
     */
    private suspend fun getCancellable(
        pageUrl: String,
        referer: String? = null,
        attachCookie: Boolean = true
    ): String {
        val cookie = if (attachCookie) {
            runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()
        } else {
            null
        }
        return NetClient.getTextCancellable(
            url = pageUrl,
            referer = referer,
            connectMs = 15_000L,
            readMs = 20_000L,
            maxBytes = 4 * 1024 * 1024,
            accept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            cookie = cookie
        ) ?: ""
    }
}
