package com.vidsave.app.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 抓取/下载历史。X 官方不给观看记录，我们自己留一份。
 *
 * 存在 SharedPreferences 的一个 JSON 数组里，最多 [MAX_ITEMS] 条，按时间倒序。
 */
object HistoryStore {

    private const val PREF = "vidsave_history"
    private const val KEY = "items"
    private const val MAX_ITEMS = 300

    const val STATUS_NEW = "new"
    const val STATUS_DOWNLOADING = "downloading"
    const val STATUS_DONE = "done"
    const val STATUS_FAILED = "failed"

    data class Item(
        val url: String,
        val title: String,
        val pageUrl: String,
        val kind: String,
        val host: String,
        val foundAt: Long,
        val status: String,
        val fileName: String,
        val sizeBytes: Long
    ) {
        fun statusText(): String = when (status) {
            STATUS_DONE -> if (sizeBytes > 0) "已下载 · ${humanSize(sizeBytes)}" else "已下载"
            STATUS_DOWNLOADING -> "下载中…"
            STATUS_FAILED -> "失败"
            else -> "未下载"
        }

        fun timeText(): String =
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(foundAt))
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun all(context: Context): List<Item> {
        val raw = prefs(context).getString(KEY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<Item>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += Item(
                    url = o.optString("url"),
                    title = o.optString("title"),
                    pageUrl = o.optString("pageUrl"),
                    kind = o.optString("kind", "MP4"),
                    host = o.optString("host"),
                    foundAt = o.optLong("foundAt"),
                    status = o.optString("status", STATUS_NEW),
                    fileName = o.optString("fileName"),
                    sizeBytes = o.optLong("sizeBytes")
                )
            }
            out.filter { it.url.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    private fun write(context: Context, items: List<Item>) {
        val arr = JSONArray()
        items.take(MAX_ITEMS).forEach { it ->
            arr.put(
                JSONObject().apply {
                    put("url", it.url)
                    put("title", it.title)
                    put("pageUrl", it.pageUrl)
                    put("kind", it.kind)
                    put("host", it.host)
                    put("foundAt", it.foundAt)
                    put("status", it.status)
                    put("fileName", it.fileName)
                    put("sizeBytes", it.sizeBytes)
                }
            )
        }
        prefs(context).edit().putString(KEY, arr.toString()).apply()
    }

    /** 记录一条，同 URL 覆盖（保留原来的下载状态） */
    @Synchronized
    fun record(
        context: Context,
        url: String,
        title: String,
        pageUrl: String,
        kind: String,
        host: String
    ) {
        if (url.isBlank()) return
        val list = all(context).toMutableList()
        val idx = list.indexOfFirst { it.url == url }

        if (idx >= 0) {
            val old = list[idx]
            list[idx] = old.copy(
                title = title.ifBlank { old.title },
                pageUrl = pageUrl.ifBlank { old.pageUrl },
                kind = kind.ifBlank { old.kind },
                foundAt = System.currentTimeMillis()
            )
            val e = list.removeAt(idx)
            list.add(0, e)
        } else {
            list.add(
                0,
                Item(
                    url = url,
                    title = title.ifBlank { tailOf(url) },
                    pageUrl = pageUrl,
                    kind = kind,
                    host = host,
                    foundAt = System.currentTimeMillis(),
                    status = STATUS_NEW,
                    fileName = "",
                    sizeBytes = 0L
                )
            )
        }
        write(context, list)
    }

    /** 批量记录（一次读写，避免抓一堆地址时反复落盘） */
    @Synchronized
    fun recordMany(context: Context, entries: List<Item>) {
        if (entries.isEmpty()) return
        val list = all(context).toMutableList()
        val now = System.currentTimeMillis()

        for (e in entries) {
            if (e.url.isBlank()) continue
            val idx = list.indexOfFirst { it.url == e.url }
            if (idx >= 0) {
                val old = list[idx]
                list[idx] = old.copy(
                    title = e.title.ifBlank { old.title },
                    pageUrl = e.pageUrl.ifBlank { old.pageUrl },
                    kind = e.kind.ifBlank { old.kind }
                )
            } else {
                list.add(
                    0,
                    e.copy(
                        foundAt = if (e.foundAt > 0) e.foundAt else now,
                        status = STATUS_NEW,
                        fileName = "",
                        sizeBytes = 0L
                    )
                )
            }
        }
        write(context, list)
    }

    @Synchronized
    fun markStatus(
        context: Context,
        url: String,
        status: String,
        fileName: String = "",
        sizeBytes: Long = 0L
    ) {
        val list = all(context).toMutableList()
        val idx = list.indexOfFirst { it.url == url }
        if (idx < 0) {
            // 直接粘链接下载的，顺手补一条记录
            list.add(
                0,
                Item(
                    url = url,
                    title = tailOf(url),
                    pageUrl = "",
                    kind = kindOfUrl(url),
                    host = hostOf(url),
                    foundAt = System.currentTimeMillis(),
                    status = status,
                    fileName = fileName,
                    sizeBytes = sizeBytes
                )
            )
        } else {
            list[idx] = list[idx].copy(
                status = status,
                fileName = fileName.ifBlank { list[idx].fileName },
                sizeBytes = if (sizeBytes > 0) sizeBytes else list[idx].sizeBytes
            )
        }
        write(context, list)
    }

    @Synchronized
    fun delete(context: Context, url: String) {
        write(context, all(context).filterNot { it.url == url })
    }

    @Synchronized
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY).apply()
    }

    // ---------------------------------------------------------------- 小工具

    fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull().orEmpty()

    fun tailOf(url: String): String {
        val path = url.substringBefore('?')
        val tail = path.substringAfterLast('/')
        return tail.ifBlank { hostOf(url) }.take(60)
    }

    fun kindOfUrl(url: String): String {
        val p = url.lowercase(Locale.ROOT).substringBefore('?')
        return when {
            p.endsWith(".m3u8") -> "HLS"
            p.endsWith(".mpd") -> "DASH"
            p.endsWith(".webm") -> "WEBM"
            else -> "MP4"
        }
    }

    fun humanSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
        bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
