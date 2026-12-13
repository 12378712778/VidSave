package com.vidsave.app.util

import java.net.URI
import java.util.Locale

/**
 * 链接识别与四层视频分类器（纯本地 <1ms，零网络请求）：
 * - 手动输入下载：用 [allUrls] / [firstUrl] 全放行。
 * - 剪贴板自动检测：用 [classifyClipboard] 走四层漏斗（L1 负向否决 → L2 历史自学习 → L3 精准大站/直链 → L4 特征打分+上下文降噪），
 *   既不错过小众视频站，也不误弹电商/文档/新闻/首页。
 */
object LinkParser {

    enum class Kind { X, TELEGRAM, STREAM, WEB }

    enum class VideoConfidence { HIGH, LIKELY, IGNORE }

    data class ClipboardBatch(
        val high: List<String>,
        val likely: List<String>,
        val ignoredCount: Int
    ) {
        val all: List<String> get() = high + likely
        val isEmpty: Boolean get() = high.isEmpty() && likely.isEmpty()
    }

    private val URL_RE =
        Regex("""https?://[^\s"'<>`，。！？、（）【】「」《》“”‘’；：]+""", RegexOption.IGNORE_CASE)

    private val NON_VIDEO_EXTS = hashSetOf(
        ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".bmp", ".ico", ".avif",
        ".pdf", ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx",
        ".zip", ".rar", ".7z", ".tar", ".gz", ".apk", ".ipa", ".exe", ".dmg",
        ".txt", ".md", ".json", ".xml", ".css", ".js", ".woff", ".woff2"
    )

    private val DIRECT_MEDIA_EXTS = hashSetOf(
        ".mp4", ".webm", ".mov", ".mkv", ".m3u8", ".mpd", ".m4v", ".flv"
    )

    private val BLACKLIST_HOSTS = hashSetOf(
        // 电商购物
        "taobao.com", "tmall.com", "jd.com", "pinduoduo.com", "yangkeduo.com",
        "meituan.com", "dianping.com", "1688.com", "amazon.com", "amazon.cn",
        "ebay.com", "suning.com", "vip.com", "dewu.com", "闲鱼.com",
        // 办公文档与网盘文档
        "feishu.cn", "larksuite.com", "docs.qq.com", "shimo.im", "notion.so",
        "notion.site", "yuque.com", "docs.google.com", "drive.google.com", "kdocs.cn",
        // 公众号 / 搜索 / 纯文章 / 代码托管
        "mp.weixin.qq.com", "weixin.qq.com", "baidu.com", "google.com", "bing.com",
        "github.com", "gitlab.com", "stackoverflow.com", "zhuanlan.zhihu.com",
        "jianshu.com", "csdn.net", "juejin.cn", "wikipedia.org", "baike.baidu.com"
    )

    /** 多形态大站：禁止写入 L2 域名级白名单，防止首页/搜索页日后被误判为视频 */
    private val MULTI_PURPOSE_HOSTS = hashSetOf(
        "x.com", "twitter.com", "vxtwitter.com", "fxtwitter.com", "fixupx.com",
        "t.co", "t.me", "telegram.me",
        "youtube.com", "youtu.be", "bilibili.com", "b23.tv",
        "douyin.com", "v.douyin.com", "iesdouyin.com",
        "tiktok.com", "vm.tiktok.com", "vt.tiktok.com",
        "instagram.com", "xiaohongshu.com", "xhslink.com",
        "kuaishou.com", "v.kuaishou.com", "reddit.com", "weibo.com",
        "facebook.com", "zhihu.com", "vimeo.com", "twitch.tv"
    )

    private val SHORT_VIDEO_HOSTS = hashSetOf(
        "youtu.be", "b23.tv", "v.douyin.com", "iesdouyin.com",
        "vm.tiktok.com", "vt.tiktok.com", "xhslink.com", "t.co",
        "v.kuaishou.com", "v.redd.it"
    )

    private val DEDICATED_VIDEO_HOSTS = hashSetOf(
        "rumble.com", "dailymotion.com", "nicovideo.jp", "acfun.cn"
    )

    private val X_STATUS_RE = Regex("""/(?:[^/]+|i|i/web)/status(?:es)?/\d+""", RegexOption.IGNORE_CASE)
    private val TG_POST_RE =
        Regex("""^/(?:c/\d+/\d+|s/[a-z0-9_]+/\d+|[a-z0-9_]{3,}/\d+)(?:/|$)""", RegexOption.IGNORE_CASE)
    private val VIMEO_VIDEO_RE =
        Regex("""^/(?:\d+|video/\d+|channels/[^/]+/\d+)""", RegexOption.IGNORE_CASE)
    private val STRONG_VIDEO_PATH_RE = Regex(
        """/(?:v|video|videos|embed|vod|hls)(?:/|$|\.)""",
        RegexOption.IGNORE_CASE
    )
    private val GENERIC_VIDEO_PATH_RE = Regex(
        """/(?:watch|play|player|e|movie|clip|media|stream)(?:/|$|\.)""",
        RegexOption.IGNORE_CASE
    )
    private val LIKELY_HOST_TOKENS = arrayOf("vod", "tube", "video", "stream", "flix", "clip")
    private val LIKELY_QUERY_RE = Regex("""(?:^|&)(?:vid|video_id|v|play)=[^&]+""", RegexOption.IGNORE_CASE)
    private val VIDEO_CONTEXT_CUES = arrayOf(
        "视频", "播放", "高清", "合集", "下载", "分享", "观看", "原画",
        "video", "watch", "clip", "mp4", "m3u8", "reel"
    )
    private val GLOBAL_TRACKING_PARAM_KEYS = hashSetOf("spm", "fbclid", "igshid", "si", "feature")
    private val WEB_HLS_SITE_RE = Regex("""^(?:[a-z0-9-]+\.)?example-media\.[a-z]{2,10}$""", RegexOption.IGNORE_CASE)
    private val VIDEO_CODE_RE = Regex("""(?<![a-z0-9])([a-z][a-z0-9]{1,7}(?:-[a-z]{2,6})?-\d{3,8})(?![a-z0-9])""", RegexOption.IGNORE_CASE)

    /** 从一段文本（比如分享出来的整段话）里抠出第一个链接 */
    fun firstUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = URL_RE.find(text)
        if (m != null) {
            return normalize(trimUrlTail(m.value))
        }
        // 有些站点的分享/源码里是协议相对地址（//host/path），也得认
        val t = text.trim()
        if (t.startsWith("//") && t.length > 3) {
            return normalize(t.substringBefore(' ').substringBefore('\n'))
        }
        if (looksLikeBareDomain(t)) return "https://$t"
        return null
    }

    /** 从多行或混杂文本中提取全部有效链接并按原顺序去重（手动批量下载用，不做视频过滤） */
    fun allUrls(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val seenKeys = HashSet<String>()
        val out = ArrayList<String>()
        for (m in URL_RE.findAll(text)) {
            val cleaned = normalize(trimUrlTail(m.value))
            if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
                if (seenKeys.add(dedupKeyNormalized(cleaned))) out += cleaned
            }
        }
        if (out.isEmpty()) {
            firstUrl(text)?.let { out += it }
        }
        return out
    }

    /** 剪贴板专用：提取全部链接、剥离追踪参数去重、过四层视频漏斗并过滤非视频噪声 */
    fun classifyClipboard(
        raw: String?,
        trustedHosts: Set<String> = emptySet(),
        mutedHosts: Set<String> = emptySet()
    ): ClipboardBatch {
        if (raw.isNullOrBlank()) return ClipboardBatch(emptyList(), emptyList(), 0)
        val urls = allUrls(raw)
        if (urls.isEmpty()) return ClipboardBatch(emptyList(), emptyList(), 0)

        val high = ArrayList<String>()
        val likely = ArrayList<String>()
        var ignored = 0
        for (u in urls) {
            when (classifyNormalized(u, trustedHosts, mutedHosts)) {
                VideoConfidence.HIGH -> high += u
                VideoConfidence.LIKELY -> likely += u
                VideoConfidence.IGNORE -> ignored++
            }
        }

        // 上下文降噪：超过 220 字的长文里只夹了 1 条模糊链接且剩余纯文本无视频关键词，99% 是普通文章引用
        if (high.isEmpty() && likely.size == 1 && raw.length > 220) {
            val plainText = URL_RE.replace(raw, " ").lowercase(Locale.ROOT)
            val hasCue = VIDEO_CONTEXT_CUES.any { plainText.contains(it) }
            if (!hasCue) {
                likely.clear()
                ignored++
            }
        }
        return ClipboardBatch(high, likely, ignored)
    }

    /** 四层本地视频链接分类器（纯内存 <1ms） */
    fun classify(
        url: String,
        trustedHosts: Set<String> = emptySet(),
        mutedHosts: Set<String> = emptySet()
    ): VideoConfidence = classifyNormalized(normalize(url), trustedHosts, mutedHosts)

    private fun classifyNormalized(
        u: String,
        trustedHosts: Set<String>,
        mutedHosts: Set<String>
    ): VideoConfidence {
        if (!u.startsWith("http://") && !u.startsWith("https://")) return VideoConfidence.IGNORE
        val uri = parseUri(u) ?: return VideoConfidence.IGNORE
        val rawHost = (uri.host ?: "").lowercase(Locale.ROOT)
        if (rawHost.isBlank() || isLocalHost(rawHost)) return VideoConfidence.IGNORE

        val baseHost = stripHostPrefix(rawHost)
        val path = (uri.rawPath ?: "").lowercase(Locale.ROOT)
        val query = (uri.rawQuery ?: "").lowercase(Locale.ROOT)
        val ext = pathExt(path)

        // L1：负向一票否决（O(1) HashSet 查找替代线性后缀/域名扫描）
        if (ext != null && ext in NON_VIDEO_EXTS) return VideoConfidence.IGNORE
        if ((path.isEmpty() || path == "/") && query.isEmpty()) return VideoConfidence.IGNORE
        if (matchesHostSet(rawHost, BLACKLIST_HOSTS)) return VideoConfidence.IGNORE
        if (baseHost == "zhihu.com" && (path.startsWith("/p/") || path.startsWith("/question/"))) {
            return VideoConfidence.IGNORE
        }
        if (mutedHosts.isNotEmpty() && (baseHost in mutedHosts || rawHost in mutedHosts)) {
            return VideoConfidence.IGNORE
        }

        // L2：本地历史自学习（成功下载过的小众站直接高置信秒弹）
        if (trustedHosts.isNotEmpty() && !matchesHostSet(baseHost, MULTI_PURPOSE_HOSTS)) {
            if (baseHost in trustedHosts || rawHost in trustedHosts) return VideoConfidence.HIGH
        }

        // L3：强正向规则（复用本次已解析的 ext / rawHost，零重复 normalize 与 URI 构造）
        if ((ext != null && ext in DIRECT_MEDIA_EXTS) || isTwitterVideoHostName(rawHost)) {
            return VideoConfidence.HIGH
        }
        if ((rawHost in SHORT_VIDEO_HOSTS || baseHost in SHORT_VIDEO_HOSTS) && path.length > 1) {
            return VideoConfidence.HIGH
        }
        if (WEB_HLS_SITE_RE.matches(rawHost) && path.length > 1) {
            return VideoConfidence.HIGH
        }

        if (isXOrTwitterHost(rawHost)) {
            return if (X_STATUS_RE.containsMatchIn(path)) VideoConfidence.HIGH else VideoConfidence.IGNORE
        }
        when (baseHost) {
            "t.me", "telegram.me" -> {
                return if (TG_POST_RE.containsMatchIn(path)) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "youtube.com", "music.youtube.com" -> {
                val ok = path.startsWith("/watch") || path.startsWith("/shorts/") ||
                    path.startsWith("/live/") || path.startsWith("/embed/")
                return if (ok) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "bilibili.com" -> {
                val ok = path.startsWith("/video/") || path.startsWith("/bangumi/play/") || path.startsWith("/festival/")
                return if (ok) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "douyin.com", "tiktok.com" -> {
                val ok = path.contains("/video/") || path.contains("/note/") ||
                    path.contains("/share/video/") || path.startsWith("/t/")
                return if (ok) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "instagram.com" -> {
                val ok = path.startsWith("/reel/") || path.startsWith("/reels/") ||
                    path.startsWith("/p/") || path.startsWith("/tv/")
                return if (ok) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "facebook.com" -> {
                val ok = path.startsWith("/reel/") || path.startsWith("/reels/") ||
                    path.startsWith("/watch") || path.contains("/videos/")
                return if (ok) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "weibo.com" -> {
                return if (path.startsWith("/tv/show/")) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "video.weibo.com" -> {
                return if (path.length > 1 || query.isNotEmpty()) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "xiaohongshu.com" -> {
                val ok = path.startsWith("/explore/") || path.startsWith("/discovery/item/")
                return if (ok) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "kuaishou.com" -> {
                val ok = path.startsWith("/short-video/") || path.startsWith("/f/")
                return if (ok) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "vimeo.com", "player.vimeo.com" -> {
                return if (VIMEO_VIDEO_RE.containsMatchIn(path)) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "twitch.tv" -> {
                val ok = path.contains("/videos/") || path.contains("/clip/")
                return if (ok) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "clips.twitch.tv" -> {
                return if (path.length > 1) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
            "reddit.com", "old.reddit.com" -> {
                return if (path.contains("/comments/")) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
        }
        if (matchesHostSet(baseHost, DEDICATED_VIDEO_HOSTS)) {
            return VideoConfidence.HIGH
        }

        // L4：路径 / 域名 / 参数启发式打分（>=2 分为 LIKELY，否则 IGNORE）
        var score = 0
        if (STRONG_VIDEO_PATH_RE.containsMatchIn(path)) {
            score += 2
        } else if (GENERIC_VIDEO_PATH_RE.containsMatchIn(path)) {
            score += 1
        }
        if (LIKELY_HOST_TOKENS.any { baseHost.contains(it) }) score += 1
        if (LIKELY_QUERY_RE.containsMatchIn(query)) score += 1
        return if (score >= 2) VideoConfidence.LIKELY else VideoConfidence.IGNORE
    }

    /** 补全协议：//host → https://host；裸域名 → https://裸域名；协议头统一小写 */
    fun normalize(url: String): String {
        val u = url.trim()
        return when {
            u.startsWith("https://", ignoreCase = true) -> "https://" + u.substring(8)
            u.startsWith("http://", ignoreCase = true) -> "http://" + u.substring(7)
            u.startsWith("//") -> "https:$u"
            looksLikeBareDomain(u) -> "https://$u"
            else -> u
        }
    }

    fun hostOf(url: String): String =
        (parseUri(normalize(url))?.host ?: "").lowercase(Locale.ROOT)

    fun baseHostOf(url: String): String = stripHostPrefix(hostOf(url))

    fun isMultiPurposeHost(host: String): Boolean {
        val h = stripHostPrefix(host.lowercase(Locale.ROOT))
        return matchesHostSet(h, MULTI_PURPOSE_HOSTS)
    }

    fun isBlacklistedHost(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT)
        return matchesHostSet(h, BLACKLIST_HOSTS)
    }

    /** 剥离追踪参数生成去重键，避免同一视频带不同 utm/spm 等参数反复弹窗，同时不误伤普通站点视频 ID 参数 */
    fun dedupKey(url: String): String = dedupKeyNormalized(normalize(url))

    private fun dedupKeyNormalized(normalizedUrl: String): String {
        val uri = parseUri(normalizedUrl) ?: return normalizedUrl.lowercase(Locale.ROOT)
        val host = (uri.host ?: "").lowercase(Locale.ROOT)
        val baseHost = stripHostPrefix(host)
        val isXHost = isXOrTwitterHost(baseHost)
        val isYouTubeHost = baseHost == "youtube.com" || baseHost.endsWith(".youtube.com") ||
            baseHost == "youtu.be"
        val path = (uri.rawPath ?: "").trimEnd('/')
        val rawQuery = uri.rawQuery
        if (rawQuery.isNullOrEmpty()) return "$host$path"

        val keptParams = rawQuery
            .split('&')
            .filter { it.isNotBlank() }
            .filterNot { kv ->
                val k = kv.substringBefore('=').lowercase(Locale.ROOT)
                k in GLOBAL_TRACKING_PARAM_KEYS ||
                    k.startsWith("utm_") ||
                    (isXHost && (k == "s" || k == "t")) ||
                    (isYouTubeHost && k == "t")
            }
            .sorted()
            .joinToString("&")
        return if (keptParams.isEmpty()) "$host$path" else "$host$path?$keptParams"
    }

    /** 容错未转义 `[ ] | { }` 等常见字符，避免 `URI(u)` 抛异常漏识别 */
    private fun parseUri(u: String): URI? {
        runCatching { return URI(u) }
        val escaped = buildString(u.length + 12) {
            for (ch in u) {
                when (ch) {
                    '[' -> append("%5B")
                    ']' -> append("%5D")
                    '|' -> append("%7C")
                    '{' -> append("%7B")
                    '}' -> append("%7D")
                    '\\' -> append("%5C")
                    '^' -> append("%5E")
                    else -> append(ch)
                }
            }
        }
        return runCatching { URI(escaped) }.getOrNull()
    }

    /**
     * 判断是否为合法裸域名（如 `example.com/v/123`），排除 `v4.4.5`、`3.14` 等版本号/小数误判。
     * 要求顶级域为至少 2 位纯字母（或 `xn--` Punycode），且不含空白与非法主机字符。
     */
    private fun looksLikeBareDomain(s: String): Boolean {
        if (s.length < 4) return false
        for (ch in s) {
            if (ch.isWhitespace()) return false
        }
        var end = s.length
        for (i in s.indices) {
            val c = s[i]
            if (c == '/' || c == '?' || c == '#') {
                end = i
                break
            }
        }
        if (end < 4) return false
        var authority = s.substring(0, end)
        val colon = authority.lastIndexOf(':')
        if (colon > 0) {
            val portPart = authority.substring(colon + 1)
            if (portPart.isEmpty() || portPart.length > 5 || !portPart.all { it in '0'..'9' }) {
                return false
            }
            authority = authority.substring(0, colon)
        }
        val lastDot = authority.lastIndexOf('.')
        if (lastDot <= 0 || lastDot >= authority.length - 2) return false
        if (authority[0] == '.' || authority.contains("..")) return false

        val tld = authority.substring(lastDot + 1)
        val validTld = if (tld.startsWith("xn--", ignoreCase = true)) {
            tld.length >= 5 && tld.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
        } else {
            tld.length >= 2 && tld.all { it in 'a'..'z' || it in 'A'..'Z' }
        }
        if (!validTld) return false

        for (i in 0 until lastDot) {
            val c = authority[i]
            if (c == '.' || c == '-' || c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c.code > 127) {
                continue
            }
            return false
        }
        return true
    }

    private fun pathExt(path: String): String? {
        val slash = path.lastIndexOf('/')
        val dot = path.lastIndexOf('.')
        if (dot <= slash || dot < 0 || dot == path.lastIndex) return null
        return path.substring(dot)
    }

    private fun matchesHostSet(host: String, set: Set<String>): Boolean {
        if (host.isEmpty()) return false
        if (host in set) return true
        var dot = host.indexOf('.')
        while (dot >= 0 && dot + 1 < host.length) {
            if (host.substring(dot + 1) in set) return true
            dot = host.indexOf('.', dot + 1)
        }
        return false
    }

    private fun isTwitterVideoHostName(host: String): Boolean =
        host == "video.twimg.com" || host.endsWith(".video.twimg.com")

    private fun trimUrlTail(raw: String): String =
        raw.trimEnd('.', ',', ';', ')', ']', '】', '」', '》', '”', '’', '。', '!', '?')

    private fun stripHostPrefix(host: String): String = when {
        host.startsWith("www.") -> host.removePrefix("www.")
        host.startsWith("mobile.") -> host.removePrefix("mobile.")
        host.startsWith("m.") && host.count { it == '.' } >= 2 -> host.removePrefix("m.")
        else -> host
    }

    /** 仅识别官方 x.com / twitter.com 主域及子域（用于 Cookie 作用域与登录态白名单） */
    fun isOfficialXOrTwitterHost(host: String?): Boolean {
        val h = host?.trim()?.trimStart('.')?.trimEnd('.')?.lowercase(Locale.ROOT).orEmpty()
        if (h.isEmpty()) return false
        return h == "x.com" || h.endsWith(".x.com") ||
            h == "twitter.com" || h.endsWith(".twitter.com")
    }

    /** 识别 X / Twitter 主域、子域及常用分享代理域（vxtwitter / fxtwitter / fixupx） */
    fun isXOrTwitterHost(host: String?): Boolean {
        val h = host?.trim()?.trimStart('.')?.trimEnd('.')?.lowercase(Locale.ROOT).orEmpty()
        if (h.isEmpty()) return false
        return isOfficialXOrTwitterHost(h) ||
            h == "vxtwitter.com" || h.endsWith(".vxtwitter.com") ||
            h == "fxtwitter.com" || h.endsWith(".fxtwitter.com") ||
            h == "fixupx.com" || h.endsWith(".fixupx.com")
    }

    internal fun isLocalHost(host: String): Boolean = NetClient.isPrivateOrLocalHost(host)

    fun kindOf(url: String): Kind {
        val u = normalize(url)
        val uri = parseUri(u)
        val host = (uri?.host ?: "").lowercase(Locale.ROOT)
        return when {
            isXOrTwitterHost(host) || host == "t.co" || host.endsWith(".t.co") -> Kind.X
            host == "t.me" || host == "telegram.me" -> Kind.TELEGRAM
            else -> {
                val path = (uri?.rawPath ?: u.substringBefore('?')).lowercase(Locale.ROOT)
                val ext = pathExt(path)
                if (ext != null && ext in DIRECT_MEDIA_EXTS) Kind.STREAM else Kind.WEB
            }
        }
    }

    fun label(kind: Kind): String = when (kind) {
        Kind.X -> "X / Twitter"
        Kind.TELEGRAM -> "Telegram"
        Kind.STREAM -> "直链 / 流媒体"
        Kind.WEB -> "通用网页"
    }

    /** 是不是可以直接丢给下载器的媒体地址（按 URI.path 判定，防止 ?token= 漏判） */
    fun isDirectMedia(url: String): Boolean {
        val u = normalize(url)
        val path = (parseUri(u)?.rawPath ?: u.substringBefore('?')).lowercase(Locale.ROOT)
        val ext = pathExt(path) ?: return false
        return ext in DIRECT_MEDIA_EXTS
    }

    /** 嗅探阶段：这些后缀值得记下来，分片类（.ts/.m4s）只记一次根地址 */
    fun sniffPriority(url: String): Int {
        val p = url.lowercase(Locale.ROOT).substringBefore('?')
        return when (pathExt(p)) {
            ".mp4", ".m4v" -> 100
            ".m3u8" -> 90
            ".mpd" -> 80
            ".webm", ".mov" -> 70
            ".ts", ".m4s" -> 10
            else -> 0
        }
    }

    /** 纯网页 HLS 站点（如 example-media.* 含镜像域名）：跳过无效 yt-dlp，直接走 HLS 嗅探通道 */
    fun isWebHlsSite(url: String): Boolean {
        val host = parseUri(normalize(url))?.host?.lowercase(Locale.ROOT) ?: return false
        return WEB_HLS_SITE_RE.matches(host)
    }

    /** 从链接路径或标题中提取干净番号/编号（如 fc2-ppv-4413473），用作兜底文件名 */
    fun extractVideoCode(text: String?): String? {
        if (text.isNullOrBlank()) return null
        return VIDEO_CODE_RE.find(text)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)
    }
}
