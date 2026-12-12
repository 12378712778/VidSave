package com.vidsave.app

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.VaultAuth
import com.vidsave.app.util.VaultChunked
import com.vidsave.app.util.VaultChunkedDataSource
import com.vidsave.app.util.VaultSessionLock
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@UnstableApi
@RunWith(RobolectricTestRunner::class)
class VaultSecurityTest {

    private lateinit var context: Context
    private lateinit var tmpDir: File
    private val testKek = SecretKeySpec(ByteArray(32) { (it * 13 + 5).toByte() }, "AES")
    private val wrongKek = SecretKeySpec(ByteArray(32) { (it * 17 + 9).toByte() }, "AES")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tmpDir = Files.createTempDirectory("vault_security_test_").toFile()
        VaultAuth.clockMs = { System.currentTimeMillis() }
        VaultAuth.elapsedMs = { android.os.SystemClock.elapsedRealtime() }
        VaultAuth.bootCountProvider = { 1 }
        VaultAuth.reset(context)
        VaultSessionLock.lock()
    }

    @After
    fun tearDown() {
        VaultAuth.clockMs = { System.currentTimeMillis() }
        VaultAuth.elapsedMs = { android.os.SystemClock.elapsedRealtime() }
        VaultAuth.bootCountProvider = { ctx ->
            runCatching {
                android.provider.Settings.Global.getInt(
                    ctx.contentResolver,
                    android.provider.Settings.Global.BOOT_COUNT,
                    -1
                )
            }.getOrDefault(-1)
        }
        VaultAuth.reset(context)
        VaultSessionLock.lock()
        tmpDir.deleteRecursively()
    }

    @Test
    fun vse3Envelope_encryptDecryptRoundTripAndRejectWrongKek() {
        val chunkSize = 64 * 1024
        val plain = ByteArray(chunkSize * 3 + 4_321)
        Random(2026L).nextBytes(plain)

        val src = File(tmpDir, "video.mp4").apply { writeBytes(plain) }
        val enc = File(tmpDir, "video.vse")
        val decPar = File(tmpDir, "dec_par.mp4")
        val decSeq = File(tmpDir, "dec_seq.mp4")

        assertTrue(VaultChunked.encryptWithKey(src, enc, "secret.mp4", testKek, chunkSize, parallel = true))
        assertTrue(VaultChunked.isChunked(enc))

        // 验证磁盘魔数为 VSE3 + 版本 3
        val head = enc.readBytes().copyOf(5)
        assertEquals("VSE3", String(head, 0, 4, Charsets.US_ASCII))
        assertEquals(3, head[4].toInt())

        val header = VaultChunked.openHeader(enc)
        assertNotNull(header)
        assertTrue(header!!.isVse3)
        assertEquals("", header.name)
        val encIso = String(enc.readBytes(), Charsets.ISO_8859_1)
        assertFalse("VSE3 头部不应明文写入视频标题", encIso.contains("secret.mp4"))
        assertEquals(4, header.chunkCount)
        assertEquals(12, header.wrappedDekIv?.size)
        assertEquals(48, header.wrappedDekCiphertext?.size)
        assertEquals(16, header.fileId?.size)

        assertTrue(VaultChunked.decryptAllWithKey(enc, decPar, header, testKek, parallel = true))
        assertArrayEquals(plain, decPar.readBytes())

        assertTrue(VaultChunked.decryptAllWithKey(enc, decSeq, header, testKek, parallel = false))
        assertArrayEquals(plain, decSeq.readBytes())

        // 错误 KEK 必须解密失败
        val decWrong = File(tmpDir, "dec_wrong.mp4")
        assertFalse(VaultChunked.decryptAllWithKey(enc, decWrong, header, wrongKek, parallel = true))
        assertFalse(decWrong.exists())
    }

    @Test
    fun vse3DataSource_tamperedCiphertextThrowsIOExceptionNotEof() {
        val chunkSize = 32 * 1024
        val plain = ByteArray(chunkSize * 2 + 1024)
        Random(777L).nextBytes(plain)

        val src = File(tmpDir, "stream.mp4").apply { writeBytes(plain) }
        val enc = File(tmpDir, "stream.vse")
        assertTrue(VaultChunked.encryptWithKey(src, enc, "stream.mp4", testKek, chunkSize, parallel = true))
        val header = VaultChunked.openHeader(enc)!!

        // 1. 正常流式读取应完整匹配明文，并在末尾返回 C.RESULT_END_OF_INPUT
        val goodOut = ByteArrayOutputStream()
        val goodDs = VaultChunkedDataSource(enc, header, testKek)
        try {
            val spec = DataSpec.Builder()
                .setUri(Uri.parse("vse3://vault/good"))
                .setPosition(0L)
                .build()
            assertEquals(plain.size.toLong(), goodDs.open(spec))
            val buf = ByteArray(8192)
            while (true) {
                val n = goodDs.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                assertTrue(n > 0)
                goodOut.write(buf, 0, n)
            }
            assertArrayEquals(plain, goodOut.toByteArray())
        } finally {
            goodDs.close()
        }

        // 2. 篡改第 1 个分块的任意密文字节，read() 必须抛出 IOException 而非伪装成 EOF
        val tampered = File(tmpDir, "tampered.vse").apply { writeBytes(enc.readBytes()) }
        RandomAccessFile(tampered, "rw").use { raf ->
            val targetOffset = header.cipherOffsetOf(0) + 123L
            raf.seek(targetOffset)
            val b = raf.read()
            raf.seek(targetOffset)
            raf.write(b xor 0x01)
        }

        val badHeader = VaultChunked.openHeader(tampered)!!
        val badDs = VaultChunkedDataSource(tampered, badHeader, testKek)
        try {
            val spec = DataSpec.Builder()
                .setUri(Uri.parse("vse3://vault/tampered"))
                .setPosition(0L)
                .build()
            badDs.open(spec)
            val buf = ByteArray(4096)
            try {
                val n = badDs.read(buf, 0, buf.size)
                fail("篡改密文后 read() 必须抛出 IOException，但返回了 $n")
            } catch (e: IOException) {
                // 预期命中：严格抛 IOException
                assertNotNull(e.message)
            }
        } finally {
            badDs.close()
        }

        // 3. 越界 open() 必须抛出 ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
        val oobDs = VaultChunkedDataSource(enc, header, testKek)
        try {
            val oobSpec = DataSpec.Builder()
                .setUri(Uri.parse("vse3://vault/oob"))
                .setPosition(header.plainSize + 1L)
                .build()
            try {
                oobDs.open(oobSpec)
                fail("越界 open() 应抛出 DataSourceException")
            } catch (e: DataSourceException) {
                assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, e.reason)
            }
        } finally {
            oobDs.close()
        }
    }

    @Test
    fun openHeader_rejectsMalformedPlainSizeOverflowWithoutOom() {
        fun writeMalformedHeader(fileName: String, magic: String, version: Int, chunkSize: Int, plainSize: Long): File {
            val f = File(tmpDir, fileName)
            DataOutputStream(FileOutputStream(f)).use { dos ->
                dos.write(magic.toByteArray(Charsets.US_ASCII))
                dos.writeByte(version)
                dos.writeInt(chunkSize)
                dos.writeLong(plainSize)
                dos.writeShort(4)
                dos.write("a.mp".toByteArray(Charsets.UTF_8))
                if (version == 3) {
                    dos.write(ByteArray(12))
                    dos.write(ByteArray(48))
                    dos.write(ByteArray(16))
                }
                dos.writeByte(12)
                dos.write(ByteArray(64))
            }
            return f
        }

        // plainSize = Long.MAX_VALUE（传统 (plainSize + chunkSize - 1) / chunkSize 会溢出）
        val overflowV3 = writeMalformedHeader("overflow_v3.vse", "VSE3", 3, 512 * 1024, Long.MAX_VALUE)
        assertNull(VaultChunked.openHeader(overflowV3))

        // 合法 chunkCount 范围但与实际文件长度不符（防止先分配超大 ivs 数组导致 OOM）
        val hugeCountV3 = writeMalformedHeader("huge_v3.vse", "VSE3", 3, 512 * 1024, 512L * 1024L * 1_500_000L)
        assertNull(VaultChunked.openHeader(hugeCountV3))

        // 老格式 VSE2 同样受保护
        val overflowV2 = writeMalformedHeader("overflow_v2.vse", "VSE2", 2, 512 * 1024, Long.MAX_VALUE)
        assertNull(VaultChunked.openHeader(overflowV2))
    }

    @Test
    fun vaultSessionLock_relocksOnBackgroundAndManualLock() {
        VaultSessionLock.lock()
        assertTrue(VaultSessionLock.isLocked())

        VaultSessionLock.markUnlocked()
        assertFalse(VaultSessionLock.isLocked())

        VaultSessionLock.onAppBackgrounded()
        assertTrue("切后台后会话锁必须立即重锁", VaultSessionLock.isLocked())

        VaultSessionLock.markUnlocked()
        assertFalse(VaultSessionLock.isLocked())

        VaultSessionLock.lock()
        assertTrue(VaultSessionLock.isLocked())
    }

    @Test
    fun vaultAuth_exponentialBackoffCooldownAfter5And10Failures() {
        var wallNow = 1_000_000L
        var monoNow = 500_000L
        var bootCount = 10
        VaultAuth.clockMs = { wallNow }
        VaultAuth.elapsedMs = { monoNow }
        VaultAuth.bootCountProvider = { bootCount }
        VaultAuth.setPassword(context, "real_pass")
        VaultAuth.setDecoyPassword(context, "decoy_pass")

        // verifyDecoy 准确校验伪装密码
        assertTrue(VaultAuth.verifyDecoy(context, "decoy_pass"))
        assertFalse(VaultAuth.verifyDecoy(context, "real_pass"))

        // 前 4 次输错不触发冷却（验证 isRealPassword 同样累加失败计数）
        repeat(3) { i ->
            assertEquals(VaultAuth.RESULT_FAIL, VaultAuth.verifyMode(context, "wrong_$i"))
            assertEquals(0L, VaultAuth.cooldownRemainingMs(context))
        }
        assertFalse(VaultAuth.isRealPassword(context, "wrong_via_isReal"))
        assertEquals(4, VaultAuth.failCount(context))
        assertEquals(0L, VaultAuth.cooldownRemainingMs(context))

        // 第 5 次输错触发 30 秒冷却
        assertEquals(VaultAuth.RESULT_FAIL, VaultAuth.verifyMode(context, "wrong_5"))
        assertEquals(5, VaultAuth.failCount(context))
        assertEquals(30_000L, VaultAuth.cooldownRemainingMs(context))

        // 手动拨快系统挂钟 1 小时，单调时钟冷却不得被绕过
        wallNow += 3_600_000L
        assertEquals(30_000L, VaultAuth.cooldownRemainingMs(context))

        // 冷却期内即使输入正确密码也必须拒绝（包括 isRealPassword）
        assertEquals(VaultAuth.RESULT_FAIL, VaultAuth.verifyMode(context, "real_pass"))
        assertFalse(VaultAuth.verify(context, "real_pass"))
        assertFalse(VaultAuth.isRealPassword(context, "real_pass"))

        // 单调时钟过 30 秒后冷却结束，再连续输错 5 次（累计 10 次）触发 5 分钟冷却
        monoNow += 30_001L
        assertEquals(0L, VaultAuth.cooldownRemainingMs(context))
        repeat(5) { i ->
            if (VaultAuth.cooldownRemainingMs(context) > 0L) {
                monoNow += VaultAuth.cooldownRemainingMs(context) + 1L
            }
            assertEquals(VaultAuth.RESULT_FAIL, VaultAuth.verifyMode(context, "wrong_tier2_$i"))
        }
        assertEquals(10, VaultAuth.failCount(context))
        assertEquals(5 * 60_000L, VaultAuth.cooldownRemainingMs(context))

        // 模拟设备重启（bootCount 变化、单调时钟归零），剩余冷却钳制 <= 5 分钟
        bootCount += 1
        monoNow = 1_000L
        val remAfterReboot = VaultAuth.cooldownRemainingMs(context)
        assertTrue(remAfterReboot in 1L..(5 * 60_000L))

        // 冷却结束后输入正确密码通过并清零计数与冷却
        wallNow += 5 * 60_000L + 1L
        assertEquals(0L, VaultAuth.cooldownRemainingMs(context))
        assertEquals(VaultAuth.RESULT_REAL, VaultAuth.verifyMode(context, "real_pass"))
        assertEquals(0, VaultAuth.failCount(context))
        assertEquals(0L, VaultAuth.cooldownRemainingMs(context))
    }

    @Test
    fun legacyVse2_readOnlyCompatibilityRemainsIntact() {
        val chunkSize = 16 * 1024
        val plain = ByteArray(chunkSize + 500) { (it * 31 and 0xFF).toByte() }
        val vse2File = File(tmpDir, "legacy.vse")
        val iv0 = ByteArray(12) { (it + 1).toByte() }
        val iv1 = ByteArray(12) { (it + 21).toByte() }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, testKek, GCMParameterSpec(128, iv0))
        val c0 = cipher.doFinal(plain, 0, chunkSize)
        cipher.init(Cipher.ENCRYPT_MODE, testKek, GCMParameterSpec(128, iv1))
        val c1 = cipher.doFinal(plain, chunkSize, plain.size - chunkSize)

        val nameBytes = "legacy.mp4".toByteArray(Charsets.UTF_8)
        DataOutputStream(FileOutputStream(vse2File)).use { dos ->
            dos.write("VSE2".toByteArray(Charsets.US_ASCII))
            dos.writeByte(2)
            dos.writeInt(chunkSize)
            dos.writeLong(plain.size.toLong())
            dos.writeShort(nameBytes.size)
            dos.write(nameBytes)
            dos.writeByte(12)
            dos.write(iv0)
            dos.write(iv1)
            dos.write(c0)
            dos.write(c1)
        }

        assertTrue(VaultChunked.isChunked(vse2File))
        val header = VaultChunked.openHeader(vse2File)
        assertNotNull(header)
        assertFalse(header!!.isVse3)
        assertEquals(2, header.version)
        assertEquals(2, header.chunkCount)

        val restored = File(tmpDir, "legacy_out.mp4")
        assertTrue(VaultChunked.decryptAllWithKey(vse2File, restored, header, testKek, parallel = true))
        assertArrayEquals(plain, restored.readBytes())
    }
}
