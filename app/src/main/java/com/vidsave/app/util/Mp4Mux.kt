package com.vidsave.app.util

import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * 不用 ffmpeg 的合流器 / 重封装器：
 * - [mux]：把「只有画面」的 mp4 和「只有声音」的 m4a 拼成一个 mp4；
 * - [remuxToMp4]：把 HLS 下来的 MPEG-TS / fMP4 重封装成通用 mp4。
 *
 * 4.4.2 修复（解决 rouvideo 等 HLS MPEG-TS 下载后卡在 00:00 无法播放）：
 * - 引入 [PtsNormalizer]：统一将非零起始 PTS 归零对齐，自动修复 `#EXT-X-DISCONTINUITY` 导致的
 *   PTS 回退/巨幅跳变，并强制音频轨时间戳严格单调递增，避免 Android MediaMuxer 写出损坏的 stts/elst。
 */
object Mp4Mux {

    private const val TAG = "VidSave"
    private const val BUF_SIZE = 4 shl 20

    /** 按次申请 4MB 堆外直接缓冲区，封装结束即释放，避免在 IO 线程池中永久滞留堆外内存 */
    private fun allocDirectBuf(): ByteBuffer = ByteBuffer.allocateDirect(BUF_SIZE)

    class Result(val ok: Boolean, val message: String = "")

    data class MediaInfo(
        val hasVideo: Boolean,
        val hasAudio: Boolean,
        val durationSeconds: Double
    )

    /**
     * MPEG-TS → MP4 时间戳归一化器：
     * 1. 全局起始 PTS 归零（解决 TS 起始时间戳非零导致播放器卡 00:00）；
     * 2. 检测分片不连续（PTS 回退 > 1s 或前跳 > 10s），平滑平移偏移量，不破坏音画连续性；
     * 3. 音频轨强制严格单调递增（防止 ExoPlayer 音频时钟死锁）；
     * 4. 视频轨允许正常 B 帧小幅乱序（< 1s），同时保证不出现负数 PTS。
     */
    internal class PtsNormalizer(trackCount: Int, private val isVideoTrack: BooleanArray) {
        companion object {
            private const val BACKWARD_DISCONTINUITY_US = 1_000_000L
            private const val FORWARD_DISCONTINUITY_US = 10_000_000L
            private const val DEFAULT_VIDEO_DELTA_US = 33_333L
            private const val DEFAULT_AUDIO_DELTA_US = 23_220L
        }

        private var globalBasePtsUs: Long = Long.MIN_VALUE
        private val lastRawPtsUs = LongArray(trackCount) { Long.MIN_VALUE }
        private val lastOutPtsUs = LongArray(trackCount) { Long.MIN_VALUE }
        private val trackShiftUs = LongArray(trackCount) { 0L }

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

            val prevRaw = lastRawPtsUs[trackIndex]
            val prevOut = lastOutPtsUs[trackIndex]

            if (prevRaw != Long.MIN_VALUE && prevOut != Long.MIN_VALUE) {
                val rawDelta = rawPtsUs - prevRaw
                if (rawDelta < -BACKWARD_DISCONTINUITY_US || rawDelta > FORWARD_DISCONTINUITY_US) {
                    // 命中 #EXT-X-DISCONTINUITY（PTS 归零或巨幅跳变）：从上一帧平滑续接
                    val targetOut = prevOut + stepUs
                    trackShiftUs[trackIndex] = targetOut - (rawPtsUs - globalBasePtsUs)
                }
            }

            var outPts = (rawPtsUs - globalBasePtsUs + trackShiftUs[trackIndex]).coerceAtLeast(0L)

            if (!isVideo && prevOut != Long.MIN_VALUE && outPts <= prevOut) {
                // 音频没有 B 帧，必须严格单调递增，避免 MPEG4Writer 写出 0 增量或倒退导致时钟卡死
                outPts = prevOut + 1L
            }

            lastRawPtsUs[trackIndex] = rawPtsUs
            lastOutPtsUs[trackIndex] = if (prevOut == Long.MIN_VALUE) outPts else maxOf(prevOut, outPts)
            return outPts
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
    fun inspect(file: File): MediaInfo {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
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
     * @return 成功与否，失败时 [Result.message] 是原因
     */
    fun mux(video: File, audio: File, out: File): Result {
        val vEx = MediaExtractor()
        val aEx = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        var ok = false

        try {
            vEx.setDataSource(video.absolutePath)
            aEx.setDataSource(audio.absolutePath)

            val vTrack = firstTrack(vEx, "video/")
            if (vTrack < 0) return Result(false, "视频文件里没有画面轨")
            val aTrack = firstTrack(aEx, "audio/")
            if (aTrack < 0) return Result(false, "音频文件里没有声音轨")

            vEx.selectTrack(vTrack)
            aEx.selectTrack(aTrack)

            out.parentFile?.mkdirs()
            if (out.exists()) out.delete()

            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val vOut = m.addTrack(vEx.getTrackFormat(vTrack))
            val aOut = m.addTrack(aEx.getTrackFormat(aTrack))
            m.start()
            started = true

            val buf = allocDirectBuf()
            val info = MediaCodec.BufferInfo()
            val normalizer = PtsNormalizer(2, booleanArrayOf(true, false))

            var vTime = vEx.sampleTime
            var aTime = aEx.sampleTime

            while (vTime >= 0L || aTime >= 0L) {
                // 按时间戳交替写，输出才是真正交错的，播放器不用来回 seek
                val takeVideo = when {
                    vTime < 0L -> false
                    aTime < 0L -> true
                    else -> vTime <= aTime
                }
                val ex = if (takeVideo) vEx else aEx
                val track = if (takeVideo) vOut else aOut
                val normSlot = if (takeVideo) 0 else 1

                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) {
                    if (takeVideo) vTime = -1L else aTime = -1L
                    continue
                }

                if (size > 0) {
                    info.offset = 0
                    info.size = size
                    val rawPts = if (takeVideo) vTime else aTime
                    info.presentationTimeUs = normalizer.normalize(normSlot, rawPts)
                    info.flags = if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    m.writeSampleData(track, buf, info)
                }

                if (ex.advance()) {
                    if (takeVideo) vTime = vEx.sampleTime else aTime = aEx.sampleTime
                } else {
                    if (takeVideo) vTime = -1L else aTime = -1L
                }
            }

            m.stop()
            started = false
            ok = out.length() > 0L
            return if (ok) Result(true) else Result(false, "合并出来的文件是空的")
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
    fun remuxToMp4(dataSource: MediaDataSource, out: File): Result {
        return remuxWithSetup(out) { ex -> ex.setDataSource(dataSource) }
    }

    fun remuxToMp4(src: File, out: File): Result {
        return remuxWithSetup(out) { ex -> ex.setDataSource(src.absolutePath) }
    }

    private fun remuxWithSetup(out: File, attach: (MediaExtractor) -> Unit): Result {
        val ex = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        var ok = false
        try {
            attach(ex)
            val trackCount = ex.trackCount
            val trackMap = IntArray(trackCount) { -1 }
            val isVideoTrack = BooleanArray(trackCount)
            var pickedVideo = false
            var pickedAudio = false

            // 最多选 1 条主视频轨 + 1 条主音频轨，避免异常副轨/字幕轨拖垮 MediaMuxer
            for (i in 0 until trackCount) {
                val mime = mimeOf(ex, i)
                when {
                    !pickedVideo && mime.startsWith("video/") -> {
                        ex.selectTrack(i)
                        isVideoTrack[i] = true
                        pickedVideo = true
                    }
                    !pickedAudio && mime.startsWith("audio/") -> {
                        ex.selectTrack(i)
                        isVideoTrack[i] = false
                        pickedAudio = true
                    }
                }
            }
            if (!pickedVideo && !pickedAudio) return Result(false, "文件里没有画面也没有声音轨")

            out.parentFile?.mkdirs()
            if (out.exists()) out.delete()

            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            var addedVideo = false
            var addedAudio = false
            for (i in 0 until trackCount) {
                val mime = mimeOf(ex, i)
                when {
                    !addedVideo && mime.startsWith("video/") -> {
                        trackMap[i] = m.addTrack(ex.getTrackFormat(i))
                        addedVideo = true
                    }
                    !addedAudio && mime.startsWith("audio/") -> {
                        trackMap[i] = m.addTrack(ex.getTrackFormat(i))
                        addedAudio = true
                    }
                }
            }
            m.start()
            started = true

            val buf = allocDirectBuf()
            val info = MediaCodec.BufferInfo()
            val normalizer = PtsNormalizer(trackCount, isVideoTrack)

            while (true) {
                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                val srcTrack = ex.sampleTrackIndex
                val outTrack = if (srcTrack in 0 until trackCount) trackMap[srcTrack] else -1
                if (outTrack >= 0 && size > 0) {
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = normalizer.normalize(srcTrack, ex.sampleTime)
                    info.flags = if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    m.writeSampleData(outTrack, buf, info)
                }
                if (!ex.advance()) break
            }

            m.stop()
            started = false
            ok = out.length() > 0L
            return if (ok) Result(true) else Result(false, "重封装出来的文件是空的")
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
}
