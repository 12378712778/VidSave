package com.vidsave.app

import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.LinkParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 历史页乐观状态更新与 reload() 视图层在途状态合并的纯 JVM 单元测试。
 */
class HistoryOptimisticStatusTest {

    private fun item(
        url: String,
        status: String,
        pageUrl: String = "",
        title: String = "video"
    ): HistoryStore.Item = HistoryStore.Item(
        url = url,
        title = title,
        pageUrl = pageUrl,
        kind = "MP4",
        host = HistoryStore.hostOf(url),
        foundAt = 1_700_000_000_000L,
        status = status,
        fileName = if (status == HistoryStore.STATUS_DONE) "saved.mp4" else "",
        sizeBytes = if (status == HistoryStore.STATUS_DONE) 1024L else 0L
    )

    @Test
    fun mergeInFlightStatus_mapsMatchingDedupKeyVariantsToDownloadingAndKeepsOthers() {
        val failedWithSlash = item(
            url = "https://x.com/alice/status/1001/",
            status = HistoryStore.STATUS_FAILED,
            title = "tweet-1001"
        )
        val newWithTrackingQuery = item(
            url = "https://video.example.com/watch/2002?utm_source=copy&id=42",
            status = HistoryStore.STATUS_NEW,
            title = "video-2002"
        )
        val unmatchedFailed = item(
            url = "https://video.example.com/watch/3003",
            status = HistoryStore.STATUS_FAILED,
            title = "video-3003"
        )
        val unmatchedDone = item(
            url = "https://video.example.com/watch/4004",
            status = HistoryStore.STATUS_DONE,
            title = "video-4004"
        )

        val inFlightUrls = setOf(
            // 无尾部斜杠且带 X 追踪参数 s/t，dedupKey 与 failedWithSlash 一致
            "https://x.com/alice/status/1001?s=20&t=xyz123",
            // 带尾部斜杠与不同追踪参数 spm，保留核心参数 id=42，dedupKey 与 newWithTrackingQuery 一致
            "https://video.example.com/watch/2002/?id=42&spm=1001"
        )

        val merged = HistoryActivity.mergeInFlightStatus(
            items = listOf(failedWithSlash, newWithTrackingQuery, unmatchedFailed, unmatchedDone),
            inFlightUrls = inFlightUrls
        )

        assertEquals(4, merged.size)
        assertEquals(HistoryStore.STATUS_DOWNLOADING, merged[0].status)
        assertEquals(HistoryStore.STATUS_DOWNLOADING, merged[1].status)
        assertEquals(HistoryStore.STATUS_FAILED, merged[2].status)
        assertEquals(HistoryStore.STATUS_DONE, merged[3].status)
    }

    @Test
    fun mergeInFlightStatus_emptyInFlightLeavesItemsUnchanged() {
        val items = listOf(
            item("https://video.example.com/v/1", HistoryStore.STATUS_FAILED),
            item("https://video.example.com/v/2", HistoryStore.STATUS_DONE)
        )

        val merged = HistoryActivity.mergeInFlightStatus(items, emptySet())

        assertEquals(items, merged)
    }

    @Test
    fun markOptimisticDownloading_singleItemUpdatesOnlyTargetAndClearsOldProgress() {
        val target = item(
            url = "https://video.example.com/media/100.mp4?utm_medium=app",
            status = HistoryStore.STATUS_DONE,
            title = "target"
        )
        val otherDownloading = item(
            url = "https://video.example.com/media/200.mp4",
            status = HistoryStore.STATUS_DOWNLOADING,
            title = "other-downloading"
        )
        val otherFailed = item(
            url = "https://video.example.com/media/300.mp4",
            status = HistoryStore.STATUS_FAILED,
            title = "other-failed"
        )

        val targetKey = LinkParser.dedupKey(target.url)
        val otherDownloadingKey = LinkParser.dedupKey(otherDownloading.url)
        val progressMap = hashMapOf(
            targetKey to 85,
            otherDownloadingKey to 42
        )

        val updated = HistoryActivity.markOptimisticDownloading(
            items = listOf(target, otherDownloading, otherFailed),
            targetUrls = listOf("https://video.example.com/media/100.mp4/"),
            progressMap = progressMap
        )

        assertEquals(HistoryStore.STATUS_DOWNLOADING, updated[0].status)
        assertEquals(HistoryStore.STATUS_DOWNLOADING, updated[1].status)
        assertEquals(HistoryStore.STATUS_FAILED, updated[2].status)

        assertFalse("目标条目的旧进度缓存应被清除", progressMap.containsKey(targetKey))
        assertNull(progressMap[targetKey])
        assertEquals(42, progressMap[otherDownloadingKey])
    }

    @Test
    fun markOptimisticDownloading_batchRetryUpdatesAllTargetsAndClearsTheirProgress() {
        val failed1 = item("https://video.example.com/v/1", HistoryStore.STATUS_FAILED)
        val failed2 = item("https://video.example.com/v/2?utm_source=feed", HistoryStore.STATUS_FAILED)
        val doneItem = item("https://video.example.com/v/3", HistoryStore.STATUS_DONE)
        val activeItem = item("https://video.example.com/v/4", HistoryStore.STATUS_DOWNLOADING)

        val k1 = LinkParser.dedupKey(failed1.url)
        val k2 = LinkParser.dedupKey(failed2.url)
        val kActive = LinkParser.dedupKey(activeItem.url)
        val progressMap = hashMapOf(
            k1 to 60,
            k2 to 15,
            kActive to 73
        )

        val updated = HistoryActivity.markOptimisticDownloading(
            items = listOf(failed1, failed2, doneItem, activeItem),
            targetUrls = listOf(failed1.url, failed2.url),
            progressMap = progressMap
        )

        assertEquals(HistoryStore.STATUS_DOWNLOADING, updated[0].status)
        assertEquals(HistoryStore.STATUS_DOWNLOADING, updated[1].status)
        assertEquals(HistoryStore.STATUS_DONE, updated[2].status)
        assertEquals(HistoryStore.STATUS_DOWNLOADING, updated[3].status)

        assertFalse(progressMap.containsKey(k1))
        assertFalse(progressMap.containsKey(k2))
        assertTrue(progressMap.containsKey(kActive))
        assertEquals(73, progressMap[kActive])
    }

    @Test
    fun mergeInFlightStatus_matchesByPageUrlFallbackWhenItemUrlIsDirectLink() {
        val directWithPage = item(
            url = "https://cdn.example.com/hls/stream_9001.m3u8?token=abc",
            status = HistoryStore.STATUS_FAILED,
            pageUrl = "https://x.com/bob/status/9001/",
            title = "direct-9001"
        )
        val unmatchedDirect = item(
            url = "https://cdn.example.com/hls/stream_9002.m3u8?token=def",
            status = HistoryStore.STATUS_NEW,
            pageUrl = "https://x.com/bob/status/9002/",
            title = "direct-9002"
        )

        val inFlightUrls = setOf(
            // 与 directWithPage.url 完全不同，但 dedupKey 命中 directWithPage.pageUrl
            "https://x.com/bob/status/9001?s=20&t=track9001"
        )

        val merged = HistoryActivity.mergeInFlightStatus(
            items = listOf(directWithPage, unmatchedDirect),
            inFlightUrls = inFlightUrls
        )

        assertEquals(2, merged.size)
        assertEquals(HistoryStore.STATUS_DOWNLOADING, merged[0].status)
        assertEquals(HistoryStore.STATUS_NEW, merged[1].status)
    }

    @Test
    fun markOptimisticDownloading_matchesByPageUrlFallbackAndClearsOldProgress() {
        val directWithPage = item(
            url = "https://cdn.example.com/media/clip_8001.mp4?expires=170000",
            status = HistoryStore.STATUS_FAILED,
            pageUrl = "https://video.example.com/post/8001?utm_source=share&id=88",
            title = "direct-8001"
        )
        val otherDownloading = item(
            url = "https://cdn.example.com/media/clip_8002.mp4",
            status = HistoryStore.STATUS_DOWNLOADING,
            pageUrl = "https://video.example.com/post/8002?id=89",
            title = "direct-8002"
        )

        val directKey = LinkParser.dedupKey(directWithPage.url)
        val otherKey = LinkParser.dedupKey(otherDownloading.url)
        val progressMap = hashMapOf(
            directKey to 55,
            otherKey to 31
        )

        val updated = HistoryActivity.markOptimisticDownloading(
            items = listOf(directWithPage, otherDownloading),
            targetUrls = listOf("https://video.example.com/post/8001/?id=88&spm=feed"),
            progressMap = progressMap
        )

        assertEquals(HistoryStore.STATUS_DOWNLOADING, updated[0].status)
        assertEquals(HistoryStore.STATUS_DOWNLOADING, updated[1].status)
        assertFalse("按 pageUrl 命中的条目旧进度缓存应被清除", progressMap.containsKey(directKey))
        assertNull(progressMap[directKey])
        assertEquals(31, progressMap[otherKey])
    }
}
