package com.vidsave.app.util

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

/**
 * 通用格式化与 URL 轻量解析工具，供 DownloadEngine / DirectDownloader / VaultStore / HistoryStore / MainActivity 等复用。
 */
object FormatUtil {

    /** 将字节数格式化为人类可读体积（固定使用 Locale.US 小数点，确保展示与单测一致） */
    fun humanSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
        bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    /** 安全提取 URL 的 origin（`scheme://host[:port]`），非默认端口保留端口号，非法输入回退原串 */
    fun originOf(url: String): String = runCatching {
        val u = URI(url)
        val scheme = u.scheme?.takeIf { it.isNotBlank() } ?: return@runCatching url
        val host = u.host?.takeIf { it.isNotBlank() } ?: return@runCatching url
        val port = u.port
        val isDefaultPort = port == -1 ||
            (scheme.equals("http", ignoreCase = true) && port == 80) ||
            (scheme.equals("https", ignoreCase = true) && port == 443)
        if (isDefaultPort) "$scheme://$host" else "$scheme://$host:$port"
    }.getOrDefault(url)

    /** 日志脱敏：仅保留 host 与 path，剔除 query/fragment 中可能包含的 token/sign/expires 等敏感参数 */
    fun redactUrl(url: String): String = runCatching {
        val u = URI(url)
        val host = u.host?.takeIf { it.isNotBlank() }
            ?: return@runCatching url.substringBefore('?').substringBefore('#')
        val path = u.rawPath.orEmpty()
        "$host$path"
    }.getOrElse {
        url.substringBefore('?').substringBefore('#')
    }

    /**
     * 原子重命名替换：Linux/Android 同目录下 renameTo 本身即原子覆盖；
     * API 26+ / JVM 额外优先走 `Files.move(REPLACE_EXISTING[, ATOMIC_MOVE])`（Windows 与真机都成立）；
     * 任何路径都绝不“先删旧 target 再重试”，防止二次失败导致新旧双丢。
     */
    fun atomicMove(tmp: File, target: File): Boolean {
        if (nioMoveAvailable) {
            if (nioMove(tmp, target, atomic = true)) return true
            if (nioMove(tmp, target, atomic = false)) return true
        }
        if (tmp.renameTo(target)) return true
        if (tmp.exists()) runCatching { tmp.delete() }
        return false
    }

    /** 仅在真机 API 26+ 或 JVM 单测启用 java.nio.file，API 24/25 保持纯 renameTo 路径 */
    private val nioMoveAvailable: Boolean by lazy {
        val isAndroid = System.getProperty("java.vm.name").orEmpty().equals("Dalvik", ignoreCase = true)
        !isAndroid || runCatching { android.os.Build.VERSION.SDK_INT >= 26 }.getOrDefault(false)
    }

    private fun nioMove(tmp: File, target: File, atomic: Boolean): Boolean = runCatching {
        if (atomic) {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } else {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        true
    }.getOrDefault(false)
}
