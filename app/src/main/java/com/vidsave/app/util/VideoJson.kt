package com.vidsave.app.util

import org.json.JSONArray
import org.json.JSONObject

/**
 * X（Twitter）GraphQL 响应解析。
 *
 * 时间线接口返回的 JSON 里，每条带视频的推文都长这样：
 *   ... "video_info": { "variants": [
 *         { "bitrate": 2176000, "content_type": "video/mp4", "url": "https://video.twimg.com/..." },
 *         { "content_type": "application/x-mpegURL", "url": "...m3u8" } ] } ...
 *
 * 结构会随 X 改版变，所以这里不写死路径，直接递归找所有 video_info。
 */
object VideoJson {

    data class Hit(val url: String, val bitrate: Int)

    private const val MAX_DEPTH = 60

    fun extract(raw: String): List<Hit> {
        if (raw.isBlank() || !raw.contains("video_info")) return emptyList()

        val out = LinkedHashMap<String, Hit>()
        val trimmed = raw.trim()

        val parsed: Any? = when {
            trimmed.startsWith("{") -> runCatching { JSONObject(trimmed) }.getOrNull()
            trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
            else -> null
        }

        parsed?.let { walk(it, out, 0) }
        return out.values.toList()
    }

    private fun walk(node: Any?, out: MutableMap<String, Hit>, depth: Int) {
        if (depth > MAX_DEPTH) return

        when (node) {
            is JSONObject -> {
                val info = node.optJSONObject("video_info")
                if (info != null) parseInfo(info, out)

                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    walk(node.opt(k), out, depth + 1)
                }
            }

            is JSONArray -> {
                for (i in 0 until node.length()) {
                    walk(node.opt(i), out, depth + 1)
                }
            }
        }
    }

    private fun parseInfo(info: JSONObject, out: MutableMap<String, Hit>) {
        val variants = info.optJSONArray("variants") ?: return

        var bestUrl: String? = null
        var bestRate = -1

        for (i in 0 until variants.length()) {
            val v = variants.optJSONObject(i) ?: continue
            val url = v.optString("url")
            if (url.isBlank()) continue

            val ct = v.optString("content_type")
            val looksMp4 = ct.contains("mp4", ignoreCase = true) || url.contains(".mp4")
            if (!looksMp4) continue

            val rate = v.optInt("bitrate", 0)
            if (rate > bestRate) {
                bestRate = rate
                bestUrl = url
            }
        }

        val u = bestUrl ?: return
        if (!out.containsKey(u)) out[u] = Hit(u, bestRate)
    }
}
