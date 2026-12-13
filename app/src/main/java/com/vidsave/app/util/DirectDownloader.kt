package com.vidsave.app.util

import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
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
 * - **5 阶长退避重试 + 总尝试上限（24 次）**：本轮有新字节进账即重置连续失败计数，同时设总尝试上限防止慢速断流死循环；
 * - 首包 64 字节魔数校验，拦截 HTML 跳转页并自动识别 `#EXTM3U` 转交 HLS。
 */
object DirectDownloader {

    private const val RANGE_THRESHOLD_BYTES = 2L * 1024 * 1024
    private const val NO_SPACE_ERROR_MSG = "磁盘空间不足，无法继续写入"
    private const val WORK_STEALING_CHUNK_BYTES = 2L * 1024 * 1024
    private const val MAX_CHUNKS = 256
    private const val META_FLUSH_INTERVAL_BYTES = 6L * 1024 * 1024
    private const val META_FLUSH_INTERVAL_MS = 1_500L
    private const val WORKER_WRITE_STAGE_BYTES = 512 * 1024
    private const val MAX_TOTAL_ATTEMPTS = 24
    private val RETRY_DELAYS_MS = longArrayOf(600L, 1_500L, 3_000L, 5_000L, 8_000L)
    private val WHITESPACE_RE = Regex("\\s+")

    sealed class Result {
        data class Success(val file: File) : Result()
        object RedirectToHls : Result()
        data class Failed(val reason: String) : Result()
    }

    data class Meta(
        val total: Long,
        val acceptRanges: Boolean,
        val contentType: String,
        val etag: String? = null,
        val lastModified: String? = null
    )

    private sealed class ProbeResult {
        data class Ok(val meta: Meta) : ProbeResult()
        object RedirectToHls : ProbeResult()
        data class BadHeader(val reason: String) : ProbeResult()
        object None : ProbeResult()
    }

    private sealed class HeaderCheck {
        object Media : HeaderCheck()
        object Hls : HeaderCheck()
        data class Bad(val reason: String) : HeaderCheck()
    }

    private fun stripUtf8BomAndLeadingWhitespace(bytes: ByteArray): String {
        var start = 0
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            start = 3
        }
        while (start < bytes.size) {
            val b = bytes[start]
            if (b == 0x20.toByte() || b == 0x09.toByte() || b == 0x0A.toByte() || b == 0x0D.toByte()) {
                start++
            } else {
                break
            }
        }
        return if (start >= bytes.size) "" else String(bytes, start, bytes.size - start, Charsets.ISO_8859_1)
    }

    private fun classifyHeader(head: ByteArray, len: Int = head.size): HeaderCheck {
        val n = minOf(len, head.size, 64)
        if (n <= 0) return HeaderCheck.Media
        val slice = if (n == head.size) head else head.copyOf(n)
        val ascii = String(slice, Charsets.ISO_8859_1)
        val cleanAscii = stripUtf8BomAndLeadingWhitespace(slice)
        return when {
            cleanAscii.startsWith("#EXTM3U") -> HeaderCheck.Hls
            isTextual(slice) -> HeaderCheck.Bad(
                "拿到的不是视频而是网页（已拦截）：${ascii.replace(WHITESPACE_RE, " ").take(90)}"
            )
            !looksLikeMedia(slice) -> HeaderCheck.Bad("文件头不认识（${hexOf(slice, 12)}），按失败处理")
            else -> HeaderCheck.Media
        }
    }

    internal fun parseContentRangeTotal(contentRange: String?): Long {
        if (contentRange.isNullOrBlank()) return -1L
        val slash = contentRange.lastIndexOf('/')
        if (slash < 0 || slash >= contentRange.length - 1) return -1L
        return contentRange.substring(slash + 1).trim().toLongOrNull() ?: -1L
    }

    /** 解析 `Content-Range: bytes <start>-<end>/<total>` 的 `[start, end]` 闭区间；缺失或格式非法返回 null */
    internal fun parseContentRangeBounds(contentRange: String?): Pair<Long, Long>? {
        if (contentRange.isNullOrBlank()) return null
        val trimmed = contentRange.trim()
        if (!trimmed.startsWith("bytes ", ignoreCase = true)) return null
        val rangePart = trimmed.substring(6).trim().substringBefore('/')
        val dash = rangePart.indexOf('-')
        if (dash <= 0) return null
        val start = rangePart.substring(0, dash).trim().toLongOrNull() ?: return null
        val end = rangePart.substring(dash + 1).trim().toLongOrNull() ?: return null
        if (start < 0L || end < start) return null
        return start to end
    }

    /** 解析 `Content-Range: bytes <start>-<end>/<total>` 的起始偏移；缺失或格式非法返回 -1L */
    internal fun parseContentRangeStart(contentRange: String?): Long =
        parseContentRangeBounds(contentRange)?.first ?: -1L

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
            NetClient.useCancellable(req, probeClient) { resp ->
                if (!resp.isSuccessful) {
                    null
                } else {
                    val total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val ar = (resp.header("Accept-Ranges") ?: "").contains("bytes", ignoreCase = true)
                    val ctype = (resp.header("Content-Type") ?: "").lowercase(Locale.ROOT)
                    val etag = sanitizeMetaHeader(resp.header("ETag"))
                    val lastMod = sanitizeMetaHeader(resp.header("Last-Modified"))
                    Meta(total, ar, ctype, etag, lastMod)
                }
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
            NetClient.useCancellable(rangeReq, probeClient) { resp ->
                if (!resp.isSuccessful) return ProbeResult.None
                val ctype = (resp.header("Content-Type") ?: "").lowercase(Locale.ROOT)
                val etag = sanitizeMetaHeader(resp.header("ETag"))
                val lastMod = sanitizeMetaHeader(resp.header("Last-Modified"))
                if (resp.code == 206) {
                    val total = parseContentRangeTotal(resp.header("Content-Range"))
                    if (total > 0L) {
                        return ProbeResult.Ok(Meta(total, true, ctype, etag, lastMod))
                    }
                    return ProbeResult.None
                }
                // 服务端忽略 Range 返回 200：顺手校验前 64 字节，命中播放列表或拦截页直接早停
                val body = resp.body
                if (body != null) {
                    val head = body.byteStream().use { readHeadBytes(it, 64) }
                    if (head.isNotEmpty()) {
                        when (val chk = classifyHeader(head, head.size)) {
                            HeaderCheck.Hls -> return ProbeResult.RedirectToHls
                            is HeaderCheck.Bad -> return ProbeResult.BadHeader(chk.reason)
                            HeaderCheck.Media -> Unit
                        }
                    }
                }
                val total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                val ar = (resp.header("Accept-Ranges") ?: "").contains("bytes", ignoreCase = true)
                ProbeResult.Ok(Meta(total, ar, ctype, etag, lastMod))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            ProbeResult.None
        }
    }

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
            onLog("直链支持断点续传（${FormatUtil.humanSize(meta.total)}），启用 $workers 路动态抢单并发（${chunkCount} 块）…")
            val parRes = try {
                downloadParallel(
                    url, referer, cookie, out, meta.total, chunkSize, chunkCount, workers,
                    meta.etag, meta.lastModified, onLog, onProgress
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (isNoSpaceError(t)) ParallelOutcome.NoSpace else null
            }
            when (parRes) {
                is ParallelOutcome.Ok -> {
                    onLog("直链并发下完（${FormatUtil.humanSize(out.length())}）")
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
                is ParallelOutcome.NoSpace -> {
                    onLog(NO_SPACE_ERROR_MSG)
                    return Result.Failed(NO_SPACE_ERROR_MSG)
                }
                is ParallelOutcome.RetryFallback -> {
                    if (parRes.rangeUnsupported) {
                        cleanupPart(out)
                        runCatching { out.delete() }
                        onLog("服务端不支持 Range 分片，自动回落单连接直链下载…")
                    } else {
                        // 弱网耗尽重试：严格保留 .part / .part.meta 断点文件，禁止进入 downloadSingle 清空进度
                        val msg = "直链并发分片耗尽重试，已保留断点进度，网络恢复后可续传"
                        onLog(msg)
                        return Result.Failed(msg)
                    }
                }
                else -> {
                    val msg = "直链并发分片异常中断，已保留断点进度，网络恢复后可续传"
                    onLog(msg)
                    return Result.Failed(msg)
                }
            }
        }

        return downloadSingle(url, referer, cookie, outDir, baseName, onLog, onProgress, initialMeta = meta)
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

    private fun sanitizeMetaHeader(raw: String?): String? =
        raw?.replace("|", "")?.replace("\r", "")?.replace("\n", "")?.trim()?.takeIf { it.isNotEmpty() }

    /** 按 RFC 7233 选取 If-Range 校验头：优先强 ETag（排除弱校验 W/），否则回退 Last-Modified */
    internal fun selectIfRangeValidator(etag: String?, lastModified: String?): String? {
        val strongEtag = etag?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/", ignoreCase = true) }
        if (strongEtag != null) return strongEtag
        return lastModified?.trim()?.takeIf { it.isNotEmpty() }
    }

    internal fun isStrongValidatorConflict(
        savedEtag: String?,
        currentEtag: String?,
        savedLastModified: String?,
        currentLastModified: String?
    ): Boolean {
        val strongSavedEtag = savedEtag?.takeIf { !it.startsWith("W/", ignoreCase = true) }
        val strongCurrentEtag = currentEtag?.takeIf { !it.startsWith("W/", ignoreCase = true) }
        if (strongSavedEtag != null && strongCurrentEtag != null && strongSavedEtag != strongCurrentEtag) {
            return true
        }
        if (savedLastModified != null && currentLastModified != null && savedLastModified != currentLastModified) {
            return true
        }
        return false
    }

    private data class ResumeLoadResult(
        val offsets: LongArray? = null,
        val validatorChanged: Boolean = false
    )

    private fun loadResumeOffsets(
        metaFile: File,
        partFile: File,
        total: Long,
        chunkCount: Int,
        etag: String?,
        lastModified: String?
    ): ResumeLoadResult {
        if (!metaFile.isFile || !partFile.isFile || partFile.length() != total) return ResumeLoadResult()
        return runCatching {
            val raw = metaFile.readText(Charsets.UTF_8).trim()
            val parts = raw.split('|')
            val validFormat = parts.size == 3 || parts.size == 5 || (parts.size == 6 && parts[5].trim() == "parallel")
            if (!validFormat) return@runCatching ResumeLoadResult()
            if (parts[0].toLong() != total || parts[1].toInt() != chunkCount) return@runCatching ResumeLoadResult()
            if (parts.size >= 5) {
                val savedEtag = parts[3].trim().takeIf { it.isNotEmpty() }
                val savedLastMod = parts[4].trim().takeIf { it.isNotEmpty() }
                if (isStrongValidatorConflict(savedEtag, etag, savedLastMod, lastModified)) {
                    return@runCatching ResumeLoadResult(offsets = null, validatorChanged = true)
                }
            }
            val segs = parts[2].split(';')
            if (segs.size != chunkCount) return@runCatching ResumeLoadResult()
            val arr = LongArray(chunkCount)
            for (i in 0 until chunkCount) {
                arr[i] = segs[i].toLong()
            }
            ResumeLoadResult(offsets = arr, validatorChanged = false)
        }.getOrDefault(ResumeLoadResult())
    }

    private fun saveResumeOffsets(
        metaFile: File,
        total: Long,
        chunkCount: Int,
        positions: AtomicLongArray,
        etag: String?,
        lastModified: String?
    ) {
        runCatching {
            val sb = StringBuilder(chunkCount * 12 + 96)
            sb.append(total).append('|').append(chunkCount).append('|')
            for (i in 0 until chunkCount) {
                if (i > 0) sb.append(';')
                sb.append(positions.get(i))
            }
            sb.append('|').append(etag.orEmpty()).append('|').append(lastModified.orEmpty()).append("|parallel")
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
        object NoSpace : ParallelOutcome()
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
        etag: String?,
        lastModified: String?,
        onLog: (String) -> Unit,
        onProgress: (Float, Long, String?) -> Unit
    ): ParallelOutcome {
        val partFile = partFileOf(out)
        val metaFile = metaFileOf(out)

        val starts = LongArray(chunkCount) { idx -> idx.toLong() * chunkSize }
        val ends = LongArray(chunkCount) { idx -> minOf(total - 1, starts[idx] + chunkSize - 1) }

        val loaded = loadResumeOffsets(metaFile, partFile, total, chunkCount, etag, lastModified)
        if (loaded.validatorChanged) {
            onLog("检测到远端文件校验值已变更（ETag/Last-Modified 不一致），重置断点重新下载…")
            cleanupPart(out)
        }
        val resumed = loaded.offsets
        val positions = AtomicLongArray(chunkCount)
        var initialDone = 0L
        for (i in 0 until chunkCount) {
            val defaultStart = starts[i]
            val p = if (resumed != null && resumed[i] in defaultStart..(ends[i] + 1)) resumed[i] else defaultStart
            positions.set(i, p)
            if (p > defaultStart) initialDone += (p - defaultStart)
        }
        if (initialDone > 0L) {
            onLog("检测到断点进度（已完成 ${FormatUtil.humanSize(initialDone)} / ${FormatUtil.humanSize(total)}），继续续传…")
        }

        val doneBytes = AtomicLong(initialDone)
        val lastMetaSavedBytes = AtomicLong(initialDone)
        val lastMetaSavedMs = AtomicLong(System.currentTimeMillis())
        val startedMs = System.currentTimeMillis()
        val lastEmitMs = AtomicLong(0L)
        val headerChecked = AtomicBoolean(positions.get(0) > 0L)
        val headerBadReason = AtomicReference<String?>(null)
        val rangeUnsupported = AtomicBoolean(false)
        val noSpace = AtomicBoolean(false)
        val aborted = AtomicBoolean(false)
        val nextChunk = AtomicInteger(0)
        val metaLock = Any()
        val httpClient = NetClient.withHttp1Timeouts(20_000L, 30_000L)
        val ifRangeValue = selectIfRangeValidator(etag, lastModified)
        val hadValidResume = resumed != null

        // 并发预分配前先落盘带模式标记的 .part.meta，防止崩溃或异常退出后单连接误把并发预分配 .part 当连续断点追加
        out.parentFile?.mkdirs()
        saveResumeOffsets(metaFile, total, chunkCount, positions, etag, lastModified)

        var preallocInProgress = true
        val outcome = try {
        RandomAccessFile(partFile, "rw").use { raf ->
            if (raf.length() != total) raf.setLength(total)
            preallocInProgress = false
            val channel = raf.channel
            val allOk = try {
                coroutineScope {
                    val jobs = (0 until workers).map {
                        async(Dispatchers.IO) {
                            // 每路复用 512KB 写聚合缓冲：把高频小包 TCP 读聚合后一次性 pwrite64 落盘
                            val stageBuf = ByteArray(WORKER_WRITE_STAGE_BYTES)
                            while (!aborted.get() && headerBadReason.get() == null) {
                                currentCoroutineContext().ensureActive()
                                val idx = nextChunk.getAndIncrement()
                                if (idx >= chunkCount) break

                                val end = ends[idx]
                                var pos = positions.get(idx)
                                if (pos > end) continue

                                var consecutiveFails = 0
                                var totalAttempts = 0
                                while (pos <= end &&
                                    consecutiveFails < RETRY_DELAYS_MS.size &&
                                    totalAttempts < MAX_TOTAL_ATTEMPTS &&
                                    !aborted.get() &&
                                    headerBadReason.get() == null
                                ) {
                                    currentCoroutineContext().ensureActive()
                                    totalAttempts++
                                    val beforeAttemptPos = pos
                                    val ok = try {
                                        val reqBuilder = NetClient.browserRequest(url, referer = referer, cookie = cookie)
                                            .header("Range", "bytes=$pos-$end")
                                        if (ifRangeValue != null) {
                                            reqBuilder.header("If-Range", ifRangeValue)
                                        }
                                        if (consecutiveFails > 0) {
                                            reqBuilder.header("Connection", "close")
                                        }
                                        val req = reqBuilder.build()
                                        NetClient.useCancellable(req, httpClient) { resp ->
                                            if (resp.code == 200) {
                                                // 服务端忽略 Range 或 If-Range 校验不匹配返回 200：立即中止并发并回落单连接
                                                rangeUnsupported.set(true)
                                                aborted.set(true)
                                                return@useCancellable false
                                            }
                                            if (resp.code != 206) return@useCancellable false
                                            // 严格校验 206 响应的 Content-Range 起始偏移与总长度
                                            val crHeader = resp.header("Content-Range")
                                            val crStart = parseContentRangeStart(crHeader)
                                            if (crStart != pos) return@useCancellable false
                                            val crTotal = parseContentRangeTotal(crHeader)
                                            if (crTotal <= 0L || crTotal != total) return@useCancellable false

                                            val ins = resp.body?.byteStream() ?: return@useCancellable false
                                            var firstChunk = (idx == 0 && pos == 0L)
                                            var staged = 0
                                            var writePos = pos

                                            fun flushStage() {
                                                if (staged <= 0) return
                                                val toFlush = staged
                                                val bb = ByteBuffer.wrap(stageBuf, 0, toFlush)
                                                var p = writePos
                                                while (bb.hasRemaining()) {
                                                    p += channel.write(bb, p)
                                                }
                                                writePos = p
                                                positions.set(idx, writePos)
                                                staged = 0
                                                val done = doneBytes.addAndGet(toFlush.toLong())
                                                val now = System.currentTimeMillis()
                                                val prevSaved = lastMetaSavedBytes.get()
                                                val prevSavedMs = lastMetaSavedMs.get()
                                                if (done - prevSaved >= META_FLUSH_INTERVAL_BYTES &&
                                                    now - prevSavedMs >= META_FLUSH_INTERVAL_MS &&
                                                    lastMetaSavedMs.compareAndSet(prevSavedMs, now)
                                                ) {
                                                    lastMetaSavedBytes.set(done)
                                                    synchronized(metaLock) {
                                                        saveResumeOffsets(metaFile, total, chunkCount, positions, etag, lastModified)
                                                    }
                                                }
                                                val prev = lastEmitMs.get()
                                                if (now - prev > 350 && lastEmitMs.compareAndSet(prev, now)) {
                                                    val elapsedSec = maxOf(0.2, (now - startedMs) / 1000.0)
                                                    val delta = maxOf(1L, done - initialDone)
                                                    val speed = maxOf(1.0, delta / elapsedSec)
                                                    val eta = ((total - done) / speed).toLong().coerceAtLeast(0L)
                                                    onProgress(done * 100f / total, eta, "${FormatUtil.humanSize(done)} / ${FormatUtil.humanSize(total)}")
                                                }
                                            }

                                            fun verifyFirstHeader(): Boolean {
                                                firstChunk = false
                                                when (val chk = classifyHeader(stageBuf, staged)) {
                                                    HeaderCheck.Hls -> headerBadReason.compareAndSet(null, "M3U8")
                                                    is HeaderCheck.Bad -> headerBadReason.compareAndSet(null, chk.reason)
                                                    HeaderCheck.Media -> Unit
                                                }
                                                headerChecked.set(true)
                                                return headerBadReason.get() == null
                                            }

                                            try {
                                                while (pos <= end && !aborted.get() && headerBadReason.get() == null) {
                                                    currentCoroutineContext().ensureActive()
                                                    val space = stageBuf.size - staged
                                                    val want = minOf(space.toLong(), end - pos + 1).toInt()
                                                    val n = ins.read(stageBuf, staged, want)
                                                    if (n <= 0) {
                                                        break
                                                    }
                                                    staged += n
                                                    pos += n
                                                    if (firstChunk && (staged >= 64 || pos > end) && !verifyFirstHeader()) return@useCancellable false
                                                    if (!firstChunk && (staged >= stageBuf.size || pos > end)) {
                                                        flushStage()
                                                    }
                                                }
                                            } finally {
                                                // Chunk 0 未读满 64 字节即断流时禁止将未校验首包落盘，保持 positions[0] = 0L 供重连重新校验
                                                if (!firstChunk && headerBadReason.get() == null && !rangeUnsupported.get() && !noSpace.get()) {
                                                    runCatching { flushStage() }.onFailure { err ->
                                                        if (isNoSpaceError(err)) {
                                                            noSpace.set(true)
                                                            aborted.set(true)
                                                        }
                                                    }
                                                }
                                                pos = writePos
                                                if (!rangeUnsupported.get() && !noSpace.get() && headerBadReason.get() == null && pos > beforeAttemptPos) {
                                                    synchronized(metaLock) {
                                                        saveResumeOffsets(metaFile, total, chunkCount, positions, etag, lastModified)
                                                    }
                                                }
                                            }
                                            pos > end
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (t: Throwable) {
                                        currentCoroutineContext().ensureActive()
                                        if (isNoSpaceError(t)) {
                                            noSpace.set(true)
                                            aborted.set(true)
                                            return@async false
                                        }
                                        false
                                    }
                                    if (ok) break
                                    if (noSpace.get()) break
                                    if (rangeUnsupported.get()) break
                                    synchronized(metaLock) { saveResumeOffsets(metaFile, total, chunkCount, positions, etag, lastModified) }
                                    if (headerBadReason.get() != null) break

                                    // 本轮有新字节进账则重置连续失败计数（但仍受 totalAttempts < MAX_TOTAL_ATTEMPTS 约束）
                                    if (pos > beforeAttemptPos) {
                                        consecutiveFails = 0
                                    } else {
                                        val delayMs = RETRY_DELAYS_MS[consecutiveFails.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
                                        consecutiveFails++
                                        if (consecutiveFails < RETRY_DELAYS_MS.size && totalAttempts < MAX_TOTAL_ATTEMPTS) {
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
                        saveResumeOffsets(metaFile, total, chunkCount, positions, etag, lastModified)
                    }
                }
                throw e
            }
            val bad = headerBadReason.get()
            if (bad == "M3U8") return@use ParallelOutcome.RedirectToHls
            if (bad != null) return@use ParallelOutcome.BadHeader(bad)
            if (noSpace.get()) return@use ParallelOutcome.NoSpace
            if (allOk && headerChecked.get() && doneBytes.get() >= total) {
                ParallelOutcome.Ok
            } else {
                val unsupported = rangeUnsupported.get()
                if (!unsupported) {
                    synchronized(metaLock) { saveResumeOffsets(metaFile, total, chunkCount, positions, etag, lastModified) }
                }
                ParallelOutcome.RetryFallback(rangeUnsupported = unsupported)
            }
        }
        } catch (t: Throwable) {
            if (preallocInProgress && !hadValidResume) {
                // setLength(total) 预分配失败（如 ENOSPC / IOException）：立即清理未就绪的全零 .part 与 .part.meta
                cleanupPart(out)
            }
            if (t is CancellationException) throw t
            if (isNoSpaceError(t)) return ParallelOutcome.NoSpace
            throw t
        }
        return if (outcome is ParallelOutcome.Ok) {
            if (out.exists()) runCatching { out.delete() }
            val renamed = partFile.renameTo(out)
            if (renamed) {
                runCatching { metaFile.delete() }
                ParallelOutcome.Ok
            } else {
                ParallelOutcome.RetryFallback(rangeUnsupported = false)
            }
        } else {
            if (outcome is ParallelOutcome.RetryFallback && outcome.rangeUnsupported) {
                cleanupPart(out)
            }
            outcome
        }
    }

    /** 判定孤立 .part 是否疑似未完成的并发全零预分配或损坏文件，禁止单连接在其末尾盲目追加 */
    private fun isZeroFilledOrInvalidPartHead(partFile: File): Boolean {
        val len = partFile.length()
        if (len <= 0L) return true
        val head = runCatching {
            partFile.inputStream().use { readHeadBytes(it, 64) }
        }.getOrNull() ?: return true
        if (head.isEmpty() || head.all { it == 0.toByte() }) return true
        if (head.size >= 8 && !looksLikeMedia(head)) return true
        return false
    }

    private suspend fun downloadSingle(
        url: String,
        referer: String?,
        cookie: String?,
        outDir: File,
        baseName: String,
        onLog: (String) -> Unit,
        onProgress: (Float, Long, String?) -> Unit,
        initialMeta: Meta? = null
    ): Result {
        // 保险清理：若存在并发分片残留的 .part.meta 或 .part.meta.tmp，一并清理对应的预分配 .part，不影响单连接自身续传逻辑
        outDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("$baseName.") &&
                (f.name.endsWith(".part.meta") || f.name.endsWith(".part.meta.tmp"))
            ) {
                val partName = f.name.removeSuffix(".tmp").removeSuffix(".meta")
                runCatching { File(outDir, partName).delete() }
                runCatching { File(outDir, "$partName.meta").delete() }
                runCatching { File(outDir, "$partName.meta.tmp").delete() }
            }
        }

        // 若存在上次单连接中断留下的 .part 文件，校验文件头非全零/非并发预分配残留后再恢复断点偏移
        var existingPart = outDir.listFiles()?.firstOrNull { f ->
            f.isFile &&
                f.name.startsWith("$baseName.") &&
                f.name.endsWith(".part") &&
                f.length() > 0L &&
                !File(outDir, "${f.name}.meta").exists() &&
                !File(outDir, "${f.name}.meta.tmp").exists()
        }
        if (existingPart != null && isZeroFilledOrInvalidPartHead(existingPart)) {
            onLog("检测到未完成并发预分配或全零损坏的 .part 文件，已清理并重新下载…")
            runCatching { existingPart.delete() }
            existingPart = null
        }

        val httpClient = NetClient.withTimeouts(20_000L, 30_000L)
        var outFile: File? = existingPart?.let { File(outDir, it.name.removeSuffix(".part")) }
        var partFile: File? = existingPart
        var done = existingPart?.length() ?: 0L
        var total = if (done > 0L && initialMeta != null && initialMeta.total > 0L) initialMeta.total else -1L
        var currentEtag: String? = initialMeta?.etag
        var currentLastModified: String? = initialMeta?.lastModified
        val startedMs = System.currentTimeMillis()
        var lastEmit = 0L

        if (done > 0L) {
            onLog("检测到单连接断点（已下 ${FormatUtil.humanSize(done)}），尝试续传…")
        }

        var consecutiveFails = 0
        var totalAttempts = 0
        while (consecutiveFails < RETRY_DELAYS_MS.size && totalAttempts < MAX_TOTAL_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            totalAttempts++
            val beforeAttemptDone = done
            try {
                val reqBuilder = NetClient.browserRequest(url, referer = referer, cookie = cookie)
                if (done > 0L) {
                    reqBuilder.header("Range", "bytes=$done-")
                    selectIfRangeValidator(currentEtag, currentLastModified)?.let {
                        reqBuilder.header("If-Range", it)
                    }
                }
                NetClient.useCancellable(reqBuilder.build(), httpClient) { resp ->
                    if (resp.code == 416 && done > 0L) {
                        // 本地 .part 偏移超出服务端文件长度，重置从头下载
                        partFile?.let { runCatching { it.delete() } }
                        done = 0L
                        total = -1L
                        consecutiveFails++
                        return@useCancellable
                    }
                        if (!resp.isSuccessful) {
                            val msg = "直链返回 HTTP ${resp.code}（可能被防盗链挡了）"
                            onLog(msg)
                            if (done == 0L) {
                                partFile?.let { runCatching { it.delete() } }
                            }
                            return Result.Failed(msg)
                        }

                        val crHeader = resp.header("Content-Range")
                        val append = if (done > 0L && resp.code == 206) {
                            val crStart = parseContentRangeStart(crHeader)
                            if (crStart != done) {
                                throw IOException("单连接 206 Content-Range 起始偏移不匹配（期望 $done，实际 $crStart）")
                            }
                            val crTotal = parseContentRangeTotal(crHeader)
                            if (total > 0L && (crTotal <= 0L || crTotal != total)) {
                                val expectedTotal = total
                                partFile?.let { runCatching { it.delete() } }
                                done = 0L
                                total = -1L
                                throw IOException("单连接 206 Content-Range 总长度不匹配（期望 $expectedTotal，实际 $crTotal）")
                            }
                            true
                        } else {
                            false
                        }
                        if (!append) {
                            done = 0L
                            total = -1L
                        }
                        val respEtag = sanitizeMetaHeader(resp.header("ETag"))
                        val respLastMod = sanitizeMetaHeader(resp.header("Last-Modified"))
                        if (!append) {
                            currentEtag = respEtag
                            currentLastModified = respLastMod
                        } else {
                            if (currentEtag == null) currentEtag = respEtag
                            if (currentLastModified == null) currentLastModified = respLastMod
                        }

                        val ctype = (resp.header("Content-Type") ?: "").lowercase(Locale.ROOT)
                        if (outFile == null || partFile == null) {
                            val dst = File(outDir, "$baseName.${extFor(ctype, url)}")
                            outFile = dst
                            partFile = partFileOf(dst)
                        }
                        val pf = partFile!!
                        val contentLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        if (append) {
                            val crTotal = parseContentRangeTotal(resp.header("Content-Range"))
                            if (crTotal > 0L) {
                                total = crTotal
                            } else if (total <= 0L && contentLen > 0L) {
                                total = done + contentLen
                            }
                        } else if (contentLen > 0L) {
                            total = contentLen
                        }

                        val body = resp.body ?: run {
                            if (done == 0L) runCatching { pf.delete() }
                            return Result.Failed("直链返回空响应体")
                        }

                        var earlyReject: String? = null
                        var redirectedToHls = false
                        val buf = ByteArray(128 * 1024)
                        var first = !append

                        body.byteStream().use { ins ->
                            BufferedOutputStream(FileOutputStream(pf, append), 256 * 1024).use { fos ->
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
                                        when (val chk = classifyHeader(buf, filled)) {
                                            HeaderCheck.Hls -> {
                                                redirectedToHls = true
                                                break
                                            }
                                            is HeaderCheck.Bad -> {
                                                earlyReject = chk.reason
                                                break
                                            }
                                            HeaderCheck.Media -> Unit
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
                                            "${FormatUtil.humanSize(done)} / ${if (total > 0) FormatUtil.humanSize(total) else "?"}"
                                        )
                                    }
                                }
                            }
                        }

                        if (redirectedToHls) {
                            runCatching { pf.delete() }
                            onLog("这个地址返回的是播放列表，改走 HLS")
                            return Result.RedirectToHls
                        }
                        if (earlyReject != null) {
                            runCatching { pf.delete() }
                            onLog(earlyReject!!)
                            return Result.Failed(earlyReject!!)
                        }

                        if (pf.length() <= 0L) {
                            runCatching { pf.delete() }
                            onLog("直链下下来是空文件")
                            return Result.Failed("直链下下来是空文件")
                        }
                        if (total > 0L && done < total) {
                            if (done > beforeAttemptDone) {
                                consecutiveFails = 0
                            } else {
                                consecutiveFails++
                            }
                        if (consecutiveFails < RETRY_DELAYS_MS.size && totalAttempts < MAX_TOTAL_ATTEMPTS) {
                            delay(RETRY_DELAYS_MS[consecutiveFails.coerceAtMost(RETRY_DELAYS_MS.lastIndex)])
                            return@useCancellable
                        }
                        val msg = "直链截断：已下 $done/$total（已保留 .part 断点）"
                        onLog(msg)
                        return Result.Failed(msg)
                    }

                    val dst = outFile!!
                    if (dst.exists()) runCatching { dst.delete() }
                    if (!pf.renameTo(dst)) {
                        val msg = "直链落盘重命名失败"
                        onLog(msg)
                        return Result.Failed(msg)
                    }
                    onLog("直链下完（${FormatUtil.humanSize(dst.length())}）")
                    return Result.Success(dst)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                currentCoroutineContext().ensureActive()
                if (isNoSpaceError(t)) {
                    onLog(NO_SPACE_ERROR_MSG)
                    return Result.Failed(NO_SPACE_ERROR_MSG)
                }
                done = partFile?.takeIf { it.isFile }?.length() ?: 0L
                if (done > beforeAttemptDone) {
                    consecutiveFails = 0
                } else {
                    consecutiveFails++
                }
                if (consecutiveFails < RETRY_DELAYS_MS.size &&
                    totalAttempts < MAX_TOTAL_ATTEMPTS &&
                    (done > 0L || consecutiveFails <= 2)
                ) {
                    val delayMs = RETRY_DELAYS_MS[(consecutiveFails - 1).coerceIn(0, RETRY_DELAYS_MS.lastIndex)]
                    onLog("连接中断（已下 ${FormatUtil.humanSize(done)}），${delayMs}ms 后自动续传…")
                    delay(delayMs)
                    continue
                }
                if (done == 0L) {
                    partFile?.let { runCatching { it.delete() } }
                }
                val msg = "直链下载失败：${t.javaClass.simpleName}: ${t.message ?: ""}"
                onLog(msg)
                return Result.Failed(msg)
            }
        }
        if (done == 0L) {
            partFile?.let { runCatching { it.delete() } }
        }
        return Result.Failed("直链下载未完成（已达最大尝试次数上限）")
    }

    internal fun isNoSpaceMessage(msg: String?): Boolean =
        !msg.isNullOrBlank() && (
            msg.contains("ENOSPC", ignoreCase = true) ||
            msg.contains("No space left on device", ignoreCase = true) ||
            msg.contains("磁盘空间不足")
        )

    internal fun isNoSpaceError(t: Throwable): Boolean {
        val queue = ArrayDeque<Throwable>()
        val seen = HashSet<Throwable>(8)
        queue.addLast(t)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!seen.add(cur)) continue
            if (cur is ErrnoException && cur.errno == OsConstants.ENOSPC) return true
            if (isNoSpaceMessage(cur.message)) return true
            cur.cause?.let { queue.addLast(it) }
            cur.suppressed.forEach { queue.addLast(it) }
        }
        return false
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

    private fun isPrintableAsciiText(head: ByteArray): Boolean {
        val limit = minOf(head.size, 64)
        if (limit == 0) return false
        for (i in 0 until limit) {
            val v = head[i].toInt() and 0xFF
            val ok = (v in 0x20..0x7E) || v == 0x09 || v == 0x0A || v == 0x0D
            if (!ok) return false
        }
        return true
    }

    internal fun looksLikeMedia(head: ByteArray): Boolean {
        fun b(i: Int) = head[i].toInt() and 0xFF
        if (head.size < 4) return false
        if (b(0) == 0x1A && b(1) == 0x45 && b(2) == 0xDF && b(3) == 0xA3) return true // webm/mkv
        if (b(0) == 0x46 && b(1) == 0x4C && b(2) == 0x56) return true                  // FLV
        if (b(0) == 0x47) {                                                            // MPEG-TS
            val isGif = b(1) == 0x49 && b(2) == 0x46 && b(3) == 0x38                   // GIF87a / GIF89a
            val teiClear = (b(1) and 0x80) == 0
            val afcValid = (b(3) and 0x30) != 0
            val nextSyncOk = head.size < 189 || b(188) == 0x47
            if (!isGif && teiClear && afcValid && nextSyncOk && !isPrintableAsciiText(head)) {
                return true
            }
        }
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


}
