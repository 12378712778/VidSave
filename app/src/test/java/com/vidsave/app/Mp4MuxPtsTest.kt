package com.vidsave.app

import com.vidsave.app.util.Mp4Mux
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证 Mp4Mux.PtsNormalizer 对 MPEG-TS 非零起始 PTS、预扫 initialBasePtsUs、
 * #EXT-X-DISCONTINUITY 归零/跳变、音频小幅回退不连续及首帧负 PTS 边界的修复。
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
        // 音频小幅回退触发平滑续接
        assertEquals(23_221L, norm.normalize(1, 999_500L))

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
}
