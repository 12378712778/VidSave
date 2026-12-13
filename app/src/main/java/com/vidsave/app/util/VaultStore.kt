package com.vidsave.app.util

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaDataSource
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 私密空间的存储层。
 *
 * 4.4.7 起：
 * - 私密目录迁至应用内部存储 `filesDir/vault/` 并自动写入 `.nomedia`；
 * - [dataFile] 保留对旧外置目录 `getExternalFilesDir(null)/vault/` 的只读兜底查找，避免旧视频丢失；
 * - 新入库（[importFile] / [register]）默认走 **VSE3 信封加密**落盘，磁盘文件名仅用随机 UUID（`${id}.vse`），
 *   原始标题仅保存在内部元数据索引中，`encrypted = true`；
 * - 保留明文 `.mp4`/`.ts` 与旧 VSE1/VSE2 文件的只读播放与导出兼容。
 */
object VaultStore {

    private const val TAG = "VidSave"
    private const val PREF = "vidsave_vault_items"
    private const val KEY = "items"
    private const val INDEX_FILE_NAME = ".vault_index.enc"
    private const val INDEX_TRANSFORM = "AES/GCM/NoPadding"
    private const val INDEX_TAG_BITS = 128
    private val INDEX_MAGIC = "VSI1".toByteArray(Charsets.US_ASCII)
    private const val HLS_CACHE_PREFIX = ".hls_cache_"
    private const val HLS_CACHE_TTL_MS = 30_000L

    /** 仅供 JVM 单测显式注入测试密钥（生产环境为 null，强制走 Android Keystore Fail-Closed） */
    @Volatile
    internal var testKeyProvider: (() -> SecretKey)? = null

    private fun resolveKey(): SecretKey? {
        val provider = testKeyProvider
        if (provider != null) {
            return runCatching { provider() }.getOrNull()
        }
        return runCatching { VaultCrypto.obtainKey() }.getOrNull()
    }

    private val TIME_FMT = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    }

    private val FRAGMENT_RE = Regex("""\.f\d+\.""")
    private val SANITIZE_RE = Regex("[\\\\/:*?\"<>|]")

    /** 原子内存快照缓存：避免多线程预热与列表读取时出现撕裂读或重复解密/解析 JSON */
    private data class CacheSnapshot(
        val filePath: String,
        val mtime: Long,
        val length: Long,
        val items: List<Item>,
        val byId: Map<String, Item> = items.associateBy { it.id }
    )

    private val indexLock = Any()

    @Volatile
    private var cache: CacheSnapshot? = null

    /** 按索引路径记录是否发生解密/读取异常，防止将损坏或密钥不匹配的索引误当空库覆写导致全库元数据丢失 */
    @Volatile
    private var indexReadCorrupted: Boolean = false
    @Volatile
    private var indexCorruptedPath: String = ""

    private fun clearIndexCorrupted(idxPath: String? = null) {
        if (idxPath == null || indexCorruptedPath.isEmpty() || indexCorruptedPath == idxPath) {
            indexReadCorrupted = false
            indexCorruptedPath = ""
        }
    }

    private fun isIndexCorruptedFor(idxPath: String): Boolean =
        indexReadCorrupted && (indexCorruptedPath.isEmpty() || indexCorruptedPath == idxPath)

    private fun checkIndexWritableLocked(idxFile: File) {
        val idxPath = idxFile.absolutePath
        if (isIndexCorruptedFor(idxPath)) {
            throw IOException("私密索引解密失败，已拒绝写入以防覆盖已有视频元数据")
        }
        if (idxFile.isFile && idxFile.length() > 0L) {
            val snap = cache
            val cacheValid = snap != null &&
                snap.filePath == idxPath &&
                snap.mtime == idxFile.lastModified() &&
                snap.length == idxFile.length()
            if (!cacheValid) {
                val checkKey = resolveKey()
                val checkRaw = if (checkKey != null) readEncryptedIndex(idxFile, checkKey) else null
                if (checkRaw == null) {
                    indexReadCorrupted = true
                    indexCorruptedPath = idxPath
                    Log.e(TAG, "vault index unreadable (${idxFile.length()}B), refusing write to protect metadata: $idxPath")
                    throw IOException("私密索引解密失败，已拒绝写入以防覆盖已有视频元数据")
                }
            }
        }
    }

    internal fun assertIndexWritable(context: Context) {
        val idxFile = indexFile(context)
        synchronized(indexLock) {
            checkIndexWritableLocked(idxFile)
        }
    }

    /** 进程级文件索引 + 目录时间戳缓存：dataFile() O(1) 命中，消除 O(N^2) listFiles() 扫描 */
    private val fileIndex = ConcurrentHashMap<String, File>()
    private val fileIndexLock = Any()
    @Volatile
    private var fileIndexDirPath: String = ""
    @Volatile
    private var fileIndexDirMtime: Long = -1L
    @Volatile
    private var fileIndexLegacyMtime: Long = -1L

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
        /** 是否加密落盘（4.4.7+ 新入库默认走 VSE3 加密为 true；保留老明文文件只读兼容） */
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

    /** 内部存储私密目录：`filesDir/vault/`，自动写入 `.nomedia` */
    fun dir(context: Context): File =
        File(context.filesDir, "vault").apply {
            mkdirs()
            ensureNoMedia(this)
        }

    /** 历史外置专属目录（只读兜底查找，避免升级后旧视频丢失） */
    private fun legacyExternalDir(context: Context): File? =
        context.getExternalFilesDir(null)?.let { extRoot ->
            val legacy = File(extRoot, "vault")
            if (legacy.absolutePath == File(context.filesDir, "vault").absolutePath) null else legacy
        }

    private fun ensureNoMedia(directory: File) {
        val nomedia = File(directory, ".nomedia")
        if (!nomedia.exists()) {
            runCatching { nomedia.createNewFile() }
        }
    }

    /** 老格式解密出来的临时文件放这里 */
    fun tmpDir(context: Context): File =
        File(context.cacheDir, "vault_tmp").apply { mkdirs() }

    /** 外部应用交接专用目录（仅此目录经 FileProvider 对外授权，与 vault_tmp/ 严格隔离） */
    fun handoffDir(context: Context): File =
        File(context.cacheDir, "vault_handoff").apply { mkdirs() }

    /**
     * 外部应用交接（如跳转 SubNova 导字幕）活跃临时文件的短暂豁免记录。
     * 切后台时仅豁免该单条活跃交接文件（最长 30 分钟），其余 vault_tmp、非豁免 vault_handoff 与全部 vault_thumbs 仍立即清除；
     * 回到 VidSave 前台、超时或清空私密空间时立刻删除并回收 URI 读取权限。
     */
    private data class ActiveHandoff(
        val path: String,
        val uri: Uri?,
        val createdAtMs: Long
    )

    @Volatile
    private var activeHandoff: ActiveHandoff? = null
    private const val HANDOFF_TTL_MS = 30L * 60L * 1000L

    fun markActiveHandoff(file: File, uri: Uri? = null, context: Context? = null) {
        val canonical = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        val next = ActiveHandoff(
            path = canonical,
            uri = uri,
            createdAtMs = System.currentTimeMillis()
        )
        val prev = activeHandoff
        activeHandoff = next
        if (context != null && prev?.uri != null && prev.uri != uri) {
            runCatching {
                context.revokeUriPermission(prev.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    fun clearActiveHandoff(context: Context? = null) {
        val prev = activeHandoff
        activeHandoff = null
        if (prev == null) return
        if (context != null && prev.uri != null) {
            runCatching {
                context.revokeUriPermission(prev.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        if (prev.path.isNotBlank()) {
            runCatching { File(prev.path).delete() }
        }
    }

    private fun isExemptHandoff(context: Context?, file: File, now: Long): Boolean {
        val current = activeHandoff ?: return false
        val age = now - current.createdAtMs
        if (age !in 0L until HANDOFF_TTL_MS) {
            if (activeHandoff === current) {
                activeHandoff = null
            }
            if (context != null && current.uri != null) {
                runCatching {
                    context.revokeUriPermission(current.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            return false
        }
        val cand = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        return cand == current.path
    }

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
            name.endsWith(".hls_tmp.ts") ||
            name.endsWith(".vse.tmp")

    private fun scanDirIntoMap(d: File, target: HashMap<String, File>, overwriteExisting: Boolean) {
        if (!d.isDirectory) return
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
                    val prev = target[id]
                    val shouldReplace = when {
                        prev == null -> true
                        overwriteExisting && prev.parentFile != d -> true
                        f.extension.equals("vse", ignoreCase = true) -> true
                        else -> false
                    }
                    if (shouldReplace) {
                        target[id] = f
                    }
                }
            }
        }
    }

    private fun refreshFileIndexIfNeeded(d: File, legacy: File?) {
        val path = d.absolutePath
        val mtime = d.lastModified()
        val legacyMtime = if (legacy != null && legacy.isDirectory) legacy.lastModified() else -1L
        if (fileIndexDirPath == path &&
            fileIndexDirMtime == mtime &&
            fileIndexLegacyMtime == legacyMtime &&
            fileIndexDirMtime >= 0L
        ) {
            return
        }
        synchronized(fileIndexLock) {
            val freshMtime = d.lastModified()
            val freshLegacyMtime = if (legacy != null && legacy.isDirectory) legacy.lastModified() else -1L
            if (fileIndexDirPath == path &&
                fileIndexDirMtime == freshMtime &&
                fileIndexLegacyMtime == freshLegacyMtime &&
                fileIndexDirMtime >= 0L
            ) {
                return
            }
            val freshMap = HashMap<String, File>()
            // 先扫旧外置目录作为只读兜底，再扫内部存储目录覆盖（内部目录优先）
            if (legacy != null && legacy.isDirectory) {
                scanDirIntoMap(legacy, freshMap, overwriteExisting = false)
            }
            scanDirIntoMap(d, freshMap, overwriteExisting = true)
            fileIndex.clear()
            fileIndex.putAll(freshMap)
            fileIndexDirPath = path
            fileIndexDirMtime = freshMtime
            fileIndexLegacyMtime = freshLegacyMtime
        }
    }

    /**
     * 实际数据文件。
     *
     * 优先在内部存储 `filesDir/vault/` 查找；未命中时对旧外置目录 `getExternalFilesDir(null)/vault/`
     * 做只读兜底查找，保证升级后老用户的加密或明文视频不丢失。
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

        // 检查同目录另一种扩展名（如老记录 metadata 标记偏差）
        val altInternal = if (item.encrypted && item.ext.isNotBlank()) {
            File(d, "${item.id}.${item.ext}")
        } else if (!item.encrypted) {
            File(d, "${item.id}.vse")
        } else {
            null
        }
        if (altInternal != null && altInternal.isFile) {
            fileIndex[item.id] = altInternal
            return altInternal
        }

        // 旧外置目录只读兜底
        val legacy = legacyExternalDir(context)
        if (legacy != null && legacy.isDirectory) {
            val legacyExpected = File(legacy, "${item.id}.$suffix")
            if (legacyExpected.isFile) {
                fileIndex[item.id] = legacyExpected
                return legacyExpected
            }
            val legacyVse = File(legacy, "${item.id}.vse")
            if (legacyVse.isFile) {
                fileIndex[item.id] = legacyVse
                return legacyVse
            }
            if (item.ext.isNotBlank()) {
                val legacyPlain = File(legacy, "${item.id}.${item.ext}")
                if (legacyPlain.isFile) {
                    fileIndex[item.id] = legacyPlain
                    return legacyPlain
                }
            }
        }

        // 元数据不准时兜底：按目录时间戳增量刷新一次索引，O(1) 命中
        refreshFileIndexIfNeeded(d, legacy)
        fileIndex[item.id]?.takeIf { it.isFile }?.let { return it }
        return expected
    }

    /** 文件头是不是常见媒体容器（MP4/MOV/fMP4 / MKV/WebM / MPEG-TS/M2TS / FLV / Ogg / RIFF/AVI） */
    private fun looksLikeMedia(file: File): Boolean {
        if (!file.isFile || file.length() < 12) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val head = ByteArray(564)
                var n = 0
                while (n < head.size) {
                    val r = fis.read(head, n, head.size - n)
                    if (r <= 0) break
                    n += r
                }
                if (n < 8) return@use false

                fun u(i: Int): Int = head[i].toInt() and 0xFF

                // 显式排除 VSE2 / VSE3 加密头，避免密文偶发命中媒体魔数
                if (u(0) == 'V'.code && u(1) == 'S'.code && u(2) == 'E'.code &&
                    (u(3) == '2'.code || u(3) == '3'.code)
                ) {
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

    // ---------------------------------------------------------------- 元数据（AES-256-GCM 加密索引）

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun indexFile(context: Context): File = File(dir(context), INDEX_FILE_NAME)

    private fun parseItemsJson(raw: String): List<Item> = runCatching {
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

    private fun writeEncryptedIndex(context: Context, json: String, key: SecretKey): Boolean {
        val target = indexFile(context)
        val tmp = File(target.parentFile, ".vault_index.${System.nanoTime()}.enc.tmp")
        return try {
            val cipher = Cipher.getInstance(INDEX_TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(INDEX_MAGIC)
            val iv = cipher.iv
            require(iv.size in 1..32) { "unexpected index iv size ${iv.size}" }
            val ct = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
            FileOutputStream(tmp).use { out ->
                out.write(INDEX_MAGIC)
                out.write(iv.size)
                out.write(iv)
                out.write(ct)
                out.flush()
            }
            if (!FormatUtil.atomicMove(tmp, target)) {
                throw IOException("atomic rename failed for vault index")
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "writeEncryptedIndex failed", e)
            false
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun readEncryptedIndex(file: File, key: SecretKey): String? {
        if (!file.isFile || file.length() < INDEX_MAGIC.size + 1 + 12 + 16) return null
        return try {
            val all = file.readBytes()
            for (i in INDEX_MAGIC.indices) {
                if (all[i] != INDEX_MAGIC[i]) return null
            }
            val ivLen = all[INDEX_MAGIC.size].toInt() and 0xFF
            if (ivLen !in 1..32) return null
            val ctStart = INDEX_MAGIC.size + 1 + ivLen
            if (ctStart >= all.size) return null
            val iv = all.copyOfRange(INDEX_MAGIC.size + 1, ctStart)
            val cipher = Cipher.getInstance(INDEX_TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(INDEX_TAG_BITS, iv))
            cipher.updateAAD(INDEX_MAGIC)
            val plain = cipher.doFinal(all, ctStart, all.size - ctStart)
            String(plain, Charsets.UTF_8)
        } catch (e: Throwable) {
            Log.e(TAG, "readEncryptedIndex failed", e)
            null
        }
    }

    fun all(context: Context): List<Item> {
        val idxFile = indexFile(context)
        val idxPath = idxFile.absolutePath
        val legacyRaw = prefs(context).getString(KEY, null)

        if (idxFile.isFile && legacyRaw == null) {
            val snap = cache
            if (snap != null &&
                snap.filePath == idxPath &&
                snap.mtime == idxFile.lastModified() &&
                snap.length == idxFile.length()
            ) {
                return snap.items
            }
        }

        synchronized(indexLock) {
            val freshLegacy = prefs(context).getString(KEY, null)
            if (idxFile.isFile) {
                val mtime = idxFile.lastModified()
                val len = idxFile.length()
                val snap = cache
                if (freshLegacy == null &&
                    snap != null &&
                    snap.filePath == idxPath &&
                    snap.mtime == mtime &&
                    snap.length == len
                ) {
                    return snap.items
                }
                val key = resolveKey()
                if (key == null) {
                    if (len > 0L) {
                        indexReadCorrupted = true
                        indexCorruptedPath = idxPath
                        Log.e(TAG, "all: vault index exists (${len}B) but encryption key unavailable: $idxPath")
                    }
                    return emptyList()
                }
                val raw = readEncryptedIndex(idxFile, key)
                if (raw == null) {
                    if (len > 0L) {
                        indexReadCorrupted = true
                        indexCorruptedPath = idxPath
                        Log.e(TAG, "all: readEncryptedIndex returned null for non-empty index (${len}B): $idxPath")
                    }
                    return emptyList()
                }
                if (freshLegacy != null) {
                    prefs(context).edit().remove(KEY).apply()
                }
                val parsed = parseItemsJson(raw)
                cache = CacheSnapshot(idxPath, mtime, len, parsed)
                clearIndexCorrupted(idxPath)
                return parsed
            }

            if (freshLegacy != null) {
                val parsed = parseItemsJson(freshLegacy)
                val key = resolveKey()
                if (key != null && writeEncryptedIndex(context, freshLegacy, key)) {
                    prefs(context).edit().remove(KEY).apply()
                    cache = CacheSnapshot(
                        idxPath,
                        idxFile.lastModified(),
                        idxFile.length(),
                        parsed
                    )
                    clearIndexCorrupted(idxPath)
                }
                return parsed
            }

            cache = null
            clearIndexCorrupted(idxPath)
            return emptyList()
        }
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
        val idxFile = indexFile(context)

        synchronized(indexLock) {
            checkIndexWritableLocked(idxFile)
            val key = resolveKey()
            if (key == null) {
                if (sorted.isEmpty()) {
                    runCatching { idxFile.delete() }
                    if (prefs(context).contains(KEY)) {
                        prefs(context).edit().remove(KEY).apply()
                    }
                    cache = null
                    clearIndexCorrupted(idxFile.absolutePath)
                    return
                }
                throw IOException("私密空间加密不可用")
            }
            if (!writeEncryptedIndex(context, json, key)) {
                throw IOException("私密空间元数据加密落盘失败")
            }
            if (prefs(context).contains(KEY)) {
                prefs(context).edit().remove(KEY).apply()
            }
            cache = CacheSnapshot(
                idxFile.absolutePath,
                idxFile.lastModified(),
                idxFile.length(),
                sorted
            )
            clearIndexCorrupted(idxFile.absolutePath)
        }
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


    // ---------------------------------------------------------------- 操作

    fun newId(): String = UUID.randomUUID().toString().replace("-", "")

    /**
     * 下载落盘后入库登记：默认走 **VSE3 信封加密**落盘为 `${id}.vse` 并删除明文原文件；
     * 原始标题仅存内部元数据索引，`encrypted = true`。
     *
     * 若当前环境无 Keystore（如 JVM 单测环境），则保留明文文件兼容。
     */
    fun register(context: Context, id: String, file: File, displayName: String): Item {
        assertIndexWritable(context)
        val name = displayName.ifBlank { file.name }
        val ext = file.extension.lowercase(Locale.ROOT).ifBlank { "mp4" }
        val mime = MediaExport.mimeOf(file)
        val vaultDir = dir(context)

        // 已是分块密文（VSE2/VSE3）时直接登记
        if (VaultChunked.isChunked(file)) {
            val dstVse = File(vaultDir, "$id.vse")
            val finalFile = if (file.absolutePath != dstVse.absolutePath && moveInto(file, dstVse)) {
                dstVse
            } else {
                file
            }
            val hdr = VaultChunked.openHeader(finalFile)
            val item = Item(
                id = id,
                name = name,
                sizeBytes = hdr?.plainSize ?: finalFile.length(),
                addedAt = System.currentTimeMillis(),
                mime = mime,
                ext = ext,
                encrypted = true,
                durationMs = -1L
            )
            if (finalFile.isFile) fileIndex[id] = finalFile
            add(context, item)
            return item
        }

        return encryptFileToItem(
            context = context,
            src = file,
            displayName = name,
            id = id,
            extOverride = ext,
            registerNow = true,
            deleteSourceOnSuccess = true,
            deleteSourceOnFailure = true,
            throwOnFailure = true
        )!!
    }

    /**
     * 将明文文件以 VSE3 信封加密为 `filesDir/vault/${id}.vse` 并产出 [Item]。
     *
     * @param registerNow true 时校验索引可写并立即登记到索引（单条入库）；false 时仅加密落盘供调用方后续 [registerMany] 批量入库
     */
    internal fun encryptFileToItem(
        context: Context,
        src: File,
        displayName: String = "",
        id: String = newId(),
        extOverride: String? = null,
        registerNow: Boolean = true,
        deleteSourceOnSuccess: Boolean = true,
        deleteSourceOnFailure: Boolean = false,
        throwOnFailure: Boolean = false
    ): Item? {
        if (registerNow) {
            assertIndexWritable(context)
        }
        val plainSize = if (src.isFile) src.length() else 0L
        val key = resolveKey()
        if (key == null) {
            Log.e(TAG, "vault encrypt failed: encryption key unavailable")
            if (deleteSourceOnFailure) runCatching { src.delete() }
            if (throwOnFailure) throw IOException("私密空间加密不可用")
            return null
        }
        if (!src.isFile || plainSize <= 0L) {
            if (deleteSourceOnFailure) runCatching { src.delete() }
            if (throwOnFailure) throw IOException("私密空间加密失败")
            return null
        }

        val name = displayName.ifBlank { src.name }
        val ext = (extOverride?.takeIf { it.isNotBlank() } ?: src.extension)
            .lowercase(Locale.ROOT)
            .ifBlank { "mp4" }
        val mime = MediaExport.mimeOf(File("x.$ext"))
        val durationMs = probeDurationMs(src)
        val vaultDir = dir(context)
        val dstVse = File(vaultDir, "$id.vse")
        val tmpVse = File(vaultDir, ".enc_$id.vse.tmp")

        var encryptError: Throwable? = null
        val ok = try {
            VaultChunked.encryptWithKey(src, tmpVse, name, key) && FormatUtil.atomicMove(tmpVse, dstVse)
        } catch (e: Throwable) {
            encryptError = e
            Log.e(TAG, "vault vse3 encrypt failed: $id (${src.name})", e)
            false
        } finally {
            if (tmpVse.exists()) runCatching { tmpVse.delete() }
        }
        if (!ok) {
            runCatching { dstVse.delete() }
            if (deleteSourceOnFailure) runCatching { src.delete() }
            if (throwOnFailure) throw IOException("私密空间加密失败", encryptError)
            return null
        }

        val item = Item(
            id = id,
            name = name,
            sizeBytes = plainSize,
            addedAt = System.currentTimeMillis(),
            mime = mime,
            ext = ext,
            encrypted = true,
            durationMs = durationMs
        )
        if (registerNow) {
            if (dstVse.isFile) fileIndex[id] = dstVse
            try {
                add(context, item)
            } catch (e: Throwable) {
                fileIndex.remove(id)
                runCatching { dstVse.delete() }
                if (deleteSourceOnFailure) runCatching { src.delete() }
                throw e
            }
        }
        if (deleteSourceOnSuccess) {
            runCatching { src.delete() }
        }
        return item
    }

    /** 批量登记已落盘的私密视频（单次原子落盘，避免多选导入重复序列化） */
    @Synchronized
    fun registerMany(context: Context, items: List<Item>) {
        if (items.isEmpty()) return
        assertIndexWritable(context)
        val d = dir(context)
        for (item in items) {
            val suffix = if (item.encrypted) "vse" else item.ext.ifBlank { "bin" }
            val f = File(d, "${item.id}.$suffix")
            if (f.isFile) fileIndex[item.id] = f
        }
        val incomingIds = items.mapTo(HashSet(items.size)) { it.id }
        write(context, items + all(context).filterNot { it.id in incomingIds })
    }

    private inline fun mutateItems(
        context: Context,
        transform: (List<Item>) -> List<Item>
    ): Boolean {
        val current = all(context)
        val updated = transform(current)
        if (updated === current || updated == current) return false
        write(context, updated)
        return true
    }

    /** 回填单条记录的时长（供旧记录懒加载或播放器就绪时补齐） */
    @Synchronized
    fun updateDuration(context: Context, id: String, durationMs: Long): Boolean {
        if (id.isBlank() || durationMs < 0L) return false
        return mutateItems(context) { list ->
            list.map {
                if (it.id == id && it.durationMs != durationMs) it.copy(durationMs = durationMs) else it
            }
        }
    }

    /** 批量回填视频时长（单次原子落盘，替代逐条重写 JSON） */
    @Synchronized
    fun updateDurationsMany(context: Context, durations: Map<String, Long>): Int {
        if (durations.isEmpty()) return 0
        var changedCount = 0
        mutateItems(context) { list ->
            list.map {
                val dur = durations[it.id]
                if (dur != null && dur >= 0L && it.durationMs != dur) {
                    changedCount++
                    it.copy(durationMs = dur)
                } else {
                    it
                }
            }
        }
        return changedCount
    }

    /** 切换星标收藏状态，返回切换后的新状态 */
    @Synchronized
    fun toggleStar(context: Context, id: String): Boolean {
        if (id.isBlank()) return false
        var newState = false
        mutateItems(context) { list ->
            list.map {
                if (it.id == id) {
                    newState = !it.starred
                    it.copy(starred = newState)
                } else {
                    it
                }
            }
        }
        return newState
    }

    /** 批量设置星标收藏状态（单次原子落盘） */
    @Synchronized
    fun setStarredMany(context: Context, ids: Set<String>, starred: Boolean): Int {
        if (ids.isEmpty()) return 0
        var changedCount = 0
        mutateItems(context) { list ->
            list.map {
                if (it.id in ids && it.starred != starred) {
                    changedCount++
                    it.copy(starred = starred)
                } else {
                    it
                }
            }
        }
        return changedCount
    }

    /** 重命名私密空间条目的显示名称（清洗非法路径字符，不改动底层随机文件名） */
    @Synchronized
    fun rename(context: Context, id: String, newName: String): Boolean {
        val cleaned = newName.trim().replace(SANITIZE_RE, "_").trim()
        if (id.isBlank() || cleaned.isEmpty()) return false
        var targetItem: Item? = null
        val mutated = mutateItems(context) { list ->
            list.map {
                if (it.id == id) {
                    it.copy(name = cleaned).also { renamed -> targetItem = renamed }
                } else {
                    it
                }
            }
        }
        if (mutated) {
            val existing = fileIndex[id]
            if (existing == null || !existing.isFile) {
                fileIndex.remove(id)
                targetItem?.let { dataFile(context, it) }
            }
        }
        return targetItem != null
    }

    /** 清掉下载中断留下的碎片（.part / .ytdl / .temp / .hls_tmp.ts / .vse.tmp / 僵尸空文件 / yt-dlp 的 .f137.mp4 中间片） */
    fun cleanPartials(context: Context, keepIds: Set<String> = emptySet()) {
        val now = System.currentTimeMillis()
        val zeroByteGraceMs = 5 * 60_000L
        var deletedAny = false
        runCatching {
            dir(context).listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val name = f.name
                if (name == ".nomedia" || name == INDEX_FILE_NAME) return@forEach
                if (keepIds.isNotEmpty() && keepIds.any { id ->
                        id.isNotBlank() && (name.startsWith("$id.") || name == ".enc_$id.vse.tmp")
                    }
                ) {
                    return@forEach
                }
                val staleEmpty = f.length() == 0L && (now - f.lastModified() > zeroByteGraceMs)
                val staleImportTmp = name.startsWith(".import_") &&
                    name.endsWith(".tmp") &&
                    (now - f.lastModified() > zeroByteGraceMs)
                val staleVseTmp = name.endsWith(".vse.tmp") &&
                    (now - f.lastModified() > zeroByteGraceMs)
                val staleIndexTmp = name.startsWith(".vault_index.") &&
                    name.endsWith(".enc.tmp") &&
                    (now - f.lastModified() > zeroByteGraceMs)
                val junk = name.endsWith(".part") ||
                    name.endsWith(".ytdl") ||
                    name.endsWith(".temp") ||
                    name.endsWith(".hls_tmp.ts") ||
                    staleVseTmp ||
                    staleImportTmp ||
                    staleIndexTmp ||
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
        fun scanHls(parent: File?) {
            if (parent == null || !parent.isDirectory) return
            runCatching {
                parent.listFiles()?.forEach { f ->
                    if (f.isDirectory && f.name.startsWith(HLS_CACHE_PREFIX)) {
                        found += f
                    }
                }
            }
        }
        scanHls(dir(context))
        scanHls(legacyExternalDir(context))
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
     * 把文件收进私密空间：默认走 **VSE3 信封加密**落盘为 `filesDir/vault/${id}.vse`，
     * 原始标题仅存内部元数据索引，`encrypted = true`，加密完成后删除源文件。
     *
     * 若当前环境无 Keystore（如 JVM 单测），降级为同目录移动落盘以保持单测兼容。
     */
    suspend fun importFile(
        context: Context,
        src: File,
        displayName: String = ""
    ): Item? = withContext(Dispatchers.IO) {
        assertIndexWritable(context)
        if (!src.isFile || src.length() == 0L) return@withContext null
        encryptFileToItem(
            context = context,
            src = src,
            displayName = displayName,
            registerNow = true,
            deleteSourceOnSuccess = true,
            deleteSourceOnFailure = false,
            throwOnFailure = false
        )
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
     * @return 明文媒体文件路径；需要解密（VSE3/VSE2 分块或 VSE1 整块）则返回 null
     */
    fun playablePath(context: Context, item: Item): String? {
        val f = dataFile(context, item)
        if (!f.isFile || f.length() == 0L) return null
        if (VaultChunked.isChunked(f)) return null
        return if (looksLikeMedia(f)) f.absolutePath else null
    }

    /** 分块加密文件的流式数据源（支持 VSE3 与 VSE2，兼容测试注入密钥；可调 cacheSlots 控制预览内存与 I/O 占用） */
    fun openMediaSource(context: Context, item: Item, cacheSlots: Int = 6): MediaDataSource? {
        val f = dataFile(context, item)
        if (!f.isFile || !VaultChunked.isChunked(f)) return null
        val testKey = testKeyProvider?.let { runCatching { it() }.getOrNull() }
        if (cacheSlots == 6) {
            return VaultChunked.openMediaSource(f, testKey)
        }
        val header = VaultChunked.openHeader(f) ?: return null
        return runCatching {
            if (testKey != null) VaultChunked.MediaSource(f, header, cacheSlots = cacheSlots, kek = testKey)
            else VaultChunked.MediaSource(f, header, cacheSlots = cacheSlots)
        }.getOrNull()
    }

    private fun decryptFile(
        src: File,
        dst: File,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        val testKey = testKeyProvider?.let { runCatching { it() }.getOrNull() }
        if (testKey != null) {
            val header = VaultChunked.openHeader(src) ?: return false
            return VaultChunked.decryptAllWithKey(
                src,
                dst,
                header,
                testKey,
                parallel = true,
                isCancelled = isCancelled
            )
        }
        return VaultChunked.decryptAll(src, dst, isCancelled)
    }

    /** 需要解密才能播放或外部交接时的兜底：解到指定缓存目录（默认 vault_tmp） */
    suspend fun openTemp(
        context: Context,
        item: Item,
        targetDir: File = tmpDir(context)
    ): File? = withContext(Dispatchers.IO) {
        targetDir.mkdirs()
        val tmp = File(targetDir, buildSafeTempName(item))
        try {
            val ok = decryptFile(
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
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            return@withContext null
        }
    }

    /** 导出到 下载/VidSave。明文直接复制，加密的才解密 */
    suspend fun exportToDownloads(
        context: Context,
        item: Item,
        shouldContinue: () -> Boolean = { true }
    ): Uri? =
        withContext(Dispatchers.IO) {
            if (!coroutineContext.isActive || !shouldContinue()) return@withContext null
            val src = dataFile(context, item)
            if (!src.isFile) return@withContext null

            if (looksLikeMedia(src)) {
                if (!coroutineContext.isActive || !shouldContinue()) return@withContext null
                return@withContext MediaExport.toDownloads(context, src, item.name)
            }

            val tmp = File(tmpDir(context), buildSafeTempName(item))
            try {
                val ok = decryptFile(
                    src,
                    tmp,
                    isCancelled = { !coroutineContext.isActive || !shouldContinue() }
                )
                if (!ok || !coroutineContext.isActive || !shouldContinue()) {
                    runCatching { tmp.delete() }
                    return@withContext null
                }
                MediaExport.toDownloads(context, tmp, item.name)
            } catch (e: CancellationException) {
                runCatching { tmp.delete() }
                throw e
            } finally {
                runCatching { tmp.delete() }
            }
        }

    @Synchronized
    fun delete(context: Context, item: Item): Boolean {
        val target = dataFile(context, item)
        write(context, all(context).filterNot { it.id == item.id })
        fileIndex.remove(item.id)
        val removed = runCatching { target.delete() }.getOrDefault(false)
        runCatching { thumbFile(context, item.id).delete() }
        Prefs.clearPlaybackPosition(context, item.id)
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

    /** 清空：删所有数据 + 元数据（含旧外置目录残余） */
    @Synchronized
    fun clearAll(context: Context) {
        val internal = dir(context)
        runCatching {
            internal.listFiles()?.forEach { f ->
                if (f.name != ".nomedia") f.deleteRecursively()
            }
        }
        ensureNoMedia(internal)
        legacyExternalDir(context)?.let { legacy ->
            runCatching { legacy.listFiles()?.forEach { it.deleteRecursively() } }
        }
        clearTransientCaches(context, includeHandoff = true)
        Prefs.clearAllPlaybackPositions(context)
        fileIndex.clear()
        fileIndexDirPath = ""
        fileIndexDirMtime = -1L
        fileIndexLegacyMtime = -1L
        cachedHlsBytes = -1L
        cachedHlsAtMs = 0L
        cachedHlsBasePath = ""
        synchronized(indexLock) {
            cache = null
            clearIndexCorrupted()
        }
        write(context, emptyList())
    }

    /** 立即强制清空 `cache/vault_tmp/` 与 `cache/vault_thumbs/`（不再跳过 30 分钟内文件） */
    fun clearTransientCaches(context: Context, includeHandoff: Boolean = false) {
        val now = System.currentTimeMillis()
        if (includeHandoff) {
            clearActiveHandoff(context)
        }
        runCatching {
            tmpDir(context).listFiles()?.forEach { f ->
                if (!includeHandoff && isExemptHandoff(context, f, now)) return@forEach
                f.deleteRecursively()
            }
        }
        runCatching {
            handoffDir(context).listFiles()?.forEach { f ->
                if (!includeHandoff && isExemptHandoff(context, f, now)) return@forEach
                f.deleteRecursively()
            }
        }
        clearThumbnails(context)
    }

    /** 立即清空磁盘明文缩略图缓存目录 `cache/vault_thumbs/` */
    fun clearThumbnails(context: Context) {
        runCatching {
            thumbDir(context).listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    /** 连加密密钥一起销毁 */
    @Synchronized
    fun wipeEverything(context: Context) {
        clearAll(context)
        // 仅销毁保险箱 KEK（vidsave_vault_v1），不影响 CookieStore 独立密钥（vidsave_cookie_v1）及 cookies.enc
        VaultCrypto.destroyKey()
        synchronized(indexLock) {
            val idx = indexFile(context)
            runCatching { idx.delete() }
            runCatching {
                idx.parentFile?.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith(".vault_index.") && f.name.endsWith(".enc.tmp")) {
                        runCatching { f.delete() }
                    }
                }
            }
            cache = null
            clearIndexCorrupted()
        }
        VaultAuth.reset(context)
        clearTransientCaches(context, includeHandoff = true)
    }

    /**
     * 清理老格式解密产生的临时文件。
     * 默认（force = false，供启动预热等调用）保留 30 分钟内刚生成的临时文件，
     * 防止跳转 SubNova 导字幕时被竞态删掉；锁屏及清空时统一走 [clearTransientCaches]。
     * 当 `force = true` 时，同步清理 `vault_handoff/` 与 `vault_thumbs/`。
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
        if (force) {
            clearActiveHandoff(context)
            runCatching {
                handoffDir(context).listFiles()?.forEach { it.deleteRecursively() }
            }
            clearThumbnails(context)
        } else {
            runCatching {
                handoffDir(context).listFiles()?.forEach { f ->
                    val age = now - f.lastModified()
                    if (age in 0L until keepWindowMs || isExemptHandoff(context, f, now)) {
                        return@forEach
                    }
                    f.deleteRecursively()
                }
            }
        }
    }

    /** 按最大边界等比缩放位图并在生成新位图时回收原图，供列表缩略图与播放器预览共用 */
    internal fun scaleDownAndRecycle(bmp: Bitmap, maxEdge: Int, maxHeight: Int = maxEdge): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0 || (w <= maxEdge && h <= maxHeight)) return bmp
        val ratio = minOf(maxEdge.toFloat() / w.toFloat(), maxHeight.toFloat() / h.toFloat())
        val dstW = (w * ratio).toInt().coerceAtLeast(1)
        val dstH = (h * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bmp, dstW, dstH, true)
        if (scaled !== bmp) {
            bmp.recycle()
        }
        return scaled
    }

    /** 按 UTF-8 字节安全截断（不切裂多字节字符或代理对），防止长中文标题触发 ENAMETOOLONG */
    private fun truncateUtf8(text: String, maxBytes: Int): String {
        if (maxBytes <= 0 || text.isEmpty()) return ""
        val sb = StringBuilder(minOf(text.length, maxBytes))
        var used = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val byteLen = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (used + byteLen > maxBytes) break
            sb.appendCodePoint(cp)
            used += byteLen
            i += charCount
        }
        return sb.toString()
    }

    /** 构造满足 NAME_MAX(255B) 且保留扩展名的临时文件名（为内部 .<nano>.tmp 留足余量） */
    internal fun buildSafeTempName(item: Item): String {
        val rawExt = item.ext.ifBlank { item.name.substringAfterLast('.', "") }
            .trim()
            .lowercase(Locale.ROOT)
            .filter { it in 'a'..'z' || it in '0'..'9' }
            .take(10)
            .ifBlank { "mp4" }
        val cleaned = item.name.trim().replace(SANITIZE_RE, "_").trim()
        val rawBase = if (cleaned.endsWith(".$rawExt", ignoreCase = true)) {
            cleaned.dropLast(rawExt.length + 1)
        } else {
            cleaned
        }
        val safeBase = truncateUtf8(rawBase.trim().trimEnd('.'), 96)
            .trim()
            .trimEnd('.')
            .ifBlank { "video" }
        val safeId = truncateUtf8(item.id.replace(SANITIZE_RE, "_"), 40).ifBlank { "item" }
        return "${safeId}_${System.nanoTime()}_${safeBase}.$rawExt"
    }
}
