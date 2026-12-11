package com.vidsave.app.util

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Telegram 公开频道的历史帖子。
 *
 * yt-dlp 的 `telegram:embed` 只能下 `t.me/<频道>/<帖子号>` 这一条公开帖（它取
 * `?embed=1` 的页面里的 `<video src>`）。要「把频道最近的视频都抓下来」，缺的是
 * 「把帖子号列出来」这一步 —— 公开频道有服务端渲染的网页预览 `https://t.me/s/<频道>`，
 * 不用登录、不用 API 凭据，HTML 里每条消息都带 `data-post="频道/号"`，
 * 往前翻页用 `?before=<本页最小的号>`。
 *
 * 限制：只支持开着网页预览的公开频道；私密频道、群组、关了预览的频道列不出东西。
 * 一页大约 20 条，翻页之间要停一下，别把 t.me 打到 429。
 */
object TelegramChannel {

    private const val TAG = "VidSave"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** t.me 上的功能路径，不是频道名 */
    private val RESERVED = setOf(
        "s", "c", "joinchat", "addstickers", "addemoji", "addlist", "proxy", "socks",
        "login", "share", "iv", "confirmphone", "setlanguage", "boost", "nft", "bg"
    )

    private val NAME_RE = Regex("""^[A-Za-z0-9_]{3,40}$""")
    private val POST_RE = Regex("""data-post="([^"/]+)/(\d+)"""")

    private val INLINE_VIDEO_SRC_RE =
        Regex("""<video[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)

    data class Post(
        val channel: String,
        val id: Long,
        val hasVideo: Boolean,
        val videoUrl: String? = null
    ) {
        val url: String get() = "https://t.me/$channel/$id"
    }

    /**
     * 这个链接是不是「频道本身」。是就返回频道名；是某一条帖子、私密邀请、
     * 或者根本不是 Telegram 链接，返回 null —— 单条帖子交给 yt-dlp 的 telegram:embed。
     */
    fun channelOf(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("@")) return t.removePrefix("@").takeIf { NAME_RE.matches(it) }

        val uri = runCatching { URI(LinkParser.normalize(t)) }.getOrNull() ?: return null
        val host = (uri.host ?: "").lowercase()
        if (host != "t.me" && host != "telegram.me") return null

        val segs = (uri.path ?: "").split('/').filter { it.isNotEmpty() }
        val name = when {
            segs.size == 1 -> segs[0]
            segs.size == 2 && segs[0] == "s" -> segs[1]
            else -> return null
        }
        if (name.lowercase() in RESERVED) return null
        return name.takeIf { NAME_RE.matches(it) }
    }

    /** 把频道最近的帖子列出来，新的在前 */
    suspend fun collect(
        channel: String,
        maxPosts: Int = 200,
        maxPages: Int = 15,
        /**
         * 频道预览站点的根地址。线上永远是 `https://t.me`；
         * 留这个参数只是为了本地 `MockWebServer` 能真跑一遍翻页逻辑。
         */
        baseUrl: String = "https://t.me",
        onLog: (String) -> Unit
    ): List<Post> = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<Long, Post>()
        val root = baseUrl.trimEnd('/')
        var before: Long? = null

        for (page in 1..maxPages) {
            val url = if (before == null) {
                "$root/s/$channel"
            } else {
                "$root/s/$channel?before=$before"
            }
            val html = fetch(url)
            if (html == null) {
                onLog("第 $page 页拉不下来（网络 / 代理 / 被限流），停止翻页")
                break
            }

            val posts = parse(html, channel)
            if (posts.isEmpty()) {
                onLog("第 $page 页没有帖子，已经翻到头了")
                break
            }

            var added = 0
            for (p in posts) if (out.putIfAbsent(p.id, p) == null) added++
            onLog("第 $page 页：${posts.size} 条，带视频 ${posts.count { it.hasVideo }} 条")

            if (added == 0) {
                onLog("这一页没有新帖子，停止翻页")
                break
            }
            if (out.size >= maxPosts) {
                onLog("已经列到 ${out.size} 条，到上限了")
                break
            }

            before = posts.minOf { it.id }
            delay(800)
        }

        out.values.sortedByDescending { it.id }
    }

    /** 一页 HTML → 帖子列表（零 substring 拷贝原地扫描） */
    private fun parse(html: String, channel: String): List<Post> {
        val hits = POST_RE.findAll(html).toList()
        val out = ArrayList<Post>(hits.size)
        for ((i, m) in hits.withIndex()) {
            val ch = m.groupValues[1]
            if (!ch.equals(channel, ignoreCase = true)) continue
            val id = m.groupValues[2].toLongOrNull() ?: continue

            // 原地扫描 [start, limit) 区间，避免每条消息分配最多 80KB 的 substring
            val start = m.range.first
            val nextStart = if (i + 1 < hits.size) hits[i + 1].range.first else html.length
            val limit = minOf(nextStart, start + 80_000)
            val hitIdx = html.indexOf("tgme_widget_message_video", start, ignoreCase = true)
            val hasVideo = hitIdx in start until limit
            var videoUrl: String? = null
            if (hasVideo) {
                val sliceEnd = minOf(limit, hitIdx + 1024)
                val mSrc = INLINE_VIDEO_SRC_RE.find(html.substring(maxOf(start, hitIdx - 256), sliceEnd))
                videoUrl = mSrc?.groupValues?.get(1)?.replace("&amp;", "&")
            }
            out.add(Post(ch, id, hasVideo, videoUrl))
        }
        return out
    }

    private fun fetch(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "text/html,*/*;q=0.8")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "tg preview HTTP $code for $url")
                return null
            }
            val maxBytes = 4 * 1024 * 1024
            val baos = ByteArrayOutputStream(128 * 1024)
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
            baos.toString(Charsets.UTF_8.name())
        } catch (t: Throwable) {
            Log.w(TAG, "tg preview fetch failed", t)
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
