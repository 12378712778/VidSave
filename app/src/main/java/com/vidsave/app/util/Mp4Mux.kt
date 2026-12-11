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
 * 不用 ffmpeg 的合流器：把「只有画面」的 mp4 和「只有声音」的 m4a 拼成一个 mp4。
 *
 * 原理是 MediaExtractor 读样本、MediaMuxer 原样写出去 —— 只换容器，不解码不重编码，
 * 所以速度是秒级、画质零损失。系统 API 从 18 就有，任何机型都能跑，
 * 也就绕开了「ffmpeg 二进制在这台机上加载不了」这件事。
 *
 * 限制：两个源必须是 MP4 系（avc1/hev1 + mp4a），X / 微博这类平台分开下发的
 * 就是这两个，正好对得上。真正的转码（比如 1080p+ 的 ts 分片）还是得 ffmpeg。
 */
object Mp4Mux {

    private const val TAG = "VidSave"
    private const val BUF_SIZE = 4 shl 20

    /** 复用 4MB 堆外直接缓冲区，减少百兆/GB 级封装时的 JNI 拷贝与内存抖动 */
    private val DIRECT_BUF = object : ThreadLocal<ByteBuffer>() {
        override fun initialValue(): ByteBuffer = ByteBuffer.allocateDirect(BUF_SIZE)
    }

    class Result(val ok: Boolean, val message: String = "")

    data class MediaInfo(
        val hasVideo: Boolean,
        val hasAudio: Boolean,
        val durationSeconds: Double
    )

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
     *
     * 用来判断「这个文件是不是只有一两个 HLS 分片」：MPEG-TS 没有全局时长字段，
     * 这种源一律返回 -1，调用方只能退回按体积判断。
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

            val buf = DIRECT_BUF.get()!!
            val info = MediaCodec.BufferInfo()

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

                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) {
                    if (takeVideo) vTime = -1L else aTime = -1L
                    continue
                }

                info.offset = 0
                info.size = size
                val pts = if (takeVideo) vTime else aTime
                info.presentationTimeUs = if (pts > 0L) pts else 0L
                info.flags = if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                m.writeSampleData(track, buf, info)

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
     * 单文件重封装：把 [src] 里的画面/声音轨原样搬进一个 mp4。
     *
     * 主要用来收拾 HLS 下来的 .ts —— 没有 ffmpeg 时 yt-dlp 只能落一个 ts，
     * 而 MediaExtractor 认 MPEG-TS，所以这里能把它转成通用的 mp4。
     */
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
            var pickedCount = 0
            for (i in 0 until trackCount) {
                val m = mimeOf(ex, i)
                if (m.startsWith("video/") || m.startsWith("audio/")) {
                    ex.selectTrack(i)
                    pickedCount++
                }
            }
            if (pickedCount == 0) return Result(false, "文件里没有画面也没有声音轨")

            out.parentFile?.mkdirs()
            if (out.exists()) out.delete()

            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            // 用原始 IntArray 映射 trackIndex，避免每帧样本循环里 HashMap 装箱
            for (i in 0 until trackCount) {
                val mime = mimeOf(ex, i)
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    trackMap[i] = m.addTrack(ex.getTrackFormat(i))
                }
            }
            m.start()
            started = true

            val buf = DIRECT_BUF.get()!!
            val info = MediaCodec.BufferInfo()
            while (true) {
                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                val srcTrack = ex.sampleTrackIndex
                val outTrack = if (srcTrack in 0 until trackCount) trackMap[srcTrack] else -1
                if (outTrack >= 0) {
                    info.offset = 0
                    info.size = size
                    val pts = ex.sampleTime
                    info.presentationTimeUs = if (pts > 0L) pts else 0L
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
