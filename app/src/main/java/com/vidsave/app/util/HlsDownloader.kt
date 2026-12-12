package com.vidsave.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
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
    private val RETRY_DELAYS_MS = longArrayOf(
        800L, 1_500L, 3_000L, 5_000L, 6_000L, 8_000L, 10_000L, 10_000L, 12_000L, 15_000L
    )

    private val BANDWIDTH_RE = Regex("""BANDWIDTH=(\d+)""")
    private val RESOLUTION_RE = Regex("""RESOLUTION=\d+x(\d+)""")
    private val KEY_METHOD_RE = Regex("""METHOD=([^,]+)""")
    private val KEY_URI_RE = Regex("""URI="([^"]+)"""")
    private val KEY_IV_RE = Regex("""IV=0[xX]([0-9a-fA-F]+)""")
    private val WHITESPACE_RE = Regex("""\s+""")
    private val JSON_M3U8_RE = Regex("""https?://[^"'\s<>\\]+?(?:\.m3u8|/hls/)[^"'\s<>\\]*""", RegexOption.IGNORE_CASE)

    /** 线程复用缓冲池 + AES-128 Cipher 复用：12 路并发下零大数组分配，压低 GC 抖动 */
    private class SegIoBuffers {
        val headBuf = ByteArray(16384)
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

    private val segIoPool = object : ThreadLocal<SegIoBuffers>() {
        override fun initialValue(): SegIoBuffers = SegIoBuffers()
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
    private data class Seg(val uri: String, val seq: Int, val key: KeyInfo?)
    internal data class Variant(val uri: String, val bandwidth: Long, val height: Int = 0)

    private data class ParsedPlaylist(
        val baseUrl: String,
        val variants: List<Variant>,
        val segs: List<Seg>,
        val initUri: String?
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
        val error: String? = null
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
        val error: String? = null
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

    /** 基于任务稳定名称（去掉动态 vaultId 前缀）生成断点目录，暂停/断网重下同一视频均可秒续传 */
    internal fun cacheDirFor(outDir: File, baseName: String): File {
        val stableName = baseName.substringAfter('.', baseName).ifBlank { baseName }
        val digest = MessageDigest.getInstance("SHA-1")
            .digest(stableName.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return File(outDir, ".hls_cache_$digest")
    }

    /** 是否已保留有效断点分片（调用方据此决定不回落 yt-dlp 从 0 重下） */
    fun hasSavedProgress(outDir: File, baseName: String): Boolean {
        val dir = cacheDirFor(outDir, baseName)
        if (!dir.isDirectory) return false
        return dir.listFiles()?.any {
            it.isFile && (it.name.endsWith(".seg") || it.name.endsWith(".seg.tmp")) && it.length() > 0L
        } == true
    }

    /** 用户明确取消任务时彻底清除断点目录 */
    fun clearCache(outDir: File, baseName: String) {
        runCatching { cacheDirFor(outDir, baseName).deleteRecursively() }
    }

    suspend fun download(
        playlistUrl: String,
        referer: String?,
        cookie: String?,
        outDir: File,
        baseName: String,
        onLog: (String) -> Unit,
        onProgress: (Float, Long, String?) -> Unit,
        qualityPref: String = Prefs.QUALITY_BEST
    ): File? = withContext(Dispatchers.IO) {
        val (firstUrl, cleanFirst) = fetchPlaylistText(playlistUrl, referer, cookie, onLog, 0)
            ?: return@withContext null

        var parsed = parse(cleanFirst, firstUrl)
        if (parsed.variants.isNotEmpty()) {
            val chosen = pickVariant(parsed.variants, qualityPref)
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
            val initRes = fetchBytesRetry(u, referer, cookie)
            if (initRes.bytes == null) {
                onLog("直连 HLS 拉取初始化段失败（${initRes.briefError()}），切换备用通道…")
                return@withContext null
            }
            initRes.bytes
        }

        val total = segs.size
        val cacheDir = cacheDirFor(outDir, baseName)
        val metaFile = File(cacheDir, "manifest.meta")
        val expectedMeta = "count=$total"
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
                                // 动态门控：当前活跃数超过动态上限时短暂让步
                                while (!aborted.get()) {
                                    val curActive = activeWorkers.get()
                                    if (curActive < dynamicLimit.get()) {
                                        if (activeWorkers.compareAndSet(curActive, curActive + 1)) break
                                    } else {
                                        if (cursor.get() >= pendingIndices.size) return@async true
                                        delay(40L)
                                    }
                                }
                                if (aborted.get()) return@async false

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
            val hasAnyData = hasSavedProgress(outDir, baseName)
            if (savedNow == 0 && !hasAnyData) {
                runCatching { cacheDir.deleteRecursively() }
                onLog("直连 HLS 分片拉取中断$why，切换备用通道…")
            } else {
                onLog(
                    "直连 HLS 中断$why，已保留 $savedNow/$total 个分片（${humanSize(totalDownloadedBytes.get())}），" +
                        "网络恢复后点重试将从断点续传"
                )
            }
            return@withContext null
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
            onLog("直连 HLS 下完并零中转直封 mp4（${humanSize(mp4File.length())}）")
            return@withContext mp4File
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
                    val f = segFile(i)
                    if (!f.isFile || f.length() <= 0L) {
                        throw IllegalStateException("分片 #$i 缺失")
                    }
                    FileInputStream(f).use { fis ->
                        val inCh = fis.channel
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
        } catch (t: Throwable) {
            runCatching { tsFile.delete() }
            onLog("直连 HLS 合并分片异常（已保留断点分片）：${t.message ?: t.javaClass.simpleName}")
            return@withContext null
        }

        if (!tsFile.isFile || tsFile.length() == 0L) {
            runCatching { tsFile.delete() }
            return@withContext null
        }

        // 合片完成，清理断点分片目录
        runCatching { cacheDir.deleteRecursively() }

        val remux = Mp4Mux.remuxToMp4(tsFile, mp4File)
        return@withContext if (remux.ok && mp4File.isFile && mp4File.length() > 0L) {
            runCatching { tsFile.delete() }
            onLog("直连 HLS 下完并封装成 mp4（${humanSize(mp4File.length())}）")
            mp4File
        } else {
            onLog("直连 HLS 封装 mp4 失败（${remux.message.ifBlank { "输出为空" }.take(120)}），保留原始 .ts 文件")
            val directTs = File(outDir, "$baseName.ts")
            if (tsFile.renameTo(directTs)) directTs else tsFile
        }
    }

    private fun probeSegmentLength(url: String, referer: String?, cookie: String?): Long {
        return try {
            val req = NetClient.browserRequest(url, referer = referer, cookie = cookie, accept = "*/*")
                .head()
                .build()
            NetClient.withTimeouts(5_000L, 5_000L).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) -1L else resp.header("Content-Length")?.toLongOrNull() ?: -1L
            }
        } catch (_: Throwable) {
            -1L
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
            totalAttempts++
            last = downloadSegToFileOnce(seg, target, referer, cookie, keyCache, stripFakeTs, onChunkBytes)
            if (last.ok) return last
            // 401/403/404/410 属于权限或过期错误，直接终止
            if (last.code in listOf(401, 403, 404, 410)) break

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

    private fun downloadSegToFileOnce(
        seg: Seg,
        target: File,
        referer: String?,
        cookie: String?,
        keyCache: Map<String, SecretKeySpec>,
        stripFakeTs: Boolean,
        onChunkBytes: (Long) -> Unit,
        onThrottle: () -> Unit = {}
    ): StreamSegResult {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val needDecrypt = seg.key != null && seg.key.method != "NONE" && !seg.key.uri.isNullOrBlank()
        val existingOffset = if (!needDecrypt && tmp.isFile && tmp.length() > 0L) tmp.length() else 0L
        var deltaThisAttempt = 0L
        var strippedDiff = 0

        return try {
            val reqBuilder = NetClient.browserRequest(seg.uri, referer = referer, cookie = cookie, accept = "*/*")
            if (existingOffset > 0L) {
                reqBuilder.header("Range", "bytes=$existingOffset-")
            }
            NetClient.withTimeouts(12_000L, 45_000L).newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 416 && existingOffset > 0L) {
                    // 本地 .tmp 已达到或超过服务器文件大小，直接清理重来一次
                    runCatching { tmp.delete() }
                    return StreamSegResult(ok = false, code = 416, error = "Range 越界，已重置分片")
                }
                if (!resp.isSuccessful) {
                    return StreamSegResult(ok = false, code = resp.code)
                }
                val body = resp.body ?: return StreamSegResult(ok = false, code = resp.code, error = "空响应体")

                val ioBufs = segIoPool.get()!!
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

                                while (true) {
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
                                // 首段先读至多 16KB 做伪 PNG 头对齐（零拷贝切片）
                                var headLen = 0
                                while (headLen < headBuf.size) {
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
            }
        } catch (t: Throwable) {
            // 未加密、未剥离伪头且已写入部分字节时保留 .tmp 供下次 Range 续传；加密分片、剥离过伪头或 0 字节则删除
            if (needDecrypt || strippedDiff > 0 || !tmp.isFile || tmp.length() <= 0L) {
                runCatching { tmp.delete() }
            }
            StreamSegResult(
                ok = false,
                bytesDelta = if (needDecrypt || strippedDiff > 0) 0L else deltaThisAttempt,
                error = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(90)
            )
        }
    }

    private fun fetchPlaylistText(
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

    private fun decryptIfNeeded(
        raw: ByteArray,
        seg: Seg,
        keyCache: Map<String, SecretKeySpec>
    ): ByteArray {
        val k = seg.key ?: return raw
        if (k.method == "NONE" || k.uri.isNullOrBlank()) return raw
        val spec = keyCache[k.uri] ?: return raw
        val iv = k.ivHex?.takeIf { it.isNotBlank() }?.let { hexToIv(it) } ?: seqToIv(seg.seq)
        return decryptAes128(raw, spec, iv)
    }

    private fun fetchTextWithFinalUrl(
        url: String,
        referer: String?,
        cookie: String?
    ): FetchTextResult {
        return try {
            val req = NetClient.browserRequest(url, referer = referer, cookie = cookie, accept = "*/*").build()
            NetClient.withTimeouts(10_000L, 15_000L).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return FetchTextResult(code = resp.code)
                }
                val finalUrl = resp.request.url.toString()
                val body = resp.body?.string()
                    ?: return FetchTextResult(code = resp.code, error = "空响应体")
                FetchTextResult(finalUrl = finalUrl, body = body, code = resp.code)
            }
        } catch (t: Throwable) {
            FetchTextResult(error = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(90))
        }
    }

    private suspend fun fetchBytesRetry(url: String, referer: String?, cookie: String?): FetchBytesResult {
        var last = FetchBytesResult(error = "未执行")
        repeat(3) { attempt ->
            last = fetchBytes(url, referer, cookie)
            val b = last.bytes
            if (b != null && b.isNotEmpty()) return last
            if (attempt < 2) delay(400L * (attempt + 1))
        }
        return last
    }

    private fun fetchBytes(url: String, referer: String?, cookie: String?): FetchBytesResult {
        return try {
            val req = NetClient.browserRequest(url, referer = referer, cookie = cookie, accept = "*/*").build()
            NetClient.withTimeouts(10_000L, 20_000L).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return FetchBytesResult(code = resp.code)
                }
                val bytes = resp.body?.bytes()
                    ?: return FetchBytesResult(code = resp.code, error = "空响应体")
                FetchBytesResult(bytes = bytes, code = resp.code)
            }
        } catch (t: Throwable) {
            FetchBytesResult(error = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(90))
        }
    }

    private fun parse(body: String, baseUrl: String): ParsedPlaylist {
        val lines = body.lines()
        val variants = ArrayList<Variant>()
        val segs = ArrayList<Seg>()
        var currentKey: KeyInfo? = null
        var initUri: String? = null
        var mediaSeq = 0
        var seqOffset = 0
        var expectSeg = false

        for (i in lines.indices) {
            val line = lines[i].trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSeq = line.substringAfter(':').trim().toIntOrNull() ?: 0
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val bw = BANDWIDTH_RE.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val height = RESOLUTION_RE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val next = lines.getOrNull(i + 1)?.trim().orEmpty()
                if (next.isNotEmpty() && !next.startsWith("#")) {
                    variants.add(Variant(resolve(next, baseUrl), bw, height))
                }
            } else if (line.startsWith("#EXT-X-KEY:")) {
                val method = KEY_METHOD_RE.find(line)?.groupValues?.get(1)
                    ?.replace(WHITESPACE_RE, "")?.uppercase(Locale.ROOT) ?: "NONE"
                val uri = KEY_URI_RE.find(line)?.groupValues?.get(1)
                val iv = KEY_IV_RE.find(line)?.groupValues?.get(1)
                currentKey = if (method == "NONE") null else KeyInfo(method, uri?.let { resolve(it, baseUrl) }, iv)
            } else if (line.startsWith("#EXT-X-MAP:")) {
                val uri = KEY_URI_RE.find(line)?.groupValues?.get(1)
                if (uri != null) initUri = resolve(uri, baseUrl)
            } else if (line.startsWith("#EXTINF:")) {
                expectSeg = true
            } else if (!line.startsWith("#") && expectSeg) {
                segs.add(Seg(resolve(line, baseUrl), mediaSeq + seqOffset, currentKey))
                seqOffset++
                expectSeg = false
            }
        }
        return ParsedPlaylist(baseUrl, variants, segs, initUri)
    }

    /**
     * 部分 CDN 把 MPEG-TS 分片伪装成 `.png`/`.jpg`/`.gif` 并在头部塞入假图片字节。
     * 若开头已是 0x47 直接原样返回；否则在前 16KB 内扫描连续 188 字节间隔的 0x47 同步头并剥离前置垃圾。
     */
    internal fun findFakeHeaderOffset(raw: ByteArray, length: Int = raw.size): Int {
        if (length < 188) return 0
        if (raw[0] == 0x47.toByte()) return 0
        val limit = minOf(length - 188, 16384)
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
