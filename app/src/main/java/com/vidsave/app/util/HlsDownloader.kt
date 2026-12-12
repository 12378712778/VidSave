package com.vidsave.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 纯 Kotlin 原生 HLS 下载器（基于 [NetClient] / OkHttp Conscrypt TLS + HTTP/2）。
 *
 * 弱网 / 抖动 VPN 必下成功设计：
 * - 双重断点续传：
 *   1. 分片级原子缓存（`000046.seg`），断网/暂停/重下同一链接均不重下已完成分片；
 *   2. 分片内 HTTP `Range: bytes=<offset>-` 接力续传，10MB 大分片下到 8MB 断流不丢弃，直接续下最后 2MB；
 * - 10 次阶梯长退避重试（覆盖 ~70 秒弱网恢复期）+ 每次断流自动踢掉连接池僵尸连接 + 本轮有新字节进账即重置重试次数；
 * - 按分片体积自适应并发（>2MB 大分片自动 4 路防挤爆 VPN，小分片 8 路跑满）+ 字节级实时速度显示。
 */
object HlsDownloader {

    private const val LARGE_SEG_THRESHOLD_BYTES = 2L * 1024 * 1024
    private const val MIN_ADAPTIVE_CONCURRENCY = 3
    private const val LARGE_SEG_CONCURRENCY = 6
    private const val LARGE_SEG_MAX_CONCURRENCY = 10
    private const val SMALL_SEG_CONCURRENCY = 10
    private const val MAX_ADAPTIVE_CONCURRENCY = 16
    private const val MAX_JSON_DEPTH = 2
    private const val FAKE_HEADER_SCAN_LIMIT = 64 * 1024
    private const val MAX_INIT_MAP_BYTES = 8 * 1024 * 1024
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

    private val BANDWIDTH_RE = Regex("""BANDWIDTH=(\d+)""")
    private val RESOLUTION_RE = Regex("""RESOLUTION=\d+x(\d+)""")
    private val KEY_METHOD_RE = Regex("""METHOD=([^,]+)""")
    private val KEY_URI_RE = Regex("""URI="([^"]+)"""")
    private val KEY_IV_RE = Regex("""IV=0[xX]([0-9a-fA-F]+)""")
    private val MAP_BYTERANGE_RE = Regex("""BYTERANGE="([^"]+)"""")
    private val MEDIA_TYPE_RE = Regex("""TYPE=([^,\s]+)""")
    private val MEDIA_GROUP_ID_RE = Regex("""GROUP-ID="([^"]+)"""")
    private val STREAM_AUDIO_GROUP_RE = Regex("""AUDIO="([^"]+)"""")
    private val WHITESPACE_RE = Regex("""\s+""")
    private val JSON_M3U8_RE = Regex("""https?://[^"'\s<>\\]+?(?:\.m3u8|/hls/)[^"'\s<>\\]*""", RegexOption.IGNORE_CASE)

    /** 进程内按缓存目录绝对路径互斥，防止并发任务同时读写/删除同一缓存目录 */
    private val cacheDirLocks = ConcurrentHashMap<String, Mutex>()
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
    private data class Seg(
        val uri: String,
        val seq: Int,
        val key: KeyInfo?,
        val discontinuityGroup: Int = 0,
        val byteRangeLength: Long = -1L,
        val byteRangeOffset: Long = -1L
    )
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
        val separateAudioGroups: Set<String> = emptySet(),
        val hasSeparateAudioTrack: Boolean = false
    )

    private data class FetchTextResult(
        val finalUrl: String? = null,
        val body: String? = null,
        val code: Int = -1,
        val error: String? = null
    ) {
        fun briefError(): String = when {
            code > 0 -> "HTTP $code"
            !error.isNullOrBlank() -> error
            else -> "未知网络错误"
        }
    }

    private data class FetchBytesResult(
        val bytes: ByteArray? = null,
        val code: Int = -1,
        val error: String? = null,
        val fatal: Boolean = false
    ) {
        fun briefError(): String = when {
            code > 0 -> "HTTP $code"
            !error.isNullOrBlank() -> error
            else -> "未知网络错误"
        }
    }

    private data class StreamSegResult(
        val ok: Boolean,
        val bytesWritten: Long = 0L,
        val bytesDelta: Long = 0L,
        val strippedDiff: Int = 0,
        val code: Int = -1,
        val error: String? = null,
        val fatal: Boolean = false
    ) {
        fun briefError(): String = when {
            code > 0 -> "HTTP $code"
            !error.isNullOrBlank() -> error
            else -> "未知网络错误"
        }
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

    /** 是否已保留有效断点分片（调用方据此决定不回落 yt-dlp 从 0 重下） */
    fun hasSavedProgress(outDir: File, baseName: String, sourceKey: String? = null): Boolean {
        if (hasNonEmptySegments(cacheDirFor(outDir, baseName, sourceKey))) return true
        if (sourceKey.isNullOrBlank()) {
            val mapped = lastEffectiveKeyByBase[baseMapKey(outDir, baseName)]
            if (!mapped.isNullOrBlank() && hasNonEmptySegments(cacheDirFor(outDir, baseName, mapped))) {
                return true
            }
        }
        return false
    }

    /** 用户明确取消任务时彻底清除断点目录 */
    fun clearCache(outDir: File, baseName: String, sourceKey: String? = null) {
        runCatching { cacheDirFor(outDir, baseName, sourceKey).deleteRecursively() }
        if (sourceKey.isNullOrBlank()) {
            val mapped = lastEffectiveKeyByBase.remove(baseMapKey(outDir, baseName))
            if (!mapped.isNullOrBlank()) {
                runCatching { cacheDirFor(outDir, baseName, mapped).deleteRecursively() }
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
        sourceKey: String? = null
    ): File? = withContext(Dispatchers.IO) {
        val (firstUrl, cleanFirst) = fetchPlaylistText(playlistUrl, referer, cookie, onLog, 0)
            ?: return@withContext null

        var parsed = parse(cleanFirst, firstUrl)
        if (parsed.variants.isNotEmpty()) {
            val chosen = pickVariant(parsed.variants, qualityPref)
            val usesSeparateAudio = parsed.hasSeparateAudioTrack &&
                (chosen.audioGroupId == null || chosen.audioGroupId in parsed.separateAudioGroups)
            if (usesSeparateAudio) {
                onLog("检测到音画分离 HLS（#EXT-X-MEDIA:TYPE=AUDIO 含独立音轨），交由 yt-dlp 混流…")
                return@withContext null
            }
            val resHint = if (chosen.height > 0) "${chosen.height}p / " else ""
            val prefLabel = when (qualityPref) {
                Prefs.QUALITY_720 -> "720p 偏好"
                Prefs.QUALITY_480 -> "480p 偏好"
                else -> "最高画质"
            }
            onLog("直连 HLS 按${prefLabel}选流（${resHint}BANDWIDTH=${chosen.bandwidth}）")
            val (subUrl, cleanSub) = fetchPlaylistText(chosen.uri, referer, cookie, onLog, 0)
                ?: return@withContext null
            parsed = parse(cleanSub, subUrl)
        }

        val segs = parsed.segs
        if (segs.isEmpty()) {
            onLog("直连 HLS 播放列表里没有分片，准备切换备用通道…")
            return@withContext null
        }

        val discGroups = segs.map { it.discontinuityGroup }.distinct().size
        if (discGroups > 1) {
            onLog("检测到 ${discGroups - 1} 处 #EXT-X-DISCONTINUITY 不连续分段（共 $discGroups 段）")
        }

        // 预先拉取所有去重后的 AES-128 密钥（支持多密钥与 METHOD=NONE 混排）
        val keyCache = ConcurrentHashMap<String, SecretKeySpec>()
        val distinctKeys = segs.mapNotNull { it.key }
            .filter { it.method != "NONE" }
            .distinctBy { it.method to it.uri }

        for (k in distinctKeys) {
            if (k.method != "AES-128" || k.uri.isNullOrBlank()) {
                onLog("直连 HLS 暂不支持加密方式 ${k.method}，切换备用通道…")
                return@withContext null
            }
            if (keyCache.containsKey(k.uri)) continue
            val keyRes = fetchBytesRetry(k.uri, referer, cookie)
            val keyBytes = keyRes.bytes
            if (keyBytes == null || keyBytes.size != 16) {
                onLog("直连 HLS 拉取密钥失败（${keyRes.briefError()}），切换备用通道…")
                return@withContext null
            }
            keyCache[k.uri] = SecretKeySpec(keyBytes, "AES")
        }

        val initBytes = parsed.initUri?.let { u ->
            val initRangeStart = if (parsed.initByteRangeLength > 0L) {
                parsed.initByteRangeOffset.coerceAtLeast(0L)
            } else {
                -1L
            }
            val initRangeEnd = if (parsed.initByteRangeLength > 0L) {
                initRangeStart + parsed.initByteRangeLength - 1L
            } else {
                null
            }
            if (parsed.initByteRangeLength > MAX_INIT_MAP_BYTES) {
                onLog("直连 HLS 初始化段超过 8MB 上限（${humanSize(parsed.initByteRangeLength)}），切换备用通道…")
                return@withContext null
            }
            val initRes = fetchBytesRetry(
                url = u,
                referer = referer,
                cookie = cookie,
                rangeStart = initRangeStart,
                rangeEnd = initRangeEnd,
                maxBytes = MAX_INIT_MAP_BYTES
            )
            if (initRes.bytes == null) {
                onLog("直连 HLS 拉取初始化段失败（${initRes.briefError()}），切换备用通道…")
                return@withContext null
            }
            initRes.bytes
        }

        val total = segs.size
        val effectiveKey = sourceKey?.takeIf { it.isNotBlank() } ?: normalizeCacheKey(playlistUrl, baseName)
        val cacheDir = cacheDirFor(outDir, baseName, effectiveKey)
        if (cacheDirLocks.size > 64) {
            val it = cacheDirLocks.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key != cacheDir.absolutePath && !entry.value.isLocked) {
                    it.remove()
                }
            }
        }
        val cacheLock = cacheDirLocks.computeIfAbsent(cacheDir.absolutePath) { Mutex() }

        cacheLock.withLock {
            lastEffectiveKeyByBase[baseMapKey(outDir, baseName)] = effectiveKey
            val metaFile = File(cacheDir, "manifest.meta")
            val expectedMeta = buildString {
                append("count=").append(total).append('\n')
                append("first=").append(segs.first().uri.substringBefore('?')).append('\n')
                append("last=").append(segs.last().uri.substringBefore('?'))
            }
            if (cacheDir.isDirectory && runCatching { metaFile.readText(Charsets.UTF_8).trim() }.getOrNull() != expectedMeta) {
                runCatching { cacheDir.deleteRecursively() }
            }
            outDir.mkdirs()
            cacheDir.mkdirs()
            runCatching { metaFile.writeText(expectedMeta, Charsets.UTF_8) }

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

            // 动态自适应并发（3~12 路实时升降）：顺畅时自动拉满带宽，遇到限流/断流自动降档保稳
            val avgKnownSegSize = if (reusedCount > 0) reusedBytes / reusedCount else -1L
            val isLargeSeg = avgKnownSegSize >= LARGE_SEG_THRESHOLD_BYTES
            val initialConcurrency = when {
                isLargeSeg -> LARGE_SEG_CONCURRENCY
                avgKnownSegSize in 1L until LARGE_SEG_THRESHOLD_BYTES -> SMALL_SEG_CONCURRENCY
                else -> 6
            }
            val maxConcurrencyCap = if (isLargeSeg) LARGE_SEG_MAX_CONCURRENCY else MAX_ADAPTIVE_CONCURRENCY
            val dynamicLimit = AtomicInteger(initialConcurrency)
            val activeWorkers = AtomicInteger(0)
            val consecutiveOk = AtomicInteger(0)
            val lastAdjustMs = AtomicLong(System.currentTimeMillis())

            if (reusedCount > 0) {
                onLog(
                    "检测到断点，已复用 $reusedCount/$total 个分片（${humanSize(reusedBytes)}），" +
                        "动态并发（起 ${initialConcurrency} 路，最高 ${maxConcurrencyCap} 路）续传剩余 ${pendingIndices.size} 个…"
                )
                onProgress(reusedCount * 100f / total, -1L, "[download] HLS $reusedCount/$total · ${humanSize(reusedBytes)}")
            } else {
                onLog("直连 HLS 命中（$total 个分片），动态并发（起 ${initialConcurrency} 路，最高 ${maxConcurrencyCap} 路）下载…")
            }

            val doneCount = AtomicInteger(reusedCount)
            val totalDownloadedBytes = AtomicLong(reusedBytes)
            val sessionBytes = AtomicLong(0L)
            val startedMs = System.currentTimeMillis()
            val lastProgressMs = AtomicLong(0L)
            val strippedLogged = AtomicBoolean(false)
            val firstFailReason = AtomicReference<String?>(null)
            val aborted = AtomicBoolean(false)

            fun emitProgress(force: Boolean = false) {
                val now = System.currentTimeMillis()
                val prev = lastProgressMs.get()
                if (force || (now - prev >= 300L && lastProgressMs.compareAndSet(prev, now))) {
                    val done = doneCount.get()
                    val bytesNow = totalDownloadedBytes.get()
                    val sessNow = sessionBytes.get()
                    val elapsedSec = maxOf(0.2, (now - startedMs) / 1000.0)
                    val speed = humanSize((sessNow / elapsedSec).toLong()) + "/s"
                    val pct = done * 100f / total
                    val curConc = dynamicLimit.get()
                    onProgress(pct, -1L, "[download] HLS $done/$total · ${humanSize(bytesNow)} · $speed · ${curConc}路")
                }
            }

            fun onSegSuccess(segBytes: Long) {
                val curCap = if (segBytes >= LARGE_SEG_THRESHOLD_BYTES) LARGE_SEG_MAX_CONCURRENCY else maxConcurrencyCap
                if (consecutiveOk.incrementAndGet() >= 4) {
                    val now = System.currentTimeMillis()
                    val prevAdj = lastAdjustMs.get()
                    if (now - prevAdj >= 2_500L && lastAdjustMs.compareAndSet(prevAdj, now)) {
                        consecutiveOk.set(0)
                        val cur = dynamicLimit.get()
                        if (cur < curCap) {
                            dynamicLimit.compareAndSet(cur, minOf(curCap, cur + 2))
                        }
                    }
                }
            }

            fun onSegThrottle() {
                consecutiveOk.set(0)
                val now = System.currentTimeMillis()
                val prevAdj = lastAdjustMs.get()
                if (now - prevAdj >= 1_200L && lastAdjustMs.compareAndSet(prevAdj, now)) {
                    val cur = dynamicLimit.get()
                    if (cur > MIN_ADAPTIVE_CONCURRENCY) {
                        dynamicLimit.compareAndSet(cur, maxOf(MIN_ADAPTIVE_CONCURRENCY, cur - 2))
                    }
                }
            }

            if (pendingIndices.isNotEmpty()) {
                val cursor = AtomicInteger(0)
                val workerCount = minOf(maxConcurrencyCap, pendingIndices.size)
                try {
                    coroutineScope {
                        val scopeJob = coroutineContext[kotlinx.coroutines.Job]
                        (0 until workerCount).map {
                            async {
                                while (!aborted.get()) {
                                    currentCoroutineContext().ensureActive()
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
                                        val res = downloadSegToFileRetry(
                                            seg = seg,
                                            target = target,
                                            referer = referer,
                                            cookie = cookie,
                                            keyCache = keyCache,
                                            stripFakeTs = (initBytes == null),
                                            onChunkBytes = { delta ->
                                                totalDownloadedBytes.addAndGet(delta)
                                                sessionBytes.addAndGet(delta)
                                                emitProgress(false)
                                            },
                                            onThrottle = { onSegThrottle() }
                                        )
                                        if (!res.ok) {
                                            firstFailReason.compareAndSet(null, "分片#${seg.seq} ${res.briefError()}")
                                            aborted.set(true)
                                            scopeJob?.cancelChildren()
                                            return@async false
                                        }
                                        onSegSuccess(res.bytesWritten)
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
                    }
                } catch (e: CancellationException) {
                    if (!aborted.get()) {
                        // 外部主动暂停/取消：保留已完成的 .seg 和 .seg.tmp 分片，不删缓存目录
                        throw e
                    }
                }
            }

            val savedNow = doneCount.get()
            if (aborted.get() || savedNow < total) {
                val why = firstFailReason.get()?.let { "（$it）" } ?: ""
                val hasAnyData = hasSavedProgress(outDir, baseName, effectiveKey)
                if (savedNow == 0 && !hasAnyData) {
                    runCatching { cacheDir.deleteRecursively() }
                    lastEffectiveKeyByBase.remove(baseMapKey(outDir, baseName))
                    onLog("直连 HLS 分片拉取中断$why，切换备用通道…")
                } else {
                    onLog(
                        "直连 HLS 中断$why，已保留 $savedNow/$total 个分片（${humanSize(totalDownloadedBytes.get())}），" +
                            "网络恢复后点重试将从断点续传"
                    )
                }
                return@withLock null
            }

            // 全部 100% 分片就绪：优先零中间文件直封 mp4（彻底省掉 GB 级临时 .ts 磁盘读写）
            val mp4File = File(outDir, "$baseName.mp4")
            val segFiles = (0 until total).map { segFile(it) }
            val directMuxRes = runCatching {
                val ds = SegmentedMediaDataSource(initBytes, segFiles)
                try {
                    Mp4Mux.remuxToMp4(ds, mp4File)
                } finally {
                    runCatching { ds.close() }
                }
            }.getOrElse { t ->
                Mp4Mux.Result(false, "${t.javaClass.simpleName}: ${t.message ?: ""}")
            }

            if (directMuxRes.ok && mp4File.isFile && mp4File.length() > 0L) {
                runCatching { cacheDir.deleteRecursively() }
                lastEffectiveKeyByBase.remove(baseMapKey(outDir, baseName))
                onLog("直连 HLS 下完并零中转直封 mp4（${humanSize(mp4File.length())}）")
                return@withLock mp4File
            }
            onLog("直连 HLS 零中转直封 mp4 失败（${directMuxRes.message.ifBlank { "输出为空" }.take(120)}），改走 .ts 合并兜底…")
            runCatching { mp4File.delete() }

            // 兜底：若系统 MediaExtractor 不认虚拟流（或 JVM 单测环境），走 FileChannel 零拷贝拼 .ts
            val tsFile = File(outDir, "$baseName.hls_tmp.ts")
            runCatching { tsFile.delete() }

            try {
                // 使用 FileChannel.transferTo 零拷贝合并分片，绕过 JVM 堆拷贝，大视频合片提速数倍
                FileOutputStream(tsFile).use { fos ->
                    if (initBytes != null && initBytes.isNotEmpty()) {
                        fos.write(initBytes)
                    }
                    val outCh = fos.channel
                    for (i in 0 until total) {
                        currentCoroutineContext().ensureActive()
                        val f = segFile(i)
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
            } catch (t: Throwable) {
                runCatching { tsFile.delete() }
                if (t is CancellationException) throw t
                onLog("直连 HLS 合并分片异常（已保留断点分片）：${t.message ?: t.javaClass.simpleName}")
                return@withLock null
            }

            if (!tsFile.isFile || tsFile.length() == 0L) {
                runCatching { tsFile.delete() }
                return@withLock null
            }

            // 合片完成，清理断点分片目录
            runCatching { cacheDir.deleteRecursively() }
            lastEffectiveKeyByBase.remove(baseMapKey(outDir, baseName))

            val remux = Mp4Mux.remuxToMp4(tsFile, mp4File)
            if (remux.ok && mp4File.isFile && mp4File.length() > 0L) {
                runCatching { tsFile.delete() }
                onLog("直连 HLS 下完并封装成 mp4（${humanSize(mp4File.length())}）")
                mp4File
            } else {
                onLog("直连 HLS 封装 mp4 失败（${remux.message.ifBlank { "输出为空" }.take(120)}），保留原始 .ts 文件")
                val directTs = File(outDir, "$baseName.ts")
                if (tsFile.renameTo(directTs)) directTs else tsFile
            }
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
        onThrottle: () -> Unit = {}
    ): StreamSegResult {
        var last = StreamSegResult(ok = false, error = "未执行")
        var consecutiveFails = 0
        var totalAttempts = 0
        val maxTotalAttempts = 25

        while (totalAttempts < maxTotalAttempts) {
            currentCoroutineContext().ensureActive()
            totalAttempts++
            last = downloadSegToFileOnce(seg, target, referer, cookie, keyCache, stripFakeTs, onChunkBytes)
            if (last.ok) return last
            // 401/403/404/410 权限过期或服务端忽略 Range（返回 200）等致命错误，直接终止并回落
            if (last.fatal || last.code in listOf(401, 403, 404, 410)) break

            // 断流时踢掉连接池里的僵尸半开连接，强制下次建新连接
            onThrottle()
            NetClient.evictIdleConnections()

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
        onThrottle: () -> Unit = {}
    ): StreamSegResult {
        currentCoroutineContext().ensureActive()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val needDecrypt = seg.key != null && seg.key.method != "NONE" && !seg.key.uri.isNullOrBlank()
        val existingOffset = if (!needDecrypt && tmp.isFile && tmp.length() > 0L) tmp.length() else 0L
        var deltaThisAttempt = 0L
        var strippedDiff = 0

        return try {
            val reqBuilder = NetClient.browserRequest(seg.uri, referer = referer, cookie = cookie, accept = "*/*")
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
            val response = NetClient.executeCancellable(reqBuilder.build(), NetClient.withTimeouts(12_000L, 45_000L))
            val cancelClose = currentCoroutineContext().job.invokeOnCancellation {
                runCatching { response.close() }
            }
            try {
            response.use { resp ->
                if (resp.code == 416 && existingOffset > 0L) {
                    // 本地 .tmp 已达到或超过服务器文件大小，直接清理重来一次
                    runCatching { tmp.delete() }
                    return StreamSegResult(ok = false, code = 416, error = "Range 越界，已重置分片")
                }
                if (!resp.isSuccessful) {
                    return StreamSegResult(ok = false, code = resp.code)
                }
                if (sentRangeStart >= 0L) {
                    if (resp.code != 206) {
                        return StreamSegResult(
                            ok = false,
                            code = resp.code,
                            error = "服务端忽略 Range 返回 HTTP ${resp.code}",
                            fatal = true
                        )
                    }
                    val cr = resp.header("Content-Range")
                    if (!isValidContentRange(cr, sentRangeStart, sentRangeEnd)) {
                        return StreamSegResult(
                            ok = false,
                            code = resp.code,
                            error = "服务端返回非法 Content-Range: $cr",
                            fatal = true
                        )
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

                                // 先探测前 14 字节：若密文外包了常见图片魔数（PNG/GIF/JPEG/BMP），尝试剥离外层图片头再解密
                                var firstRead = 0
                                while (firstRead < 14) {
                                    currentCoroutineContext().ensureActive()
                                    val n = rawIn.read(readBuf, firstRead, readBuf.size - firstRead)
                                    if (n <= 0) break
                                    firstRead += n
                                }
                                if (firstRead <= 0) {
                                    return StreamSegResult(ok = false, error = "空分片")
                                }
                                rawReadBytes += firstRead

                                if (startsWithImageMagic(readBuf, firstRead)) {
                                    val initCap = if (contentLen in 1L..(16L * 1024 * 1024)) {
                                        contentLen.toInt()
                                    } else {
                                        maxOf(firstRead, 65536)
                                    }
                                    val baos = ByteArrayOutputStream(initCap)
                                    baos.write(readBuf, 0, firstRead)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val n = rawIn.read(readBuf)
                                        if (n <= 0) break
                                        rawReadBytes += n
                                        baos.write(readBuf, 0, n)
                                    }
                                    if (contentLen > 0L && rawReadBytes < contentLen) {
                                        truncated = true
                                    } else {
                                        val (decrypted, outerStrip) = decryptAes128WithImageHeaderFallback(
                                            baos.toByteArray(),
                                            spec,
                                            iv
                                        )
                                        if (decrypted.isEmpty()) return StreamSegResult(ok = false, error = "空分片")
                                        val innerSkip = if (stripFakeTs) {
                                            findFakeHeaderOffset(decrypted, decrypted.size)
                                        } else {
                                            0
                                        }
                                        strippedDiff = outerStrip + innerSkip
                                        val cleanLen = decrypted.size - innerSkip
                                        fos.write(decrypted, innerSkip, cleanLen)
                                        written += cleanLen
                                        deltaThisAttempt += cleanLen
                                        onChunkBytes(cleanLen.toLong())
                                    }
                                } else {
                                    val firstOut = cipher.update(readBuf, 0, firstRead, decBuf, 0)
                                    emitDecrypted(decBuf, firstOut)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val n = rawIn.read(readBuf)
                                        if (n <= 0) break
                                        rawReadBytes += n
                                        val outLen = cipher.update(readBuf, 0, n, decBuf, 0)
                                        emitDecrypted(decBuf, outLen)
                                    }
                                    if (contentLen > 0L && rawReadBytes < contentLen) {
                                        truncated = true
                                    } else {
                                        val finalLen = cipher.doFinal(decBuf, 0)
                                        emitDecrypted(decBuf, finalLen)

                                        if (!headerFlushed) {
                                            if (headLen <= 0) return StreamSegResult(ok = false, error = "空分片")
                                            val skip = if (stripFakeTs) findFakeHeaderOffset(headBuf, headLen) else 0
                                            strippedDiff = skip
                                            val cleanLen = headLen - skip
                                            wPos = writeBuffered(fos, writeBuf, wPos, headBuf, skip, cleanLen)
                                            written += cleanLen
                                            deltaThisAttempt += cleanLen
                                            onChunkBytes(cleanLen.toLong())
                                        }
                                        if (wPos > 0) fos.write(writeBuf, 0, wPos)
                                        if (unflush > 0L) onChunkBytes(unflush)
                                    }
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
                            error = "加密分片截断（已收 ${humanSize(rawReadBytes)}/${humanSize(contentLen)}）"
                        )
                    }
                } else {
                    val append = existingOffset > 0L && resp.code == 206
                    val contentLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val expectedTotal = if (contentLen > 0L) {
                        if (append) existingOffset + contentLen else contentLen
                    } else {
                        -1L
                    }
                    written = if (append) existingOffset else 0L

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
                                if (unflushBytes >= 128 * 1024L) {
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

                    // 校验是否被中途截断；若本片剥离过伪图片头，本地偏移与服务端错位，直接删除 .tmp 重下
                    val minExpected = if (expectedTotal > 0L) expectedTotal - strippedDiff else -1L
                    if (minExpected > 0L && written < minExpected) {
                        if (strippedDiff > 0) {
                            runCatching { tmp.delete() }
                        }
                        return StreamSegResult(
                            ok = false,
                            bytesWritten = written,
                            bytesDelta = if (strippedDiff > 0) 0L else deltaThisAttempt,
                            strippedDiff = strippedDiff,
                            error = "连接提前关闭（已收 ${humanSize(written)}/${humanSize(minExpected)}）"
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
            } finally {
                cancelClose.dispose()
            }
        } catch (e: CancellationException) {
            if (needDecrypt || strippedDiff > 0 || !tmp.isFile || tmp.length() <= 0L) {
                runCatching { tmp.delete() }
            }
            throw e
        } catch (t: Throwable) {
            // 未加密、未剥离伪头且已写入部分字节时保留 .tmp 供下次 Range 续传；加密分片、剥离过伪头或 0 字节则删除
            if (needDecrypt || strippedDiff > 0 || !tmp.isFile || tmp.length() <= 0L) {
                runCatching { tmp.delete() }
            }
            currentCoroutineContext().ensureActive()
            StreamSegResult(
                ok = false,
                bytesDelta = if (needDecrypt || strippedDiff > 0) 0L else deltaThisAttempt,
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
    ): Pair<String, String>? {
        val res = fetchTextWithFinalUrl(url, referer, cookie)
        val rawBody = res.body
        val finalUrl = res.finalUrl ?: url
        if (rawBody == null) {
            onLog("直连 HLS 拉播放列表失败（${res.briefError()}），准备切换备用通道…")
            return null
        }
        val clean = cleanM3u(rawBody)
        if (clean.startsWith("#EXTM3U")) {
            return finalUrl to clean
        }
        if (depth < MAX_JSON_DEPTH && clean.startsWith("{")) {
            val inner = extractJsonM3u8(clean)
            if (inner != null && inner != url) {
                onLog("直连 HLS 接口返回 JSON，跟进真实播放列表：${inner.take(110)}")
                return fetchPlaylistText(inner, referer, cookie, onLog, depth + 1)
            }
        }
        onLog("直连 HLS 拿到的不是 #EXTM3U（开头：${clean.take(40).replace('\n', ' ')}），准备切换备用通道…")
        return null
    }

    private suspend fun fetchTextWithFinalUrl(
        url: String,
        referer: String?,
        cookie: String?
    ): FetchTextResult {
        currentCoroutineContext().ensureActive()
        return try {
            val req = NetClient.browserRequest(url, referer = referer, cookie = cookie, accept = "*/*").build()
            val response = NetClient.executeCancellable(req, NetClient.withTimeouts(10_000L, 15_000L))
            val cancelClose = currentCoroutineContext().job.invokeOnCancellation {
                runCatching { response.close() }
            }
            try {
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        return FetchTextResult(code = resp.code)
                    }
                    val finalUrl = resp.request.url.toString()
                    val body = resp.body?.string()
                        ?: return FetchTextResult(code = resp.code, error = "空响应体")
                    FetchTextResult(finalUrl = finalUrl, body = body, code = resp.code)
                }
            } finally {
                cancelClose.dispose()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            FetchTextResult(error = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(90))
        }
    }

    private fun isValidContentRange(contentRange: String?, expectedStart: Long, expectedEnd: Long?): Boolean {
        if (contentRange.isNullOrBlank()) return true
        val trimmed = contentRange.trim()
        if (!trimmed.startsWith("bytes ", ignoreCase = true)) return false
        val rangePart = trimmed.substring(6).trim().substringBefore('/')
        val dash = rangePart.indexOf('-')
        if (dash <= 0) return false
        val start = rangePart.substring(0, dash).trim().toLongOrNull() ?: return false
        val end = rangePart.substring(dash + 1).trim().toLongOrNull() ?: return false
        if (start != expectedStart || end < start) return false
        if (expectedEnd != null && end > expectedEnd) return false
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
        var last = FetchBytesResult(error = "未执行")
        repeat(3) { attempt ->
            currentCoroutineContext().ensureActive()
            last = fetchBytes(url, referer, cookie, rangeStart, rangeEnd, maxBytes)
            val b = last.bytes
            if (b != null && b.isNotEmpty()) return last
            if (last.fatal) return last
            if (attempt < 2) delay(400L * (attempt + 1))
        }
        return last
    }

    private suspend fun fetchBytes(
        url: String,
        referer: String?,
        cookie: String?,
        rangeStart: Long = -1L,
        rangeEnd: Long? = null,
        maxBytes: Int = -1
    ): FetchBytesResult {
        currentCoroutineContext().ensureActive()
        return try {
            val reqBuilder = NetClient.browserRequest(url, referer = referer, cookie = cookie, accept = "*/*")
            val sentRange = rangeStart >= 0L
            if (sentRange) {
                val headerVal = if (rangeEnd != null) "bytes=$rangeStart-$rangeEnd" else "bytes=$rangeStart-"
                reqBuilder.header("Range", headerVal)
            }
            val response = NetClient.executeCancellable(reqBuilder.build(), NetClient.withTimeouts(10_000L, 20_000L))
            val cancelClose = currentCoroutineContext().job.invokeOnCancellation {
                runCatching { response.close() }
            }
            try {
                response.use { resp ->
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
                                error = "服务端返回非法 Content-Range: $cr",
                                fatal = true
                            )
                        }
                    }
                    val body = resp.body ?: return FetchBytesResult(code = resp.code, error = "空响应体")
                    if (maxBytes > 0) {
                        val contentLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        if (contentLen > maxBytes) {
                            return FetchBytesResult(
                                code = resp.code,
                                error = "初始化段超过上限（${humanSize(contentLen)} > ${humanSize(maxBytes.toLong())}）",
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
                                        error = "初始化段超过上限（>${humanSize(maxBytes.toLong())}）",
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
            } finally {
                cancelClose.dispose()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            FetchBytesResult(error = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(90))
        }
    }

    private fun parse(body: String, baseUrl: String): ParsedPlaylist {
        val lines = body.lines()
        val variants = ArrayList<Variant>()
        val segs = ArrayList<Seg>()
        var currentKey: KeyInfo? = null
        var initUri: String? = null
        var initByteRangeLen = -1L
        var initByteRangeOff = -1L
        val separateAudioGroups = HashSet<String>()
        var hasSeparateAudioTrack = false
        var mediaSeq = 0
        var seqOffset = 0
        var discontinuityGroup = 0
        var expectSeg = false
        var pendingByteRangeLen = -1L
        var pendingByteRangeOff = -1L
        val lastByteRangeEndByUri = HashMap<String, Long>()

        for (i in lines.indices) {
            val line = lines[i].trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSeq = line.substringAfter(':').trim().toIntOrNull() ?: 0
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
                val bw = BANDWIDTH_RE.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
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
                val uri = KEY_URI_RE.find(line)?.groupValues?.get(1)
                val iv = KEY_IV_RE.find(line)?.groupValues?.get(1)
                currentKey = if (method == "NONE") null else KeyInfo(method, uri?.let { resolve(it, baseUrl) }, iv)
            } else if (line.startsWith("#EXT-X-MAP:")) {
                val uri = KEY_URI_RE.find(line)?.groupValues?.get(1)
                if (uri != null) {
                    initUri = resolve(uri, baseUrl)
                    val brSpec = MAP_BYTERANGE_RE.find(line)?.groupValues?.get(1)?.trim()
                    if (!brSpec.isNullOrEmpty()) {
                        val atIdx = brSpec.indexOf('@')
                        if (atIdx >= 0) {
                            initByteRangeLen = brSpec.substring(0, atIdx).trim().toLongOrNull() ?: -1L
                            initByteRangeOff = brSpec.substring(atIdx + 1).trim().toLongOrNull() ?: 0L
                        } else {
                            initByteRangeLen = brSpec.toLongOrNull() ?: -1L
                            initByteRangeOff = 0L
                        }
                    } else {
                        initByteRangeLen = -1L
                        initByteRangeOff = -1L
                    }
                }
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                val spec = line.substringAfter(':').trim()
                val atIdx = spec.indexOf('@')
                if (atIdx >= 0) {
                    pendingByteRangeLen = spec.substring(0, atIdx).trim().toLongOrNull() ?: -1L
                    pendingByteRangeOff = spec.substring(atIdx + 1).trim().toLongOrNull() ?: -1L
                } else {
                    pendingByteRangeLen = spec.toLongOrNull() ?: -1L
                    pendingByteRangeOff = -1L
                }
            } else if (line.startsWith("#EXTINF:")) {
                expectSeg = true
            } else if (!line.startsWith("#") && expectSeg) {
                val resolvedUri = resolve(line, baseUrl)
                val seg = if (pendingByteRangeLen > 0L) {
                    val effectiveOff = if (pendingByteRangeOff >= 0L) {
                        pendingByteRangeOff
                    } else {
                        lastByteRangeEndByUri[resolvedUri] ?: 0L
                    }
                    lastByteRangeEndByUri[resolvedUri] = effectiveOff + pendingByteRangeLen
                    Seg(
                        uri = resolvedUri,
                        seq = mediaSeq + seqOffset,
                        key = currentKey,
                        discontinuityGroup = discontinuityGroup,
                        byteRangeLength = pendingByteRangeLen,
                        byteRangeOffset = effectiveOff
                    )
                } else {
                    Seg(resolvedUri, mediaSeq + seqOffset, currentKey, discontinuityGroup)
                }
                segs.add(seg)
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

    private fun startsWithImageMagic(buf: ByteArray, len: Int): Boolean {
        if (len >= 4) {
            // PNG: 89 50 4E 47
            if (buf[0] == 0x89.toByte() && buf[1] == 0x50.toByte() &&
                buf[2] == 0x4E.toByte() && buf[3] == 0x47.toByte()
            ) return true
            // GIF: 47 49 46 38 ("GIF8")
            if (buf[0] == 0x47.toByte() && buf[1] == 0x49.toByte() &&
                buf[2] == 0x46.toByte() && buf[3] == 0x38.toByte()
            ) return true
        }
        if (len >= 3) {
            // JPEG: FF D8 FF
            if (buf[0] == 0xFF.toByte() && buf[1] == 0xD8.toByte() && buf[2] == 0xFF.toByte()) return true
        }
        if (len >= 14 && buf[0] == 0x42.toByte() && buf[1] == 0x4D.toByte()) {
            // BMP: "BM" + 4 字节小端文件大小 + 4 字节保留位（必须全 0），收紧误判率至 < 1e-12
            if (buf[6] == 0.toByte() && buf[7] == 0.toByte() &&
                buf[8] == 0.toByte() && buf[9] == 0.toByte()
            ) {
                val bmpSize = (buf[2].toInt() and 0xFF) or
                    ((buf[3].toInt() and 0xFF) shl 8) or
                    ((buf[4].toInt() and 0xFF) shl 16) or
                    ((buf[5].toInt() and 0xFF) shl 24)
                if (bmpSize in 14 until FAKE_HEADER_SCAN_LIMIT) return true
            }
        }
        return false
    }

    private fun findImageHeaderEndCandidates(raw: ByteArray): List<Int> {
        val candidates = ArrayList<Int>(4)
        val scanLimit = minOf(raw.size, FAKE_HEADER_SCAN_LIMIT)

        // 1. PNG: 查找 IEND (49 45 4E 44) + 4 字节 CRC
        if (scanLimit >= 12 &&
            raw[0] == 0x89.toByte() && raw[1] == 0x50.toByte() &&
            raw[2] == 0x4E.toByte() && raw[3] == 0x47.toByte()
        ) {
            for (i in 8..scanLimit - 8) {
                if (raw[i] == 0x49.toByte() && raw[i + 1] == 0x45.toByte() &&
                    raw[i + 2] == 0x4E.toByte() && raw[i + 3] == 0x44.toByte()
                ) {
                    val end = i + 8
                    if (end < raw.size) candidates.add(end)
                    break
                }
            }
        }

        // 2. JPEG: 查找 EOI (FF D9)
        if (scanLimit >= 4 &&
            raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte() && raw[2] == 0xFF.toByte()
        ) {
            for (i in 3..scanLimit - 2) {
                if (raw[i] == 0xFF.toByte() && raw[i + 1] == 0xD9.toByte()) {
                    val end = i + 2
                    if (end < raw.size) candidates.add(end)
                }
            }
        }

        // 3. BMP: 头部 2..5 字节为小端文件长度，且 6..9 保留字节必须全 0
        if (scanLimit >= 14 && raw[0] == 0x42.toByte() && raw[1] == 0x4D.toByte() &&
            raw[6] == 0.toByte() && raw[7] == 0.toByte() &&
            raw[8] == 0.toByte() && raw[9] == 0.toByte()
        ) {
            val bmpSize = (raw[2].toInt() and 0xFF) or
                ((raw[3].toInt() and 0xFF) shl 8) or
                ((raw[4].toInt() and 0xFF) shl 16) or
                ((raw[5].toInt() and 0xFF) shl 24)
            if (bmpSize in 14 until scanLimit && bmpSize < raw.size) {
                candidates.add(bmpSize)
            }
        }

        // 4. GIF: 查找尾部终止符 0x3B（结合 16 字节对齐校验）
        if (scanLimit >= 14 &&
            raw[0] == 0x47.toByte() && raw[1] == 0x49.toByte() &&
            raw[2] == 0x46.toByte() && raw[3] == 0x38.toByte()
        ) {
            for (i in 13 until scanLimit) {
                if (raw[i] == 0x3B.toByte()) {
                    val end = i + 1
                    if (end < raw.size && (raw.size - end) % 16 == 0) {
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
     * 对外包伪装图片头的 AES-128 密文尝试剥离图片头（PNG IEND+4 / JPEG EOI / BMP / GIF）：
     * 若原密文满足 16 字节对齐，优先直接解密并校验明文特征（零误伤合法加密分片）；
     * 否则再遍历图片头结束偏移，仅当解密成功且明文满足 TS/fMP4 特征时才采信；最终回退原密文解密。
     */
    internal fun decryptAes128WithImageHeaderFallback(
        raw: ByteArray,
        spec: SecretKeySpec,
        iv: ByteArray
    ): Pair<ByteArray, Int> {
        if (raw.isNotEmpty() && raw.size % 16 == 0) {
            val plain = runCatching { decryptAes128(raw, spec, iv) }.getOrNull()
            if (plain != null && looksLikeDecryptedMedia(plain)) {
                return plain to 0
            }
        }
        if (startsWithImageMagic(raw, raw.size)) {
            val candidates = findImageHeaderEndCandidates(raw)
            for (off in candidates) {
                val rem = raw.size - off
                if (rem > 0 && rem % 16 == 0) {
                    val decrypted = runCatching {
                        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
                        c.init(Cipher.DECRYPT_MODE, spec, IvParameterSpec(iv))
                        c.doFinal(raw, off, rem)
                    }.getOrNull()
                    if (decrypted != null && decrypted.isNotEmpty() && looksLikeDecryptedMedia(decrypted)) {
                        return decrypted to off
                    }
                }
            }
        }
        return decryptAes128(raw, spec, iv) to 0
    }

    internal fun extractJsonM3u8(raw: String): String? {
        val unescaped = raw.replace("\\/", "/")
        return JSON_M3U8_RE.find(unescaped)?.value
    }

    private fun resolve(rel: String, base: String): String =
        runCatching { URI(base).resolve(rel).toString() }.getOrDefault(rel)

    internal fun cleanM3u(raw: String): String {
        val trimmed = raw.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.startsWith("#EXTM3U")) return trimmed
        // 部分 CDN 连播放列表 index.png 开头也塞了假 PNG 头（\x89PNG...IHDR...#EXTM3U），前 4KB 内定位剥离
        val idx = raw.indexOf("#EXTM3U")
        return if (idx in 1..4096) raw.substring(idx) else trimmed
    }

    private fun decryptAes128(raw: ByteArray, spec: SecretKeySpec, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, spec, IvParameterSpec(iv))
        return cipher.doFinal(raw)
    }

    private fun hexToIv(s: String): ByteArray {
        val h = s.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
        return ByteArray(16) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun seqToIv(seq: Int): ByteArray = ByteArray(16).apply {
        this[12] = (seq ushr 24).toByte()
        this[13] = (seq ushr 16).toByte()
        this[14] = (seq ushr 8).toByte()
        this[15] = seq.toByte()
    }

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
        bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
