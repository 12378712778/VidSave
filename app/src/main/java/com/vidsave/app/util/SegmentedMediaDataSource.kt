package com.vidsave.app.util

import android.media.MediaDataSource
import java.io.File
import java.io.RandomAccessFile

/**
 * 零中间文件虚拟数据源（v3.8.0 高性能架构版）：
 * 把 [initBytes] 与按序排列的多个分片文件 [segments] 拼接成一个连续的只读流，
 * 直接喂给 [android.media.MediaExtractor]，彻底省去把数百个分片先拼成 GB 级 `.ts` 临时文件的磁盘读写。
 *
 * 架构优化：
 * - **256 KB 内存预读缓冲**：将 MediaExtractor 的高频小块（188B~16KB）顺序读直接命中内存，系统调用减少 10x~20x；
 * - **4 槽 LRU 文件句柄池**：跨分片探测/回跳时免反复 open/close；
 * - **O(1) 上次分片索引快路径**：99%+ 顺序读直接跳过二分查找。
 */
class SegmentedMediaDataSource(
    private val initBytes: ByteArray?,
    private val segments: List<File>
) : MediaDataSource() {

    companion object {
        private const val READ_AHEAD_BYTES = 256 * 1024
        private const val MAX_OPEN_FILES = 4
    }

    private val initLen: Long = initBytes?.size?.toLong() ?: 0L
    private val prefixEnds: LongArray
    private val totalSize: Long

    private var lastSegIdx: Int = 0
    private val rafPool = LinkedHashMap<Int, RandomAccessFile>(MAX_OPEN_FILES * 2, 0.75f, true)

    private val readAheadBuf = ByteArray(READ_AHEAD_BYTES)
    private var bufStart: Long = -1L
    private var bufEnd: Long = -1L

    @Volatile
    private var closed = false

    init {
        prefixEnds = LongArray(segments.size)
        var acc = initLen
        for (i in segments.indices) {
            acc += segments[i].length()
            prefixEnds[i] = acc
        }
        totalSize = acc
    }

    override fun getSize(): Long = totalSize

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed) return -1
        if (offset < 0 || size < 0 || offset.toLong() + size.toLong() > buffer.size.toLong()) {
            throw IndexOutOfBoundsException("Invalid readAt bounds: offset=$offset, size=$size, buffer.size=${buffer.size}")
        }
        if (size == 0) return 0
        if (position < 0L || position >= totalSize) return -1

        var remaining = minOf(size.toLong(), totalSize - position).toInt()
        var pos = position
        var dstOff = offset
        var totalRead = 0

        while (remaining > 0 && pos < totalSize) {
            if (closed) return -1
            // 1. 优先命中 initBytes
            if (pos < initLen && initBytes != null) {
                val avail = (initLen - pos).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val take = minOf(remaining, avail)
                System.arraycopy(initBytes, pos.toInt(), buffer, dstOff, take)
                pos += take
                dstOff += take
                remaining -= take
                totalRead += take
                continue
            }

            // 2. 命中 256 KB 内存预读缓冲（零系统调用）
            if (pos in bufStart until bufEnd) {
                val inBuf = (pos - bufStart).toInt()
                val avail = (bufEnd - pos).toInt()
                val take = minOf(remaining, avail)
                System.arraycopy(readAheadBuf, inBuf, buffer, dstOff, take)
                pos += take
                dstOff += take
                remaining -= take
                totalRead += take
                continue
            }

            // 3. 超大单次读（>= 预读缓冲大小）直接落盘读入目标缓冲，避免二次拷贝
            if (remaining >= READ_AHEAD_BYTES) {
                val n = readDirect(pos, buffer, dstOff, remaining)
                if (n <= 0) break
                pos += n
                dstOff += n
                remaining -= n
                totalRead += n
                continue
            }

            // 4. 填充 256 KB 预读缓冲
            val filled = fillReadAhead(pos)
            if (filled <= 0) break
        }

        return if (totalRead == 0) -1 else totalRead
    }

    private fun fillReadAhead(startPos: Long): Int {
        if (closed) return -1
        bufStart = -1L
        bufEnd = -1L
        val want = minOf(READ_AHEAD_BYTES.toLong(), totalSize - startPos).toInt()
        if (want <= 0) return 0
        var filled = 0
        var pos = startPos
        while (filled < want && pos < totalSize) {
            if (closed) return -1
            val n = readDirect(pos, readAheadBuf, filled, want - filled)
            if (n <= 0) break
            filled += n
            pos += n
        }
        if (filled > 0) {
            bufStart = startPos
            bufEnd = startPos + filled
        }
        return filled
    }

    private fun readDirect(pos: Long, dst: ByteArray, dstOff: Int, maxLen: Int): Int {
        if (closed) return -1
        val idx = findSegmentIndex(pos)
        if (idx < 0 || idx >= segments.size) return -1
        val segStart = if (idx == 0) initLen else prefixEnds[idx - 1]
        val segOffset = pos - segStart
        val segAvail = (prefixEnds[idx] - pos).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (segAvail <= 0) return -1

        val want = minOf(maxLen, segAvail)
        val raf = openSegment(idx)
        raf.seek(segOffset)
        return raf.read(dst, dstOff, want)
    }

    private fun findSegmentIndex(pos: Long): Int {
        val size = prefixEnds.size
        if (size == 0) return -1
        // O(1) 快路径：绝大多数顺序读命中当前分片或下一分片
        val last = lastSegIdx
        if (last in 0 until size) {
            val loBound = if (last == 0) initLen else prefixEnds[last - 1]
            if (pos >= loBound && pos < prefixEnds[last]) return last
            val next = last + 1
            if (next < size && pos >= prefixEnds[last] && pos < prefixEnds[next]) {
                lastSegIdx = next
                return next
            }
        }
        var lo = 0
        var hi = size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (pos < prefixEnds[mid]) {
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        if (lo in 0 until size) lastSegIdx = lo
        return lo
    }

    private fun openSegment(index: Int): RandomAccessFile {
        rafPool[index]?.let { return it }
        while (rafPool.size >= MAX_OPEN_FILES) {
            val eldest = rafPool.entries.iterator().next()
            runCatching { eldest.value.close() }
            rafPool.remove(eldest.key)
        }
        val raf = RandomAccessFile(segments[index], "r")
        rafPool[index] = raf
        return raf
    }

    @Synchronized
    override fun close() {
        closed = true
        rafPool.values.forEach { runCatching { it.close() } }
        rafPool.clear()
        bufStart = -1L
        bufEnd = -1L
        lastSegIdx = 0
    }
}
