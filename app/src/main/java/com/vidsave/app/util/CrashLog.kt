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

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { write(app, thread, error) }
            // 交回系统，该弹的崩溃框照弹
            previous?.uncaughtException(thread, error)
        }
    }

    private fun write(context: Context, thread: Thread, error: Throwable) {
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))
        val header = "thread=${thread.name}\ntime=${System.currentTimeMillis()}\n\n"
        File(context.filesDir, FILE).writeText((header + sw).take(MAX_CHARS))
    }

    /** 手动记一笔，不依赖全局 handler（Activity 内部 catch 到的用这个） */
    fun forceWrite(context: Context, tag: String, error: Throwable) {
        runCatching {
            val sw = StringWriter()
            error.printStackTrace(PrintWriter(sw))
            val header = "tag=$tag\ntime=${System.currentTimeMillis()}\n\n"
            File(context.filesDir, FILE).writeText((header + sw).take(MAX_CHARS))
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
