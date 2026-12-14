package com.vidsave.app.util

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 纯 Kotlin 原生 HLS 下载器（基于 [NetClient] / OkHttp：播放列表与密钥走共享客户端，分片拉流走会话级可轮换 HTTP/1.1 连接池）。
 *
 * 弱网 / 抖动 VPN 必下成功设计：
 * - 双重断点续传：
 *   1. 分片级原子缓存（`000046.seg`），断网/暂停/重下同一链接均不重下已完成分片；
 *   2. 分片内 HTTP `Range: bytes=<offset>-` 接力续传，10MB 大分片下到 8MB 断流不丢弃，直接续下最后 2MB；
 * - 10 次阶梯长退避重试（覆盖 ~70 秒弱网恢复期）+ 限频异步驱逐空闲连接 + 持续掉速/卡死自动轮换会话级 HTTP/1.1 连接池（指数退避防抖动）+ 本轮有新字节进账即重置重试次数；
 * - 按分片体积自适应并发（1~16 路实时升降：>=2MB 大分片起 6 路、上限 10 路防挤爆弱网，小分片起 10 路、上限 16 路）+ 1 秒心跳字节级实时速度显示。
 */
object HlsDownloader {

    /** 派生 URL 触发 SSRF / 非公网 / HTTPS->HTTP 降级拦截时抛出，阻止上层盲目回退 yt-dlp */
    class SecurityBlockedException(message: String) : java.io.IOException(message)

    enum class FailKind { NONE, AUTH_FORBIDDEN, NETWORK_TRANSIENT, DISK_FULL, SECURITY_BLOCKED }

    data class FailInfo(
        val kind: FailKind = FailKind.NONE,
        val httpCode: Int = 0,
        val cacheDir: File? = null
    )

    internal data class ManifestMeta(
        val variant: String,
        val count: Int,
        val firstSeg: String,
        val lastSeg: String,
        val hasKey: Boolean,
        val mapUrl: String,
        val byteRange: String
    )

    private fun monoMs(): Long = System.nanoTime() / 1_000_000L

    /**
     * 弱网感知的滑动窗口测速与连接池轮换判定器：
     * - 采用 2 槽滑动窗口（1.5s 槽位推进，有效窗口 1.5s~3.0s），并在长停顿恢复后保护窗口免被历史停顿污染；
     * - 按活跃 worker 数归一化单路速率，4s 预热期后才记录峰值（规避启动瞬间突刺污染）；
     * - 支持相对掉速触发（持续 >=12s）与真卡死触发（<8 KB/s 持续 >=15s），并带 20s->40s->80s->120s 指数退避冷却。
     */
    internal class SpeedRotationTracker(
        private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
    ) {
        data class Sample(val speedBps: Long, val shouldRotate: Boolean)

        private var startedMs: Long = 0L
        private var prevWinMs: Long = 0L
        private var prevWinBytes: Long = 0L
        private var curWinMs: Long = 0L
        private var curWinBytes: Long = 0L
        private var peakPerWorkerBps: Long = 0L
        private var hasLowSpeed: Boolean = false
        private var lowSpeedSinceMs: Long = 0L
        private var hasRotated: Boolean = false
        private var recoveredSinceLastRotate: Boolean = false
        private var lastRotateMs: Long = 0L
        private var cooldownMs: Long = INITIAL_COOLDOWN_MS

        init {
            reset(clockMs())
        }

        fun reset(nowMs: Long = clockMs()) {
            startedMs = nowMs
            prevWinMs = nowMs
            prevWinBytes = 0L
            curWinMs = nowMs
            curWinBytes = 0L
            peakPerWorkerBps = 0L
            hasLowSpeed = false
            lowSpeedSinceMs = 0L
            hasRotated = false
            recoveredSinceLastRotate = false
            lastRotateMs = 0L
            cooldownMs = INITIAL_COOLDOWN_MS
        }

        fun sample(sessionBytes: Long, activeWorkers: Int, nowMs: Long = clockMs()): Sample {
            val sinceCurWin = (nowMs - curWinMs).coerceAtLeast(0L)
            if (sinceCurWin >= STALL_GAP_MS) {
                // 超过 3s 的静默间隔：将基准窗口锚定在 nowMs - 1.5s，既避免停顿恢复后测速被长间隔拉低，又保证持续停顿时衰减为 0 B/s
                prevWinMs = (nowMs - WINDOW_SLOT_MS).coerceAtLeast(curWinMs)
                prevWinBytes = curWinBytes
                curWinMs = nowMs
                curWinBytes = sessionBytes
            } else if (sinceCurWin >= WINDOW_SLOT_MS) {
                prevWinMs = curWinMs
                prevWinBytes = curWinBytes
                curWinMs = nowMs
                curWinBytes = sessionBytes
            }

            val elapsedMs = (nowMs - startedMs).coerceAtLeast(0L)
            val spanMs = maxOf(200L, (nowMs - prevWinMs).coerceAtLeast(0L))
            val spanBytes = maxOf(0L, sessionBytes - prevWinBytes)
            val bps = (spanBytes * 1_000L) / spanMs

            val workers = activeWorkers.coerceAtLeast(1)
            val perWorkerBps = bps / workers

            if (elapsedMs >= WARMUP_MS && spanMs >= WINDOW_SLOT_MS && perWorkerBps > peakPerWorkerBps) {
                peakPerWorkerBps = perWorkerBps
            }

            if (bps >= RECOVERY_BPS || (peakPerWorkerBps > 0L && perWorkerBps >= (peakPerWorkerBps * 60L) / 100L)) {
                cooldownMs = INITIAL_COOLDOWN_MS
                if (hasRotated) {
                    recoveredSinceLastRotate = true
                }
            }

            val isRelativeDrop = elapsedMs >= MIN_DETECT_ELAPSED_MS &&
                peakPerWorkerBps >= MIN_PEAK_PER_WORKER_BPS &&
                bps < RELATIVE_DROP_CEILING_BPS &&
                perWorkerBps < (peakPerWorkerBps * 35L) / 100L

            val isTrueStall = elapsedMs >= MIN_DETECT_ELAPSED_MS &&
                activeWorkers > 0 &&
                bps < TRUE_STALL_BPS

            var shouldRotate = false
            if (isRelativeDrop || isTrueStall) {
                if (!hasLowSpeed) {
                    hasLowSpeed = true
                    lowSpeedSinceMs = nowMs
                }
                val lowDurationMs = (nowMs - lowSpeedSinceMs).coerceAtLeast(0L)
                val sustainedEnough = (isRelativeDrop && lowDurationMs >= RELATIVE_DROP_SUSTAIN_MS) ||
                    (isTrueStall && lowDurationMs >= TRUE_STALL_SUSTAIN_MS)
                val cooldownElapsed = !hasRotated || (nowMs - lastRotateMs).coerceAtLeast(0L) >= cooldownMs
                if (sustainedEnough && cooldownElapsed) {
                    shouldRotate = true
                    if (hasRotated && !recoveredSinceLastRotate) {
                        cooldownMs = minOf(MAX_COOLDOWN_MS, cooldownMs * 2L)
                    } else {
                        hasRotated = true
                        recoveredSinceLastRotate = false
                        cooldownMs = INITIAL_COOLDOWN_MS
                    }
                    lastRotateMs = nowMs
                    hasLowSpeed = false
                    lowSpeedSinceMs = 0L
                    peakPerWorkerBps = (peakPerWorkerBps * 75L) / 100L
                }
            } else {
                hasLowSpeed = false
                lowSpeedSinceMs = 0L
            }

            return Sample(speedBps = bps, shouldRotate = shouldRotate)
        }

        private companion object {
            const val WINDOW_SLOT_MS = 1_500L
            const val STALL_GAP_MS = 3_000L
            const val WARMUP_MS = 4_000L
            const val MIN_DETECT_ELAPSED_MS = 15_000L
            const val MIN_PEAK_PER_WORKER_BPS = 35_000L
            const val RELATIVE_DROP_CEILING_BPS = 250_000L
            const val RECOVERY_BPS = 250_000L
            const val TRUE_STALL_BPS = 8_000L
            const val RELATIVE_DROP_SUSTAIN_MS = 12_000L
            const val TRUE_STALL_SUSTAIN_MS = 15_000L
            const val INITIAL_COOLDOWN_MS = 20_000L
            const val MAX_COOLDOWN_MS = 120_000L
        }
    }

    private const val LARGE_SEG_THRESHOLD_BYTES = 2L * 1024 * 1024
    private const val MIN_ADAPTIVE_CONCURRENCY = 1
    internal const val MIN_THROTTLE_CONCURRENCY = 2
    internal const val HTTP2_POOL_COUNT = 3
    internal const val HTTP2_SOFT_MAX_CONCURRENCY = 6
    private const val SEG_CONNECT_TIMEOUT_MS = 12_000L
    private const val SEG_READ_TIMEOUT_MS = 15_000L
    private const val WORKER_STAGGER_DELAY_MS = 180L
    private const val MAX_FORBIDDEN_RETRIES = 4

    /** 会话级 403/429 全局冷却阶梯（默认 3s -> 8s -> 15s；单测可覆写以加速验证） */
    @Volatile
    internal var rateLimitCooldownStepsMs: LongArray = longArrayOf(3_000L, 8_000L, 15_000L)

    /**
     * 会话级多连接池 HTTP/2 管理器（默认 3 条独立 TCP 连接池）：
     * - worker 按 `workerIdx % size` 分发至独立 HTTP/2 连接池，保留浏览器 TLS/H2 指纹的同时打破单 TCP 限速与队头阻塞；
     * - 支持单槽（worker 掉速/超时）与全池（全局速率衰减）无锁读 + 锁内原子替换并异步驱逐旧池。
     */
    internal class Http2PoolGroup(
        val size: Int = HTTP2_POOL_COUNT,
        private val poolFactory: () -> ConnectionPool = { NetClient.newHttp2Pool() },
        private val clientFactory: (ConnectionPool) -> OkHttpClient = { pool ->
            NetClient.withHttp2Pool(pool, SEG_CONNECT_TIMEOUT_MS, SEG_READ_TIMEOUT_MS)
        },
        private val evictPool: (ConnectionPool) -> Unit = { NetClient.evictPoolAsync(it) }
    ) {
        private val rotateLock = Any()
        private val h2Pools = AtomicReferenceArray<ConnectionPool>(size)
        private val h2Clients = AtomicReferenceArray<OkHttpClient>(size)

        init {
            require(size > 0) { "HTTP/2 pool count must be > 0" }
            for (i in 0 until size) {
                val pool = poolFactory()
                h2Pools.set(i, pool)
                h2Clients.set(i, clientFactory(pool))
            }
        }

        fun slotFor(workerIdx: Int): Int = Math.floorMod(workerIdx, size)

        fun clientFor(workerIdx: Int): OkHttpClient = h2Clients.get(slotFor(workerIdx))

        fun poolFor(workerIdx: Int): ConnectionPool = h2Pools.get(slotFor(workerIdx))

        fun rotateSlot(workerIdx: Int): ConnectionPool {
            val slot = slotFor(workerIdx)
            val oldPool = synchronized(rotateLock) {
                val newPool = poolFactory()
                val newClient = clientFactory(newPool)
                val prev = h2Pools.getAndSet(slot, newPool)
                h2Clients.set(slot, newClient)
                prev
            }
            evictPool(oldPool)
            return oldPool
        }

        fun rotateAll(): List<ConnectionPool> {
            val oldPools = synchronized(rotateLock) {
                List(size) { i ->
                    val newPool = poolFactory()
                    val newClient = clientFactory(newPool)
                    val prev = h2Pools.getAndSet(i, newPool)
                    h2Clients.set(i, newClient)
                    prev
                }
            }
            oldPools.forEach { evictPool(it) }
            return oldPools
        }

        fun evictAll() {
            val snapshot = synchronized(rotateLock) {
                List(size) { i -> h2Pools.get(i) }
            }
            snapshot.forEach { evictPool(it) }
        }
    }

    /**
     * 自适应并发与节流控制器：
     * - `dynamicLimit == 1` 时连续成功 2 片即升到 2 路，快速脱离单路串行瓶颈；
     * - 切入 HTTP/2 降级模式后软上限压至 6 路，避免高频冲刺反复触发 403；
     * - 普通超时/截断（[onSegThrottle]）每次仅 `-1` 路且保留下限 2 路（仅 403/429 限流允许降到 1 路）。
     */
    internal class AdaptiveConcurrencyController(
        val dynamicLimit: AtomicInteger,
        private val maxConcurrencyCap: Int,
        private val isHttp2Fallback: () -> Boolean,
        private val onThrottleEvict: (workerIdx: Int) -> Unit,
        private val clockMs: () -> Long = { monoMs() }
    ) {
        private val consecutiveOk = AtomicInteger(0)
        private val startMonoMs = clockMs()
        private val lastAdjustMs = AtomicLong(startMonoMs)
        private val lastThrottleEvictMs = AtomicLong(startMonoMs - 5_000L)
        private val observedSegBytes = AtomicLong(0L)
        private val observedSegCount = AtomicInteger(0)

        fun onSegSuccess(segBytes: Long) {
            val totalObsBytes = observedSegBytes.addAndGet(segBytes.coerceAtLeast(0L))
            val obsCount = observedSegCount.incrementAndGet()
            val avgSegBytes = totalObsBytes / obsCount
            val observedLarge = obsCount >= 3 && avgSegBytes >= LARGE_SEG_THRESHOLD_BYTES
            val baseCap = if (observedLarge || segBytes >= LARGE_SEG_THRESHOLD_BYTES) {
                LARGE_SEG_MAX_CONCURRENCY
            } else {
                maxConcurrencyCap
            }
            val useH2 = isHttp2Fallback()
            val curCap = if (useH2) minOf(baseCap, HTTP2_SOFT_MAX_CONCURRENCY) else baseCap
            if (observedLarge || useH2) {
                while (true) {
                    val cur = dynamicLimit.get()
                    if (cur <= curCap) break
                    if (dynamicLimit.compareAndSet(cur, curCap)) break
                }
            }
            val curLimit = dynamicLimit.get()
            val okCount = consecutiveOk.incrementAndGet()
            if (curLimit == MIN_ADAPTIVE_CONCURRENCY) {
                if (okCount >= 2 && curLimit < curCap) {
                    val now = clockMs()
                    consecutiveOk.set(0)
                    if (dynamicLimit.compareAndSet(MIN_ADAPTIVE_CONCURRENCY, minOf(curCap, 2))) {
                        lastAdjustMs.set(now)
                    }
                }
            } else if (okCount >= 4) {
                val now = clockMs()
                val prevAdj = lastAdjustMs.get()
                if ((now - prevAdj).coerceAtLeast(0L) >= 2_500L && lastAdjustMs.compareAndSet(prevAdj, now)) {
                    consecutiveOk.set(0)
                    val cur = dynamicLimit.get()
                    if (cur < curCap) {
                        dynamicLimit.compareAndSet(cur, minOf(curCap, cur + 2))
                    }
                }
            }
        }

        fun onSegThrottle(workerIdx: Int = -1) {
            consecutiveOk.set(0)
            val now = clockMs()
            val prevEv = lastThrottleEvictMs.get()
            if ((now - prevEv).coerceAtLeast(0L) >= 5_000L && lastThrottleEvictMs.compareAndSet(prevEv, now)) {
                onThrottleEvict(workerIdx)
            }
            val prevAdj = lastAdjustMs.get()
            if ((now - prevAdj).coerceAtLeast(0L) >= 1_200L && lastAdjustMs.compareAndSet(prevAdj, now)) {
                val cur = dynamicLimit.get()
                if (cur > MIN_THROTTLE_CONCURRENCY) {
                    dynamicLimit.compareAndSet(cur, maxOf(MIN_THROTTLE_CONCURRENCY, cur - 1))
                }
            }
        }
    }

    /**
     * 会话级 403/429 限流恢复协调器：
     * - 全局冷却屏障（rateLimitUntilMonoMs，严格基于 System.nanoTime()，兼容纯 JVM 单测）；
     * - 纪元号（epoch）防惊群竞态：每次 403/429 递增 epoch，无锁分支 onSuccess(reqEpoch) 仅当
     *   epoch 未变化时才允许清零冷却/阶梯，彻底杜绝在途老请求 200 误清新建冷却屏障；
     * - 会话级 403 探测阶梯（0=原头, 1=HTTP/2, 2=HTTP/2+裁Referer, 3=HTTP/2+裁Referer+去Origin），
     *   任意分片成功时归零探测阶梯与熔断计数，同时保留已生效的降级策略供后续分片直接沿用；
     * - 进入限流串行模式时通过 serialGate 串行化「冷却等待 -> 读取阶梯 -> 单次请求 -> 推进状态」，
     *   杜绝多 worker 惊群连发或重复撞同一阶梯导致提前熔断。
     */
    internal class SessionRateLimiter(
        private val dynamicLimit: AtomicInteger,
        private val onLog: (String) -> Unit
    ) {
        val epoch = AtomicLong(0L)
        val rateLimitUntilMonoMs = AtomicLong(0L)
        val consecutiveForbidden = AtomicInteger(0)
        val forbiddenProbeStage = AtomicInteger(0)
        val useHttp2Fallback = AtomicBoolean(false)
        val preferTrimmedReferer = AtomicBoolean(false)
        val preferDropOrigin = AtomicBoolean(false)
        private val cooldownStep = AtomicInteger(0)
        private val serialGate = Mutex()

        suspend fun awaitCooldown(isAborted: () -> Boolean = { false }) {
            while (!isAborted()) {
                currentCoroutineContext().ensureActive()
                val remain = rateLimitUntilMonoMs.get() - monoMs()
                if (remain <= 0L) break
                delay(minOf(remain, 250L))
            }
        }

        fun needsSerialGate(): Boolean {
            return dynamicLimit.get() <= MIN_ADAPTIVE_CONCURRENCY ||
                consecutiveForbidden.get() > 0 ||
                forbiddenProbeStage.get() > 0 ||
                rateLimitUntilMonoMs.get() > monoMs()
        }

        suspend fun <T> withSerialGate(block: suspend () -> T): T {
            return serialGate.withLock { block() }
        }

        /**
         * 仅在持有 serialGate 锁时调用：串行探测成功后直接清零限流状态。
         */
        fun onSuccessLocked(usedTrimmedReferer: Boolean = false, droppedOrigin: Boolean = false) {
            if (usedTrimmedReferer) preferTrimmedReferer.set(true)
            if (droppedOrigin) preferDropOrigin.set(true)
            consecutiveForbidden.set(0)
            forbiddenProbeStage.set(0)
            cooldownStep.set(0)
            rateLimitUntilMonoMs.set(0L)
        }

        /**
         * 无锁分支成功回调：仅当 [reqEpoch] 与当前 [epoch] 一致时才允许清零状态，
         * 防止在途老请求返回 200 把新触发的 403/429 冷却屏障清零。
         */
        fun onSuccess(
            reqEpoch: Long,
            usedTrimmedReferer: Boolean = false,
            droppedOrigin: Boolean = false
        ): Boolean {
            if (usedTrimmedReferer) preferTrimmedReferer.set(true)
            if (droppedOrigin) preferDropOrigin.set(true)
            if (epoch.get() != reqEpoch) return false
            consecutiveForbidden.set(0)
            forbiddenProbeStage.set(0)
            cooldownStep.set(0)
            rateLimitUntilMonoMs.set(0L)
            return true
        }

        fun onRateLimited429(): Long {
            epoch.incrementAndGet()
            dropConcurrencyFor403()
            return advanceCooldown()
        }

        /**
         * 仅在持有 serialGate 锁时调用（或经 [recordForbidden] 加锁后调用）：
         * 统一推进并发降档、会话级探测阶梯与全局冷却屏障。
         */
        fun onForbiddenLocked(observedStage: Int, deletedRangeTmp: Boolean): Long {
            epoch.incrementAndGet()
            dropConcurrencyFor403()
            consecutiveForbidden.incrementAndGet()
            val now = monoMs()
            val prevUntil = rateLimitUntilMonoMs.get()
            val isNewWave = now >= prevUntil
            val curStage = forbiddenProbeStage.get()
            var stageAdvanced = false
            if (!deletedRangeTmp && curStage == observedStage) {
                val nextStage = (curStage + 1).coerceAtMost(MAX_FORBIDDEN_RETRIES)
                if (forbiddenProbeStage.compareAndSet(curStage, nextStage)) {
                    stageAdvanced = true
                    if (nextStage >= 1 && useHttp2Fallback.compareAndSet(false, true)) {
                        onLog("连续遇 HTTP 403，切回 HTTP/2 多连接池探测恢复…")
                    }
                }
            }
            return if (stageAdvanced || deletedRangeTmp || isNewWave) {
                advanceCooldown()
            } else {
                (prevUntil - now).coerceAtLeast(0L)
            }
        }

        suspend fun recordForbidden(observedStage: Int, deletedRangeTmp: Boolean): Long {
            return serialGate.withLock {
                onForbiddenLocked(observedStage = observedStage, deletedRangeTmp = deletedRangeTmp)
            }
        }

        fun isCircuitOpen(): Boolean {
            return dynamicLimit.get() <= MIN_ADAPTIVE_CONCURRENCY &&
                forbiddenProbeStage.get() >= MAX_FORBIDDEN_RETRIES
        }

        private fun dropConcurrencyFor403() {
            while (true) {
                val cur = dynamicLimit.get()
                val next = when {
                    cur > 2 -> 2
                    cur > MIN_ADAPTIVE_CONCURRENCY -> MIN_ADAPTIVE_CONCURRENCY
                    else -> cur
                }
                if (next == cur) break
                if (dynamicLimit.compareAndSet(cur, next)) break
            }
        }

        private fun advanceCooldown(): Long {
            val steps = rateLimitCooldownStepsMs
            val idx = cooldownStep.getAndIncrement().coerceIn(0, (steps.size - 1).coerceAtLeast(0))
            val waitMs = if (steps.isNotEmpty()) steps[idx].coerceAtLeast(0L) else 0L
            val targetUntil = monoMs() + waitMs
            while (true) {
                val cur = rateLimitUntilMonoMs.get()
                if (cur >= targetUntil) break
                if (rateLimitUntilMonoMs.compareAndSet(cur, targetUntil)) break
            }
            return waitMs
        }
    }
    private const val LARGE_SEG_CONCURRENCY = 6
    private const val LARGE_SEG_MAX_CONCURRENCY = 10
    private const val SMALL_SEG_CONCURRENCY = 10
    private const val MAX_ADAPTIVE_CONCURRENCY = 16
    private const val MAX_JSON_DEPTH = 2
    private const val FAKE_HEADER_SCAN_LIMIT = 64 * 1024
    private const val MAX_INIT_MAP_BYTES = 8 * 1024 * 1024
    private const val MAX_TOTAL_INIT_MAP_BYTES = 32 * 1024 * 1024
    private const val MAX_SEGMENTS_PER_PLAYLIST = 10_000
    private const val MAX_DISTINCT_KEYS_PER_PLAYLIST = 64
    private val RETRY_DELAYS_MS = longArrayOf(
        800L, 1_500L, 3_000L, 5_000L, 6_000L, 8_000L, 10_000L, 10_000L, 12_000L, 15_000L
    )

    private val VOLATILE_QUERY_PARAMS = setOf(
        "token", "sign", "auth", "exp", "expires", "t", "ts", "key", "sig"
    )
    private val GENERIC_PATH_SEGMENTS = setOf(
        "hls", "video", "videos", "stream", "media", "play", "live", "api", "v1", "v2",
        "index.m3u8", "master.m3u8", "playlist.m3u8", "manifest.m3u8",
        "video.m3u8", "stream.m3u8", "live.m3u8", "index.png", "playlist.png"
    )

    private val BANDWIDTH_RE = Regex("""(?:^|,)BANDWIDTH=(\d+)""")
    private val RESOLUTION_RE = Regex("""RESOLUTION=\d+x(\d+)""")
    private val KEY_METHOD_RE = Regex("""METHOD=([^,]+)""")
    private val KEY_FORMAT_RE = Regex("""KEYFORMAT="([^"]+)"""")
    private val KEY_URI_RE = Regex("""URI="([^"]+)"""")
    private val KEY_IV_RE = Regex("""IV=0[xX]([0-9a-fA-F]+)""")
    private val MAP_BYTERANGE_RE = Regex("""BYTERANGE="([^"]+)"""")
    private val MEDIA_TYPE_RE = Regex("""TYPE=([^,\s]+)""")
    private val MEDIA_GROUP_ID_RE = Regex("""GROUP-ID="([^"]+)"""")
    private val STREAM_AUDIO_GROUP_RE = Regex("""AUDIO="([^"]+)"""")
    private val WHITESPACE_RE = Regex("""\s+""")
    private val JSON_M3U8_RE = Regex("""https?://[^"'\s<>\\]+?(?:\.m3u8|/hls/)[^"'\s<>\\]*""", RegexOption.IGNORE_CASE)

    private class DirLockEntry(
        val mutex: Mutex = Mutex(),
        var activeRefs: Int = 0
    )

    /** 进程内按缓存目录绝对路径互斥，防止并发任务同时读写/删除同一缓存目录 */
    private val cacheDirLocks = ConcurrentHashMap<String, DirLockEntry>()
    /** 记录最近一次 download() 为 (outDir, baseName) 解析出的 effectiveKey，兼容旧 2 参数 hasSavedProgress/clearCache 调用 */
    private val lastEffectiveKeyByBase = ConcurrentHashMap<String, String>()

    /** 线程复用缓冲池 + AES-128 Cipher 复用：12 路并发下零大数组分配，压低 GC 抖动 */
    private class SegIoBuffers {
        val headBuf = ByteArray(FAKE_HEADER_SCAN_LIMIT)
        val readBuf = ByteArray(128 * 1024)
        val decBuf = ByteArray(128 * 1024 + 64)
        val writeBuf = ByteArray(256 * 1024)
        private var aesCipher: Cipher? = null

        fun borrowAesCipher(): Cipher =
            aesCipher ?: Cipher.getInstance("AES/CBC/PKCS5Padding").also { aesCipher = it }

        fun resetAesCipher() {
            aesCipher = null
        }
    }

    private val segIoPool = ArrayBlockingQueue<SegIoBuffers>(16)

    private fun borrowSegIoBuffers(): SegIoBuffers =
        segIoPool.poll() ?: SegIoBuffers()

    private fun returnSegIoBuffers(bufs: SegIoBuffers) {
        segIoPool.offer(bufs)
    }

    private fun writeBuffered(
        fos: FileOutputStream,
        writeBuf: ByteArray,
        buffered: Int,
        src: ByteArray,
        srcOff: Int,
        len: Int
    ): Int {
        var pos = buffered
        var off = srcOff
        var rem = len
        while (rem > 0) {
            val space = writeBuf.size - pos
            if (space <= 0) {
                fos.write(writeBuf, 0, pos)
                pos = 0
            }
            val copy = minOf(rem, writeBuf.size - pos)
            System.arraycopy(src, off, writeBuf, pos, copy)
            pos += copy
            off += copy
            rem -= copy
        }
        return pos
    }

    private data class KeyInfo(val method: String, val uri: String?, val ivHex: String?)
    private data class InitMapSpec(
        val uri: String,
        val byteRangeLength: Long = -1L,
        val byteRangeOffset: Long = -1L,
        val key: KeyInfo? = null
    )

    private data class InitGroup(
        val spec: InitMapSpec?,
        val files: List<File>
    )
    private data class Seg(
        val uri: String,
        val seq: Long,
        val key: KeyInfo?,
        val discontinuityGroup: Int = 0,
        val byteRangeLength: Long = -1L,
        val byteRangeOffset: Long = -1L,
        val initUri: String? = null,
        val initByteRangeLength: Long = -1L,
        val initByteRangeOffset: Long = -1L,
        val initKey: KeyInfo? = null
    ) {
        fun initMapSpec(): InitMapSpec? =
            initUri?.let { InitMapSpec(it, initByteRangeLength, initByteRangeOffset, initKey) }
    }
    internal data class Variant(
        val uri: String,
        val bandwidth: Long,
        val height: Int = 0,
        val audioGroupId: String? = null
    )

    private data class ParsedPlaylist(
        val baseUrl: String,
        val variants: List<Variant>,
        val segs: List<Seg>,
        val initUri: String?,
        val initByteRangeLength: Long = -1L,
        val initByteRangeOffset: Long = -1L,
        val initKey: KeyInfo? = null,
        val mediaSequence: Long = 0L,
        val separateAudioGroups: Set<String> = emptySet(),
        val hasSeparateAudioTrack: Boolean = false
    )

    private fun formatNetError(code: Int, error: String?): String = when {
        code in 200..299 && !error.isNullOrBlank() -> "HTTP $code: $error"
        code > 0 -> "HTTP $code"
        !error.isNullOrBlank() -> error
        else -> "未知网络错误"
    }

    private data class FetchTextResult(
        val finalUrl: String? = null,
        val body: String? = null,
        val code: Int = -1,
        val error: String? = null
    ) {
        fun briefError(): String = formatNetError(code, error)
    }

    private data class FetchBytesResult(
        val bytes: ByteArray? = null,
        val code: Int = -1,
        val error: String? = null,
        val fatal: Boolean = false
    ) {
        fun briefError(): String = formatNetError(code, error)
    }

    private data class StreamSegResult(
        val ok: Boolean,
        val bytesWritten: Long = 0L,
        val bytesDelta: Long = 0L,
        val strippedDiff: Int = 0,
        val code: Int = -1,
        val error: String? = null,
        val fatal: Boolean = false,
        val partialRangeContinue: Boolean = false
    ) {
        fun briefError(): String = formatNetError(code, error)
    }


    /** 按用户画质偏好选择最合适的主播放列表变体（支持 RESOLUTION 与 BANDWIDTH 双重兜底） */
    internal fun pickVariant(variants: List<Variant>, qualityPref: String): Variant {
        val maxHeight = when (qualityPref) {
            Prefs.QUALITY_720 -> 720
            Prefs.QUALITY_480 -> 480
            else -> Int.MAX_VALUE
        }
        if (maxHeight == Int.MAX_VALUE) {
            return variants.maxByOrNull { it.bandwidth }!!
        }
        val withHeight = variants.filter { it.height > 0 }
        if (withHeight.isNotEmpty()) {
            val under = withHeight.filter { it.height <= maxHeight }
            return if (under.isNotEmpty()) {
                under.maxWith(compareBy<Variant> { it.height }.thenBy { it.bandwidth })
            } else {
                withHeight.minWith(compareBy<Variant> { it.height }.thenBy { it.bandwidth })
            }
        }
        val sortedByBw = variants.sortedBy { it.bandwidth }
        return when (qualityPref) {
            Prefs.QUALITY_480 -> sortedByBw.first()
            Prefs.QUALITY_720 -> sortedByBw[sortedByBw.size / 2]
            else -> sortedByBw.last()
        }
    }

    private fun baseMapKey(outDir: File, baseName: String): String = "${outDir.absolutePath}|$baseName"

    /**
     * 归一化 m3u8 链接作为缓存键：剥离动态过期签名参数（token/sign/auth/exp/expires/t/ts/key/sig）；
     * 若 URL 路径过于通用（不含视频唯一标识），则无条件拼上完整 baseName 防止撞车（避免 ?v=6 等通用参数绕过隔离）。
     */
    internal fun normalizeCacheKey(playlistUrl: String, baseName: String): String {
        val trimmed = playlistUrl.trim()
        if (trimmed.isEmpty()) return baseName
        val noFragment = trimmed.substringBefore('#')
        val baseUrl = noFragment.substringBefore('?')
        val rawQuery = noFragment.substringAfter('?', "")
        val keptParams = if (rawQuery.isEmpty()) {
            emptyList()
        } else {
            rawQuery.split('&').filter { part ->
                if (part.isEmpty()) return@filter false
                val key = part.substringBefore('=').lowercase(Locale.ROOT)
                key !in VOLATILE_QUERY_PARAMS
            }
        }
        val normalizedUrl = if (keptParams.isEmpty()) {
            baseUrl
        } else {
            "$baseUrl?${keptParams.joinToString("&")}"
        }
        val pathPart = runCatching { URI(baseUrl).path.orEmpty() }
            .getOrElse { baseUrl.substringAfter("://", baseUrl).substringAfter('/', "") }
        val segments = pathPart.split('/').filter { it.isNotBlank() }
        val isGenericPath = segments.isEmpty() ||
            segments.all { it.lowercase(Locale.ROOT) in GENERIC_PATH_SEGMENTS }
        return if (isGenericPath) {
            "$normalizedUrl|$baseName"
        } else {
            normalizedUrl
        }
    }

    /**
     * 基于 sourceKey 或完整 baseName（绝不剥离 vaultId. 前缀）生成断点目录，
     * 彻底杜绝同系列标题前 80 字撞车或并发任务互相删缓存/混拼分片。
     */
    internal fun cacheDirFor(outDir: File, baseName: String, sourceKey: String? = null): File {
        val keyMaterial = sourceKey?.takeIf { it.isNotBlank() } ?: baseName
        val digest = MessageDigest.getInstance("SHA-1")
            .digest(keyMaterial.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return File(outDir, ".hls_cache_$digest")
    }

    private fun hasNonEmptySegments(dir: File): Boolean {
        if (!dir.isDirectory) return false
        return dir.listFiles()?.any {
            it.isFile && (it.name.endsWith(".seg") || it.name.endsWith(".seg.tmp")) && it.length() > 0L
        } == true
    }

    /** 是否已保留有效断点分片（调用方据此决定不回落 yt-dlp / PagePuller 从 0 重下） */
    fun hasSavedProgress(
        outDir: File,
        baseName: String,
        sourceKey: String? = null,
        playlistUrl: String? = null
    ): Boolean {
        if (hasNonEmptySegments(cacheDirFor(outDir, baseName, sourceKey))) return true
        if (sourceKey.isNullOrBlank()) {
            val mapped = lastEffectiveKeyByBase[baseMapKey(outDir, baseName)]
            if (!mapped.isNullOrBlank() && hasNonEmptySegments(cacheDirFor(outDir, baseName, mapped))) {
                return true
            }
            if (!playlistUrl.isNullOrBlank()) {
                val normalized = normalizeCacheKey(playlistUrl, baseName)
                if (hasNonEmptySegments(cacheDirFor(outDir, baseName, normalized))) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * 校验派生 URL（variant / EXT-X-KEY / EXT-X-MAP / segment / JSON 解包）是否允许请求：
     * - 仅允许 http/https，且严格禁止 https -> http 降级；
     * - 允许测试环境下的同源回环地址，否则必须通过 [NetClient.isPublicHttpUrl] 公网校验。
     */
    internal fun isAllowedDerivedUrl(originUrl: String, targetUrl: String): Boolean {
        val targetUri = runCatching { URI(targetUrl) }.getOrNull() ?: return false
        val targetScheme = targetUri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (targetScheme != "http" && targetScheme != "https") return false
        val originScheme = runCatching { URI(originUrl).scheme?.lowercase(Locale.ROOT) }.getOrNull()
        if (originScheme == "https" && targetScheme == "http") return false
        val allowedInTest = NetClient.allowLoopbackForTest &&
            NetClient.isSameHostAndPort(originUrl, targetUrl)
        return NetClient.isPublicHttpUrl(targetUrl) || allowedInTest
    }

    /** 派生 URL 与来源同源（同 scheme/host/port）时保留 Cookie，跨域返回 null 防凭据泄漏 */
    internal fun cookieForDerivedUrl(originUrl: String, targetUrl: String, cookie: String?): String? {
        if (cookie.isNullOrBlank()) return null
        return if (NetClient.isSameHostAndPort(originUrl, targetUrl)) cookie else null
    }

    private fun clearCacheDirSafely(dir: File): Boolean {
        val key = dir.absolutePath
        val entry = synchronized(cacheDirLocks) {
            val existing = cacheDirLocks.getOrPut(key) { DirLockEntry() }
            if (!existing.mutex.tryLock()) return false
            existing.activeRefs++
            existing
        }
        return try {
            runCatching { dir.deleteRecursively() }
            true
        } finally {
            entry.mutex.unlock()
            synchronized(cacheDirLocks) {
                entry.activeRefs = (entry.activeRefs - 1).coerceAtLeast(0)
            }
        }
    }

    /** 按已持久化的 `.hls_cache_*` 目录名在目录锁保护下安全清理断点缓存 */
    internal fun clearCacheByDirName(outDir: File, dirName: String): Boolean {
        val safeName = DownloadQueue.sanitizeHlsCacheDirName(dirName) ?: return false
        val target = File(outDir, safeName)
        if (!target.isDirectory) return false
        return clearCacheDirSafely(target)
    }

    /** 用户明确取消任务时彻底清除断点目录（若目录正被活跃下载任务占用则跳过，避免无锁误删） */
    fun clearCache(outDir: File, baseName: String, sourceKey: String? = null) {
        clearCacheDirSafely(cacheDirFor(outDir, baseName, sourceKey))
        if (sourceKey.isNullOrBlank()) {
            val mapKey = baseMapKey(outDir, baseName)
            val mapped = lastEffectiveKeyByBase[mapKey]
            if (!mapped.isNullOrBlank()) {
                if (clearCacheDirSafely(cacheDirFor(outDir, baseName, mapped))) {
                    lastEffectiveKeyByBase.remove(mapKey, mapped)
                }
            }
        }
    }

    /** 读取断点缓存目录下的 manifest.meta 元数据（兼容历史 3 行与 5 行格式） */
    internal fun readManifestMeta(cacheDir: File): ManifestMeta? {
        val metaFile = File(cacheDir, "manifest.meta")
        if (!metaFile.isFile) return null
        val text = runCatching { metaFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val kv = HashMap<String, String>(8)
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val k = line.substring(0, eq).trim().lowercase(Locale.ROOT)
            val v = line.substring(eq + 1).trim()
            kv[k] = v
        }
        val count = kv["count"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        return ManifestMeta(
            variant = kv["variant"].orEmpty(),
            count = count,
            firstSeg = kv["first"].orEmpty(),
            lastSeg = kv["last"].orEmpty(),
            hasKey = kv["haskey"]?.equals("true", ignoreCase = true) ?: false,
            mapUrl = kv["mapurl"].orEmpty(),
            byteRange = kv["byterange"] ?: "none"
        )
    }

    /** 统计断点缓存目录中 [0, total) 内已完成且非空的 %06d.seg 索引集合（忽略 .seg.tmp 与 0 字节文件） */
    internal fun listCompletedSegIndices(cacheDir: File, total: Int): Set<Int> {
        if (total <= 0 || !cacheDir.isDirectory) return emptySet()
        val result = HashSet<Int>(minOf(total, 1024))
        for (i in 0 until total) {
            val f = File(cacheDir, String.format(Locale.US, "%06d.seg", i))
            if (f.isFile && f.length() > 0L) {
                result.add(i)
            }
        }
        return result
    }

    private suspend fun <T> withCacheDirLock(cacheDir: File, block: suspend () -> T): T {
        val cacheLockKey = cacheDir.absolutePath
        val cacheLockEntry = synchronized(cacheDirLocks) {
            if (cacheDirLocks.size > 64) {
                val it = cacheDirLocks.entries.iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    if (entry.key != cacheLockKey && entry.value.activeRefs <= 0 && !entry.value.mutex.isLocked) {
                        it.remove()
                    }
                }
            }
            cacheDirLocks.getOrPut(cacheLockKey) { DirLockEntry() }.also { it.activeRefs++ }
        }
        return try {
            cacheLockEntry.mutex.withLock {
                block()
            }
        } finally {
            synchronized(cacheDirLocks) {
                cacheLockEntry.activeRefs = (cacheLockEntry.activeRefs - 1).coerceAtLeast(0)
            }
        }
    }

    suspend fun download(
        playlistUrl: String,
        referer: String?,
        cookie: String?,
        outDir: File,
        baseName: String,
        onLog: (String) -> Unit,
        onProgress: (Float, Long, String?) -> Unit,
        qualityPref: String = Prefs.QUALITY_BEST,
        sourceKey: String? = null,
        context: Context? = null,
        faststart: Boolean = true,
        onFailInfo: ((FailInfo) -> Unit)? = null
    ): File? = withContext(Dispatchers.IO) {
        val failReported = AtomicBoolean(false)
        fun reportFail(kind: FailKind, httpCode: Int = 0, dir: File? = null) {
            if (kind != FailKind.NONE && failReported.compareAndSet(false, true)) {
                onFailInfo?.invoke(FailInfo(kind = kind, httpCode = httpCode, cacheDir = dir))
            }
        }
        fun reportHttpFail(code: Int, dir: File? = null) {
            val kind = if (code == 401 || code == 403) FailKind.AUTH_FORBIDDEN else FailKind.NETWORK_TRANSIENT
            reportFail(kind, httpCode = code.coerceAtLeast(0), dir = dir)
        }
        try {
        if (!isAllowedDerivedUrl(playlistUrl, playlistUrl)) {
            val msg = "直连 HLS 播放列表地址非法或非公网地址，已拒绝下载"
            onLog(msg)
            throw SecurityBlockedException(msg)
        }
        val firstRes = fetchPlaylistText(playlistUrl, referer, cookie, onLog, 0)
        val firstUrl = firstRes.finalUrl
        val cleanFirst = firstRes.body
        if (firstUrl == null || cleanFirst == null) {
            reportHttpFail(firstRes.code)
            return@withContext null
        }
        if (!isAllowedDerivedUrl(playlistUrl, firstUrl)) {
            val msg = "直连 HLS 播放列表重定向地址非法或触发协议降级，已拒绝跟进"
            onLog(msg)
            throw SecurityBlockedException(msg)
        }

        var activeOriginUrl = firstUrl
        var activeCookie = cookieForDerivedUrl(playlistUrl, firstUrl, cookie)
        var parsed = parse(cleanFirst, firstUrl)
        if (parsed.variants.isNotEmpty()) {
            val chosen = pickVariant(parsed.variants, qualityPref)
            val usesSeparateAudio = parsed.hasSeparateAudioTrack &&
                (chosen.audioGroupId == null || chosen.audioGroupId in parsed.separateAudioGroups)
            if (usesSeparateAudio) {
                onLog("检测到音画分离 HLS（#EXT-X-MEDIA:TYPE=AUDIO 含独立音轨），交由 yt-dlp 混流…")
                return@withContext null
            }
            if (!isAllowedDerivedUrl(activeOriginUrl, chosen.uri)) {
                val msg = "直连 HLS 子播放列表地址非法或触发协议降级，已拒绝跟进"
                onLog(msg)
                throw SecurityBlockedException(msg)
            }
            val resHint = if (chosen.height > 0) "${chosen.height}p / " else ""
            val prefLabel = when (qualityPref) {
                Prefs.QUALITY_720 -> "720p 偏好"
                Prefs.QUALITY_480 -> "480p 偏好"
                else -> "最高画质"
            }
            onLog("直连 HLS 按${prefLabel}选流（${resHint}BANDWIDTH=${chosen.bandwidth}）")
            val variantCookie = cookieForDerivedUrl(activeOriginUrl, chosen.uri, activeCookie)
            val subRes = fetchPlaylistText(chosen.uri, referer, variantCookie, onLog, 0)
            val subUrl = subRes.finalUrl
            val cleanSub = subRes.body
            if (subUrl == null || cleanSub == null) {
                reportHttpFail(subRes.code)
                return@withContext null
            }
            if (!isAllowedDerivedUrl(chosen.uri, subUrl) || !isAllowedDerivedUrl(activeOriginUrl, subUrl)) {
                val msg = "直连 HLS 子播放列表重定向地址非法或触发协议降级，已拒绝跟进"
                onLog(msg)
                throw SecurityBlockedException(msg)
            }
            activeOriginUrl = subUrl
            activeCookie = cookieForDerivedUrl(chosen.uri, subUrl, variantCookie)
            parsed = parse(cleanSub, subUrl)
        }

        val segs = parsed.segs
        if (segs.isEmpty()) {
            onLog("直连 HLS 播放列表里没有分片，准备切换备用通道…")
            return@withContext null
        }
        if (segs.size > MAX_SEGMENTS_PER_PLAYLIST) {
            onLog("直连 HLS 分片数超过上限（${segs.size} > $MAX_SEGMENTS_PER_PLAYLIST），切换备用通道…")
            return@withContext null
        }
        if (segs.any { !isAllowedDerivedUrl(activeOriginUrl, it.uri) }) {
            val msg = "直连 HLS 分片地址非法或触发协议降级，已拒绝下载"
            onLog(msg)
            throw SecurityBlockedException(msg)
        }

        val discGroups = segs.map { it.discontinuityGroup }.distinct().size
        if (discGroups > 1) {
            onLog("检测到 ${discGroups - 1} 处 #EXT-X-DISCONTINUITY 不连续分段（共 $discGroups 段）")
        }

        // 预先拉取所有去重后的 AES-128 密钥（支持多密钥与 METHOD=NONE 混排）
        val keyCache = ConcurrentHashMap<String, SecretKeySpec>()
        val distinctKeys = (segs.mapNotNull { it.key } + segs.mapNotNull { it.initKey } + listOfNotNull(parsed.initKey))
            .filter { it.method != "NONE" }
            .distinctBy { it.method to it.uri }

        if (distinctKeys.size > MAX_DISTINCT_KEYS_PER_PLAYLIST) {
            onLog("直连 HLS 密钥数超过上限（${distinctKeys.size} > $MAX_DISTINCT_KEYS_PER_PLAYLIST），切换备用通道…")
            return@withContext null
        }

        for (k in distinctKeys) {
            if (k.method != "AES-128" || k.uri.isNullOrBlank()) {
                onLog("直连 HLS 暂不支持加密方式 ${k.method}，切换备用通道…")
                return@withContext null
            }
            if (!isAllowedDerivedUrl(activeOriginUrl, k.uri)) {
                val msg = "直连 HLS 密钥地址非法或触发协议降级，已拒绝下载"
                onLog(msg)
                throw SecurityBlockedException(msg)
            }
            if (keyCache.containsKey(k.uri)) continue
            val keyCookie = cookieForDerivedUrl(activeOriginUrl, k.uri, activeCookie)
            val keyRes = fetchBytesRetry(k.uri, referer, keyCookie, maxBytes = 64)
            val keyBytes = keyRes.bytes
            if (keyBytes == null || keyBytes.size != 16) {
                onLog("直连 HLS 拉取密钥失败（${keyRes.briefError()}），切换备用通道…")
                reportHttpFail(keyRes.code)
                return@withContext null
            }
            keyCache[k.uri] = SecretKeySpec(keyBytes, "AES")
        }

        val distinctInits = segs.mapNotNull { it.initMapSpec() }.distinct().ifEmpty {
            parsed.initUri?.let {
                listOf(InitMapSpec(it, parsed.initByteRangeLength, parsed.initByteRangeOffset, parsed.initKey))
            } ?: emptyList()
        }
        val initMapCache = LinkedHashMap<InitMapSpec, ByteArray>(distinctInits.size)
        var totalInitBytes = 0L
        for (spec in distinctInits) {
            if (!isAllowedDerivedUrl(activeOriginUrl, spec.uri)) {
                val msg = "直连 HLS 初始化段地址非法或触发协议降级，已拒绝下载"
                onLog(msg)
                throw SecurityBlockedException(msg)
            }
            val initRangeStart = if (spec.byteRangeLength > 0L) {
                spec.byteRangeOffset.coerceAtLeast(0L)
            } else {
                -1L
            }
            val initRangeEnd = if (spec.byteRangeLength > 0L) {
                initRangeStart + spec.byteRangeLength - 1L
            } else {
                null
            }
            if (spec.byteRangeLength > MAX_INIT_MAP_BYTES) {
                onLog("直连 HLS 初始化段超过 8MB 上限（${FormatUtil.humanSize(spec.byteRangeLength)}），切换备用通道…")
                return@withContext null
            }
            val remainingInitBudget = MAX_TOTAL_INIT_MAP_BYTES - totalInitBytes
            if (remainingInitBudget <= 0L || (spec.byteRangeLength > 0L && spec.byteRangeLength > remainingInitBudget)) {
                onLog("直连 HLS 初始化段总大小超过 32MB 上限，切换备用通道…")
                return@withContext null
            }
            val initCookie = cookieForDerivedUrl(activeOriginUrl, spec.uri, activeCookie)
            val initRes = fetchBytesRetry(
                url = spec.uri,
                referer = referer,
                cookie = initCookie,
                rangeStart = initRangeStart,
                rangeEnd = initRangeEnd,
                maxBytes = minOf(MAX_INIT_MAP_BYTES.toLong(), remainingInitBudget).toInt()
            )
            val rawInitBytes = initRes.bytes
            if (rawInitBytes == null) {
                onLog("直连 HLS 拉取初始化段失败（${initRes.briefError()}），切换备用通道…")
                reportHttpFail(initRes.code)
                return@withContext null
            }
            val initBytes = if (spec.key != null && spec.key.method != "NONE") {
                if (spec.key.method != "AES-128" || spec.key.uri.isNullOrBlank()) {
                    onLog("直连 HLS 初始化段加密方式不受支持（${spec.key.method}），切换备用通道…")
                    return@withContext null
                }
                val keySpec = keyCache[spec.key.uri]
                if (keySpec == null) {
                    onLog("直连 HLS 初始化段缺少解密密钥，切换备用通道…")
                    return@withContext null
                }
                val iv = spec.key.ivHex?.takeIf { it.isNotBlank() }?.let { hexToIv(it) }
                    ?: seqToIv(parsed.mediaSequence)
                val decrypted = runCatching {
                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
                    cipher.doFinal(rawInitBytes)
                }.getOrNull()
                if (decrypted == null || decrypted.isEmpty()) {
                    onLog("直连 HLS 初始化段 AES-128 解密失败，切换备用通道…")
                    return@withContext null
                }
                decrypted
            } else {
                rawInitBytes
            }
            totalInitBytes += initBytes.size.toLong()
            if (totalInitBytes > MAX_TOTAL_INIT_MAP_BYTES) {
                onLog("直连 HLS 初始化段总大小超过 32MB 上限（${FormatUtil.humanSize(totalInitBytes)}），切换备用通道…")
                return@withContext null
            }
            initMapCache[spec] = initBytes
        }
        val firstSegInitSpec = segs.firstOrNull()?.initMapSpec()
        val uniformSingleInit = initMapCache.size == 1 &&
            firstSegInitSpec != null &&
            segs.all { it.initMapSpec() == firstSegInitSpec }
        val singleInitBytes: ByteArray? = if (uniformSingleInit) initMapCache[firstSegInitSpec] else null

        val total = segs.size
        val effectiveKey = sourceKey?.takeIf { it.isNotBlank() } ?: normalizeCacheKey(playlistUrl, baseName)
        val cacheDir = cacheDirFor(outDir, baseName, effectiveKey)
        withCacheDirLock(cacheDir) {
            lastEffectiveKeyByBase[baseMapKey(outDir, baseName)] = effectiveKey
            val metaFile = File(cacheDir, "manifest.meta")
            val firstSeg = segs.first()
            val lastSeg = segs.last()
            val hasAnyByteRange = segs.any { it.byteRangeLength > 0L || it.byteRangeOffset >= 0L }
            val byteRangeDigest = if (!hasAnyByteRange) {
                "none"
            } else {
                val rawRanges = buildString {
                    for (s in segs) {
                        if (s.byteRangeLength > 0L || s.byteRangeOffset >= 0L) {
                            append(s.byteRangeOffset).append(':').append(s.byteRangeLength).append(',')
                        }
                    }
                }
                MessageDigest.getInstance("SHA-1")
                    .digest(rawRanges.toByteArray(Charsets.UTF_8))
                    .take(8)
                    .joinToString("") { "%02x".format(it) }
            }
            val normalizedVariant = normalizeCacheKey(activeOriginUrl, "")
            val hasAnyKey = distinctKeys.isNotEmpty()
            val firstMapUrl = distinctInits.firstOrNull()?.uri?.substringBefore('?').orEmpty()
            val legacyMeta = buildString {
                append("count=").append(total).append('\n')
                append("first=").append(firstSeg.uri.substringBefore('?')).append('\n')
                append("last=").append(lastSeg.uri.substringBefore('?'))
            }
            val prevV2Meta = buildString {
                append("count=").append(total).append('\n')
                append("first=").append(firstSeg.uri.substringBefore('?'))
                    .append('@').append(firstSeg.byteRangeOffset).append(':').append(firstSeg.byteRangeLength).append('\n')
                append("last=").append(lastSeg.uri.substringBefore('?'))
                    .append('@').append(lastSeg.byteRangeOffset).append(':').append(lastSeg.byteRangeLength).append('\n')
                append("variant=").append(normalizedVariant).append('\n')
                append("byterange=").append(byteRangeDigest)
            }
            val expectedMeta = buildString {
                append(prevV2Meta).append('\n')
                append("haskey=").append(hasAnyKey).append('\n')
                append("mapurl=").append(firstMapUrl)
            }
            val savedMeta = if (cacheDir.isDirectory) {
                runCatching { metaFile.readText(Charsets.UTF_8).trim() }.getOrNull()
            } else {
                null
            }
            val metaMatches = savedMeta == expectedMeta ||
                savedMeta == prevV2Meta ||
                (!hasAnyByteRange && !normalizedVariant.contains('?') && savedMeta == legacyMeta)
            if (cacheDir.isDirectory && !metaMatches) {
                runCatching { cacheDir.deleteRecursively() }
            }
            outDir.mkdirs()
            cacheDir.mkdirs()
            runCatching { metaFile.writeText(expectedMeta, Charsets.UTF_8) }
            if (singleInitBytes != null && singleInitBytes.isNotEmpty()) {
                runCatching { File(cacheDir, "init.mp4").writeBytes(singleInitBytes) }
            }

            fun segFile(idx: Int): File = File(cacheDir, String.format(Locale.US, "%06d.seg", idx))

            var reusedCount = 0
            var reusedBytes = 0L
            val pendingIndices = ArrayList<Int>(total)
            for (i in 0 until total) {
                val f = segFile(i)
                if (f.isFile && f.length() > 0L) {
                    reusedCount++
                    reusedBytes += f.length()
                } else {
                    pendingIndices.add(i)
                }
            }

            // 动态自适应并发（1~16 路实时升降，大分片上限 10 路）：断点续传保守 2 路冷启动，顺畅后再平滑爬升
            val avgKnownSegSize = if (reusedCount > 0) reusedBytes / reusedCount else -1L
            val isLargeSeg = avgKnownSegSize >= LARGE_SEG_THRESHOLD_BYTES
            val baseInitialConcurrency = when {
                isLargeSeg -> LARGE_SEG_CONCURRENCY
                avgKnownSegSize in 1L until LARGE_SEG_THRESHOLD_BYTES -> SMALL_SEG_CONCURRENCY
                else -> 6
            }
            val initialConcurrency = if (reusedCount > 0) minOf(baseInitialConcurrency, 2) else baseInitialConcurrency
            val maxConcurrencyCap = if (isLargeSeg) LARGE_SEG_MAX_CONCURRENCY else MAX_ADAPTIVE_CONCURRENCY
            val dynamicLimit = AtomicInteger(initialConcurrency)
            val activeWorkers = AtomicInteger(0)
            val startMonoMs = monoMs()

            if (reusedCount > 0) {
                onLog(
                    "检测到断点，已复用 $reusedCount/$total 个分片（${FormatUtil.humanSize(reusedBytes)}），" +
                        "动态并发（起 ${initialConcurrency} 路，最高 ${maxConcurrencyCap} 路）续传剩余 ${pendingIndices.size} 个…"
                )
                onProgress(reusedCount * 100f / total, -1L, "[download] HLS $reusedCount/$total · ${FormatUtil.humanSize(reusedBytes)}")
            } else {
                onLog("直连 HLS 命中（$total 个分片），动态并发（起 ${initialConcurrency} 路，最高 ${maxConcurrencyCap} 路）下载…")
            }

            val doneCount = AtomicInteger(reusedCount)
            val totalDownloadedBytes = AtomicLong(reusedBytes)
            val sessionBytes = AtomicLong(0L)
            val speedLock = Any()
            val speedTracker = SpeedRotationTracker { monoMs() }.apply { reset(startMonoMs) }
            var lastProgressMs = startMonoMs - 300L
            var lastEmittedDone = reusedCount
            var lastEmittedBytes = reusedBytes
            val activePool = AtomicReference(NetClient.newHttp1Pool())
            val activeClient = AtomicReference(
                NetClient.withHttp1Pool(activePool.get(), SEG_CONNECT_TIMEOUT_MS, SEG_READ_TIMEOUT_MS)
            )
            val h2PoolGroup = Http2PoolGroup()
            val rateLimiter = SessionRateLimiter(dynamicLimit = dynamicLimit, onLog = onLog)
            val rotateLock = Any()
            val strippedLogged = AtomicBoolean(false)
            val firstFailReason = AtomicReference<String?>(null)
            val firstFailKind = AtomicReference<FailKind>(FailKind.NONE)
            val firstFailHttpCode = AtomicInteger(0)
            val aborted = AtomicBoolean(false)

            val concurrencyController = AdaptiveConcurrencyController(
                dynamicLimit = dynamicLimit,
                maxConcurrencyCap = maxConcurrencyCap,
                isHttp2Fallback = { rateLimiter.useHttp2Fallback.get() },
                onThrottleEvict = { workerIdx ->
                    if (rateLimiter.useHttp2Fallback.get()) {
                        if (workerIdx >= 0) {
                            h2PoolGroup.rotateSlot(workerIdx)
                        } else {
                            h2PoolGroup.rotateAll()
                        }
                    } else {
                        NetClient.evictPoolAsync(activePool.get())
                    }
                }
            )

            fun rotateSessionPool() {
                if (rateLimiter.useHttp2Fallback.get()) {
                    h2PoolGroup.rotateAll()
                    onLog("速率持续衰减，已轮换 HTTP/2 多连接池")
                } else {
                    val oldPool = synchronized(rotateLock) {
                        val newPool = NetClient.newHttp1Pool()
                        val newClient = NetClient.withHttp1Pool(newPool, SEG_CONNECT_TIMEOUT_MS, SEG_READ_TIMEOUT_MS)
                        val prev = activePool.getAndSet(newPool)
                        activeClient.set(newClient)
                        prev
                    }
                    NetClient.evictPoolAsync(oldPool)
                    onLog("速率持续衰减，已轮换 HTTP/1.1 连接池")
                }
            }

            fun emitProgress(force: Boolean = false) {
                var emitDone = 0
                var emitBytes = 0L
                var emitSpeedBps = 0L
                var emitConc = 0
                var shouldEmit = false
                var shouldRotate = false
                synchronized(speedLock) {
                    val now = monoMs()
                    if (!force && (now - lastProgressMs).coerceAtLeast(0L) < 300L) {
                        return
                    }
                    val done = doneCount.get()
                    val bytesNow = totalDownloadedBytes.get()
                    val sessNow = sessionBytes.get()
                    if (!force && (done < lastEmittedDone || (done == lastEmittedDone && bytesNow < lastEmittedBytes))) {
                        return
                    }
                    lastProgressMs = now
                    lastEmittedDone = maxOf(lastEmittedDone, done)
                    lastEmittedBytes = maxOf(lastEmittedBytes, bytesNow)
                    val sample = speedTracker.sample(sessNow, activeWorkers.get(), now)
                    emitDone = done
                    emitBytes = bytesNow
                    emitSpeedBps = sample.speedBps
                    emitConc = dynamicLimit.get()
                    shouldRotate = sample.shouldRotate
                    shouldEmit = true
                }
                if (shouldEmit) {
                    val speed = FormatUtil.humanSize(emitSpeedBps) + "/s"
                    val pct = emitDone * 100f / total
                    onProgress(pct, -1L, "[download] HLS $emitDone/$total · ${FormatUtil.humanSize(emitBytes)} · $speed · ${emitConc}路")
                }
                if (shouldRotate) {
                    rotateSessionPool()
                }
            }

            if (pendingIndices.isNotEmpty()) {
                val cursor = AtomicInteger(0)
                val workerCount = minOf(maxConcurrencyCap, pendingIndices.size)
                try {
                    coroutineScope {
                        val ticker = launch {
                            while (!aborted.get()) {
                                delay(1_000L)
                                emitProgress(false)
                            }
                        }
                        try {
                            (0 until workerCount).map { workerIdx ->
                                async {
                                    if (workerIdx > 0) {
                                        var remainStaggerMs = workerIdx * WORKER_STAGGER_DELAY_MS
                                        while (remainStaggerMs > 0L) {
                                            currentCoroutineContext().ensureActive()
                                            if (aborted.get() || cursor.get() >= pendingIndices.size) {
                                                return@async !aborted.get()
                                            }
                                            val stepMs = minOf(remainStaggerMs, 50L)
                                            delay(stepMs)
                                            remainStaggerMs -= stepMs
                                        }
                                    }
                                    while (!aborted.get()) {
                                        currentCoroutineContext().ensureActive()
                                        rateLimiter.awaitCooldown { aborted.get() }
                                        if (aborted.get()) return@async false
                                        // 动态门控：当前活跃数超过动态上限时短暂让步
                                        var acquired = false
                                        while (!aborted.get()) {
                                            currentCoroutineContext().ensureActive()
                                            val curActive = activeWorkers.get()
                                            if (curActive < dynamicLimit.get()) {
                                                if (activeWorkers.compareAndSet(curActive, curActive + 1)) {
                                                    acquired = true
                                                    break
                                                }
                                            } else {
                                                if (cursor.get() >= pendingIndices.size) return@async true
                                                delay(40L)
                                            }
                                        }
                                        if (aborted.get()) {
                                            if (acquired) activeWorkers.decrementAndGet()
                                            return@async false
                                        }

                                        val pos = cursor.getAndIncrement()
                                        if (pos >= pendingIndices.size) {
                                            activeWorkers.decrementAndGet()
                                            break
                                        }
                                        val idx = pendingIndices[pos]
                                        try {
                                            val seg = segs[idx]
                                            val target = segFile(idx)
                                            val segCookie = cookieForDerivedUrl(activeOriginUrl, seg.uri, activeCookie)
                                            val res = downloadSegToFileRetry(
                                                seg = seg,
                                                target = target,
                                                referer = referer,
                                                cookie = segCookie,
                                                keyCache = keyCache,
                                                stripFakeTs = (seg.initUri == null),
                                                onChunkBytes = { delta ->
                                                    totalDownloadedBytes.addAndGet(delta)
                                                    sessionBytes.addAndGet(delta)
                                                    emitProgress(false)
                                                },
                                                onThrottle = { concurrencyController.onSegThrottle(workerIdx) },
                                                clientProvider = { useH2 ->
                                                    if (useH2) h2PoolGroup.clientFor(workerIdx) else activeClient.get()
                                                },
                                                rateLimiter = rateLimiter,
                                                isAborted = { aborted.get() }
                                            )
                                            if (!res.ok) {
                                                if (firstFailReason.compareAndSet(null, "分片#${seg.seq} ${res.briefError()}")) {
                                                    val kind = when {
                                                        res.code == 401 || res.code == 403 -> FailKind.AUTH_FORBIDDEN
                                                        DirectDownloader.isNoSpaceMessage(res.error) ||
                                                            res.error?.contains("磁盘空间不足") == true -> FailKind.DISK_FULL
                                                        else -> FailKind.NETWORK_TRANSIENT
                                                    }
                                                    firstFailKind.set(kind)
                                                    firstFailHttpCode.set(res.code.coerceAtLeast(0))
                                                }
                                                aborted.set(true)
                                                return@async false
                                            }
                                            concurrencyController.onSegSuccess(res.bytesWritten)
                                            if (res.strippedDiff > 0 && strippedLogged.compareAndSet(false, true)) {
                                                onLog("检测到伪装图片头，已自动对齐 TS 包（剥离 ${res.strippedDiff} 字节）")
                                            }
                                            val done = doneCount.incrementAndGet()
                                            emitProgress(done == total)
                                        } finally {
                                            activeWorkers.decrementAndGet()
                                        }
                                    }
                                    true
                                }
                            }.awaitAll()
                        } finally {
                            ticker.cancel()
                        }
                    }
                } catch (e: CancellationException) {
                    if (!aborted.get() || !currentCoroutineContext().isActive) {
                        // 外部主动暂停/取消：保留已完成的 .seg 和 .seg.tmp 分片，不删缓存目录
                        throw e
                    }
                } finally {
                    NetClient.evictPoolAsync(activePool.get())
                    h2PoolGroup.evictAll()
                }
            }

            val savedNow = doneCount.get()
            if (aborted.get() || savedNow < total) {
                val why = firstFailReason.get()?.let { "（$it）" } ?: ""
                val hasAnyData = hasSavedProgress(outDir, baseName, effectiveKey)
                val preservedDir = if (savedNow == 0 && !hasAnyData) {
                    runCatching { cacheDir.deleteRecursively() }
                    lastEffectiveKeyByBase.remove(baseMapKey(outDir, baseName))
                    onLog("直连 HLS 分片拉取中断$why，切换备用通道…")
                    null
                } else {
                    onLog(
                        "直连 HLS 中断$why，已保留 $savedNow/$total 个分片（${FormatUtil.humanSize(totalDownloadedBytes.get())}），" +
                            "网络恢复后点重试将从断点续传"
                    )
                    cacheDir
                }
                val kind = firstFailKind.get().takeIf { it != FailKind.NONE } ?: FailKind.NETWORK_TRANSIENT
                reportFail(kind, httpCode = firstFailHttpCode.get(), dir = preservedDir)
                return@withCacheDirLock null
            }

            // 全部 100% 分片就绪：按 EXT-X-MAP 分组后统一调用共享封装入口
            val initGroups = ArrayList<InitGroup>()
            run {
                var curSpec: InitMapSpec? = null
                var curFiles = ArrayList<File>()
                for (i in 0 until total) {
                    val spec = segs[i].initMapSpec()
                    if (curFiles.isNotEmpty() && spec != curSpec) {
                        initGroups.add(InitGroup(curSpec, curFiles))
                        curFiles = ArrayList()
                    }
                    curSpec = spec
                    curFiles.add(segFile(i))
                }
                if (curFiles.isNotEmpty()) {
                    initGroups.add(InitGroup(curSpec, curFiles))
                }
            }
            val multiInitLayout = initGroups.size > 1 || initMapCache.size > 1
            finalizeCachedSegmentsLocked(
                context = context,
                outDir = outDir,
                baseName = baseName,
                cacheDir = cacheDir,
                totalSegs = total,
                isFmp4 = singleInitBytes != null || multiInitLayout,
                hasInitMap = singleInitBytes != null || multiInitLayout,
                singleInitBytes = singleInitBytes,
                initGroups = initGroups,
                initMapCache = initMapCache,
                multiInitLayout = multiInitLayout,
                faststart = faststart,
                onLog = onLog,
                onProgress = { pct, msg -> onProgress(pct, -1L, msg) },
                onFailInfo = { info -> reportFail(info.kind, info.httpCode, info.cacheDir) }
            )
        }
        } catch (e: SecurityBlockedException) {
            reportFail(FailKind.SECURITY_BLOCKED)
            throw e
        }
    }

    /**
     * 共享缓存分片统一封装入口（供 DownloadEngine / PagePuller 在补齐缓存分片后直接复用）：
     * 内部获取 [cacheDirLocks] 目录互斥锁，完成分片合并、无损封装、音轨健康校验与成功后清理 [cacheDir]。
     */
    internal suspend fun finalizeCachedSegments(
        context: Context?,
        outDir: File,
        baseName: String,
        cacheDir: File,
        totalSegs: Int,
        isFmp4: Boolean = false,
        hasInitMap: Boolean = false,
        onLog: (String) -> Unit,
        onProgress: (Float, String) -> Unit,
        faststart: Boolean = true,
        initBytes: ByteArray? = null,
        onFailInfo: ((FailInfo) -> Unit)? = null
    ): File? = withContext(Dispatchers.IO) {
        withCacheDirLock(cacheDir) {
            val resolvedInitBytes = initBytes ?: if (hasInitMap) {
                listOf(File(cacheDir, "init.mp4"), File(cacheDir, "init_0.mp4"))
                    .firstOrNull { it.isFile && it.length() > 0L }
                    ?.let { runCatching { it.readBytes() }.getOrNull() }
            } else {
                null
            }
            if (hasInitMap && (resolvedInitBytes == null || resolvedInitBytes.isEmpty())) {
                onLog("缺少 fMP4 初始化段（init.mp4），保留断点目录跳过封装")
                return@withCacheDirLock null
            }
            finalizeCachedSegmentsLocked(
                context = context,
                outDir = outDir,
                baseName = baseName,
                cacheDir = cacheDir,
                totalSegs = totalSegs,
                isFmp4 = isFmp4 || resolvedInitBytes != null,
                hasInitMap = hasInitMap || resolvedInitBytes != null,
                singleInitBytes = resolvedInitBytes,
                initGroups = emptyList(),
                initMapCache = emptyMap(),
                multiInitLayout = false,
                faststart = faststart,
                onLog = onLog,
                onProgress = onProgress,
                onFailInfo = onFailInfo
            )
        }
    }

    private suspend fun finalizeCachedSegmentsLocked(
        context: Context?,
        outDir: File,
        baseName: String,
        cacheDir: File,
        totalSegs: Int,
        isFmp4: Boolean,
        hasInitMap: Boolean,
        singleInitBytes: ByteArray?,
        initGroups: List<InitGroup>,
        initMapCache: Map<InitMapSpec, ByteArray>,
        multiInitLayout: Boolean,
        faststart: Boolean,
        onLog: (String) -> Unit,
        onProgress: (Float, String) -> Unit,
        onFailInfo: ((FailInfo) -> Unit)?
    ): File? {
        if (totalSegs <= 0 || !cacheDir.isDirectory) return null
        fun segFile(idx: Int): File = File(cacheDir, String.format(Locale.US, "%06d.seg", idx))
        fun reportDiskFull() {
            onFailInfo?.invoke(FailInfo(kind = FailKind.DISK_FULL, httpCode = 0, cacheDir = cacheDir))
        }

        val mp4File = File(outDir, "$baseName.mp4")
        val mediaFiles: List<File> = if (multiInitLayout) {
            val initFiles = HashMap<InitMapSpec, File>(initMapCache.size)
            var initIdx = 0
            for ((spec, bytes) in initMapCache) {
                val initFile = File(cacheDir, "init_${initIdx++}.mp4")
                initFile.writeBytes(bytes)
                initFiles[spec] = initFile
            }
            val interleaved = ArrayList<File>(totalSegs + initGroups.size)
            for (g in initGroups) {
                g.spec?.let { spec -> initFiles[spec]?.let { interleaved.add(it) } }
                interleaved.addAll(g.files)
            }
            interleaved
        } else {
            (0 until totalSegs).map { segFile(it) }
        }
        if (mediaFiles.any { !it.isFile || it.length() <= 0L }) {
            onLog("缓存分片不完整，保留断点目录跳过封装")
            return null
        }

        val muxCtx = currentCoroutineContext()
        val tsFile = File(outDir, "$baseName.hls_tmp.ts")
        var tsReady = false

        val totalSegBytes = mediaFiles.sumOf { if (it.isFile) it.length() else 0L } +
            (if (!multiInitLayout) singleInitBytes?.size?.toLong() ?: 0L else 0L)
        val availableBytes = availableBytesOf(outDir)
        val enoughForFfmpegFaststart = availableBytes >= totalSegBytes * 2L + 64L * 1024L * 1024L
        val enoughForFfmpeg = availableBytes >= totalSegBytes + 64L * 1024L * 1024L
        val enoughForTsRelay = availableBytes >= totalSegBytes * 2L + 64L * 1024L * 1024L

        var cachedSourceHasAudio: Boolean? = null
        fun sourceHasAudio(fallbackTs: File? = null): Boolean {
            cachedSourceHasAudio?.let { if (it || fallbackTs == null) return it }
            fun inspectWithInit(initData: ByteArray?, seg: File): Boolean =
                seg.isFile && seg.length() > 0L && runCatching {
                    val ds = SegmentedMediaDataSource(initData, listOf(seg))
                    try {
                        Mp4Mux.inspect(ds).hasAudio
                    } finally {
                        runCatching { ds.close() }
                    }
                }.getOrDefault(false)

            var found = when {
                multiInitLayout -> {
                    val groupIndices = if (initGroups.isEmpty()) {
                        emptyList()
                    } else {
                        listOf(0, initGroups.size / 2, initGroups.lastIndex).distinct()
                    }
                    groupIndices.any { gIdx ->
                        val g = initGroups[gIdx]
                        val firstSeg = g.files.firstOrNull() ?: return@any false
                        inspectWithInit(g.spec?.let { initMapCache[it] }, firstSeg)
                    }
                }
                singleInitBytes != null -> {
                    val sampleIndices = if (mediaFiles.isEmpty()) {
                        emptyList()
                    } else {
                        listOf(0, mediaFiles.size / 2, mediaFiles.lastIndex).distinct()
                    }
                    sampleIndices.any { idx -> inspectWithInit(singleInitBytes, mediaFiles[idx]) }
                }
                else -> {
                    val sampleIndices = if (mediaFiles.isEmpty()) {
                        emptyList()
                    } else {
                        listOf(0, mediaFiles.size / 2, mediaFiles.lastIndex).distinct()
                    }
                    sampleIndices.any { idx ->
                        val f = mediaFiles[idx]
                        f.isFile && f.length() > 0L && runCatching { Mp4Mux.inspect(f).hasAudio }.getOrDefault(false)
                    }
                }
            }
            if (!found && fallbackTs != null && fallbackTs.isFile && fallbackTs.length() > 0L) {
                found = runCatching { Mp4Mux.inspect(fallbackTs).hasAudio }.getOrDefault(false)
            }
            cachedSourceHasAudio = found
            return found
        }

        fun isMp4TracksHealthy(mp4: File, fallbackTs: File? = null): Pair<Boolean, Mp4Mux.MediaInfo> {
            val info = Mp4Mux.inspect(mp4)
            val healthy = info.hasVideo && (!sourceHasAudio(fallbackTs) || info.hasAudio)
            return healthy to info
        }

        fun finishSuccess(file: File, logMsg: String? = null): File {
            runCatching { cacheDir.deleteRecursively() }
            lastEffectiveKeyByBase.remove(baseMapKey(outDir, baseName))
            if (logMsg != null) onLog(logMsg)
            return file
        }

        // 1. 优先使用内置 ffmpeg concat demuxer 无损直封（零 .ts 中转，省 2x 磁盘，绕开系统 MediaMuxer 写坏 TS->MP4 AAC 音轨的问题）
        val ffmpegUsable = if (context != null && !multiInitLayout && singleInitBytes == null && !isFmp4 && !hasInitMap) {
            withTimeoutOrNull(12_000L) {
                runInterruptible(Dispatchers.IO) { FfmpegCheck.status(context) }
            }?.usable == true
        } else {
            false
        }
        if (ffmpegUsable && context != null) {
            if (!enoughForFfmpeg) {
                onLog("磁盘剩余空间不足以 ffmpeg 转封装，改走零中转直封…")
            } else {
                onLog("正在无损封装 MP4…")
                onProgress(99.5f, "正在无损封装 MP4…")
                runCatching { mp4File.delete() }
                val concatListFile = File(outDir, "$baseName.hls_concat.txt")
                fun escapeConcatPath(path: String): String = path.replace("'", "'\\''")
                var concatReady = false
                try {
                    runCatching { concatListFile.delete() }
                    concatListFile.bufferedWriter(Charsets.UTF_8).use { writer ->
                        for (i in mediaFiles.indices) {
                            currentCoroutineContext().ensureActive()
                            val f = mediaFiles[i]
                            if (!f.isFile || f.length() <= 0L) {
                                throw IllegalStateException("分片 #$i 缺失")
                            }
                            writer.append("file '").append(escapeConcatPath(f.absolutePath)).append("'\n")
                        }
                    }
                    concatReady = concatListFile.isFile && concatListFile.length() > 0L

                    if (concatReady) {
                        onProgress(99.8f, "正在无损封装 MP4…")
                        val useFaststart = faststart && enoughForFfmpegFaststart
                        if (faststart && !enoughForFfmpegFaststart) {
                            onLog("磁盘剩余空间较紧，ffmpeg 跳过 faststart 以节省峰值空间…")
                        }
                        val ffRes = try {
                            remuxWithFfmpeg(
                                context = context,
                                inFile = concatListFile,
                                outFile = mp4File,
                                isConcatList = true,
                                faststart = useFaststart
                            ) { !muxCtx.isActive }
                        } catch (e: CancellationException) {
                            runCatching { mp4File.delete() }
                            throw e
                        }
                        if (ffRes.ok && mp4File.isFile && mp4File.length() > 0L) {
                            val (tracksHealthy, mp4Info) = isMp4TracksHealthy(mp4File)
                            if (tracksHealthy) {
                                return finishSuccess(
                                    mp4File,
                                    "直连 HLS 下完并由 ffmpeg 无损封装 mp4（${FormatUtil.humanSize(mp4File.length())}）"
                                )
                            }
                            onLog("ffmpeg 输出 MP4 轨道校验未通过（video=${mp4Info.hasVideo}, audio=${mp4Info.hasAudio}），回退系统封装…")
                        } else {
                            if (DirectDownloader.isNoSpaceMessage(ffRes.message)) {
                                runCatching { mp4File.delete() }
                                onLog("磁盘空间不足")
                                reportDiskFull()
                                return null
                            }
                            onLog("ffmpeg 无损封装失败（${ffRes.message.ifBlank { "输出为空" }.take(120)}），回退系统封装…")
                        }
                        runCatching { mp4File.delete() }
                    }
                } catch (t: Throwable) {
                    runCatching { mp4File.delete() }
                    if (t is CancellationException) throw t
                    if (DirectDownloader.isNoSpaceError(t)) {
                        onLog("磁盘空间不足")
                        reportDiskFull()
                        return null
                    }
                    if (t is IllegalStateException && t.message?.contains("缺失") == true) {
                        onLog("ffmpeg 生成分片清单异常（已保留断点分片）：${t.message}")
                        return null
                    }
                    onLog("ffmpeg 生成分片清单异常（${t.message ?: t.javaClass.simpleName}），回退系统封装…")
                } finally {
                    runCatching { concatListFile.delete() }
                }
            }
        }

        // 2. ffmpeg 不可用或失败时，回落到系统 MediaExtractor + MediaMuxer
        if (!tsReady) {
            val directMuxRes = try {
                if (multiInitLayout) {
                    // 多 EXT-X-MAP / TS+fMP4 混排：按各自 initMap 分段独立封装 .mp4 再合流，避免多 moov 硬拼喂给单个 MediaExtractor
                    remuxMultiInitGroups(initGroups, initMapCache, cacheDir, mp4File) { !muxCtx.isActive }
                } else {
                    val ds = SegmentedMediaDataSource(singleInitBytes, mediaFiles)
                    try {
                        Mp4Mux.remuxToMp4(ds, mp4File) { !muxCtx.isActive }
                    } finally {
                        runCatching { ds.close() }
                    }
                }
            } catch (e: CancellationException) {
                runCatching { mp4File.delete() }
                throw e
            } catch (t: Throwable) {
                if (DirectDownloader.isNoSpaceError(t)) {
                    runCatching { mp4File.delete() }
                    onLog("磁盘空间不足")
                    reportDiskFull()
                    return null
                }
                Mp4Mux.Result(false, "${t.javaClass.simpleName}: ${t.message ?: ""}")
            }

            var directFailReason = directMuxRes.message
            if (directMuxRes.ok && mp4File.isFile && mp4File.length() > 0L) {
                val (tracksHealthy, mp4Info) = isMp4TracksHealthy(mp4File)
                if (tracksHealthy) {
                    return finishSuccess(
                        mp4File,
                        "直连 HLS 下完并零中转直封 mp4（${FormatUtil.humanSize(mp4File.length())}）"
                    )
                }
                directFailReason = "轨道校验未通过（video=${mp4Info.hasVideo}, audio=${mp4Info.hasAudio}）"
            }
            runCatching { mp4File.delete() }
            if (DirectDownloader.isNoSpaceMessage(directMuxRes.message)) {
                onLog("磁盘空间不足")
                reportDiskFull()
                return null
            }
            if (multiInitLayout) {
                onLog("直连 HLS 多 EXT-X-MAP 分段合流失败（${directFailReason.ifBlank { "输出为空" }.take(120)}），切换备用通道…")
                return null
            }
            if (!enoughForTsRelay) {
                onLog("直连 HLS 零中转直封 mp4 失败（${directFailReason.ifBlank { "输出为空" }.take(120)}），且磁盘空间不足以中转 .ts")
                reportDiskFull()
                return null
            }
            onLog("直连 HLS 零中转直封 mp4 失败（${directFailReason.ifBlank { "输出为空" }.take(120)}），改走 .ts 合并兜底…")

            runCatching { tsFile.delete() }
            try {
                mergeMediaFilesToTs(tsFile, singleInitBytes, multiInitLayout, mediaFiles)
                tsReady = tsFile.isFile && tsFile.length() > 0L
            } catch (t: Throwable) {
                runCatching { tsFile.delete() }
                if (t is CancellationException) throw t
                if (DirectDownloader.isNoSpaceError(t)) {
                    onLog("磁盘空间不足")
                    reportDiskFull()
                    return null
                }
                onLog("直连 HLS 合并分片异常（已保留断点分片）：${t.message ?: t.javaClass.simpleName}")
                return null
            }
        }

        if (!tsReady || !tsFile.isFile || tsFile.length() == 0L) {
            runCatching { tsFile.delete() }
            return null
        }

        // 3a. 单 EXT-X-MAP / fMP4 落入 Path 3 后，若 ffmpeg 可用，先尝试单文件无损转封装
        if ((singleInitBytes != null || isFmp4) && context != null) {
            val canFfmpegSingle = withTimeoutOrNull(12_000L) {
                runInterruptible(Dispatchers.IO) { FfmpegCheck.status(context) }
            }?.usable == true
            if (canFfmpegSingle) {
                val availNow = availableBytesOf(outDir)
                val useFaststart = faststart && availNow >= totalSegBytes * 2L + 64L * 1024L * 1024L
                val ffRes = try {
                    remuxWithFfmpeg(
                        context = context,
                        inFile = tsFile,
                        outFile = mp4File,
                        isConcatList = false,
                        faststart = useFaststart
                    ) { !muxCtx.isActive }
                } catch (e: CancellationException) {
                    runCatching { tsFile.delete() }
                    runCatching { mp4File.delete() }
                    throw e
                }
                if (ffRes.ok && mp4File.isFile && mp4File.length() > 0L) {
                    val (tracksHealthy, mp4Info) = isMp4TracksHealthy(mp4File, fallbackTs = tsFile)
                    if (tracksHealthy) {
                        runCatching { tsFile.delete() }
                        return finishSuccess(
                            mp4File,
                            "直连 HLS 下完并由 ffmpeg 无损封装 mp4（${FormatUtil.humanSize(mp4File.length())}）"
                        )
                    }
                    onLog("ffmpeg 转封装 fMP4 轨道校验未通过（video=${mp4Info.hasVideo}, audio=${mp4Info.hasAudio}），回退系统封装…")
                } else {
                    if (DirectDownloader.isNoSpaceMessage(ffRes.message)) {
                        runCatching { tsFile.delete() }
                        runCatching { mp4File.delete() }
                        onLog("磁盘空间不足")
                        reportDiskFull()
                        return null
                    }
                    onLog("ffmpeg 转封装 fMP4 失败（${ffRes.message.ifBlank { "输出为空" }.take(120)}），回退系统封装…")
                }
                runCatching { mp4File.delete() }
            }
        }

        val remux = try {
            Mp4Mux.remuxToMp4(tsFile, mp4File) { !muxCtx.isActive }
        } catch (e: CancellationException) {
            runCatching { tsFile.delete() }
            runCatching { mp4File.delete() }
            throw e
        }
        var remuxHealthy = false
        var remuxFailReason = remux.message
        if (remux.ok && mp4File.isFile && mp4File.length() > 0L) {
            val (tracksHealthy, mp4Info) = isMp4TracksHealthy(mp4File, fallbackTs = tsFile)
            if (tracksHealthy) {
                remuxHealthy = true
            } else {
                remuxFailReason = "轨道校验未通过（video=${mp4Info.hasVideo}, audio=${mp4Info.hasAudio}）"
            }
        }
        return if (remuxHealthy) {
            runCatching { tsFile.delete() }
            finishSuccess(mp4File, "直连 HLS 下完并封装成 mp4（${FormatUtil.humanSize(mp4File.length())}）")
        } else {
            runCatching { mp4File.delete() }
            val fallbackExt = if (singleInitBytes != null || isFmp4) "mp4" else "ts"
            if (fallbackExt == "mp4") {
                val rawInfo = Mp4Mux.inspect(tsFile)
                val rawPlayable = (rawInfo.hasVideo || rawInfo.hasAudio) && rawInfo.hasVideo
                if (!rawPlayable) {
                    runCatching { tsFile.delete() }
                    onLog("直连 HLS 封装 mp4 失败且原始 fMP4 验真未通过（video=${rawInfo.hasVideo}, audio=${rawInfo.hasAudio}），已清理残片并切换备用通道…")
                    return null
                }
            }
            onLog("直连 HLS 封装 mp4 失败（${remuxFailReason.ifBlank { "输出为空" }.take(120)}），保留原始 .$fallbackExt 文件")
            val directOut = File(outDir, "$baseName.$fallbackExt")
            val finalOut = if (tsFile.renameTo(directOut)) directOut else tsFile
            if (finalOut.isFile && finalOut.length() > 0L) {
                finishSuccess(finalOut)
            } else {
                runCatching { tsFile.delete() }
                null
            }
        }
    }

    private fun availableBytesOf(dir: File): Long =
        runCatching { StatFs(dir.absolutePath).availableBytes.takeIf { it > 0L } }.getOrNull()
            ?: dir.usableSpace.takeIf { it > 0L }
            ?: Long.MAX_VALUE

    /** 使用 FileChannel.transferTo 零拷贝合并分片，绕过 JVM 堆拷贝，大视频合片提速数倍 */
    private suspend fun mergeMediaFilesToTs(
        tsFile: File,
        singleInitBytes: ByteArray?,
        multiInitLayout: Boolean,
        mediaFiles: List<File>
    ) {
        FileOutputStream(tsFile).use { fos ->
            if (!multiInitLayout && singleInitBytes != null && singleInitBytes.isNotEmpty()) {
                fos.write(singleInitBytes)
            }
            val outCh = fos.channel
            for (i in mediaFiles.indices) {
                currentCoroutineContext().ensureActive()
                val f = mediaFiles[i]
                if (!f.isFile || f.length() <= 0L) {
                    throw IllegalStateException("分片 #$i 缺失")
                }
                FileInputStream(f).use { fis ->
                    val inCh = fis.channel
                    val size = inCh.size()
                    var pos = 0L
                    var zeroReads = 0
                    while (pos < size) {
                        currentCoroutineContext().ensureActive()
                        val moved = inCh.transferTo(pos, size - pos, outCh)
                        if (moved > 0L) {
                            pos += moved
                            zeroReads = 0
                        } else {
                            zeroReads++
                            if (zeroReads >= 3) {
                                inCh.position(pos)
                                val copyBuf = ByteArray(128 * 1024)
                                while (pos < size) {
                                    currentCoroutineContext().ensureActive()
                                    val n = fis.read(copyBuf)
                                    if (n <= 0) break
                                    fos.write(copyBuf, 0, n)
                                    pos += n
                                }
                                if (pos < size) {
                                    throw IllegalStateException("分片 #$i 合并截断（$pos/$size）")
                                }
                                break
                            }
                            Thread.yield()
                        }
                    }
                }
            }
        }
    }

    /**
     * 调用内置 libffmpeg.so 将分片（concat list 或合并后的 .ts）无损转封装为 MP4：
     * 1) 首选附带 `-bsf:a aac_adtstoasc` 剥离 MPEG-TS AAC ADTS 头并生成合规 MP4 AudioSpecificConfig；
     * 2) 仅当报错明确指向无音频轨或非 AAC 音频格式不支持该滤镜（且非 ENOSPC / 坏包）时，去掉滤镜重试一次。
     */
    private fun remuxWithFfmpeg(
        context: Context,
        inFile: File,
        outFile: File,
        isConcatList: Boolean = false,
        faststart: Boolean = true,
        isCancelled: () -> Boolean
    ): Mp4Mux.Result {
        val bin = FfmpegCheck.ffmpegBinary(context)
        if (!bin.isFile || bin.length() <= 0L) {
            return Mp4Mux.Result(false, "未找到 libffmpeg.so")
        }
        val ldPath = FfmpegCheck.ldLibraryPath(context)

        var lastErrLog = ""

        fun runOnce(withAdtsFilter: Boolean): Mp4Mux.Result {
            lastErrLog = ""
            runCatching { outFile.delete() }
            val cmd = ArrayList<String>(22).apply {
                add(bin.absolutePath)
                add("-y")
                add("-fflags")
                add("+genpts+discardcorrupt")
                if (isConcatList) {
                    add("-f")
                    add("concat")
                    add("-safe")
                    add("0")
                }
                add("-i")
                add(inFile.absolutePath)
                add("-map")
                add("0:v:0?")
                add("-map")
                add("0:a:0?")
                add("-c")
                add("copy")
                if (withAdtsFilter) {
                    add("-bsf:a")
                    add("aac_adtstoasc")
                }
                if (faststart) {
                    add("-movflags")
                    add("+faststart")
                }
                add(outFile.absolutePath)
            }
            val pb = ProcessBuilder(cmd)
            pb.environment()["LD_LIBRARY_PATH"] = ldPath
            pb.redirectErrorStream(true)
            val proc = try {
                pb.start()
            } catch (t: Throwable) {
                lastErrLog = "启动 ffmpeg 失败: ${t.message ?: t.javaClass.simpleName}"
                return Mp4Mux.Result(false, lastErrLog)
            }
            val errTail = StringBuilder()
            val reader = Thread({
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        if (errTail.length > 2000) errTail.delete(0, 1000)
                        errTail.append(line).append('\n')
                    }
                }
            }, "vidsave-ffmpeg-mux").apply {
                isDaemon = true
                start()
            }
            val deadlineNs = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
            try {
                while (true) {
                    if (isCancelled()) {
                        runCatching { proc.destroyForcibly() }
                        runCatching { outFile.delete() }
                        throw CancellationException("ffmpeg 转封装已取消")
                    }
                    if (proc.waitFor(200, TimeUnit.MILLISECONDS)) {
                        break
                    }
                    if (System.nanoTime() > deadlineNs) {
                        runCatching { proc.destroyForcibly() }
                        runCatching { outFile.delete() }
                        lastErrLog = "ffmpeg 转封装超时"
                        return Mp4Mux.Result(false, lastErrLog)
                    }
                }
            } finally {
                runCatching { reader.join(500) }
            }
            val exit = proc.exitValue()
            if (exit == 0 && outFile.isFile && outFile.length() > 0L) {
                return Mp4Mux.Result(true)
            }
            runCatching { outFile.delete() }
            lastErrLog = errTail.toString()
            val msg = lastErrLog.trim().lines().lastOrNull().orEmpty()
            return Mp4Mux.Result(false, "ffmpeg exit=$exit ${msg.take(120)}")
        }

        val first = runOnce(withAdtsFilter = true)
        if (first.ok) return first
        if (!shouldRetryWithoutAdtsFilter(lastErrLog)) return first
        return runOnce(withAdtsFilter = false)
    }

    private fun shouldRetryWithoutAdtsFilter(errLog: String): Boolean {
        if (errLog.isBlank()) return false
        val lower = errLog.lowercase(Locale.ROOT)
        val forbidden = listOf(
            "enospc",
            "no space left on device",
            "磁盘空间不足",
            "转封装超时",
            "启动 ffmpeg 失败",
            "error parsing adts",
            "malformed aac",
            "invalid data found",
            "packet too small",
            "error applying bitstream filters",
            "failed to send packet to filter"
        )
        if (forbidden.any { lower.contains(it) }) return false
        val retryable = listOf(
            "does not contain any stream",
            "matches no streams",
            "not supported",
            "invalid argument",
            "not applicable",
            "incompatible"
        )
        return retryable.any { lower.contains(it) }
    }

    private fun looksLikeValidMp4File(file: File): Boolean {
        if (!file.isFile || file.length() <= 1024L) return false
        val head = ByteArray(12)
        val n = runCatching {
            FileInputStream(file).use { it.read(head) }
        }.getOrDefault(-1)
        if (n < 8) return false
        val box = ((head[4].toInt() and 0xFF) shl 24) or
            ((head[5].toInt() and 0xFF) shl 16) or
            ((head[6].toInt() and 0xFF) shl 8) or
            (head[7].toInt() and 0xFF)
        return box == 0x66747970 || // ftyp
            box == 0x6D6F6F76 ||    // moov
            box == 0x6D646174 ||    // mdat
            box == 0x66726565 ||    // free
            box == 0x77696465       // wide
    }

    private fun checkFfmpegUsableWithGuard(
        context: Context,
        timeoutMs: Long = 12_000L,
        isCancelled: () -> Boolean
    ): Boolean {
        if (isCancelled() || Thread.currentThread().isInterrupted) return false
        FfmpegCheck.cachedStatus(context)?.let { return it.usable }
        val resultRef = AtomicReference<FfmpegCheck.Status?>(null)
        val done = CountDownLatch(1)
        val worker = Thread({
            try {
                resultRef.set(runCatching { FfmpegCheck.status(context) }.getOrNull())
            } finally {
                done.countDown()
            }
        }, "vidsave-ffmpeg-status").apply {
            isDaemon = true
            start()
        }
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        try {
            while (true) {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    worker.interrupt()
                    return false
                }
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) {
                    worker.interrupt()
                    return false
                }
                val waitMs = minOf(100L, TimeUnit.NANOSECONDS.toMillis(remainingNs).coerceAtLeast(1L))
                if (done.await(waitMs, TimeUnit.MILLISECONDS)) {
                    return resultRef.get()?.usable == true
                }
            }
        } catch (_: InterruptedException) {
            worker.interrupt()
            Thread.currentThread().interrupt()
            return false
        }
    }

    /**
     * 公开单文件 TS 无损转 MP4 方法（供 [YtDlpRunner.maybeRemuxTs] 等调用）：
     * - 优先使用内置 ffmpeg 无损封装，附带 `-bsf:a aac_adtstoasc`；
     * - 输出先写入同目录临时 `.mp4`，校验有效后再原子替换到 [dstMp4]；
     * - 若因非 AAC 音轨触发可重试错误，去掉 `-bsf:a aac_adtstoasc` 重试一次。
     */
    fun remuxSingleTsWithFfmpeg(
        context: Context,
        srcTs: File,
        dstMp4: File,
        faststart: Boolean = false,
        onLog: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (isCancelled() || Thread.currentThread().isInterrupted) return false
        if (!srcTs.isFile || srcTs.length() <= 0L) return false
        if (!checkFfmpegUsableWithGuard(context, timeoutMs = 12_000L, isCancelled = isCancelled)) return false
        val bin = FfmpegCheck.ffmpegBinary(context)
        if (!bin.isFile || bin.length() <= 0L) return false
        val ldPath = FfmpegCheck.ldLibraryPath(context)

        val parentDir = dstMp4.parentFile ?: srcTs.parentFile
        val tmpMp4 = File(parentDir, "${dstMp4.nameWithoutExtension}.ffmpeg_tmp.mp4")
        var lastErrLog = ""

        fun runOnce(withAdtsFilter: Boolean): Boolean {
            lastErrLog = ""
            runCatching { tmpMp4.delete() }
            val cmd = ArrayList<String>(18).apply {
                add(bin.absolutePath)
                add("-y")
                add("-fflags")
                add("+genpts")
                add("-i")
                add(srcTs.absolutePath)
                add("-c")
                add("copy")
                if (withAdtsFilter) {
                    add("-bsf:a")
                    add("aac_adtstoasc")
                }
                if (faststart) {
                    add("-movflags")
                    add("+faststart")
                }
                add(tmpMp4.absolutePath)
            }
            val pb = ProcessBuilder(cmd)
            pb.environment()["LD_LIBRARY_PATH"] = ldPath
            pb.redirectErrorStream(true)
            val proc = try {
                pb.start()
            } catch (t: Throwable) {
                lastErrLog = "启动 ffmpeg 失败: ${t.message ?: t.javaClass.simpleName}"
                return false
            }
            val errTail = StringBuilder()
            val reader = Thread({
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        if (errTail.length > 2000) errTail.delete(0, 1000)
                        errTail.append(line).append('\n')
                    }
                }
            }, "vidsave-ffmpeg-single-mux").apply {
                isDaemon = true
                start()
            }
            val deadlineNs = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
            try {
                while (true) {
                    if (isCancelled() || Thread.currentThread().isInterrupted) {
                        runCatching { proc.destroyForcibly() }
                        runCatching { tmpMp4.delete() }
                        lastErrLog = "ffmpeg 转封装已取消"
                        return false
                    }
                    if (proc.waitFor(200, TimeUnit.MILLISECONDS)) {
                        break
                    }
                    if (System.nanoTime() > deadlineNs) {
                        runCatching { proc.destroyForcibly() }
                        runCatching { tmpMp4.delete() }
                        lastErrLog = "ffmpeg 转封装超时"
                        return false
                    }
                }
            } catch (_: InterruptedException) {
                runCatching { proc.destroyForcibly() }
                runCatching { tmpMp4.delete() }
                Thread.currentThread().interrupt()
                lastErrLog = "ffmpeg 转封装已取消"
                return false
            } finally {
                runCatching { reader.join(500) }
            }
            val exit = proc.exitValue()
            if (exit == 0 && looksLikeValidMp4File(tmpMp4)) {
                return true
            }
            runCatching { tmpMp4.delete() }
            lastErrLog = errTail.toString()
            return false
        }

        try {
            var ok = runOnce(withAdtsFilter = true)
            if (!ok && !isCancelled() && shouldRetryWithoutAdtsFilter(lastErrLog)) {
                ok = runOnce(withAdtsFilter = false)
            }
            if (!ok) {
                if (lastErrLog.isNotBlank() && !isCancelled()) {
                    val tail = lastErrLog.trim().lines().lastOrNull().orEmpty().take(120)
                    onLog("ffmpeg 无损转封装未成功（$tail），尝试系统封装…")
                }
                runCatching { tmpMp4.delete() }
                return false
            }
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                runCatching { tmpMp4.delete() }
                return false
            }
            if (!FormatUtil.atomicMove(tmpMp4, dstMp4)) {
                runCatching { tmpMp4.delete() }
                return false
            }
            if (dstMp4.exists() && dstMp4.length() > 1024L && looksLikeValidMp4File(dstMp4)) {
                return true
            }
            runCatching { dstMp4.delete() }
            return false
        } catch (t: Throwable) {
            runCatching { tmpMp4.delete() }
            onLog("ffmpeg 无损转封装异常（${t.message ?: t.javaClass.simpleName}），尝试系统封装…")
            return false
        }
    }

    private suspend fun downloadSegToFileRetry(
        seg: Seg,
        target: File,
        referer: String?,
        cookie: String?,
        keyCache: Map<String, SecretKeySpec>,
        stripFakeTs: Boolean,
        onChunkBytes: (Long) -> Unit,
        onThrottle: () -> Unit = {},
        clientProvider: (useHttp2: Boolean) -> OkHttpClient = { useH2 ->
            if (useH2) {
                NetClient.withTimeouts(SEG_CONNECT_TIMEOUT_MS, SEG_READ_TIMEOUT_MS)
            } else {
                NetClient.withHttp1Timeouts(SEG_CONNECT_TIMEOUT_MS, SEG_READ_TIMEOUT_MS)
            }
        },
        rateLimiter: SessionRateLimiter? = null,
        isAborted: () -> Boolean = { false }
    ): StreamSegResult {
        var last = StreamSegResult(ok = false, error = "未执行")
        var consecutiveFails = 0
        var totalAttempts = 0
        val maxTotalAttempts = 40
        var needFreshConn = false
        var inForbiddenProbe = false
        var forbiddenRetries = 0

        val trimmedReferer = referer?.takeIf { it.isNotBlank() }?.let {
            val origin = FormatUtil.originOf(it).trimEnd('/')
            if (origin.isNotBlank()) "$origin/" else it
        }

        while (totalAttempts < maxTotalAttempts) {
            currentCoroutineContext().ensureActive()
            if (isAborted()) break
            totalAttempts++

            var observedStage = 0
            var useTrimmedRef = false
            var includeOrigin = true
            var handledInSerialGate = false
            var reqEpoch = 0L

            val useSerialGate = rateLimiter != null &&
                (inForbiddenProbe || forbiddenRetries > 0 || rateLimiter.needsSerialGate())
            if (useSerialGate && rateLimiter != null) {
                handledInSerialGate = true
                last = rateLimiter.withSerialGate {
                    rateLimiter.awaitCooldown(isAborted)
                    if (isAborted()) {
                        StreamSegResult(ok = false, error = "已中止")
                    } else if (rateLimiter.isCircuitOpen()) {
                        StreamSegResult(ok = false, code = 403, error = "403 探测阶梯已耗尽")
                    } else {
                        observedStage = rateLimiter.forbiddenProbeStage.get()
                        useTrimmedRef = (observedStage >= 2) || rateLimiter.preferTrimmedReferer.get()
                        includeOrigin = !((observedStage >= 3) || rateLimiter.preferDropOrigin.get())
                        val effectiveReferer = if (useTrimmedRef) trimmedReferer else referer
                        val useHttp2 = rateLimiter.useHttp2Fallback.get()
                        val res = downloadSegToFileOnce(
                            seg = seg,
                            target = target,
                            referer = effectiveReferer,
                            cookie = cookie,
                            keyCache = keyCache,
                            stripFakeTs = stripFakeTs,
                            onChunkBytes = onChunkBytes,
                            forceNewConn = needFreshConn,
                            useHttp2 = useHttp2,
                            includeOrigin = includeOrigin,
                            clientProvider = { clientProvider(useHttp2) }
                        )
                        when {
                            res.ok -> {
                                rateLimiter.onSuccessLocked(
                                    usedTrimmedReferer = useTrimmedRef,
                                    droppedOrigin = !includeOrigin
                                )
                            }
                            res.code == 403 -> {
                                val tmpFile = File(target.parentFile, "${target.name}.tmp")
                                val deletedTmp = tmpFile.isFile && runCatching { tmpFile.delete() }.getOrDefault(false)
                                rateLimiter.onForbiddenLocked(
                                    observedStage = observedStage,
                                    deletedRangeTmp = deletedTmp
                                )
                            }
                            res.code == 429 -> {
                                rateLimiter.onRateLimited429()
                            }
                        }
                        res
                    }
                }
            } else {
                rateLimiter?.awaitCooldown(isAborted)
                if (isAborted()) break
                reqEpoch = rateLimiter?.epoch?.get() ?: 0L
                observedStage = rateLimiter?.forbiddenProbeStage?.get() ?: 0
                useTrimmedRef = (observedStage >= 2) || (rateLimiter?.preferTrimmedReferer?.get() == true)
                includeOrigin = !((observedStage >= 3) || (rateLimiter?.preferDropOrigin?.get() == true))
                val effectiveReferer = if (useTrimmedRef) trimmedReferer else referer
                val useHttp2 = rateLimiter?.useHttp2Fallback?.get() == true
                last = downloadSegToFileOnce(
                    seg = seg,
                    target = target,
                    referer = effectiveReferer,
                    cookie = cookie,
                    keyCache = keyCache,
                    stripFakeTs = stripFakeTs,
                    onChunkBytes = onChunkBytes,
                    forceNewConn = needFreshConn,
                    useHttp2 = useHttp2,
                    includeOrigin = includeOrigin,
                    clientProvider = { clientProvider(useHttp2) }
                )
            }
            if (last.ok) {
                if (!handledInSerialGate) {
                    rateLimiter?.onSuccess(
                        reqEpoch = reqEpoch,
                        usedTrimmedReferer = useTrimmedRef,
                        droppedOrigin = !includeOrigin
                    )
                }
                return last
            }
            if (isAborted()) break
            // 401/404/410 权限失效/资源不存在或不可恢复 fatal 直接终止；403 交由会话级限流恢复机阶梯探测
            if (last.fatal || last.code in listOf(401, 404, 410)) break

            if (last.code == 403) {
                if (!handledInSerialGate) {
                    val tmpFile = File(target.parentFile, "${target.name}.tmp")
                    val deletedTmp = tmpFile.isFile && runCatching { tmpFile.delete() }.getOrDefault(false)
                    rateLimiter?.recordForbidden(
                        observedStage = observedStage,
                        deletedRangeTmp = deletedTmp
                    )
                }
                inForbiddenProbe = true
                forbiddenRetries++
                if (rateLimiter == null || rateLimiter.isCircuitOpen()) {
                    break
                }
                needFreshConn = true
                continue
            }

            if (last.code == 429) {
                onThrottle()
                if (!handledInSerialGate) {
                    rateLimiter?.onRateLimited429()
                }
                needFreshConn = true
                if (consecutiveFails >= RETRY_DELAYS_MS.size) break
                consecutiveFails++
                if (rateLimiter == null) {
                    delay(RETRY_DELAYS_MS[minOf(consecutiveFails - 1, RETRY_DELAYS_MS.lastIndex)])
                }
                continue
            }

            if (last.partialRangeContinue && last.bytesDelta > 0L) {
                // CDN 分块限流返回部分 206：不计入失败，保留健康 keep-alive 连接继续接力拉取剩余字节
                consecutiveFails = 0
                needFreshConn = false
                delay(100L)
                continue
            }

            // 断流时自动降档并发保稳，仅在真实失败/超时/截断重试时强制新连接避免复用损坏套接字
            onThrottle()
            needFreshConn = true

            // 关键：只要本轮 Range 接力有新字节进账，就重置连续失败计数（10MB 大分片分几段也能稳稳啃完）
            if (last.bytesDelta > 0L) {
                consecutiveFails = 0
                delay(600L)
            } else {
                if (consecutiveFails >= RETRY_DELAYS_MS.size) break
                delay(RETRY_DELAYS_MS[consecutiveFails])
                consecutiveFails++
            }
        }
        return last
    }

    private suspend fun downloadSegToFileOnce(
        seg: Seg,
        target: File,
        referer: String?,
        cookie: String?,
        keyCache: Map<String, SecretKeySpec>,
        stripFakeTs: Boolean,
        onChunkBytes: (Long) -> Unit,
        forceNewConn: Boolean = false,
        useHttp2: Boolean = false,
        includeOrigin: Boolean = true,
        clientProvider: () -> OkHttpClient = { NetClient.withHttp1Timeouts(SEG_CONNECT_TIMEOUT_MS, SEG_READ_TIMEOUT_MS) }
    ): StreamSegResult {
        currentCoroutineContext().ensureActive()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val needDecrypt = seg.key != null && seg.key.method != "NONE" && !seg.key.uri.isNullOrBlank()
        val existingOffset = if (!needDecrypt && tmp.isFile && tmp.length() > 0L) tmp.length() else 0L
        var effectiveOffset = existingOffset
        var rangeIgnoredOverwrite = false
        var deltaThisAttempt = 0L
        var strippedDiff = 0

        return try {
            val reqBuilder = NetClient.browserRequest(
                seg.uri,
                referer = referer,
                cookie = cookie,
                accept = "*/*",
                includeOrigin = includeOrigin
            )
            var sentRangeStart = -1L
            var sentRangeEnd: Long? = null
            if (seg.byteRangeLength > 0L && seg.byteRangeOffset >= 0L) {
                val rangeStart = seg.byteRangeOffset + existingOffset
                val rangeEnd = seg.byteRangeOffset + seg.byteRangeLength - 1L
                if (rangeStart > rangeEnd) {
                    runCatching { tmp.delete() }
                    return StreamSegResult(ok = false, code = 416, error = "ByteRange 越界，已重置分片")
                }
                sentRangeStart = rangeStart
                sentRangeEnd = rangeEnd
                reqBuilder.header("Range", "bytes=$rangeStart-$rangeEnd")
            } else if (existingOffset > 0L) {
                sentRangeStart = existingOffset
                reqBuilder.header("Range", "bytes=$existingOffset-")
            }
            if (forceNewConn && !useHttp2) {
                reqBuilder.header("Connection", "close")
            }
            NetClient.useCancellable(reqBuilder.build(), clientProvider()) { resp ->
                if (resp.code == 416 && existingOffset > 0L) {
                    // 本地 .tmp 已达到或超过服务器文件大小，直接清理重来一次
                    runCatching { tmp.delete() }
                    return StreamSegResult(ok = false, code = 416, error = "Range 越界，已重置分片")
                }
                if (!resp.isSuccessful) {
                    return StreamSegResult(ok = false, code = resp.code)
                }
                if (sentRangeStart >= 0L) {
                    if (resp.code == 200 && existingOffset > 0L && seg.byteRangeLength <= 0L) {
                        // 服务端忽略普通分片续传的 Range 头返回整片 200：删除半截 .seg.tmp 并直接用当前 200 响应体从偏移 0 整片覆写，消除永久断点死锁
                        runCatching { tmp.delete() }
                        effectiveOffset = 0L
                        rangeIgnoredOverwrite = true
                    } else if (resp.code != 206) {
                        return StreamSegResult(
                            ok = false,
                            code = resp.code,
                            error = "服务端忽略 Range 返回 HTTP ${resp.code}",
                            fatal = true
                        )
                    } else {
                        val cr = resp.header("Content-Range")
                        if (!isValidContentRange(cr, sentRangeStart, sentRangeEnd)) {
                            runCatching { tmp.delete() }
                            return StreamSegResult(
                                ok = false,
                                code = resp.code,
                                error = if (cr.isNullOrBlank()) {
                                    "206 响应缺失 Content-Range，重置重下"
                                } else {
                                    "服务端返回非法 Content-Range: $cr"
                                },
                                fatal = false
                            )
                        }
                    }
                }
                val body = resp.body ?: return StreamSegResult(ok = false, code = resp.code, error = "空响应体")

                val ioBufs = borrowSegIoBuffers()
                try {
                val headBuf = ioBufs.headBuf
                val readBuf = ioBufs.readBuf
                val writeBuf = ioBufs.writeBuf

                var written = 0L
                if (needDecrypt) {
                    val k = seg.key!!
                    val spec = keyCache[k.uri]
                    if (spec == null) return StreamSegResult(ok = false, error = "缺少解密密钥")
                    val iv = k.ivHex?.takeIf { it.isNotBlank() }?.let { hexToIv(it) } ?: seqToIv(seg.seq)
                    val cipher = try {
                        ioBufs.borrowAesCipher().apply {
                            init(Cipher.DECRYPT_MODE, spec, IvParameterSpec(iv))
                        }
                    } catch (e: Throwable) {
                        ioBufs.resetAesCipher()
                        throw e
                    }
                    // 128KB 大块直调 cipher.update/doFinal，绕过 CipherInputStream 内部 512B 硬编码缓冲（JNI 跨越直降 256 倍）
                    val decBuf = ioBufs.decBuf
                    val contentLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val crTotalEnc = if (resp.code == 206) DirectDownloader.parseContentRangeTotal(resp.header("Content-Range")) else -1L
                    val expectedRawLen = when {
                        seg.byteRangeLength > 0L -> seg.byteRangeLength
                        crTotalEnc > 0L -> maxOf(crTotalEnc, contentLen)
                        contentLen > 0L -> contentLen
                        else -> -1L
                    }
                    var rawReadBytes = 0L
                    var truncated = false
                    try {
                        body.byteStream().use { rawIn ->
                            FileOutputStream(tmp).use { fos ->
                                var headLen = 0
                                var headerFlushed = false
                                var wPos = 0
                                var unflush = 0L

                                fun emitDecrypted(src: ByteArray, len: Int) {
                                    if (len <= 0) return
                                    var off = 0
                                    var rem = len
                                    if (!headerFlushed) {
                                        val take = minOf(headBuf.size - headLen, rem)
                                        System.arraycopy(src, off, headBuf, headLen, take)
                                        headLen += take
                                        off += take
                                        rem -= take
                                        if (headLen >= headBuf.size) {
                                            val skip = if (stripFakeTs) findFakeHeaderOffset(headBuf, headLen) else 0
                                            strippedDiff = skip
                                            val cleanLen = headLen - skip
                                            wPos = writeBuffered(fos, writeBuf, wPos, headBuf, skip, cleanLen)
                                            written += cleanLen
                                            deltaThisAttempt += cleanLen
                                            onChunkBytes(cleanLen.toLong())
                                            headerFlushed = true
                                        }
                                    }
                                    if (rem > 0) {
                                        wPos = writeBuffered(fos, writeBuf, wPos, src, off, rem)
                                        written += rem
                                        deltaThisAttempt += rem
                                        unflush += rem
                                        if (unflush >= 256 * 1024L) {
                                            if (wPos > 0) {
                                                fos.write(writeBuf, 0, wPos)
                                                wPos = 0
                                            }
                                            onChunkBytes(unflush)
                                            unflush = 0L
                                        }
                                    }
                                }

                                // 先探测前 64 字节：若密文外包了常见图片魔数（PNG/GIF/JPEG/BMP），仅在有界前缀内剥离外层图片头后用 CipherInputStream 流式解密写盘
                                var firstRead = 0
                                while (firstRead < 64) {
                                    currentCoroutineContext().ensureActive()
                                    val n = rawIn.read(readBuf, firstRead, minOf(readBuf.size, FAKE_HEADER_SCAN_LIMIT) - firstRead)
                                    if (n <= 0) break
                                    firstRead += n
                                }
                                if (firstRead <= 0) {
                                    return StreamSegResult(ok = false, error = "空分片")
                                }
                                rawReadBytes += firstRead

                                var prefixLen = firstRead
                                var outerStrip = 0
                                var hitEofDuringPrefix = false
                                if (startsWithImageMagic(readBuf, firstRead)) {
                                    // 仅缓冲最多 FAKE_HEADER_SCAN_LIMIT (64KB) 以定位 PNG IEND / JPEG EOI / BMP / GIF 尾，杜绝无上限内存缓冲 OOM
                                    while (prefixLen < FAKE_HEADER_SCAN_LIMIT) {
                                        currentCoroutineContext().ensureActive()
                                        val n = rawIn.read(readBuf, prefixLen, FAKE_HEADER_SCAN_LIMIT - prefixLen)
                                        if (n <= 0) {
                                            hitEofDuringPrefix = true
                                            break
                                        }
                                        prefixLen += n
                                        rawReadBytes += n
                                    }
                                    outerStrip = detectOuterImageHeaderOffset(
                                        prefix = readBuf,
                                        prefixLen = prefixLen,
                                        contentLen = expectedRawLen,
                                        eofReached = hitEofDuringPrefix,
                                        spec = spec,
                                        iv = iv
                                    )
                                }
                                val tailLen = prefixLen - outerStrip
                                if (tailLen > 0) {
                                    val tailOut = cipher.update(readBuf, outerStrip, tailLen, decBuf, 0)
                                    emitDecrypted(decBuf, tailOut)
                                }
                                if (!hitEofDuringPrefix) {
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val n = rawIn.read(readBuf)
                                        if (n <= 0) break
                                        rawReadBytes += n
                                        val outLen = cipher.update(readBuf, 0, n, decBuf, 0)
                                        emitDecrypted(decBuf, outLen)
                                    }
                                }
                                if (expectedRawLen > 0L && rawReadBytes < expectedRawLen) {
                                    truncated = true
                                } else {
                                    val finalLen = cipher.doFinal(decBuf, 0)
                                    emitDecrypted(decBuf, finalLen)

                                    if (!headerFlushed) {
                                        if (headLen <= 0) return StreamSegResult(ok = false, error = "空分片")
                                        val skip = if (stripFakeTs) findFakeHeaderOffset(headBuf, headLen) else 0
                                        strippedDiff = outerStrip + skip
                                        val cleanLen = headLen - skip
                                        wPos = writeBuffered(fos, writeBuf, wPos, headBuf, skip, cleanLen)
                                        written += cleanLen
                                        deltaThisAttempt += cleanLen
                                        onChunkBytes(cleanLen.toLong())
                                    } else {
                                        strippedDiff += outerStrip
                                    }
                                    if (wPos > 0) fos.write(writeBuf, 0, wPos)
                                    if (unflush > 0L) onChunkBytes(unflush)
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        ioBufs.resetAesCipher()
                        throw e
                    }
                    if (truncated) {
                        ioBufs.resetAesCipher()
                        runCatching { tmp.delete() }
                        return StreamSegResult(
                            ok = false,
                            bytesWritten = written,
                            bytesDelta = 0L,
                            error = "加密分片截断（已收 ${FormatUtil.humanSize(rawReadBytes)}/${FormatUtil.humanSize(expectedRawLen)}）"
                        )
                    }
                } else {
                    val append = effectiveOffset > 0L && resp.code == 206
                    val contentLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val crHeader = if (resp.code == 206) resp.header("Content-Range") else null
                    val crBounds = DirectDownloader.parseContentRangeBounds(crHeader)
                    val crTotal = DirectDownloader.parseContentRangeTotal(crHeader)
                    val crSpan = if (crBounds != null) (crBounds.second - crBounds.first + 1L) else -1L
                    val responseExpectedEnd = when {
                        crSpan > 0L -> effectiveOffset + crSpan
                        contentLen > 0L -> if (append) effectiveOffset + contentLen else contentLen
                        else -> -1L
                    }
                    val expectedTotal = when {
                        seg.byteRangeLength > 0L -> seg.byteRangeLength
                        crTotal > 0L -> maxOf(crTotal, responseExpectedEnd)
                        responseExpectedEnd > 0L -> responseExpectedEnd
                        else -> -1L
                    }
                    written = if (append) effectiveOffset else 0L

                    body.byteStream().use { ins ->
                        FileOutputStream(tmp, append).use { fos ->
                            var wPos = 0
                            if (!append) {
                                // 首段先读至多 64KB 做伪图片头对齐（零拷贝切片）
                                var headLen = 0
                                while (headLen < headBuf.size) {
                                    currentCoroutineContext().ensureActive()
                                    val n = ins.read(headBuf, headLen, headBuf.size - headLen)
                                    if (n <= 0) break
                                    headLen += n
                                }
                                if (headLen <= 0) {
                                    return StreamSegResult(ok = false, error = "空分片")
                                }
                                val skip = if (stripFakeTs) findFakeHeaderOffset(headBuf, headLen) else 0
                                strippedDiff = skip
                                val cleanLen = headLen - skip
                                wPos = writeBuffered(fos, writeBuf, wPos, headBuf, skip, cleanLen)
                                written += cleanLen
                                deltaThisAttempt += cleanLen
                                onChunkBytes(cleanLen.toLong())
                            }

                            var unflushBytes = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = ins.read(readBuf)
                                if (n <= 0) break
                                wPos = writeBuffered(fos, writeBuf, wPos, readBuf, 0, n)
                                written += n
                                deltaThisAttempt += n
                                unflushBytes += n
                                if (unflushBytes >= 256 * 1024L) {
                                    if (wPos > 0) {
                                        fos.write(writeBuf, 0, wPos)
                                        wPos = 0
                                    }
                                    onChunkBytes(unflushBytes)
                                    unflushBytes = 0L
                                }
                            }
                            if (wPos > 0) fos.write(writeBuf, 0, wPos)
                            if (unflushBytes > 0L) onChunkBytes(unflushBytes)
                        }
                    }

                    // 校验是否被中途截断或 CDN 分块限流仅返回部分 206（未到达 Content-Range total 绝不可重命名为完成分片）
                    val minExpected = if (expectedTotal > 0L) expectedTotal - strippedDiff else -1L
                    val reachedContentRangeTotal = !(resp.code == 206 && seg.byteRangeLength <= 0L && crTotal > 0L &&
                        (written + strippedDiff < crTotal || (crBounds != null && crBounds.second + 1L < crTotal)))
                    if ((minExpected > 0L && written < minExpected) || !reachedContentRangeTotal) {
                        if (strippedDiff > 0 || rangeIgnoredOverwrite) {
                            runCatching { tmp.delete() }
                        }
                        val targetTotal = when {
                            crTotal > 0L && seg.byteRangeLength <= 0L -> crTotal
                            minExpected > 0L -> minExpected
                            else -> expectedTotal
                        }
                        val isPartial206Chunk = resp.code == 206 &&
                            seg.byteRangeLength <= 0L &&
                            crTotal > 0L &&
                            crBounds != null &&
                            crBounds.second + 1L < crTotal &&
                            (responseExpectedEnd <= 0L || written + strippedDiff >= responseExpectedEnd)
                        return StreamSegResult(
                            ok = false,
                            bytesWritten = written,
                            bytesDelta = if (strippedDiff > 0 || rangeIgnoredOverwrite) 0L else deltaThisAttempt,
                            strippedDiff = strippedDiff,
                            error = if (isPartial206Chunk) {
                                "CDN 分块返回部分 206（已收 ${FormatUtil.humanSize(written)}/${FormatUtil.humanSize(targetTotal)}），继续续传"
                            } else {
                                "连接提前关闭（已收 ${FormatUtil.humanSize(written)}/${FormatUtil.humanSize(targetTotal)}）"
                            },
                            partialRangeContinue = isPartial206Chunk && strippedDiff == 0 && !rangeIgnoredOverwrite
                        )
                    }
                }

                if (written <= 0L) {
                    runCatching { tmp.delete() }
                    return StreamSegResult(ok = false, error = "空分片")
                }
                if (target.exists()) runCatching { target.delete() }
                if (!tmp.renameTo(target)) {
                    runCatching { tmp.delete() }
                    return StreamSegResult(ok = false, error = "落盘重命名失败")
                }
                StreamSegResult(
                    ok = true,
                    bytesWritten = written,
                    bytesDelta = deltaThisAttempt,
                    strippedDiff = strippedDiff,
                    code = resp.code
                )
                } finally {
                    returnSegIoBuffers(ioBufs)
                }
            }
        } catch (e: CancellationException) {
            if (needDecrypt || strippedDiff > 0 || rangeIgnoredOverwrite || !tmp.isFile || tmp.length() <= 0L) {
                runCatching { tmp.delete() }
            }
            throw e
        } catch (t: Throwable) {
            // 未加密、未剥离伪头且服务端支持 Range 时保留 .tmp 供下次续传；否则或磁盘满时直接删除
            val noSpace = DirectDownloader.isNoSpaceError(t)
            if (noSpace || needDecrypt || strippedDiff > 0 || rangeIgnoredOverwrite || !tmp.isFile || tmp.length() <= 0L) {
                runCatching { tmp.delete() }
            }
            currentCoroutineContext().ensureActive()
            if (noSpace) {
                return StreamSegResult(ok = false, error = "磁盘空间不足", fatal = true)
            }
            StreamSegResult(
                ok = false,
                bytesDelta = if (needDecrypt || strippedDiff > 0 || rangeIgnoredOverwrite) 0L else deltaThisAttempt,
                error = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(90)
            )
        }
    }

    private suspend fun fetchPlaylistText(
        url: String,
        referer: String?,
        cookie: String?,
        onLog: (String) -> Unit,
        depth: Int
    ): FetchTextResult {
        val maxAttempts = 4
        var res = FetchTextResult(error = "未执行")
        for (attempt in 0 until maxAttempts) {
            currentCoroutineContext().ensureActive()
            res = fetchTextWithFinalUrl(url, referer, cookie, useFreshHttp1 = attempt > 0)
            if (res.body != null) break
            // 确定性客户端错误或体积异常直接终止，不再无意义重试
            val code = res.code
            val nonRetryable = (code in 300..399) ||
                (code in 400..499 && code != 408 && code != 429) ||
                (code in 200..299 && res.error != null)
            if (nonRetryable || attempt >= maxAttempts - 1) break
            val backoffMs = when (attempt) {
                0 -> 500L
                1 -> 1_200L
                else -> 2_500L
            }
            onLog("直连 HLS 拉播放列表瞬时失败（${res.briefError()}），切换 HTTP/1.1 独立连接第 ${attempt + 2} 次重试…")
            delay(backoffMs)
        }
        val rawBody = res.body
        val finalUrl = res.finalUrl ?: url
        if (rawBody == null) {
            onLog("直连 HLS 拉播放列表失败（${res.briefError()}）")
            return FetchTextResult(finalUrl = null, body = null, code = res.code, error = res.error)
        }
        val clean = cleanM3u(rawBody)
        if (clean.startsWith("#EXTM3U")) {
            return FetchTextResult(finalUrl = finalUrl, body = clean, code = res.code)
        }
        if (depth < MAX_JSON_DEPTH && clean.startsWith("{")) {
            val inner = extractJsonM3u8(clean)
            if (inner != null && inner != url) {
                if (!isAllowedDerivedUrl(finalUrl, inner) || !isAllowedDerivedUrl(url, inner)) {
                    val msg = "直连 HLS 接口 JSON 返回非法、非公网或协议降级地址，已拒绝跟进"
                    onLog(msg)
                    throw SecurityBlockedException(msg)
                }
                val innerCookie = cookieForDerivedUrl(url, inner, cookieForDerivedUrl(finalUrl, inner, cookie))
                onLog("直连 HLS 接口返回 JSON，跟进真实播放列表：${inner.take(110)}")
                return fetchPlaylistText(inner, referer, innerCookie, onLog, depth + 1)
            }
        }
        onLog("直连 HLS 拿到的不是 #EXTM3U（开头：${clean.take(40).replace('\n', ' ')}），准备切换备用通道…")
        return FetchTextResult(finalUrl = null, body = null, code = res.code, error = "非 #EXTM3U")
    }

    private suspend fun fetchTextWithFinalUrl(
        url: String,
        referer: String?,
        cookie: String?,
        useFreshHttp1: Boolean = false
    ): FetchTextResult {
        currentCoroutineContext().ensureActive()
        val tempPool = if (useFreshHttp1) NetClient.newHttp1Pool(maxIdle = 2, keepAliveSec = 15L) else null
        return try {
            val reqBuilder = NetClient.browserRequest(url, referer = referer, cookie = cookie, accept = "*/*")
            if (useFreshHttp1) reqBuilder.header("Connection", "close")
            val req = reqBuilder.build()
            val client = if (tempPool != null) {
                NetClient.withHttp1Pool(tempPool, connectMs = 12_000L, readMs = 20_000L)
            } else {
                NetClient.withTimeouts(10_000L, 15_000L)
            }
            NetClient.useCancellable(req, client) { resp ->
                if (!resp.isSuccessful) {
                    return FetchTextResult(code = resp.code)
                }
                val finalUrl = resp.request.url.toString()
                val rb = resp.body
                    ?: return FetchTextResult(code = resp.code, error = "空响应体")
                val maxPlaylistBytes = 4 * 1024 * 1024
                val cl = rb.contentLength()
                if (cl > maxPlaylistBytes) {
                    return FetchTextResult(code = resp.code, error = "播放列表体积异常（${cl / 1024} KB）")
                }
                val raw = rb.byteStream().use { ins ->
                    val baos = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = ins.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxPlaylistBytes) {
                            return FetchTextResult(code = resp.code, error = "播放列表超过 4MB 上限")
                        }
                        baos.write(buf, 0, n)
                    }
                    baos.toByteArray()
                }
                val charset = rb.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                FetchTextResult(finalUrl = finalUrl, body = String(raw, charset), code = resp.code)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            FetchTextResult(error = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(90))
        } finally {
            if (tempPool != null) NetClient.evictPoolAsync(tempPool)
        }
    }

    private fun isValidContentRange(contentRange: String?, expectedStart: Long, expectedEnd: Long?): Boolean {
        val (start, end) = DirectDownloader.parseContentRangeBounds(contentRange) ?: return false
        if (start != expectedStart) return false
        if (expectedEnd != null && end != expectedEnd) return false
        val totalPart = contentRange?.substringAfter('/', "")?.trim()
        if (!totalPart.isNullOrEmpty() && totalPart != "*") {
            val total = totalPart.toLongOrNull() ?: return false
            if (end >= total) return false
        }
        return true
    }

    private suspend fun fetchBytesRetry(
        url: String,
        referer: String?,
        cookie: String?,
        rangeStart: Long = -1L,
        rangeEnd: Long? = null,
        maxBytes: Int = -1
    ): FetchBytesResult {
        val maxAttempts = 3
        var last = FetchBytesResult(error = "未执行")
        for (attempt in 0 until maxAttempts) {
            currentCoroutineContext().ensureActive()
            last = fetchBytes(
                url = url,
                referer = referer,
                cookie = cookie,
                rangeStart = rangeStart,
                rangeEnd = rangeEnd,
                maxBytes = maxBytes,
                useFreshHttp1 = attempt > 0
            )
            val b = last.bytes
            if (b != null && b.isNotEmpty()) return last
            if (last.fatal) return last
            val code = last.code
            val nonRetryable = (code in 300..399) ||
                (code in 400..499 && code != 408 && code != 429)
            if (nonRetryable || attempt >= maxAttempts - 1) return last
            delay(400L * (attempt + 1))
        }
        return last
    }

    private suspend fun fetchBytes(
        url: String,
        referer: String?,
        cookie: String?,
        rangeStart: Long = -1L,
        rangeEnd: Long? = null,
        maxBytes: Int = -1,
        useFreshHttp1: Boolean = false
    ): FetchBytesResult {
        currentCoroutineContext().ensureActive()
        val tempPool = if (useFreshHttp1) NetClient.newHttp1Pool(maxIdle = 2, keepAliveSec = 15L) else null
        return try {
            val reqBuilder = NetClient.browserRequest(url, referer = referer, cookie = cookie, accept = "*/*")
            if (useFreshHttp1) reqBuilder.header("Connection", "close")
            val sentRange = rangeStart >= 0L
            if (sentRange) {
                val headerVal = if (rangeEnd != null) "bytes=$rangeStart-$rangeEnd" else "bytes=$rangeStart-"
                reqBuilder.header("Range", headerVal)
            }
            val client = if (tempPool != null) {
                NetClient.withHttp1Pool(tempPool, connectMs = 12_000L, readMs = 20_000L)
            } else {
                NetClient.withTimeouts(10_000L, 20_000L)
            }
            NetClient.useCancellable(reqBuilder.build(), client) { resp ->
                    if (!resp.isSuccessful) {
                        return FetchBytesResult(code = resp.code)
                    }
                    if (sentRange) {
                        if (resp.code != 206) {
                            return FetchBytesResult(
                                code = resp.code,
                                error = "服务端忽略 Range 返回 HTTP ${resp.code}",
                                fatal = true
                            )
                        }
                        val cr = resp.header("Content-Range")
                        if (!isValidContentRange(cr, rangeStart, rangeEnd)) {
                            return FetchBytesResult(
                                code = resp.code,
                                error = if (cr.isNullOrBlank()) {
                                    "206 响应缺失 Content-Range"
                                } else {
                                    "服务端返回非法 Content-Range: $cr"
                                },
                                fatal = !cr.isNullOrBlank()
                            )
                        }
                    }
                    val body = resp.body ?: return FetchBytesResult(code = resp.code, error = "空响应体")
                    if (maxBytes > 0) {
                        val contentLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        if (contentLen > maxBytes) {
                            return FetchBytesResult(
                                code = resp.code,
                                error = "初始化段超过上限（${FormatUtil.humanSize(contentLen)} > ${FormatUtil.humanSize(maxBytes.toLong())}）",
                                fatal = true
                            )
                        }
                        val initCap = if (contentLen in 1L..maxBytes.toLong()) contentLen.toInt() else 65536
                        val baos = ByteArrayOutputStream(initCap)
                        val buf = ByteArray(32 * 1024)
                        var totalRead = 0
                        body.byteStream().use { ins ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = ins.read(buf)
                                if (n <= 0) break
                                if (totalRead + n > maxBytes) {
                                    return FetchBytesResult(
                                        code = resp.code,
                                        error = "初始化段超过上限（>${FormatUtil.humanSize(maxBytes.toLong())}）",
                                        fatal = true
                                    )
                                }
                                baos.write(buf, 0, n)
                                totalRead += n
                            }
                        }
                        FetchBytesResult(bytes = baos.toByteArray(), code = resp.code)
                } else {
                    FetchBytesResult(bytes = body.bytes(), code = resp.code)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            FetchBytesResult(error = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(90))
        } finally {
            if (tempPool != null) NetClient.evictPoolAsync(tempPool)
        }
    }

    private fun parseByteRange(spec: String, defaultOffset: Long): Pair<Long, Long> {
        val atIdx = spec.indexOf('@')
        return if (atIdx >= 0) {
            val len = spec.substring(0, atIdx).trim().toLongOrNull() ?: -1L
            val off = spec.substring(atIdx + 1).trim().toLongOrNull() ?: defaultOffset
            len to off
        } else {
            val len = spec.toLongOrNull() ?: -1L
            len to defaultOffset
        }
    }

    private fun parse(body: String, baseUrl: String): ParsedPlaylist {
        val lines = body.lines()
        val variants = ArrayList<Variant>()
        val segs = ArrayList<Seg>()
        var currentKey: KeyInfo? = null
        var initUri: String? = null
        var initKey: KeyInfo? = null
        var initByteRangeLen = -1L
        var initByteRangeOff = -1L
        val separateAudioGroups = HashSet<String>()
        var hasSeparateAudioTrack = false
        var mediaSeq = 0L
        var seqOffset = 0L
        var discontinuityGroup = 0
        var expectSeg = false
        var pendingByteRangeLen = -1L
        var pendingByteRangeOff = -1L
        val lastByteRangeEndByUri = HashMap<String, Long>()

        for (i in lines.indices) {
            val line = lines[i].trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
            } else if (line == "#EXT-X-DISCONTINUITY") {
                discontinuityGroup++
            } else if (line.startsWith("#EXT-X-MEDIA:")) {
                val mediaType = MEDIA_TYPE_RE.find(line)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
                if (mediaType == "AUDIO") {
                    val audioUri = KEY_URI_RE.find(line)?.groupValues?.get(1)
                    if (!audioUri.isNullOrBlank()) {
                        hasSeparateAudioTrack = true
                        val groupId = MEDIA_GROUP_ID_RE.find(line)?.groupValues?.get(1)
                        if (!groupId.isNullOrBlank()) {
                            separateAudioGroups.add(groupId)
                        }
                    }
                }
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val streamAttrs = line.substringAfter(':').trim()
                val bw = BANDWIDTH_RE.find(streamAttrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val height = RESOLUTION_RE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val audioGroupId = STREAM_AUDIO_GROUP_RE.find(line)?.groupValues?.get(1)
                var j = i + 1
                var variantUri: String? = null
                while (j < lines.size) {
                    val cand = lines[j].trim()
                    if (cand.isEmpty()) {
                        j++
                        continue
                    }
                    if (cand.startsWith("#")) {
                        if (cand.startsWith("#EXT-X-STREAM-INF:")) break
                        j++
                        continue
                    }
                    variantUri = cand
                    break
                }
                if (variantUri != null) {
                    variants.add(Variant(resolve(variantUri, baseUrl), bw, height, audioGroupId))
                }
            } else if (line.startsWith("#EXT-X-KEY:")) {
                val method = KEY_METHOD_RE.find(line)?.groupValues?.get(1)
                    ?.replace(WHITESPACE_RE, "")?.uppercase(Locale.ROOT) ?: "NONE"
                val keyFormat = KEY_FORMAT_RE.find(line)?.groupValues?.get(1)?.trim()
                val isIdentityFormat = keyFormat.isNullOrEmpty() || keyFormat.equals("identity", ignoreCase = true)
                if (!isIdentityFormat && currentKey?.method == "AES-128" && !currentKey.uri.isNullOrBlank()) {
                    continue
                }
                val uri = KEY_URI_RE.find(line)?.groupValues?.get(1)
                val iv = KEY_IV_RE.find(line)?.groupValues?.get(1)
                currentKey = if (method == "NONE") null else KeyInfo(method, uri?.let { resolve(it, baseUrl) }, iv)
            } else if (line.startsWith("#EXT-X-MAP:")) {
                val uri = KEY_URI_RE.find(line)?.groupValues?.get(1)
                if (uri != null) {
                    initUri = resolve(uri, baseUrl)
                    initKey = currentKey
                    val brSpec = MAP_BYTERANGE_RE.find(line)?.groupValues?.get(1)?.trim()
                    if (!brSpec.isNullOrEmpty()) {
                        val (len, off) = parseByteRange(brSpec, defaultOffset = 0L)
                        initByteRangeLen = len
                        initByteRangeOff = off
                    } else {
                        initByteRangeLen = -1L
                        initByteRangeOff = -1L
                    }
                }
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                val (len, off) = parseByteRange(line.substringAfter(':').trim(), defaultOffset = -1L)
                pendingByteRangeLen = len
                pendingByteRangeOff = off
            } else if (line.startsWith("#EXTINF:")) {
                expectSeg = true
            } else if (!line.startsWith("#") && expectSeg) {
                val resolvedUri = resolve(line, baseUrl)
                val hasRange = pendingByteRangeLen > 0L
                val effectiveOff = if (hasRange) {
                    val off = if (pendingByteRangeOff >= 0L) {
                        pendingByteRangeOff
                    } else {
                        lastByteRangeEndByUri[resolvedUri] ?: 0L
                    }
                    lastByteRangeEndByUri[resolvedUri] = off + pendingByteRangeLen
                    off
                } else {
                    -1L
                }
                segs.add(
                    Seg(
                        uri = resolvedUri,
                        seq = mediaSeq + seqOffset,
                        key = currentKey,
                        discontinuityGroup = discontinuityGroup,
                        byteRangeLength = if (hasRange) pendingByteRangeLen else -1L,
                        byteRangeOffset = effectiveOff,
                        initUri = initUri,
                        initByteRangeLength = initByteRangeLen,
                        initByteRangeOffset = initByteRangeOff,
                        initKey = initKey
                    )
                )
                seqOffset++
                expectSeg = false
                pendingByteRangeLen = -1L
                pendingByteRangeOff = -1L
            }
        }
        return ParsedPlaylist(
            baseUrl = baseUrl,
            variants = variants,
            segs = segs,
            initUri = initUri,
            initByteRangeLength = initByteRangeLen,
            initByteRangeOffset = initByteRangeOff,
            initKey = initKey,
            mediaSequence = mediaSeq,
            separateAudioGroups = separateAudioGroups,
            hasSeparateAudioTrack = hasSeparateAudioTrack
        )
    }

    /**
     * 部分 CDN 把 MPEG-TS 分片伪装成 `.png`/`.jpg`/`.gif` 并在头部塞入假图片字节。
     * 必须校验偏移 0 / 188 / 376 连续 0x47 同步字节（防止 GIF89a 首字节 'G' == 0x47 误判）；
     * 否则在前 64KB 内扫描连续 188 字节间隔的 0x47 同步头并剥离前置垃圾。
     */
    internal fun findFakeHeaderOffset(raw: ByteArray, length: Int = raw.size): Int {
        if (length < 188) return 0
        if (raw[0] == 0x47.toByte() &&
            (length < 189 || raw[188] == 0x47.toByte()) &&
            (length < 377 || raw[376] == 0x47.toByte())
        ) return 0
        val limit = minOf(length - 188, FAKE_HEADER_SCAN_LIMIT)
        for (i in 1 until limit) {
            if (raw[i] == 0x47.toByte() && raw[i + 188] == 0x47.toByte()) {
                if (i + 376 >= length || raw[i + 376] == 0x47.toByte()) {
                    return i
                }
            }
        }
        return 0
    }

    internal fun stripFakeHeaderIfTs(raw: ByteArray): ByteArray {
        val offset = findFakeHeaderOffset(raw, raw.size)
        return if (offset > 0) raw.copyOfRange(offset, raw.size) else raw
    }

    private fun isPngMagic(buf: ByteArray, len: Int): Boolean =
        len >= 4 && buf[0] == 0x89.toByte() && buf[1] == 0x50.toByte() &&
            buf[2] == 0x4E.toByte() && buf[3] == 0x47.toByte()

    private fun isGifMagic(buf: ByteArray, len: Int): Boolean =
        len >= 4 && buf[0] == 0x47.toByte() && buf[1] == 0x49.toByte() &&
            buf[2] == 0x46.toByte() && buf[3] == 0x38.toByte()

    private fun isJpegMagic(buf: ByteArray, len: Int): Boolean =
        len >= 3 && buf[0] == 0xFF.toByte() && buf[1] == 0xD8.toByte() && buf[2] == 0xFF.toByte()

    /** BMP: "BM" + 4 字节小端文件大小 + 4 字节保留位（必须全 0），收紧误判率至 < 1e-12 */
    private fun bmpHeaderSize(buf: ByteArray, len: Int, maxSize: Int = FAKE_HEADER_SCAN_LIMIT): Int {
        if (len < 14 || buf[0] != 0x42.toByte() || buf[1] != 0x4D.toByte() ||
            buf[6] != 0.toByte() || buf[7] != 0.toByte() ||
            buf[8] != 0.toByte() || buf[9] != 0.toByte()
        ) return -1
        val bmpSize = (buf[2].toInt() and 0xFF) or
            ((buf[3].toInt() and 0xFF) shl 8) or
            ((buf[4].toInt() and 0xFF) shl 16) or
            ((buf[5].toInt() and 0xFF) shl 24)
        return if (bmpSize in 14 until maxSize) bmpSize else -1
    }

    private fun startsWithImageMagic(buf: ByteArray, len: Int): Boolean =
        isPngMagic(buf, len) || isGifMagic(buf, len) || isJpegMagic(buf, len) || bmpHeaderSize(buf, len) > 0

    private fun findImageHeaderEndCandidates(
        raw: ByteArray,
        length: Int = raw.size,
        totalLength: Long = length.toLong()
    ): List<Int> {
        val candidates = ArrayList<Int>(4)
        val scanLimit = minOf(length, FAKE_HEADER_SCAN_LIMIT)

        // 1. PNG: 查找 IEND (49 45 4E 44) + 4 字节 CRC
        if (scanLimit >= 12 && isPngMagic(raw, scanLimit)) {
            for (i in 8..scanLimit - 8) {
                if (raw[i] == 0x49.toByte() && raw[i + 1] == 0x45.toByte() &&
                    raw[i + 2] == 0x4E.toByte() && raw[i + 3] == 0x44.toByte()
                ) {
                    val end = i + 8
                    if (end < length) candidates.add(end)
                    break
                }
            }
        }

        // 2. JPEG: 查找 EOI (FF D9)
        if (scanLimit >= 4 && isJpegMagic(raw, scanLimit)) {
            for (i in 3..scanLimit - 2) {
                if (raw[i] == 0xFF.toByte() && raw[i + 1] == 0xD9.toByte()) {
                    val end = i + 2
                    if (end < length) candidates.add(end)
                }
            }
        }

        // 3. BMP: 头部 2..5 字节为小端文件长度，且 6..9 保留字节必须全 0
        val bmpSize = bmpHeaderSize(raw, scanLimit, scanLimit)
        if (bmpSize in 14 until length) {
            candidates.add(bmpSize)
        }

        // 4. GIF: 查找尾部终止符 0x3B（结合 16 字节对齐校验）
        if (scanLimit >= 14 && isGifMagic(raw, scanLimit)) {
            for (i in 13 until scanLimit) {
                if (raw[i] == 0x3B.toByte()) {
                    val end = i + 1
                    if (end < length && (totalLength <= 0L || (totalLength - end) % 16L == 0L)) {
                        candidates.add(end)
                    }
                }
            }
        }

        return candidates.distinct()
    }

    private fun looksLikeDecryptedMedia(data: ByteArray): Boolean {
        if (data.isEmpty()) return false
        // MPEG-TS：开头 0x47 且长度 >= 189 时 [188] == 0x47，或前 16KB 内存在伪图片头 + 连续 TS 同步字节
        if (data[0] == 0x47.toByte() && (data.size < 189 || data[188] == 0x47.toByte())) {
            return true
        }
        val scanLen = minOf(data.size, 16 * 1024)
        if (scanLen >= 188 && findFakeHeaderOffset(data, scanLen) > 0) {
            return true
        }
        // fMP4：偏移 4..7 为常见 ISO-BMFF box 类型（ftyp/styp/moof/mdat/free/sidx）
        if (data.size >= 8) {
            val b4 = data[4].toInt() and 0xFF
            val b5 = data[5].toInt() and 0xFF
            val b6 = data[6].toInt() and 0xFF
            val b7 = data[7].toInt() and 0xFF
            val box = (b4 shl 24) or (b5 shl 16) or (b6 shl 8) or b7
            if (box == 0x66747970 || // ftyp
                box == 0x73747970 || // styp
                box == 0x6D6F6F66 || // moof
                box == 0x6D646174 || // mdat
                box == 0x66726565 || // free
                box == 0x73696478    // sidx
            ) {
                return true
            }
        }
        return false
    }

    /**
     * 仅凭前 64KB 有界前缀探测外层伪图片头结束偏移，配合 [CipherInputStream] 流式解密，避免整片读入内存 OOM。
     */
    private fun detectOuterImageHeaderOffset(
        prefix: ByteArray,
        prefixLen: Int,
        contentLen: Long,
        eofReached: Boolean,
        spec: SecretKeySpec,
        iv: ByteArray
    ): Int {
        fun tryProbe(offset: Int): Boolean {
            val avail = prefixLen - offset
            if (avail < 16) return false
            if (contentLen > 0L && (contentLen - offset) % 16L != 0L) return false
            val plain = runCatching {
                if (eofReached) {
                    if (avail % 16 != 0) return@runCatching null
                    val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    c.init(Cipher.DECRYPT_MODE, spec, IvParameterSpec(iv))
                    c.doFinal(prefix, offset, avail)
                } else {
                    val sampleLen = (minOf(avail, 4096) / 16) * 16
                    if (sampleLen < 16) return@runCatching null
                    val c = Cipher.getInstance("AES/CBC/NoPadding")
                    c.init(Cipher.DECRYPT_MODE, spec, IvParameterSpec(iv))
                    c.doFinal(prefix, offset, sampleLen)
                }
            }.getOrNull()
            return plain != null && looksLikeDecryptedMedia(plain)
        }

        if (tryProbe(0)) return 0
        val totalLen = if (contentLen > 0L) contentLen else if (eofReached) prefixLen.toLong() else -1L
        val candidates = findImageHeaderEndCandidates(prefix, prefixLen, totalLen)
        for (off in candidates) {
            if (tryProbe(off)) return off
        }
        return 0
    }

    /**
     * 公开外层假图片头剥离助手（供 [PagePuller] 等在 AES-128 解密前剥离外层伪装图片头）。
     */
    internal fun stripOuterImageHeaderIfEncrypted(raw: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        if (raw.size < 64 || key.isEmpty() || iv.size != 16) return raw
        if (!startsWithImageMagic(raw, minOf(raw.size, 64))) return raw
        val offset = detectOuterImageHeaderOffset(
            prefix = raw,
            prefixLen = minOf(raw.size, FAKE_HEADER_SCAN_LIMIT),
            contentLen = raw.size.toLong(),
            eofReached = raw.size <= FAKE_HEADER_SCAN_LIMIT,
            spec = SecretKeySpec(key, "AES"),
            iv = iv
        )
        return if (offset in 1 until raw.size) raw.copyOfRange(offset, raw.size) else raw
    }

    internal fun extractJsonM3u8(raw: String): String? {
        val unescaped = raw.replace("\\/", "/")
        return JSON_M3U8_RE.find(unescaped)?.value
    }

    private fun encodeUnsafeUriChars(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return s
        val schemeEnd = when {
            s.startsWith("http://", ignoreCase = true) -> 7
            s.startsWith("https://", ignoreCase = true) -> 8
            s.startsWith("//") -> 2
            else -> 0
        }
        val authorityEnd = if (schemeEnd > 0) {
            var idx = schemeEnd
            while (idx < s.length && s[idx] != '/' && s[idx] != '?' && s[idx] != '#') idx++
            idx
        } else {
            0
        }
        val sb = StringBuilder(s.length + 16)
        for (i in s.indices) {
            val c = s[i]
            when {
                c == ' ' -> sb.append("%20")
                c == '|' -> sb.append("%7C")
                c == '[' && i >= authorityEnd -> sb.append("%5B")
                c == ']' && i >= authorityEnd -> sb.append("%5D")
                c == '^' -> sb.append("%5E")
                c == '{' -> sb.append("%7B")
                c == '}' -> sb.append("%7D")
                c == '\\' -> sb.append("%5C")
                c == '`' -> sb.append("%60")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun resolve(rel: String, base: String): String {
        val safeRel = encodeUnsafeUriChars(rel)
        if (safeRel.isEmpty()) return base
        val safeBase = encodeUnsafeUriChars(base)
        if (safeRel.startsWith("?")) {
            val baseNoQueryOrFrag = safeBase.substringBefore('#').substringBefore('?')
            return "$baseNoQueryOrFrag$safeRel"
        }
        return runCatching { URI(safeBase).resolve(safeRel).toString() }.getOrDefault(safeRel)
    }

    internal fun cleanM3u(raw: String): String {
        val trimmed = raw.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.startsWith("#EXTM3U")) return trimmed
        // 部分 CDN 连播放列表 index.png 开头也塞了假 PNG 头（\x89PNG...IHDR...#EXTM3U），前 4KB 内定位剥离
        val idx = raw.indexOf("#EXTM3U")
        return if (idx in 1..4096) raw.substring(idx) else trimmed
    }

    private fun hexToIv(s: String): ByteArray {
        val h = s.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
        return ByteArray(16) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun seqToIv(seq: Long): ByteArray = ByteArray(16).apply {
        this[8] = (seq ushr 56).toByte()
        this[9] = (seq ushr 48).toByte()
        this[10] = (seq ushr 40).toByte()
        this[11] = (seq ushr 32).toByte()
        this[12] = (seq ushr 24).toByte()
        this[13] = (seq ushr 16).toByte()
        this[14] = (seq ushr 8).toByte()
        this[15] = seq.toByte()
    }

    /**
     * 多 EXT-X-MAP / TS+fMP4 混排合流：
     * 按各自 [InitGroup] 独立使用 [SegmentedMediaDataSource] + [Mp4Mux.remuxToMp4] 封装为标准 `.mp4`，
     * 再按段以独立 [MediaExtractor] 顺次解封装并归一 PTS 合流入单个 [MediaMuxer]，避免把多个 `ftyp+moov`
     * 硬拼喂给单个 `MediaExtractor` 导致后半段丢失或解码器报错。
     */
    private fun remuxMultiInitGroups(
        groups: List<InitGroup>,
        initMapCache: Map<InitMapSpec, ByteArray>,
        cacheDir: File,
        outMp4: File,
        isCancelled: () -> Boolean
    ): Mp4Mux.Result {
        if (groups.isEmpty()) return Mp4Mux.Result(false, "空分组")
        val partMp4s = ArrayList<File>(groups.size)
        try {
            for (gIdx in groups.indices) {
                if (isCancelled()) throw CancellationException("已取消")
                val group = groups[gIdx]
                val initBytes = group.spec?.let { initMapCache[it] }
                val partFile = File(cacheDir, "part_init_$gIdx.mp4")
                runCatching { partFile.delete() }
                partMp4s.add(partFile)
                val ds = SegmentedMediaDataSource(initBytes, group.files)
                val res = try {
                    Mp4Mux.remuxToMp4(ds, partFile, isCancelled)
                } finally {
                    runCatching { ds.close() }
                }
                if (!res.ok || !partFile.isFile || partFile.length() <= 0L) {
                    return Mp4Mux.Result(false, "分段 #$gIdx 重封装失败: ${res.message}")
                }
            }
            if (partMp4s.size == 1) {
                runCatching { outMp4.delete() }
                val single = partMp4s[0]
                if (!single.renameTo(outMp4)) {
                    single.copyTo(outMp4, overwrite = true)
                }
                return Mp4Mux.Result(outMp4.isFile && outMp4.length() > 0L)
            }
            return concatMp4Files(partMp4s, outMp4, isCancelled)
        } catch (e: CancellationException) {
            runCatching { outMp4.delete() }
            throw e
        } catch (t: Throwable) {
            runCatching { outMp4.delete() }
            return Mp4Mux.Result(false, "${t.javaClass.simpleName}: ${t.message ?: ""}")
        } finally {
            for (f in partMp4s) {
                runCatching { f.delete() }
            }
        }
    }

    /** 按段独立 [MediaExtractor] 顺序拼接多个标准 `.mp4`，并跨段平移 PTS 保持单调连续 */
    private fun concatMp4Files(
        parts: List<File>,
        outMp4: File,
        isCancelled: () -> Boolean
    ): Mp4Mux.Result {
        var muxer: MediaMuxer? = null
        var started = false
        try {
            runCatching { outMp4.delete() }
            fun MediaFormat.intOrDefault(key: String, defaultValue: Int = -1): Int =
                if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(defaultValue) else defaultValue

            var videoFmt: MediaFormat? = null
            var audioFmt: MediaFormat? = null
            for (partIdx in parts.indices) {
                if (isCancelled()) throw CancellationException("已取消")
                val part = parts[partIdx]
                val scanEx = MediaExtractor()
                try {
                    scanEx.setDataSource(part.absolutePath)
                    var partVideoFmt: MediaFormat? = null
                    var partAudioFmt: MediaFormat? = null
                    for (i in 0 until scanEx.trackCount) {
                        val fmt = scanEx.getTrackFormat(i)
                        val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                        if (partVideoFmt == null && mime.startsWith("video/")) {
                            partVideoFmt = fmt
                        } else if (partAudioFmt == null && mime.startsWith("audio/")) {
                            partAudioFmt = fmt
                        }
                    }
                    if (partVideoFmt != null) {
                        val ref = videoFmt
                        if (ref == null) {
                            videoFmt = partVideoFmt
                        } else {
                            val sameMime = ref.getString(MediaFormat.KEY_MIME) == partVideoFmt.getString(MediaFormat.KEY_MIME)
                            val sameWidth = ref.intOrDefault(MediaFormat.KEY_WIDTH) == partVideoFmt.intOrDefault(MediaFormat.KEY_WIDTH)
                            val sameHeight = ref.intOrDefault(MediaFormat.KEY_HEIGHT) == partVideoFmt.intOrDefault(MediaFormat.KEY_HEIGHT)
                            if (!sameMime || !sameWidth || !sameHeight) {
                                return Mp4Mux.Result(false, "分段 #$partIdx 视频轨参数不一致，无法无损直拼")
                            }
                        }
                    }
                    if (partAudioFmt != null) {
                        val ref = audioFmt
                        if (ref == null) {
                            audioFmt = partAudioFmt
                        } else {
                            val sameMime = ref.getString(MediaFormat.KEY_MIME) == partAudioFmt.getString(MediaFormat.KEY_MIME)
                            val sameRate = ref.intOrDefault(MediaFormat.KEY_SAMPLE_RATE) == partAudioFmt.intOrDefault(MediaFormat.KEY_SAMPLE_RATE)
                            if (!sameMime || !sameRate) {
                                return Mp4Mux.Result(false, "分段 #$partIdx 音频轨参数不一致，无法无损直拼")
                            }
                        }
                    }
                } finally {
                    runCatching { scanEx.release() }
                }
            }
            if (videoFmt == null && audioFmt == null) {
                return Mp4Mux.Result(false, "分段 mp4 未发现音视频轨")
            }
            muxer = MediaMuxer(outMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideoTrack = videoFmt?.let { muxer.addTrack(it) } ?: -1
            val outAudioTrack = audioFmt?.let { muxer.addTrack(it) } ?: -1
            videoFmt?.let { Mp4Mux.applyOrientationHint(muxer, it) }
            muxer.start()
            started = true

            val growBuf = Mp4Mux.GrowableDirectBuf()
            val info = MediaCodec.BufferInfo()
            val normalizer = Mp4Mux.PtsNormalizer(
                trackCount = 2,
                isVideoTrack = booleanArrayOf(true, false),
                initialBasePtsUs = 0L
            )
            var partBaseOffsetUs = 0L
            var lastVideoOutUs = -1L
            var lastAudioOutUs = -1L
            var totalSamples = 0L

            for (part in parts) {
                if (isCancelled()) throw CancellationException("已取消")
                // 预扫本段前若干包，求所有选中轨的统一最小 PTS 作为段基准，保留段内音画相对偏移与 B 帧顺序
                var segBasePts = Long.MAX_VALUE
                val preScanEx = MediaExtractor()
                try {
                    preScanEx.setDataSource(part.absolutePath)
                    var preVideo = -1
                    var preAudio = -1
                    for (i in 0 until preScanEx.trackCount) {
                        val mime = preScanEx.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                        if (preVideo < 0 && outVideoTrack >= 0 && mime.startsWith("video/")) {
                            preVideo = i
                            preScanEx.selectTrack(i)
                        } else if (preAudio < 0 && outAudioTrack >= 0 && mime.startsWith("audio/")) {
                            preAudio = i
                            preScanEx.selectTrack(i)
                        }
                    }
                    var scanned = 0
                    var seenVideo = preVideo < 0
                    var seenAudio = preAudio < 0
                    while (scanned < 60 || ((!seenVideo || !seenAudio) && scanned < 240)) {
                        if (isCancelled()) throw CancellationException("已取消")
                        val t = preScanEx.sampleTrackIndex
                        if (t < 0) break
                        val pts = preScanEx.sampleTime
                        if (t == preVideo) seenVideo = true
                        if (t == preAudio) seenAudio = true
                        if (pts >= 0L && pts < segBasePts) {
                            segBasePts = pts
                        }
                        scanned++
                        if (!preScanEx.advance()) break
                    }
                } finally {
                    runCatching { preScanEx.release() }
                }
                if (segBasePts == Long.MAX_VALUE) segBasePts = 0L

                val ex = MediaExtractor()
                try {
                    ex.setDataSource(part.absolutePath)
                    var srcVideo = -1
                    var srcAudio = -1
                    for (i in 0 until ex.trackCount) {
                        val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                        if (srcVideo < 0 && outVideoTrack >= 0 && mime.startsWith("video/")) {
                            srcVideo = i
                            ex.selectTrack(i)
                        } else if (srcAudio < 0 && outAudioTrack >= 0 && mime.startsWith("audio/")) {
                            srcAudio = i
                            ex.selectTrack(i)
                        }
                    }
                    while (true) {
                        if (isCancelled()) throw CancellationException("已取消")
                        val srcTrack = ex.sampleTrackIndex
                        if (srcTrack < 0) break
                        val n = growBuf.readSample(ex)
                        if (n < 0) break
                        val rawPts = ex.sampleTime.coerceAtLeast(0L)
                        val flags = ex.sampleFlags
                        val dstTrack = when (srcTrack) {
                            srcVideo -> outVideoTrack
                            srcAudio -> outAudioTrack
                            else -> -1
                        }
                        if (dstTrack >= 0) {
                            val normTrack = if (dstTrack == outVideoTrack) 0 else 1
                            val relPts = (rawPts - segBasePts).coerceAtLeast(0L)
                            val outPts = normalizer.normalize(normTrack, partBaseOffsetUs + relPts)
                            if (normTrack == 0) {
                                if (outPts > lastVideoOutUs) lastVideoOutUs = outPts
                            } else {
                                lastAudioOutUs = outPts
                            }
                            info.offset = 0
                            info.size = n
                            info.presentationTimeUs = outPts
                            info.flags = if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            growBuf.buf.limit(n)
                            growBuf.buf.position(0)
                            muxer!!.writeSampleData(dstTrack, growBuf.buf, info)
                            totalSamples++
                        }
                        if (!ex.advance()) break
                    }
                } finally {
                    runCatching { ex.release() }
                }
                val nextVideo = if (lastVideoOutUs >= 0L) lastVideoOutUs + 33_333L else partBaseOffsetUs
                val nextAudio = if (lastAudioOutUs >= 0L) lastAudioOutUs + 23_220L else partBaseOffsetUs
                partBaseOffsetUs = maxOf(nextVideo, nextAudio)
            }

            if (totalSamples == 0L) {
                return Mp4Mux.Result(false, "多段合流无有效帧")
            }
            muxer!!.stop()
            started = false
            return Mp4Mux.Result(outMp4.isFile && outMp4.length() > 0L)
        } catch (e: CancellationException) {
            runCatching { outMp4.delete() }
            throw e
        } catch (t: Throwable) {
            runCatching { outMp4.delete() }
            return Mp4Mux.Result(false, "${t.javaClass.simpleName}: ${t.message ?: ""}")
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }
}
