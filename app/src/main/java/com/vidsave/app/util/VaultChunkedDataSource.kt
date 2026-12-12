package com.vidsave.app.util

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.File

/**
 * 把 [VaultChunked.MediaSource] 接到 Media3 的 [DataSource] 上（v3.8.0 零重建共享架构）。
 *
 * ExoPlayer 每次 seek、探测 moov 尾块或并发打开音视频轨时都会反复 close/open DataSource。
 * 通过 [Factory] 共享同一个线程安全的 [VaultChunked.MediaSource]，避免每次 seek 都销毁
 * LRU 缓存、重建 Keystore 会话与预取线程池，将 VSE2 加密拖动耗时从百毫秒级压到亚毫秒级。
 */
@UnstableApi
class VaultChunkedDataSource private constructor(
    private val file: File,
    private val header: VaultChunked.Header,
    private val sharedSourceProvider: (() -> VaultChunked.MediaSource?)?
) : BaseDataSource(false) {

    constructor(
        file: File,
        header: VaultChunked.Header
    ) : this(file, header, null)

    private var activeSource: VaultChunked.MediaSource? = null
    private var ownsSource = false
    private var opened = false
    private var position = 0L
    private var remaining = 0L
    private var uri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)

        if (dataSpec.position >= header.plainSize) {
            remaining = 0
            return 0
        }

        if (sharedSourceProvider != null) {
            val src = sharedSourceProvider.invoke()
            if (src == null) {
                remaining = 0
                return 0
            }
            activeSource = src
            ownsSource = false
        } else {
            activeSource = VaultChunked.MediaSource(file, header)
            ownsSource = true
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

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val src = activeSource ?: return C.RESULT_END_OF_INPUT

        val want = minOf(length.toLong(), remaining).toInt()
        val n = src.readAt(position, buffer, offset, want)
        if (n < 0) return C.RESULT_END_OF_INPUT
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
    class Factory(
        private val file: File,
        private val header: VaultChunked.Header
    ) : DataSource.Factory {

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
                shared ?: VaultChunked.MediaSource(file, header).also { shared = it }
            }
        }

        override fun createDataSource(): DataSource =
            VaultChunkedDataSource(file, header, ::getOrCreateSource)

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
