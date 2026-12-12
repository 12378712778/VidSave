package com.vidsave.app

import android.content.Context
import android.webkit.CookieManager
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.CookieStore
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.DirectDownloader
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.VaultAuth
import com.vidsave.app.util.VaultStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * 本地状态层：私密空间门禁 / 私密空间存储 / cookies.txt / 抓取历史。
 *
 * 这些是「用户看不见但一旦出错就很致命」的地方 ——
 * 门禁错了进不去，文件头判断错了会播不出来，历史写错会串条。
 */
@RunWith(RobolectricTestRunner::class)
class StoresTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // 每个用例从干净状态开始
        VaultAuth.reset(context)
        VaultStore.clearAll(context)
        HistoryStore.clear(context)
        CookieStore.clear(context)
    }

    // ---------------------------------------------------------------- VaultAuth

    @Test
    fun vaultAuth_setVerifyAndCountFailures() {
        assertFalse(VaultAuth.isConfigured(context))
        assertFalse(VaultAuth.hasPassword(context))

        VaultAuth.setPassword(context, "1234")
        assertTrue(VaultAuth.isConfigured(context))
        assertTrue(VaultAuth.hasPassword(context))

        assertTrue(VaultAuth.verify(context, "1234"))
        assertEquals(0, VaultAuth.failCount(context))

        assertFalse(VaultAuth.verify(context, "0000"))
        assertEquals(1, VaultAuth.failCount(context))
        assertFalse(VaultAuth.verify(context, "9999"))
        assertEquals(2, VaultAuth.failCount(context))

        // 输对一次要清零
        assertTrue(VaultAuth.verify(context, "1234"))
        assertEquals(0, VaultAuth.failCount(context))
    }

    @Test
    fun vaultAuth_resetClearsEverything() {
        VaultAuth.setPassword(context, "abcd")
        VaultAuth.reset(context)
        assertFalse(VaultAuth.isConfigured(context))
        assertFalse(VaultAuth.hasPassword(context))
        // 重置后任何密码都不该通过
        assertFalse(VaultAuth.verify(context, "abcd"))
    }

    @Test
    fun vaultAuth_biometricOnlyCountsAsConfigured() {
        VaultAuth.markConfigured(context)
        assertTrue(VaultAuth.isConfigured(context))
        assertFalse("纯指纹模式没有备用密码", VaultAuth.hasPassword(context))
    }

    @Test
    fun vaultAuth_strengthCheck() {
        assertNotNull(VaultAuth.checkStrength("123"))
        assertNull(VaultAuth.checkStrength("1234"))
        assertNotNull(VaultAuth.checkStrength("x".repeat(65)))
    }

    // ---------------------------------------------------------------- VaultStore

    /** 造一个文件头真的是 mp4（偏移 4 处 ftyp）的文件 */
    private fun writeFakeMp4(dir: File, name: String, extra: Int = 512): File {
        val f = File(dir, name)
        f.writeBytes(byteArrayOf(0.toByte(), 0.toByte(), 0.toByte(), 0x18.toByte()) + "ftyp".toByteArray() + ByteArray(extra))
        return f
    }

    @Test
    fun vaultStore_registerThenPlayablePath() {
        val dir = VaultStore.dir(context)
        val id = "aabbccdd"
        val file = writeFakeMp4(dir, "$id.mp4")

        val item = VaultStore.register(context, id, file, "测试视频.mp4")
        assertEquals("测试视频.mp4", item.name)
        assertEquals("mp4", item.ext)
        assertEquals("video/mp4", item.mime)

        val storedFile = VaultStore.dataFile(context, item)
        assertTrue("入库后数据文件应存在", storedFile.isFile && storedFile.length() > 0L)
        if (item.encrypted) {
            assertNull("VSE 加密文件不应暴露明文 playablePath", VaultStore.playablePath(context, item))
        } else {
            val path = VaultStore.playablePath(context, item)
            assertNotNull("真实 ftyp 头应该能播", path)
            assertEquals(storedFile.absolutePath, path)
        }

        assertEquals(1, VaultStore.all(context).size)
        assertEquals(item.sizeBytes, VaultStore.all(context).first().sizeBytes)

        assertTrue(VaultStore.delete(context, item))
        assertTrue(VaultStore.all(context).isEmpty())
        assertFalse(storedFile.exists())
        assertFalse(file.exists())
    }

    @Test
    fun vaultStore_playablePathRejectsGarbageBytes() {
        val dir = VaultStore.dir(context)
        val id = "garbage01"
        val file = File(dir, "$id.mp4")
        // 扩展名是 mp4，但内容是垃圾 —— 只信文件头
        file.writeBytes(ByteArray(2048) { 0x7F })

        val item = VaultStore.register(context, id, file, "假的.mp4")
        assertNull("垃圾字节不能当视频播", VaultStore.playablePath(context, item))
    }

    @Test
    fun vaultStore_cleanPartialsRemovesFragmentsOnly() {
        val dir = VaultStore.dir(context)
        File(dir, "a.part").writeBytes(ByteArray(10))
        File(dir, "b.ytdl").writeBytes(ByteArray(10))
        File(dir, "c.temp").writeBytes(ByteArray(10))
        File(dir, "d.empty").apply {
            writeBytes(ByteArray(0))
            setLastModified(System.currentTimeMillis() - 6 * 60_000L)
        }
        File(dir, "e.f137.mp4").writeBytes(ByteArray(10))
        File(dir, "f.hls_tmp.ts").writeBytes(ByteArray(10))
        val freshEmpty = File(dir, "fresh.empty").apply {
            writeBytes(ByteArray(0))
        }
        val keptById = File(dir, "active123.part").apply {
            writeBytes(ByteArray(10))
        }
        val keep = writeFakeMp4(dir, "keep.mp4")

        VaultStore.cleanPartials(context, keepIds = setOf("active123"))

        val names = dir.listFiles()!!.map { it.name }.toSet()
        assertFalse(names.contains("a.part"))
        assertFalse(names.contains("b.ytdl"))
        assertFalse(names.contains("c.temp"))
        assertFalse(names.contains("d.empty"))
        assertFalse(names.contains("e.f137.mp4"))
        assertFalse(names.contains("f.hls_tmp.ts"))
        assertTrue("5 分钟内刚创建的 0 字节文件应保留", freshEmpty.exists())
        assertTrue("keepIds 保护的活跃任务碎片应保留", keptById.exists())
        assertTrue("正常文件不能被误删", keep.exists())
    }

    @Test
    fun vaultStore_dataFileFallsBackToIdPrefix() {
        val dir = VaultStore.dir(context)
        val id = "legacy001"
        // 老记录没有 ext，拼出来是 <id>.vse，但真实文件是 <id>.mp4
        val real = writeFakeMp4(dir, "$id.mp4")
        val item = VaultStore.Item(
            id = id, name = "老文件", sizeBytes = real.length(),
            addedAt = 1L, mime = "video/mp4", ext = "", encrypted = true
        )
        assertEquals(real.absolutePath, VaultStore.dataFile(context, item).absolutePath)
    }

    @Test
    fun vaultStore_importFileMovesIntoVault() {
        val src = File(context.cacheDir, "incoming.mp4")
        src.writeBytes(byteArrayOf(0.toByte(), 0.toByte(), 0.toByte(), 0x18.toByte()) + "ftyp".toByteArray() + ByteArray(800))

        val item = kotlinx.coroutines.runBlocking {
            VaultStore.importFile(context, src, "导入的.mp4")
        }
        assertNotNull(item)
        assertEquals("导入的.mp4", item!!.name)
        assertFalse("搬进私密空间后源文件应消失", src.exists())

        val stored = VaultStore.dataFile(context, item)
        assertTrue("搬进私密空间后目标文件应存在", stored.isFile && stored.length() > 0L)
        if (item.encrypted) {
            assertNull("VSE 加密入库后不应暴露明文 playablePath", VaultStore.playablePath(context, item))
        } else {
            assertNotNull(VaultStore.playablePath(context, item))
        }
    }

    // ---------------------------------------------------------------- CookieStore

    @Test
    fun cookieStore_importsPastedPairAndSummarizes() {
        val result = CookieStore.importFromText(context, "auth_token=abc; ct0=xyz")
        assertEquals(2, result.count)
        assertTrue(result.hasAuthToken)
        assertTrue(CookieStore.exists(context))

        val summary = CookieStore.summary(context)
        assertTrue("应是完整状态，实际：$summary", summary.contains("完整"))

        val text = CookieStore.file(context).readText()
        assertTrue("要写成 Netscape 格式", text.startsWith("# Netscape HTTP Cookie File"))
        assertTrue(text.contains("auth_token"))
        assertTrue(text.contains(".x.com"))
    }

    @Test
    fun cookieStore_reportsMissingCt0() {
        CookieStore.importFromText(context, "auth_token=abc")
        assertTrue(CookieStore.summary(context).contains("缺 ct0"))
    }

    @Test
    fun cookieStore_reportsNoLogin() {
        CookieStore.importFromText(context, "foo=bar; baz=qux")
        assertTrue(CookieStore.summary(context).contains("无登录"))
    }

    @Test
    fun cookieStore_clearResetsSummary() {
        CookieStore.importFromText(context, "auth_token=abc")
        CookieStore.clear(context)
        assertEquals("未导入", CookieStore.summary(context))
        assertFalse(CookieStore.exists(context))
    }

    @Test
    fun cookieStore_acceptsRawNetscapeFile() {
        val raw = "# Netscape HTTP Cookie File\n" +
            ".x.com\tTRUE\t/\tTRUE\t1800000000\tauth_token\tabc\n" +
            ".x.com\tTRUE\t/\tTRUE\t1800000000\tct0\txyz\n"
        val result = CookieStore.importFromText(context, raw)
        assertEquals(2, result.count)
        assertTrue(result.hasAuthToken)
        assertTrue(CookieStore.summary(context).contains("完整"))
    }

    @Test
    fun cookieStore_exportFromWebViewCollapsesSubdomains() {
        val cm = CookieManager.getInstance()
        cm.setCookie("https://api.x.com", "auth_token=abc")
        cm.setCookie("https://api.x.com", "ct0=xyz")
        cm.flush()

        val result = CookieStore.exportFromWebView(context, listOf("https://api.x.com", "https://x.com"))
        assertTrue("至少要导出 1 条：$result", result.count >= 1)
        assertTrue("子域要收敛成 .x.com：${result.domains}", result.domains.contains(".x.com"))
        assertFalse(result.domains.any { it == ".api.x.com" })

        val text = CookieStore.file(context).readText()
        assertFalse("不能出现 .api.x.com", text.contains(".api.x.com"))
        assertTrue(CookieStore.summary(context).contains("完整"))
    }

    // ---------------------------------------------------------------- HistoryStore

    @Test
    fun historyStore_recordAndMarkStatus() {
        HistoryStore.record(
            context,
            url = "https://cdn.example.com/v/a.mp4",
            title = "第一条",
            pageUrl = "https://example.com/v/a",
            kind = "MP4",
            host = "cdn.example.com"
        )
        assertEquals(1, HistoryStore.all(context).size)

        HistoryStore.markStatus(
            context,
            "https://cdn.example.com/v/a.mp4",
            HistoryStore.STATUS_DONE,
            fileName = "a.mp4",
            sizeBytes = 2L * 1024 * 1024
        )
        val item = HistoryStore.all(context).first()
        assertEquals(HistoryStore.STATUS_DONE, item.status)
        assertTrue(item.statusText().contains("已下载"))
        assertTrue(item.statusText().contains("MB"))
    }

    @Test
    fun historyStore_sameUrlOverwritesAndMovesToTop() {
        HistoryStore.record(context, "https://a.com/1.mp4", "一", "", "MP4", "a.com")
        HistoryStore.record(context, "https://a.com/2.mp4", "二", "", "MP4", "a.com")
        assertEquals(2, HistoryStore.all(context).size)

        // 再记一次第一条，标题更新 + 提到最前
        HistoryStore.record(context, "https://a.com/1.mp4", "一（新标题）", "", "MP4", "a.com")
        val list = HistoryStore.all(context)
        assertEquals(2, list.size)
        assertEquals("https://a.com/1.mp4", list[0].url)
        assertEquals("一（新标题）", list[0].title)
    }

    @Test
    fun historyStore_markStatusCreatesMissingEntry() {
        HistoryStore.markStatus(
            context, "https://a.com/new.mp4", HistoryStore.STATUS_FAILED
        )
        val list = HistoryStore.all(context)
        assertEquals(1, list.size)
        assertEquals(HistoryStore.STATUS_FAILED, list[0].status)
        // 直接粘链接下载的，host / kind 要能自动补出来
        assertEquals("a.com", list[0].host)
        assertEquals("MP4", list[0].kind)
    }

    @Test
    fun historyStore_deleteAndClear() {
        HistoryStore.record(context, "https://a.com/1.mp4", "一", "", "MP4", "a.com")
        HistoryStore.record(context, "https://a.com/2.mp4", "二", "", "MP4", "a.com")

        HistoryStore.delete(context, "https://a.com/1.mp4")
        assertEquals(1, HistoryStore.all(context).size)

        HistoryStore.clear(context)
        assertTrue(HistoryStore.all(context).isEmpty())
    }

    @Test
    fun historyStore_batchRecord() {
        val entries = (1..3).map {
            HistoryStore.Item(
                url = "https://a.com/$it.mp4",
                title = "第 $it 条",
                pageUrl = "",
                kind = "HLS",
                host = "a.com",
                foundAt = 0L,
                status = HistoryStore.STATUS_NEW,
                fileName = "",
                sizeBytes = 0L
            )
        }
        HistoryStore.recordMany(context, entries)
        assertEquals(3, HistoryStore.all(context).size)
        assertTrue(HistoryStore.all(context).all { it.foundAt > 0L })
    }

    @Test
    fun historyStore_resetStaleDownloadingOnlyResetsInactive() {
        HistoryStore.markStatus(context, "https://a.com/stale.mp4", HistoryStore.STATUS_DOWNLOADING)
        HistoryStore.markStatus(context, "https://a.com/active.mp4", HistoryStore.STATUS_DOWNLOADING)
        HistoryStore.markStatus(context, "https://a.com/done.mp4", HistoryStore.STATUS_DONE)

        val changed = HistoryStore.resetStaleDownloading(context, setOf("https://a.com/active.mp4"))
        assertEquals(1, changed)

        val byUrl = HistoryStore.all(context).associateBy { it.url }
        assertEquals(HistoryStore.STATUS_FAILED, byUrl["https://a.com/stale.mp4"]?.status)
        assertEquals(HistoryStore.STATUS_DOWNLOADING, byUrl["https://a.com/active.mp4"]?.status)
        assertEquals(HistoryStore.STATUS_DONE, byUrl["https://a.com/done.mp4"]?.status)
    }

    @Test
    fun historyStore_helpersUsePureLogic() {
        assertEquals("HLS", HistoryStore.kindOfUrl("https://a.com/x.m3u8?t=1"))
        assertEquals("DASH", HistoryStore.kindOfUrl("https://a.com/x.mpd"))
        assertEquals("WEBM", HistoryStore.kindOfUrl("https://a.com/x.webm"))
        assertEquals("MP4", HistoryStore.kindOfUrl("https://a.com/x.mp4"))

        assertEquals("a.com", HistoryStore.hostOf("https://a.com/x.mp4"))
        assertEquals("x.mp4", HistoryStore.tailOf("https://a.com/x.mp4?t=1"))

        assertEquals("512 B", HistoryStore.humanSize(512))
        assertEquals("1 KB", HistoryStore.humanSize(1024))
        assertEquals("1.0 MB", HistoryStore.humanSize(1024L * 1024))
        assertEquals("1.00 GB", HistoryStore.humanSize(1024L * 1024 * 1024))
    }

    @Test
    fun vaultStore_renameUpdateDurationAndDeleteMany() {
        val dir = VaultStore.dir(context)
        val f1 = writeFakeMp4(dir, "id1.mp4")
        val f2 = writeFakeMp4(dir, "id2.mp4")
        val f3 = writeFakeMp4(dir, "id3.mp4")

        val i1 = VaultStore.register(context, "id1", f1, "原始一.mp4")
        val i2 = VaultStore.register(context, "id2", f2, "原始二.mp4")
        val i3 = VaultStore.register(context, "id3", f3, "原始三.mp4")

        assertTrue(VaultStore.rename(context, i1.id, "改名一.mp4"))
        assertFalse(VaultStore.rename(context, i1.id, "   "))
        assertTrue(VaultStore.updateDuration(context, i1.id, 1_770_000L))

        val loaded1 = VaultStore.all(context).first { it.id == i1.id }
        assertEquals("改名一.mp4", loaded1.name)
        assertEquals(1_770_000L, loaded1.durationMs)
        assertEquals("29:30", loaded1.durationText())
        assertEquals("1:05:12", VaultStore.formatDuration(3_912_000L))
        assertEquals("", VaultStore.formatDuration(0L))

        Prefs.setPlaybackPositionMs(context, i1.id, 45_000L)
        Prefs.setPlaybackPositionMs(context, i2.id, 90_000L)

        val removed = VaultStore.deleteMany(context, setOf(i1.id, i2.id))
        assertEquals(2, removed)
        assertFalse(VaultStore.dataFile(context, i1).exists())
        assertFalse(VaultStore.dataFile(context, i2).exists())
        assertTrue(VaultStore.dataFile(context, i3).exists())
        assertEquals(listOf(i3.id), VaultStore.all(context).map { it.id })
        assertEquals(0L, Prefs.playbackPositionMs(context, i1.id))
        assertEquals(0L, Prefs.playbackPositionMs(context, i2.id))
    }

    @Test
    fun vaultStore_hlsCacheSizeAndClear() {
        val vaultCache = File(VaultStore.dir(context), ".hls_cache_abcd1234").apply { mkdirs() }
        File(vaultCache, "000000.seg").writeBytes(ByteArray(1024))
        File(vaultCache, "000001.seg").writeBytes(ByteArray(2048))

        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val workCache = File(File(base, "work/job1"), ".hls_cache_99887766").apply { mkdirs() }
        File(workCache, "000000.seg").writeBytes(ByteArray(512))

        assertEquals(3584L, VaultStore.hlsCacheSizeBytes(context))

        val freed = VaultStore.clearHlsCache(context)
        assertEquals(3584L, freed)
        assertEquals(0L, VaultStore.hlsCacheSizeBytes(context))
        assertFalse(vaultCache.exists())
        assertFalse(workCache.exists())
    }

    @Test
    fun prefs_privacySortAndPlaybackPosition() {
        assertTrue(Prefs.vaultPrivacyMask(context))
        Prefs.setVaultPrivacyMask(context, false)
        assertFalse(Prefs.vaultPrivacyMask(context))
        Prefs.setVaultPrivacyMask(context, true)

        assertEquals(Prefs.SORT_TIME, Prefs.vaultSortMode(context))
        Prefs.setVaultSortMode(context, Prefs.SORT_SIZE)
        assertEquals(Prefs.SORT_SIZE, Prefs.vaultSortMode(context))
        Prefs.setVaultSortMode(context, Prefs.SORT_NAME)
        assertEquals(Prefs.SORT_NAME, Prefs.vaultSortMode(context))
        Prefs.setVaultSortMode(context, "unknown")
        assertEquals(Prefs.SORT_TIME, Prefs.vaultSortMode(context))

        assertEquals(0L, Prefs.playbackPositionMs(context, "vid_x"))
        Prefs.setPlaybackPositionMs(context, "vid_x", 123_456L)
        assertEquals(123_456L, Prefs.playbackPositionMs(context, "vid_x"))
        Prefs.clearPlaybackPosition(context, "vid_x")
        assertEquals(0L, Prefs.playbackPositionMs(context, "vid_x"))
    }

    @Test
    fun vaultAuth_decoyPasswordVerifyModeAndClear() {
        VaultAuth.setPassword(context, "real1234")
        assertFalse(VaultAuth.hasDecoyPassword(context))

        VaultAuth.setDecoyPassword(context, "fake5678")
        assertTrue(VaultAuth.hasDecoyPassword(context))

        assertEquals(VaultAuth.RESULT_REAL, VaultAuth.verifyMode(context, "real1234"))
        assertEquals(VaultAuth.RESULT_DECOY, VaultAuth.verifyMode(context, "fake5678"))
        assertEquals(0, VaultAuth.failCount(context))

        assertEquals(VaultAuth.RESULT_FAIL, VaultAuth.verifyMode(context, "wrong000"))
        assertEquals(1, VaultAuth.failCount(context))

        // Decoy login also clears fail count
        assertEquals(VaultAuth.RESULT_DECOY, VaultAuth.verifyMode(context, "fake5678"))
        assertEquals(0, VaultAuth.failCount(context))

        VaultAuth.clearDecoyPassword(context)
        assertFalse(VaultAuth.hasDecoyPassword(context))
        assertEquals(VaultAuth.RESULT_FAIL, VaultAuth.verifyMode(context, "fake5678"))
    }

    @Test
    fun prefs_thumbsConcurrencyAndQualityDefaults() {
        assertFalse("缩略图必须默认关闭", Prefs.vaultShowThumbnails(context))
        Prefs.setVaultShowThumbnails(context, true)
        assertTrue(Prefs.vaultShowThumbnails(context))
        Prefs.setVaultShowThumbnails(context, false)

        assertEquals(3, Prefs.maxConcurrentTasks(context))
        Prefs.setMaxConcurrentTasks(context, 2)
        assertEquals(2, Prefs.maxConcurrentTasks(context))
        Prefs.setMaxConcurrentTasks(context, 99)
        assertEquals(3, Prefs.maxConcurrentTasks(context))
        Prefs.setMaxConcurrentTasks(context, 0)
        assertEquals(1, Prefs.maxConcurrentTasks(context))
        Prefs.setMaxConcurrentTasks(context, 3)

        assertEquals(Prefs.QUALITY_BEST, Prefs.qualityPref(context))
        Prefs.setQualityPref(context, Prefs.QUALITY_720)
        assertEquals(Prefs.QUALITY_720, Prefs.qualityPref(context))
        Prefs.setQualityPref(context, Prefs.QUALITY_480)
        assertEquals(Prefs.QUALITY_480, Prefs.qualityPref(context))
        Prefs.setQualityPref(context, "invalid")
        assertEquals(Prefs.QUALITY_BEST, Prefs.qualityPref(context))
    }

    @Test
    fun vaultStore_toggleStarPersists() {
        val dir = VaultStore.dir(context)
        val f = writeFakeMp4(dir, "star01.mp4")
        val item = VaultStore.register(context, "star01", f, "收藏测试.mp4")
        assertFalse(item.starred)

        assertTrue(VaultStore.toggleStar(context, item.id))
        assertTrue(VaultStore.all(context).first { it.id == item.id }.starred)

        assertFalse(VaultStore.toggleStar(context, item.id))
        assertFalse(VaultStore.all(context).first { it.id == item.id }.starred)
    }

    @Test
    fun prefs_playerSpeedAndAutoNext() {
        assertEquals(1.0f, Prefs.playerSpeed(context), 0.001f)
        Prefs.setPlayerSpeed(context, 1.5f)
        assertEquals(1.5f, Prefs.playerSpeed(context), 0.001f)
        Prefs.setPlayerSpeed(context, 1.0f)

        assertFalse(Prefs.playerAutoNext(context))
        Prefs.setPlayerAutoNext(context, true)
        assertTrue(Prefs.playerAutoNext(context))
        Prefs.setPlayerAutoNext(context, false)
    }

    @Test
    fun directDownloader_workStealingChunkAndWorkerSizing() {
        assertEquals(2L * 1024 * 1024, DirectDownloader.computeChunkSize(40L * 1024 * 1024))
        assertEquals(12, DirectDownloader.computeWorkers(40L * 1024 * 1024, 20))
        assertEquals(6, DirectDownloader.computeWorkers(12L * 1024 * 1024, 6))
        assertEquals(8, DirectDownloader.computeWorkers(12L * 1024 * 1024, 10))
        assertEquals(6, DirectDownloader.computeWorkers(6L * 1024 * 1024, 8))
    }

    @Test
    fun vaultStore_cleanTmpRespectsWindowAndForce() {
        val tmpDir = VaultStore.tmpDir(context)
        VaultStore.cleanTmp(context, force = true)

        val now = System.currentTimeMillis()
        val recentFile = File(tmpDir, "recent.mp4").apply {
            writeBytes(ByteArray(32))
            setLastModified(now - 5L * 60L * 1000L)
        }
        val expiredFile = File(tmpDir, "expired.mp4").apply {
            writeBytes(ByteArray(32))
            setLastModified(now - 31L * 60L * 1000L)
        }
        val futureFile = File(tmpDir, "future.mp4").apply {
            writeBytes(ByteArray(32))
            setLastModified(now + 10L * 60L * 1000L)
        }
        val expiredSubDir = File(tmpDir, "expired_sub").apply { mkdirs() }
        val expiredNested = File(expiredSubDir, "nested.tmp").apply {
            writeBytes(ByteArray(16))
            setLastModified(now - 31L * 60L * 1000L)
        }
        expiredSubDir.setLastModified(now - 31L * 60L * 1000L)

        VaultStore.cleanTmp(context, force = false)

        assertTrue("30 分钟内的临时文件应保留", recentFile.exists())
        assertFalse("超过 30 分钟的临时文件应删除", expiredFile.exists())
        assertFalse("未来时间戳的临时文件应删除", futureFile.exists())
        assertFalse("过期子目录应递归删除", expiredSubDir.exists())
        assertFalse("过期子目录内文件应一并删除", expiredNested.exists())

        val recentSubDir = File(tmpDir, "recent_sub").apply { mkdirs() }
        val recentNested = File(recentSubDir, "nested.tmp").apply {
            writeBytes(ByteArray(16))
            setLastModified(now - 2L * 60L * 1000L)
        }
        recentSubDir.setLastModified(now - 2L * 60L * 1000L)

        VaultStore.cleanTmp(context, force = true)

        assertFalse("force=true 应删除 30 分钟内的临时文件", recentFile.exists())
        assertFalse("force=true 应递归删除子目录", recentSubDir.exists())
        assertFalse("force=true 应递归删除子目录内文件", recentNested.exists())
    }
}
