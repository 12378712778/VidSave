package com.vidsave.app.util

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.FileUtils
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * 把下载好的文件放进「下载/VidSave」。
 *
 * 为什么不直接塞 QQ 浏览器的私密空间：
 * 私密空间在 Android/data/com.tencent.mtt/files/.private/，是腾讯的 app 专属目录。
 * 分区存储下 targetSdk 29+ 的第三方应用完全不可写；即便绕过去了，
 * 那里面是 QQ 浏览器自己加密的文件，明文放进去它也读不出来。
 * 所以这里只管落到公共下载目录，剩下的迁入动作由用户在 QQ 浏览器里点。
 */
object MediaExport {

    private const val TAG = "VidSave"
    private const val ZERO_COPY_MAX_CHUNK = 8L * 1024 * 1024
    private const val MAX_SAFE_FILENAME_UTF8_BYTES = 200
    private val CONTROL_CHAR_RE = Regex("[\\u0000-\\u001F\\u007F]")
    private val ILLEGAL_NAME_RE = Regex("[/\\\\:*?\"<>|]")

    const val SUBNOVA_PACKAGE = "com.subnova.app"

    fun mimeOf(file: File): String = mimeOfName(file.name)

    fun mimeOfName(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "ts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "opus", "ogg" -> "audio/ogg"
        else -> "application/octet-stream"
    }

    fun isVideo(file: File): Boolean =
        file.extension.lowercase() in setOf("mp4", "m4v", "webm", "mkv", "mov", "flv", "ts")

    /**
     * 落到 下载目录/VidSave。
     * @param displayName 对外显示的文件名，默认用 [file] 自己的名字。
     *        私密空间导出时数据文件是随机 id，得把原名传进来。
     * @return 可分享的 content Uri，失败返回 null
     */
    fun toDownloads(context: Context, file: File, displayName: String = file.name): Uri? {
        if (!file.isFile || file.length() == 0L) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportViaMediaStore(context, file, displayName)
        } else {
            exportLegacy(context, file, displayName)
        }
    }

    /**
     * 清洗导出文件名：剔除控制字符、替换非法路径字符、拒绝 "." / ".." 与前导点号，并按 UTF-8 字节安全截断。
     */
    internal fun sanitizeFileName(raw: String, fallback: String = "video"): String {
        fun cleanOnce(input: String): String {
            val stripped = input
                .replace(CONTROL_CHAR_RE, "")
                .replace(ILLEGAL_NAME_RE, "_")
                .trim()
                .trimStart { it == '.' || it.isWhitespace() }
                .trim()
            if (stripped.isEmpty() || stripped == "." || stripped == "..") return ""
            return stripped
        }

        val candidate = cleanOnce(raw).ifEmpty { cleanOnce(fallback) }.ifEmpty { "video" }
        return truncateUtf8FileName(candidate, MAX_SAFE_FILENAME_UTF8_BYTES)
    }

    private fun truncateUtf8FileName(name: String, maxBytes: Int): String {
        if (name.toByteArray(Charsets.UTF_8).size <= maxBytes) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && dot < name.length - 1) {
            val rawExt = name.substring(dot)
            if (rawExt.toByteArray(Charsets.UTF_8).size <= 16) rawExt else ""
        } else {
            ""
        }
        val stem = if (ext.isNotEmpty()) name.substring(0, dot) else name
        val maxStemBytes = (maxBytes - ext.toByteArray(Charsets.UTF_8).size).coerceAtLeast(1)
        val sb = StringBuilder(stem.length)
        var usedBytes = 0
        var i = 0
        while (i < stem.length) {
            val cp = stem.codePointAt(i)
            val charCount = Character.charCount(cp)
            val piece = stem.substring(i, i + charCount)
            val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
            if (usedBytes + pieceBytes > maxStemBytes) break
            sb.append(piece)
            usedBytes += pieceBytes
            i += charCount
        }
        val truncatedStem = sb.toString().trimEnd().trimStart { it == '.' || it.isWhitespace() }
        val safeStem = if (truncatedStem.isEmpty() || truncatedStem == "." || truncatedStem == "..") "video" else truncatedStem
        return safeStem + ext
    }

    private fun exportViaMediaStore(context: Context, file: File, displayName: String): Uri? {
        val safeName = sanitizeFileName(displayName, file.name)
        val resolvedMime = mimeOfName(safeName).let { m ->
            if (m == "application/octet-stream") mimeOf(file) else m
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, resolvedMime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/VidSave"
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = try {
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) {
            Log.e(TAG, "insert failed", e)
            null
        } ?: return null

        val expectedSize = file.length()
        val ok = try {
            // Android Q+ 使用内核级 sendfile/splice 零拷贝通道，导出大视频速度提升数倍
            resolver.openOutputStream(uri)?.use { out ->
                val copied = file.inputStream().use { input -> FileUtils.copy(input, out) }
                copied == expectedSize
            } == true
        } catch (e: Exception) {
            Log.e(TAG, "copy failed", e)
            false
        }

        if (!ok) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }

        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        val updated = try {
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "clear IS_PENDING failed", e)
            0
        }
        if (updated <= 0) {
            Log.e(TAG, "clear IS_PENDING returned $updated, removing pending MediaStore row")
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        return uri
    }

    private fun exportLegacy(context: Context, file: File, displayName: String): Uri? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "exportLegacy skipped: missing WRITE_EXTERNAL_STORAGE permission")
            return null
        }

        val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(base, "VidSave")
        if (!dir.isDirectory && !dir.mkdirs()) return null

        val safeName = sanitizeFileName(displayName, file.name)
        val dst = uniqueFile(dir, safeName)
        return try {
            copyFileZeroCopy(file, dst)
            val uri = runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", dst)
            }.onFailure { e ->
                Log.e(TAG, "FileProvider.getUriForFile failed for legacy export: ${dst.absolutePath}", e)
            }.getOrNull()
            if (uri == null) {
                runCatching { dst.delete() }
                return null
            }
            MediaScannerConnection.scanFile(context, arrayOf(dst.absolutePath), null, null)
            uri
        } catch (e: Exception) {
            runCatching { dst.delete() }
            Log.e(TAG, "legacy copy failed", e)
            null
        }
    }

    private fun uniqueFile(dir: File, displayName: String): File {
        var candidate = File(dir, displayName)
        if (!candidate.exists()) return candidate
        val dot = displayName.lastIndexOf('.')
        val stem = if (dot > 0) displayName.substring(0, dot) else displayName
        val ext = if (dot > 0) displayName.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem($index)$ext")
            index++
        }
        return candidate
    }

    // ------------------------------------------------------------ SubNova 导字幕

    fun isSubNovaInstalled(context: Context): Boolean =
        runCatching {
            context.packageManager.getPackageInfo(SUBNOVA_PACKAGE, 0)
            true
        }.getOrDefault(false)

    enum class SubNovaSendResult {
        OK,
        SUBNOVA_UNAVAILABLE,
        FAILED
    }

    /**
     * 一键把本地视频发往 SubNova 导字幕。
     * 经由 FileProvider 授予只读 URI 权限，零拷贝、不落公共相册。
     * 未安装或版本不支持 ACTION_SEND 时不回退系统分享面板，直接撤销权限并返回 SUBNOVA_UNAVAILABLE。
     */
    fun sendToSubNova(
        context: Context,
        file: File,
        displayName: String,
        mime: String = "video/mp4"
    ): SubNovaSendResult {
        if (!file.isFile || file.length() == 0L) return SubNovaSendResult.FAILED
        if (!isSubNovaInstalled(context)) return SubNovaSendResult.SUBNOVA_UNAVAILABLE
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.onFailure {
            Log.e(TAG, "FileProvider.getUriForFile failed for ${file.absolutePath}", it)
        }.getOrNull() ?: return SubNovaSendResult.FAILED

        val safeMime = mime.ifBlank { "video/mp4" }
        val subNovaIntent = Intent(Intent.ACTION_SEND).apply {
            type = safeMime
            setPackage(SUBNOVA_PACKAGE)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, displayName)
            putExtra(Intent.EXTRA_SUBJECT, displayName)
            clipData = ClipData.newRawUri(displayName, uri)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }

        return try {
            runCatching {
                context.grantUriPermission(
                    SUBNOVA_PACKAGE,
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            context.startActivity(subNovaIntent)
            SubNovaSendResult.OK
        } catch (_: ActivityNotFoundException) {
            runCatching {
                context.revokeUriPermission(
                    SUBNOVA_PACKAGE,
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            SubNovaSendResult.SUBNOVA_UNAVAILABLE
        } catch (e: Exception) {
            runCatching {
                context.revokeUriPermission(
                    SUBNOVA_PACKAGE,
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            Log.e(TAG, "sendToSubNova failed", e)
            SubNovaSendResult.FAILED
        }
    }

    /** 使用 FileChannel.transferTo 零拷贝复制文件（单次上限 8MB，失败回退流拷贝并校验完整字节数） */
    fun copyFileZeroCopy(src: File, dst: File) {
        var size = 0L
        var pos = 0L
        try {
            FileInputStream(src).use { fis ->
                FileOutputStream(dst).use { fos ->
                    val inCh = fis.channel
                    val outCh = fos.channel
                    size = inCh.size()
                    while (pos < size) {
                        val count = minOf(ZERO_COPY_MAX_CHUNK, size - pos)
                        val moved = inCh.transferTo(pos, count, outCh)
                        if (moved <= 0L) {
                            inCh.position(pos)
                            outCh.position(pos)
                            val buf = ByteArray(256 * 1024)
                            while (pos < size) {
                                val read = fis.read(buf)
                                if (read <= 0) break
                                fos.write(buf, 0, read)
                                pos += read
                            }
                            break
                        }
                        pos += moved
                    }
                    fos.flush()
                }
            }
            if (pos != size || dst.length() != size) {
                runCatching { dst.delete() }
                throw IOException("copyFileZeroCopy size mismatch: pos=$pos, dst=${dst.length()}, expected=$size")
            }
        } catch (e: IOException) {
            runCatching { dst.delete() }
            throw e
        } catch (t: Throwable) {
            runCatching { dst.delete() }
            throw IOException("copyFileZeroCopy failed: ${t.message}", t)
        }
    }

    /** 在公共 下载/VidSave 目录中查找指定文件名对应的可打开 Uri 与 MIME 类型 */
    fun resolvePublicDownloadUri(context: Context, fileName: String): Pair<Uri, String>? {
        val name = fileName.trim()
        if (name.isEmpty() ||
            name == "." ||
            name == ".." ||
            name.contains('/') ||
            name.contains('\\') ||
            name.any { it.code < 0x20 || it.code == 0x7F }
        ) {
            return null
        }
        val fallbackMime = mimeOfName(name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.RELATIVE_PATH
            )
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
            val args = arrayOf(name)
            val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            val expectedRelPath = "${Environment.DIRECTORY_DOWNLOADS}/VidSave"
            runCatching {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    sortOrder
                )?.use { cursor ->
                    val idIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val mimeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                    val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    while (cursor.moveToNext()) {
                        val rel = if (relIdx >= 0) cursor.getString(relIdx).orEmpty().trimEnd('/') else ""
                        if (!rel.equals(expectedRelPath, ignoreCase = true)) continue
                        val id = cursor.getLong(idIdx)
                        val rowMime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                        val contentUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        return contentUri to (rowMime?.takeIf { it.isNotBlank() } ?: fallbackMime)
                    }
                }
            }
            return null
        }
        val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val vidSaveDir = File(base, "VidSave")
        val file = File(vidSaveDir, name)
        val canonicalDir = runCatching { vidSaveDir.canonicalPath }.getOrNull() ?: return null
        val canonicalFile = runCatching { file.canonicalPath }.getOrNull() ?: return null
        if (!canonicalFile.startsWith(canonicalDir + File.separator)) return null
        if (!file.isFile) return null
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull() ?: return null
        return uri to fallbackMime
    }

    /** 查找并拉起系统播放器打开公共下载目录中的公开视频；可复用已缓存的 Uri/MIME */
    suspend fun openPublicDownload(
        activity: Activity,
        fileName: String,
        cachedTarget: Pair<Uri, String>? = null,
        missingMessage: String = "未在 下载/VidSave 找到该文件（可能已移动、删除或存于私密空间）"
    ): Boolean {
        val target = cachedTarget ?: withContext(Dispatchers.IO) {
            resolvePublicDownloadUri(activity, fileName)
        }
        if (activity.isFinishing || activity.isDestroyed) return false
        if (target == null) {
            Toast.makeText(activity, missingMessage, Toast.LENGTH_SHORT).show()
            return false
        }
        val (uri, mime) = target
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime.ifBlank { "video/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return try {
            activity.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, "没有找到可播放该视频的应用", Toast.LENGTH_SHORT).show()
            false
        } catch (_: Exception) {
            Toast.makeText(activity, "无法打开该视频，请到 下载/VidSave 查看", Toast.LENGTH_SHORT).show()
            false
        }
    }

    /** 清理应用私有下载目录里的中间文件 */
    fun cleanWorkDir(dir: File) {
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".part") || f.name.endsWith(".ytdl") ||
                    f.name.endsWith(".temp") || f.name.startsWith(".") ||
                    f.length() == 0L
                ) {
                    f.delete()
                }
            }
        }
    }
}
