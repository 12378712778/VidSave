package com.vidsave.app

import com.vidsave.app.util.HlsDownloader
import com.vidsave.app.util.SegmentedMediaDataSource
import com.vidsave.app.util.VaultChunked
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Random
import javax.crypto.spec.SecretKeySpec

class VaultChunkedTest {

    private lateinit var tmpDir: File
    private val testKey = SecretKeySpec(ByteArray(32) { (it * 7 + 3).toByte() }, "AES")

    @Before
    fun setUp() {
        tmpDir = Files.createTempDirectory("vault_chunked_test_").toFile()
    }

    @After
    fun tearDown() {
        tmpDir.deleteRecursively()
    }

    @Test
    fun parallelEncryptAndParallelDecrypt_roundTripsMultiChunkExactly() {
        val chunkSize = 64 * 1024
        val plainBytes = ByteArray(chunkSize * 6 + 13_579)
        Random(42L).nextBytes(plainBytes)

        val src = File(tmpDir, "source.mp4").apply { writeBytes(plainBytes) }
        val enc = File(tmpDir, "source.vse")
        val dec = File(tmpDir, "restored.mp4")

        assertTrue(VaultChunked.encryptWithKey(src, enc, "测试大视频.mp4", testKey, chunkSize, parallel = true))
        assertTrue(VaultChunked.isChunked(enc))

        val header = VaultChunked.openHeader(enc)
        assertNotNull(header)
        assertEquals(7, header!!.chunkCount)
        assertEquals(plainBytes.size.toLong(), header.plainSize)
        assertEquals("", header.name)
        val rawStr = String(enc.readBytes(), Charsets.ISO_8859_1)
        val titleNeedle = String("测试大视频.mp4".toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        assertFalse("VSE3 头部不应包含明文标题", rawStr.contains(titleNeedle))
        assertEquals(7, header.ivs.map { it.contentHashCode() }.toSet().size)

        assertTrue(VaultChunked.decryptAllWithKey(enc, dec, header, testKey, parallel = true))
        assertArrayEquals(plainBytes, dec.readBytes())
    }

    @Test
    fun parallelEncrypt_isCompatibleWithSequentialDecryptAndViceVersa() {
        val chunkSize = 32 * 1024
        val plainBytes = ByteArray(chunkSize * 4 + 777)
        Random(99L).nextBytes(plainBytes)

        val src = File(tmpDir, "compat.mp4").apply { writeBytes(plainBytes) }
        val encParallel = File(tmpDir, "compat_par.vse")
        val decSeq = File(tmpDir, "compat_seq.mp4")

        assertTrue(VaultChunked.encryptWithKey(src, encParallel, "compat.mp4", testKey, chunkSize, parallel = true))
        val h1 = VaultChunked.openHeader(encParallel)!!
        assertTrue(VaultChunked.decryptAllWithKey(encParallel, decSeq, h1, testKey, parallel = false))
        assertArrayEquals(plainBytes, decSeq.readBytes())

        val encSeq = File(tmpDir, "compat_seq.vse")
        val decParallel = File(tmpDir, "compat_par.mp4")
        assertTrue(VaultChunked.encryptWithKey(src, encSeq, "compat.mp4", testKey, chunkSize, parallel = false))
        val h2 = VaultChunked.openHeader(encSeq)!!
        assertTrue(VaultChunked.decryptAllWithKey(encSeq, decParallel, h2, testKey, parallel = true))
        assertArrayEquals(plainBytes, decParallel.readBytes())
    }

    @Test
    fun singleChunkFile_roundTripsCleanly() {
        val plainBytes = ByteArray(10_000) { (it % 251).toByte() }
        val src = File(tmpDir, "small.mp4").apply { writeBytes(plainBytes) }
        val enc = File(tmpDir, "small.vse")
        val dec = File(tmpDir, "small_out.mp4")

        assertTrue(VaultChunked.encryptWithKey(src, enc, "small.mp4", testKey, 64 * 1024, parallel = true))
        val header = VaultChunked.openHeader(enc)!!
        assertEquals(1, header.chunkCount)
        assertTrue(VaultChunked.decryptAllWithKey(enc, dec, header, testKey, parallel = true))
        assertArrayEquals(plainBytes, dec.readBytes())
    }

    @Test
    fun parallelWorkersFor_respectsBounds() {
        assertEquals(1, VaultChunked.parallelWorkersFor(0))
        assertEquals(1, VaultChunked.parallelWorkersFor(1))
        assertEquals(2, VaultChunked.parallelWorkersFor(2))
        assertTrue(VaultChunked.parallelWorkersFor(100) in 2..4)
    }

    @Test
    fun hlsDownloader_findFakeHeaderOffsetMatchesZeroCopySlice() {
        val buf = ByteArray(80 + 188 * 3) { 0x11 }.apply {
            this[0] = 0x89.toByte()
            this[1] = 'P'.code.toByte()
            this[80] = 0x47
            this[80 + 188] = 0x47
            this[80 + 376] = 0x47
        }
        assertEquals(80, HlsDownloader.findFakeHeaderOffset(buf, buf.size))
        assertEquals(0, HlsDownloader.findFakeHeaderOffset(ByteArray(188 * 2) { 0x47 }))
    }

    @Test
    fun segmentedMediaDataSource_readAheadAndCrossSegmentSeeksMatchExactBytes() {
        val init = ByteArray(1024) { (it and 0xFF).toByte() }
        val segs = (0 until 6).map { idx ->
            val data = ByteArray(100_000) { ((idx * 37 + it) and 0xFF).toByte() }
            File(tmpDir, "seg_$idx.ts").apply { writeBytes(data) }
        }
        val expected = ByteArray(init.size + segs.sumOf { it.length().toInt() })
        System.arraycopy(init, 0, expected, 0, init.size)
        var off = init.size
        for (f in segs) {
            val b = f.readBytes()
            System.arraycopy(b, 0, expected, off, b.size)
            off += b.size
        }

        val ds = SegmentedMediaDataSource(init, segs)
        try {
            assertEquals(expected.size.toLong(), ds.size)
            // 顺序小块读（模拟 MediaExtractor 188B/4KB 读取，命中 256KB 预读缓冲）
            val out = ByteArray(expected.size)
            var pos = 0
            while (pos < out.size) {
                val n = ds.readAt(pos.toLong(), out, pos, minOf(4096, out.size - pos))
                assertTrue(n > 0)
                pos += n
            }
            assertArrayEquals(expected, out)

            // 随机跨分片回跳验证 LRU 句柄池与预读缓冲边界
            val probes = intArrayOf(expected.size - 5000, 500, 101_000, 350_000, 0)
            for (pPos in probes) {
                val len = minOf(8192, expected.size - pPos)
                val slice = ByteArray(len)
                val n = ds.readAt(pPos.toLong(), slice, 0, len)
                assertEquals(len, n)
                assertArrayEquals(expected.copyOfRange(pPos, pPos + len), slice)
            }
        } finally {
            ds.close()
        }
    }

    @Test
    fun mediaSource_concurrentReadsWithSingleSlotLru_neverReturnZeroedChunk() {
        val chunkSize = 64 * 1024
        val plainBytes = ByteArray(chunkSize * 5 + 7_777)
        Random(99L).nextBytes(plainBytes)
        // 确保每个分片首字节非零，便于捕获 Use-After-Zero
        for (i in 0 until 6) {
            val pos = i * chunkSize
            if (pos < plainBytes.size && plainBytes[pos] == 0.toByte()) {
                plainBytes[pos] = 0x5A
            }
        }
        val src = File(tmpDir, "concurrent_src.mp4").apply { writeBytes(plainBytes) }
        val enc = File(tmpDir, "concurrent_src.vse")
        assertTrue(VaultChunked.encryptWithKey(src, enc, "", testKey, chunkSize, parallel = true))
        val header = VaultChunked.openHeader(enc)!!

        // cacheSlots <= 0 必须 fail-fast
        var rejectedInvalidSlots = false
        try {
            VaultChunked.MediaSource(enc, header, cacheSlots = 0, kek = testKey).close()
        } catch (_: IllegalArgumentException) {
            rejectedInvalidSlots = true
        }
        assertTrue("cacheSlots <= 0 应抛出 IllegalArgumentException", rejectedInvalidSlots)

        // cacheSlots = 1 叠加多轮并发跨块读取，验证预取 + LRU 清零不会产生全零损坏数据
        val ms = VaultChunked.MediaSource(enc, header, cacheSlots = 1, kek = testKey)
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads = (0 until 3).map { tid ->
            Thread {
                val buf = ByteArray(16 * 1024)
                val rnd = Random(1000L + tid)
                try {
                    repeat(40) {
                        val start = rnd.nextInt(plainBytes.size - 4096)
                        val len = minOf(buf.size, plainBytes.size - start)
                        val n = ms.readAt(start.toLong(), buf, 0, len)
                        assertEquals(len, n)
                        val expected = plainBytes.copyOfRange(start, start + len)
                        assertArrayEquals("并发预取+LRU淘汰下读到损坏数据(start=$start)", expected, buf.copyOf(len))
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }.apply { start() }
        }
        try {
            threads.forEachIndexed { idx, thread ->
                thread.join(15_000)
                assertFalse("并发读取线程 #$idx 超时未结束（可能发生死锁或卡顿）", thread.isAlive)
            }
            if (errors.isNotEmpty()) {
                throw AssertionError("并发读取出现异常: ${errors.first()}", errors.first())
            }
        } finally {
            threads.forEach { if (it.isAlive) it.interrupt() }
            ms.close()
        }
    }
}
