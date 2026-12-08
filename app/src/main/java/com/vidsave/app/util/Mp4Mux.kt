package com.vidsave.app.util

import android.media.MediaCodec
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
    private const val BUF_SIZE = 1 shl 20

    class Result(val ok: Boolean, val message: String = "")

    private fun mimeOf(ex: MediaExtractor, track: Int): String =
        runCatching { ex.getTrackFormat(track).getString(MediaFormat.KEY_MIME) ?: "" }.getOrDefault("")

    private fun firstTrack(ex: MediaExtractor, prefix: String): Int =
        (0 until ex.trackCount).firstOrNull { mimeOf(ex, it).startsWith(prefix) } ?: -1

    /** 这个文件里有没有画面轨 */
    fun hasVideo(file: File): Boolean = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            firstTrack(ex, "video/") >= 0
        } finally {
            runCatching { ex.release() }
        }
    }.getOrDefault(false)

    /** 这个文件里有没有声音轨 */
    fun hasAudio(file: File): Boolean = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            firstTrack(ex, "audio/") >= 0
        } finally {
            runCatching { ex.release() }
        }
    }.getOrDefault(false)

    /**
     * 文件时长（秒）。读不出来返回 -1。
     *
     * 用来判断「这个文件是不是只有一两个 HLS 分片」：MPEG-TS 没有全局时长字段，
     * 这种源一律返回 -1，调用方只能退回按体积判断。
     */
    fun durationSeconds(file: File): Double = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            var best = -1L
            for (i in 0 until ex.trackCount) {
                val d = runCatching {
                    ex.getTrackFormat(i).getLong(MediaFormat.KEY_DURATION)
                }.getOrDefault(-1L)
                if (d > best) best = d
            }
            if (best <= 0) -1.0 else best / 1_000_000.0
        } finally {
            runCatching { ex.release() }
        }
    }.getOrDefault(-1.0)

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

            val buf = ByteBuffer.allocateDirect(BUF_SIZE)
            val info = MediaCodec.BufferInfo()

            var vTime = nextTime(vEx)
            var aTime = nextTime(aEx)

            while (vTime >= 0 || aTime >= 0) {
                // 按时间戳交替写，输出才是真正交错的，播放器不用来回 seek
                val takeVideo = when {
                    vTime < 0 -> false
                    aTime < 0 -> true
                    else -> vTime <= aTime
                }
                val ex = if (takeVideo) vEx else aEx
                val track = if (takeVideo) vOut else aOut

                buf.clear()
                val size = runCatching { ex.readSampleData(buf, 0) }.getOrDefault(-1)
                if (size < 0) {
                    if (takeVideo) vTime = -1 else aTime = -1
                    continue
                }

                info.offset = 0
                info.size = size
                info.presentationTimeUs = ex.sampleTime.coerceAtLeast(0L)
                info.flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                m.writeSampleData(track, buf, info)

                runCatching { ex.advance() }
                if (takeVideo) vTime = nextTime(vEx) else aTime = nextTime(aEx)
            }

            m.stop()
            started = false
            ok = out.length() > 0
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

    private fun nextTime(ex: MediaExtractor): Long = runCatching { ex.sampleTime }.getOrDefault(-1L)

    /**
     * 单文件重封装：把 [src] 里的画面/声音轨原样搬进一个 mp4。
     *
     * 主要用来收拾 HLS 下来的 .ts —— 没有 ffmpeg 时 yt-dlp 只能落一个 ts，
     * 而 MediaExtractor 认 MPEG-TS，所以这里能把它转成通用的 mp4。
     */
    fun remuxToMp4(src: File, out: File): Result {
        val ex = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        var ok = false
        try {
            ex.setDataSource(src.absolutePath)
            val picked = (0 until ex.trackCount).filter {
                val m = mimeOf(ex, it)
                m.startsWith("video/") || m.startsWith("audio/")
            }
            if (picked.isEmpty()) return Result(false, "文件里没有画面也没有声音轨")

            for (t in picked) ex.selectTrack(t)

            out.parentFile?.mkdirs()
            if (out.exists()) out.delete()

            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            // 原始 trackIndex -> 输出 trackIndex
            val map = HashMap<Int, Int>()
            for (t in picked) map[t] = m.addTrack(ex.getTrackFormat(t))
            m.start()
            started = true

            val buf = ByteBuffer.allocateDirect(BUF_SIZE)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = runCatching { ex.readSampleData(buf, 0) }.getOrDefault(-1)
                if (size < 0) break
                val outTrack = map[ex.sampleTrackIndex] ?: continue
                info.offset = 0
                info.size = size
                info.presentationTimeUs = ex.sampleTime.coerceAtLeast(0L)
                info.flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                m.writeSampleData(outTrack, buf, info)
                runCatching { ex.advance() }
            }

            m.stop()
            started = false
            ok = out.length() > 0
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
