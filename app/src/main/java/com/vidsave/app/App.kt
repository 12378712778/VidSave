package com.vidsave.app

import android.app.Activity
import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.vidsave.app.util.CookieStore
import com.vidsave.app.util.CrashLog
import com.vidsave.app.util.FfmpegCheck
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.NetClient
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.VaultAuth
import com.vidsave.app.util.VaultSessionLock
import com.vidsave.app.util.VaultStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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

    private val enginesBooted = AtomicBoolean(false)
    private var startedActivities = 0
    private val networkTracker = NetworkSwitchTracker<Network>()

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 放宽 Android HttpURLConnection 默认仅 5 条的连接池上限，支撑并发 Range 与多路探测
        runCatching {
            System.setProperty("http.keepAlive", "true")
            System.setProperty("http.maxConnections", "24")
        }
        CrashLog.install(this)
        // 提前挂载下载队列持久化并恢复未完成任务，确保冷启动主页即见上次暂停任务，
        // 且早于 HistoryStore.resetStaleDownloading() 执行（冷启动仅排除 QUEUED/RUNNING，避免 PAUSED 在历史页永久卡在下载中）
        runCatching {
            DownloadService.queue.attachPersistence(File(filesDir, DownloadService.QUEUE_STORE_FILE))
            val restoredCount = DownloadService.queue.restorePersisted()
            if (restoredCount > 0) {
                Log.i(TAG, "restored $restoredCount persisted download tasks")
            }
        }.onFailure {
            Log.w(TAG, "restore download queue failed", it)
        }
        registerVaultBackgroundLock()
        registerNetworkCallback()
        // 冷启动优化：状态复位与本地索引预热全部移出主线程，首屏渲染零阻塞
        warmLocalStoresAsync()
        scheduleBootEngines()
    }

    private fun registerVaultBackgroundLock() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

            override fun onActivityStarted(activity: Activity) {
                val wasBackground = startedActivities == 0
                startedActivities++
                if (wasBackground) {
                    io.launch {
                        runCatching { VaultStore.clearActiveHandoff(this@App) }
                    }
                }
            }

            override fun onActivityResumed(activity: Activity) = Unit

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0 && !activity.isChangingConfigurations) {
                    VaultSessionLock.onAppBackgrounded()
                    io.launch {
                        runCatching { VaultStore.clearTransientCaches(this@App) }
                    }
                }
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun registerNetworkCallback() {
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (networkTracker.onAvailable(network)) {
                        NetClient.clearDnsCache()
                        NetClient.evictAllIdleAsync()
                    }
                }

                override fun onLost(network: Network) {
                    if (networkTracker.onLost(network)) {
                        NetClient.clearDnsCache()
                        NetClient.evictAllIdleAsync()
                    }
                }
            })
        }.onFailure {
            Log.w(TAG, "registerDefaultNetworkCallback failed", it)
        }
    }

    private fun warmLocalStoresAsync() {
        io.launch {
            runCatching { Prefs.saveToVault(this@App) }
            runCatching { VaultAuth.isConfigured(this@App) }
            runCatching {
                HistoryStore.resetStaleDownloading(this@App, DownloadService.queue.inFlightUrls())
            }
            // 未解锁私密空间前不预热解密私密索引；冷启动主动清理崩溃残留的临时解密、缩略图与临时 Cookie
            runCatching { VaultStore.cleanTmp(this@App, force = true) }
            runCatching { java.io.File(cacheDir, "vault_thumbs").deleteRecursively() }
            runCatching { CookieStore.cleanTempCookieFiles(this@App) }
            runCatching { NetClient.client }
        }
    }

    private fun scheduleBootEngines() {
        val scheduled = runCatching {
            Looper.myQueue().addIdleHandler {
                bootEnginesOnce()
                false
            }
            // 兜底：若主线程持续忙碌，1.5s 后仍确保后台引擎启动
            Handler(Looper.getMainLooper()).postDelayed({ bootEnginesOnce() }, 1500L)
            true
        }.getOrDefault(false)
        if (!scheduled) {
            bootEnginesOnce()
        }
    }

    private fun bootEnginesOnce() {
        if (enginesBooted.compareAndSet(false, true)) {
            bootEngines()
        }
    }

    private fun bootEngines() {
        io.launch {
            try {
                val t0 = System.currentTimeMillis()
                coroutineScope {
                    // 并行初始化 YoutubeDL 与 FFmpeg（两者解压到独立子目录，互不阻塞）
                    val ytInit = async(Dispatchers.IO) {
                        YoutubeDL.getInstance().init(this@App)
                        Log.i(TAG, "yt-dlp runtime ready in ${System.currentTimeMillis() - t0}ms")
                    }
                    val ffProbe = async(Dispatchers.IO) {
                        try {
                            FFmpeg.getInstance().init(this@App)
                            Log.i(TAG, "ffmpeg ready in ${System.currentTimeMillis() - t0}ms")
                        } catch (e: Throwable) {
                            Log.w(TAG, "ffmpeg init failed (merge may not work)", e)
                        } finally {
                            // 让下载服务知道「初始化已经跑完了」，否则它会误判成 ffmpeg 缺失
                            FfmpegCheck.markReady()
                        }
                        // 光 init 成功不代表能跑：真跑一次 `-version` 才知道这台机到底能不能用
                        FfmpegCheck.status(this@App)
                    }

                    ytInit.await()
                    // YoutubeDL 就绪后立即与 ffmpeg 探测并行取版本号
                    val versionJob = async(Dispatchers.IO) {
                        runCatching { YoutubeDL.getInstance().version(this@App) }.getOrNull()
                    }

                    val ff = ffProbe.await()
                    Log.i(TAG, "ffmpeg usable=${ff.usable} page=${ff.pageSize} why=${ff.reason}")

                    val version = versionJob.await()
                    Log.i(TAG, "yt-dlp version = $version (total boot ${System.currentTimeMillis() - t0}ms)")
                    engineState.value = (version ?: "") + if (ff.usable) " · 合并✓" else " · 合并✗"
                }
            } catch (e: Throwable) {
                Log.e(TAG, "engine init failed", e)
                FfmpegCheck.markReady()
                engineState.value = "ERR: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }
}

/**
 * 追踪当前活跃网络并仅在真正发生网络切换或当前活跃网络断开时触发清理，
 * 过滤首次注册、同一网络重复 onAvailable 及后台副卡/旧网络 onLost 抖动。
 */
internal class NetworkSwitchTracker<T : Any> {
    private val activeRef = AtomicReference<T?>(null)

    val activeNetwork: T?
        get() = activeRef.get()

    fun onAvailable(network: T): Boolean {
        val prev = activeRef.getAndSet(network)
        return prev != null && prev != network
    }

    fun onLost(network: T): Boolean {
        while (true) {
            val cur = activeRef.get()
            if (cur == null || cur != network) return false
            if (activeRef.compareAndSet(cur, null)) return true
        }
    }
}
