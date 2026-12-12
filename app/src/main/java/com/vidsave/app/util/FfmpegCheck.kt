package com.vidsave.app.util

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    @Volatile
    private var cached: Status? = null

    fun markReady() {
        ready.countDown()
    }

    private const val CACHE_PREF = "vidsave_ffmpeg_cache"

    private fun appStamp(context: Context): String {
        val updateTime = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        return "${updateTime}_${pageSize()}"
    }

    fun status(context: Context): Status {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val stamp = appStamp(context)
            val sp = runCatching { context.getSharedPreferences(CACHE_PREF, Context.MODE_PRIVATE) }.getOrNull()
            if (sp != null && sp.getString("stamp", null) == stamp && sp.getBoolean("usable", false)) {
                val hit = Status(
                    usable = true,
                    pageSize = pageSize(),
                    reason = sp.getString("reason", "cached").orEmpty()
                )
                cached = hit
                return hit
            }
            // 最多等 20 秒，等不到也照常探测（至少能给出页大小和各路径状态）
            runCatching { ready.await(20, TimeUnit.SECONDS) }

            val s = runCatching { probe(context) }.getOrElse {
                Status(false, pageSize(), "探测异常 ${it.javaClass.simpleName}: ${it.message ?: ""}")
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
            }
            Log.i(TAG, "ffmpeg probe usable=${s.usable} pageSize=${s.pageSize} reason=${s.reason}")
            return s
        }
    }

    fun pageSize(): Long = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(0L)

    /** 只给 UI 用的一行摘要 */
    fun short(context: Context): String {
        val s = status(context)
        return if (s.usable) "ffmpeg ✓" else "ffmpeg ✗"
    }

    private fun probe(context: Context): Status {
        val page = pageSize()

        val bin = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        if (!bin.isFile || bin.length() == 0L) {
            return Status(
                false, page,
                "nativeLibraryDir 里没有 libffmpeg.so（${bin.absolutePath}，" +
                    "长度 ${if (bin.isFile) bin.length() else -1}）"
            )
        }

        val libDir = File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib")
        if (!libDir.isDirectory) {
            return Status(false, page, "FFmpeg.init() 没解出依赖库：${libDir.absolutePath} 不存在")
        }
        val soCount = libDir.listFiles { f -> f.name.endsWith(".so") || f.name.contains(".so.") }?.size ?: 0
        if (soCount == 0) {
            return Status(false, page, "依赖库目录是空的：${libDir.absolutePath}")
        }

        // 和 YoutubeDL 真正执行时用的环境保持一致：python / ffmpeg / aria2c 三个 usr/lib 都进去
        val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
        val ldPath = listOf("python", "ffmpeg", "aria2c")
            .map { File(packages, "$it/usr/lib") }
            .joinToString(":") { it.absolutePath }

        // 真跑一次。能跑通的标志是拿到 "ffmpeg version ..."；跑不通的话
        // 动态链接器会把原因写在 stderr（比如 "library ... not found"、"not 16 KB aligned"）
        val out = StringBuilder()
        val exit: Int
        try {
            val pb = ProcessBuilder(listOf(bin.absolutePath, "-version"))
            pb.environment()["LD_LIBRARY_PATH"] = ldPath
            pb.redirectErrorStream(true)
            val p = pb.start()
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
        } catch (t: Throwable) {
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
