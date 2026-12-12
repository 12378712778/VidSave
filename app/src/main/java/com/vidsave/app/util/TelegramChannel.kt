package com.vidsave.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.URI

/**
 * Telegram 公开频道的历史帖子。
 *
 * 公开频道有服务端渲染的网页预览 `https://t.me/s/<频道>`，不用登录、不用 API 凭据，
 * HTML 里每条消息都带 `data-post="频道/号"`，往前翻页用 `?before=<本页最小的号>`。
 *
 * 3.1.0 升级：
 * - 支持流式回调 [onPageVideos]：第 1 页一扒完立刻入队开下，无需干等 15 页全翻完；
 * - 翻页遇到 HTTP 429 自动指数退避重试（2s → 4s）。
 */
object TelegramChannel {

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
     * 或者根本不是 Telegram 链接，返回 null —— 单条帖子交给直连快通道 / yt-dlp。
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

    /**
     * 把频道最近的帖子列出来，新的在前。
     * 传入 [onPageVideos] 时，每翻完一页立刻回调本页新增的带视频帖子，实现边扒边下。
     */
    suspend fun collect(
        channel: String,
        maxPosts: Int = 200,
        maxPages: Int = 15,
        baseUrl: String = "https://t.me",
        onPageVideos: ((List<Post>) -> Unit)? = null,
        onLog: (String) -> Unit
    ): List<Post> = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<Long, Post>()
        val root = baseUrl.trimEnd('/')
        var before: Long? = null

        for (page in 1..maxPages) {
            currentCoroutineContext().ensureActive()
            val url = if (before == null) {
                "$root/s/$channel"
            } else {
                "$root/s/$channel?before=$before"
            }
            val html = fetchWithBackoff(url, onLog)
            if (html == null) {
                onLog("第 $page 页拉不下来（网络 / 代理 / 被限流），停止翻页")
                break
            }

            val posts = parse(html, channel)
            if (posts.isEmpty()) {
                onLog("第 $page 页没有帖子，已经翻到头了")
                break
            }

            val newlyAdded = ArrayList<Post>(posts.size)
            for (p in posts) {
                if (out.putIfAbsent(p.id, p) == null) newlyAdded.add(p)
            }
            val pageVideos = newlyAdded.filter { it.hasVideo }.sortedByDescending { it.id }
            onLog("第 $page 页：${posts.size} 条，带视频 ${posts.count { it.hasVideo }} 条")
            if (pageVideos.isNotEmpty()) {
                onPageVideos?.invoke(pageVideos)
            }

            if (newlyAdded.isEmpty()) {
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

    private suspend fun fetchWithBackoff(url: String, onLog: (String) -> Unit): String? {
        val client = NetClient.withTimeouts(20_000L, 20_000L)
        val maxBytes = 4 * 1024 * 1024
        for (attempt in 0..2) {
            currentCoroutineContext().ensureActive()
            var retry429WaitMs = -1L
            try {
                val req = NetClient.browserRequest(url, accept = "text/html,*/*;q=0.8").build()
                val resp = NetClient.executeCancellable(req, client)
                val cancelClose = currentCoroutineContext().job.invokeOnCancellation {
                    runCatching { resp.close() }
                }
                try {
                    resp.use { r ->
                        if (r.code == 429 && attempt < 2) {
                            retry429WaitMs = 2000L * (1 shl attempt)
                            return@use
                        }
                        if (!r.isSuccessful) return null
                        val body = r.body ?: return null
                        val baos = ByteArrayOutputStream(128 * 1024)
                        val buf = ByteArray(32 * 1024)
                        body.byteStream().use { ins ->
                            var total = 0
                            while (total < maxBytes) {
                                currentCoroutineContext().ensureActive()
                                val n = ins.read(buf, 0, minOf(buf.size, maxBytes - total))
                                if (n <= 0) break
                                baos.write(buf, 0, n)
                                total += n
                            }
                        }
                        return baos.toString(Charsets.UTF_8.name())
                    }
                } finally {
                    cancelClose.dispose()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                currentCoroutineContext().ensureActive()
                return null
            }
            if (retry429WaitMs > 0L) {
                onLog("Telegram 限流（429），退避 ${retry429WaitMs / 1000} 秒后重试…")
                delay(retry429WaitMs)
            }
        }
        return null
    }
}
