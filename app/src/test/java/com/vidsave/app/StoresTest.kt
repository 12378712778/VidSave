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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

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
        // 4.5.0/4.5.1 起 VaultStore 与 CookieStore 生产默认严格 Fail-Closed，Robolectric 环境下注入测试 AES-256 密钥
        val testKey = SecretKeySpec(ByteArray(32) { i -> (i + 1).toByte() }, "AES")
        VaultStore.testKeyProvider = { testKey }
        CookieStore.testKeyProvider = { testKey }
        CookieStore.testLegacyVaultKeyProvider = null
        // 每个用例从干净状态开始
        VaultAuth.reset(context)
        VaultStore.clearAll(context)
        HistoryStore.clear(context)
        CookieStore.clear(context)
    }

    @After
    fun tearDown() {
        VaultStore.clearAll(context)
        VaultStore.testKeyProvider = null
        CookieStore.clear(context)
        CookieStore.testKeyProvider = null
        CookieStore.testLegacyVaultKeyProvider = null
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
        assertTrue("新入库视频必须走 VSE3 加密，禁止静默降级明文", item.encrypted)
        assertNull("VSE 加密文件不应暴露明文 playablePath", VaultStore.playablePath(context, item))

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

        // 1. 旧明文文件分支：正常 MP4 头可播，非视频垃圾字节必须被 playablePath 拒绝
        val okPlainId = "legacy_ok_01"
        val okPlainFile = writeFakeMp4(dir, "$okPlainId.mp4")
        val okPlainItem = VaultStore.Item(
            id = okPlainId,
            name = "正常明文.mp4",
            sizeBytes = okPlainFile.length(),
            addedAt = 1L,
            mime = "video/mp4",
            ext = "mp4",
            encrypted = false
        )
        assertEquals(
            "未加密合法 MP4 头应返回明文 playablePath",
            okPlainFile.absolutePath,
            VaultStore.playablePath(context, okPlainItem)
        )

        val garbageId = "garbage01"
        val garbageFile = File(dir, "$garbageId.mp4")
        // 扩展名是 mp4，但内容是垃圾 —— 只信文件头
        garbageFile.writeBytes(ByteArray(2048) { 0x7F })
        val garbagePlainItem = VaultStore.Item(
            id = garbageId,
            name = "假的.mp4",
            sizeBytes = garbageFile.length(),
            addedAt = 2L,
            mime = "video/mp4",
            ext = "mp4",
            encrypted = false
        )
        assertNull("未加密垃圾字节不能当视频播", VaultStore.playablePath(context, garbagePlainItem))

        // 2. VSE3 加密分支：正常加密条目可通过 openMediaSource() 解密，篡改密文或垃圾字节必须被拒绝
        val encId = "enc_verify_01"
        val encSrc = writeFakeMp4(dir, "$encId.mp4", extra = 2048)
        val encItem = VaultStore.register(context, encId, encSrc, "加密视频.mp4")
        assertTrue("新入库条目应为加密状态", encItem.encrypted)

        val validSource = VaultStore.openMediaSource(context, encItem)
        assertNotNull("合法 VSE3 条目应可打开 MediaDataSource", validSource)
        validSource!!.use { ds ->
            val head = ByteArray(8)
            val n = ds.readAt(0L, head, 0, head.size)
            assertEquals(8, n)
            assertEquals("ftyp", String(head, 4, 4, Charsets.US_ASCII))
        }

        // 篡改密文尾字节：GCM 验签必须抛 IOException（或拒绝打开）
        val vseFile = VaultStore.dataFile(context, encItem)
        val tampered = vseFile.readBytes()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        vseFile.writeBytes(tampered)
        val tamperedSource = VaultStore.openMediaSource(context, encItem)
        if (tamperedSource != null) {
            var authFailed = false
            tamperedSource.use { ds ->
                try {
                    ds.readAt(0L, ByteArray(64), 0, 64)
                } catch (_: IOException) {
                    authFailed = true
                }
            }
            assertTrue("篡改密文后 openMediaSource 读取必须抛出 IOException", authFailed)
        }

        // 整文件替换为垃圾字节：openMediaSource() 必须返回 null
        vseFile.writeBytes(ByteArray(2048) { 0x7F })
        assertNull("垃圾字节覆盖的加密文件不能打开 MediaDataSource", VaultStore.openMediaSource(context, encItem))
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
        assertTrue("导入私密空间的视频必须走 VSE3 加密，禁止静默降级明文", item.encrypted)
        assertNull("VSE 加密入库后不应暴露明文 playablePath", VaultStore.playablePath(context, item))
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

        assertFalse("加密模式下不应落明文 cookies.txt", CookieStore.file(context).exists())
        val text = CookieStore.withTempCookieFile(context) { it?.readText().orEmpty() }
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

        assertFalse("加密模式下不应落明文 cookies.txt", CookieStore.file(context).exists())
        val text = CookieStore.withTempCookieFile(context) { it?.readText().orEmpty() }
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
        assertFalse(Prefs.vaultPrivacyMask(context))
        Prefs.setVaultPrivacyMask(context, true)
        assertTrue(Prefs.vaultPrivacyMask(context))
        Prefs.setVaultPrivacyMask(context, false)
        assertFalse(Prefs.vaultPrivacyMask(context))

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

    // ---------------------------------------------------------------- HistoryStore 独立文件落盘与迁移（4.5.1）

    private fun resetHistoryCacheForTest() {
        val field = HistoryStore::class.java.getDeclaredField("cache").apply {
            isAccessible = true
        }
        field.set(HistoryStore, null)
    }

    private fun historyIoExecutorForTest(): ExecutorService {
        val field = HistoryStore::class.java.getDeclaredField("ioExecutor").apply {
            isAccessible = true
        }
        return field.get(HistoryStore) as ExecutorService
    }

    private fun awaitHistoryIoForTest() {
        historyIoExecutorForTest().submit {}.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun historyStore_clearConcurrentOrdering_protectsNewRecordAndPreventsStaleResurrection() {
        val historyFile = File(context.filesDir, "history_v1.json")
        val executor = historyIoExecutorForTest()

        // 1. record(old) -> clear -> record(new)：旧 clear 不得抹掉新 record，旧 write 不得覆盖新 record
        val gate1 = CountDownLatch(1)
        val started1 = CountDownLatch(1)
        executor.execute {
            started1.countDown()
            gate1.await(3, TimeUnit.SECONDS)
        }
        try {
            assertTrue(started1.await(3, TimeUnit.SECONDS))
            HistoryStore.record(context, "https://a.com/old.mp4", "旧记录", "", "MP4", "a.com")
            HistoryStore.clear(context)
            HistoryStore.record(context, "https://a.com/new.mp4", "新记录", "", "MP4", "a.com")
        } finally {
            gate1.countDown()
        }
        awaitHistoryIoForTest()

        assertTrue("新 record 落盘后 history_v1.json 必须存在", historyFile.isFile && historyFile.length() > 0L)
        resetHistoryCacheForTest()
        val afterClearThenRecord = HistoryStore.all(context)
        assertEquals(1, afterClearThenRecord.size)
        assertEquals("https://a.com/new.mp4", afterClearThenRecord[0].url)
        assertEquals("新记录", afterClearThenRecord[0].title)

        // 2. record(stale) -> clear：积压的旧 write 不得复活已 clear 的历史
        val gate2 = CountDownLatch(1)
        val started2 = CountDownLatch(1)
        executor.execute {
            started2.countDown()
            gate2.await(3, TimeUnit.SECONDS)
        }
        try {
            assertTrue(started2.await(3, TimeUnit.SECONDS))
            HistoryStore.record(context, "https://a.com/stale_1.mp4", "待清除1", "", "MP4", "a.com")
            HistoryStore.record(context, "https://a.com/stale_2.mp4", "待清除2", "", "MP4", "a.com")
            HistoryStore.clear(context)
        } finally {
            gate2.countDown()
        }
        awaitHistoryIoForTest()

        assertFalse("clear 后不应被旧 write 复活 history_v1.json", historyFile.exists())
        resetHistoryCacheForTest()
        assertTrue("清空后重新加载历史必须为空", HistoryStore.all(context).isEmpty())
    }

    @Test
    fun historyStore_migratesLegacySharedPrefsAtomicallyToHistoryV1Json_andReloadsAfterCacheReset() {
        HistoryStore.clear(context)
        val historyFile = File(context.filesDir, "history_v1.json")
        assertFalse("初始不应存在 history_v1.json", historyFile.exists())

        // 2a. 向旧 SharedPreferences 写入历史 JSON
        val legacyArr = JSONArray().apply {
            put(
                JSONObject().apply {
                    put("url", "https://cdn.example.com/legacy/1.mp4")
                    put("title", "老历史视频一")
                    put("pageUrl", "https://example.com/post/1")
                    put("kind", "MP4")
                    put("host", "cdn.example.com")
                    put("foundAt", 1700000001000L)
                    put("status", HistoryStore.STATUS_DONE)
                    put("fileName", "legacy_1.mp4")
                    put("sizeBytes", 4096L)
                }
            )
            put(
                JSONObject().apply {
                    put("url", "https://cdn.example.com/legacy/2.m3u8")
                    put("title", "老历史视频二")
                    put("pageUrl", "https://example.com/post/2")
                    put("kind", "HLS")
                    put("host", "cdn.example.com")
                    put("foundAt", 1700000002000L)
                    put("status", HistoryStore.STATUS_NEW)
                    put("fileName", "")
                    put("sizeBytes", 0L)
                }
            )
        }
        val legacyPrefs = context.getSharedPreferences("vidsave_history", Context.MODE_PRIVATE)
        assertTrue(legacyPrefs.edit().putString("items", legacyArr.toString()).commit())
        resetHistoryCacheForTest()

        // 2b. 调用 all(context) 触发一次性迁移
        val migrated = HistoryStore.all(context)
        assertEquals(2, migrated.size)
        assertEquals("老历史视频一", migrated[0].title)
        assertEquals("legacy_1.mp4", migrated[0].fileName)
        assertEquals(HistoryStore.STATUS_DONE, migrated[0].status)
        assertEquals("老历史视频二", migrated[1].title)

        // 等待异步落盘完成（兼容同步与异步落盘实现）
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            if (historyFile.isFile && historyFile.length() > 0L && !legacyPrefs.contains("items")) {
                break
            }
            Thread.sleep(20)
        }

        assertTrue("迁移后 history_v1.json 必须存在且非空", historyFile.isFile && historyFile.length() > 0L)
        val rawOnDisk = historyFile.readText()
        assertTrue("落盘文件应包含迁移后的记录一", rawOnDisk.contains("https://cdn.example.com/legacy/1.mp4"))
        assertTrue("落盘文件应包含迁移后的记录二", rawOnDisk.contains("https://cdn.example.com/legacy/2.m3u8"))
        assertFalse("落盘完成后旧 SharedPreferences 键必须被清理", legacyPrefs.contains("items"))

        // 2c. 清空内存缓存后仅从 history_v1.json 完整读回
        resetHistoryCacheForTest()
        val reloaded = HistoryStore.all(context)
        assertEquals(2, reloaded.size)
        assertEquals("https://cdn.example.com/legacy/1.mp4", reloaded[0].url)
        assertEquals("老历史视频一", reloaded[0].title)
        assertEquals(4096L, reloaded[0].sizeBytes)
        assertEquals("https://cdn.example.com/legacy/2.m3u8", reloaded[1].url)
        assertNotNull(HistoryStore.findByUrl(context, "https://example.com/post/1"))
    }

    // ---------------------------------------------------------------- CookieStore Fail-Closed / 合并 / KEK 迁移（4.5.1 / 4.5.5）

    @Test
    fun cookieStore_productionFailClosed_refusesPlaintextAndPreservesExistingEncFile() {
        // 生产模式：不注入测试密钥，Robolectric 环境无 AndroidKeyStore
        CookieStore.testKeyProvider = null
        CookieStore.clear(context)

        val plainFile = CookieStore.file(context)
        val encFile = CookieStore.encFile(context)

        // 3a. 无已有 cookies.enc 时导入必须失败，且绝不落明文 cookies.txt
        val firstAttempt = runCatching {
            CookieStore.importFromText(context, "auth_token=secret_token_1; ct0=secret_ct0_1")
        }
        val firstFailed = firstAttempt.isFailure || (firstAttempt.getOrNull()?.count == 0)
        assertTrue("生产模式无 Keystore 时 importFromText() 应失败，实际：$firstAttempt", firstFailed)
        assertFalse("Fail-Closed 绝不能落明文 cookies.txt", plainFile.exists())
        assertFalse("加密失败不应残留空或损坏的 cookies.enc", encFile.exists())

        // 3b. 预先存在 cookies.enc 时，再次导入失败不得删除或破坏已有 cookies.enc
        val existingEncBytes = "SIMULATED_EXISTING_COOKIES_ENC_PAYLOAD_451".toByteArray(Charsets.UTF_8)
        encFile.parentFile?.mkdirs()
        encFile.writeBytes(existingEncBytes)

        val secondAttempt = runCatching {
            CookieStore.importFromText(context, "auth_token=secret_token_2; ct0=secret_ct0_2")
        }
        val secondFailed = secondAttempt.isFailure || (secondAttempt.getOrNull()?.count == 0)
        assertTrue("已有 cookies.enc 时无 Keystore 导入仍应失败，实际：$secondAttempt", secondFailed)
        assertFalse("失败后绝不能落明文 cookies.txt", plainFile.exists())
        assertTrue("失败后不得删除已有 cookies.enc", encFile.isFile)
        assertArrayEquals("失败后已有 cookies.enc 内容必须保持完整", existingEncBytes, encFile.readBytes())
    }

    @Test
    fun cookieStore_importFromText_mergesByDomainAndPreservesAuthToken() {
        val initialCookies = buildString {
            appendLine("# Netscape HTTP Cookie File")
            appendLine(".x.com\tTRUE\t/\tTRUE\t2147483647\tauth_token\treal_tok")
            appendLine(".x.com\tTRUE\t/\tTRUE\t2147483647\tct0\treal_ct0")
            appendLine(".other.example\tTRUE\t/\tTRUE\t2147483647\tsession_id\tkeep_other")
        }
        val firstRes = CookieStore.importFromText(context, initialCookies)
        assertTrue("首次导入应识别 auth_token", firstRes.hasAuthToken)

        // 再次导入仅含访客 Cookie 的文本，不应洗白原有 auth_token、ct0 与其他域名 Cookie
        CookieStore.importFromText(context, "guest_id=v1", defaultDomain = ".x.com")

        val xAuth = CookieStore.readXAuth(context)
        assertNotNull("合并后 X 登录态应完整保留", xAuth)
        assertEquals("real_tok", xAuth!!.authToken)
        assertEquals("real_ct0", xAuth.ct0)
        assertTrue("新增访客 Cookie 应一并保留", xAuth.cookieHeader.contains("guest_id=v1"))

        val mergedText = CookieStore.withTempCookieFile(context) { f -> f?.readText().orEmpty() }
        assertTrue("auth_token 不应被洗白", mergedText.contains("\tauth_token\treal_tok"))
        assertTrue("ct0 不应被洗白", mergedText.contains("\tct0\treal_ct0"))
        assertTrue("guest_id 应写入合并结果", mergedText.contains("\tguest_id\tv1"))
        assertTrue(
            "其他域名 Cookie 应完整保留",
            mergedText.contains(".other.example\t") && mergedText.contains("\tsession_id\tkeep_other")
        )
    }

    @Test
    fun cookieStore_migratesLegacyVaultKekToNewCookieKekAtomically() {
        val legacyKey = SecretKeySpec(ByteArray(32) { (it + 11).toByte() }, "AES")
        val newCookieKey = SecretKeySpec(ByteArray(32) { (it + 77).toByte() }, "AES")

        // 先用旧 Vault KEK 写入加密的 cookies.enc
        CookieStore.testKeyProvider = { legacyKey }
        CookieStore.testLegacyVaultKeyProvider = null
        val legacyCookies = buildString {
            appendLine("# Netscape HTTP Cookie File")
            appendLine(".x.com\tTRUE\t/\tTRUE\t2147483647\tauth_token\tlegacy_auth_tok")
            appendLine(".x.com\tTRUE\t/\tTRUE\t2147483647\tct0\tlegacy_ct0_val")
        }
        val imported = CookieStore.importFromText(context, legacyCookies)
        assertTrue("旧密钥写入应识别 auth_token", imported.hasAuthToken)
        assertTrue("应生成加密 cookies.enc", CookieStore.encFile(context).isFile)

        // 切换为新 Cookie KEK，并提供旧 Vault KEK 触发平滑读取与原子迁移
        CookieStore.testKeyProvider = { newCookieKey }
        CookieStore.testLegacyVaultKeyProvider = { legacyKey }
        val migratedAuth = CookieStore.readXAuth(context)
        assertNotNull("应通过旧 Vault KEK 平滑读出登录态", migratedAuth)
        assertEquals("legacy_auth_tok", migratedAuth!!.authToken)
        assertEquals("legacy_ct0_val", migratedAuth.ct0)

        // 移除旧 Vault KEK（模拟 Vault 密钥已销毁），验证已原子重写为新 Cookie KEK
        CookieStore.testLegacyVaultKeyProvider = null
        val decryptedDisk = CookieStore.withTempCookieFile(context) { it?.readText().orEmpty() }
        assertTrue("磁盘 cookies.enc 应能被新 Cookie KEK 解密出 auth_token", decryptedDisk.contains("legacy_auth_tok"))
        assertTrue("磁盘 cookies.enc 应能被新 Cookie KEK 解密出 ct0", decryptedDisk.contains("legacy_ct0_val"))
        val postMigrationAuth = CookieStore.readXAuth(context)
        assertNotNull("旧 Vault 密钥移除后仍应能用新 Cookie KEK 正常读出", postMigrationAuth)
        assertEquals("legacy_auth_tok", postMigrationAuth!!.authToken)
        assertEquals("legacy_ct0_val", postMigrationAuth.ct0)
    }

    @Test
    fun cookieStore_transientKeyErrorPreservesEncFileAndRecoversAfterRestore() {
        val validKey = SecretKeySpec(ByteArray(32) { (it + 33).toByte() }, "AES")
        try {
            CookieStore.testKeyProvider = { validKey }
            CookieStore.testLegacyVaultKeyProvider = null

            val imported = CookieStore.importFromText(context, "auth_token=transient_tok; ct0=transient_ct0")
            assertEquals(2, imported.count)
            val encFile = CookieStore.encFile(context)
            assertTrue("写入后应生成 cookies.enc", encFile.isFile && encFile.length() > 0L)
            val originalBytes = encFile.readBytes()

            // 模拟 Keystore/Provider 抛出瞬时异常
            CookieStore.testKeyProvider = { throw ProviderException("simulated transient keystore error") }
            assertNull("瞬时异常时 readXAuth 应返回 null", CookieStore.readXAuth(context))
            assertTrue("瞬时异常绝不能删除 cookies.enc", encFile.isFile)
            assertArrayEquals("瞬时异常绝不能篡改 cookies.enc 内容", originalBytes, encFile.readBytes())

            // 模拟密钥提供者暂时不可用（null）
            CookieStore.testKeyProvider = null
            assertNull("密钥暂不可用时 readXAuth 应返回 null", CookieStore.readXAuth(context))
            assertTrue("密钥暂不可用时仍应保留 cookies.enc", encFile.isFile)
            assertArrayEquals("密钥暂不可用时 cookies.enc 应保持原样", originalBytes, encFile.readBytes())

            // 瞬态密钥异常期间尝试写入合并，必须抛 IOException 拒绝把旧库当空覆盖
            CookieStore.testKeyProvider = { throw ProviderException("simulated transient keystore error") }
            var writeRejected = false
            try {
                CookieStore.importFromText(context, "auth_token=overwrite_tok; ct0=overwrite_ct0")
            } catch (_: java.io.IOException) {
                writeRejected = true
            }
            assertTrue("瞬态异常时写入合并应抛 IOException 拒绝覆盖", writeRejected)
            assertArrayEquals("拒绝覆盖后 cookies.enc 应保持原样", originalBytes, encFile.readBytes())

            // 恢复 testKeyProvider 后应可正常读回原 Cookie
            CookieStore.testKeyProvider = { validKey }
            val recovered = CookieStore.readXAuth(context)
            assertNotNull("恢复密钥后应能正常读出原 Cookie", recovered)
            assertEquals("transient_tok", recovered!!.authToken)
            assertEquals("transient_ct0", recovered.ct0)
        } finally {
            CookieStore.testKeyProvider = null
            CookieStore.testLegacyVaultKeyProvider = null
        }
    }

    @Test
    fun cookieStore_usesVsc1AadAndMigratesLegacyNoAadCiphertextAutomatically() {
        val key = SecretKeySpec(ByteArray(32) { (it + 55).toByte() }, "AES")
        val aad = "VSC1".toByteArray(Charsets.US_ASCII)

        fun decryptRaw(all: ByteArray, useAad: Boolean): String {
            val ivLen = all[0].toInt() and 0xFF
            val iv = all.copyOfRange(1, 1 + ivLen)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            if (useAad) {
                cipher.updateAAD(aad)
            }
            val plain = cipher.doFinal(all, 1 + ivLen, all.size - 1 - ivLen)
            return String(plain, Charsets.UTF_8)
        }

        try {
            CookieStore.testKeyProvider = { key }
            CookieStore.testLegacyVaultKeyProvider = null

            // 1. 新写入必须使用 AAD "VSC1"
            val imported = CookieStore.importFromText(context, "auth_token=aad_tok_1; ct0=aad_ct0_1")
            assertEquals(2, imported.count)
            val encFile = CookieStore.encFile(context)
            assertTrue(encFile.isFile)
            val rawWithAad = encFile.readBytes()

            var noAadFailed = false
            try {
                decryptRaw(rawWithAad, useAad = false)
            } catch (_: AEADBadTagException) {
                noAadFailed = true
            }
            assertTrue("带 AAD 密文在无 AAD 条件下必须校验失败", noAadFailed)

            val plainWithAad = decryptRaw(rawWithAad, useAad = true)
            assertTrue(plainWithAad.contains("	auth_token	aad_tok_1"))
            assertTrue(plainWithAad.contains("	ct0	aad_ct0_1"))

            val auth1 = CookieStore.readXAuth(context)
            assertNotNull(auth1)
            assertEquals("aad_tok_1", auth1!!.authToken)
            assertEquals("aad_ct0_1", auth1.ct0)

            // 2. 写入旧版无 AAD 密文，验证可读出并自动重写迁移为带 AAD "VSC1" 格式
            CookieStore.clear(context)
            val legacyPlain = buildString {
                appendLine("# Netscape HTTP Cookie File")
                appendLine(".x.com	TRUE	/	TRUE	2147483647	auth_token	legacy_no_aad_tok")
                appendLine(".x.com	TRUE	/	TRUE	2147483647	ct0	legacy_no_aad_ct0")
            }
            val legacyCipher = Cipher.getInstance("AES/GCM/NoPadding")
            legacyCipher.init(Cipher.ENCRYPT_MODE, key)
            val legacyIv = legacyCipher.iv
            val legacyCt = legacyCipher.doFinal(legacyPlain.toByteArray(Charsets.UTF_8))
            encFile.parentFile?.mkdirs()
            encFile.writeBytes(byteArrayOf(legacyIv.size.toByte()) + legacyIv + legacyCt)

            val migratedAuth = CookieStore.readXAuth(context)
            assertNotNull("旧版无 AAD 密文应兼容读出", migratedAuth)
            assertEquals("legacy_no_aad_tok", migratedAuth!!.authToken)
            assertEquals("legacy_no_aad_ct0", migratedAuth.ct0)

            val migratedRaw = encFile.readBytes()
            var migratedNoAadFailed = false
            try {
                decryptRaw(migratedRaw, useAad = false)
            } catch (_: AEADBadTagException) {
                migratedNoAadFailed = true
            }
            assertTrue("自动迁移后的密文必须绑定 AAD，无 AAD 解密应失败", migratedNoAadFailed)

            val migratedPlain = decryptRaw(migratedRaw, useAad = true)
            assertTrue("迁移后带 AAD 解密应包含原 auth_token", migratedPlain.contains("	auth_token	legacy_no_aad_tok"))
            assertTrue("迁移后带 AAD 解密应包含原 ct0", migratedPlain.contains("	ct0	legacy_no_aad_ct0"))
        } finally {
            CookieStore.testKeyProvider = null
            CookieStore.testLegacyVaultKeyProvider = null
        }
    }

    // ---------------------------------------------------------------- Prefs X GraphQL queryId

    @Test
    fun defaultQueryId_isUsableBeforeAnySniff() {
        context.getSharedPreferences("vidsave_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        assertEquals(Prefs.DEFAULT_X_GRAPHQL_QUERY_ID, Prefs.xGraphqlQueryId(context))
    }

    @Test
    fun capture_updatesQueryIdFromRealXGraphqlRequest() {
        context.getSharedPreferences("vidsave_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val url = "https://x.com/i/api/graphql/AbC-123_xyz/TweetResultByRestId" +
            "?variables=%7B%22tweetId%22%3A%221%22%7D&features=%7B%7D"
        assertTrue(Prefs.captureXGraphqlQueryId(context, url))
        assertEquals("AbC-123_xyz", Prefs.xGraphqlQueryId(context))
    }

    @Test
    fun capture_ignoresOtherGraphqlOperationsAndDomains() {
        context.getSharedPreferences("vidsave_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        assertFalse(
            Prefs.captureXGraphqlQueryId(
                context,
                "https://x.com/i/api/graphql/SomeId/HomeTimeline?variables=%7B%7D"
            )
        )
        assertFalse(
            Prefs.captureXGraphqlQueryId(
                context,
                "https://example.com/i/api/graphql/SomeId/TweetResultByRestId"
            )
        )
        assertEquals(Prefs.DEFAULT_X_GRAPHQL_QUERY_ID, Prefs.xGraphqlQueryId(context))
    }
}
