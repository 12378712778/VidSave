package com.vidsave.app.util

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 探一下 ffmpeg 到底能不能跑起来。
 *
 * youtubedl-android 的打包方式是这样的：
 *  - 真正的 ffmpeg 可执行文件打成 `lib/<abi>/libffmpeg.so`，装包时由系统解到 nativeLibraryDir
 *  - 它动态依赖的 libav*.so 压在 `libffmpeg.zip.so` 里，由 `FFmpeg.init()` 解到
 *    `noBackupFilesDir/youtubedl-android/packages/ffmpeg/usr/lib`
 *  - 真正调用时，YoutubeDL 给 yt-dlp 传 `--ffmpeg-location <nativeLibraryDir>/libffmpeg.so`，
 *    并把上面的 usr/lib 塞进 `LD_LIBRARY_PATH`
 *
 * 这条链上任何一环断了，`ffmpeg -version` 就跑不起来，yt-dlp 只会说一句
 * 「ffmpeg not found」—— 于是音视频合并不了。所以这里自己跑一次，把真实原因留下来。
 */
object FfmpegCheck {

    private const val TAG = "VidSave"

    data class Status(
        /** true = 能跑，可以走 ffmpeg 合并那条老路 */
        val usable: Boolean,
        /** 内核页大小。4096 正常，16384 说明是 16KB 页机型 */
        val pageSize: Long,
        /** 给人看的原因（成功时是版本号） */
        val reason: String
    )

    /** App 那边 FFmpeg.init() 跑完就 countDown，避免下载服务在初始化没完时误判 */
    private val ready = CountDownLatch(1)

    /** 可中断互斥锁，替代 synchronized(this) 以支持 runInterruptible(Dispatchers.IO) 及时响应取消 */
    internal val probeLock = ReentrantLock()

    @Volatile
    private var cached: Status? = null

    fun markReady() {
        ready.countDown()
    }

    /** 仅读内存缓存（不加锁、不触发探测），命中有效缓存时可直接复用 */
    fun cachedStatus(context: Context): Status? = validCached(context)

    internal fun setCachedForTest(status: Status?) {
        cached = status
    }

    private const val CACHE_PREF = "vidsave_ffmpeg_cache"

    private fun appStamp(context: Context): String {
        val updateTime = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        return "${updateTime}_${pageSize()}"
    }

    internal fun ffmpegBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    internal fun ldLibraryPath(context: Context): String {
        val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
        return listOf("python", "ffmpeg", "aria2c")
            .map { File(packages, "$it/usr/lib") }
            .joinToString(":") { it.absolutePath }
    }

    private fun ffmpegLibDir(context: Context): File =
        File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib")

    private fun hasFfmpegBinary(context: Context): Boolean {
        val bin = ffmpegBinary(context)
        return bin.isFile && bin.length() > 0L
    }

    private fun hasFfmpegLibs(context: Context): Boolean {
        val libDir = ffmpegLibDir(context)
        if (!libDir.isDirectory) return false
        val files = libDir.listFiles { f -> f.isFile && (f.name.endsWith(".so") || f.name.contains(".so.")) }
        return !files.isNullOrEmpty()
    }

    private fun hasFfmpegRuntimeFiles(context: Context): Boolean =
        hasFfmpegBinary(context) && hasFfmpegLibs(context)

    private fun isMissingLibraryReason(reason: String): Boolean {
        return reason.contains("not found", ignoreCase = true) ||
            reason.contains("cannot open shared object", ignoreCase = true) ||
            reason.contains("no such file", ignoreCase = true) ||
            reason.contains("找不到") ||
            reason.contains("不存在") ||
            reason.contains("目录是空的") ||
            (reason.contains("library", ignoreCase = true) &&
                (reason.contains("missing", ignoreCase = true) ||
                    reason.contains("unable to locate", ignoreCase = true)))
    }

    internal fun isDeterministicIncompatibility(
        status: Status,
        initFinished: Boolean = ready.count == 0L
    ): Boolean {
        if (status.usable) return false
        val r = status.reason
        // 仅当 FFmpeg.init() 尚未完成（ready.count > 0）时将缺库视为瞬态错误拒绝缓存；
        // 初始化完成后（ready.count == 0L）仍缺库属于确定性不可用，允许负缓存避免每次下载重复 fork 必败探测。
        if (isMissingLibraryReason(r)) return initFinished
        return r.contains("16KB", ignoreCase = true) ||
            r.contains("16 KB", ignoreCase = true) ||
            r.contains("Exec format error", ignoreCase = true) ||
            r.contains("not executable", ignoreCase = true) ||
            r.contains("unexpected e_machine", ignoreCase = true) ||
            r.contains("instead of 64-bit", ignoreCase = true) ||
            r.contains("instead of 32-bit", ignoreCase = true) ||
            r.contains("CANNOT LINK", ignoreCase = true) ||
            r.contains("动态链接失败") ||
            r.contains("Permission denied", ignoreCase = true) ||
            r.contains("没有执行权限") ||
            r.contains("没有 libffmpeg.so")
    }

    private fun validCached(context: Context): Status? {
        val hit = cached ?: return null
        if (!hit.usable || hasFfmpegRuntimeFiles(context)) return hit
        cached = null
        return null
    }

    fun status(context: Context): Status {
        validCached(context)?.let { return it }
        try {
            probeLock.lockInterruptibly()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            val interrupted = Status(false, pageSize(), "探测被中断")
            Log.i(TAG, "ffmpeg probe interrupted while waiting lock pageSize=${interrupted.pageSize}")
            return interrupted
        }
        try {
            validCached(context)?.let { return it }
            val stamp = appStamp(context)
            val sp = runCatching { context.getSharedPreferences(CACHE_PREF, Context.MODE_PRIVATE) }.getOrNull()
            if (sp != null && sp.getString("stamp", null) == stamp && sp.getBoolean("usable", false)) {
                if (hasFfmpegRuntimeFiles(context)) {
                    val hit = Status(
                        usable = true,
                        pageSize = pageSize(),
                        reason = sp.getString("reason", "cached").orEmpty()
                    )
                    cached = hit
                    return hit
                } else {
                    runCatching { sp.edit().clear().apply() }
                }
            }
            // 最多等 20 秒，等不到也照常探测（至少能给出页大小和各路径状态）
            try {
                ready.await(20, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                val interrupted = Status(false, pageSize(), "探测被中断")
                Log.i(TAG, "ffmpeg probe interrupted while waiting ready pageSize=${interrupted.pageSize}")
                return interrupted
            }

            val s = try {
                probe(context)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                val interrupted = Status(false, pageSize(), "探测被中断")
                Log.i(TAG, "ffmpeg probe interrupted pageSize=${interrupted.pageSize}")
                return interrupted
            } catch (t: Throwable) {
                Status(false, pageSize(), "探测异常 ${t.javaClass.simpleName}: ${t.message ?: ""}")
            }
            if (Thread.currentThread().isInterrupted) {
                Log.i(TAG, "ffmpeg probe interrupted usable=${s.usable} pageSize=${s.pageSize} reason=${s.reason}")
                return s
            }
            if (s.usable) {
                cached = s
                if (sp != null) {
                    runCatching {
                        sp.edit()
                            .putString("stamp", stamp)
                            .putBoolean("usable", true)
                            .putString("reason", s.reason)
                            .apply()
                    }
                }
            } else if (isDeterministicIncompatibility(s)) {
                cached = s
            }
            Log.i(TAG, "ffmpeg probe usable=${s.usable} pageSize=${s.pageSize} reason=${s.reason}")
            return s
        } finally {
            probeLock.unlock()
        }
    }

    fun pageSize(): Long = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(0L)

    private fun probe(context: Context): Status {
        val page = pageSize()

        val bin = ffmpegBinary(context)
        if (!bin.isFile || bin.length() == 0L) {
            return Status(
                false, page,
                "nativeLibraryDir 里没有 libffmpeg.so（${bin.absolutePath}，" +
                    "长度 ${if (bin.isFile) bin.length() else -1}）"
            )
        }

        val libDir = ffmpegLibDir(context)
        if (!libDir.isDirectory) {
            return Status(false, page, "FFmpeg.init() 没解出依赖库：${libDir.absolutePath} 不存在")
        }
        val soCount = libDir.listFiles { f -> f.name.endsWith(".so") || f.name.contains(".so.") }?.size ?: 0
        if (soCount == 0) {
            return Status(false, page, "依赖库目录是空的：${libDir.absolutePath}")
        }

        // 和 YoutubeDL 真正执行时用的环境保持一致：python / ffmpeg / aria2c 三个 usr/lib 都进去
        val ldPath = ldLibraryPath(context)

        // 真跑一次。能跑通的标志是拿到 "ffmpeg version ..."；跑不通的话
        // 动态链接器会把原因写在 stderr（比如 "library ... not found"、"not 16 KB aligned"）
        val out = StringBuilder()
        val exit: Int
        var proc: Process? = null
        try {
            val pb = ProcessBuilder(listOf(bin.absolutePath, "-version"))
            pb.environment()["LD_LIBRARY_PATH"] = ldPath
            pb.redirectErrorStream(true)
            val p = pb.start()
            proc = p
            val reader = Thread {
                runCatching {
                    p.inputStream.bufferedReader().forEachLine {
                        if (out.length < 1200) out.append(it).append('\n')
                    }
                }
            }
            reader.isDaemon = true
            reader.start()

            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                runCatching { p.destroyForcibly() }
                return Status(false, page, "libffmpeg.so -version 10 秒没返回（卡住了）")
            }
            reader.join(1000)
            exit = p.exitValue()
        } catch (_: InterruptedException) {
            runCatching { proc?.destroyForcibly() }
            Thread.currentThread().interrupt()
            return Status(false, page, "探测被中断")
        } catch (t: Throwable) {
            runCatching { proc?.destroyForcibly() }
            return Status(false, page, "启动 libffmpeg.so 失败：${t.javaClass.simpleName}: ${t.message ?: ""}")
        }

        val text = out.toString().trim()
        val versionLine = text.lineSequence().firstOrNull { it.startsWith("ffmpeg version") }
        if (exit == 0 && versionLine != null) {
            return Status(true, page, versionLine.take(80))
        }

        val hint = when {
            text.contains("not found", true) -> "依赖库找不到（LD_LIBRARY_PATH 没生效？）"
            text.contains("16 KB", true) || text.contains("16KB", true) -> "库不是 16KB 页对齐"
            text.contains("CANNOT LINK", true) -> "动态链接失败"
            text.contains("Permission denied", true) -> "没有执行权限"
            else -> "退出码 $exit"
        }
        val detail = text.take(260).replace('\n', ' ')
        return Status(false, page, "$hint（exit=$exit）$detail")
    }
}
