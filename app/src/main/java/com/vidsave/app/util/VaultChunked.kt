package com.vidsave.app.util

import android.media.MediaDataSource
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * 分块加密格式（VSE2），专治大文件。
 *
 * ## 为什么不用 GCM 整块
 * GCM 是链式的：想解第 N 个字节，必须把前面全部算一遍。所以整文件加密的播放器
 * 每拖一次进度条就要从头解一遍 500MB —— 拖一下就卡十几秒。
 *
 * 分块之后每块有自己的 IV 和 tag，可以独立解密。播放器 seek 到任意位置，
 * 最多只解一块（4MB，几十毫秒）。
 *
 * ## 文件布局
 * ```
 * "VSE2"            4   魔数
 * version           1   目前是 2
 * chunkSize         4   每块明文大小（默认 4MB）
 * plainSize         8   原始文件大小
 * nameLen           2   文件名长度
 * name              n   UTF-8 文件名
 * ivLen             1   每个 IV 的长度（12）
 * iv[0..N-1]        n*ivLen
 * chunk data        ... 每块 = 明文长度 + 16 字节 GCM tag
 * ```
 * 除最后一块外，每块的明文长度都等于 chunkSize，所以密文偏移可以直接算：
 * `dataStart + index * (chunkSize + 16)`，O(1)。
 */
object VaultChunked {

    private const val TAG = "VidSave"

    const val MAGIC = "VSE2"
    const val VERSION = 2
    const val CHUNK_SIZE = 4 * 1024 * 1024
    const val TAG_LEN = 16
    private const val IV_LEN = 12
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val IO_BUF = 256 * 1024

    // ---------------------------------------------------------------- 头部

    class Header(
        val chunkSize: Int,
        val plainSize: Long,
        val name: String,
        val ivs: List<ByteArray>,
        val dataStart: Long
    ) {
        val chunkCount: Int = ((plainSize + chunkSize - 1) / chunkSize).toInt()

        fun plainLenOf(index: Int): Int =
            minOf(chunkSize.toLong(), plainSize - index.toLong() * chunkSize).toInt()

        fun cipherOffsetOf(index: Int): Long =
            dataStart + index.toLong() * (chunkSize + TAG_LEN)
    }

    // ---------------------------------------------------------------- 加密

    /**
     * 把 [src] 分块加密到 [dst]。成功后 [src] 不会被删，由调用方处理。
     */
    fun encrypt(src: File, dst: File, displayName: String): Boolean {
        if (!src.isFile || src.length() == 0L) return false
        dst.parentFile?.mkdirs()

        return try {
            val key = VaultCrypto.obtainKey()
            val plainSize = src.length()
            val chunkSize = CHUNK_SIZE
            val chunkCount = ((plainSize + chunkSize - 1) / chunkSize).toInt()

            // 每块一个独立 Cipher，init 时各自生成随机 IV
            val ciphers = ArrayList<Cipher>(chunkCount)
            repeat(chunkCount) {
                val c = Cipher.getInstance(TRANSFORM)
                c.init(Cipher.ENCRYPT_MODE, key)
                ciphers += c
            }

            FileOutputStream(dst).use { fos ->
                val out = fos.buffered(IO_BUF)
                val header = DataOutputStream(out)

                header.write(MAGIC.toByteArray(Charsets.US_ASCII))
                header.writeByte(VERSION)
                header.writeInt(chunkSize)
                header.writeLong(plainSize)

                val nameBytes = displayName.toByteArray(Charsets.UTF_8)
                val safeName = if (nameBytes.size > 4096) nameBytes.copyOf(4096) else nameBytes
                header.writeShort(safeName.size)
                header.write(safeName)

                header.writeByte(IV_LEN)
                ciphers.forEach { header.write(it.iv) }
                header.flush()

                FileInputStream(src).use { fis ->
                    val buf = ByteArray(chunkSize)
                    for (index in 0 until chunkCount) {
                        val want = minOf(
                            chunkSize.toLong(),
                            plainSize - index.toLong() * chunkSize
                        ).toInt()

                        var read = 0
                        while (read < want) {
                            val n = fis.read(buf, read, want - read)
                            if (n < 0) break
                            read += n
                        }
                        if (read <= 0) break

                        out.write(ciphers[index].doFinal(buf, 0, read))
                    }
                }
                out.flush()
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "chunked encrypt failed: ${src.name}", e)
            runCatching { dst.delete() }
            false
        }
    }

    // ---------------------------------------------------------------- 解析

    /** 是不是 VSE2 分块格式 */
    fun isChunked(file: File): Boolean {
        if (!file.isFile || file.length() < 32) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val magic = ByteArray(4)
                raf.readFully(magic)
                String(magic, Charsets.US_ASCII) == MAGIC
            }
        } catch (e: Throwable) {
            false
        }
    }

    /** 读头部；不是 VSE2 或损坏则返回 null */
    fun openHeader(file: File): Header? {
        if (!file.isFile || file.length() < 32) return null

        return try {
            DataInputStream(FileInputStream(file).buffered(IO_BUF)).use { dis ->
                val magic = ByteArray(4)
                dis.readFully(magic)
                if (String(magic, Charsets.US_ASCII) != MAGIC) return null

                val version = dis.readByte().toInt()
                if (version != VERSION) return null

                val chunkSize = dis.readInt()
                if (chunkSize <= 0 || chunkSize > 64 * 1024 * 1024) return null

                val plainSize = dis.readLong()
                if (plainSize <= 0) return null

                val nameLen = dis.readUnsignedShort()
                val nameBytes = ByteArray(nameLen)
                if (nameLen > 0) dis.readFully(nameBytes)
                val name = runCatching { String(nameBytes, Charsets.UTF_8) }.getOrDefault("")

                val ivLen = dis.readUnsignedByte()
                if (ivLen !in 1..32) return null

                val chunkCount = ((plainSize + chunkSize - 1) / chunkSize).toInt()
                if (chunkCount <= 0 || chunkCount > 2_000_000) return null

                val ivs = ArrayList<ByteArray>(chunkCount)
                repeat(chunkCount) {
                    val iv = ByteArray(ivLen)
                    dis.readFully(iv)
                    ivs += iv
                }

                // 用文件总长反推数据区起点，比手算 header 长度可靠
                val dataStart = file.length() - (plainSize + chunkCount.toLong() * TAG_LEN)
                if (dataStart <= 0) return null

                Header(chunkSize, plainSize, name, ivs, dataStart)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "openHeader failed: ${file.name}", e)
            null
        }
    }

    // ---------------------------------------------------------------- 解密

    /** 单独解一块。失败返回 null */
    fun decryptChunk(raf: RandomAccessFile, header: Header, index: Int): ByteArray? {
        if (index < 0 || index >= header.chunkCount) return null

        return try {
            val plainLen = header.plainLenOf(index)
            val cipherLen = plainLen + TAG_LEN

            raf.seek(header.cipherOffsetOf(index))
            val encrypted = ByteArray(cipherLen)
            raf.readFully(encrypted)

            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(
                Cipher.DECRYPT_MODE,
                VaultCrypto.obtainKey(),
                GCMParameterSpec(TAG_BITS, header.ivs[index])
            )
            cipher.doFinal(encrypted)
        } catch (e: Throwable) {
            Log.e(TAG, "decryptChunk $index failed", e)
            null
        }
    }

    /**
     * 整体解密到 [dst]。自动识别 VSE1（整块）和 VSE2（分块）。
     * 导出到下载目录时用这个。
     */
    fun decryptAll(src: File, dst: File): Boolean {
        val header = openHeader(src)
        if (header == null) {
            // 老格式（VSE1）或压根不是我们的文件
            return VaultCrypto.decrypt(src, dst)
        }
        dst.parentFile?.mkdirs()

        return try {
            RandomAccessFile(src, "r").use { raf ->
                FileOutputStream(dst).use { raw ->
                    val out = raw.buffered(IO_BUF)
                    for (i in 0 until header.chunkCount) {
                        val plain = decryptChunk(raf, header, i)
                            ?: throw IllegalStateException("chunk $i corrupted")
                        out.write(plain)
                    }
                    out.flush()
                }
            }
            if (dst.length() != header.plainSize) {
                throw IllegalStateException("size mismatch: ${dst.length()} != ${header.plainSize}")
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "decryptAll failed: ${src.name}", e)
            runCatching { dst.delete() }
            false
        }
    }

    // ---------------------------------------------------------------- 流式播放

    /**
     * 给 MediaPlayer 用的数据源。
     *
     * 播放器读哪一段就解哪一块，全程不落临时文件。
     * 内部留 3 块 LRU 缓存，避免播放器反复读同一区域时重复解密。
     */
    class MediaSource(
        file: File,
        private val header: Header,
        cacheSlots: Int = 3
    ) : MediaDataSource() {

        private var raf: RandomAccessFile? = RandomAccessFile(file, "r")
        private val lock = Any()

        private val cachedIndex = IntArray(cacheSlots) { -1 }
        private val cachedData = arrayOfNulls<ByteArray>(cacheSlots)
        private var clock = 0

        override fun getSize(): Long = header.plainSize

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            synchronized(lock) {
                val file = raf ?: return -1
                if (position < 0 || position >= header.plainSize) return -1
                if (size <= 0) return 0

                var pos = position
                var written = 0
                var remain = size

                while (remain > 0 && pos < header.plainSize) {
                    val chunkIndex = (pos / header.chunkSize).toInt()
                    val inChunk = (pos % header.chunkSize).toInt()

                    val plain = chunkOf(file, chunkIndex)
                        ?: return if (written > 0) written else -1

                    val avail = minOf(remain, plain.size - inChunk)
                    if (avail <= 0) break

                    System.arraycopy(plain, inChunk, buffer, offset + written, avail)
                    written += avail
                    pos += avail
                    remain -= avail
                }

                return if (written > 0) written else -1
            }
        }

        private fun chunkOf(file: RandomAccessFile, index: Int): ByteArray? {
            for (i in cachedIndex.indices) {
                if (cachedIndex[i] == index) {
                    cachedData[i]?.let { return it }
                }
            }

            val bytes = decryptChunk(file, header, index) ?: return null
            val slot = clock % cachedIndex.size
            clock++
            cachedIndex[slot] = index
            cachedData[slot] = bytes
            return bytes
        }

        override fun close() {
            synchronized(lock) {
                runCatching { raf?.close() }
                raf = null
                cachedIndex.fill(-1)
                cachedData.fill(null)
            }
        }
    }
}
