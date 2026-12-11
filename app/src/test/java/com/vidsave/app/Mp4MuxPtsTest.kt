package com.vidsave.app

import com.vidsave.app.util.Mp4Mux
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证 Mp4Mux.PtsNormalizer 对 MPEG-TS 非零起始 PTS、#EXT-X-DISCONTINUITY 归零/跳变及音频单调性的修复。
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
    fun enforcesStrictAudioMonotonicityAndAllowsSmallVideoBFrameReorder() {
        val norm = Mp4Mux.PtsNormalizer(2, booleanArrayOf(true, false))
        // 音频重复或小幅倒退必须严格递增
        assertEquals(0L, norm.normalize(1, 1_000_000L))
        assertEquals(1L, norm.normalize(1, 1_000_000L))
        assertEquals(2L, norm.normalize(1, 999_500L))

        // 视频允许 B 帧小幅乱序（< 1s），且保持非负
        assertEquals(100_000L, norm.normalize(0, 1_100_000L))
        assertEquals(200_000L, norm.normalize(0, 1_200_000L))
        assertEquals(133_333L, norm.normalize(0, 1_133_333L))
    }
}
