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

    private val NON_VIDEO_EXTS = setOf(
        ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".bmp", ".ico", ".avif",
        ".pdf", ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx",
        ".zip", ".rar", ".7z", ".tar", ".gz", ".apk", ".ipa", ".exe", ".dmg",
        ".txt", ".md", ".json", ".xml", ".css", ".js", ".woff", ".woff2"
    )

    private val BLACKLIST_HOSTS = setOf(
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
    private val MULTI_PURPOSE_HOSTS = setOf(
        "x.com", "twitter.com", "vxtwitter.com", "fxtwitter.com", "fixupx.com",
        "t.co", "t.me", "telegram.me",
        "youtube.com", "youtu.be", "bilibili.com", "b23.tv",
        "douyin.com", "v.douyin.com", "iesdouyin.com",
        "tiktok.com", "vm.tiktok.com", "vt.tiktok.com",
        "instagram.com", "xiaohongshu.com", "xhslink.com",
        "kuaishou.com", "v.kuaishou.com", "reddit.com", "weibo.com",
        "facebook.com", "zhihu.com", "vimeo.com", "twitch.tv"
    )

    private val SHORT_VIDEO_HOSTS = setOf(
        "youtu.be", "b23.tv", "v.douyin.com", "iesdouyin.com",
        "vm.tiktok.com", "vt.tiktok.com", "xhslink.com", "t.co",
        "v.kuaishou.com", "v.redd.it"
    )

    private val DEDICATED_VIDEO_HOSTS = setOf(
        "rumble.com", "dailymotion.com", "nicovideo.jp", "acfun.cn"
    )

    private val X_STATUS_RE = Regex("""/(?:[^/]+|i)/status/\d+""", RegexOption.IGNORE_CASE)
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
    private val LIKELY_HOST_TOKENS = listOf("vod", "tube", "video", "stream", "flix", "clip")
    private val LIKELY_QUERY_RE = Regex("""(?:^|&)(?:vid|video_id|v|play)=[^&]+""", RegexOption.IGNORE_CASE)
    private val VIDEO_CONTEXT_CUES = listOf(
        "视频", "播放", "高清", "合集", "下载", "分享", "观看", "原画",
        "video", "watch", "clip", "mp4", "m3u8", "reel"
    )
    private val TRACKING_PARAM_PREFIXES = listOf("utm_")
    private val GLOBAL_TRACKING_PARAM_KEYS = setOf("spm", "fbclid", "igshid", "si", "feature")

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
        if (t.contains(".") && !t.contains(" ")) return normalize(t)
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
                if (seenKeys.add(dedupKey(cleaned))) out += cleaned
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
            when (classify(u, trustedHosts, mutedHosts)) {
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
    ): VideoConfidence {
        val u = normalize(url)
        if (!u.startsWith("http://") && !u.startsWith("https://")) return VideoConfidence.IGNORE
        val uri = runCatching { URI(u) }.getOrNull() ?: return VideoConfidence.IGNORE
        val rawHost = (uri.host ?: "").lowercase(Locale.ROOT)
        if (rawHost.isBlank() || isLocalHost(rawHost)) return VideoConfidence.IGNORE

        val baseHost = stripHostPrefix(rawHost)
        val path = (uri.rawPath ?: "").lowercase(Locale.ROOT)
        val query = (uri.rawQuery ?: "").lowercase(Locale.ROOT)

        // L1：负向一票否决
        if (NON_VIDEO_EXTS.any { path.endsWith(it) }) return VideoConfidence.IGNORE
        if ((path.isEmpty() || path == "/") && query.isEmpty()) return VideoConfidence.IGNORE
        if (isBlacklistedHost(rawHost) || isBlacklistedHost(baseHost)) return VideoConfidence.IGNORE
        if (baseHost == "zhihu.com" && (path.startsWith("/p/") || path.startsWith("/question/"))) {
            return VideoConfidence.IGNORE
        }
        if (baseHost in mutedHosts || rawHost in mutedHosts) return VideoConfidence.IGNORE

        // L2：本地历史自学习（成功下载过的小众站直接高置信秒弹）
        if (!isMultiPurposeHost(rawHost) && !isMultiPurposeHost(baseHost)) {
            if (baseHost in trustedHosts || rawHost in trustedHosts) return VideoConfidence.HIGH
        }

        // L3：强正向规则（媒体直链 / 短链白名单 / 大站精准视频路径）
        if (isDirectMedia(u) || isTwitterVideoHost(u)) return VideoConfidence.HIGH
        if ((rawHost in SHORT_VIDEO_HOSTS || baseHost in SHORT_VIDEO_HOSTS) && path.length > 1) {
            return VideoConfidence.HIGH
        }

        when (baseHost) {
            "x.com", "twitter.com", "vxtwitter.com", "fxtwitter.com", "fixupx.com" -> {
                return if (X_STATUS_RE.containsMatchIn(path)) VideoConfidence.HIGH else VideoConfidence.IGNORE
            }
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
        if (DEDICATED_VIDEO_HOSTS.any { baseHost == it || baseHost.endsWith(".$it") }) {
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
            u.contains(".") && !u.contains(" ") -> "https://$u"
            else -> u
        }
    }

    fun hostOf(url: String): String =
        runCatching { URI(normalize(url)).host ?: "" }.getOrDefault("").lowercase(Locale.ROOT)

    fun baseHostOf(url: String): String = stripHostPrefix(hostOf(url))

    fun isMultiPurposeHost(host: String): Boolean {
        val h = stripHostPrefix(host.lowercase(Locale.ROOT))
        return MULTI_PURPOSE_HOSTS.any { h == it || h.endsWith(".$it") }
    }

    fun isBlacklistedHost(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT)
        return BLACKLIST_HOSTS.any { h == it || h.endsWith(".$it") }
    }

    /** 剥离追踪参数生成去重键，避免同一视频带不同 utm/spm 等参数反复弹窗，同时不误伤普通站点视频 ID 参数 */
    fun dedupKey(url: String): String {
        val uri = runCatching { URI(normalize(url)) }.getOrNull() ?: return url.lowercase(Locale.ROOT)
        val host = (uri.host ?: "").lowercase(Locale.ROOT)
        val baseHost = stripHostPrefix(host)
        val isXHost = baseHost == "x.com" || baseHost.endsWith(".x.com") ||
            baseHost == "twitter.com" || baseHost.endsWith(".twitter.com") ||
            baseHost == "vxtwitter.com" || baseHost == "fxtwitter.com" || baseHost == "fixupx.com"
        val isYouTubeHost = baseHost == "youtube.com" || baseHost.endsWith(".youtube.com") ||
            baseHost == "youtu.be"
        val path = (uri.rawPath ?: "").trimEnd('/')
        val keptParams = (uri.rawQuery ?: "")
            .split('&')
            .filter { it.isNotBlank() }
            .filterNot { kv ->
                val k = kv.substringBefore('=').lowercase(Locale.ROOT)
                k in GLOBAL_TRACKING_PARAM_KEYS ||
                    TRACKING_PARAM_PREFIXES.any { k.startsWith(it) } ||
                    (isXHost && (k == "s" || k == "t")) ||
                    (isYouTubeHost && k == "t")
            }
            .sorted()
            .joinToString("&")
        return if (keptParams.isEmpty()) "$host$path" else "$host$path?$keptParams"
    }

    private fun trimUrlTail(raw: String): String =
        raw.trimEnd('.', ',', ';', ')', ']', '】', '」', '》', '”', '’', '。', '!', '?')

    private fun stripHostPrefix(host: String): String = when {
        host.startsWith("www.") -> host.removePrefix("www.")
        host.startsWith("mobile.") -> host.removePrefix("mobile.")
        host.startsWith("m.") && host.count { it == '.' } >= 2 -> host.removePrefix("m.")
        else -> host
    }

    private fun isLocalHost(host: String): Boolean =
        host == "localhost" || host.startsWith("127.") || host.startsWith("192.168.") ||
            host.startsWith("10.") || host.endsWith(".local")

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

    /** 是不是可以直接丢给下载器的媒体地址（按 URI.path 判定，防止 ?token= 漏判） */
    fun isDirectMedia(url: String): Boolean {
        val path = runCatching { URI(normalize(url)).rawPath ?: "" }
            .getOrDefault(url.substringBefore('?'))
            .lowercase(Locale.ROOT)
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
