package com.vidsave.app.util

import java.net.URI
import java.util.Locale

/**
 * 链接识别：判断一个 URL 该走哪条下载路径。
 */
object LinkParser {

    enum class Kind { X, TELEGRAM, STREAM, WEB }

    private val URL_RE =
        Regex("""https?://[^\s"'<>，。！？、）】]+""", RegexOption.IGNORE_CASE)

    /** 从一段文本（比如分享出来的整段话）里抠出第一个链接 */
    fun firstUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = URL_RE.find(text)
        if (m != null) {
            return normalize(m.value.trimEnd('.', ',', ';', ')', ']', '】', '。'))
        }
        // 有些站点的分享/源码里是协议相对地址（//host/path），也得认
        val t = text.trim()
        if (t.startsWith("//") && t.length > 3) {
            return normalize(t.substringBefore(' ').substringBefore('\n'))
        }
        if (t.contains(".") && !t.contains(" ")) return normalize(t)
        return null
    }

    /** 补全协议：//host → https://host；裸域名 → https://裸域名 */
    fun normalize(url: String): String {
        val u = url.trim()
        return when {
            u.startsWith("https://") || u.startsWith("http://") -> u
            u.startsWith("//") -> "https:$u"
            u.contains(".") && !u.contains(" ") -> "https://$u"
            else -> u
        }
    }

    private fun hostOf(url: String): String =
        runCatching { URI(url).host ?: "" }.getOrDefault("").lowercase(Locale.ROOT)

    fun kindOf(url: String): Kind {
        val host = hostOf(url)
        return when {
            host == "x.com" || host.endsWith(".x.com") -> Kind.X
            host == "twitter.com" || host.endsWith(".twitter.com") -> Kind.X
            host == "t.co" || host.endsWith(".t.co") -> Kind.X
            host == "t.me" || host == "telegram.me" -> Kind.TELEGRAM
            isDirectMedia(url) -> Kind.STREAM
            else -> Kind.WEB
        }
    }

    fun label(kind: Kind): String = when (kind) {
        Kind.X -> "X / Twitter"
        Kind.TELEGRAM -> "Telegram"
        Kind.STREAM -> "直链 / 流媒体"
        Kind.WEB -> "通用网页"
    }

    /** 是不是可以直接丢给下载器的媒体地址 */
    fun isDirectMedia(url: String): Boolean {
        val u = url.lowercase(Locale.ROOT)
        val path = u.substringBefore('?')
        return path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".mov") ||
            path.endsWith(".mkv") || path.endsWith(".m3u8") || path.endsWith(".mpd") ||
            path.endsWith(".m4v") || path.endsWith(".flv")
    }

    /** 嗅探阶段：这些后缀值得记下来，分片类（.ts/.m4s）只记一次根地址 */
    fun sniffPriority(url: String): Int {
        val p = url.lowercase(Locale.ROOT).substringBefore('?')
        return when {
            p.endsWith(".mp4") || p.endsWith(".m4v") -> 100
            p.endsWith(".m3u8") -> 90
            p.endsWith(".mpd") -> 80
            p.endsWith(".webm") || p.endsWith(".mov") -> 70
            p.endsWith(".ts") || p.endsWith(".m4s") -> 10
            else -> 0
        }
    }

    /** X 的视频直链长这样，能直接给下载器 */
    fun isTwitterVideoHost(url: String): Boolean {
        val h = hostOf(url)
        return h == "video.twimg.com" || h.endsWith(".video.twimg.com")
    }
}
