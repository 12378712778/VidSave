package com.vidsave.app.util

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 把未捕获异常写到文件，下次启动在主页显示。
 *
 * MediaPlayer 这类 native 组件挂掉时，进程会被直接杀，
 * logcat 看不到、用户也只剩一句"闪退了" —— 所以得自己留证据。
 */
object CrashLog {

    private const val FILE = "last_crash.txt"
    private const val MAX_CHARS = 8000

    private val URL_RE = Regex("""https?://[^\s"'<>()\[\]{}]+""", RegexOption.IGNORE_CASE)
    private val USERINFO_RE = Regex("""(https?://)[^/\s@]+@""", RegexOption.IGNORE_CASE)
    private val SENSITIVE_HEADER_RE = Regex(
        """(?im)\b(Cookie|Set-Cookie|Authorization|Proxy-Authorization|X-Auth-Token|X-Csrf-Token)\s*:\s*[^\r\n]+"""
    )
    private val SENSITIVE_JSON_KV_RE = Regex(
        """(?i)("(?:auth_token|ct0|password|passwd|pwd|access_token|refresh_token|id_token|token|api_?key|secret|session(?:id)?|cookie|authorization|sign|sig)"\s*:\s*)(?:"[^"\r\n]*"|[^\s,}\]\r\n]+)"""
    )
    private val SENSITIVE_KV_RE = Regex(
        """(?i)\b(auth_token|ct0|password|passwd|pwd|access_token|refresh_token|id_token|token|api_?key|secret|session(?:id)?|cookie|authorization|sign|sig)\s*([=:])\s*(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,&;'"}\]\r\n]+)"""
    )
    private val VAULT_PATH_RE = Regex(
        """(?i)(?:/[^\s"'<>()\[\]{}]*)?/(?:vault|vault_tmp|vault_handoff|vault_thumbs|handoff)/[^\r\n"'<>()\[\]{}]+"""
    )
    private val VSE_FILE_RE = Regex(
        """(?i)(?:[^\s"'<>()\[\]{}/\\]*[/\\])?[^\s"'<>()\[\]{}/\\]+\.vse(?:\.tmp)?\b"""
    )

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { write(app, thread, error) }
            // 交回系统，该弹的崩溃框照弹
            previous?.uncaughtException(thread, error)
        }
    }

    internal fun sanitize(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = URL_RE.replace(raw) { m ->
            val matched = m.value
            val core = matched.trimEnd(',', '.', ';', ':')
            val suffix = matched.substring(core.length)
            val redacted = USERINFO_RE.replace(FormatUtil.redactUrl(core), "$1[redacted]@")
            redacted + suffix
        }
        out = SENSITIVE_HEADER_RE.replace(out, "$1: [redacted]")
        out = SENSITIVE_JSON_KV_RE.replace(out, "$1\"[redacted]\"")
        out = SENSITIVE_KV_RE.replace(out, "$1$2[redacted]")
        out = VAULT_PATH_RE.replace(out, "[vault-redacted]")
        out = VSE_FILE_RE.replace(out, "[vault-redacted]")
        return out
    }

    private fun write(context: Context, thread: Thread, error: Throwable) {
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))
        val header = "thread=${thread.name}\ntime=${System.currentTimeMillis()}\n\n"
        val safe = runCatching { sanitize(header + sw.toString()) }.getOrElse { header }
        File(context.filesDir, FILE).writeText(safe.take(MAX_CHARS))
    }

    /** 手动记一笔，不依赖全局 handler（Activity 内部 catch 到的用这个） */
    fun forceWrite(context: Context, tag: String, error: Throwable) {
        runCatching {
            val sw = StringWriter()
            error.printStackTrace(PrintWriter(sw))
            val header = "tag=$tag\ntime=${System.currentTimeMillis()}\n\n"
            val safe = runCatching { sanitize(header + sw.toString()) }.getOrElse { header }
            File(context.filesDir, FILE).writeText(safe.take(MAX_CHARS))
        }
    }

    /** 取出上次崩溃记录（取完即删，避免每次都弹） */
    fun take(context: Context): String? {
        val f = File(context.filesDir, FILE)
        if (!f.isFile) return null
        val text = runCatching { f.readText() }.getOrNull()
        runCatching { f.delete() }
        return text?.takeIf { it.isNotBlank() }
    }
}
