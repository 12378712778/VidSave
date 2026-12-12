package com.vidsave.app.util

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 私密空间的存储层。
 *
 * 文件原样落在 `getExternalFilesDir/vault/`，这是**应用专属外部目录**：
 * Android 11+ 其他应用（含文件管理器、相册）连列目录都做不到，卸载应用才会被清掉。
 * 文件名换成随机 id，从名字看不出内容。
 *
 * v2.0.0 起不再加密 —— 目的是「藏起来」而不是「抗取证」。
 * 好处是导入是纯 rename（瞬间完成）、播放零解密。
 * 早期版本加密过的文件仍然能播能导出（[Item.encrypted] = true，走解密路径）。
 */
object VaultStore {

    private const val TAG = "VidSave"
    private const val PREF = "vidsave_vault_items"
    private const val KEY = "items"
    private const val HLS_CACHE_PREFIX = ".hls_cache_"
    private const val HLS_CACHE_TTL_MS = 30_000L

    private val TIME_FMT = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    }

    private val FRAGMENT_RE = Regex("""\.f\d+\.""")
    private val SANITIZE_RE = Regex("[\\\\/:*?\"<>|]")

    /** 原子内存快照缓存：避免多线程预热与列表读取时出现撕裂读或重复解析 JSON */
    private data class CacheSnapshot(val raw: String, val items: List<Item>, val byId: Map<String, Item> = items.associateBy { it.id })

    @Volatile
    private var cache: CacheSnapshot? = null

    /** 进程级文件索引 + 目录时间戳缓存：dataFile() O(1) 命中，消除 O(N^2) listFiles() 扫描 */
    private val fileIndex = ConcurrentHashMap<String, File>()
    private val fileIndexLock = Any()
    @Volatile
    private var fileIndexDirPath: String = ""
    @Volatile
    private var fileIndexDirMtime: Long = -1L

    /** HLS 断点缓存体积 30s TTL 内存缓存 */
    @Volatile
    private var cachedHlsBytes: Long = -1L
    @Volatile
    private var cachedHlsAtMs: Long = 0L
    @Volatile
    private var cachedHlsBasePath: String = ""

    data class Item(
        val id: String,
        val name: String,
        val sizeBytes: Long,
        val addedAt: Long,
        val mime: String,
        val ext: String = "",
        /** 老版本加密过的文件。新导入的都是 false */
        val encrypted: Boolean = false,
        /** 视频时长（毫秒）；-1 表示未探测，0 表示探测失败/无时长 */
        val durationMs: Long = -1L,
        /** 星标收藏（置顶显示，支持只看收藏） */
        val starred: Boolean = false
    ) {
        fun sizeText(): String = HistoryStore.humanSize(sizeBytes)

        fun timeText(): String =
            TIME_FMT.get()!!.format(Date(addedAt))

        fun durationText(): String = formatDuration(durationMs)
    }

    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return ""
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    // ---------------------------------------------------------------- 路径

    fun dir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "vault").apply { mkdirs() }

    /** 老格式解密出来的临时文件放这里 */
    fun tmpDir(context: Context): File =
        File(context.cacheDir, "vault_tmp").apply { mkdirs() }

    /** 列表缩略图磁盘缓存目录（避免每次重进私密空间重复解码视频帧） */
    fun thumbDir(context: Context): File =
        File(context.cacheDir, "vault_thumbs").apply { mkdirs() }

    fun thumbFile(context: Context, id: String): File =
        File(thumbDir(context), "$id.jpg")

    private fun isJunkVaultFile(name: String): Boolean =
        name.endsWith(".part") ||
            name.endsWith(".ytdl") ||
            name.endsWith(".temp") ||
            name.endsWith(".meta") ||
            name.endsWith(".hls_tmp.ts")

    private fun refreshFileIndexIfNeeded(d: File) {
        val path = d.absolutePath
        val mtime = d.lastModified()
        if (fileIndexDirPath == path && fileIndexDirMtime == mtime && fileIndexDirMtime >= 0L) return
        synchronized(fileIndexLock) {
            val freshMtime = d.lastModified()
            if (fileIndexDirPath == path && fileIndexDirMtime == freshMtime && fileIndexDirMtime >= 0L) return
            val freshMap = HashMap<String, File>()
            runCatching {
                d.listFiles()?.forEach { f ->
                    if (!f.isFile) return@forEach
                    val name = f.name
                    if (name.startsWith(".") || isJunkVaultFile(name) || FRAGMENT_RE.containsMatchIn(name)) {
                        return@forEach
                    }
                    val dot = name.indexOf('.')
                    if (dot > 0) {
                        val id = name.substring(0, dot)
                        val prev = freshMap[id]
                        if (prev == null || prev.extension.equals("vse", ignoreCase = true)) {
                            freshMap[id] = f
                        }
                    }
                }
            }
            fileIndex.clear()
            fileIndex.putAll(freshMap)
            fileIndexDirPath = path
            fileIndexDirMtime = freshMtime
        }
    }

    /**
     * 实际数据文件。
     *
     * 注意不能只按元数据拼路径 —— 老记录没有 [Item.ext] / [Item.encrypted] 字段，
     * 解析时会默认成「加密遗留」，拼出 `<id>.vse` 但实际文件是 `<id>.mp4`。
     * 优先 O(1) 命中进程级 [fileIndex] 与预期路径，未命中再按目录时间戳懒刷新一次索引。
     */
    fun dataFile(context: Context, item: Item): File {
        val d = dir(context)
        fileIndex[item.id]?.takeIf { it.isFile }?.let { return it }

        val suffix = if (item.encrypted) "vse" else item.ext.ifBlank { "bin" }
        val expected = File(d, "${item.id}.$suffix")
        if (expected.isFile) {
            fileIndex[item.id] = expected
            return expected
        }

        // 元数据不准时兜底：按目录时间戳增量刷新一次索引，O(1) 命中
        refreshFileIndexIfNeeded(d)
        fileIndex[item.id]?.takeIf { it.isFile }?.let { return it }
        return expected
    }

    /** 文件头是不是常见媒体容器（MP4/MOV/fMP4 / MKV/WebM / MPEG-TS/M2TS / FLV / Ogg / RIFF/AVI） */
    private fun looksLikeMedia(file: File): Boolean {
        if (!file.isFile || file.length() < 12) return false
        return runCatching {
            java.io.FileInputStream(file).use { fis ->
                val head = ByteArray(564)
                var n = 0
                while (n < head.size) {
                    val r = fis.read(head, n, head.size - n)
                    if (r <= 0) break
                    n += r
                }
                if (n < 8) return@use false

                fun u(i: Int): Int = head[i].toInt() and 0xFF

                // 显式排除 VSE2 加密头，避免密文偶发命中媒体魔数
                if (u(0) == 'V'.code && u(1) == 'S'.code && u(2) == 'E'.code && u(3) == '2'.code) {
                    return@use false
                }

                // mp4 / mov / fMP4 变体顶级 box：偏移 4 处
                val box = String(head, 4, 4, Charsets.US_ASCII)
                if (box == "ftyp" || box == "moov" || box == "mdat" || box == "wide" ||
                    box == "free" || box == "skip" || box == "styp" || box == "moof"
                ) {
                    return@use true
                }

                // mkv / webm：开头的 EBML 魔数 0x1A45DFA3
                if (u(0) == 0x1A && u(1) == 0x45 && u(2) == 0xDF && u(3) == 0xA3) {
                    return@use true
                }

                // MPEG-TS (188 字节同步包) / M2TS (192 字节同步包)
                if (u(0) == 0x47 && (n < 189 || u(188) == 0x47) && (n < 377 || u(376) == 0x47)) {
                    return@use true
                }
                if (n >= 197 && u(4) == 0x47 && u(196) == 0x47 && (n < 389 || u(388) == 0x47)) {
                    return@use true
                }

                // FLV (46 4C 56)
                if (u(0) == 0x46 && u(1) == 0x4C && u(2) == 0x56) {
                    return@use true
                }

                // Ogg (4F 67 67 53)
                if (u(0) == 0x4F && u(1) == 0x67 && u(2) == 0x67 && u(3) == 0x53) {
                    return@use true
                }

                // RIFF / AVI (52 49 46 46)
                u(0) == 0x52 && u(1) == 0x49 && u(2) == 0x46 && u(3) == 0x46
            }
        }.getOrDefault(false)
    }

    /** 探测明文视频时长（毫秒）；失败返回 0L，避免反复探测 */
    fun probeDurationMs(file: File): Long {
        if (!looksLikeMedia(file)) return 0L
        var mmr: MediaMetadataRetriever? = null
        return try {
            mmr = MediaMetadataRetriever()
            mmr.setDataSource(file.absolutePath)
            val d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (d > 0L) d else 0L
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { mmr?.release() }
        }
    }

    // ---------------------------------------------------------------- 元数据

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun all(context: Context): List<Item> {
        val raw = prefs(context).getString(KEY, null) ?: return emptyList()
        val snap = cache
        if (snap != null && snap.raw == raw) return snap.items
        val parsed = runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<Item>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                val ext = o.optString("ext", "")
                // 老记录没有 ext/encrypted 字段，一律视为加密遗留
                val encrypted = o.optBoolean("encrypted", ext.isBlank())
                val durationMs = o.optLong("durationMs", -1L)
                out += Item(
                    id = id,
                    name = o.optString("name"),
                    sizeBytes = o.optLong("sizeBytes"),
                    addedAt = o.optLong("addedAt"),
                    mime = o.optString("mime", "video/mp4"),
                    ext = ext,
                    encrypted = encrypted,
                    durationMs = durationMs,
                    starred = o.optBoolean("starred", false)
                )
            }
            out.sortedByDescending { it.addedAt }
        }.getOrDefault(emptyList())
        cache = CacheSnapshot(raw, parsed)
        return parsed
    }

    private fun write(context: Context, items: List<Item>) {
        val sorted = items.sortedByDescending { it.addedAt }
        val arr = JSONArray()
        sorted.forEach { it ->
            arr.put(
                JSONObject().apply {
                    put("id", it.id)
                    put("name", it.name)
                    put("sizeBytes", it.sizeBytes)
                    put("addedAt", it.addedAt)
                    put("mime", it.mime)
                    put("ext", it.ext)
                    put("encrypted", it.encrypted)
                    if (it.durationMs >= 0L) put("durationMs", it.durationMs)
                    if (it.starred) put("starred", true)
                }
            )
        }
        val json = arr.toString()
        cache = CacheSnapshot(json, sorted)
        prefs(context).edit().putString(KEY, json).apply()
    }

    @Synchronized
    private fun add(context: Context, item: Item) {
        write(context, listOf(item) + all(context).filterNot { it.id == item.id })
    }

    /** O(1) 按 id 查找条目（命中内存快照哈希表，避免线性扫描） */
    fun findById(context: Context, id: String): Item? {
        if (id.isBlank()) return null
        val list = all(context)
        val snap = cache
        if (snap != null && snap.items === list) return snap.byId[id]
        return list.firstOrNull { it.id == id }
    }

    fun totalSize(context: Context): Long = all(context).sumOf { it.sizeBytes }

    // ---------------------------------------------------------------- 操作

    fun newId(): String = UUID.randomUUID().toString().replace("-", "")

    /**
     * 文件已经躺在私密目录里时，只做登记、不搬动。
     *
     * 这是「直接下到私密空间」的关键：yt-dlp 的 -o 直接指向 vault 目录，
     * 下完这里登记一下就算入库，中间没有任何可能失败的搬运环节。
     * 耗时 IO 探测（probeDurationMs）放在锁外，避免阻塞并发元数据的读写。
     */
    fun register(context: Context, id: String, file: File, displayName: String): Item {
        val durationMs = probeDurationMs(file)
        val item = Item(
            id = id,
            name = displayName.ifBlank { file.name },
            sizeBytes = file.length(),
            addedAt = System.currentTimeMillis(),
            mime = MediaExport.mimeOf(file),
            ext = file.extension.lowercase(Locale.ROOT).ifBlank { "mp4" },
            encrypted = false,
            durationMs = durationMs
        )
        if (file.isFile) fileIndex[id] = file
        add(context, item)
        return item
    }

    /** 批量登记已落盘的私密视频（单次原子落盘，避免多选导入重复序列化） */
    @Synchronized
    fun registerMany(context: Context, items: List<Item>) {
        if (items.isEmpty()) return
        val d = dir(context)
        for (item in items) {
            val suffix = if (item.encrypted) "vse" else item.ext.ifBlank { "bin" }
            val f = File(d, "${item.id}.$suffix")
            if (f.isFile) fileIndex[item.id] = f
        }
        val incomingIds = items.mapTo(HashSet(items.size)) { it.id }
        write(context, items + all(context).filterNot { it.id in incomingIds })
    }

    /** 回填单条记录的时长（供旧记录懒加载或播放器就绪时补齐） */
    @Synchronized
    fun updateDuration(context: Context, id: String, durationMs: Long): Boolean {
        if (id.isBlank() || durationMs < 0L) return false
        val list = all(context)
        var changed = false
        val updated = list.map {
            if (it.id == id && it.durationMs != durationMs) {
                changed = true
                it.copy(durationMs = durationMs)
            } else {
                it
            }
        }
        if (changed) write(context, updated)
        return changed
    }

    /** 批量回填视频时长（单次原子落盘，替代逐条重写 JSON） */
    @Synchronized
    fun updateDurationsMany(context: Context, durations: Map<String, Long>): Int {
        if (durations.isEmpty()) return 0
        val list = all(context)
        var changedCount = 0
        val updated = list.map {
            val dur = durations[it.id]
            if (dur != null && dur >= 0L && it.durationMs != dur) {
                changedCount++
                it.copy(durationMs = dur)
            } else {
                it
            }
        }
        if (changedCount > 0) write(context, updated)
        return changedCount
    }


    /** 切换星标收藏状态，返回切换后的新状态 */
    @Synchronized
    fun toggleStar(context: Context, id: String): Boolean {
        if (id.isBlank()) return false
        val list = all(context)
        var newState = false
        var changed = false
        val updated = list.map {
            if (it.id == id) {
                changed = true
                newState = !it.starred
                it.copy(starred = newState)
            } else {
                it
            }
        }
        if (changed) write(context, updated)
        return newState
    }

    /** 批量设置星标收藏状态（单次原子落盘） */
    @Synchronized
    fun setStarredMany(context: Context, ids: Set<String>, starred: Boolean): Int {
        if (ids.isEmpty()) return 0
        val list = all(context)
        var changedCount = 0
        val updated = list.map {
            if (it.id in ids && it.starred != starred) {
                changedCount++
                it.copy(starred = starred)
            } else {
                it
            }
        }
        if (changedCount > 0) write(context, updated)
        return changedCount
    }

    /** 重命名私密空间条目的显示名称（清洗非法路径字符，不改动底层随机文件名） */
    @Synchronized
    fun rename(context: Context, id: String, newName: String): Boolean {
        val cleaned = newName.trim().replace(SANITIZE_RE, "_").trim()
        if (id.isBlank() || cleaned.isEmpty()) return false
        val list = all(context)
        var changed = false
        var targetItem: Item? = null
        val updated = list.map {
            if (it.id == id) {
                changed = true
                it.copy(name = cleaned).also { renamed -> targetItem = renamed }
            } else {
                it
            }
        }
        if (changed) {
            write(context, updated)
            val existing = fileIndex[id]
            if (existing == null || !existing.isFile) {
                fileIndex.remove(id)
                targetItem?.let { dataFile(context, it) }
            }
        }
        return changed
    }

    /** 清掉下载中断留下的碎片（.part / .ytdl / .temp / .hls_tmp.ts / 僵尸空文件 / yt-dlp 的 .f137.mp4 中间片） */
    fun cleanPartials(context: Context, keepIds: Set<String> = emptySet()) {
        val now = System.currentTimeMillis()
        val zeroByteGraceMs = 5 * 60_000L
        var deletedAny = false
        runCatching {
            dir(context).listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val name = f.name
                if (keepIds.isNotEmpty() && keepIds.any { id -> id.isNotBlank() && name.startsWith("$id.") }) {
                    return@forEach
                }
                val staleEmpty = f.length() == 0L && (now - f.lastModified() > zeroByteGraceMs)
                val junk = name.endsWith(".part") ||
                    name.endsWith(".ytdl") ||
                    name.endsWith(".temp") ||
                    name.endsWith(".hls_tmp.ts") ||
                    staleEmpty ||
                    FRAGMENT_RE.containsMatchIn(name)
                if (junk && runCatching { f.delete() }.getOrDefault(false)) {
                    deletedAny = true
                }
            }
        }
        if (deletedAny) {
            fileIndexDirMtime = -1L
        }
    }

    // ---------------------------------------------------------------- HLS 断点缓存统计与清理

    private fun hlsCacheDirs(context: Context): List<File> {
        val found = ArrayList<File>()
        runCatching {
            dir(context).listFiles()?.forEach { f ->
                if (f.isDirectory && f.name.startsWith(HLS_CACHE_PREFIX)) {
                    found += f
                }
            }
        }
        runCatching {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            val workDir = File(base, "work")
            if (workDir.isDirectory) {
                workDir.listFiles()?.forEach { child ->
                    if (!child.isDirectory) return@forEach
                    if (child.name.startsWith(HLS_CACHE_PREFIX)) {
                        found += child
                    } else {
                        child.listFiles()?.forEach { grand ->
                            if (grand.isDirectory && grand.name.startsWith(HLS_CACHE_PREFIX)) {
                                found += grand
                            }
                        }
                    }
                }
            }
        }
        return found
    }

    private fun dirSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var sum = 0L
        dir.listFiles()?.forEach { f ->
            sum += if (f.isDirectory) dirSizeBytes(f) else f.length()
        }
        return sum
    }

    /** 统计当前所有 `.hls_cache_*` 断点缓存目录占用的总字节数（30 秒 TTL 内存缓存） */
    fun hlsCacheSizeBytes(context: Context): Long {
        val basePath = dir(context).absolutePath
        val now = System.currentTimeMillis()
        val cached = cachedHlsBytes
        if (cached >= 0L && cachedHlsBasePath == basePath && now - cachedHlsAtMs < HLS_CACHE_TTL_MS) {
            return cached
        }
        val computed = hlsCacheDirs(context).sumOf { dirSizeBytes(it) }
        cachedHlsBasePath = basePath
        cachedHlsBytes = computed
        cachedHlsAtMs = System.currentTimeMillis()
        return computed
    }

    /** 一键清理所有 `.hls_cache_*` 断点缓存目录，返回释放的字节数并立即失效体积缓存 */
    fun clearHlsCache(context: Context): Long {
        var freed = 0L
        hlsCacheDirs(context).forEach { d ->
            val sz = dirSizeBytes(d)
            if (runCatching { d.deleteRecursively() }.getOrDefault(false)) {
                freed += sz
            }
        }
        cachedHlsBytes = -1L
        cachedHlsAtMs = 0L
        cachedHlsBasePath = ""
        return freed
    }

    /**
     * 把文件收进私密空间。
     *
     * 新旧两版并存：老调用方（还带着加密流程的）走 [importEncrypted]，
     * 现在的默认路径是直接搬文件 —— 同分区 rename，毫秒级。
     */
    suspend fun importFile(
        context: Context,
        src: File,
        displayName: String = ""
    ): Item? = withContext(Dispatchers.IO) {
        if (!src.isFile || src.length() == 0L) return@withContext null

        val id = UUID.randomUUID().toString().replace("-", "")
        val ext = src.extension.lowercase(Locale.ROOT).ifBlank { "mp4" }
        val dst = File(dir(context), "$id.$ext")

        val moved = moveInto(src, dst)
        if (!moved) {
            Log.e(TAG, "vault import failed: ${src.name}")
            return@withContext null
        }

        val item = Item(
            id = id,
            name = displayName.ifBlank { src.name },
            sizeBytes = dst.length(),
            addedAt = System.currentTimeMillis(),
            mime = MediaExport.mimeOf(dst),
            ext = ext,
            encrypted = false,
            durationMs = probeDurationMs(dst)
        )
        fileIndex[id] = dst
        add(context, item)
        item
    }

    private fun moveInto(src: File, dst: File): Boolean {
        val parent = dst.parentFile
        if (parent != null) {
            if (!parent.isDirectory && !parent.mkdirs()) {
                Log.e(TAG, "vault: 创建目录失败 $parent")
                return false
            }
            if (!parent.canWrite()) {
                Log.e(TAG, "vault: 目录不可写 $parent")
                return false
            }
        }

        runCatching { if (dst.exists()) dst.delete() }

        // 同一分区走 rename，瞬间完成
        if (runCatching { src.renameTo(dst) }.getOrDefault(false)) return true

        Log.w(TAG, "vault: rename 失败，改用复制 $src -> $dst")
        return runCatching {
            MediaExport.copyFileZeroCopy(src, dst)
            src.delete()
            true
        }.onFailure {
            Log.e(TAG, "vault: 复制也失败了（空间不足？）", it)
            runCatching { dst.delete() }
        }.getOrDefault(false)
    }

    /**
     * 播放用路径。**按文件内容判断，不信元数据** ——
     * 元数据可能因为版本迁移标错，但文件头不会撒谎。
     *
     * @return 明文媒体文件路径；需要解密（分块或整块）则返回 null
     */
    fun playablePath(context: Context, item: Item): String? {
        val f = dataFile(context, item)
        if (!f.isFile || f.length() == 0L) return null
        if (VaultChunked.isChunked(f)) return null
        return if (looksLikeMedia(f)) f.absolutePath else null
    }

    /** 分块加密文件的流式数据源（VSE2 才支持） */
    fun openMediaSource(context: Context, item: Item): VaultChunked.MediaSource? {
        val f = dataFile(context, item)
        if (!f.isFile) return null
        val header = VaultChunked.openHeader(f) ?: return null
        return runCatching { VaultChunked.MediaSource(f, header) }.getOrNull()
    }

    /** 需要解密才能播放时的兜底：解到缓存目录 */
    suspend fun openTemp(context: Context, item: Item): File? = withContext(Dispatchers.IO) {
        val tmp = File(tmpDir(context), "${item.id}_${System.nanoTime()}_${sanitize(item.name)}")
        try {
            val ok = VaultChunked.decryptAll(
                dataFile(context, item),
                tmp,
                isCancelled = { !coroutineContext.isActive }
            )
            if (!ok || !coroutineContext.isActive) {
                runCatching { tmp.delete() }
                return@withContext null
            }
            tmp
        } catch (e: CancellationException) {
            runCatching { tmp.delete() }
            throw e
        } catch (e: Throwable) {
            runCatching { tmp.delete() }
            return@withContext null
        }
    }

    /** 导出到 下载/VidSave。明文直接复制，加密的才解密 */
    suspend fun exportToDownloads(context: Context, item: Item): Uri? =
        withContext(Dispatchers.IO) {
            val src = dataFile(context, item)
            if (!src.isFile) return@withContext null

            if (looksLikeMedia(src)) {
                return@withContext MediaExport.toDownloads(context, src, item.name)
            }

            val tmp = File(tmpDir(context), "${item.id}_${System.nanoTime()}_${sanitize(item.name)}")
            try {
                if (!VaultChunked.decryptAll(src, tmp)) return@withContext null
                MediaExport.toDownloads(context, tmp, item.name)
            } finally {
                runCatching { tmp.delete() }
            }
        }

    @Synchronized
    fun delete(context: Context, item: Item): Boolean {
        val target = dataFile(context, item)
        fileIndex.remove(item.id)
        val removed = runCatching { target.delete() }.getOrDefault(false)
        runCatching { thumbFile(context, item.id).delete() }
        Prefs.clearPlaybackPosition(context, item.id)
        write(context, all(context).filterNot { it.id == item.id })
        return removed
    }

    /** 批量删除指定 id 的条目与底层文件，返回删除的条目数量（物理文件删除移出锁外） */
    fun deleteMany(context: Context, ids: Set<String>): Int {
        if (ids.isEmpty()) return 0
        val toDelete = ArrayList<Item>()
        synchronized(this) {
            val current = all(context)
            val keep = ArrayList<Item>(current.size)
            for (item in current) {
                if (item.id in ids) {
                    toDelete += item
                } else {
                    keep += item
                }
            }
            if (toDelete.isNotEmpty()) {
                write(context, keep)
            }
        }
        for (item in toDelete) {
            val target = dataFile(context, item)
            fileIndex.remove(item.id)
            runCatching { target.delete() }
            runCatching { thumbFile(context, item.id).delete() }
            Prefs.clearPlaybackPosition(context, item.id)
        }
        return toDelete.size
    }

    /** 清空：删所有数据 + 元数据 */
    @Synchronized
    fun clearAll(context: Context) {
        runCatching { dir(context).listFiles()?.forEach { it.deleteRecursively() } }
        runCatching { thumbDir(context).listFiles()?.forEach { it.delete() } }
        Prefs.clearAllPlaybackPositions(context)
        fileIndex.clear()
        fileIndexDirPath = ""
        fileIndexDirMtime = -1L
        cachedHlsBytes = -1L
        cachedHlsAtMs = 0L
        cachedHlsBasePath = ""
        cache = null
        write(context, emptyList())
    }

    /** 连加密密钥一起销毁 */
    fun wipeEverything(context: Context) {
        clearAll(context)
        VaultCrypto.destroyKey()
        VaultAuth.reset(context)
        cleanTmp(context, force = true)
    }

    /**
     * 清理老格式解密产生的临时文件。
     * 默认（force = false，供 onPause/lock 调用）保留 30 分钟内刚生成的临时文件，
     * 防止跳转 SubNova 导字幕时被切后台锁屏竞态删掉。
     */
    fun cleanTmp(context: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        val keepWindowMs = 30L * 60L * 1000L
        runCatching {
            tmpDir(context).listFiles()?.forEach { f ->
                val age = now - f.lastModified()
                if (!force && age in 0L until keepWindowMs) {
                    return@forEach
                }
                f.deleteRecursively()
            }
        }
    }

    private fun sanitize(name: String): String =
        name.replace(SANITIZE_RE, "_").take(80)
}
