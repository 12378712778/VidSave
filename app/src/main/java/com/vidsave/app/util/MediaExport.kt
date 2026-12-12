package com.vidsave.app.util

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.FileUtils
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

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

    const val SUBNOVA_PACKAGE = "com.subnova.app"

    /** QQ 浏览器的包名（含国际版兜底） */
    private val QQ_BROWSER_PACKAGES = listOf(
        "com.tencent.mtt",
        "com.tencent.mtt.intl"
    )

    fun mimeOf(file: File): String = when (file.extension.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "mp3", "m4a" -> "audio/mp4"
        "opus", "ogg" -> "audio/ogg"
        else -> "video/*"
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

    private fun exportViaMediaStore(context: Context, file: File, displayName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(file))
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

        val ok = try {
            // Android Q+ 使用内核级 sendfile/splice 零拷贝通道，导出大视频速度提升数倍
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { input -> FileUtils.copy(input, out) }
                }
            } else {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out, 256 * 1024) }
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "copy failed", e)
            false
        }

        if (!ok) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }

        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        runCatching { resolver.update(uri, done, null, null) }
        return uri
    }

    private fun exportLegacy(context: Context, file: File, displayName: String): Uri? {
        val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(base, "VidSave")
        if (!dir.isDirectory && !dir.mkdirs()) return null

        val dst = File(dir, displayName)
        return try {
            copyFileZeroCopy(file, dst)
            MediaScannerConnection.scanFile(context, arrayOf(dst.absolutePath), null, null)
            Uri.fromFile(dst)
        } catch (e: Exception) {
            Log.e(TAG, "legacy copy failed", e)
            null
        }
    }

    // ------------------------------------------------------------ QQ 浏览器

    fun isQqBrowserInstalled(context: Context): Boolean =
        QQ_BROWSER_PACKAGES.any { pkg ->
            runCatching {
                context.packageManager.getPackageInfo(pkg, 0)
                true
            }.getOrDefault(false)
        }

    /**
     * 用 QQ 浏览器打开这个文件。到达后长按文件 →「迁入私密空间」即可。
     * @return 是否成功唤起
     */
    fun openInQqBrowser(context: Context, uri: Uri, mime: String): Boolean {
        for (pkg in QQ_BROWSER_PACKAGES) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                setPackage(pkg)
            }
            try {
                context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // 换下一个包名
            } catch (e: Exception) {
                Log.e(TAG, "openInQqBrowser failed for $pkg", e)
            }
        }
        return false
    }

    // ------------------------------------------------------------ SubNova 导字幕

    fun isSubNovaInstalled(context: Context): Boolean =
        runCatching {
            context.packageManager.getPackageInfo(SUBNOVA_PACKAGE, 0)
            true
        }.getOrDefault(false)

    /**
     * 一键把本地视频发往 SubNova 导字幕；未安装时自动退回系统分享面板。
     * 经由 FileProvider 授予只读 URI 权限，零拷贝、不落公共相册。
     */
    fun sendToSubNovaOrShare(
        context: Context,
        file: File,
        displayName: String,
        mime: String = "video/mp4"
    ): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.onFailure {
            Log.e(TAG, "FileProvider.getUriForFile failed for ${file.absolutePath}", it)
        }.getOrNull() ?: return false

        val safeMime = mime.ifBlank { "video/mp4" }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = safeMime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, displayName)
            putExtra(Intent.EXTRA_SUBJECT, displayName)
            clipData = ClipData.newRawUri(displayName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is android.app.Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        return try {
            if (isSubNovaInstalled(context)) {
                val subNovaIntent = Intent(intent).apply {
                    setPackage(SUBNOVA_PACKAGE)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }
                runCatching {
                    context.grantUriPermission(
                        SUBNOVA_PACKAGE,
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                try {
                    context.startActivity(subNovaIntent)
                    return true
                } catch (_: ActivityNotFoundException) {
                    runCatching {
                        context.revokeUriPermission(
                            SUBNOVA_PACKAGE,
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                }
            }
            val chooser = Intent.createChooser(intent, "发送到").apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(chooser)
            true
        } catch (e: Exception) {
            Log.e(TAG, "sendToSubNovaOrShare failed", e)
            false
        }
    }

    /** 没有 QQ 浏览器时退回到系统分享面板 */
    fun shareFile(context: Context, uri: Uri, mime: String): Boolean {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            val chooser = Intent.createChooser(intent, "发送到").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (e: Exception) {
            Log.e(TAG, "shareFile failed", e)
            false
        }
    }

    /** 使用 FileChannel.transferTo 零拷贝复制文件，绕过 JVM 堆缓冲 */
    fun copyFileZeroCopy(src: File, dst: File) {
        FileInputStream(src).channel.use { inCh ->
            FileOutputStream(dst).channel.use { outCh ->
                val size = inCh.size()
                var pos = 0L
                while (pos < size) {
                    val moved = inCh.transferTo(pos, size - pos, outCh)
                    if (moved <= 0L) break
                    pos += moved
                }
            }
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
