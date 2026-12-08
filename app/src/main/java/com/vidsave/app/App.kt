package com.vidsave.app

import android.app.Application
import android.util.Log
import com.vidsave.app.util.CrashLog
import com.vidsave.app.util.FfmpegCheck
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class App : Application() {

    companion object {
        const val TAG = "VidSave"

        lateinit var instance: App
            private set
    }

    val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * null  = 引擎正在初始化
     * ""    = 就绪（版本号未知）
     * 其它   = 版本号，或 "ERR: ..." 表示失败
     */
    val engineState = MutableStateFlow<String?>(null)

    override fun onCreate() {
        super.onCreate()
        instance = this
        CrashLog.install(this)
        bootEngines()
    }

    private fun bootEngines() {
        io.launch {
            try {
                val t0 = System.currentTimeMillis()
                YoutubeDL.getInstance().init(this@App)
                Log.i(TAG, "yt-dlp runtime ready in ${System.currentTimeMillis() - t0}ms")

                try {
                    FFmpeg.getInstance().init(this@App)
                    Log.i(TAG, "ffmpeg ready")
                } catch (e: Throwable) {
                    Log.w(TAG, "ffmpeg init failed (merge may not work)", e)
                } finally {
                    // 让下载服务知道「初始化已经跑完了」，否则它会误判成 ffmpeg 缺失
                    FfmpegCheck.markReady()
                }

                // 光 init 成功不代表能跑：二进制在 nativeLibraryDir，依赖库在 noBackupFilesDir，
                // 真跑一次 `-version` 才知道这台机到底能不能用（16KB 页机型上老库会直接加载失败）
                val ff = FfmpegCheck.status(this@App)
                Log.i(TAG, "ffmpeg usable=${ff.usable} page=${ff.pageSize} why=${ff.reason}")

                val version = runCatching { YoutubeDL.getInstance().version(this@App) }
                    .getOrNull()
                Log.i(TAG, "yt-dlp version = $version")
                engineState.value = (version ?: "") + if (ff.usable) " · 合并✓" else " · 合并✗"
            } catch (e: Throwable) {
                Log.e(TAG, "engine init failed", e)
                engineState.value = "ERR: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }
}
