package com.vidsave.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

/**
 * 独立于 DownloadService 的 HTTP/2 直链下载引擎（基于 [NetClient] / OkHttp 4.12）。
 *
 * 3.7.0 架构升级：
 * - **动态抢单分块（Work-Stealing）**：大文件切分为 2MB 细粒度块池，由 6~12 路并发协程动态抢单，
 *   快节点自动接管剩余块，彻底消除静态均分的尾延迟木桶效应；
 * - **持久化 `.part` + `.part.meta` 块级进度**：弱网断流、取消或重试时直接从上次字节偏移续传；
 * - **僵尸连接清理 + 5 阶长退避重试**：每次断流自动踢掉连接池僵尸连接，本轮有新字节进账即重置重试计数；
 * - 首包 64 字节魔数校验，拦截 HTML 跳转页并自动识别 `#EXTM3U` 转交 HLS。
 */
object DirectDownloader {

    private const val RANGE_THRESHOLD_BYTES = 2L * 1024 * 1024
    private const val WORK_STEALING_CHUNK_BYTES = 2L * 1024 * 1024
    private const val MAX_CHUNKS = 256
    private const val META_FLUSH_INTERVAL_BYTES = 6L * 1024 * 1024
    private const val META_FLUSH_INTERVAL_MS = 1_500L
    private const val WORKER_WRITE_STAGE_BYTES = 512 * 1024
    private val RETRY_DELAYS_MS = longArrayOf(600L, 1_500L, 3_000L, 5_000L, 8_000L)

    sealed class Result {
        data class Success(val file: File) : Result()
        object RedirectToHls : Result()
        data class Failed(val reason: String) : Result()
    }

    data class Meta(val total: Long, val acceptRanges: Boolean, val contentType: String)

    private sealed class ProbeResult {
        data class Ok(val meta: Meta) : ProbeResult()
        object RedirectToHls : ProbeResult()
        data class BadHeader(val reason: String) : ProbeResult()
        object None : ProbeResult()
    }

    private fun parseContentRangeTotal(contentRange: String?): Long {
        if (contentRange.isNullOrBlank()) return -1L
        val slash = contentRange.lastIndexOf('/')
        if (slash < 0 || slash >= contentRange.length - 1) return -1L
        return contentRange.substring(slash + 1).trim().toLongOrNull() ?: -1L
    }

    private fun readHeadBytes(ins: java.io.InputStream, maxLen: Int): ByteArray {
        val buf = ByteArray(maxLen)
        var filled = 0
        while (filled < maxLen) {
            val n = ins.read(buf, filled, maxLen - filled)
            if (n <= 0) break
            filled += n
        }
        return if (filled == maxLen) buf else buf.copyOf(filled)
    }

    private suspend fun probeMetaInternal(url: String, referer: String?, cookie: String?): ProbeResult {
        currentCoroutineContext().ensureActive()
        val probeClient = NetClient.withTimeouts(8_000L, 8_000L)
        val headMeta = try {
            val req = NetClient.browserRequest(url, referer = referer, cookie = cookie)
                .head()
                .build()
            val response = NetClient.executeCancellable(req, probeClient)
            val cancelClose = currentCoroutineContext().job.invokeOnCancellation {
                runCatching { response.close() }
            }
            try {
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        null
                    } else {
                        val total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        val ar = (resp.header("Accept-Ranges") ?: "").contains("bytes", ignoreCase = true)
                        val ctype = (resp.header("Content-Type") ?: "").lowercase(Locale.ROOT)
                        Meta(total, ar, ctype)
                    }
                }
            } finally {
                cancelClose.dispose()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            null
        }
        if (headMeta != null) return ProbeResult.Ok(headMeta)

        currentCoroutineContext().ensureActive()
        // HEAD 失败或返回 403/405 时，兜底发 GET Range: bytes=0-0 解析 Content-Range 总长以解锁多路并发
        return try {
            val rangeReq = NetClient.browserRequest(url, referer = referer, cookie = cookie)
                .header("Range", "bytes=0-0")
                .build()
            val response = NetClient.executeCancellable(rangeReq, probeClient)
            val cancelClose = currentCoroutineContext().job.invokeOnCancellation {
                runCatching { response.close() }
            }
            try {
                response.use { resp ->
                    if (!resp.isSuccessful) return ProbeResult.None
                    val ctype = (resp.header("Content-Type") ?: "").lowercase(Locale.ROOT)
                    if (resp.code == 206) {
                        val total = parseContentRangeTotal(resp.header("Content-Range"))
                        if (total > 0L) {
                            return ProbeResult.Ok(Meta(total, true, ctype))
                        }
                        return ProbeResult.None
                    }
                    // 服务端忽略 Range 返回 200：顺手校验前 64 字节，命中播放列表或拦截页直接早停
                    val body = resp.body
                    if (body != null) {
                        val head = body.byteStream().use { readHeadBytes(it, 64) }
                        if (head.isNotEmpty()) {
                            val ascii = String(head, Charsets.ISO_8859_1)
                            if (ascii.startsWith("#EXTM3U")) return ProbeResult.RedirectToHls
                            if (isTextual(head)) {
                                return ProbeResult.BadHeader(
                                    "拿到的不是视频而是网页（已拦截）：${ascii.replace(Regex("\\s+"), " ").take(90)}"
                                )
                            }
                            if (!looksLikeMedia(head)) {
                                return ProbeResult.BadHeader("文件头不认识（${hexOf(head, 12)}），按失败处理")
                            }
                        }
                    }
                    val total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val ar = (resp.header("Accept-Ranges") ?: "").contains("bytes", ignoreCase = true)
                    ProbeResult.Ok(Meta(total, ar, ctype))
                }
            } finally {
                cancelClose.dispose()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            ProbeResult.None
        }
    }

    suspend fun probeMeta(url: String, referer: String?, cookie: String?): Meta? =
        (probeMetaInternal(url, referer, cookie) as? ProbeResult.Ok)?.meta

    suspend fun download(
        url: String,
        referer: String?,
        cookie: String?,
        outDir: File,
        baseName: String,
        onLog: (String) -> Unit,
        onProgress: (Float, Long, String?) -> Unit,
        rangeThresholdBytes: Long = RANGE_THRESHOLD_BYTES
    ): Result {
        val meta = when (val probed = probeMetaInternal(url, referer, cookie)) {
            is ProbeResult.Ok -> probed.meta
            is ProbeResult.RedirectToHls -> {
                onLog("这个地址返回的是播放列表，改走 HLS")
                return Result.RedirectToHls
            }
            is ProbeResult.BadHeader -> {
                onLog(probed.reason)
                return Result.Failed(probed.reason)
            }
            ProbeResult.None -> null
        }
        if (meta != null && meta.acceptRanges && meta.total >= rangeThresholdBytes) {
            val chunkSize = computeChunkSize(meta.total)
            val chunkCount = ((meta.total + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)
            val workers = computeWorkers(meta.total, chunkCount)
            val out = File(outDir, "$baseName.${extFor(meta.contentType, url)}")
            onLog("直链支持断点续传（${humanSize(meta.total)}），启用 $workers 路动态抢单并发（${chunkCount} 块）…")
            val parRes = try {
                downloadParallel(url, referer, cookie, out, meta.total, chunkSize, chunkCount, workers, onLog, onProgress)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            when (parRes) {
                is ParallelOutcome.Ok -> {
                    onLog("直链并发下完（${humanSize(out.length())}）")
                    return Result.Success(out)
                }
                is ParallelOutcome.RedirectToHls -> {
                    cleanupPart(out)
                    runCatching { out.delete() }
                    return Result.RedirectToHls
                }
                is ParallelOutcome.BadHeader -> {
                    cleanupPart(out)
                    runCatching { out.delete() }
                    onLog(parRes.reason)
                    return Result.Failed(parRes.reason)
                }
                is ParallelOutcome.RetryFallback -> {
                    if (parRes.rangeUnsupported) {
                        cleanupPart(out)
                    }
                    runCatching { out.delete() }
                    onLog("并发分片未通过，自动回落单连接直链下载…")
                }
                else -> {
                    cleanupPart(out)
                    runCatching { out.delete() }
                    onLog("并发分片未通过，自动回落单连接直链下载…")
                }
            }
        }

        return downloadSingle(url, referer, cookie, outDir, baseName, onLog, onProgress)
    }

    internal fun computeChunkSize(total: Long): Long {
        if (total <= 0L) return WORK_STEALING_CHUNK_BYTES
        val minByCap = (total + MAX_CHUNKS - 1) / MAX_CHUNKS
        if (total < 4L * 1024 * 1024) {
            return maxOf(minByCap, (total + 3) / 4)
        }
        return maxOf(WORK_STEALING_CHUNK_BYTES, minByCap)
    }

    internal fun computeWorkers(total: Long, chunkCount: Int): Int {
        val desired = when {
            total >= 64L * 1024 * 1024 -> 16
            total >= 24L * 1024 * 1024 -> 12
            total >= 8L * 1024 * 1024 -> 8
            else -> 6
        }
        return minOf(chunkCount, desired).coerceAtLeast(1)
    }

    private fun partFileOf(out: File): File = File(out.parentFile, "${out.name}.part")
    private fun metaFileOf(out: File): File = File(out.parentFile, "${out.name}.part.meta")

    private fun cleanupPart(out: File) {
        runCatching { partFileOf(out).delete() }
        val meta = metaFileOf(out)
        runCatching { meta.delete() }
        runCatching { File(meta.parentFile, "${meta.name}.tmp").delete() }
    }

    private fun loadResumeOffsets(metaFile: File, partFile: File, total: Long, chunkCount: Int): LongArray? {
        if (!metaFile.isFile || !partFile.isFile || partFile.length() != total) return null
        return runCatching {
            val raw = metaFile.readText(Charsets.UTF_8).trim()
            val parts = raw.split('|')
            if (parts.size != 3) return@runCatching null
            if (parts[0].toLong() != total || parts[1].toInt() != chunkCount) return@runCatching null
            val segs = parts[2].split(';')
            if (segs.size != chunkCount) return@runCatching null
            val arr = LongArray(chunkCount)
            for (i in 0 until chunkCount) {
                arr[i] = segs[i].toLong()
            }
            arr
        }.getOrNull()
    }

    private fun saveResumeOffsets(metaFile: File, total: Long, chunkCount: Int, positions: AtomicLongArray) {
        runCatching {
            val sb = StringBuilder(chunkCount * 12 + 32)
            sb.append(total).append('|').append(chunkCount).append('|')
            for (i in 0 until chunkCount) {
                if (i > 0) sb.append(';')
                sb.append(positions.get(i))
            }
            val content = sb.toString()
            val tmp = File(metaFile.parentFile, "${metaFile.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(metaFile)) {
                runCatching { metaFile.delete() }
                if (!tmp.renameTo(metaFile)) {
                    metaFile.writeText(content, Charsets.UTF_8)
                    runCatching { tmp.delete() }
                }
            }
        }
    }

    private sealed class ParallelOutcome {
        object Ok : ParallelOutcome()
        object RedirectToHls : ParallelOutcome()
        data class BadHeader(val reason: String) : ParallelOutcome()
        data class RetryFallback(val rangeUnsupported: Boolean = false) : ParallelOutcome()
    }

    private suspend fun downloadParallel(
        url: String,
        referer: String?,
        cookie: String?,
        out: File,
        total: Long,
        chunkSize: Long,
        chunkCount: Int,
        workers: Int,
        onLog: (String) -> Unit,
        onProgress: (Float, Long, String?) -> Unit
    ): ParallelOutcome {
        val partFile = partFileOf(out)
        val metaFile = metaFileOf(out)

        val starts = LongArray(chunkCount) { idx -> idx.toLong() * chunkSize }
        val ends = LongArray(chunkCount) { idx -> minOf(total - 1, starts[idx] + chunkSize - 1) }

        val resumed = loadResumeOffsets(metaFile, partFile, total, chunkCount)
        val positions = AtomicLongArray(chunkCount)
        var initialDone = 0L
        for (i in 0 until chunkCount) {
            val defaultStart = starts[i]
            val p = if (resumed != null && resumed[i] in defaultStart..(ends[i] + 1)) resumed[i] else defaultStart
            positions.set(i, p)
            if (p > defaultStart) initialDone += (p - defaultStart)
        }
        if (initialDone > 0L) {
            onLog("检测到断点进度（已完成 ${humanSize(initialDone)} / ${humanSize(total)}），继续续传…")
        }

        val doneBytes = AtomicLong(initialDone)
        val lastMetaSavedBytes = AtomicLong(initialDone)
        val lastMetaSavedMs = AtomicLong(System.currentTimeMillis())
        val startedMs = System.currentTimeMillis()
        val lastEmitMs = AtomicLong(0L)
        val headerChecked = AtomicBoolean(positions.get(0) > 0L)
        val headerBadReason = AtomicReference<String?>(null)
        val rangeUnsupported = AtomicBoolean(false)
        val aborted = AtomicBoolean(false)
        val nextChunk = AtomicInteger(0)
        val metaLock = Any()
        val httpClient = NetClient.withTimeouts(20_000L, 30_000L)

        val outcome = RandomAccessFile(partFile, "rw").use { raf ->
            if (raf.length() != total) raf.setLength(total)
            val channel = raf.channel
            val allOk = try {
                coroutineScope {
                    val jobs = (0 until workers).map {
                async(Dispatchers.IO) {
                    // 每路复用 256KB 写聚合缓冲：把高频小包 TCP 读聚合后一次性 pwrite64 落盘，系统调用减少 16x~32x
                    val stageBuf = ByteArray(WORKER_WRITE_STAGE_BYTES)
                    while (!aborted.get() && headerBadReason.get() == null) {
                        currentCoroutineContext().ensureActive()
                        val idx = nextChunk.getAndIncrement()
                        if (idx >= chunkCount) break

                        val end = ends[idx]
                        var pos = positions.get(idx)
                        if (pos > end) continue

                        var consecutiveFails = 0
                        while (pos <= end && consecutiveFails < RETRY_DELAYS_MS.size &&
                            !aborted.get() && headerBadReason.get() == null
                        ) {
                            currentCoroutineContext().ensureActive()
                            val beforeAttemptPos = pos
                            val ok = try {
                                val req = NetClient.browserRequest(url, referer = referer, cookie = cookie)
                                    .header("Range", "bytes=$pos-$end")
                                    .build()
                                val response = NetClient.executeCancellable(req, httpClient)
                                val cancelClose = currentCoroutineContext().job.invokeOnCancellation {
                                    runCatching { response.close() }
                                }
                                try {
                                response.use { resp ->
                                    if (resp.code == 200) {
                                        // 服务端忽略 Range 返回 200：立即中止并发并回落单连接，不再空耗 18 秒重试
                                        rangeUnsupported.set(true)
                                        aborted.set(true)
                                        return@use false
                                    }
                                    if (resp.code != 206) return@use false
                                    val ins = resp.body?.byteStream() ?: return@use false
                                    var firstChunk = (idx == 0 && pos == 0L)
                                    var staged = 0
                                    var writePos = pos

                                    fun flushStage() {
                                        if (staged <= 0) return
                                        val bb = ByteBuffer.wrap(stageBuf, 0, staged)
                                        var p = writePos
                                        while (bb.hasRemaining()) {
                                            p += channel.write(bb, p)
                                        }
                                        writePos = p
                                        positions.set(idx, writePos)
                                        staged = 0
                                    }

                                    try {
                                        while (pos <= end && !aborted.get() && headerBadReason.get() == null) {
                                            currentCoroutineContext().ensureActive()
                                            val space = stageBuf.size - staged
                                            val want = minOf(space.toLong(), end - pos + 1).toInt()
                                            val n = ins.read(stageBuf, staged, want)
                                            if (n <= 0) {
                                                if (firstChunk && staged > 0) {
                                                    firstChunk = false
                                                    val head = stageBuf.copyOf(minOf(staged, 64))
                                                    val ascii = String(head, Charsets.ISO_8859_1)
                                                    when {
                                                        ascii.startsWith("#EXTM3U") -> headerBadReason.compareAndSet(null, "M3U8")
                                                        isTextual(head) -> headerBadReason.compareAndSet(
                                                            null,
                                                            "拿到的不是视频而是网页（已拦截）：${ascii.replace(Regex("\\s+"), " ").take(90)}"
                                                        )
                                                        !looksLikeMedia(head) -> headerBadReason.compareAndSet(
                                                            null,
                                                            "文件头不认识（${hexOf(head, 12)}），按失败处理"
                                                        )
                                                    }
                                                    headerChecked.set(true)
                                                    if (headerBadReason.get() != null) return@use false
                                                }
                                                break
                                            }
                                            staged += n
                                            pos += n
                                            if (firstChunk && (staged >= 64 || pos > end)) {
                                                firstChunk = false
                                                val head = stageBuf.copyOf(minOf(staged, 64))
                                                val ascii = String(head, Charsets.ISO_8859_1)
                                                when {
                                                    ascii.startsWith("#EXTM3U") -> headerBadReason.compareAndSet(null, "M3U8")
                                                    isTextual(head) -> headerBadReason.compareAndSet(
                                                        null,
                                                        "拿到的不是视频而是网页（已拦截）：${ascii.replace(Regex("\\s+"), " ").take(90)}"
                                                    )
                                                    !looksLikeMedia(head) -> headerBadReason.compareAndSet(
                                                        null,
                                                        "文件头不认识（${hexOf(head, 12)}），按失败处理"
                                                    )
                                                }
                                                headerChecked.set(true)
                                                if (headerBadReason.get() != null) return@use false
                                            }
                                            if (!firstChunk && (staged >= stageBuf.size || pos > end)) {
                                                flushStage()
                                            }
                                            val done = doneBytes.addAndGet(n.toLong())
                                            val now = System.currentTimeMillis()
                                            val prevSaved = lastMetaSavedBytes.get()
                                            val prevSavedMs = lastMetaSavedMs.get()
                                            if (done - prevSaved >= META_FLUSH_INTERVAL_BYTES &&
                                                now - prevSavedMs >= META_FLUSH_INTERVAL_MS &&
                                                lastMetaSavedMs.compareAndSet(prevSavedMs, now)
                                            ) {
                                                lastMetaSavedBytes.set(done)
                                                synchronized(metaLock) {
                                                    saveResumeOffsets(metaFile, total, chunkCount, positions)
                                                }
                                            }
                                            val prev = lastEmitMs.get()
                                            if (now - prev > 350 && lastEmitMs.compareAndSet(prev, now)) {
                                                val elapsedSec = maxOf(0.2, (now - startedMs) / 1000.0)
                                                val delta = maxOf(1L, done - initialDone)
                                                val speed = maxOf(1.0, delta / elapsedSec)
                                                val eta = ((total - done) / speed).toLong().coerceAtLeast(0L)
                                                onProgress(done * 100f / total, eta, "${humanSize(done)} / ${humanSize(total)}")
                                            }
                                        }
                                    } finally {
                                        if (headerBadReason.get() == null && !rangeUnsupported.get()) {
                                            runCatching { flushStage() }
                                        }
                                        pos = writePos
                                        if (!rangeUnsupported.get() && headerBadReason.get() == null && pos > beforeAttemptPos) {
                                            synchronized(metaLock) {
                                                saveResumeOffsets(metaFile, total, chunkCount, positions)
                                            }
                                        }
                                    }
                                    pos > end
                                }
                                } finally {
                                    cancelClose.dispose()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                currentCoroutineContext().ensureActive()
                                false
                            }
                            if (ok) break
                            if (rangeUnsupported.get()) break
                            synchronized(metaLock) { saveResumeOffsets(metaFile, total, chunkCount, positions) }
                            if (headerBadReason.get() != null) break

                            // 本轮有新字节进账则重置失败计数，否则按阶梯退避并踢掉僵尸连接
                            if (pos > beforeAttemptPos) {
                                consecutiveFails = 0
                            } else {
                                val delayMs = RETRY_DELAYS_MS[consecutiveFails.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
                                consecutiveFails++
                                NetClient.evictIdleConnections()
                                if (consecutiveFails < RETRY_DELAYS_MS.size) {
                                    delay(delayMs)
                                }
                            }
                        }

                        if (pos <= end) {
                            aborted.set(true)
                            return@async false
                        }
                    }
                    !aborted.get()
                }
            }

                    jobs.awaitAll().all { it }
                }
            } catch (e: CancellationException) {
                if (!rangeUnsupported.get() && headerBadReason.get() == null) {
                    synchronized(metaLock) {
                        saveResumeOffsets(metaFile, total, chunkCount, positions)
                    }
                }
                throw e
            }
            val bad = headerBadReason.get()
            if (bad == "M3U8") return@use ParallelOutcome.RedirectToHls
            if (bad != null) return@use ParallelOutcome.BadHeader(bad)
            if (allOk && headerChecked.get() && doneBytes.get() >= total) {
                ParallelOutcome.Ok
            } else {
                val unsupported = rangeUnsupported.get()
                if (!unsupported) {
                    synchronized(metaLock) { saveResumeOffsets(metaFile, total, chunkCount, positions) }
                }
                ParallelOutcome.RetryFallback(rangeUnsupported = unsupported)
            }
        }
        return if (outcome is ParallelOutcome.Ok) {
            if (out.exists()) runCatching { out.delete() }
            val renamed = partFile.renameTo(out)
            if (renamed) {
                runCatching { metaFile.delete() }
                ParallelOutcome.Ok
            } else {
                ParallelOutcome.RetryFallback()
            }
        } else {
            if (outcome is ParallelOutcome.RetryFallback && outcome.rangeUnsupported) {
                cleanupPart(out)
            }
            outcome
        }
    }

    private suspend fun downloadSingle(
        url: String,
        referer: String?,
        cookie: String?,
        outDir: File,
        baseName: String,
        onLog: (String) -> Unit,
        onProgress: (Float, Long, String?) -> Unit
    ): Result {
        // 保险清理：若存在并发分片残留的 .part.meta，一并清理对应的预分配 .part，不影响单连接自身续传逻辑
        outDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("$baseName.") && f.name.endsWith(".part.meta")) {
                val partName = f.name.removeSuffix(".meta")
                runCatching { File(outDir, partName).delete() }
                runCatching { f.delete() }
                runCatching { File(outDir, "${f.name}.tmp").delete() }
            }
        }
        val httpClient = NetClient.withTimeouts(20_000L, 30_000L)
        var outFile: File? = null
        var done = 0L
        var total = -1L
        val startedMs = System.currentTimeMillis()
        var lastEmit = 0L

        var consecutiveFails = 0
        while (consecutiveFails < RETRY_DELAYS_MS.size) {
            currentCoroutineContext().ensureActive()
            val beforeAttemptDone = done
            try {
                val reqBuilder = NetClient.browserRequest(url, referer = referer, cookie = cookie)
                if (done > 0L) reqBuilder.header("Range", "bytes=$done-")
                val response = NetClient.executeCancellable(reqBuilder.build(), httpClient)
                val cancelClose = currentCoroutineContext().job.invokeOnCancellation {
                    runCatching { response.close() }
                }
                try {
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        val msg = "直链返回 HTTP ${resp.code}（可能被防盗链挡了）"
                        onLog(msg)
                        outFile?.let { runCatching { it.delete() } }
                        return Result.Failed(msg)
                    }

                    val append = done > 0L && resp.code == 206
                    if (!append) done = 0L

                    val ctype = (resp.header("Content-Type") ?: "").lowercase(Locale.ROOT)
                    if (outFile == null) {
                        outFile = File(outDir, "$baseName.${extFor(ctype, url)}")
                    }
                    val contentLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    if (total <= 0L && contentLen > 0L) {
                        total = if (append) done + contentLen else contentLen
                    }

                    val body = resp.body ?: run {
                        outFile?.let { runCatching { it.delete() } }
                        return Result.Failed("直链返回空响应体")
                    }

                    var earlyReject: String? = null
                    var redirectedToHls = false
                    val buf = ByteArray(128 * 1024)
                    var first = !append

                    body.byteStream().use { ins ->
                        BufferedOutputStream(FileOutputStream(outFile!!, append), 256 * 1024).use { fos ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = if (first) {
                                    first = false
                                    var filled = 0
                                    while (filled < 64) {
                                        currentCoroutineContext().ensureActive()
                                        val r = ins.read(buf, filled, buf.size - filled)
                                        if (r <= 0) break
                                        filled += r
                                    }
                                    if (filled <= 0) break
                                    val h = buf.copyOf(minOf(filled, 64))
                                    val ascii = String(h, Charsets.ISO_8859_1)
                                    if (ascii.startsWith("#EXTM3U")) {
                                        redirectedToHls = true
                                        break
                                    }
                                    if (isTextual(h)) {
                                        earlyReject = "拿到的不是视频而是网页（已拦截）：${ascii.replace(Regex("\\s+"), " ").take(90)}"
                                        break
                                    }
                                    if (!looksLikeMedia(h)) {
                                        earlyReject = "文件头不认识（${hexOf(h, 12)}），按失败处理"
                                        break
                                    }
                                    filled
                                } else {
                                    ins.read(buf)
                                }
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                if (now - lastEmit > 350) {
                                    lastEmit = now
                                    val pct = if (total > 0) done * 100f / total else -1f
                                    val elapsedSec = maxOf(0.2, (now - startedMs) / 1000.0)
                                    val speed = maxOf(1.0, done / elapsedSec)
                                    val eta = if (total > 0) ((total - done) / speed).toLong().coerceAtLeast(0L) else -1L
                                    onProgress(
                                        pct, eta,
                                        "${humanSize(done)} / ${if (total > 0) humanSize(total) else "?"}"
                                    )
                                }
                            }
                        }
                    }

                    if (redirectedToHls) {
                        outFile?.let { runCatching { it.delete() } }
                        onLog("这个地址返回的是播放列表，改走 HLS")
                        return Result.RedirectToHls
                    }
                    if (earlyReject != null) {
                        outFile?.let { runCatching { it.delete() } }
                        onLog(earlyReject!!)
                        return Result.Failed(earlyReject!!)
                    }

                    val f = outFile!!
                    if (f.length() <= 0L) {
                        runCatching { f.delete() }
                        onLog("直链下下来是空文件")
                        return Result.Failed("直链下下来是空文件")
                    }
                    if (total > 0L && done < total) {
                        if (done > beforeAttemptDone) {
                            consecutiveFails = 0
                        } else {
                            consecutiveFails++
                        }
                        NetClient.evictIdleConnections()
                        if (consecutiveFails < RETRY_DELAYS_MS.size) {
                            delay(RETRY_DELAYS_MS[consecutiveFails.coerceAtMost(RETRY_DELAYS_MS.lastIndex)])
                            continue
                        }
                        runCatching { f.delete() }
                        val msg = "直链截断：已下 $done/$total"
                        onLog(msg)
                        return Result.Failed(msg)
                    }
                    onLog("直链下完（${humanSize(f.length())}）")
                    return Result.Success(f)
                }
                } finally {
                    cancelClose.dispose()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                currentCoroutineContext().ensureActive()
                NetClient.evictIdleConnections()
                if (done > beforeAttemptDone) {
                    consecutiveFails = 0
                } else {
                    consecutiveFails++
                }
                if (consecutiveFails < RETRY_DELAYS_MS.size && (done > 0L || consecutiveFails <= 2)) {
                    val delayMs = RETRY_DELAYS_MS[(consecutiveFails - 1).coerceIn(0, RETRY_DELAYS_MS.lastIndex)]
                    onLog("连接中断（已下 ${humanSize(done)}），${delayMs}ms 后自动续传…")
                    delay(delayMs)
                    continue
                }
                outFile?.let { runCatching { it.delete() } }
                val msg = "直链下载失败：${t.javaClass.simpleName}: ${t.message ?: ""}"
                onLog(msg)
                return Result.Failed(msg)
            }
        }
        outFile?.let { runCatching { it.delete() } }
        return Result.Failed("直链下载未完成")
    }

    internal fun isTextual(head: ByteArray): Boolean {
        var i = 0
        while (i < head.size && (head[i] == 0x20.toByte() || head[i] == 0x0A.toByte() ||
                head[i] == 0x0D.toByte() || head[i] == 0x09.toByte())
        ) i++
        if (i >= head.size) return true
        val c = head[i].toInt().toChar()
        return c == '<' || c == '{' || c == '[' || c == '#'
    }

    internal fun looksLikeMedia(head: ByteArray): Boolean {
        fun b(i: Int) = head[i].toInt() and 0xFF
        if (head.size < 4) return false
        if (b(0) == 0x1A && b(1) == 0x45 && b(2) == 0xDF && b(3) == 0xA3) return true // webm/mkv
        if (b(0) == 0x46 && b(1) == 0x4C && b(2) == 0x56) return true                  // FLV
        if (b(0) == 0x47) return true                                                  // MPEG-TS
        if (b(0) == 0x4F && b(1) == 0x67 && b(2) == 0x67 && b(3) == 0x53) return true   // OggS
        if (head.size >= 8 && b(4) == 0x66 && b(5) == 0x74 && b(6) == 0x79 && b(7) == 0x70) {
            return true                                                                // ftyp
        }
        return false
    }

    internal fun hexOf(head: ByteArray, n: Int): String =
        head.take(n).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    internal fun extFor(ctype: String, url: String): String {
        val p = url.lowercase(Locale.ROOT).substringBefore('?')
        return when {
            ctype.contains("webm") || p.endsWith(".webm") -> "webm"
            ctype.contains("quicktime") || p.endsWith(".mov") -> "mov"
            ctype.contains("matroska") || p.endsWith(".mkv") -> "mkv"
            else -> "mp4"
        }
    }

    private fun humanSize(bytes: Long): String = when {
        bytes < 1024 -> "${bytes} B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }
}
