package com.vidsave.app.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 独立于 DownloadService 的 HTTP/2 直链下载引擎（基于 [NetClient] / OkHttp 4.12）。
 *
 * 特性：
 * - 大于 2MB 且支持 Range 的直链自动启用 4~6 路并发分片拉取（共享 HTTP/2 连接池）
 * - 每路分片自带最多 3 次精确字节偏移断点重试，弱网断流不重头再来
 * - 单连接下载中断时，若服务端支持 Range 自动从已写字节续传
 * - 首包 64 字节魔数校验，拦截 HTML 跳转页并自动识别 `#EXTM3U` 转交 HLS
 */
object DirectDownloader {

    private const val RANGE_THRESHOLD_BYTES = 2L * 1024 * 1024
    private const val SIX_WORKER_THRESHOLD_BYTES = 4L * 1024 * 1024
    private const val WORKER_MAX_RETRIES = 3

    sealed class Result {
        data class Success(val file: File) : Result()
        object RedirectToHls : Result()
        data class Failed(val reason: String) : Result()
    }

    data class Meta(val total: Long, val acceptRanges: Boolean, val contentType: String)

    fun probeMeta(url: String, referer: String?, cookie: String?): Meta? {
        return try {
            val req = NetClient.browserRequest(url, referer = referer, cookie = cookie)
                .head()
                .build()
            NetClient.withTimeouts(8_000L, 8_000L).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                val ar = (resp.header("Accept-Ranges") ?: "").contains("bytes", ignoreCase = true)
                val ctype = (resp.header("Content-Type") ?: "").lowercase(Locale.ROOT)
                Meta(total, ar, ctype)
            }
        } catch (_: Throwable) {
            null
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
        val meta = probeMeta(url, referer, cookie)
        if (meta != null && meta.acceptRanges && meta.total >= rangeThresholdBytes) {
            val workers = if (meta.total >= SIX_WORKER_THRESHOLD_BYTES) 6 else 4
            val out = File(outDir, "$baseName.${extFor(meta.contentType, url)}")
            onLog("直链支持断点续传（${humanSize(meta.total)}），启用 $workers 路 HTTP/2 并发下载…")
            val parRes = runCatching {
                downloadParallel(url, referer, cookie, out, meta.total, workers, onProgress)
            }.getOrNull()
            when (parRes) {
                is ParallelOutcome.Ok -> {
                    onLog("直链并发下完（${humanSize(out.length())}）")
                    return Result.Success(out)
                }
                is ParallelOutcome.RedirectToHls -> {
                    runCatching { out.delete() }
                    return Result.RedirectToHls
                }
                is ParallelOutcome.BadHeader -> {
                    runCatching { out.delete() }
                    onLog(parRes.reason)
                    return Result.Failed(parRes.reason)
                }
                else -> {
                    runCatching { out.delete() }
                    onLog("并发分片未通过，自动回落单连接直链下载…")
                }
            }
        }

        return downloadSingle(url, referer, cookie, outDir, baseName, onLog, onProgress)
    }

    private sealed class ParallelOutcome {
        object Ok : ParallelOutcome()
        object RedirectToHls : ParallelOutcome()
        data class BadHeader(val reason: String) : ParallelOutcome()
        object RetryFallback : ParallelOutcome()
    }

    private suspend fun downloadParallel(
        url: String,
        referer: String?,
        cookie: String?,
        out: File,
        total: Long,
        workers: Int,
        onProgress: (Float, Long, String?) -> Unit
    ): ParallelOutcome = coroutineScope {
        val partSize = (total + workers - 1) / workers
        val doneBytes = AtomicLong(0L)
        val startedMs = System.currentTimeMillis()
        val lastEmitMs = AtomicLong(0L)
        val headerChecked = AtomicBoolean(false)
        val headerBadReason = AtomicReference<String?>(null)
        val httpClient = NetClient.withTimeouts(20_000L, 30_000L)

        RandomAccessFile(out, "rw").use { raf ->
            raf.setLength(total)
            val channel = raf.channel
            val jobs = (0 until workers).map { idx ->
                val start = idx * partSize
                val end = minOf(total - 1, start + partSize - 1)
                async(Dispatchers.IO) {
                    if (start > end) return@async true
                    var pos = start
                    var attempt = 0
                    val buf = ByteArray(128 * 1024)

                    while (pos <= end && attempt < WORKER_MAX_RETRIES && headerBadReason.get() == null) {
                        attempt++
                        val ok = try {
                            val req = NetClient.browserRequest(url, referer = referer, cookie = cookie)
                                .header("Range", "bytes=$pos-$end")
                                .build()
                            httpClient.newCall(req).execute().use { resp ->
                                if (resp.code != 206) return@use false
                                val ins = resp.body?.byteStream() ?: return@use false
                                var firstChunk = (idx == 0 && pos == 0L)
                                while (pos <= end && headerBadReason.get() == null) {
                                    val want = minOf(buf.size.toLong(), end - pos + 1).toInt()
                                    val n = ins.read(buf, 0, want)
                                    if (n <= 0) break
                                    if (firstChunk) {
                                        firstChunk = false
                                        val head = buf.copyOf(minOf(n, 64))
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
                                    val bb = ByteBuffer.wrap(buf, 0, n)
                                    while (bb.hasRemaining()) {
                                        pos += channel.write(bb, pos)
                                    }
                                    val done = doneBytes.addAndGet(n.toLong())
                                    val now = System.currentTimeMillis()
                                    val prev = lastEmitMs.get()
                                    if (now - prev > 350 && lastEmitMs.compareAndSet(prev, now)) {
                                        val elapsedSec = maxOf(0.2, (now - startedMs) / 1000.0)
                                        val speed = maxOf(1.0, done / elapsedSec)
                                        val eta = ((total - done) / speed).toLong().coerceAtLeast(0L)
                                        onProgress(done * 100f / total, eta, "${humanSize(done)} / ${humanSize(total)}")
                                    }
                                }
                                pos > end
                            }
                        } catch (_: Throwable) {
                            false
                        }
                        if (ok) break
                        if (headerBadReason.get() != null) break
                        if (attempt < WORKER_MAX_RETRIES) delay(250L * attempt)
                    }
                    pos > end
                }
            }

            val allOk = jobs.awaitAll().all { it }
            val bad = headerBadReason.get()
            when {
                bad == "M3U8" -> ParallelOutcome.RedirectToHls
                bad != null -> ParallelOutcome.BadHeader(bad)
                allOk && headerChecked.get() && doneBytes.get() >= total -> ParallelOutcome.Ok
                else -> ParallelOutcome.RetryFallback
            }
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
        val httpClient = NetClient.withTimeouts(20_000L, 30_000L)
        var outFile: File? = null
        var done = 0L
        var total = -1L
        val startedMs = System.currentTimeMillis()
        var lastEmit = 0L

        for (attempt in 1..2) {
            try {
                val reqBuilder = NetClient.browserRequest(url, referer = referer, cookie = cookie)
                if (done > 0L) reqBuilder.header("Range", "bytes=$done-")
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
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
                                val n = ins.read(buf)
                                if (n <= 0) break
                                if (first) {
                                    first = false
                                    val h = buf.copyOf(minOf(n, 64))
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
                                }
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
                    if (total > 0L && done < total && attempt == 1) {
                        delay(300)
                        continue
                    }
                    onLog("直链下完（${humanSize(f.length())}）")
                    return Result.Success(f)
                }
            } catch (t: Throwable) {
                if (attempt == 1 && done > 0L && total > 0L && done < total) {
                    onLog("连接中断（已下 ${humanSize(done)}），尝试断点续传…")
                    delay(350)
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
