package com.vidsave.app.util

import android.media.MediaDataSource
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.abs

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
 * ## v3.8.0 多核并行加解密
 * 大文件（>= 2 块）使用 4 线程并行 AES-GCM + 有界有序窗口顺序落盘：
 * - 峰值内存严格受控于 `workers * 2` 块（约 32MB），GB 级视频不 OOM；
 * - 产出的 VSE2 文件头、IV 表与密文布局 100% 向后兼容；
 * - 若个别设备的硬件 Keystore 限制并发会话，自动降级为单线程完成，绝不丢文件。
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
    private const val MAX_PARALLEL_WORKERS = 4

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

    private class EncryptedChunk(
        val index: Int,
        val iv: ByteArray,
        val cipherBytes: ByteArray
    )

    internal fun parallelWorkersFor(chunkCount: Int): Int {
        if (chunkCount <= 1) return 1
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        return minOf(MAX_PARALLEL_WORKERS, cores, chunkCount)
    }

    // ---------------------------------------------------------------- 加密

    /**
     * 把 [src] 分块加密到 [dst]。成功后 [src] 不会被删，由调用方处理。
     *
     * 多块大文件默认走 4 线程并行 AES-GCM + 有界队列顺序落盘；
     * 若硬件 Keystore 不支持并发 Cipher 会话，自动回退单线程加密。
     */
    fun encrypt(src: File, dst: File, displayName: String): Boolean {
        if (!src.isFile || src.length() == 0L) return false
        return try {
            val key = VaultCrypto.obtainKey()
            encryptWithKey(src, dst, displayName, key, CHUNK_SIZE, parallel = true)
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
        if (!src.isFile || src.length() == 0L || chunkSize <= 0) return false
        dst.parentFile?.mkdirs()

        val plainSize = src.length()
        val chunkCount = ((plainSize + chunkSize - 1) / chunkSize).toInt()
        if (parallel && chunkCount >= 2) {
            val parallelOk = try {
                encryptParallel(src, dst, displayName, key, chunkSize, plainSize, chunkCount)
                true
            } catch (e: Throwable) {
                Log.w(TAG, "parallel encrypt fallback to sequential: ${src.name}", e)
                runCatching { dst.delete() }
                false
            }
            if (parallelOk) return true
        }

        return try {
            encryptSequential(src, dst, displayName, key, chunkSize, plainSize, chunkCount)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "chunked encrypt failed: ${src.name}", e)
            runCatching { dst.delete() }
            false
        }
    }

    private fun encryptParallel(
        src: File,
        dst: File,
        displayName: String,
        key: SecretKey,
        chunkSize: Int,
        plainSize: Long,
        chunkCount: Int
    ) {
        val workers = parallelWorkersFor(chunkCount)
        val maxInFlight = workers * 2

        val nameBytes = displayName.toByteArray(Charsets.UTF_8)
        val safeName = if (nameBytes.size > 4096) nameBytes.copyOf(4096) else nameBytes
        val ivTableOffset = (4 + 1 + 4 + 8 + 2 + safeName.size + 1).toLong()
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

                header.write(MAGIC.toByteArray(Charsets.US_ASCII))
                header.writeByte(VERSION)
                header.writeInt(chunkSize)
                header.writeLong(plainSize)
                header.writeShort(safeName.size)
                header.write(safeName)
                header.writeByte(IV_LEN)
                header.write(ivTable)
                header.flush()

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
                        if (read <= 0) break

                        val chunkLen = read
                        inFlight.addLast(
                            pool.submit(
                                Callable {
                                    val c = localCipher.get()!!
                                    c.init(Cipher.ENCRYPT_MODE, key)
                                    val iv = c.iv
                                    require(iv.size == IV_LEN) { "unexpected iv size ${iv.size}" }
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
            runCatching { pool.shutdownNow() }
        }
    }

    private fun encryptSequential(
        src: File,
        dst: File,
        displayName: String,
        key: SecretKey,
        chunkSize: Int,
        plainSize: Long,
        chunkCount: Int
    ) {
        val nameBytes = displayName.toByteArray(Charsets.UTF_8)
        val safeName = if (nameBytes.size > 4096) nameBytes.copyOf(4096) else nameBytes
        val ivTableOffset = (4 + 1 + 4 + 8 + 2 + safeName.size + 1).toLong()
        val ivTable = ByteArray(chunkCount * IV_LEN)

        val cipher = Cipher.getInstance(TRANSFORM)
        val plainBuf = ByteArray(chunkSize)
        val encBuf = ByteArray(chunkSize + TAG_LEN + 32)

        FileOutputStream(dst).use { fos ->
            val out = fos.buffered(IO_BUF)
            val header = DataOutputStream(out)

            header.write(MAGIC.toByteArray(Charsets.US_ASCII))
            header.writeByte(VERSION)
            header.writeInt(chunkSize)
            header.writeLong(plainSize)
            header.writeShort(safeName.size)
            header.write(safeName)
            header.writeByte(IV_LEN)
            header.write(ivTable)
            header.flush()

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
                    if (read <= 0) break

                    cipher.init(Cipher.ENCRYPT_MODE, key)
                    val iv = cipher.iv
                    require(iv.size == IV_LEN) { "unexpected iv size ${iv.size}" }
                    System.arraycopy(iv, 0, ivTable, index * IV_LEN, IV_LEN)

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
    fun decryptChunk(raf: RandomAccessFile, header: Header, index: Int): ByteArray? =
        decryptChunkReusable(raf, header, index, VaultCrypto.obtainKey(), Cipher.getInstance(TRANSFORM), null)

    private fun decryptChunkReusable(
        raf: RandomAccessFile,
        header: Header,
        index: Int,
        key: SecretKey,
        cipher: Cipher,
        reusableEncBuf: ByteArray?
    ): ByteArray? {
        if (index < 0 || index >= header.chunkCount) return null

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
                key,
                GCMParameterSpec(TAG_BITS, header.ivs[index])
            )
            cipher.doFinal(encrypted, 0, cipherLen)
        } catch (e: Throwable) {
            Log.e(TAG, "decryptChunk $index failed", e)
            null
        }
    }

    private class DecryptCancelledException : RuntimeException()

    /**
     * 整体解密到 [dst]。自动识别 VSE1（整块）和 VSE2（分块）。
     * 导出到下载目录时用这个。多块 VSE2 走 4 线程并行解密 + 有界有序落盘。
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
            // 老格式（VSE1）或压根不是我们的文件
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
        dst.parentFile?.mkdirs()

        if (parallel && header.chunkCount >= 2) {
            val parallelOk = try {
                decryptAllParallel(src, dst, header, key, isCancelled)
                true
            } catch (_: DecryptCancelledException) {
                runCatching { dst.delete() }
                return false
            } catch (e: Throwable) {
                if (isCancelled()) {
                    runCatching { dst.delete() }
                    return false
                }
                Log.w(TAG, "parallel decrypt fallback to sequential: ${src.name}", e)
                runCatching { dst.delete() }
                false
            }
            if (parallelOk) return true
        }

        if (isCancelled()) {
            runCatching { dst.delete() }
            return false
        }

        return try {
            decryptAllSequential(src, dst, header, key, isCancelled)
            true
        } catch (_: DecryptCancelledException) {
            runCatching { dst.delete() }
            false
        } catch (e: Throwable) {
            Log.e(TAG, "decryptAll failed: ${src.name}", e)
            runCatching { dst.delete() }
            false
        }
    }

    private fun decryptAllParallel(
        src: File,
        dst: File,
        header: Header,
        key: SecretKey,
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

                        inFlight.addLast(
                            pool.submit(
                                Callable {
                                    if (isCancelled()) throw DecryptCancelledException()
                                    val c = localCipher.get()!!
                                    c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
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
            runCatching { pool.shutdownNow() }
        }
    }

    private fun decryptAllSequential(
        src: File,
        dst: File,
        header: Header,
        key: SecretKey,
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
                        key,
                        GCMParameterSpec(TAG_BITS, header.ivs[i])
                    )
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

    /**
     * 给 MediaPlayer 用的数据源。
     *
     * 播放器读哪一段就解哪一块，全程不落临时文件。
     * - 真 4 块 LRU 缓存（约 16MB），避免 moov 尾块被顺序播放顶出
     * - 后台单线程预取下一块（index + 1），跨 4MB 块边界时零卡顿
     * - 复用 Keystore SecretKey、Cipher 与密文缓冲，降低 GC 抖动
     */
    class MediaSource(
        private val file: File,
        private val header: Header,
        private val cacheSlots: Int = 6
    ) : MediaDataSource() {

        private val mainLock = Any()
        private val cacheLock = Any()

        private var raf: RandomAccessFile? = RandomAccessFile(file, "r")
        private val openedPrefetchRafs = CopyOnWriteArrayList<RandomAccessFile>()

        private val key: SecretKey = VaultCrypto.obtainKey()
        private val mainCipher: Cipher = Cipher.getInstance(TRANSFORM)
        private val mainEncBuf: ByteArray = ByteArray(header.chunkSize + TAG_LEN)

        private class PrefetchWorkerState(
            val raf: RandomAccessFile,
            val cipher: Cipher,
            val encBuf: ByteArray
        )

        private val prefetchState = ThreadLocal<PrefetchWorkerState>()

        private val lruCache = LinkedHashMap<Int, ByteArray>(cacheSlots * 2, 0.75f, true)
        private val prefetchInFlight = HashMap<Int, Future<ByteArray?>>()
        private val failedChunks = HashSet<Int>()
        private var lastRequestedIndex: Int = -1

        @Volatile
        private var closed = false

        private val prefetchThreadId = AtomicInteger(1)
        private val prefetchExecutor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "vault-prefetch-${prefetchThreadId.getAndIncrement()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }

        override fun getSize(): Long = header.plainSize

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (closed || position < 0 || position >= header.plainSize) return -1
            if (size <= 0) return 0

            var pos = position
            var written = 0
            var remain = size

            while (remain > 0 && pos < header.plainSize) {
                val chunkIndex = (pos / header.chunkSize).toInt()
                val inChunk = (pos % header.chunkSize).toInt()

                val plain = chunkOf(chunkIndex)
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

        private fun chunkOf(index: Int): ByteArray? {
            if (closed) return null

            val inFlight: Future<ByteArray?>?
            synchronized(cacheLock) {
                if (closed) return null
                if (lastRequestedIndex >= 0 && (index < lastRequestedIndex || index > lastRequestedIndex + 1)) {
                    cancelStalePrefetchLocked(index)
                }
                lastRequestedIndex = index

                lruCache[index]?.let { hit ->
                    schedulePrefetchLocked(index + 1)
                    schedulePrefetchLocked(index + 2)
                    return hit
                }
                inFlight = prefetchInFlight[index]
            }

            if (inFlight != null) {
                if (closed) return null
                val waited = try {
                    inFlight.get()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                } catch (_: Throwable) {
                    null
                }
                if (closed) return null
                if (waited != null) {
                    synchronized(cacheLock) {
                        if (!closed) {
                            putCacheLocked(index, waited)
                            schedulePrefetchLocked(index + 1)
                            schedulePrefetchLocked(index + 2)
                        }
                    }
                    return waited
                }
            }

            if (closed) return null
            val bytes = synchronized(mainLock) {
                if (closed) return null
                val f = raf ?: return null
                decryptChunkReusable(f, header, index, key, mainCipher, mainEncBuf)
            } ?: return null

            synchronized(cacheLock) {
                if (!closed) {
                    putCacheLocked(index, bytes)
                    schedulePrefetchLocked(index + 1)
                    schedulePrefetchLocked(index + 2)
                }
            }
            return bytes
        }

        private fun cancelStalePrefetchLocked(currentIndex: Int) {
            val it = prefetchInFlight.entries.iterator()
            while (it.hasNext()) {
                val (chunkIdx, future) = it.next()
                if (abs(chunkIdx - currentIndex) > 2) {
                    runCatching { future.cancel(false) }
                    it.remove()
                }
            }
        }

        private fun putCacheLocked(index: Int, data: ByteArray) {
            lruCache[index] = data
            while (lruCache.size > cacheSlots) {
                val eldest = lruCache.entries.iterator().next().key
                lruCache.remove(eldest)
            }
        }

        private fun schedulePrefetchLocked(nextIndex: Int) {
            if (closed || nextIndex < 0 || nextIndex >= header.chunkCount) return
            if (failedChunks.contains(nextIndex)) return
            if (lruCache.containsKey(nextIndex) || prefetchInFlight.containsKey(nextIndex)) return

            runCatching {
                val futRef = AtomicReference<Future<ByteArray?>?>(null)
                val fut = prefetchExecutor.submit(Callable<ByteArray?> {
                    try {
                        if (closed) return@Callable null
                        val st = prefetchState.get() ?: PrefetchWorkerState(
                            raf = RandomAccessFile(file, "r").also {
                                openedPrefetchRafs.add(it)
                                if (closed) runCatching { it.close() }
                            },
                            cipher = Cipher.getInstance(TRANSFORM),
                            encBuf = ByteArray(header.chunkSize + TAG_LEN)
                        ).also { prefetchState.set(it) }
                        if (closed) return@Callable null
                        val data = decryptChunkReusable(st.raf, header, nextIndex, key, st.cipher, st.encBuf)
                        if (data != null) {
                            synchronized(cacheLock) {
                                if (!closed) putCacheLocked(nextIndex, data)
                            }
                        } else if (!closed && !Thread.currentThread().isInterrupted && futRef.get()?.isCancelled != true) {
                            synchronized(cacheLock) {
                                if (!closed) failedChunks.add(nextIndex)
                            }
                        }
                        data
                    } finally {
                        synchronized(cacheLock) {
                            val current = futRef.get()
                            if (current == null || prefetchInFlight[nextIndex] === current) {
                                prefetchInFlight.remove(nextIndex)
                            }
                        }
                    }
                })
                futRef.set(fut)
                prefetchInFlight[nextIndex] = fut
            }.onFailure {
                prefetchInFlight.remove(nextIndex)
            }
        }

        override fun close() {
            synchronized(mainLock) {
                closed = true
                runCatching { raf?.close() }
                raf = null
            }
            runCatching { prefetchExecutor.shutdownNow() }
            openedPrefetchRafs.forEach { runCatching { it.close() } }
            openedPrefetchRafs.clear()
            synchronized(cacheLock) {
                prefetchInFlight.values.forEach { runCatching { it.cancel(true) } }
                lruCache.clear()
                prefetchInFlight.clear()
                failedChunks.clear()
            }
        }
    }
}
