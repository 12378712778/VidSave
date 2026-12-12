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
 * v3.8.0+ 架构优化：原子内存快照 + O(1) URL / dedupKey 哈希索引，消除多线程撕裂读与高频查重线性扫描。
 */
object HistoryStore {

    private const val PREF = "vidsave_history"
    private const val KEY = "items"
    private const val MAX_ITEMS = 300

    const val STATUS_NEW = "new"
    const val STATUS_DOWNLOADING = "downloading"
    const val STATUS_DONE = "done"
    const val STATUS_FAILED = "failed"

    private val lock = Any()

    private val TIME_FMT = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    }

    /** 原子内存快照缓存：同时持有列表与 O(1) URL / dedupKey 索引，避免反复反序列化与线性查重 */
    private data class CacheSnapshot(
        val raw: String,
        val items: List<Item>,
        val byUrl: Map<String, Item>,
        val byDedupKey: Map<String, Item>
    )

    @Volatile
    private var cache: CacheSnapshot? = null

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
            TIME_FMT.get()!!.format(Date(foundAt))
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun buildIndexes(items: List<Item>): Pair<Map<String, Item>, Map<String, Item>> {
        val byUrl = HashMap<String, Item>(items.size * 2 + 8)
        val byDedup = HashMap<String, Item>(items.size * 2 + 8)
        for (item in items) {
            byUrl.putIfAbsent(item.url, item)
            byDedup.putIfAbsent(LinkParser.dedupKey(item.url), item)
            if (item.pageUrl.isNotBlank()) {
                byUrl.putIfAbsent(item.pageUrl, item)
                byDedup.putIfAbsent(LinkParser.dedupKey(item.pageUrl), item)
            }
        }
        return byUrl to byDedup
    }

    private fun snapshotLocked(context: Context): CacheSnapshot? {
        val raw = prefs(context).getString(KEY, null) ?: run {
            cache = null
            return null
        }
        val snap = cache
        if (snap != null && snap.raw == raw) return snap
        val parsed = runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<Item>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("url")
                if (u.isBlank()) continue
                out += Item(
                    url = u,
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
            out
        }.getOrDefault(emptyList())
        val (byUrl, byDedup) = buildIndexes(parsed)
        return CacheSnapshot(raw, parsed, byUrl, byDedup).also { cache = it }
    }

    fun all(context: Context): List<Item> = synchronized(lock) {
        snapshotLocked(context)?.items ?: emptyList()
    }

    /** O(1) 按 URL、pageUrl 或去追踪参数后的 dedupKey 查重/查询历史记录 */
    fun findByUrl(context: Context, url: String): Item? {
        if (url.isBlank()) return null
        return synchronized(lock) {
            val snap = snapshotLocked(context) ?: return null
            snap.byUrl[url] ?: snap.byDedupKey[LinkParser.dedupKey(url)]
        }
    }

    private fun writeLocked(context: Context, items: List<Item>) {
        val trimmed = if (items.size > MAX_ITEMS) items.subList(0, MAX_ITEMS).toList() else items.toList()
        val arr = JSONArray()
        trimmed.forEach { it ->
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
        val json = arr.toString()
        val (byUrl, byDedup) = buildIndexes(trimmed)
        // 统一在 lock 内更新内存快照与 SharedPreferences，彻底消除并发读导致的快照回滚竞态
        cache = CacheSnapshot(json, trimmed, byUrl, byDedup)
        prefs(context).edit().putString(KEY, json).apply()
    }

    /** 记录一条，同 URL 覆盖（保留原来的下载状态） */
    fun record(
        context: Context,
        url: String,
        title: String,
        pageUrl: String,
        kind: String,
        host: String
    ) {
        if (url.isBlank()) return
        synchronized(lock) {
            val list = (snapshotLocked(context)?.items ?: emptyList()).toMutableList()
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
            writeLocked(context, list)
        }
    }

    /** 批量记录（一次读写 + HashMap 索引 O(N+M)，避免抓一堆地址时反复落盘和 O(N*M) 扫描） */
    fun recordMany(context: Context, entries: List<Item>) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            val existing = (snapshotLocked(context)?.items ?: emptyList()).toMutableList()
            val indexByUrl = HashMap<String, Int>(existing.size * 2 + 16)
            existing.forEachIndexed { idx, item -> indexByUrl[item.url] = idx }
            val now = System.currentTimeMillis()
            val prepended = ArrayList<Item>()
            val prependedIndex = HashMap<String, Int>()

            for (e in entries) {
                if (e.url.isBlank()) continue
                val existingIdx = indexByUrl[e.url]
                if (existingIdx != null) {
                    val old = existing[existingIdx]
                    existing[existingIdx] = old.copy(
                        title = e.title.ifBlank { old.title },
                        pageUrl = e.pageUrl.ifBlank { old.pageUrl },
                        kind = e.kind.ifBlank { old.kind }
                    )
                } else {
                    val newIdx = prependedIndex[e.url]
                    if (newIdx != null) {
                        val old = prepended[newIdx]
                        prepended[newIdx] = old.copy(
                            title = e.title.ifBlank { old.title },
                            pageUrl = e.pageUrl.ifBlank { old.pageUrl },
                            kind = e.kind.ifBlank { old.kind }
                        )
                    } else {
                        prependedIndex[e.url] = prepended.size
                        prepended.add(
                            e.copy(
                                foundAt = if (e.foundAt > 0) e.foundAt else now,
                                status = STATUS_NEW,
                                fileName = "",
                                sizeBytes = 0L
                            )
                        )
                    }
                }
            }

            val merged = ArrayList<Item>(prepended.size + existing.size)
            for (i in prepended.lastIndex downTo 0) merged.add(prepended[i])
            merged.addAll(existing)
            writeLocked(context, merged)
        }
    }

    fun markStatus(
        context: Context,
        url: String,
        status: String,
        fileName: String = "",
        sizeBytes: Long = 0L
    ) {
        val pageUrlForTrust = synchronized(lock) {
            val list = (snapshotLocked(context)?.items ?: emptyList()).toMutableList()
            val idx = list.indexOfFirst { it.url == url }
            val existingPageUrl = if (idx >= 0) list[idx].pageUrl else ""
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
            writeLocked(context, list)
            existingPageUrl
        }
        if (status == STATUS_DONE) {
            if (pageUrlForTrust.isNotBlank()) {
                runCatching { DomainTrustStore.recordSuccess(context, pageUrlForTrust) }
            }
            runCatching { DomainTrustStore.recordSuccess(context, url) }
        }
    }

    /**
     * 把进程重启或异常中断后遗留的「下载中…」重置成「失败」，避免历史页永远卡在「排队中」点不动。
     * [activeUrls] 里的 URL 正在当前队列中运行或排队，保持不动。
     */
    fun resetStaleDownloading(context: Context, activeUrls: Set<String> = emptySet()): Int = synchronized(lock) {
        val list = snapshotLocked(context)?.items ?: emptyList()
        var changed = 0
        val updated = list.map { item ->
            if (item.status == STATUS_DOWNLOADING && item.url !in activeUrls) {
                changed++
                item.copy(status = STATUS_FAILED)
            } else {
                item
            }
        }
        if (changed > 0) writeLocked(context, updated)
        changed
    }

    fun delete(context: Context, url: String) {
        synchronized(lock) {
            val list = snapshotLocked(context)?.items ?: emptyList()
            writeLocked(context, list.filterNot { it.url == url })
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            cache = null
            prefs(context).edit().remove(KEY).apply()
        }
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
