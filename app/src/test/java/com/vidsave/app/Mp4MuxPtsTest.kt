package com.vidsave.app

import com.vidsave.app.util.Mp4Mux
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * 验证 Mp4Mux.PtsNormalizer 对 MPEG-TS 非零起始 PTS、预扫 initialBasePtsUs、
 * #EXT-X-DISCONTINUITY 归零/跳变、不连续后 B 帧不倒退跌破前一段、音频小幅回退不连续及首帧负 PTS 边界的修复，
 * 以及 Annex-B IDR 关键帧扫描。
 */
class Mp4MuxPtsTest {

    @Test
    fun rebasesNonZeroStartPtsToZero() {
        val norm = Mp4Mux.PtsNormalizer(2, booleanArrayOf(true, false))
        assertEquals(0L, norm.normalize(0, 1_400_000L))
        assertEquals(20_000L, norm.normalize(1, 1_420_000L))
        assertEquals(33_333L, norm.normalize(0, 1_433_333L))
    }

    @Test
    fun respectsInitialBasePtsUsForEarlyBFramesAndAudio() {
        // 首帧视频 PTS=1_466_666，但预扫发现音频/B帧最小 PTS=1_400_000
        val norm = Mp4Mux.PtsNormalizer(
            trackCount = 2,
            isVideoTrack = booleanArrayOf(true, false),
            initialBasePtsUs = 1_400_000L
        )
        assertEquals(66_666L, norm.normalize(0, 1_466_666L))
        assertEquals(33_333L, norm.normalize(0, 1_433_333L))
        assertEquals(0L, norm.normalize(1, 1_400_000L))
        assertEquals(23_220L, norm.normalize(1, 1_423_220L))
    }

    @Test
    fun healsBackwardDiscontinuityReset() {
        val norm = Mp4Mux.PtsNormalizer(2, booleanArrayOf(true, false))
        assertEquals(0L, norm.normalize(0, 10_000_000L))
        assertEquals(5_000_000L, norm.normalize(0, 15_000_000L))
        // 模拟 #EXT-X-DISCONTINUITY 后分片 PTS 归零到 0
        val healed = norm.normalize(0, 0L)
        assertTrue("归零跳变后应平滑续接在 5s 之后", healed > 5_000_000L)
        assertEquals(healed + 33_333L, norm.normalize(0, 33_333L))
    }

    @Test
    fun healsHugeForwardDiscontinuityJump() {
        val norm = Mp4Mux.PtsNormalizer(1, booleanArrayOf(true))
        assertEquals(0L, norm.normalize(0, 1_000_000L))
        assertEquals(33_333L, norm.normalize(0, 1_033_333L))
        // 模拟突然前跳 600 秒
        val healed = norm.normalize(0, 601_000_000L)
        assertEquals(66_666L, healed)
    }

    @Test
    fun healsSmallAudioBackwardDiscontinuityWithoutSquashingTo1Us() {
        val norm = Mp4Mux.PtsNormalizer(2, booleanArrayOf(true, false))
        assertEquals(0L, norm.normalize(1, 1_000_000L))
        assertEquals(23_220L, norm.normalize(1, 1_023_220L))
        // 音频回退 500ms（< 1s）：应立刻视为不连续并按 23_220us 步长续接，而非压扁成 +1us
        val healed = norm.normalize(1, 523_220L)
        assertEquals(46_440L, healed)
        assertEquals(69_660L, norm.normalize(1, 546_440L))
    }

    @Test
    fun enforcesStrictAudioMonotonicityAndAllowsSmallVideoBFrameReorder() {
        val norm = Mp4Mux.PtsNormalizer(2, booleanArrayOf(true, false))
        // 音频重复 PTS 保持严格递增
        assertEquals(0L, norm.normalize(1, 1_000_000L))
        assertEquals(1L, norm.normalize(1, 1_000_000L))
        // 4.6.0 起：< 50ms 的音频微抖动按单轨 +1us 钳位（避免 0.5ms 抖动污染视频轨同步基准）
        assertEquals(2L, norm.normalize(1, 999_500L))

        // 视频允许 B 帧小幅乱序（< 1s），且保持非负
        assertEquals(100_000L, norm.normalize(0, 1_100_000L))
        assertEquals(200_000L, norm.normalize(0, 1_200_000L))
        assertEquals(133_333L, norm.normalize(0, 1_133_333L))
    }

    @Test
    fun avoidsDuplicateZeroAfterNegativeFirstFrame() {
        val norm = Mp4Mux.PtsNormalizer(2, booleanArrayOf(true, false))
        // 首帧 rawPtsUs < 0 占用了 0L，紧跟的正常帧不应再撞成重复 0L
        assertEquals(0L, norm.normalize(0, -1L))
        assertEquals(33_333L, norm.normalize(0, 2_000_000L))
        assertEquals(66_666L, norm.normalize(0, 2_033_333L))
    }

    @Test
    fun doesNotDipBelowPreviousSegmentAfterDiscontinuityBFrame() {
        val norm = Mp4Mux.PtsNormalizer(2, booleanArrayOf(true, false))
        assertEquals(0L, norm.normalize(0, 10_000_000L))
        val prevSegEnd = norm.normalize(0, 15_000_000L)
        assertEquals(5_000_000L, prevSegEnd)

        // 模拟 #EXT-X-DISCONTINUITY 后新段首帧为 I 帧（raw=100ms），紧跟的 B 帧显示时间戳更早（raw=33.333ms）
        val newIFrame = norm.normalize(0, 100_000L)
        assertEquals(prevSegEnd + 33_333L, newIFrame)

        val bFrameAfterDisc = norm.normalize(0, 33_333L)
        assertTrue(
            "不连续后 B 帧时间戳 ($bFrameAfterDisc) 绝不能跌破前一段末尾 ($prevSegEnd)",
            bFrameAfterDisc > prevSegEnd
        )

        // 后续 P 帧保持正常时间轴递进
        val nextPFrame = norm.normalize(0, 133_333L)
        assertEquals(newIFrame + 33_333L, nextPFrame)
    }

    @Test
    fun mp4Mux_containsAnnexBIdr_detectsAvcAndHevcIdrWithoutMutatingBuffer() {
        // H.264: SPS (0x67) + IDR (0x65 -> type 5)
        val avcIdr = ByteBuffer.wrap(
            byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 1, 0x65, 0x88.toByte(), 0x01)
        )
        assertTrue(Mp4Mux.containsAnnexBIdr(avcIdr, avcIdr.limit(), "video/avc"))
        assertEquals(0, avcIdr.position())

        // H.264 非关键帧 (0x41 -> type 1)
        val avcNonIdr = ByteBuffer.wrap(
            byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x01, 0x02)
        )
        assertFalse(Mp4Mux.containsAnnexBIdr(avcNonIdr, avcNonIdr.limit(), "video/avc"))

        // HEVC IDR_W_RADL (type 19 -> (19 << 1) = 0x26)
        val hevcIdr = ByteBuffer.wrap(
            byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0xAF.toByte(), 0x00)
        )
        assertTrue(Mp4Mux.containsAnnexBIdr(hevcIdr, hevcIdr.limit(), "video/hevc"))

        // HEVC TRAIL_R (type 1 -> (1 << 1) = 0x02)
        val hevcNonIdr = ByteBuffer.wrap(
            byteArrayOf(0, 0, 0, 1, 0x02, 0x01, 0x10, 0x20)
        )
        assertFalse(Mp4Mux.containsAnnexBIdr(hevcNonIdr, hevcNonIdr.limit(), "video/hevc"))
    }
}
