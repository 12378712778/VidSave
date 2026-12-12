package com.vidsave.app.util

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale
import kotlin.math.PI
import kotlin.math.floor

/**
 * X（Twitter）与 Telegram 的纯 Kotlin 原生直连快通道（基于 [NetClient] HTTP/2 连接池）。
 *
 * 为什么快：
 * - 常规路径每次下载都要拉起 Android 内的 Python + yt-dlp，冷启动和初始化就要 2.5~5 秒；
 * - 公开的 Telegram 单帖和 X 视频推文只需一次轻量级 HTTP/2 请求（约 150~300ms）即可拿到
 *   最高码率 MP4 直链（复用 [VideoJson.extract]），随后直接交给 [DirectDownloader] 的 4~6 路并发下载器；
 * - 若遇到 18+/受限推文且本地已导入 X 登录态，自动尝试带认证头的 X 接口；仍不可直连则无缝回落 yt-dlp。
 */
object FastExtractors {

    private const val TAG = "VidSave"
    private const val X_WEB_BEARER =
        "Bearer AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"

    private const val X_GRAPHQL_BASE = "https://x.com/i/api/graphql"

    /** TweetResultByRestId 需要的 features 集合；X 前端发版时这里一般不用跟着改 */
    private const val X_GRAPHQL_FEATURES =
        "{\"creator_subscriptions_tweet_preview_api_enabled\":true," +
            "\"tweetypie_unmention_optimization_enabled\":true," +
            "\"responsive_web_edit_tweet_api_enabled\":true," +
            "\"graphql_is_translatable_rweb_tweet_is_translatable_enabled\":true," +
            "\"view_counts_everywhere_api_enabled\":true," +
            "\"longform_notetweets_consumption_enabled\":true," +
            "\"responsive_web_twitter_article_tweet_consumption_enabled\":false," +
            "\"tweet_awards_web_tipping_enabled\":false," +
            "\"freedom_of_speech_not_reach_fetch_enabled\":true," +
            "\"standardized_nudges_misinfo\":true," +
            "\"tweet_with_visibility_results_prefer_gql_limited_actions_policy_enabled\":true," +
            "\"longform_notetweets_rich_text_read_enabled\":true," +
            "\"longform_notetweets_inline_media_enabled\":true," +
            "\"responsive_web_graphql_exclude_directive_enabled\":true," +
            "\"verified_phone_label_enabled\":false," +
            "\"responsive_web_media_download_video_enabled\":false," +
            "\"responsive_web_graphql_skip_user_profile_image_extensions_enabled\":false," +
            "\"responsive_web_graphql_timeline_navigation_enabled\":true," +
            "\"responsive_web_enhance_cards_enabled\":false}"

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
        val html = NetClient.getText(embedUrl, connectMs = 8_000L, readMs = 10_000L, maxBytes = 512 * 1024)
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
     * X / Twitter 推文直连快通道：
     * 1. 先走第一方 `cdn.syndication.twimg.com`（复用 [VideoJson.extract]），公开推文 150~300ms 命中；
     * 2. 若未命中（如 18+/受保护推文）且已提供 [xAuth]，尝试带认证头的 X 接口；
     * 3. 仍未命中或多视频推文返回 null，交回 yt-dlp + cookies.txt。
     */
    fun extractXPost(
        rawUrl: String,
        baseUrlOverride: String? = null,
        xAuth: CookieStore.XAuth? = null
    ): FastMedia? {
        val all = extractXPostAll(rawUrl, baseUrlOverride, xAuth)
        return if (all.size == 1) all[0] else null
    }

    /**
     * 提取 X 推文中的全部视频（支持单视频与多视频推文并发展开）。
     */
    fun extractXPostAll(
        rawUrl: String,
        baseUrlOverride: String? = null,
        xAuth: CookieStore.XAuth? = null,
        graphqlQueryId: String? = null,
        graphqlBaseUrlOverride: String? = null
    ): List<FastMedia> {
        val tweetId = parseXStatusId(rawUrl) ?: return emptyList()
        val token = syndicationToken(tweetId)
        val root = (baseUrlOverride ?: "https://cdn.syndication.twimg.com").trimEnd('/')
        val apiUrl = "$root/tweet-result?id=$tweetId&lang=en&token=$token"
        val body = NetClient.getText(
            apiUrl,
            connectMs = 6_000L,
            readMs = 8_000L,
            maxBytes = 512 * 1024,
            accept = "application/json,*/*;q=0.8"
        )
        if (body != null) {
            val res = parseXResponseAll(tweetId, body)
            if (res.isNotEmpty()) return res
        }

        // 公开通道未命中且有登录态：先走动态 GraphQL TweetResultByRestId（18+ / 受限内容）
        if (xAuth != null && (baseUrlOverride == null || graphqlBaseUrlOverride != null)) {
            val qid = graphqlQueryId?.takeIf { it.isNotBlank() } ?: Prefs.DEFAULT_X_GRAPHQL_QUERY_ID
            val gqlBase = (graphqlBaseUrlOverride ?: X_GRAPHQL_BASE).trimEnd('/')
            val gqlRes = fetchTweetResultByRestId(tweetId, xAuth, qid, gqlBase)
            if (gqlRes != null) {
                val res = parseGraphqlAll(tweetId, gqlRes)
                if (res.isNotEmpty()) return res
            }
        }

        // GraphQL 没命中（queryId 过期 / 接口变更）再试一次 v1.1，仍不行交回 yt-dlp
        if (xAuth != null && baseUrlOverride == null) {
            val authUrl = "https://api.x.com/1.1/statuses/show.json?id=$tweetId&tweet_mode=extended&include_entities=true"
            val authBody = NetClient.getText(
                authUrl,
                connectMs = 6_000L,
                readMs = 8_000L,
                maxBytes = 512 * 1024,
                accept = "application/json,*/*;q=0.8",
                referer = "https://x.com/",
                cookie = xAuth.cookieHeader,
                extraHeaders = mapOf(
                    "Authorization" to X_WEB_BEARER,
                    "x-csrf-token" to xAuth.ct0,
                    "x-twitter-auth-type" to "OAuth2Session",
                    "x-twitter-active-user" to "yes"
                )
            )
            if (authBody != null) {
                val res = parseXResponseAll(tweetId, authBody)
                if (res.isNotEmpty()) return res
            }
        }
        return emptyList()
    }

    private val ENCODED_X_GRAPHQL_FEATURES = java.net.URLEncoder.encode(X_GRAPHQL_FEATURES, "UTF-8")
    private val ENCODED_X_FIELD_TOGGLES =
        java.net.URLEncoder.encode("{\"withArticleRichContentState\":false}", "UTF-8")

    /** 拼 TweetResultByRestId 请求地址（variables / features 都要 URL 编码） */
    internal fun tweetResultUrl(base: String, queryId: String, tweetId: String): String {
        val variables = "{\"tweetId\":\"$tweetId\",\"withCommunity\":false," +
            "\"includePromotedContent\":false,\"withVoice\":false}"
        val encVars = java.net.URLEncoder.encode(variables, "UTF-8")
        return "$base/$queryId/TweetResultByRestId" +
            "?variables=$encVars&features=$ENCODED_X_GRAPHQL_FEATURES&fieldToggles=$ENCODED_X_FIELD_TOGGLES"
    }

    private fun fetchTweetResultByRestId(
        tweetId: String,
        xAuth: CookieStore.XAuth,
        queryId: String,
        base: String
    ): String? {
        val url = tweetResultUrl(base, queryId, tweetId)
        val resp = NetClient.getTextResponse(
            url,
            connectMs = 6_000L,
            readMs = 8_000L,
            maxBytes = 1024 * 1024,
            accept = "application/json,*/*;q=0.8",
            referer = "https://x.com/",
            cookie = xAuth.cookieHeader,
            extraHeaders = mapOf(
                "Authorization" to X_WEB_BEARER,
                "x-csrf-token" to xAuth.ct0,
                "x-twitter-auth-type" to "OAuth2Session",
                "x-twitter-active-user" to "yes"
            )
        ) ?: return null
        if (resp.code == 400 || resp.code == 404) {
            Log.i(TAG, "TweetResultByRestId HTTP ${resp.code}，queryId 可能过期，回落 v1.1 / yt-dlp")
            return null
        }
        if (resp.code !in 200..299) return null
        return resp.body
    }

    private val QUOTED_STATUS_KEYS = arrayOf("quoted_tweet", "quoted_status", "quoted_status_result")

    /** 递归剔除引用推文节点（syndication / v1.1 / GraphQL），避免把引用推文里的视频误当成本条推文视频 */
    internal fun stripQuotedStatus(el: Any?): Any? {
        when (el) {
            is JSONObject -> {
                for (k in QUOTED_STATUS_KEYS) {
                    el.remove(k)
                }
                val keys = el.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    stripQuotedStatus(el.opt(key))
                }
            }
            is JSONArray -> {
                for (i in 0 until el.length()) {
                    stripQuotedStatus(el.opt(i))
                }
            }
        }
        return el
    }

    /** 解析 GraphQL TweetResultByRestId：剔除引用推文后复用 [VideoJson.extract] 抓最高码率 MP4 */
    internal fun parseGraphqlAll(tweetId: String, body: String): List<FastMedia> = runCatching {
        val root = JSONObject(body)
        val result = root.optJSONObject("data")
            ?.optJSONObject("tweetResult")
            ?.optJSONObject("result") ?: return@runCatching emptyList()

        val tweet = if (result.optString("__typename") == "TweetWithVisibilityResults") {
            result.optJSONObject("tweet") ?: result
        } else {
            result
        }
        stripQuotedStatus(tweet)
        val legacy = tweet.optJSONObject("legacy")

        val urls = VideoJson.extract(tweet.toString()).map { it.url }
        if (urls.isEmpty()) return@runCatching emptyList()

        val user = tweet.optJSONObject("core")
            ?.optJSONObject("user_results")
            ?.optJSONObject("result")
            ?.optJSONObject("legacy")
            ?.optString("screen_name")
            .orEmpty()
            .ifBlank { legacy?.optJSONObject("user")?.optString("screen_name").orEmpty() }

        val rawText = legacy?.optString("full_text").orEmpty()
            .ifBlank { legacy?.optString("text").orEmpty() }
            .ifBlank { tweet.optString("text", "") }
        val text = TCO_RE.replace(rawText, "")
            .replace(WS_RE, " ")
            .trim()
            .take(45)

        val baseTitle = buildString {
            if (user.isNotBlank()) append(user).append('_')
            if (text.isNotBlank()) append(text) else append("x_").append(tweetId)
        }
        if (urls.size == 1) {
            listOf(FastMedia(mediaUrl = urls[0], title = baseTitle, referer = "https://x.com/"))
        } else {
            urls.mapIndexed { idx, u ->
                FastMedia(mediaUrl = u, title = "${baseTitle}_${idx + 1}", referer = "https://x.com/")
            }
        }
    }.onFailure {
        Log.d(TAG, "GraphQL parse skipped for $tweetId: ${it.message}")
    }.getOrDefault(emptyList())

    internal fun parseXResponseAll(tweetId: String, body: String): List<FastMedia> = runCatching {
        val json = JSONObject(body)
        stripQuotedStatus(json)
        val hits = VideoJson.extract(json.toString())
        val urls: List<String> = when {
            hits.isNotEmpty() -> hits.map { it.url }
            else -> listOfNotNull(bestMp4FromTopVideo(json))
        }
        if (urls.isEmpty()) return@runCatching emptyList()

        val user = json.optJSONObject("user")?.optString("screen_name").orEmpty()
        val rawText = json.optString("text", "").ifBlank { json.optString("full_text", "") }
        val text = TCO_RE.replace(rawText, "")
            .replace(WS_RE, " ")
            .trim()
            .take(45)

        val baseTitle = buildString {
            if (user.isNotBlank()) append(user).append('_')
            if (text.isNotBlank()) append(text) else append("x_").append(tweetId)
        }
        if (urls.size == 1) {
            listOf(FastMedia(mediaUrl = urls[0], title = baseTitle, referer = "https://x.com/"))
        } else {
            urls.mapIndexed { idx, u ->
                FastMedia(mediaUrl = u, title = "${baseTitle}_${idx + 1}", referer = "https://x.com/")
            }
        }
    }.onFailure {
        Log.d(TAG, "X fast extract skipped for $tweetId: ${it.message}")
    }.getOrDefault(emptyList())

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
}
