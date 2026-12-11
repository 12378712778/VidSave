package com.vidsave.app.util

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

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

    private val TIME_FMT = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    }

    private val FRAGMENT_RE = Regex("""\.f\d+\.""")
    private val SANITIZE_RE = Regex("[\\\\/:*?\"<>|]")

    /** 内存快照缓存：避免每次列表刷新或统计体积重复解析整份 JSON */
    @Volatile
    private var cachedRaw: String? = null

    @Volatile
    private var cachedItems: List<Item> = emptyList()

    data class Item(
        val id: String,
        val name: String,
        val sizeBytes: Long,
        val addedAt: Long,
        val mime: String,
        val ext: String = "",
        /** 老版本加密过的文件。新导入的都是 false */
        val encrypted: Boolean = false
    ) {
        fun sizeText(): String = HistoryStore.humanSize(sizeBytes)

        fun timeText(): String =
            TIME_FMT.get()!!.format(Date(addedAt))
    }

    // ---------------------------------------------------------------- 路径

    fun dir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "vault").apply { mkdirs() }

    /** 老格式解密出来的临时文件放这里 */
    fun tmpDir(context: Context): File =
        File(context.cacheDir, "vault_tmp").apply { mkdirs() }

    /**
     * 实际数据文件。
     *
     * 注意不能只按元数据拼路径 —— 老记录没有 [Item.ext] / [Item.encrypted] 字段，
     * 解析时会默认成「加密遗留」，拼出 `<id>.vse` 但实际文件是 `<id>.mp4`。
     * 所以先按记录猜，找不到再按 id 前缀扫一遍目录。
     */
    fun dataFile(context: Context, item: Item): File {
        val d = dir(context)
        val suffix = if (item.encrypted) "vse" else item.ext.ifBlank { "bin" }
        val expected = File(d, "${item.id}.$suffix")
        if (expected.isFile) return expected

        // 元数据不准时兜底：同一个 id 前缀的文件只有一个
        val hit = runCatching {
            d.listFiles()?.firstOrNull { it.isFile && it.name.startsWith("${item.id}.") }
        }.getOrNull()

        return hit ?: expected
    }

    /** 文件头是不是常见媒体容器（ISO BMFF 的 ftyp / Matroska / WebM） */
    private fun looksLikeMedia(file: File): Boolean {
        if (!file.isFile || file.length() < 12) return false
        return runCatching {
            java.io.FileInputStream(file).use { fis ->
                val head = ByteArray(12)
                if (fis.read(head) < 8) return@use false

                // mp4 / mov：偏移 4 处是 "ftyp"
                val box = String(head, 4, 4, Charsets.US_ASCII)
                if (box == "ftyp" || box == "moov" || box == "mdat" || box == "wide") {
                    return@use true
                }

                // mkv / webm：开头的 EBML 魔数 0x1A45DFA3
                head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                    head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
            }
        }.getOrDefault(false)
    }

    // ---------------------------------------------------------------- 元数据

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun all(context: Context): List<Item> {
        val raw = prefs(context).getString(KEY, null) ?: return emptyList()
        if (raw == cachedRaw) return cachedItems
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
                out += Item(
                    id = id,
                    name = o.optString("name"),
                    sizeBytes = o.optLong("sizeBytes"),
                    addedAt = o.optLong("addedAt"),
                    mime = o.optString("mime", "video/mp4"),
                    ext = ext,
                    encrypted = encrypted
                )
            }
            out.sortedByDescending { it.addedAt }
        }.getOrDefault(emptyList())
        cachedRaw = raw
        cachedItems = parsed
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
                }
            )
        }
        val json = arr.toString()
        cachedRaw = json
        cachedItems = sorted
        prefs(context).edit().putString(KEY, json).apply()
    }

    @Synchronized
    private fun add(context: Context, item: Item) {
        write(context, listOf(item) + all(context).filterNot { it.id == item.id })
    }

    fun totalSize(context: Context): Long = all(context).sumOf { it.sizeBytes }

    // ---------------------------------------------------------------- 操作

    fun newId(): String = UUID.randomUUID().toString().replace("-", "")

    /**
     * 文件已经躺在私密目录里时，只做登记、不搬动。
     *
     * 这是「直接下到私密空间」的关键：yt-dlp 的 -o 直接指向 vault 目录，
     * 下完这里登记一下就算入库，中间没有任何可能失败的搬运环节。
     */
    @Synchronized
    fun register(context: Context, id: String, file: File, displayName: String): Item {
        val item = Item(
            id = id,
            name = displayName.ifBlank { file.name },
            sizeBytes = file.length(),
            addedAt = System.currentTimeMillis(),
            mime = MediaExport.mimeOf(file),
            ext = file.extension.lowercase(Locale.ROOT).ifBlank { "mp4" },
            encrypted = false
        )
        add(context, item)
        return item
    }

    /** 清掉下载中断留下的碎片（.part / .ytdl / 空文件 / yt-dlp 的 .f137.mp4 中间片） */
    fun cleanPartials(context: Context) {
        runCatching {
            dir(context).listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val junk = f.name.endsWith(".part") ||
                    f.name.endsWith(".ytdl") ||
                    f.name.endsWith(".temp") ||
                    f.length() == 0L ||
                    FRAGMENT_RE.containsMatchIn(f.name)
                if (junk) runCatching { f.delete() }
            }
        }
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
            encrypted = false
        )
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
            src.copyTo(dst, overwrite = true)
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
        val tmp = File(tmpDir(context), item.id + "_" + sanitize(item.name))
        if (VaultChunked.decryptAll(dataFile(context, item), tmp)) tmp else null
    }

    /** 导出到 下载/VidSave。明文直接复制，加密的才解密 */
    suspend fun exportToDownloads(context: Context, item: Item): Uri? =
        withContext(Dispatchers.IO) {
            val src = dataFile(context, item)
            if (!src.isFile) return@withContext null

            if (looksLikeMedia(src)) {
                return@withContext MediaExport.toDownloads(context, src, item.name)
            }

            val tmp = File(tmpDir(context), item.id + "_" + sanitize(item.name))
            try {
                if (!VaultChunked.decryptAll(src, tmp)) return@withContext null
                MediaExport.toDownloads(context, tmp, item.name)
            } finally {
                runCatching { tmp.delete() }
            }
        }

    @Synchronized
    fun delete(context: Context, item: Item): Boolean {
        val removed = runCatching { dataFile(context, item).delete() }.getOrDefault(false)
        write(context, all(context).filterNot { it.id == item.id })
        return removed
    }

    /** 清空：删所有数据 + 元数据 */
    @Synchronized
    fun clearAll(context: Context) {
        runCatching { dir(context).listFiles()?.forEach { it.delete() } }
        cachedRaw = null
        cachedItems = emptyList()
        write(context, emptyList())
    }

    /** 连加密密钥一起销毁 */
    fun wipeEverything(context: Context) {
        clearAll(context)
        VaultCrypto.destroyKey()
        VaultAuth.reset(context)
        cleanTmp(context)
    }

    fun cleanTmp(context: Context) {
        runCatching { tmpDir(context).listFiles()?.forEach { it.delete() } }
    }

    private fun sanitize(name: String): String =
        name.replace(SANITIZE_RE, "_").take(80)
}
