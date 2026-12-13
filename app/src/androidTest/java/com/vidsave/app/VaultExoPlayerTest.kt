package com.vidsave.app

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vidsave.app.util.VaultChunked
import com.vidsave.app.util.VaultChunkedDataSource
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * L3：Media3 真机播放闭环。
 *
 * 把 assets 里的 H.264/AAC 样片用 VSE2 分块加密，再让 ExoPlayer 通过
 * [VaultChunkedDataSource] 流式解密播放。能到 STATE_READY 且时长 > 0，
 * 就说明「自定义 DataSource + 随机 seek + 4MB 分块解密」这条路在真实 Android 解码器上成立。
 */
@RunWith(AndroidJUnit4::class)
@UnstableApi
class VaultExoPlayerTest {

    @Test
    fun exoPlayer_playsVse2ThroughChunkedDataSource() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val testCtx = inst.context
        val appCtx = inst.targetContext

        val plain = File(appCtx.cacheDir, "vault-sample.mp4")
        val enc = File(appCtx.cacheDir, "vault-sample.vse2")
        var player: ExoPlayer? = null
        var chunkedFactory: VaultChunkedDataSource.Factory? = null

        try {
            testCtx.assets.open("sample.mp4").use { input ->
                plain.outputStream().use { output -> input.copyTo(output) }
            }
            assertTrue("样片应该至少 10KB", plain.length() > 10_000)

            assertTrue("VSE2 加密应成功", VaultChunked.encrypt(plain, enc, "sample.mp4"))
            val header = VaultChunked.openHeader(enc)
            assertNotNull("加密产物应能解析出 VSE2 头", header)

            val ready = CountDownLatch(1)
            var error: String? = null
            var duration = 0L

            inst.runOnMainSync {
                val p = ExoPlayer.Builder(appCtx).build()
                player = p
                p.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY) {
                            duration = p.duration
                            ready.countDown()
                        }
                    }

                    override fun onPlayerError(e: PlaybackException) {
                        error = "${e.errorCodeName}: ${e.message}"
                        ready.countDown()
                    }
                })

                val factory = VaultChunkedDataSource.Factory(enc, header!!).also { chunkedFactory = it }
                val source = ProgressiveMediaSource.Factory(factory)
                    .createMediaSource(MediaItem.fromUri("vse2://vault/test"))
                p.setMediaSource(source)
                p.prepare()
            }

            val ok = ready.await(20, TimeUnit.SECONDS)

            assertTrue("ExoPlayer 应在 20s 内进入 READY", ok)
            assertNull("播放器不应报错：$error", error)
            assertTrue("时长应大于 0，实际 $duration ms", duration > 0)
        } finally {
            inst.runOnMainSync {
                player?.release()
                chunkedFactory?.release()
            }
            runCatching { plain.delete() }
            runCatching { enc.delete() }
        }
    }
}
