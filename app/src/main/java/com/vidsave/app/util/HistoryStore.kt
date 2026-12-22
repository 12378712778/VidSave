package com.vidsave.app.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 抓取/下载历史。X 官方不给观看记录，我们自己留一份。
 *
 * v4.5.0 架构优化：
 * - 从单个 SharedPreferences 大 JSON 迁移为独立异步落盘文件 `filesDir/history_v1.json`（.tmp 原子 renameTo），
 *   首次加载自动从旧 SharedPreferences 一次性迁移，保证老用户历史零丢失。
 * - 统一 `record()` / `recordMany()` / `markStatus()` / `findByUrl()` / `delete()` 按 `LinkParser.dedupKey` 匹配，
 *   配合原子内存快照与 O(1) 哈希索引消除多线程撕裂读与重复条目。
 */
object HistoryStore {

    private const val PREF = "vidsave_history"
    private const val KEY = "items"
    private const val FILE_NAME = "history_v1.json"
    private const val MAX_ITEMS = 300

    const val STATUS_NEW = "new"
    const val STATUS_DOWNLOADING = "downloading"
    const val STATUS_DONE = "done"
    const val STATUS_FAILED = "failed"

    private val lock = Any()
    private val fileIoLock = Any()
    private val writeGen = AtomicLong(0L)
    private val pendingLegacySpCleanup = AtomicBoolean(false)
    @Volatile
    private var legacySpContext: Context? = null
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vidsave-history-io").apply { isDaemon = true }
    }

    private val TIME_FMT = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    }

    /** 原子内存快照缓存：同时持有文件路径、列表与 O(1) URL / dedupKey 索引 */
    private data class CacheSnapshot(
        val filePath: String,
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
        val sizeBytes: Long,
        val vaulted: Boolean = false
    ) {
        fun statusText(): String = when (status) {
            STATUS_DONE -> when {
                vaulted && sizeBytes > 0 -> "🔒 私密 · ${humanSize(sizeBytes)}"
                vaulted -> "🔒 私密"
                sizeBytes > 0 -> "已下载 · ${humanSize(sizeBytes)}"
                else -> "已下载"
            }
            STATUS_DOWNLOADING -> "下载中…"
            STATUS_FAILED -> "失败"
            else -> "未下载"
        }

        fun timeText(): String =
            TIME_FMT.get()!!.format(Date(foundAt))
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun storeFile(c: Context): File = File(c.filesDir, FILE_NAME)

    private fun matchesUrlOrKey(item: Item, targetUrl: String, targetKey: String): Boolean {
        if (item.url == targetUrl || LinkParser.dedupKey(item.url) == targetKey) return true
        if (item.pageUrl.isNotBlank() &&
            (item.pageUrl == targetUrl || LinkParser.dedupKey(item.pageUrl) == targetKey)
        ) {
            return true
        }
        return false
    }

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

    private fun parseItems(raw: String): List<Item> = runCatching {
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
                sizeBytes = o.optLong("sizeBytes"),
                vaulted = o.optBoolean("vaulted", false)
            )
        }
        out
    }.getOrDefault(emptyList())

    private fun serializeItems(items: List<Item>): String {
        val arr = JSONArray()
        items.forEach { it ->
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
                    if (it.vaulted) put("vaulted", true)
                }
            )
        }
        return arr.toString().replace("\\/", "/")
    }

    private fun writeFileAtomically(
        target: File,
        json: String,
        expectedGen: Long
    ): Boolean {
        return synchronized(fileIoLock) {
            if (writeGen.get() != expectedGen) return@synchronized false
            val ok = runCatching {
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, "${target.name}.tmp.${System.nanoTime()}")
                try {
                    tmp.writeText(json)
                    if (!FormatUtil.atomicMove(tmp, target)) {
                        target.writeText(json)
                    }
                } finally {
                    if (tmp.exists()) runCatching { tmp.delete() }
                }
            }.isSuccess
            if (ok) {
                if (pendingLegacySpCleanup.compareAndSet(true, false)) {
                    legacySpContext?.let { ctx ->
                        runCatching { prefs(ctx).edit().remove(KEY).apply() }
                    }
                }
            }
            ok
        }
    }

    private fun snapshotLocked(context: Context): CacheSnapshot {
        val file = storeFile(context)
        val path = file.absolutePath
        val snap = cache
        if (snap != null && snap.filePath == path) return snap

        val loaded: List<Item> = if (file.isFile && file.length() > 0L) {
            val raw = synchronized(fileIoLock) {
                runCatching { file.readText() }.getOrNull()
            }
            if (!raw.isNullOrBlank()) parseItems(raw) else emptyList()
        } else {
            // 一次性从旧 SharedPreferences 迁移到独立文件：仅在异步落盘成功后才删除旧键，失败保留以便下次重试
            val legacyRaw = prefs(context).getString(KEY, null)
            if (!legacyRaw.isNullOrBlank()) {
                val migrated = parseItems(legacyRaw)
                val trimmed = if (migrated.size > MAX_ITEMS) migrated.subList(0, MAX_ITEMS).toList() else migrated
                val json = serializeItems(trimmed)
                val gen = writeGen.incrementAndGet()
                val appCtx = context.applicationContext ?: context
                legacySpContext = appCtx
                pendingLegacySpCleanup.set(true)
                ioExecutor.execute {
                    writeFileAtomically(file, json, gen)
                }
                trimmed
            } else {
                emptyList()
            }
        }

        val (byUrl, byDedup) = buildIndexes(loaded)
        return CacheSnapshot(path, loaded, byUrl, byDedup).also { cache = it }
    }

    fun all(context: Context): List<Item> = synchronized(lock) {
        snapshotLocked(context).items
    }

    /** O(1) 按 dedupKey 或原始 URL / pageUrl 查重与查询历史记录 */
    fun findByUrl(context: Context, url: String): Item? {
        if (url.isBlank()) return null
        val key = LinkParser.dedupKey(url)
        return synchronized(lock) {
            val snap = snapshotLocked(context)
            snap.byDedupKey[key] ?: snap.byUrl[url]
        }
    }

    private fun writeLocked(context: Context, items: List<Item>) {
        val trimmed = if (items.size > MAX_ITEMS) items.subList(0, MAX_ITEMS).toList() else items.toList()
        val file = storeFile(context)
        val (byUrl, byDedup) = buildIndexes(trimmed)
        cache = CacheSnapshot(file.absolutePath, trimmed, byUrl, byDedup)

        val json = serializeItems(trimmed)
        val gen = writeGen.incrementAndGet()
        ioExecutor.execute { writeFileAtomically(file, json, gen) }
    }

    /** 记录一条，按 dedupKey（含 pageUrl 口径对齐）去重覆盖并提到最前（保留原来的下载状态） */
    fun record(
        context: Context,
        url: String,
        title: String,
        pageUrl: String,
        kind: String,
        host: String
    ) {
        if (url.isBlank()) return
        val targetKey = LinkParser.dedupKey(url)
        val pageKey = if (pageUrl.isNotBlank()) LinkParser.dedupKey(pageUrl) else ""
        synchronized(lock) {
            val list = snapshotLocked(context).items.toMutableList()
            val idx = list.indexOfFirst { item ->
                matchesUrlOrKey(item, url, targetKey) ||
                    (pageUrl.isNotBlank() && matchesUrlOrKey(item, pageUrl, pageKey))
            }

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

    /** 批量记录（一次读写 + HashMap 按 dedupKey 索引 O(N+M)，与 byDedupKey 口径对齐，兼容 pageUrl） */
    fun recordMany(context: Context, entries: List<Item>) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            val existing = snapshotLocked(context).items.toMutableList()
            val indexByKey = HashMap<String, Int>(existing.size * 2 + 16)
            existing.forEachIndexed { idx, item ->
                indexByKey.putIfAbsent(LinkParser.dedupKey(item.url), idx)
                if (item.pageUrl.isNotBlank()) {
                    indexByKey.putIfAbsent(LinkParser.dedupKey(item.pageUrl), idx)
                }
            }
            val now = System.currentTimeMillis()
            val prepended = ArrayList<Item>()
            val prependedIndex = HashMap<String, Int>()

            for (e in entries) {
                if (e.url.isBlank()) continue
                val key = LinkParser.dedupKey(e.url)
                val pageKey = if (e.pageUrl.isNotBlank()) LinkParser.dedupKey(e.pageUrl) else null
                val existingIdx = indexByKey[key] ?: pageKey?.let { indexByKey[it] }
                if (existingIdx != null) {
                    val old = existing[existingIdx]
                    existing[existingIdx] = old.copy(
                        title = e.title.ifBlank { old.title },
                        pageUrl = e.pageUrl.ifBlank { old.pageUrl },
                        kind = e.kind.ifBlank { old.kind }
                    )
                    indexByKey.putIfAbsent(key, existingIdx)
                    if (pageKey != null) indexByKey.putIfAbsent(pageKey, existingIdx)
                } else {
                    val newIdx = prependedIndex[key] ?: pageKey?.let { prependedIndex[it] }
                    if (newIdx != null) {
                        val old = prepended[newIdx]
                        prepended[newIdx] = old.copy(
                            title = e.title.ifBlank { old.title },
                            pageUrl = e.pageUrl.ifBlank { old.pageUrl },
                            kind = e.kind.ifBlank { old.kind }
                        )
                        prependedIndex.putIfAbsent(key, newIdx)
                        if (pageKey != null) prependedIndex.putIfAbsent(pageKey, newIdx)
                    } else {
                        val prepIdx = prepended.size
                        prependedIndex.putIfAbsent(key, prepIdx)
                        if (pageKey != null) {
                            prependedIndex.putIfAbsent(pageKey, prepIdx)
                        }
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
        sizeBytes: Long = 0L,
        title: String = "",
        pageUrl: String = "",
        vaulted: Boolean = false
    ) {
        if (url.isBlank()) return
        val cleanPage = pageUrl.trim()
        val targetKey = LinkParser.dedupKey(url)
        val pageKey = if (cleanPage.isNotBlank()) LinkParser.dedupKey(cleanPage) else ""
        val pageUrlForTrust = synchronized(lock) {
            val list = snapshotLocked(context).items.toMutableList()
            var idx = list.indexOfFirst { item -> matchesUrlOrKey(item, url, targetKey) }
            if (idx < 0 && cleanPage.isNotBlank()) {
                // 仅当已有条目是页面级占位（而非另一条直链媒体）时才按 pageUrl 回退匹配，避免同页多视频互相覆盖
                idx = list.indexOfFirst { item ->
                    (item.pageUrl.isBlank() || item.url == item.pageUrl) &&
                        matchesUrlOrKey(item, cleanPage, pageKey)
                }
            }
            val existingPageUrl = if (idx >= 0) list[idx].pageUrl else cleanPage
            val safeFileName = if (vaulted) "" else fileName
            if (idx < 0) {
                // 直接粘链接或私密下载的，补一条历史记录（私密模式不写入真实本地文件名）
                list.add(
                    0,
                    Item(
                        url = url,
                        title = title.ifBlank { tailOf(url) },
                        pageUrl = cleanPage,
                        kind = kindOfUrl(url),
                        host = hostOf(url),
                        foundAt = System.currentTimeMillis(),
                        status = status,
                        fileName = safeFileName,
                        sizeBytes = sizeBytes,
                        vaulted = vaulted
                    )
                )
            } else {
                val old = list[idx]
                val nextVaulted = if (status == STATUS_DONE) vaulted else (vaulted || old.vaulted)
                list[idx] = old.copy(
                    title = if (old.title.isBlank() && title.isNotBlank()) title else old.title,
                    pageUrl = if (old.pageUrl.isBlank() && cleanPage.isNotBlank()) cleanPage else old.pageUrl,
                    status = status,
                    fileName = if (nextVaulted) "" else safeFileName.ifBlank { old.fileName },
                    sizeBytes = if (sizeBytes > 0) sizeBytes else old.sizeBytes,
                    vaulted = nextVaulted
                )
            }
            writeLocked(context, list)
            existingPageUrl
        }
        if (status == STATUS_DONE && !vaulted) {
            if (pageUrlForTrust.isNotBlank()) {
                runCatching { DomainTrustStore.recordSuccess(context, pageUrlForTrust) }
            }
            runCatching { DomainTrustStore.recordSuccess(context, url) }
        }
    }

    /**
     * 仅当历史表中已经存在匹配 [url]（或非空 [pageUrl]）的记录时才更新其状态并返回 true；
     * 若不存在则什么也不做直接返回 false（绝不新建条目，也不泄露私密文件名）。
     */
    fun markStatusIfExists(
        context: Context,
        url: String,
        status: String,
        pageUrl: String? = null,
        fileName: String? = null,
        sizeBytes: Long? = null
    ): Boolean {
        val cleanUrl = url.trim()
        val cleanPage = pageUrl?.trim().orEmpty()
        if (cleanUrl.isBlank() && cleanPage.isBlank()) return false
        val targetKey = if (cleanUrl.isNotBlank()) LinkParser.dedupKey(cleanUrl) else ""
        val pageKey = if (cleanPage.isNotBlank()) LinkParser.dedupKey(cleanPage) else ""
        val matchedPageUrl = synchronized(lock) {
            val list = snapshotLocked(context).items.toMutableList()
            val idx = list.indexOfFirst { item ->
                (cleanUrl.isNotBlank() && matchesUrlOrKey(item, cleanUrl, targetKey)) ||
                    (cleanPage.isNotBlank() && matchesUrlOrKey(item, cleanPage, pageKey))
            }
            if (idx < 0) return@synchronized null
            val old = list[idx]
            list[idx] = old.copy(
                status = status,
                fileName = fileName?.takeIf { it.isNotBlank() } ?: old.fileName,
                sizeBytes = sizeBytes?.takeIf { it > 0L } ?: old.sizeBytes
            )
            writeLocked(context, list)
            old.pageUrl
        } ?: return false

        if (status == STATUS_DONE) {
            val trustPage = matchedPageUrl.ifBlank { cleanPage }
            if (trustPage.isNotBlank()) {
                runCatching { DomainTrustStore.recordSuccess(context, trustPage) }
            }
            if (cleanUrl.isNotBlank()) {
                runCatching { DomainTrustStore.recordSuccess(context, cleanUrl) }
            }
        }
        return true
    }

    /**
     * 把进程重启或异常中断后遗留的「下载中…」重置成「失败」，避免历史页永远卡在「排队中」点不动。
     * [activeUrls] 里的 URL 正在当前队列中运行、排队或待恢复，保持不动。
     */
    fun resetStaleDownloading(context: Context, activeUrls: Set<String> = emptySet()): Int = synchronized(lock) {
        val list = snapshotLocked(context).items
        val activeKeys = activeUrls.mapTo(HashSet(activeUrls.size * 2 + 4)) { LinkParser.dedupKey(it) }
        var changed = 0
        val updated = list.map { item ->
            val isActive = item.url in activeUrls ||
                LinkParser.dedupKey(item.url) in activeKeys ||
                (item.pageUrl.isNotBlank() &&
                    (item.pageUrl in activeUrls || LinkParser.dedupKey(item.pageUrl) in activeKeys))
            if (item.status == STATUS_DOWNLOADING && !isActive) {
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
        if (url.isBlank()) return
        val targetKey = LinkParser.dedupKey(url)
        synchronized(lock) {
            val list = snapshotLocked(context).items
            writeLocked(context, list.filterNot { matchesUrlOrKey(it, url, targetKey) })
        }
    }

    /** 批量删除指定 URL 集合的历史条目（按 dedupKey 匹配，一次原子落盘），返回实际删除条数 */
    fun deleteMany(context: Context, urls: Collection<String>): Int {
        val targets = urls.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
        if (targets.isEmpty()) return 0
        val targetSet = targets.toHashSet()
        val targetKeys = targets.mapTo(HashSet(targets.size * 2 + 4)) { LinkParser.dedupKey(it) }
        return synchronized(lock) {
            val list = snapshotLocked(context).items
            val kept = list.filterNot { item ->
                item.url in targetSet ||
                    LinkParser.dedupKey(item.url) in targetKeys ||
                    (item.pageUrl.isNotBlank() &&
                        (item.pageUrl in targetSet || LinkParser.dedupKey(item.pageUrl) in targetKeys))
            }
            val removed = list.size - kept.size
            if (removed > 0) {
                writeLocked(context, kept)
            }
            removed
        }
    }

    fun clear(context: Context) {
        val file = storeFile(context)
        val myGen = synchronized(lock) {
            pendingLegacySpCleanup.set(false)
            cache = CacheSnapshot(file.absolutePath, emptyList(), emptyMap(), emptyMap())
            prefs(context).edit().remove(KEY).apply()
            writeGen.incrementAndGet()
        }
        ioExecutor.execute {
            synchronized(fileIoLock) {
                if (myGen == writeGen.get()) {
                    runCatching { if (file.exists()) file.delete() }
                }
            }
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

    fun humanSize(bytes: Long): String = FormatUtil.humanSize(bytes)
}
