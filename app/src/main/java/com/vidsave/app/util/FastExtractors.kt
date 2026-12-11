package com.vidsave.app.util

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import kotlin.math.PI
import kotlin.math.floor

/**
 * X（Twitter）与 Telegram 的纯 Kotlin 原生直连快通道。
 *
 * 为什么快：
 * - 常规路径每次下载都要拉起 Android 内的 Python + yt-dlp，冷启动和初始化就要 2.5~5 秒；
 * - 公开的 Telegram 单帖和 X 视频推文只需一次轻量级 HTTP 请求（约 150~350ms）即可拿到
 *   最高码率 MP4 直链（复用 [VideoJson.extract]），随后直接交给 DownloadService 的 4~6 路 Range 并发下载器；
 * - 若遇到需要登录态/18+ 限制/多视频/超大附件等情况，返回 null，无缝回落到 yt-dlp。
 */
object FastExtractors {

    private const val TAG = "VidSave"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val TG_POST_RE = Regex("""^/(?:s/)?([A-Za-z0-9_]{3,40})/(\d+)/?$""")
    private val X_STATUS_RE = Regex("""/(?:[^/]+|i|i/web)/status(?:es)?/(\d+)""", RegexOption.IGNORE_CASE)
    private val VIDEO_SRC_RE = Regex(
        """<(?:video|source)[^>]+src=["'](https?://[^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val TG_TEXT_RE = Regex(
        """<div[^>]+class="[^"]*tgme_widget_message_text[^"]*"[^>]*>(.*?)</div>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val HTML_TAG_RE = Regex("""<[^>]+>""")
    private val TCO_RE = Regex("""https?://t\.co/\S+""", RegexOption.IGNORE_CASE)
    private val WS_RE = Regex("""\s+""")

    data class FastMedia(
        val mediaUrl: String,
        val title: String,
        val referer: String
    )

    /** 是否是可直接交给 HTTP Range 并发下载器的单文件媒体直链（排除 m3u8/mpd） */
    fun isDirectSingleMedia(url: String): Boolean {
        val path = url.lowercase(Locale.ROOT).substringBefore('?')
        return path.endsWith(".mp4") || path.endsWith(".m4v") ||
            path.endsWith(".mov") || path.endsWith(".webm")
    }

    /** 解析 t.me/<channel>/<postId> 或 t.me/s/<channel>/<postId> */
    fun parseTelegramPost(rawUrl: String): Pair<String, Long>? {
        val uri = runCatching { URI(LinkParser.normalize(rawUrl)) }.getOrNull() ?: return null
        val host = (uri.host ?: "").lowercase(Locale.ROOT)
        if (host != "t.me" && host != "telegram.me") return null
        val m = TG_POST_RE.matchEntire(uri.path ?: "") ?: return null
        val ch = m.groupValues[1]
        if (ch.equals("c", ignoreCase = true) || ch.equals("joinchat", ignoreCase = true)) return null
        val id = m.groupValues[2].toLongOrNull() ?: return null
        return ch to id
    }

    /** 解析 x.com / twitter.com 推文状态 ID */
    fun parseXStatusId(rawUrl: String): String? {
        val uri = runCatching { URI(LinkParser.normalize(rawUrl)) }.getOrNull() ?: return null
        val host = (uri.host ?: "").lowercase(Locale.ROOT)
        val isX = host == "x.com" || host.endsWith(".x.com") ||
            host == "twitter.com" || host.endsWith(".twitter.com")
        if (!isX) return null
        return X_STATUS_RE.find(uri.path ?: "")?.groupValues?.get(1)
    }

    /**
     * 与 X 官方 syndication.twimg.com 前端一致的 token 算法：
     * `((Number(id) / 1e15) * Math.PI).toString(36).replace(/(0+|\.)/g, '')`
     */
    internal fun syndicationToken(tweetId: String): String {
        val v = (tweetId.toDoubleOrNull() ?: return "1") / 1e15 * PI
        if (!v.isFinite() || v <= 0.0) return "1"
        val digits = "0123456789abcdefghijklmnopqrstuvwxyz"
        val sb = StringBuilder(16)
        val intPart = floor(v).toLong()
        if (intPart > 0L) {
            val intStr = java.lang.Long.toString(intPart, 36)
            for (c in intStr) if (c != '0') sb.append(c)
        }
        var frac = v - floor(v)
        var count = 0
        while (frac > 1e-12 && count < 11) {
            frac *= 36.0
            val d = floor(frac).toInt().coerceIn(0, 35)
            frac -= d
            if (d != 0) sb.append(digits[d])
            count++
        }
        return if (sb.isEmpty()) "1" else sb.toString()
    }

    /**
     * Telegram 公开单帖直连快通道：拉取 `?embed=1&single=1` 页面直接提取 `<video src>`。
     * @param baseUrlOverride 仅用于本地 MockWebServer 单测
     */
    fun extractTelegramPost(rawUrl: String, baseUrlOverride: String? = null): FastMedia? {
        val (channel, postId) = parseTelegramPost(rawUrl) ?: return null
        val root = (baseUrlOverride ?: "https://t.me").trimEnd('/')
        val embedUrl = "$root/$channel/$postId?embed=1&single=1"
        val html = httpGetText(embedUrl, connectMs = 8_000, readMs = 10_000, maxBytes = 512 * 1024)
            ?: return null

        val rawSrc = VIDEO_SRC_RE.find(html)?.groupValues?.get(1) ?: return null
        val mediaUrl = unescapeBasicHtml(rawSrc).trim()
        if (!mediaUrl.startsWith("http://") && !mediaUrl.startsWith("https://")) return null

        val caption = TG_TEXT_RE.find(html)?.groupValues?.get(1)?.let { raw ->
            unescapeBasicHtml(HTML_TAG_RE.replace(raw, " "))
                .replace(WS_RE, " ")
                .trim()
                .take(45)
        }.orEmpty()

        val title = if (caption.isNotBlank()) "${channel}_${postId}_$caption" else "tg_${channel}_$postId"
        return FastMedia(
            mediaUrl = mediaUrl,
            title = title,
            referer = "https://t.me/$channel/$postId"
        )
    }

    /**
     * X / Twitter 公开推文直连快通道：通过第一方 `cdn.syndication.twimg.com` 获取最高码率 MP4。
     * 复用项目现有的 [VideoJson.extract]；遇到 18+/受保护/多视频推文返回 null，交回 yt-dlp + cookies.txt。
     * @param baseUrlOverride 仅用于本地 MockWebServer 单测
     */
    fun extractXPost(rawUrl: String, baseUrlOverride: String? = null): FastMedia? {
        val tweetId = parseXStatusId(rawUrl) ?: return null
        val token = syndicationToken(tweetId)
        val root = (baseUrlOverride ?: "https://cdn.syndication.twimg.com").trimEnd('/')
        val apiUrl = "$root/tweet-result?id=$tweetId&lang=en&token=$token"
        val body = httpGetText(
            apiUrl,
            connectMs = 6_000,
            readMs = 8_000,
            maxBytes = 512 * 1024,
            accept = "application/json,*/*;q=0.8"
        ) ?: return null

        return runCatching {
            val json = JSONObject(body)
            val hits = VideoJson.extract(body)
            val bestMp4: String = when {
                hits.size > 1 -> return@runCatching null // 多视频推文交给 yt-dlp 按原策略处理
                hits.size == 1 -> hits[0].url
                else -> bestMp4FromTopVideo(json) ?: return@runCatching null
            }

            val user = json.optJSONObject("user")?.optString("screen_name").orEmpty()
            val text = json.optString("text", "")
                .let { TCO_RE.replace(it, "") }
                .replace(WS_RE, " ")
                .trim()
                .take(45)

            val title = buildString {
                if (user.isNotBlank()) append(user).append('_')
                if (text.isNotBlank()) append(text) else append("x_").append(tweetId)
            }
            FastMedia(
                mediaUrl = bestMp4,
                title = title,
                referer = "https://x.com/"
            )
        }.onFailure {
            Log.d(TAG, "X fast extract skipped for $tweetId: ${it.message}")
        }.getOrNull()
    }

    /** 兜底：部分 syndication 响应直接带顶层 video.variants（不含 video_info 键） */
    private fun bestMp4FromTopVideo(json: JSONObject): String? {
        val variants: JSONArray = json.optJSONObject("video")?.optJSONArray("variants") ?: return null
        var bestUrl: String? = null
        var bestBitrate = -1L
        for (i in 0 until variants.length()) {
            val v = variants.optJSONObject(i) ?: continue
            val ct = v.optString("type").ifBlank { v.optString("content_type") }
            val u = v.optString("src").ifBlank { v.optString("url") }.trim()
            if (!ct.contains("mp4", ignoreCase = true) && !u.contains(".mp4", ignoreCase = true)) continue
            if (!u.startsWith("http://") && !u.startsWith("https://")) continue
            val br = v.optLong("bitrate", 0L)
            if (bestUrl == null || br > bestBitrate) {
                bestUrl = u
                bestBitrate = br
            }
        }
        return bestUrl
    }

    private fun unescapeBasicHtml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")

    private fun httpGetText(
        url: String,
        connectMs: Int,
        readMs: Int,
        maxBytes: Int,
        accept: String = "text/html,*/*;q=0.8"
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = connectMs
                readTimeout = readMs
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", accept)
                setRequestProperty("Accept-Language", "en-US,en;q=0.9,zh-CN;q=0.8")
            }
            if (conn.responseCode !in 200..299) return null
            val baos = ByteArrayOutputStream(16 * 1024)
            val buf = ByteArray(16 * 1024)
            conn.inputStream.use { ins ->
                var total = 0
                while (total < maxBytes) {
                    val n = ins.read(buf, 0, minOf(buf.size, maxBytes - total))
                    if (n <= 0) break
                    baos.write(buf, 0, n)
                    total += n
                }
            }
            baos.toString(Charsets.UTF_8.name())
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
