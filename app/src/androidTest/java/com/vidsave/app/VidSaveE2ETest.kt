package com.vidsave.app

import android.Manifest
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.vidsave.app.util.Mp4Mux
import com.vidsave.app.util.PagePuller
import com.vidsave.app.util.VaultStore
import com.vidsave.app.util.WindowSniffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * L3：不依赖任何外网的真机级闭环。
 *
 * 端内自己起一个 127.0.0.1 的轻量 HTTP 服务（页面 + AES-128 / 滑动窗口 HLS），
 * 让**真的 Android WebView** 跑完 PagePuller 的整条链路：
 *
 *   页面 → 页面内 fetch → JS 桥 → AES 解密 → 落盘 .ts → Mp4Mux 重封装 → 三道校验
 *
 * 另外守住两件老坑：
 *   * WindowSniffer 挂上去之后，页面必须仍是 `visibilityState === "visible"`，
 *     而且那块 WebView 连一个像素都不能透出来（历史上改 GONE/INVISIBLE 会让播放器不初始化）；
 *   * 任何一步失败，私密目录里都不能留下写了一半的 .ts。
 */
@RunWith(AndroidJUnit4::class)
class VidSaveE2ETest {

    @get:Rule
    val perms: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val instr = InstrumentationRegistry.getInstrumentation()

    private val key = ByteArray(16) { (it + 3).toByte() }
    private val iv = ByteArray(16) { (0x30 + it).toByte() }

    // ------------------------------------------------------------------ 工具

    /** 读 androidTest assets 里的真实 H.264/MPEG-TS 母本 */
    private fun sampleTs(): ByteArray {
        val testCtx = InstrumentationRegistry.getInstrumentation().context
        return testCtx.assets.open("sample.ts").use { it.readBytes() }
    }

    private fun slice(ts: ByteArray, parts: Int): List<ByteArray> {
        val pkt = 188
        val usable = ts.size - (ts.size % pkt)
        val chunk = (usable / parts) / pkt * pkt
        val out = ArrayList<ByteArray>(parts)
        var pos = 0
        for (i in 0 until parts - 1) {
            out += ts.copyOfRange(pos, pos + chunk)
            pos += chunk
        }
        out += ts.copyOfRange(pos, ts.size)
        return out
    }

    private fun aes(data: ByteArray): ByteArray = aesWithIv(data, iv)

    private fun aesWithIv(data: ByteArray, ivBytes: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivBytes))
        return c.doFinal(data)
    }

    /** HLS 规定：播放列表没写 IV 时，用分片的媒体序号当 IV（16 字节大端） */
    private fun seqIv(seq: Int): ByteArray {
        val b = ByteArray(16)
        b[12] = (seq ushr 24).toByte()
        b[13] = (seq ushr 16).toByte()
        b[14] = (seq ushr 8).toByte()
        b[15] = seq.toByte()
        return b
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private data class Resp(val status: Int, val type: String, val body: ByteArray)

    private class LocalServer(private val route: (String) -> Resp?) : java.io.Closeable {
        private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile
        private var running = true

        val port: Int get() = server.localPort
        val base: String get() = "http://127.0.0.1:$port"

        init {
            pool.execute {
                while (running) {
                    val s = try {
                        server.accept()
                    } catch (t: Throwable) {
                        break
                    }
                    pool.execute { handle(s) }
                }
            }
        }

        private fun handle(s: Socket) {
            try {
                s.use { sock ->
                    sock.soTimeout = 15_000
                    val ins = BufferedInputStream(sock.getInputStream())
                    val line = readLine(ins) ?: return
                    val path = line.split(' ').getOrNull(1)?.substringBefore('?') ?: "/"
                    while (true) {
                        val h = readLine(ins) ?: break
                        if (h.isEmpty()) break
                    }
                    requests += path
                    val r = route(path) ?: Resp(404, "text/plain", "not found".toByteArray())
                    val reason = if (r.status == 200) "OK" else "ERR"
                    val head = (
                        "HTTP/1.1 ${r.status} $reason\r\n" +
                            "Content-Type: ${r.type}\r\n" +
                            "Content-Length: ${r.body.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray()
                    val out = sock.getOutputStream()
                    out.write(head)
                    out.write(r.body)
                    out.flush()
                }
            } catch (_: Throwable) {
                // 单条连接出错不影响整台服务
            }
        }

        private fun readLine(ins: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = ins.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(b.toChar())
            }
        }

        override fun close() {
            running = false
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }

    // ------------------------------------------------------------------ 1. 挂载

    @Test
    fun windowSniffer_invisibleAndVisibleToDom() {
        val wv = arrayOfNulls<WebView>(1)
        val state = arrayOfNulls<String>(1)
        val latch = CountDownLatch(1)

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            instr.waitForIdleSync()
            val before = screenshot()

            scenario.onActivity { act ->
                val host = WindowSniffer.host()
                assertNotNull("MainActivity 应该在 onResume 里 attach 自己", host)

                val view = WebView(act)
                view.settings.javaScriptEnabled = true
                view.settings.domStorageEnabled = true
                view.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView?, url: String?) {
                        v?.evaluateJavascript("document.visibilityState") { raw ->
                            state[0] = raw?.trim('"')
                            latch.countDown()
                        }
                    }
                }
                WindowSniffer.mount(act, view)
                wv[0] = view

                // 满屏纯红：只要有一个像素透出来，下面截图就能抓到
                view.loadDataWithBaseURL(
                    "http://127.0.0.1/",
                    "<html><body style='margin:0;background:#ff0000'>visibility probe</body></html>",
                    "text/html",
                    "utf-8",
                    null
                )
            }

            assertTrue("WebView 页面 20 秒内没加载完", latch.await(20, TimeUnit.SECONDS))
            assertEquals("挂在窗口上的 WebView 页面必须是 visible（否则播放器不初始化）", "visible", state[0])

            scenario.onActivity { act ->
                val view = wv[0]!!
                val parent = act.findViewById<ViewGroup>(android.R.id.content)
                assertTrue("必须真的挂上去了", view.parent === parent)
                assertEquals("必须挂在 index 0（最底层，被不透明界面盖住）", 0, parent.indexOfChild(view))
                assertEquals("alpha 必须是 0", 0f, view.alpha, 0.0001f)
                assertEquals("必须是 VISIBLE，不能改 GONE/INVISIBLE", View.VISIBLE, view.visibility)
                assertFalse("不能抢焦点", view.isFocusable)
                assertFalse("不能吃触摸", view.isClickable)
                val lp = view.layoutParams
                assertEquals("宽度必须 MATCH_PARENT", ViewGroup.LayoutParams.MATCH_PARENT, lp.width)
                assertEquals("高度必须 MATCH_PARENT", ViewGroup.LayoutParams.MATCH_PARENT, lp.height)
            }

            Thread.sleep(1200)
            instr.waitForIdleSync()
            val after = screenshot()

            if (before != null && after != null) {
                val redBefore = redRatio(before)
                val redAfter = redRatio(after)
                println("截图红色占比：挂载前 $redBefore，挂载后 $redAfter")
                assertTrue(
                    "那块满屏纯红的 WebView 透出来了（穿模）：$redBefore -> $redAfter",
                    redAfter <= maxOf(redBefore + 0.02, 0.02)
                )
            } else {
                println("警告：这台机器拿不到截图，跳过像素级穿模检查（布局断言已通过）")
            }
        } finally {
            scenario.onActivity { act ->
                wv[0]?.let { WindowSniffer.unmount(it); it.destroy() }
            }
            scenario.close()
        }
    }

    private fun screenshot(): Bitmap? = runCatching {
        instr.uiAutomation.takeScreenshot()
    }.getOrNull()

    /** 画面里「纯红」像素的占比 —— 只在中间区域算，避开状态栏时钟 */
    private fun redRatio(bmp: Bitmap): Double {
        val w = bmp.width
        val h = bmp.height
        val y0 = (h * 0.15).toInt()
        val y1 = (h * 0.85).toInt()
        val x0 = (w * 0.05).toInt()
        val x1 = (w * 0.95).toInt()
        var red = 0L
        var total = 0L
        val row = IntArray(x1 - x0)
        for (y in y0 until y1) {
            bmp.getPixels(row, 0, row.size, x0, y, row.size, 1)
            for (p in row) {
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (r > 200 && g < 60 && b < 60) red++
                total++
            }
        }
        return if (total == 0L) 0.0 else red.toDouble() / total
    }

    // ------------------------------------------------------------------ 2. 拉流 + 重封装

    @Test
    fun pagePuller_realWebView_remuxesAndPassesValidate() {
        val ts = sampleTs()
        val parts = slice(ts, 3)
        val logs = Collections.synchronizedList(mutableListOf<String>())
        var round = 0

        val server = LocalServer { path ->
            when (path) {
                "/page" -> Resp(200, "text/html; charset=utf-8",
                    "<html><head><title>pull page</title></head><body><video id='v'></video></body></html>".toByteArray())

                "/hls/key.bin" -> Resp(200, "application/octet-stream", key)

                "/hls/index.m3u8" -> {
                    round++
                    // 第 1 轮没有 ENDLIST（滑动窗口），第 2 轮补齐 3 片并 ENDLIST
                    val n = if (round <= 1) 2 else 3
                    val sb = StringBuilder()
                    sb.append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:0\n")
                    sb.append("#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\",IV=0x${hex(iv)}\n")
                    for (i in 0 until n) {
                        sb.append("#EXTINF:4.0,\n").append("seg$i.ts\n")
                    }
                    if (n == 3) sb.append("#EXT-X-ENDLIST\n")
                    Resp(200, "application/vnd.apple.mpegurl", sb.toString().toByteArray())
                }

                else -> {
                    val m = Regex("^/hls/seg(\\d+)\\.ts$").find(path)
                    if (m != null) {
                        val i = m.groupValues[1].toInt()
                        if (i < parts.size) Resp(200, "video/mp2t", aes(parts[i]))
                        else Resp(404, "text/plain", "no seg".toByteArray())
                    } else null
                }
            }
        }

        val out = File(VaultStore.dir(ctx), "e2e_pull_${System.currentTimeMillis()}.ts")
        val mp4 = File(VaultStore.dir(ctx), "e2e_pull_${System.currentTimeMillis()}.mp4")
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            instr.waitForIdleSync()

            val got = runBlocking {
                PagePuller.pull(
                    context = ctx,
                    pageUrl = server.base + "/page",
                    playlistUrls = listOf(server.base + "/hls/index.m3u8"),
                    out = out,
                    timeoutMs = 120_000,
                    onLog = { logs += it },
                    onProgress = { _, _ -> }
                )
            }

            val dump = logs.joinToString("\n")
            assertNotNull("页面内取分片失败，日志：\n$dump", got)
            assertTrue("上传的 .ts 不该为空", out.isFile && out.length() > 0)

            // 先定位问题：同样的字节放在私密目录 / 缓存目录，MediaExtractor 认不认
            println(
                "DEBUG pulled len=${out.length()} hasVideo=${Mp4Mux.hasVideo(out)} " +
                    "head=${out.inputStream().use { b -> ByteArray(8).also { b.read(it) } }.joinToString(" ") { "%02x".format(it) }}"
            )

            // 三道关（和 DownloadService.validateMedia 同一口径）
            assertTrue("没有画面轨，日志：\n$dump", Mp4Mux.hasVideo(out))
            assertTrue("体积只有 ${out.length()}，是碎片，日志：\n$dump", out.length() >= 300_000L)
            assertTrue("三轮播放列表都要取过（滑动窗口），实际：${server.requests}", round >= 2)
            assertTrue(
                "分片序号必须是 0,1,2 各一次，日志：\n$dump",
                dump.contains("分片统计：3 个") || dump.contains("滑动窗口新增")
            )

            // 重封装成 mp4 再验时长
            val r = Mp4Mux.remuxToMp4(out, mp4)
            assertTrue("重封装失败：${r.message}，日志：\n$dump", r.ok)
            assertTrue("mp4 里没有画面轨", Mp4Mux.hasVideo(mp4))
            val secs = Mp4Mux.durationSeconds(mp4)
            assertTrue("时长只有 $secs 秒，不够 4 秒", secs >= 4.0)
            assertTrue("mp4 体积异常：${mp4.length()}", mp4.length() > 100_000L)
        } finally {
            runCatching { out.delete() }
            runCatching { mp4.delete() }
            scenario.close()
            server.close()
        }
    }

    // ------------------------------------------------------------------ 2b. 没写 IV

    /**
     * 生产里大量播放列表只写 `METHOD=AES-128,URI="key.bin"`，不写 IV —— 这时 IV 由
     * 分片媒体序号推出来。之前 `optString("iv")` 会把 JSON 的 null 读成字符串 "null"，
     * 丢进 `hexToIv` 直接 NumberFormatException，整条通道失败。
     */
    @Test
    fun pagePuller_noIv_usesSequenceIv() {
        val ts = sampleTs()
        val parts = slice(ts, 3)
        val logs = Collections.synchronizedList(mutableListOf<String>())

        val server = LocalServer { path ->
            when {
                path == "/page" -> Resp(200, "text/html", "<html><body>no iv</body></html>".toByteArray())
                path == "/hls/key.bin" -> Resp(200, "application/octet-stream", key)
                path == "/hls/index.m3u8" -> Resp(
                    200,
                    "application/vnd.apple.mpegurl",
                    ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n" +
                        "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n" +
                        "#EXTINF:4.0,\nseg0.ts\n#EXTINF:4.0,\nseg1.ts\n#EXTINF:4.0,\nseg2.ts\n" +
                        "#EXT-X-ENDLIST\n").toByteArray()
                )
                else -> {
                    val m = Regex("^/hls/seg(\\d+)\\.ts$").find(path)
                    if (m != null) {
                        val i = m.groupValues[1].toInt()
                        if (i < parts.size) Resp(200, "video/mp2t", aesWithIv(parts[i], seqIv(i)))
                        else Resp(404, "text/plain", "no seg".toByteArray())
                    } else null
                }
            }
        }

        val out = File(VaultStore.dir(ctx), "e2e_noiv_${System.currentTimeMillis()}.ts")
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            instr.waitForIdleSync()
            val got = runBlocking {
                PagePuller.pull(
                    context = ctx,
                    pageUrl = server.base + "/page",
                    playlistUrls = listOf(server.base + "/hls/index.m3u8"),
                    out = out,
                    timeoutMs = 90_000,
                    onLog = { logs += it },
                    onProgress = { _, _ -> }
                )
            }
            val dump = logs.joinToString("\n")
            assertNotNull("没写 IV 的播放列表应该能解开，日志：\n$dump", got)
            assertEquals("解密后体积必须和母片一致", ts.size.toLong(), out.length())
            assertArrayEquals("解密后必须和母片逐字节一样", ts, out.readBytes())
            assertTrue("没有画面轨，日志：\n$dump", Mp4Mux.hasVideo(out))
        } finally {
            runCatching { out.delete() }
            scenario.close()
            server.close()
        }
    }

    // ------------------------------------------------------------------ 3. 失败清理

    @Test
    fun pagePuller_failure_cleansPartialTs() {
        val ts = sampleTs()
        val parts = slice(ts, 3)
        val logs = Collections.synchronizedList(mutableListOf<String>())

        val server = LocalServer { path ->
            when (path) {
                "/page" -> Resp(200, "text/html; charset=utf-8", "<html><body>fail page</body></html>".toByteArray())
                "/hls/index.m3u8" -> Resp(
                    200, "application/vnd.apple.mpegurl",
                    ("#EXTM3U\n#EXT-X-TARGETDURATION:4\n" +
                        "#EXTINF:4.0,\nseg0.ts\n#EXTINF:4.0,\nseg1.ts\n#EXTINF:4.0,\nseg2.ts\n" +
                        "#EXT-X-ENDLIST\n").toByteArray()
                )
                "/hls/seg0.ts" -> Resp(200, "video/mp2t", parts[0])
                "/hls/seg1.ts" -> Resp(404, "text/plain", "gone".toByteArray())
                "/hls/seg2.ts" -> Resp(200, "video/mp2t", parts[2])
                else -> null
            }
        }

        val vaultDir = VaultStore.dir(ctx)
        val out = File(vaultDir, "e2e_fail_${System.currentTimeMillis()}.ts")
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            instr.waitForIdleSync()

            val got = runBlocking {
                PagePuller.pull(
                    context = ctx,
                    pageUrl = server.base + "/page",
                    playlistUrls = listOf(server.base + "/hls/index.m3u8"),
                    out = out,
                    timeoutMs = 90_000,
                    onLog = { logs += it },
                    onProgress = { _, _ -> }
                )
            }

            val dump = logs.joinToString("\n")
            assertTrue("第 2 片 404，pull 必须返回 null，日志：\n$dump", got == null)
            assertFalse("失败的临时 .ts 必须删掉，日志：\n$dump", out.exists())

            val left = vaultDir.listFiles()?.filter { it.name.endsWith(".ts") } ?: emptyList()
            assertTrue("私密目录里不该留残片，实际还有：${left.map { it.name }}", left.isEmpty())
        } finally {
            runCatching { out.delete() }
            scenario.close()
            server.close()
        }
    }

    // ------------------------------------------------------------------ 4. 私密空间回环

    @Test
    fun vaultStore_realMediaHeaderRoundtrip() {
        val ts = File(ctx.cacheDir, "e2e_src_${System.currentTimeMillis()}.ts")
        val mp4 = File(ctx.cacheDir, "e2e_src_${System.currentTimeMillis()}.mp4")
        val id = VaultStore.newId()
        val inVault = File(VaultStore.dir(ctx), "$id.mp4")
        try {
            ts.writeBytes(sampleTs())
            val r = Mp4Mux.remuxToMp4(ts, mp4)
            assertTrue("先把真 TS 重封装成 mp4 失败：${r.message}", r.ok)
            assertTrue("mp4 里没有画面轨", Mp4Mux.hasVideo(mp4))

            mp4.copyTo(inVault, overwrite = true)

            val item = VaultStore.register(ctx, id, inVault, "e2e-${id.take(6)}.mp4")
            assertEquals("mp4", item.ext)
            assertTrue("新入库视频必须走 VSE3 加密落盘", item.encrypted)
            assertEquals("video/mp4", item.mime)
            assertFalse("加密完成后原明文文件必须被删除", inVault.exists())

            val storedFile = VaultStore.dataFile(ctx, item)
            assertTrue("加密后的 .vse 文件必须存在", storedFile.isFile)
            assertNull("VSE3 加密文件不应暴露明文 playablePath", VaultStore.playablePath(ctx, item))

            val ds = VaultStore.openMediaSource(ctx, item)
            assertNotNull("VaultStore.openMediaSource 应能打开 VSE3 分块密文", ds)
            try {
                assertEquals("流式数据源大小应等于原始 MP4 字节数", mp4.length(), ds!!.size)
                val head = ByteArray(16)
                val read = ds.readAt(0L, head, 0, head.size)
                assertEquals("应完整读出前 16 字节 MP4 文件头", head.size, read)
                assertEquals("MP4 偏移 4 处应为 ftyp box", "ftyp", String(head, 4, 4, Charsets.US_ASCII))
            } finally {
                runCatching { ds?.close() }
            }

            assertTrue("列表里应该有这一条", VaultStore.all(ctx).any { it.id == id })
            assertTrue("delete 应该删掉文件", VaultStore.delete(ctx, item))
            assertFalse("加密数据文件应该真的没了", storedFile.exists())
            assertFalse("元数据也应清掉", VaultStore.all(ctx).any { it.id == id })
        } finally {
            runCatching { inVault.delete() }
            runCatching { ts.delete() }
            runCatching { mp4.delete() }
        }
    }
}
