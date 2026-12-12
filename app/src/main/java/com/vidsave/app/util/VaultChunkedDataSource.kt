package com.vidsave.app.util

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.IOException
import javax.crypto.SecretKey

/**
 * 把 [VaultChunked.MediaSource] 接到 Media3 的 [DataSource] 上（零重建共享架构，支持 VSE3 与 VSE2）。
 *
 * ExoPlayer 每次 seek、探测 moov 尾块或并发打开音视频轨时都会反复 close/open DataSource。
 * 通过 [Factory] 共享同一个线程安全的 [VaultChunked.MediaSource]，避免每次 seek 都销毁
 * LRU 缓存、重建 Keystore 会话与预取线程池。
 *
 * 安全保证：
 * - `open()` 越界（`dataSpec.position > header.plainSize`）抛出
 *   `DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)`；
 * - `read()` 遇到任何 GCM 验签失败或解密异常必须抛出 [IOException]，绝不返回 `C.RESULT_END_OF_INPUT`。
 */
@UnstableApi
class VaultChunkedDataSource private constructor(
    private val file: File,
    private val header: VaultChunked.Header,
    private val sharedSourceProvider: (() -> VaultChunked.MediaSource?)?,
    private val kekOverride: SecretKey?
) : BaseDataSource(false) {

    constructor(
        file: File,
        header: VaultChunked.Header
    ) : this(file, header, null, null)

    internal constructor(
        file: File,
        header: VaultChunked.Header,
        kek: SecretKey
    ) : this(file, header, null, kek)

    private var activeSource: VaultChunked.MediaSource? = null
    private var ownsSource = false
    private var opened = false
    private var position = 0L
    private var remaining = 0L
    private var uri: Uri? = null

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)

        if (dataSpec.position > header.plainSize) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        if (dataSpec.position == header.plainSize) {
            position = dataSpec.position
            remaining = 0L
            transferStarted(dataSpec)
            opened = true
            return 0L
        }

        try {
            if (sharedSourceProvider != null) {
                val src = sharedSourceProvider.invoke()
                    ?: throw IOException("VaultChunkedDataSource.Factory has been released")
                activeSource = src
                ownsSource = false
            } else {
                activeSource = if (kekOverride != null) {
                    VaultChunked.MediaSource(file, header, kek = kekOverride)
                } else {
                    VaultChunked.MediaSource(file, header)
                }
                ownsSource = true
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Throwable) {
            throw IOException("Failed to open VaultChunked.MediaSource", e)
        }

        position = dataSpec.position
        val available = header.plainSize - dataSpec.position
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(available, dataSpec.length)
        } else {
            available
        }
        transferStarted(dataSpec)
        opened = true
        return remaining
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val src = activeSource ?: throw IOException("VaultChunkedDataSource is not open")

        val want = minOf(length.toLong(), remaining).toInt()
        val n = try {
            src.readAtStrict(position, buffer, offset, want)
        } catch (e: IOException) {
            throw e
        } catch (e: Throwable) {
            throw IOException("Vault chunk decryption failed at position $position", e)
        }
        if (n < 0) {
            throw IOException("Unexpected decryption failure at position $position (remaining=$remaining)")
        }
        position += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val src = activeSource
        activeSource = null
        if (ownsSource) {
            runCatching { src?.close() }
        }
        ownsSource = false
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    /**
     * 共享同一个底层 [VaultChunked.MediaSource]（含 LRU 缓存与双路预取池），
     * 让 ExoPlayer 的多次 open/close/seek 全部共享热缓存；播放结束时调用 [release] 统一释放。
     */
    @UnstableApi
    class Factory private constructor(
        private val file: File,
        private val header: VaultChunked.Header,
        private val kekOverride: SecretKey?
    ) : DataSource.Factory {

        constructor(
            file: File,
            header: VaultChunked.Header
        ) : this(file, header, null)

        internal constructor(
            file: File,
            header: VaultChunked.Header,
            kek: SecretKey
        ) : this(file, header, kek)

        private val lock = Any()
        @Volatile
        private var released = false
        @Volatile
        private var shared: VaultChunked.MediaSource? = null

        private fun getOrCreateSource(): VaultChunked.MediaSource? {
            if (released) return null
            shared?.let { return it }
            return synchronized(lock) {
                if (released) return null
                shared ?: (if (kekOverride != null) {
                    VaultChunked.MediaSource(file, header, kek = kekOverride)
                } else {
                    VaultChunked.MediaSource(file, header)
                }).also { shared = it }
            }
        }

        override fun createDataSource(): DataSource =
            VaultChunkedDataSource(file, header, ::getOrCreateSource, kekOverride)

        fun release() {
            val toClose = synchronized(lock) {
                released = true
                val cur = shared
                shared = null
                cur
            }
            runCatching { toClose?.close() }
        }
    }
}
