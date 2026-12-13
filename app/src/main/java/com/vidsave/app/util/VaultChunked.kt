package com.vidsave.app.util

import android.media.MediaDataSource
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Arrays
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * 分块信封加密格式（VSE3，向后只读兼容 VSE2），专治大文件与高频 seek。
 *
 * ## VSE3 信封加密（4.4.7+）
 * - 每个文件随机生成 32 字节 256-bit DEK 与 16 字节随机 fileId；
 * - 仅用 Android Keystore KEK（或测试注入的 SecretKey）通过 AES-GCM 包裹这 32 字节 DEK
 *   （全片仅 1 次 Keystore IPC）；
 * - 视频本体在用户态用 `SecretKeySpec(dek, "AES")` 按 512KB 分块跑 AES-256-GCM；
 * - 每个分块强制绑定 AAD（魔数/版本 + fileId + chunkIndex + chunkCount + chunkSize + plainSize），
 *   防止块重排、截断、跨文件替换。
 *
 * ## VSE3 文件布局
 * ```
 * "VSE3"                  4   魔数
 * version                 1   3
 * chunkSize               4   每块明文大小（默认 512KB）
 * plainSize               8   原始文件大小
 * nameLen                 2   文件名长度（<= 4096）
 * name                    n   UTF-8 文件名
 * wrappedDekIv           12   KEK 包裹 DEK 使用的 GCM IV
 * wrappedDekCiphertext   48   32B DEK + 16B GCM tag
 * fileId                 16   随机文件唯一标识
 * ivLen                   1   每个分块 IV 的长度（12）
 * iv[0..N-1]              N*ivLen
 * chunk data              ... 每块 = 明文长度 + 16 字节 GCM tag
 * ```
 *
 * ## 兼容 VSE2 文件布局（只读）
 * ```
 * "VSE2"                  4   魔数
 * version                 1   2
 * chunkSize               4
 * plainSize               8
 * nameLen                 2
 * name                    n
 * ivLen                   1
 * iv[0..N-1]              N*ivLen
 * chunk data              ...
 * ```
 */
object VaultChunked {

    private const val TAG = "VidSave"

    const val MAGIC_V2 = "VSE2"
    const val VERSION_V2 = 2
    const val MAGIC_V3 = "VSE3"
    const val VERSION_V3 = 3

    const val CHUNK_SIZE = 512 * 1024
    const val TAG_LEN = 16
    private const val IV_LEN = 12
    private const val DEK_LEN = 32
    private const val WRAPPED_DEK_LEN = DEK_LEN + TAG_LEN
    private const val FILE_ID_LEN = 16
    private const val MAX_NAME_LEN = 4096
    private const val MAX_CHUNK_SIZE = 64 * 1024 * 1024
    private const val MAX_CHUNK_COUNT = 2_000_000

    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val IO_BUF = 256 * 1024
    private const val MAX_PARALLEL_WORKERS = 4

    private val THREAD_RNG = object : ThreadLocal<SecureRandom>() {
        override fun initialValue(): SecureRandom = SecureRandom()
    }

    // ---------------------------------------------------------------- 头部与 AAD

    class Header(
        val chunkSize: Int,
        val plainSize: Long,
        val name: String,
        val ivs: List<ByteArray>,
        val dataStart: Long,
        val version: Int = VERSION_V2,
        val wrappedDekIv: ByteArray? = null,
        val wrappedDekCiphertext: ByteArray? = null,
        val fileId: ByteArray? = null
    ) {
        val chunkCount: Int = ((plainSize - 1L) / chunkSize.toLong() + 1L).toInt()
        val isVse3: Boolean get() = version == VERSION_V3

        fun plainLenOf(index: Int): Int =
            minOf(chunkSize.toLong(), plainSize - index.toLong() * chunkSize).toInt()

        fun cipherOffsetOf(index: Int): Long =
            dataStart + index.toLong() * (chunkSize + TAG_LEN)
    }

    private class Vse3Envelope(
        val dataKey: SecretKey,
        val wrappedDekIv: ByteArray,
        val wrappedDekCiphertext: ByteArray,
        val fileId: ByteArray
    )

    private class EncryptedChunk(
        val index: Int,
        val iv: ByteArray,
        val cipherBytes: ByteArray
    )

    internal fun buildChunkAad(
        fileId: ByteArray,
        chunkIndex: Int,
        chunkCount: Int,
        chunkSize: Int,
        plainSize: Long
    ): ByteArray {
        val buf = ByteBuffer.allocate(4 + 1 + FILE_ID_LEN + 4 + 4 + 4 + 8)
        buf.put(MAGIC_V3.toByteArray(Charsets.US_ASCII))
        buf.put(VERSION_V3.toByte())
        buf.put(fileId, 0, FILE_ID_LEN)
        buf.putInt(chunkIndex)
        buf.putInt(chunkCount)
        buf.putInt(chunkSize)
        buf.putLong(plainSize)
        return buf.array()
    }

    private fun buildDekWrapAad(fileId: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(4 + 1 + FILE_ID_LEN)
        buf.put(MAGIC_V3.toByteArray(Charsets.US_ASCII))
        buf.put(VERSION_V3.toByte())
        buf.put(fileId, 0, FILE_ID_LEN)
        return buf.array()
    }

    private fun createVse3Envelope(kek: SecretKey): Vse3Envelope {
        val rng = THREAD_RNG.get()!!
        val fileId = ByteArray(FILE_ID_LEN).also { rng.nextBytes(it) }
        val dekBytes = ByteArray(DEK_LEN).also { rng.nextBytes(it) }
        return try {
            val wrapCipher = Cipher.getInstance(TRANSFORM)
            wrapCipher.init(Cipher.ENCRYPT_MODE, kek)
            wrapCipher.updateAAD(buildDekWrapAad(fileId))
            val wrappedDekIv = wrapCipher.iv
            require(wrappedDekIv.size == IV_LEN) { "unexpected wrap iv size ${wrappedDekIv.size}" }
            val wrappedDekCiphertext = wrapCipher.doFinal(dekBytes)
            require(wrappedDekCiphertext.size == WRAPPED_DEK_LEN) {
                "unexpected wrapped dek size ${wrappedDekCiphertext.size}"
            }
            val dataKey = SecretKeySpec(dekBytes, "AES")
            Vse3Envelope(dataKey, wrappedDekIv, wrappedDekCiphertext, fileId)
        } finally {
            Arrays.fill(dekBytes, 0.toByte())
        }
    }

    internal fun resolveDataKey(header: Header, kek: SecretKey): SecretKey {
        if (!header.isVse3) return kek
        val wrappedIv = header.wrappedDekIv
            ?: throw IOException("Missing VSE3 wrappedDekIv")
        val wrappedCt = header.wrappedDekCiphertext
            ?: throw IOException("Missing VSE3 wrappedDekCiphertext")
        val fileId = header.fileId
            ?: throw IOException("Missing VSE3 fileId")
        val dekBytes = try {
            val unwrapCipher = Cipher.getInstance(TRANSFORM)
            unwrapCipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(TAG_BITS, wrappedIv))
            unwrapCipher.updateAAD(buildDekWrapAad(fileId))
            unwrapCipher.doFinal(wrappedCt)
        } catch (e: Throwable) {
            throw IOException("Failed to unwrap VSE3 DEK", e)
        }
        return try {
            if (dekBytes.size != DEK_LEN) {
                throw IOException("Unexpected unwrapped DEK size: ${dekBytes.size}")
            }
            SecretKeySpec(dekBytes, "AES")
        } finally {
            Arrays.fill(dekBytes, 0.toByte())
        }
    }

    internal fun parallelWorkersFor(chunkCount: Int): Int {
        if (chunkCount <= 1) return 1
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        return minOf(MAX_PARALLEL_WORKERS, cores, chunkCount)
    }

    // ---------------------------------------------------------------- 加密（VSE3）

    /**
     * 把 [src] 按 VSE3 信封分块加密到 [dst]。成功后 [src] 不会被删，由调用方处理。
     */
    fun encrypt(src: File, dst: File, displayName: String): Boolean {
        if (!src.isFile || src.length() == 0L) return false
        return try {
            val kek = VaultCrypto.obtainKey()
            encryptWithKey(src, dst, displayName, kek, CHUNK_SIZE, parallel = true)
        } catch (e: Throwable) {
            Log.e(TAG, "chunked encrypt failed: ${src.name}", e)
            runCatching { dst.delete() }
            false
        }
    }

    internal fun encryptWithKey(
        src: File,
        dst: File,
        displayName: String,
        key: SecretKey,
        chunkSize: Int = CHUNK_SIZE,
        parallel: Boolean = true
    ): Boolean {
        if (!src.isFile || src.length() == 0L || chunkSize <= 0 || chunkSize > MAX_CHUNK_SIZE) return false
        dst.parentFile?.mkdirs()

        val plainSize = src.length()
        val chunkCountLong = (plainSize - 1L) / chunkSize.toLong() + 1L
        if (chunkCountLong <= 0L || chunkCountLong > MAX_CHUNK_COUNT.toLong()) return false
        val chunkCount = chunkCountLong.toInt()

        val envelope = try {
            createVse3Envelope(key)
        } catch (e: Throwable) {
            Log.e(TAG, "vse3 envelope init failed: ${src.name}", e)
            return false
        }

        if (parallel && chunkCount >= 2) {
            val parallelOk = try {
                encryptParallelV3(src, dst, envelope, chunkSize, plainSize, chunkCount)
                true
            } catch (e: Throwable) {
                Log.w(TAG, "parallel encrypt fallback to sequential: ${src.name}", e)
                runCatching { dst.delete() }
                false
            }
            if (parallelOk) return true
        }

        return try {
            encryptSequentialV3(src, dst, envelope, chunkSize, plainSize, chunkCount)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "chunked encrypt failed: ${src.name}", e)
            runCatching { dst.delete() }
            false
        }
    }

    private fun writeV3HeaderPrefix(
        header: DataOutputStream,
        chunkSize: Int,
        plainSize: Long,
        safeName: ByteArray,
        envelope: Vse3Envelope,
        ivTable: ByteArray
    ) {
        header.write(MAGIC_V3.toByteArray(Charsets.US_ASCII))
        header.writeByte(VERSION_V3)
        header.writeInt(chunkSize)
        header.writeLong(plainSize)
        header.writeShort(safeName.size)
        header.write(safeName)
        header.write(envelope.wrappedDekIv)
        header.write(envelope.wrappedDekCiphertext)
        header.write(envelope.fileId)
        header.writeByte(IV_LEN)
        header.write(ivTable)
        header.flush()
    }

    private fun vse3IvTableOffset(safeNameLen: Int): Long =
        (4 + 1 + 4 + 8 + 2 + safeNameLen + IV_LEN + WRAPPED_DEK_LEN + FILE_ID_LEN + 1).toLong()

    private fun encryptParallelV3(
        src: File,
        dst: File,
        envelope: Vse3Envelope,
        chunkSize: Int,
        plainSize: Long,
        chunkCount: Int
    ) {
        val workers = parallelWorkersFor(chunkCount)
        val maxInFlight = workers * 2

        // VSE3 不在文件头落盘明文标题，统一写入空名称（原始标题仅保存在内部元数据索引中）
        val safeName = ByteArray(0)
        val ivTableOffset = vse3IvTableOffset(safeName.size)
        val ivTable = ByteArray(chunkCount * IV_LEN)

        val threadId = AtomicInteger(1)
        val pool = Executors.newFixedThreadPool(workers) { r ->
            Thread(r, "vault-enc-${threadId.getAndIncrement()}").apply { isDaemon = true }
        }
        val localCipher = object : ThreadLocal<Cipher>() {
            override fun initialValue(): Cipher = Cipher.getInstance(TRANSFORM)
        }
        val inFlight = ArrayDeque<Future<EncryptedChunk>>(maxInFlight + 1)

        try {
            FileOutputStream(dst).use { fos ->
                val out = fos.buffered(IO_BUF)
                val header = DataOutputStream(out)
                writeV3HeaderPrefix(header, chunkSize, plainSize, safeName, envelope, ivTable)

                fun drainOne() {
                    val res = inFlight.removeFirst().get()
                    System.arraycopy(res.iv, 0, ivTable, res.index * IV_LEN, IV_LEN)
                    out.write(res.cipherBytes)
                }

                FileInputStream(src).use { fis ->
                    for (index in 0 until chunkCount) {
                        val want = minOf(
                            chunkSize.toLong(),
                            plainSize - index.toLong() * chunkSize
                        ).toInt()
                        val plain = ByteArray(want)
                        var read = 0
                        while (read < want) {
                            val n = fis.read(plain, read, want - read)
                            if (n < 0) break
                            read += n
                        }
                        if (read != want) {
                            throw IOException("unexpected EOF while reading chunk $index ($read != $want)")
                        }

                        val chunkLen = read
                        inFlight.addLast(
                            pool.submit(
                                Callable {
                                    val c = localCipher.get()!!
                                    val iv = ByteArray(IV_LEN).also { THREAD_RNG.get()!!.nextBytes(it) }
                                    c.init(Cipher.ENCRYPT_MODE, envelope.dataKey, GCMParameterSpec(TAG_BITS, iv))
                                    c.updateAAD(
                                        buildChunkAad(envelope.fileId, index, chunkCount, chunkSize, plainSize)
                                    )
                                    val enc = c.doFinal(plain, 0, chunkLen)
                                    EncryptedChunk(index, iv, enc)
                                }
                            )
                        )
                        if (inFlight.size >= maxInFlight) {
                            drainOne()
                        }
                    }
                }

                while (inFlight.isNotEmpty()) {
                    drainOne()
                }
                out.flush()
            }

            RandomAccessFile(dst, "rw").use { raf ->
                raf.seek(ivTableOffset)
                raf.write(ivTable)
            }
        } finally {
            while (inFlight.isNotEmpty()) {
                runCatching { inFlight.removeFirst().cancel(true) }
            }
            runCatching {
                pool.shutdownNow()
                pool.awaitTermination(2, TimeUnit.SECONDS)
            }
        }
    }

    private fun encryptSequentialV3(
        src: File,
        dst: File,
        envelope: Vse3Envelope,
        chunkSize: Int,
        plainSize: Long,
        chunkCount: Int
    ) {
        // VSE3 不在文件头落盘明文标题，统一写入空名称（原始标题仅保存在内部元数据索引中）
        val safeName = ByteArray(0)
        val ivTableOffset = vse3IvTableOffset(safeName.size)
        val ivTable = ByteArray(chunkCount * IV_LEN)

        val cipher = Cipher.getInstance(TRANSFORM)
        val rng = THREAD_RNG.get()!!
        val plainBuf = ByteArray(chunkSize)
        val encBuf = ByteArray(chunkSize + TAG_LEN + 32)
        val iv = ByteArray(IV_LEN)

        FileOutputStream(dst).use { fos ->
            val out = fos.buffered(IO_BUF)
            val header = DataOutputStream(out)
            writeV3HeaderPrefix(header, chunkSize, plainSize, safeName, envelope, ivTable)

            FileInputStream(src).use { fis ->
                for (index in 0 until chunkCount) {
                    val want = minOf(
                        chunkSize.toLong(),
                        plainSize - index.toLong() * chunkSize
                    ).toInt()

                    var read = 0
                    while (read < want) {
                        val n = fis.read(plainBuf, read, want - read)
                        if (n < 0) break
                        read += n
                    }
                    if (read != want) {
                        throw IOException("unexpected EOF while reading chunk $index ($read != $want)")
                    }

                    rng.nextBytes(iv)
                    System.arraycopy(iv, 0, ivTable, index * IV_LEN, IV_LEN)

                    cipher.init(Cipher.ENCRYPT_MODE, envelope.dataKey, GCMParameterSpec(TAG_BITS, iv))
                    cipher.updateAAD(
                        buildChunkAad(envelope.fileId, index, chunkCount, chunkSize, plainSize)
                    )
                    val encLen = cipher.doFinal(plainBuf, 0, read, encBuf, 0)
                    out.write(encBuf, 0, encLen)
                }
            }
            out.flush()
        }

        RandomAccessFile(dst, "rw").use { raf ->
            raf.seek(ivTableOffset)
            raf.write(ivTable)
        }
    }

    // ---------------------------------------------------------------- 解析（兼容 VSE2 + VSE3）

    /** 是不是 VSE2 或 VSE3 分块格式 */
    fun isChunked(file: File): Boolean {
        if (!file.isFile || file.length() < 32) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val magic = ByteArray(4)
                raf.readFully(magic)
                val m = String(magic, Charsets.US_ASCII)
                m == MAGIC_V3 || m == MAGIC_V2
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 读头部（兼容 VSE3 与 VSE2）；畸形头或长度不匹配返回 null。
     *
     * 使用无溢出算术计算 `chunkCount`，并在分配 `ivs` 数组前严格校验：
     * `file.length() == expectedHeaderLen + plainSize + chunkCount * TAG_LEN`
     * 防止畸形 `plainSize` 触发 OOM 或越界读。
     */
    fun openHeader(file: File): Header? {
        val fileLen = if (file.isFile) file.length() else return null
        if (fileLen < 32L) return null

        return try {
            DataInputStream(FileInputStream(file).buffered(IO_BUF)).use { dis ->
                val magicBytes = ByteArray(4)
                dis.readFully(magicBytes)
                val magic = String(magicBytes, Charsets.US_ASCII)

                val version = dis.readByte().toInt()
                val isV3 = when {
                    magic == MAGIC_V3 && version == VERSION_V3 -> true
                    magic == MAGIC_V2 && version == VERSION_V2 -> false
                    else -> return null
                }

                val chunkSize = dis.readInt()
                if (chunkSize <= 0 || chunkSize > MAX_CHUNK_SIZE) return null

                val plainSize = dis.readLong()
                if (plainSize <= 0L || plainSize > fileLen) return null

                val nameLen = dis.readUnsignedShort()
                if (nameLen > MAX_NAME_LEN) return null
                val nameBytes = ByteArray(nameLen)
                if (nameLen > 0) dis.readFully(nameBytes)
                val name = runCatching { String(nameBytes, Charsets.UTF_8) }.getOrDefault("")

                var wrappedDekIv: ByteArray? = null
                var wrappedDekCiphertext: ByteArray? = null
                var fileId: ByteArray? = null
                val fixedHeaderBeforeIvs: Long
                if (isV3) {
                    wrappedDekIv = ByteArray(IV_LEN).also { dis.readFully(it) }
                    wrappedDekCiphertext = ByteArray(WRAPPED_DEK_LEN).also { dis.readFully(it) }
                    fileId = ByteArray(FILE_ID_LEN).also { dis.readFully(it) }
                    fixedHeaderBeforeIvs =
                        (4 + 1 + 4 + 8 + 2 + nameLen + IV_LEN + WRAPPED_DEK_LEN + FILE_ID_LEN + 1).toLong()
                } else {
                    fixedHeaderBeforeIvs = (4 + 1 + 4 + 8 + 2 + nameLen + 1).toLong()
                }

                val ivLen = dis.readUnsignedByte()
                if (isV3) {
                    if (ivLen != IV_LEN) return null
                } else {
                    if (ivLen !in 1..32) return null
                }

                // 无溢出计算 chunkCount
                val chunkCountLong = (plainSize - 1L) / chunkSize.toLong() + 1L
                if (chunkCountLong <= 0L || chunkCountLong > MAX_CHUNK_COUNT.toLong()) return null
                val chunkCount = chunkCountLong.toInt()

                // 分配 ivs 数组前，严格无溢出校验文件总长
                val ivTableBytes = chunkCountLong * ivLen.toLong()
                val expectedHeaderLen = fixedHeaderBeforeIvs + ivTableBytes
                if (expectedHeaderLen <= 0L || expectedHeaderLen > fileLen) return null

                val remainingAfterHeader = fileLen - expectedHeaderLen
                val totalTagBytes = chunkCountLong * TAG_LEN.toLong()
                if (totalTagBytes > remainingAfterHeader) return null
                if (remainingAfterHeader - totalTagBytes != plainSize) return null

                val ivs = ArrayList<ByteArray>(chunkCount)
                repeat(chunkCount) {
                    val iv = ByteArray(ivLen)
                    dis.readFully(iv)
                    ivs += iv
                }

                Header(
                    chunkSize = chunkSize,
                    plainSize = plainSize,
                    name = name,
                    ivs = ivs,
                    dataStart = expectedHeaderLen,
                    version = version,
                    wrappedDekIv = wrappedDekIv,
                    wrappedDekCiphertext = wrappedDekCiphertext,
                    fileId = fileId
                )
            }
        } catch (e: Throwable) {
            Log.e(TAG, "openHeader failed: ${file.name}", e)
            null
        }
    }

    // ---------------------------------------------------------------- 解密（兼容 VSE2 + VSE3）

    @Throws(IOException::class)
    private fun decryptChunkOrThrow(
        raf: RandomAccessFile,
        header: Header,
        index: Int,
        dataKey: SecretKey,
        cipher: Cipher,
        reusableEncBuf: ByteArray?
    ): ByteArray {
        if (index < 0 || index >= header.chunkCount) {
            throw IOException("Chunk index out of bounds: $index (count=${header.chunkCount})")
        }

        return try {
            val plainLen = header.plainLenOf(index)
            val cipherLen = plainLen + TAG_LEN

            raf.seek(header.cipherOffsetOf(index))
            val encrypted = if (reusableEncBuf != null && reusableEncBuf.size >= cipherLen) {
                reusableEncBuf
            } else {
                ByteArray(cipherLen)
            }
            raf.readFully(encrypted, 0, cipherLen)

            cipher.init(
                Cipher.DECRYPT_MODE,
                dataKey,
                GCMParameterSpec(TAG_BITS, header.ivs[index])
            )
            if (header.isVse3) {
                val fid = header.fileId ?: throw IOException("Missing VSE3 fileId")
                cipher.updateAAD(
                    buildChunkAad(fid, index, header.chunkCount, header.chunkSize, header.plainSize)
                )
            }
            cipher.doFinal(encrypted, 0, cipherLen)
        } catch (e: IOException) {
            throw e
        } catch (e: Throwable) {
            throw IOException("GCM verification or decrypt failed at chunk $index", e)
        }
    }

    private fun decryptChunkReusable(
        raf: RandomAccessFile,
        header: Header,
        index: Int,
        dataKey: SecretKey,
        cipher: Cipher,
        reusableEncBuf: ByteArray?
    ): ByteArray? = try {
        decryptChunkOrThrow(raf, header, index, dataKey, cipher, reusableEncBuf)
    } catch (e: Throwable) {
        Log.e(TAG, "decryptChunk $index failed", e)
        null
    }

    private class DecryptCancelledException : RuntimeException()

    /**
     * 整体解密到 [dst]。自动识别 VSE1（整块）、VSE2 与 VSE3（分块）。
     * 导出到下载目录时用这个。多块走 4 线程并行解密 + 有界有序落盘。
     */
    fun decryptAll(
        src: File,
        dst: File,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (isCancelled()) {
            runCatching { dst.delete() }
            return false
        }
        val header = openHeader(src)
        if (header == null) {
            // 老格式（VSE1）或压根不是分块文件
            return VaultCrypto.decrypt(src, dst, isCancelled)
        }
        return try {
            decryptAllWithKey(
                src,
                dst,
                header,
                VaultCrypto.obtainKey(),
                parallel = true,
                isCancelled = isCancelled
            )
        } catch (e: Throwable) {
            Log.e(TAG, "decryptAll failed: ${src.name}", e)
            runCatching { dst.delete() }
            false
        }
    }

    internal fun decryptAllWithKey(
        src: File,
        dst: File,
        header: Header,
        key: SecretKey,
        parallel: Boolean = true,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (isCancelled()) {
            runCatching { dst.delete() }
            return false
        }
        val parent = dst.parentFile
        parent?.mkdirs()
        val tmp = File(parent, "${dst.name}.${System.nanoTime()}.tmp")

        val dataKey = try {
            resolveDataKey(header, key)
        } catch (e: Throwable) {
            Log.e(TAG, "decryptAll unwrap key failed: ${src.name}", e)
            runCatching { tmp.delete() }
            runCatching { dst.delete() }
            return false
        }

        return try {
            var written = false
            if (parallel && header.chunkCount >= 2) {
                written = try {
                    decryptAllParallel(src, tmp, header, dataKey, isCancelled)
                    true
                } catch (_: DecryptCancelledException) {
                    runCatching { tmp.delete() }
                    runCatching { dst.delete() }
                    return false
                } catch (e: Throwable) {
                    if (isCancelled()) {
                        runCatching { tmp.delete() }
                        runCatching { dst.delete() }
                        return false
                    }
                    Log.w(TAG, "parallel decrypt fallback to sequential: ${src.name}", e)
                    runCatching { tmp.delete() }
                    false
                }
            }

            if (!written) {
                if (isCancelled()) {
                    runCatching { tmp.delete() }
                    runCatching { dst.delete() }
                    return false
                }
                decryptAllSequential(src, tmp, header, dataKey, isCancelled)
            }

            if (isCancelled()) {
                runCatching { tmp.delete() }
                runCatching { dst.delete() }
                return false
            }
            if (!FormatUtil.atomicMove(tmp, dst)) {
                throw IOException("atomic rename failed: ${tmp.name} -> ${dst.name}")
            }
            true
        } catch (_: DecryptCancelledException) {
            runCatching { tmp.delete() }
            runCatching { dst.delete() }
            false
        } catch (e: Throwable) {
            Log.e(TAG, "decryptAll failed: ${src.name}", e)
            runCatching { tmp.delete() }
            runCatching { dst.delete() }
            false
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun decryptAllParallel(
        src: File,
        dst: File,
        header: Header,
        dataKey: SecretKey,
        isCancelled: () -> Boolean = { false }
    ) {
        val workers = parallelWorkersFor(header.chunkCount)
        val maxInFlight = workers * 2
        val threadId = AtomicInteger(1)
        val pool = Executors.newFixedThreadPool(workers) { r ->
            Thread(r, "vault-dec-${threadId.getAndIncrement()}").apply { isDaemon = true }
        }
        val localCipher = object : ThreadLocal<Cipher>() {
            override fun initialValue(): Cipher = Cipher.getInstance(TRANSFORM)
        }
        val inFlight = ArrayDeque<Future<ByteArray>>(maxInFlight + 1)

        try {
            RandomAccessFile(src, "r").use { raf ->
                FileOutputStream(dst).use { raw ->
                    val out = raw.buffered(IO_BUF)
                    raf.seek(header.dataStart)

                    for (i in 0 until header.chunkCount) {
                        if (isCancelled()) throw DecryptCancelledException()
                        val cipherLen = header.plainLenOf(i) + TAG_LEN
                        val encBytes = ByteArray(cipherLen)
                        raf.readFully(encBytes, 0, cipherLen)
                        val iv = header.ivs[i]
                        val chunkIndex = i

                        inFlight.addLast(
                            pool.submit(
                                Callable {
                                    if (isCancelled()) throw DecryptCancelledException()
                                    val c = localCipher.get()!!
                                    c.init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(TAG_BITS, iv))
                                    if (header.isVse3) {
                                        val fid = header.fileId ?: throw IOException("Missing VSE3 fileId")
                                        c.updateAAD(
                                            buildChunkAad(
                                                fid,
                                                chunkIndex,
                                                header.chunkCount,
                                                header.chunkSize,
                                                header.plainSize
                                            )
                                        )
                                    }
                                    c.doFinal(encBytes, 0, cipherLen)
                                }
                            )
                        )
                        if (inFlight.size >= maxInFlight) {
                            if (isCancelled()) throw DecryptCancelledException()
                            out.write(inFlight.removeFirst().get())
                        }
                    }

                    while (inFlight.isNotEmpty()) {
                        if (isCancelled()) throw DecryptCancelledException()
                        out.write(inFlight.removeFirst().get())
                    }
                    out.flush()
                }
            }
            if (isCancelled()) throw DecryptCancelledException()
            if (dst.length() != header.plainSize) {
                throw IllegalStateException("size mismatch: ${dst.length()} != ${header.plainSize}")
            }
        } finally {
            while (inFlight.isNotEmpty()) {
                runCatching { inFlight.removeFirst().cancel(true) }
            }
            runCatching {
                pool.shutdownNow()
                pool.awaitTermination(2, TimeUnit.SECONDS)
            }
        }
    }

    private fun decryptAllSequential(
        src: File,
        dst: File,
        header: Header,
        dataKey: SecretKey,
        isCancelled: () -> Boolean = { false }
    ) {
        val cipher = Cipher.getInstance(TRANSFORM)
        val encBuf = ByteArray(header.chunkSize + TAG_LEN)
        val plainBuf = ByteArray(header.chunkSize + TAG_LEN + 32)

        RandomAccessFile(src, "r").use { raf ->
            FileOutputStream(dst).use { raw ->
                val out = raw.buffered(IO_BUF)
                for (i in 0 until header.chunkCount) {
                    if (isCancelled()) throw DecryptCancelledException()
                    val plainLen = header.plainLenOf(i)
                    val cipherLen = plainLen + TAG_LEN
                    raf.seek(header.cipherOffsetOf(i))
                    raf.readFully(encBuf, 0, cipherLen)
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        dataKey,
                        GCMParameterSpec(TAG_BITS, header.ivs[i])
                    )
                    if (header.isVse3) {
                        val fid = header.fileId ?: throw IOException("Missing VSE3 fileId")
                        cipher.updateAAD(
                            buildChunkAad(fid, i, header.chunkCount, header.chunkSize, header.plainSize)
                        )
                    }
                    val decLen = cipher.doFinal(encBuf, 0, cipherLen, plainBuf, 0)
                    out.write(plainBuf, 0, decLen)
                }
                out.flush()
            }
        }
        if (isCancelled()) throw DecryptCancelledException()
        if (dst.length() != header.plainSize) {
            throw IllegalStateException("size mismatch: ${dst.length()} != ${header.plainSize}")
        }
    }

    // ---------------------------------------------------------------- 流式播放

    /** 打开 VSE2/VSE3 分块密文的流式解密数据源（兼容测试注入密钥）；非分块文件或失败返回 null */
    fun openMediaSource(file: File, kek: SecretKey? = null): MediaSource? {
        if (!file.isFile) return null
        val header = openHeader(file) ?: return null
        return runCatching {
            if (kek != null) MediaSource(file, header, kek = kek)
            else MediaSource(file, header)
        }.getOrNull()
    }

    /**
     * 给 MediaPlayer / ExoPlayer 用的流式解密数据源（支持 VSE3 与 VSE2）。
     *
     * 播放器读哪一段就解哪一块，全程不落临时文件：
     * - VSE3 仅在构造时调用 1 次 Keystore 解包 32B DEK，后续所有分块均在用户态 AES-256-GCM 解密；
     * - 6 块 LRU 缓存 + 双路后台预取；
     * - 任何 GCM 验签失败均向上抛出 [IOException]，绝不伪装成正常 EOF。
     */
    class MediaSource @JvmOverloads constructor(
        private val file: File,
        private val header: Header,
        private val cacheSlots: Int = 6,
        kek: SecretKey = VaultCrypto.obtainKey()
    ) : MediaDataSource() {

        init {
            require(cacheSlots >= 1) { "cacheSlots must be >= 1, got $cacheSlots" }
        }

        private val mainLock = Any()
        private val cacheLock = Any()

        @Volatile
        private var dataKey: SecretKey? = resolveDataKey(header, kek)
        private val mainCipher: Cipher = Cipher.getInstance(TRANSFORM)
        private val mainEncBuf: ByteArray = ByteArray(header.chunkSize + TAG_LEN)

        private var raf: RandomAccessFile? = null
        private val openedPrefetchRafs = CopyOnWriteArrayList<RandomAccessFile>()

        private class PrefetchWorkerState(
            val raf: RandomAccessFile,
            val cipher: Cipher,
            val encBuf: ByteArray
        )

        private val prefetchState = ThreadLocal<PrefetchWorkerState>()

        private val lruCache = LinkedHashMap<Int, ByteArray>(cacheSlots * 2, 0.75f, true)
        private val prefetchInFlight = HashMap<Int, Future<Boolean>>()
        private val failedChunks = HashSet<Int>()
        private var lastRequestedIndex: Int = -1

        @Volatile
        private var closed = false

        private val prefetchDepth: Int = minOf(2, (cacheSlots - 1).coerceAtLeast(0))

        private val prefetchThreadId = AtomicInteger(1)
        private val prefetchExecutor = Executors.newFixedThreadPool(prefetchDepth.coerceAtLeast(1)) { r ->
            Thread(r, "vault-prefetch-${prefetchThreadId.getAndIncrement()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }

        init {
            var opened: RandomAccessFile? = null
            try {
                if (header.chunkSize <= 0 || header.plainSize <= 0L || header.ivs.size < header.chunkCount) {
                    throw IOException("Invalid VSE header for ${file.name}")
                }
                opened = RandomAccessFile(file, "r")
                raf = opened
            } catch (e: Throwable) {
                runCatching { opened?.close() }
                runCatching { prefetchExecutor.shutdownNow() }
                throw e
            }
        }

        override fun getSize(): Long = header.plainSize

        @Throws(IOException::class)
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
            readAtStrict(position, buffer, offset, size)

        @Throws(IOException::class)
        fun readAtStrict(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (closed) throw IOException("VaultChunked.MediaSource is closed")
            if (position < 0L || position >= header.plainSize) return -1
            if (size <= 0) return 0

            var pos = position
            var written = 0
            var remain = size

            while (remain > 0 && pos < header.plainSize) {
                val chunkIndex = (pos / header.chunkSize).toInt()
                val inChunk = (pos % header.chunkSize).toInt()

                val copied = copyFromChunkStrict(chunkIndex, inChunk, buffer, offset + written, remain)
                if (copied <= 0) break

                written += copied
                pos += copied
                remain -= copied
            }

            return if (written > 0) written else -1
        }

        /**
         * 在 [cacheLock] 锁内完成 `System.arraycopy`，不将 `lruCache` 内部共享数组裸露给锁外，
         * 彻底消除与 [close] 清零缓冲区之间的并发竞态。
         */
        @Throws(IOException::class)
        private fun copyFromChunkStrict(
            index: Int,
            inChunk: Int,
            dst: ByteArray,
            dstOffset: Int,
            maxLen: Int
        ): Int {
            if (closed) throw IOException("VaultChunked.MediaSource is closed")

            val inFlight: Future<Boolean>?
            synchronized(cacheLock) {
                if (closed) throw IOException("VaultChunked.MediaSource is closed")
                if (lastRequestedIndex >= 0 && (index < lastRequestedIndex || index > lastRequestedIndex + 1)) {
                    cancelStalePrefetchLocked(index)
                }
                lastRequestedIndex = index

                lruCache[index]?.let { hit ->
                    schedulePrefetchAheadLocked(index)
                    val avail = minOf(maxLen, hit.size - inChunk)
                    if (avail > 0) System.arraycopy(hit, inChunk, dst, dstOffset, avail)
                    return avail
                }
                inFlight = prefetchInFlight[index]
            }

            if (inFlight != null) {
                if (closed) throw IOException("VaultChunked.MediaSource is closed")
                val prefetched = try {
                    inFlight.get()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted while waiting for prefetched chunk $index", e)
                } catch (_: Throwable) {
                    false
                }
                if (closed) throw IOException("VaultChunked.MediaSource is closed")
                if (prefetched) {
                    synchronized(cacheLock) {
                        if (closed) throw IOException("VaultChunked.MediaSource is closed")
                        lruCache[index]?.let { hit ->
                            schedulePrefetchAheadLocked(index)
                            val avail = minOf(maxLen, hit.size - inChunk)
                            if (avail > 0) System.arraycopy(hit, inChunk, dst, dstOffset, avail)
                            return avail
                        }
                    }
                }
            }

            if (closed) throw IOException("VaultChunked.MediaSource is closed")
            val bytes = synchronized(mainLock) {
                if (closed) throw IOException("VaultChunked.MediaSource is closed")
                val f = raf ?: throw IOException("VaultChunked.MediaSource file handle is closed")
                val key = dataKey ?: throw IOException("VaultChunked.MediaSource key is cleared")
                decryptChunkOrThrow(f, header, index, key, mainCipher, mainEncBuf)
            }

            synchronized(cacheLock) {
                if (closed) throw IOException("VaultChunked.MediaSource is closed")
                putCacheLocked(index, bytes)
                schedulePrefetchAheadLocked(index)
                val avail = minOf(maxLen, bytes.size - inChunk)
                if (avail > 0) System.arraycopy(bytes, inChunk, dst, dstOffset, avail)
                return avail
            }
        }

        private fun schedulePrefetchAheadLocked(currentIndex: Int) {
            for (offset in 1..prefetchDepth) {
                schedulePrefetchLocked(currentIndex + offset)
            }
        }

        private fun cancelStalePrefetchLocked(currentIndex: Int) {
            val keepRadius = prefetchDepth.coerceAtLeast(1)
            val it = prefetchInFlight.entries.iterator()
            while (it.hasNext()) {
                val (chunkIdx, future) = it.next()
                if (abs(chunkIdx - currentIndex) > keepRadius) {
                    runCatching { future.cancel(true) }
                    it.remove()
                }
            }
        }

        private fun putCacheLocked(index: Int, data: ByteArray) {
            val replaced = lruCache.put(index, data)
            if (replaced != null && replaced !== data) {
                Arrays.fill(replaced, 0.toByte())
            }
            while (lruCache.size > cacheSlots) {
                val eldest = lruCache.entries.iterator().next().key
                val evicted = lruCache.remove(eldest)
                if (evicted != null) {
                    Arrays.fill(evicted, 0.toByte())
                }
            }
        }

        private fun schedulePrefetchLocked(nextIndex: Int) {
            if (closed || nextIndex < 0 || nextIndex >= header.chunkCount) return
            if (failedChunks.contains(nextIndex)) return
            if (lruCache.containsKey(nextIndex) || prefetchInFlight.containsKey(nextIndex)) return

            lateinit var task: FutureTask<Boolean>
            task = FutureTask(Callable<Boolean> {
                try {
                    if (closed || task.isCancelled) return@Callable false
                    val st = prefetchState.get() ?: PrefetchWorkerState(
                        raf = RandomAccessFile(file, "r").also {
                            openedPrefetchRafs.add(it)
                            if (closed) runCatching { it.close() }
                        },
                        cipher = Cipher.getInstance(TRANSFORM),
                        encBuf = ByteArray(header.chunkSize + TAG_LEN)
                    ).also { prefetchState.set(it) }
                    if (closed || task.isCancelled) return@Callable false
                    val key = dataKey ?: return@Callable false
                    val data = decryptChunkReusable(st.raf, header, nextIndex, key, st.cipher, st.encBuf)
                    if (data != null) {
                        var stored = false
                        synchronized(cacheLock) {
                            if (!closed) {
                                putCacheLocked(nextIndex, data)
                                stored = true
                            } else {
                                Arrays.fill(data, 0.toByte())
                            }
                        }
                        return@Callable stored
                    } else if (!closed && !Thread.currentThread().isInterrupted && !task.isCancelled) {
                        synchronized(cacheLock) {
                            if (!closed) failedChunks.add(nextIndex)
                        }
                    }
                    false
                } finally {
                    synchronized(cacheLock) {
                        if (prefetchInFlight[nextIndex] === task) {
                            prefetchInFlight.remove(nextIndex)
                        }
                    }
                }
            })

            prefetchInFlight[nextIndex] = task
            runCatching {
                prefetchExecutor.execute(task)
            }.onFailure {
                if (prefetchInFlight[nextIndex] === task) {
                    prefetchInFlight.remove(nextIndex)
                }
            }
        }

        override fun close() {
            synchronized(mainLock) {
                closed = true
                runCatching { raf?.close() }
                raf = null
                if (header.isVse3) {
                    runCatching { (dataKey as? javax.security.auth.Destroyable)?.destroy() }
                }
                dataKey = null
                Arrays.fill(mainEncBuf, 0.toByte())
            }
            runCatching { prefetchExecutor.shutdownNow() }
            openedPrefetchRafs.forEach { runCatching { it.close() } }
            openedPrefetchRafs.clear()
            synchronized(cacheLock) {
                prefetchInFlight.values.forEach { runCatching { it.cancel(true) } }
                lruCache.values.forEach { Arrays.fill(it, 0.toByte()) }
                lruCache.clear()
                prefetchInFlight.clear()
                failedChunks.clear()
            }
        }
    }
}
