package com.vidsave.app.util

import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque
import kotlin.math.abs

/**
 * 不用 ffmpeg 的合流器 / 重封装器：
 * - [mux]：把「只有画面」的 mp4 和「只有声音」的 m4a 拼成一个 mp4；
 * - [remuxToMp4]：把 HLS 下来的 MPEG-TS / fMP4 重封装成通用 mp4。
 *
 * 4.5.0 增强：
 * - 引入 [PtsNormalizer]：统一将非零起始 PTS 归零对齐，修复异源时间基不连续时的净偏移计算，
 *   自动修复 `#EXT-X-DISCONTINUITY` 导致的 PTS 回退/巨幅跳变与 B 帧倒退，并强制音频轨严格单调递增；
 * - 样本拷贝循环支持 `isCancelled` 协作取消（及时抛出 [CancellationException] 并清理未完成输出）；
 * - 帧缓冲区支持 4MB → 32MB 按需动态扩容，防止 4K 高码率 IDR 帧触发容量不足崩溃；
 * - 校验视频帧与关键帧写出数量，防止输出无法播放的空壳 mp4。
 */
object Mp4Mux {

    private const val TAG = "VidSave"
    private const val BUF_SIZE = 4 shl 20
    private const val MAX_BUF_SIZE = 32 shl 20
    private const val PRE_SCAN_FRAMES = 30
    private const val PRE_SCAN_MAX_BYTES = 16L * 1024L * 1024L
    private const val REMUX_PRE_SCAN_MAX_FRAMES = 120
    private const val REMUX_PRE_SCAN_MIN_BOTH_FRAMES = 30
    private const val REMUX_PRE_SCAN_MAX_BYTES = 12 * 1024 * 1024

    /**
     * 按需动态扩容的堆外直接缓冲区（起始 4MB，遇 >4MB 4K IDR 帧自动倍增至上限 32MB）。
     * 封装结束即随局部引用释放，避免在 IO 线程池中永久滞留堆外内存。
     */
    internal class GrowableDirectBuf(initialCapacity: Int = BUF_SIZE) {
        var buf: ByteBuffer = ByteBuffer.allocateDirect(initialCapacity)
            private set

        private fun ensureCapacity(needed: Int) {
            if (needed <= buf.capacity()) return
            if (needed > MAX_BUF_SIZE) {
                throw IllegalStateException("单帧体积 ${needed}B 超过缓冲区上限 ${MAX_BUF_SIZE}B")
            }
            var nextCap = buf.capacity()
            while (nextCap < needed && nextCap < MAX_BUF_SIZE) {
                nextCap = minOf(MAX_BUF_SIZE, nextCap * 2)
            }
            buf = ByteBuffer.allocateDirect(nextCap)
        }

        fun readSample(ex: MediaExtractor): Int {
            val hintSize = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { ex.sampleSize }.getOrDefault(-1L)
            } else {
                -1L
            }
            if (hintSize > buf.capacity()) {
                ensureCapacity(hintSize.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            }
            while (true) {
                buf.clear()
                try {
                    return ex.readSampleData(buf, 0)
                } catch (e: IllegalArgumentException) {
                    if (buf.capacity() >= MAX_BUF_SIZE) throw e
                    val nextCap = minOf(MAX_BUF_SIZE, buf.capacity() * 2)
                    buf = ByteBuffer.allocateDirect(nextCap)
                }
            }
        }
    }

    class Result(val ok: Boolean, val message: String = "")

    data class MediaInfo(
        val hasVideo: Boolean,
        val hasAudio: Boolean,
        val durationSeconds: Double
    )

    private class BufferedSample(
        val srcTrack: Int,
        val ptsUs: Long,
        val flags: Int,
        val data: ByteArray
    )

    /**
     * MPEG-TS → MP4 时间戳归一化器：
     * 1. 全局起始 PTS 归零（支持由预扫传入 [initialBasePtsUs]，避免首帧锁死导致 B 帧/音频起播被压扁归零）；
     * 2. 检测分片不连续（视频回退 > 1s 或前跳 > 10s；音频回退 >= 50ms 或前跳 > 10s，轻微负抖动仅单轨单调钳位不触发跨轨 epoch），平滑平移偏移量并锁定下界，
     *    防止不连续后紧跟的 B 帧时间戳跌破前一段 `prevOut`；
     * 3. 跨轨同步不连续偏移时以净偏移 `sharedDiscNetOffsetUs = targetOut - rawPtsUs` 换算，
     *    避免异源时间基（[trackInitialBasePtsUs] 不同）下错误混入另一轨的 `basePtsUs`；
     * 4. 音频轨强制严格单调递增（防止 ExoPlayer 音频时钟死锁）；
     * 5. 视频轨允许正常 B 帧小幅乱序（< 1s），同时保证不出现负数 PTS 或首帧负 PTS 后紧跟正常帧撞成重复 0L。
     */
    internal class PtsNormalizer(
        trackCount: Int,
        private val isVideoTrack: BooleanArray,
        initialBasePtsUs: Long = Long.MIN_VALUE,
        private val trackInitialBasePtsUs: LongArray? = null
    ) {
        companion object {
            private const val BACKWARD_DISCONTINUITY_US = 1_000_000L
            private const val FORWARD_DISCONTINUITY_US = 10_000_000L
            private const val AUDIO_MINOR_JITTER_US = 50_000L
            private const val DEFAULT_VIDEO_DELTA_US = 33_333L
            private const val DEFAULT_AUDIO_DELTA_US = 23_220L
        }

        private val primaryTrackIndex: Int = isVideoTrack.indexOfFirst { it }.let { if (it >= 0) it else 0 }
        private var globalBasePtsUs: Long = if (initialBasePtsUs >= 0L) initialBasePtsUs else Long.MIN_VALUE
        private val lastRawPtsUs = LongArray(trackCount) { Long.MIN_VALUE }
        private val lastOutPtsUs = LongArray(trackCount) { Long.MIN_VALUE }
        private val trackShiftUs = LongArray(trackCount) { 0L }
        private val minOutFloorUs = LongArray(trackCount) { 0L }
        private val discWindowEndUs = LongArray(trackCount) { Long.MIN_VALUE }
        private val trackDiscEpoch = IntArray(trackCount) { 0 }
        private var sharedDiscEpoch: Int = 0
        /** 记录不含 basePtsUs 的净偏移（targetOut - rawPtsUs），避免异源时间基跨轨复用时串入另一轨 basePtsUs */
        private var sharedDiscNetOffsetUs: Long = 0L
        private var sharedDiscRawPtsUs: Long = Long.MIN_VALUE
        private var sharedDiscFromPrimary: Boolean = false

        fun normalize(trackIndex: Int, rawPtsUs: Long): Long {
            val isVideo = trackIndex in isVideoTrack.indices && isVideoTrack[trackIndex]
            val stepUs = if (isVideo) DEFAULT_VIDEO_DELTA_US else DEFAULT_AUDIO_DELTA_US

            if (rawPtsUs < 0L) {
                val prev = lastOutPtsUs[trackIndex]
                val fallback = if (prev >= 0L) prev + stepUs else 0L
                lastOutPtsUs[trackIndex] = fallback
                return fallback
            }

            if (globalBasePtsUs == Long.MIN_VALUE) {
                globalBasePtsUs = rawPtsUs
            }
            val basePtsUs = trackInitialBasePtsUs?.getOrNull(trackIndex)?.takeIf { it >= 0L } ?: globalBasePtsUs

            val prevRaw = lastRawPtsUs[trackIndex]
            val prevOut = lastOutPtsUs[trackIndex]

            if (prevRaw != Long.MIN_VALUE && prevOut != Long.MIN_VALUE) {
                val rawDelta = rawPtsUs - prevRaw
                val isDiscontinuous = if (isVideo) {
                    rawDelta < -BACKWARD_DISCONTINUITY_US || rawDelta > FORWARD_DISCONTINUITY_US
                } else {
                    rawDelta <= -AUDIO_MINOR_JITTER_US || rawDelta > FORWARD_DISCONTINUITY_US
                }
                if (isDiscontinuous) {
                    // 命中 #EXT-X-DISCONTINUITY（视频回退 > 1s / 前跳 > 10s；音频回退 >= 50ms / 前跳 > 10s，轻微负抖动仅做单轨单调钳位）：
                    // 多轨不连续时优先复用主参考轨（视频轨）或首个触发不连续轨的同步净偏移，减少音画漂移累积；
                    // 若同步后的时间戳不满足单调递增或跳变过大，则回退当前轨平滑续接，并锁定输出下界与 B 帧重排窗口。
                    val canAdoptShared = trackDiscEpoch[trackIndex] < sharedDiscEpoch &&
                        sharedDiscRawPtsUs != Long.MIN_VALUE &&
                        abs(rawPtsUs - sharedDiscRawPtsUs) <= BACKWARD_DISCONTINUITY_US &&
                        (sharedDiscFromPrimary || trackIndex != primaryTrackIndex || lastRawPtsUs.size > 1)
                    var adopted = false
                    var discAnchorOut = prevOut + stepUs
                    if (canAdoptShared) {
                        val syncedOut = rawPtsUs + sharedDiscNetOffsetUs
                        if (syncedOut > prevOut && syncedOut - prevOut <= BACKWARD_DISCONTINUITY_US) {
                            trackShiftUs[trackIndex] = sharedDiscNetOffsetUs + basePtsUs
                            trackDiscEpoch[trackIndex] = sharedDiscEpoch
                            discAnchorOut = syncedOut
                            adopted = true
                        }
                    }
                    if (!adopted) {
                        val targetOut = prevOut + stepUs
                        val netOffset = targetOut - rawPtsUs
                        trackShiftUs[trackIndex] = netOffset + basePtsUs
                        discAnchorOut = targetOut
                        if (trackIndex == primaryTrackIndex || trackDiscEpoch[trackIndex] >= sharedDiscEpoch) {
                            sharedDiscEpoch++
                            sharedDiscNetOffsetUs = netOffset
                            sharedDiscRawPtsUs = rawPtsUs
                            sharedDiscFromPrimary = (trackIndex == primaryTrackIndex)
                            trackDiscEpoch[trackIndex] = sharedDiscEpoch
                        }
                    }
                    minOutFloorUs[trackIndex] = maxOf(minOutFloorUs[trackIndex], prevOut + 1L)
                    discWindowEndUs[trackIndex] = discAnchorOut - 1L
                }
            } else if (prevRaw == Long.MIN_VALUE && prevOut != Long.MIN_VALUE) {
                // 首帧（或前几帧）rawPtsUs < 0 已占用 [0..prevOut]，首个正常帧若 <= prevOut 会撞成重复 0L，平滑续接
                val candidate = rawPtsUs - basePtsUs + trackShiftUs[trackIndex]
                if (candidate <= prevOut) {
                    val targetOut = prevOut + stepUs
                    trackShiftUs[trackIndex] = targetOut - (rawPtsUs - basePtsUs)
                }
                minOutFloorUs[trackIndex] = maxOf(minOutFloorUs[trackIndex], prevOut + 1L)
            }

            val floorUs = minOutFloorUs[trackIndex]
            val computedOut = rawPtsUs - basePtsUs + trackShiftUs[trackIndex]
            var outPts = if (isVideo && computedOut < floorUs && discWindowEndUs[trackIndex] > floorUs) {
                // 不连续切点后的 Open-GOP B 帧：按原始相对偏移线性映射到 (prevOut, newIFrame) 重排窗口内，
                // 既绝不跌破前一段 prevOut，也避免多个 B 帧被硬压成重复的 prevOut + 1L
                val windowSpan = discWindowEndUs[trackIndex] - floorUs
                val mappedOffset = (
                    (BACKWARD_DISCONTINUITY_US + (computedOut - floorUs))
                        .coerceIn(0L, BACKWARD_DISCONTINUITY_US - 1L) * windowSpan
                    ) / BACKWARD_DISCONTINUITY_US
                floorUs + mappedOffset
            } else {
                computedOut.coerceAtLeast(floorUs)
            }

            if (!isVideo && prevOut != Long.MIN_VALUE && outPts <= prevOut) {
                // 音频没有 B 帧，必须严格单调递增，避免 MPEG4Writer 写出 0 增量或倒退导致时钟卡死
                outPts = prevOut + 1L
            }

            lastRawPtsUs[trackIndex] = rawPtsUs
            lastOutPtsUs[trackIndex] = if (prevOut == Long.MIN_VALUE) outPts else maxOf(prevOut, outPts)
            return outPts
        }
    }

    /**
     * 顺序预读最多 [maxFrames] 帧（且累计不超过 [maxBytes] 字节）到内存队列（零 seekTo），同时求出最小非负 PTS。
     */
    private fun bufferPreScan(
        ex: MediaExtractor,
        growBuf: GrowableDirectBuf,
        maxFrames: Int = PRE_SCAN_FRAMES,
        maxBytes: Long = PRE_SCAN_MAX_BYTES,
        isCancelled: () -> Boolean = { false }
    ): Pair<ArrayDeque<BufferedSample>, Long> {
        val queue = ArrayDeque<BufferedSample>(maxFrames)
        var minPts = Long.MAX_VALUE
        var count = 0
        var totalBytes = 0L
        while (count < maxFrames && totalBytes < maxBytes) {
            if (isCancelled()) throw CancellationException("合流已取消")
            val size = growBuf.readSample(ex)
            if (size < 0) break
            val srcTrack = ex.sampleTrackIndex
            val pts = ex.sampleTime
            val flags = ex.sampleFlags
            if (size > 0) {
                if (pts >= 0L && pts < minPts) {
                    minPts = pts
                }
                if (totalBytes + size.toLong() > maxBytes) {
                    // 超出预扫累计字节上限：保留 extractor 指向当前帧，安全停止预扫并交由主循环流式写出，防止异常流触发 OOM
                    break
                }
                val bytes = ByteArray(size)
                growBuf.buf.position(0)
                growBuf.buf.get(bytes)
                queue.addLast(BufferedSample(srcTrack, pts, flags, bytes))
                totalBytes += size.toLong()
            }
            count++
            if (!ex.advance()) break
        }
        return queue to (if (minPts == Long.MAX_VALUE) Long.MIN_VALUE else minPts)
    }

    internal fun applyOrientationHint(muxer: MediaMuxer, format: MediaFormat) {
        if (!format.containsKey(MediaFormat.KEY_ROTATION)) return
        val raw = runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }.getOrNull() ?: return
        val normalized = ((raw % 360) + 360) % 360
        if (normalized == 0 || normalized == 90 || normalized == 180 || normalized == 270) {
            runCatching { muxer.setOrientationHint(normalized) }
        }
    }

    private fun mimeOf(ex: MediaExtractor, track: Int): String =
        try {
            ex.getTrackFormat(track).getString(MediaFormat.KEY_MIME) ?: ""
        } catch (_: Throwable) {
            ""
        }

    private fun firstTrack(ex: MediaExtractor, prefix: String): Int {
        val n = ex.trackCount
        for (i in 0 until n) {
            if (mimeOf(ex, i).startsWith(prefix)) return i
        }
        return -1
    }

    /** 单次打开 MediaExtractor 同时读取视频轨、音频轨与时长，避免多次解析容器 */
    fun inspect(file: File): MediaInfo = inspectWithSetup { it.setDataSource(file.absolutePath) }

    /** 从 [MediaDataSource] 单次读取视频轨、音频轨与时长 */
    fun inspect(ds: MediaDataSource): MediaInfo = inspectWithSetup { it.setDataSource(ds) }

    private fun inspectWithSetup(attach: (MediaExtractor) -> Unit): MediaInfo {
        val ex = MediaExtractor()
        return try {
            attach(ex)
            var hasVideo = false
            var hasAudio = false
            var bestUs = -1L
            val n = ex.trackCount
            for (i in 0 until n) {
                val fmt = try {
                    ex.getTrackFormat(i)
                } catch (_: Throwable) {
                    continue
                }
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) hasVideo = true
                else if (mime.startsWith("audio/")) hasAudio = true

                if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                    val d = try {
                        fmt.getLong(MediaFormat.KEY_DURATION)
                    } catch (_: Throwable) {
                        -1L
                    }
                    if (d > bestUs) bestUs = d
                }
            }
            MediaInfo(
                hasVideo = hasVideo,
                hasAudio = hasAudio,
                durationSeconds = if (bestUs <= 0L) -1.0 else bestUs / 1_000_000.0
            )
        } catch (_: Throwable) {
            MediaInfo(hasVideo = false, hasAudio = false, durationSeconds = -1.0)
        } finally {
            runCatching { ex.release() }
        }
    }

    /** 这个文件里有没有画面轨 */
    fun hasVideo(file: File): Boolean = inspect(file).hasVideo

    /** 这个文件里有没有声音轨 */
    fun hasAudio(file: File): Boolean = inspect(file).hasAudio

    /**
     * 文件时长（秒）。读不出来返回 -1。
     */
    fun durationSeconds(file: File): Double = inspect(file).durationSeconds

    /**
     * 把 [video] 的画面轨和 [audio] 的声音轨合成 [out]。
     *
     * @return 成功与否，失败时 [Result.message] 是原因；若 [isCancelled] 返回 true 则抛出 [CancellationException]
     */
    fun mux(
        video: File,
        audio: File,
        out: File,
        isCancelled: () -> Boolean = { false }
    ): Result {
        val vEx = MediaExtractor()
        val aEx = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        var ok = false

        try {
            if (isCancelled()) throw CancellationException("合流已取消")
            vEx.setDataSource(video.absolutePath)
            aEx.setDataSource(audio.absolutePath)

            val vTrack = firstTrack(vEx, "video/")
            if (vTrack < 0) return Result(false, "视频文件里没有画面轨")
            val aTrack = firstTrack(aEx, "audio/")
            if (aTrack < 0) return Result(false, "音频文件里没有声音轨")

            vEx.selectTrack(vTrack)
            aEx.selectTrack(aTrack)

            val growBuf = GrowableDirectBuf()
            val (vQueue, vMinPts) = bufferPreScan(vEx, growBuf, isCancelled = isCancelled)
            val (aQueue, aMinPts) = bufferPreScan(aEx, growBuf, isCancelled = isCancelled)
            // 同源时间基（差值 <= 1s）共享最小起始 PTS 保留音画对齐；异源时间基各自独立归零，避免交错错乱
            val sameTimeBase = vMinPts >= 0L && aMinPts >= 0L && abs(vMinPts - aMinPts) <= 1_000_000L
            val vBasePtsUs = if (sameTimeBase) minOf(vMinPts, aMinPts) else vMinPts
            val aBasePtsUs = if (sameTimeBase) minOf(vMinPts, aMinPts) else aMinPts

            out.parentFile?.mkdirs()
            if (out.exists()) out.delete()

            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val vFormat = vEx.getTrackFormat(vTrack)
            val aFormat = aEx.getTrackFormat(aTrack)
            val vOut = m.addTrack(vFormat)
            val aOut = m.addTrack(aFormat)
            applyOrientationHint(m, vFormat)
            m.start()
            started = true

            val info = MediaCodec.BufferInfo()
            val normalizer = PtsNormalizer(
                trackCount = 2,
                isVideoTrack = booleanArrayOf(true, false),
                initialBasePtsUs = if (sameTimeBase) vBasePtsUs else Long.MIN_VALUE,
                trackInitialBasePtsUs = if (sameTimeBase) null else longArrayOf(vBasePtsUs, aBasePtsUs)
            )

            var vEof = false
            var aEof = false
            var vNormTime = 0L
            var aNormTime = 0L
            var videoFramesWritten = 0
            var syncFramesWritten = 0

            fun primeHead(isVideo: Boolean) {
                val queue = if (isVideo) vQueue else aQueue
                val ex = if (isVideo) vEx else aEx
                val trackIdx = if (isVideo) 0 else 1
                val nextBuffered = queue.peekFirst()
                if (nextBuffered != null) {
                    val pts = normalizer.normalize(trackIdx, nextBuffered.ptsUs)
                    if (isVideo) vNormTime = pts else aNormTime = pts
                } else if (ex.sampleTrackIndex < 0) {
                    if (isVideo) vEof = true else aEof = true
                } else {
                    val pts = normalizer.normalize(trackIdx, ex.sampleTime)
                    if (isVideo) vNormTime = pts else aNormTime = pts
                }
            }

            fun writeFrame(
                track: Int,
                isVideo: Boolean,
                outPts: Long,
                sampleFlags: Int,
                dataBuf: ByteBuffer,
                size: Int
            ) {
                info.offset = 0
                info.size = size
                info.presentationTimeUs = outPts
                val isSync = (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                info.flags = if (isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                m.writeSampleData(track, dataBuf, info)
                if (isVideo) {
                    videoFramesWritten++
                    if (isSync) syncFramesWritten++
                }
            }

            primeHead(isVideo = true)
            primeHead(isVideo = false)

            while (!vEof || !aEof) {
                if (isCancelled()) throw CancellationException("合流已取消")
                // 按归一化后的时间戳交替写，修复异源时间基合流错乱，输出严格交错
                val takeVideo = when {
                    vEof -> false
                    aEof -> true
                    else -> vNormTime <= aNormTime
                }
                val queue = if (takeVideo) vQueue else aQueue
                val ex = if (takeVideo) vEx else aEx
                val track = if (takeVideo) vOut else aOut
                val outPts = if (takeVideo) vNormTime else aNormTime

                val buffered = queue.pollFirst()
                if (buffered != null) {
                    writeFrame(track, takeVideo, outPts, buffered.flags, ByteBuffer.wrap(buffered.data), buffered.data.size)
                    primeHead(takeVideo)
                    continue
                }

                val size = growBuf.readSample(ex)
                if (size < 0) {
                    if (takeVideo) vEof = true else aEof = true
                    continue
                }

                if (size > 0) {
                    writeFrame(track, takeVideo, outPts, ex.sampleFlags, growBuf.buf, size)
                }

                if (ex.advance()) {
                    primeHead(takeVideo)
                } else {
                    if (takeVideo) vEof = true else aEof = true
                }
            }

            m.stop()
            started = false
            if (videoFramesWritten == 0 || syncFramesWritten == 0) {
                ok = false
                return Result(false, "未写出有效视频关键帧")
            }
            ok = out.length() > 0L
            return if (ok) Result(true) else Result(false, "合并出来的文件是空的")
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "mux failed", t)
            return Result(false, "${t.javaClass.simpleName}: ${t.message ?: ""}")
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { vEx.release() }
            runCatching { aEx.release() }
            if (!ok) runCatching { out.delete() }
        }
    }

    /**
     * 零中间文件直封：直接从 [MediaDataSource]（如 [SegmentedMediaDataSource]）读取多片 TS/fMP4
     * 并封装成单个 mp4，彻底省去 GB 级临时 .ts 文件的磁盘读写。
     */
    fun remuxToMp4(
        dataSource: MediaDataSource,
        out: File,
        isCancelled: () -> Boolean = { false }
    ): Result {
        return remuxWithSetup(out, isCancelled) { ex -> ex.setDataSource(dataSource) }
    }

    fun remuxToMp4(
        src: File,
        out: File,
        isCancelled: () -> Boolean = { false }
    ): Result {
        return remuxWithSetup(out, isCancelled) { ex -> ex.setDataSource(src.absolutePath) }
    }

    private fun remuxWithSetup(
        out: File,
        isCancelled: () -> Boolean = { false },
        attach: (MediaExtractor) -> Unit
    ): Result {
        val ex = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        var ok = false
        try {
            if (isCancelled()) throw CancellationException("重封装已取消")
            attach(ex)
            val trackCount = ex.trackCount
            val trackMap = IntArray(trackCount) { -1 }
            val isVideoTrack = BooleanArray(trackCount)
            var videoTrackIdx = -1
            var audioTrackIdx = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            var videoMime = ""

            // 单次遍历最多选 1 条主视频轨 + 1 条主音频轨，并将 ADTS/csd-0 校验前置到预读之前
            for (i in 0 until trackCount) {
                val fmt = try {
                    ex.getTrackFormat(i)
                } catch (_: Throwable) {
                    continue
                }
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                when {
                    videoTrackIdx < 0 && mime.startsWith("video/") -> {
                        ex.selectTrack(i)
                        isVideoTrack[i] = true
                        videoTrackIdx = i
                        videoFormat = fmt
                        videoMime = mime
                    }
                    audioTrackIdx < 0 && mime.startsWith("audio/") -> {
                        val isAdts = fmt.containsKey(MediaFormat.KEY_IS_ADTS) &&
                            runCatching { fmt.getInteger(MediaFormat.KEY_IS_ADTS) }.getOrDefault(0) == 1
                        val csd0 = runCatching { fmt.getByteBuffer("csd-0") }.getOrNull()
                        val isAac = mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) ||
                            mime.contains("aac", ignoreCase = true) ||
                            mime.contains("mp4a", ignoreCase = true)
                        if (isAdts || (isAac && (csd0 == null || !csd0.hasRemaining()))) {
                            return Result(false, "音频轨含未剥离 ADTS/缺 csd-0，不适合 MediaMuxer 封装")
                        }
                        ex.selectTrack(i)
                        isVideoTrack[i] = false
                        audioTrackIdx = i
                        audioFormat = fmt
                    }
                }
            }
            val pickedVideo = videoTrackIdx >= 0
            val pickedAudio = audioTrackIdx >= 0
            if (!pickedVideo && !pickedAudio) return Result(false, "文件里没有画面也没有声音轨")

            // 零 seekTo 预读：顺序预读最多 120 帧到内存，求出最小非负 PTS 后再顺序写出，
            // 彻底规避 MPEG2TSExtractor 对无索引 TS 执行 seekTo(0) 导致丢 IDR/SPS/PPS 或直接 EOF
            val growBuf = GrowableDirectBuf()
            val preRead = ArrayList<BufferedSample>(REMUX_PRE_SCAN_MAX_FRAMES)
            var preReadBytes = 0
            var minPtsUs = Long.MAX_VALUE
            var seenVideo = false
            var seenAudio = false
            var eofDuringPreRead = false

            while (preRead.size < REMUX_PRE_SCAN_MAX_FRAMES && preReadBytes < REMUX_PRE_SCAN_MAX_BYTES) {
                if (isCancelled()) throw CancellationException("重封装已取消")
                val size = growBuf.readSample(ex)
                if (size < 0) {
                    eofDuringPreRead = true
                    break
                }
                val srcTrack = ex.sampleTrackIndex
                val pts = ex.sampleTime
                val flags = ex.sampleFlags
                if (srcTrack in 0 until trackCount && size > 0) {
                    if (pts >= 0L && pts < minPtsUs) {
                        minPtsUs = pts
                    }
                    if (preReadBytes.toLong() + size.toLong() > REMUX_PRE_SCAN_MAX_BYTES.toLong()) {
                        // 单帧或累计体积即将超过预读字节上限：不推进 extractor，安全停止预读交由主循环流式写出
                        break
                    }
                    val bytes = ByteArray(size)
                    growBuf.buf.position(0)
                    growBuf.buf.get(bytes)
                    preRead.add(BufferedSample(srcTrack, pts, flags, bytes))
                    preReadBytes += size
                    if (isVideoTrack[srcTrack]) seenVideo = true else seenAudio = true
                }
                if (!ex.advance()) {
                    eofDuringPreRead = true
                    break
                }
                if (preRead.size >= REMUX_PRE_SCAN_MIN_BOTH_FRAMES) {
                    val gotBoth = (!pickedVideo || seenVideo) && (!pickedAudio || seenAudio)
                    if (gotBoth) break
                }
            }
            val initialBasePtsUs = if (minPtsUs == Long.MAX_VALUE) Long.MIN_VALUE else minPtsUs

            out.parentFile?.mkdirs()
            if (out.exists()) out.delete()

            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            if (pickedVideo) {
                val vFormat = videoFormat!!
                trackMap[videoTrackIdx] = m.addTrack(vFormat)
                applyOrientationHint(m, vFormat)
            }
            if (pickedAudio) {
                trackMap[audioTrackIdx] = m.addTrack(audioFormat!!)
            }
            m.start()
            started = true

            val info = MediaCodec.BufferInfo()
            val normalizer = PtsNormalizer(
                trackCount = trackCount,
                isVideoTrack = isVideoTrack,
                initialBasePtsUs = initialBasePtsUs
            )

            val videoCsd0 = videoFormat?.let { runCatching { it.getByteBuffer("csd-0") }.getOrNull() }
            val hasVideoCsd0 = videoCsd0 != null && videoCsd0.hasRemaining()
            val videoCsd0IsAnnexB = hasVideoCsd0 && startsWithAnnexBStartCode(videoCsd0)

            var videoFramesWritten = 0
            var syncFramesWritten = 0

            fun writeSample(srcTrack: Int, ptsUs: Long, sampleFlags: Int, dataBuf: ByteBuffer, size: Int) {
                val outTrack = if (srcTrack in 0 until trackCount) trackMap[srcTrack] else -1
                if (outTrack < 0 || size <= 0) return
                info.offset = 0
                info.size = size
                info.presentationTimeUs = normalizer.normalize(srcTrack, ptsUs)
                var isSync = (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                if (isVideoTrack[srcTrack] && !isSync) {
                    val isAnnexB = if (hasVideoCsd0) {
                        videoCsd0IsAnnexB
                    } else {
                        startsWithAnnexBStartCodeAtZero(dataBuf, size)
                    }
                    if (isAnnexB && containsAnnexBIdr(dataBuf, size, videoMime)) {
                        isSync = true
                    }
                }
                info.flags = if (isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                m.writeSampleData(outTrack, dataBuf, info)
                if (isVideoTrack[srcTrack]) {
                    videoFramesWritten++
                    if (isSync) syncFramesWritten++
                }
            }

            // 1. 先按原始顺序写出内存中的预读帧
            for (sample in preRead) {
                if (isCancelled()) throw CancellationException("重封装已取消")
                writeSample(
                    srcTrack = sample.srcTrack,
                    ptsUs = sample.ptsUs,
                    sampleFlags = sample.flags,
                    dataBuf = ByteBuffer.wrap(sample.data),
                    size = sample.data.size
                )
            }
            preRead.clear()

            // 2. 继续从 extractor 顺序读取剩余帧
            if (!eofDuringPreRead) {
                while (true) {
                    if (isCancelled()) throw CancellationException("重封装已取消")
                    val size = growBuf.readSample(ex)
                    if (size < 0) break
                    writeSample(
                        srcTrack = ex.sampleTrackIndex,
                        ptsUs = ex.sampleTime,
                        sampleFlags = ex.sampleFlags,
                        dataBuf = growBuf.buf,
                        size = size
                    )
                    if (!ex.advance()) break
                }
            }

            m.stop()
            started = false
            if (pickedVideo && (videoFramesWritten == 0 || syncFramesWritten == 0)) {
                ok = false
                return Result(false, "未写出有效视频关键帧")
            }
            ok = out.length() > 0L
            return if (ok) Result(true) else Result(false, "重封装出来的文件是空的")
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "remux failed", t)
            return Result(false, "${t.javaClass.simpleName}: ${t.message ?: ""}")
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { ex.release() }
            if (!ok) runCatching { out.delete() }
        }
    }

    private fun startsWithAnnexBStartCode(buf: ByteBuffer?): Boolean {
        if (buf == null) return false
        val pos = buf.position()
        val avail = buf.limit() - pos
        if (avail < 3) return false
        val b0 = buf.get(pos)
        val b1 = buf.get(pos + 1)
        val b2 = buf.get(pos + 2)
        if (b0 == 0.toByte() && b1 == 0.toByte() && b2 == 1.toByte()) return true
        return avail >= 4 && b0 == 0.toByte() && b1 == 0.toByte() && b2 == 0.toByte() && buf.get(pos + 3) == 1.toByte()
    }

    private fun startsWithAnnexBStartCodeAtZero(buf: ByteBuffer, size: Int): Boolean {
        val limit = minOf(size, buf.limit())
        if (limit < 3) return false
        val b0 = buf.get(0)
        val b1 = buf.get(1)
        val b2 = buf.get(2)
        if (b0 == 0.toByte() && b1 == 0.toByte() && b2 == 1.toByte()) return true
        return limit >= 4 && b0 == 0.toByte() && b1 == 0.toByte() && b2 == 0.toByte() && buf.get(3) == 1.toByte()
    }

    /**
     * 扫描 Annex-B 码流中的 H.264 (NAL type 5) 或 HEVC (NAL type 19..21) IDR/CRA 关键帧。
     * 遇到首个非 IDR 的 VCL NALU 时提前返回以降低 CPU 消耗。
     * 不修改 [buf] 的 position / limit，防止影响后续 `MediaMuxer.writeSampleData`。
     */
    internal fun containsAnnexBIdr(buf: ByteBuffer, size: Int, videoMime: String): Boolean {
        val isHevc = videoMime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) ||
            videoMime.contains("hevc", ignoreCase = true) ||
            videoMime.contains("h265", ignoreCase = true)
        val isAvc = !isHevc && (
            videoMime.isBlank() ||
                videoMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) ||
                videoMime.contains("avc", ignoreCase = true) ||
                videoMime.contains("h264", ignoreCase = true)
            )
        if (!isAvc && !isHevc) return false
        val limit = minOf(size, buf.limit())
        if (limit < 5) return false
        var i = 0
        while (i + 3 < limit) {
            if (buf.get(i) == 0.toByte() && buf.get(i + 1) == 0.toByte()) {
                val nalPos = when {
                    buf.get(i + 2) == 1.toByte() -> i + 3
                    i + 4 < limit && buf.get(i + 2) == 0.toByte() && buf.get(i + 3) == 1.toByte() -> i + 4
                    else -> -1
                }
                if (nalPos in 0 until limit) {
                    val header = buf.get(nalPos).toInt() and 0xFF
                    if (isAvc) {
                        val nalType = header and 0x1F
                        if (nalType == 5) return true
                        if (nalType in 1..4) return false
                    } else {
                        val nalType = (header ushr 1) and 0x3F
                        if (nalType in 19..21) return true
                        if (nalType in 0..31) return false
                    }
                    i = nalPos + 1
                    continue
                }
            }
            i++
        }
        return false
    }
}
