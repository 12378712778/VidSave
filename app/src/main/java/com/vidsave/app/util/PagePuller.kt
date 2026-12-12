package com.vidsave.app.util

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume

/**
 * 页面内取分片：外部下载器（yt-dlp / HttpURLConnection）拿不到分片时，
 * 让页面自己用它的身份把每个分片 fetch 回来，再通过 JS 桥交给本机落盘。
 *
 * 为什么这条路可能通：video.example.com 的 CDN 对外部请求回 401，但响应头写着
 * `access-control-allow-origin: https://video.example.com` —— 它认的是「来自页面的请求」。
 * 页面里 fetch 会带上浏览器自己附加的 Cookie / Origin / Sec-Fetch-*，一个都不漏。
 *
 * 分片采用有界并发拉取 + 严格按序号顺序落盘，兼顾速度、内存占用与序号连续性校验。
 *
 * 2.4.4 起补三件事：
 *  1. 播放列表诊断打全（地址 / 前 300 字符 / ENDLIST / 分片数与总时长 / 变体 / 分片字节），
 *     下次「只有 134 KB」这种问题能直接从日志定性；
 *  2. 没有 `#EXT-X-ENDLIST` 的滑动窗口播放列表，按 4 秒一轮继续追新分片，
 *     取到 ENDLIST / 连续 6 轮无新增 / 累计 25 分钟才结束；
 *  3. 失败（含超时 / 卡住 / 页面没加载完）时删掉写到一半的临时 .ts，不留残片。
 */
object PagePuller {

    private const val TAG = "VidSave"
    private const val BRIDGE = "VS"
    const val DEFAULT_MAX_BYTES = 20L * 1024 * 1024 * 1024
    private const val MAX_BYTES = DEFAULT_MAX_BYTES
    private const val DISK_RESERVE_BYTES = 200L * 1024 * 1024
    private const val MIN_DYNAMIC_MAX_BYTES = 64L * 1024 * 1024
    private const val IDLE_TIMEOUT_MS = 90_000L
    private const val PAGE_TIMEOUT_MS = 30_000L
    private const val PROGRESS_EVERY_MS = 500L

    /** 小于这个就算「可疑的小播放列表」，日志里要明确说出来 */
    private const val SMALL_SEGMENTS = 8
    private const val SHORT_SECONDS = 10.0

    private val SECOND_LEVEL_TLDS = setOf(
        "co.uk", "org.uk", "ac.uk", "com.cn", "net.cn", "org.cn",
        "com.tw", "com.hk", "co.jp", "com.au"
    )

    private val secureRandom = SecureRandom()

    private fun fmtSec(v: Double): String = String.format(Locale.US, "%.1f", v)

    private fun generateNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02x", b))
        }
        return sb.toString()
    }

    /**
     * 校验当前 WebView 页面 URL 与目标页面是否属于同一主域/目标站点，
     * 防止重定向到第三方广告域后注入 pullJs 泄漏 nonce。
     */
    internal fun isSameTargetSite(currentUrl: String?, targetUrl: String): Boolean {
        if (currentUrl.isNullOrBlank()) return false
        val curUri = runCatching { URI(currentUrl) }.getOrNull() ?: return false
        val tgtUri = runCatching { URI(targetUrl) }.getOrNull() ?: return false
        val curScheme = curUri.scheme?.lowercase(Locale.ROOT) ?: return false
        val tgtScheme = tgtUri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (curScheme != "https" && curScheme != "http") return false
        if (tgtScheme == "https" && curScheme != "https") return false
        val curHost = curUri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        val tgtHost = tgtUri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (curHost == tgtHost) return true
        val curBase = registrableHost(curHost)
        val tgtBase = registrableHost(tgtHost)
        return curBase.isNotEmpty() && curBase == tgtBase
    }

    private fun registrableHost(host: String): String {
        val parts = host.split('.').filter { it.isNotEmpty() }
        if (parts.size < 2) return host
        val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        return if (parts.size >= 3 && lastTwo in SECOND_LEVEL_TLDS) {
            "${parts[parts.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    private fun computeMaxBytes(out: File): Long {
        val dir = out.parentFile ?: out
        val usable = runCatching {
            if (!dir.exists()) dir.mkdirs()
            dir.usableSpace
        }.getOrDefault(0L)
        if (usable <= 0L) return MAX_BYTES
        return minOf(MAX_BYTES, (usable - DISK_RESERVE_BYTES).coerceAtLeast(MIN_DYNAMIC_MAX_BYTES))
    }

    /**
     * 页面 JS 通过它把分片交给本机。方法跑在 WebView 的 JS 线程上，不是主线程，
     * 所以直接写文件没问题。
     */
    class Bridge(
        private val out: File,
        private val onLog: (String) -> Unit,
        private val onProgress: (Float, String) -> Unit,
        private val onStateChanged: (() -> Unit)? = null,
        private val expectedNonce: String? = null,
        private val maxBytes: Long = DEFAULT_MAX_BYTES
    ) {
        @Volatile
        var finished = false
            private set

        @Volatile
        var error: String? = null
            private set

        /** 播放列表声明的分片总数（滑动窗口会在追新分片时变大） */
        @Volatile
        var count = 0
            private set

        @Volatile
        var written = 0L
            private set

        @Volatile
        var lastAt = SystemClock.elapsedRealtime()
            private set

        /** 真正落盘的分片数（初始化段不算） */
        @Volatile
        var segs = 0
            private set

        @Volatile
        var minSegBytes = Int.MAX_VALUE
            private set

        @Volatile
        var maxSegBytes = 0
            private set

        private val ioLock = Any()
        private var started = false
        private var hasInitSegment = false
        private var isSlidingWindow = false
        private var fos: FileOutputStream? = null
        private var key: ByteArray? = null
        private var keySpec: SecretKeySpec? = null
        private var cipher: Cipher? = null
        private var keyIv: ByteArray? = null
        private val seqIvBuf = ByteArray(16)
        private var keyMethod = "NONE"
        private var nextSeq: Int? = null
        private var lastProgressAt = 0L

        private fun isNonceValid(nonce: String?): Boolean {
            val expected = expectedNonce ?: return true
            if (nonce.isNullOrEmpty() || nonce.length != expected.length) return false
            return MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                nonce.toByteArray(Charsets.UTF_8)
            )
        }

        @JavascriptInterface
        fun start(infoJson: String, nonce: String) {
            if (!isNonceValid(nonce)) return
            startInternal(infoJson)
        }

        private fun startInternal(infoJson: String) {
            synchronized(ioLock) {
                if (started || finished) return
                try {
                    val o = JSONObject(infoJson)
                    count = o.optInt("count", 0)
                    val k = o.optJSONObject("key")
                    if (k != null) {
                        keyMethod = k.optString("method", "NONE").uppercase()
                        val decodedKey = Base64.decode(k.optString("b64", ""), Base64.DEFAULT)
                        key = decodedKey
                        if (decodedKey.size == 16 && keyMethod.startsWith("AES-128")) {
                            keySpec = SecretKeySpec(decodedKey, "AES")
                        }
                        // 同样的问题：没写 IV 时是 JSON null，optString 会给字符串 "null"，
                        // 丢进 hexToIv 直接 NumberFormatException。没 IV 就走「按分片序号推 IV」。
                        val ivRaw = k.opt("iv")
                        val iv = if (ivRaw is String) ivRaw.trim() else ""
                        keyIv = if (iv.isBlank()) null else hexToIv(iv)
                    }
                    // 坑：JS 里没有 EXT-X-MAP 时传的是 `"init": null`，
                    // optString 会把它变成字符串 "null"，Base64 一解正好 3 个字节
                    // (9e e9 65)，直接糊在 .ts 开头，整条流就错位了。
                    // 只认真正的字符串。
                    val initRaw = o.opt("init")
                    val initB64 = if (initRaw is String) initRaw else ""
                    val diag = o.optJSONObject("diag")
                    isSlidingWindow = diag != null && !diag.optBoolean("endlist", true)
                    val totalSeconds = diag?.optDouble("duration", 0.0) ?: 0.0

                    out.parentFile?.mkdirs()
                    if (out.exists()) out.delete()
                    fos = FileOutputStream(out, true)
                    started = true
                    lastAt = SystemClock.elapsedRealtime()

                    onLog(
                        "播放列表共 $count 个分片" +
                            if (keyMethod == "NONE") "，未加密" else "，加密方式 $keyMethod"
                    )
                    logPlaylist(diag)
                    if (count < SMALL_SEGMENTS || totalSeconds < SHORT_SECONDS) {
                        onLog(
                            "这个播放列表只有 $count 个分片 / ${fmtSec(totalSeconds)} 秒，" +
                                "可能是预览或滑动窗口，不一定是完整视频"
                        )
                    }

                    if (initB64.isNotBlank()) {
                        hasInitSegment = true
                        write(Base64.decode(initB64, Base64.DEFAULT))
                    }
                } catch (t: Throwable) {
                    failInternal("初始化失败：${t.javaClass.simpleName}: ${t.message ?: ""}")
                }
            }
        }

        /** 页面里想说什么就直接说（滑动窗口轮次、选中的变体等） */
        @JavascriptInterface
        fun log(msg: String, nonce: String) {
            if (!isNonceValid(nonce)) return
            onLog(msg)
        }

        /** 滑动窗口里分片总数会变，进度分母跟着更新 */
        @JavascriptInterface
        fun total(n: Int, nonce: String) {
            if (!isNonceValid(nonce)) return
            if (n > count) count = n
        }

        @JavascriptInterface
        fun seg(index: Int, b64: String, seq: Int, status: Int, nonce: String) {
            if (!isNonceValid(nonce)) return
            segInternal(index, b64, seq, status)
        }

        private fun segInternal(index: Int, b64: String, seq: Int, status: Int) {
            synchronized(ioLock) {
                if (finished) return
                try {
                    val expect = nextSeq
                    if (expect != null && seq != expect) {
                        if (isSlidingWindow && seq > expect) {
                            onLog("滑动窗口分片跳号：期望 $expect 实际 $seq，跳号续录")
                        } else {
                            failInternal("分片序号不连续：期望 $expect 实际 $seq")
                            return
                        }
                    }
                    val raw = Base64.decode(b64, Base64.DEFAULT)
                    val decoded = if (key == null || keyMethod == "NONE") raw else decrypt(raw, seq)
                    val plain = if (hasInitSegment) decoded else HlsDownloader.stripFakeHeaderIfTs(decoded)
                    write(plain)
                    nextSeq = seq + 1
                    lastAt = SystemClock.elapsedRealtime()

                    segs++
                    if (raw.size < minSegBytes) minSegBytes = raw.size
                    if (raw.size > maxSegBytes) maxSegBytes = raw.size
                    // 只打头 3 个：既够定性，又不至于把日志刷爆
                    if (segs <= 3) onLog("分片 #$index 状态码 $status｜${raw.size} 字节")

                    val now = System.currentTimeMillis()
                    if (now - lastProgressAt > PROGRESS_EVERY_MS) {
                        lastProgressAt = now
                        val pct = if (count > 0) (index + 1) * 100f / count else -1f
                        onProgress(pct, "分片 ${index + 1}/$count")
                    }
                } catch (t: Throwable) {
                    failInternal("分片 $index 处理失败：${t.javaClass.simpleName}: ${t.message ?: ""}")
                }
            }
        }

        @JavascriptInterface
        fun done(n: Int, nonce: String) {
            if (!isNonceValid(nonce)) return
            doneInternal(n)
        }

        private fun doneInternal(n: Int) {
            val notify = synchronized(ioLock) {
                if (finished) return
                closeQuietly()
                finished = true
                true
            }
            if (notify) onStateChanged?.invoke()
        }

        @JavascriptInterface
        fun fail(msg: String, nonce: String) {
            if (!isNonceValid(nonce)) return
            failInternal(msg)
        }

        private fun failInternal(msg: String) {
            val notify = synchronized(ioLock) {
                if (finished) return
                error = msg
                closeQuietly()
                dropPartialLocked()
                finished = true
                true
            }
            if (notify) onStateChanged?.invoke()
        }

        /**
         * 删掉写到一半的临时 .ts。失败 / 超时 / 卡住都要过这里，
         * 否则私密目录里会留下一堆残片。
         */
        fun dropPartial() {
            synchronized(ioLock) {
                dropPartialLocked()
            }
        }

        private fun dropPartialLocked() {
            closeQuietly()
            val len = out.length()
            if (out.exists()) {
                runCatching { out.delete() }
                onLog("已删除未完成的临时文件（${len / 1024} KB）")
            }
        }

        private fun logPlaylist(d: JSONObject?) {
            if (d == null) {
                onLog("播放列表元信息：页面没有回传（可能不是我们注入的那份脚本）")
                return
            }
            onLog("播放列表地址：${d.optString("url", "").take(130)}")
            val head = d.optString("head", "")
            if (head.isNotBlank()) onLog("播放列表前 300 字符：$head")
            val endlist = d.optBoolean("endlist", false)
            onLog(
                "ENDLIST=${if (endlist) "有" else "无"}" +
                    "｜PLAYLIST-TYPE=${d.optString("type", "").ifBlank { "未标" }}" +
                    "｜MEDIA-SEQUENCE=${d.optString("mediaSeq", "")}" +
                    "｜TARGETDURATION=${d.optString("target", "")}"
            )
            onLog(
                "分片统计：${d.optInt("count", 0)} 个｜EXTINF 合计 " +
                    "${fmtSec(d.optDouble("duration", 0.0))} 秒"
            )
            val variant = d.optString("variant", "")
            if (variant.isNotBlank()) {
                onLog(
                    "主列表：选中最优 variant ${variant.take(130)}" +
                        "｜BANDWIDTH=${d.optLong("bw", 0)}"
                )
            }
        }

        private fun write(b: ByteArray) {
            val f = fos ?: throw IllegalStateException("文件还没打开")
            f.write(b)
            written += b.size
            if (written > maxBytes) throw IllegalStateException("超过体积上限")
        }

        private fun decrypt(raw: ByteArray, seq: Int): ByteArray {
            if (!keyMethod.startsWith("AES-128")) {
                throw IllegalStateException("不支持的加密方式 $keyMethod")
            }
            val k = key ?: throw IllegalStateException("没有密钥")
            if (k.size != 16) throw IllegalStateException("密钥长度 ${k.size} 不是 16 字节")
            val spec = keySpec ?: SecretKeySpec(k, "AES").also { keySpec = it }
            val c = cipher ?: Cipher.getInstance("AES/CBC/PKCS5Padding").also { cipher = it }
            c.init(Cipher.DECRYPT_MODE, spec, IvParameterSpec(keyIv ?: seqToIv(seq)))
            return c.doFinal(raw)
        }

        private fun closeQuietly() {
            runCatching { fos?.flush() }
            runCatching { fos?.close() }
            fos = null
        }

        private fun hexToIv(s: String): ByteArray {
            val h = s.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
            return ByteArray(16) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }

        /** 没写 IV 时，HLS 用分片的媒体序号当 IV（16 字节大端） */
        private fun seqToIv(seq: Int): ByteArray {
            val iv = seqIvBuf
            iv[12] = (seq ushr 24).toByte()
            iv[13] = (seq ushr 16).toByte()
            iv[14] = (seq ushr 8).toByte()
            iv[15] = seq.toByte()
            return iv
        }
    }

    /**
     * 在 [pageUrl] 这个页面里把 [playlistUrls] 指向的 HLS 播放列表整个取下来，
     * 按顺序写进 [out]（.ts）。
     *
     * @return 写成功的文件；失败返回 null，原因已经通过 [onLog] 说清楚了
     */
    suspend fun pull(
        context: android.content.Context,
        pageUrl: String,
        playlistUrls: List<String>,
        out: File,
        timeoutMs: Long = 25 * 60_000L,
        onLog: (String) -> Unit,
        onProgress: (Float, String) -> Unit
    ): File? {
        val dynamicMaxBytes = withContext(Dispatchers.IO) { computeMaxBytes(out) }
        val nonce = generateNonce()
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                var wakeTick: (() -> Unit)? = null
                val bridge = Bridge(
                    out = out,
                    onLog = onLog,
                    onProgress = onProgress,
                    onStateChanged = { wakeTick?.invoke() },
                    expectedNonce = nonce,
                    maxBytes = dynamicMaxBytes
                )
                val startedAt = SystemClock.elapsedRealtime()
                val script = pullJs(playlistUrls, nonce)

                var finished = false
                var webView: WebView? = null
                var pageLoaded = false
                var pageStartedAt = 0L
                var loadedAt = 0L
                var injectedAt = 0L
                var pageError: String? = null

                fun finish(result: File?) {
                    if (finished) return
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    webView?.let { WindowSniffer.unmount(it) }
                    runCatching {
                        webView?.stopLoading()
                        webView?.removeJavascriptInterface(BRIDGE)
                        webView?.loadUrl("about:blank")
                        webView?.destroy()
                    }
                    webView = null
                    // 没产出完整文件就把临时 .ts 删掉，切到 IO 避免主线程争抢 ioLock 触发 ANR
                    if (result == null) {
                        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                            runCatching { bridge.dropPartial() }
                        }
                    }
                    if (cont.isActive) cont.resume(result)
                }

                fun tryInjectScript(now: Long): Boolean {
                    val curUrl = runCatching { webView?.url }.getOrNull()
                    if (!isSameTargetSite(curUrl, pageUrl)) {
                        onLog("当前页面已跳转到非目标站点（${curUrl?.take(80) ?: "unknown"}），拒绝注入拉片脚本")
                        finish(null)
                        return false
                    }
                    injectedAt = now
                    runCatching { webView?.evaluateJavascript(script, null) }
                    return true
                }

                val tick = object : Runnable {
                    override fun run() {
                        if (finished) return
                        val now = SystemClock.elapsedRealtime()
                        when {
                            bridge.finished -> {
                                val err = bridge.error
                                when {
                                    err != null -> {
                                        onLog("页面内取分片失败：$err")
                                        finish(null)
                                    }
                                    out.length() <= 0L -> {
                                        onLog("页面内取分片没写出任何数据")
                                        finish(null)
                                    }
                                    else -> {
                                        val minSeg = if (bridge.segs > 0) bridge.minSegBytes else 0
                                        onLog(
                                            "页面内取分片完成（${out.length() / 1024} KB）" +
                                                "｜分片 ${bridge.segs} 个" +
                                                "｜单分片最小 $minSeg / 最大 ${bridge.maxSegBytes} 字节"
                                        )
                                        finish(out)
                                    }
                                }
                            }

                            now - startedAt > timeoutMs -> {
                                onLog("页面内取分片超时（${timeoutMs / 60_000} 分钟）")
                                finish(null)
                            }

                            bridge.written > 0L && now - bridge.lastAt > IDLE_TIMEOUT_MS -> {
                                onLog("页面内取分片卡住了（${IDLE_TIMEOUT_MS / 1000}s 没有新分片）")
                                finish(null)
                            }

                            !pageLoaded && pageStartedAt > 0L && now - pageStartedAt > 6_000L -> {
                                // 主文档已开始加载满 6 秒（被第三方广告/统计脚本拖住 onPageFinished），直接注入脚本开拉
                                onLog("页面加载满 6s，提前注入拉分片脚本")
                                pageLoaded = true
                                loadedAt = now
                                handler.post(this)
                            }

                            !pageLoaded && now - startedAt > PAGE_TIMEOUT_MS -> {
                                val why = pageError?.let { "：$it" } ?: ""
                                onLog("页面 ${PAGE_TIMEOUT_MS / 1000}s 内没加载完$why")
                                finish(null)
                            }

                            else -> {
                                // 页面加载完等 800ms 即启动（若遇 Cloudflare 401，JS 内置 tryText 会自动重试）
                                if (pageLoaded && injectedAt == 0L && now - loadedAt > 800) {
                                    if (!tryInjectScript(now)) return
                                } else if (pageLoaded && bridge.count == 0 && now - injectedAt > 8_000) {
                                    // 上一轮还没开始就哑了，再催一次（JS 里有防重入）
                                    if (!tryInjectScript(now)) return
                                }
                                handler.postDelayed(this, 500)
                            }
                        }
                    }
                }

                val host = WindowSniffer.host()
                val created = runCatching { WebViewExtractor.buildWebView(host ?: context) }
                val wv = created.getOrNull()
                if (wv == null) {
                    val e = created.exceptionOrNull()
                    Log.w(TAG, "puller webview unavailable", e)
                    onLog("WebView 起不来：${e?.javaClass?.simpleName}: ${e?.message ?: ""}")
                    finish(null)
                    return@suspendCancellableCoroutine
                }

                webView = wv
                if (host != null) WindowSniffer.mount(host, wv)
                wv.addJavascriptInterface(bridge, BRIDGE)
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val scheme = request?.url?.scheme?.lowercase()
                        return scheme != null && scheme != "http" && scheme != "https"
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val rawUrl = request?.url?.toString() ?: return null
                        val u = rawUrl.lowercase()
                        // 严禁拦截伪装成 .png/.jpg/.gif 等图片后缀的 HLS 播放列表与媒体分片
                        val looksLikeMedia = u.contains("/hls/") || u.contains("m3u8") ||
                            u.contains("/api/hls/") || u.contains("/stream/") ||
                            u.contains("auth=") || u.contains("exp=") ||
                            u.contains("token=") || u.contains("sign=") ||
                            playlistUrls.any { it.equals(rawUrl, ignoreCase = true) }
                        if (looksLikeMedia) return null
                        val path = u.substringBefore('?')
                        val staticExt = path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                            path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".svg") ||
                            path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ttf") ||
                            path.endsWith(".css") || path.endsWith(".ico")
                        val adHost = u.contains("playhubconnect") || u.contains("bkcdn.net") ||
                            u.contains("adnet-a") || u.contains("adnet-b") ||
                            u.contains("doubleclick") || u.contains("googlesyndication")
                        if (staticExt || adHost) {
                            return WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
                        }
                        return null
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        if (pageStartedAt == 0L) pageStartedAt = SystemClock.elapsedRealtime()
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (!pageLoaded) {
                            pageLoaded = true
                            loadedAt = SystemClock.elapsedRealtime()
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true) {
                            pageError = "${error?.errorCode} ${error?.description ?: ""}"
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        super.onReceivedHttpError(view, request, errorResponse)
                        if (request?.isForMainFrame == true) {
                            pageError = "HTTP ${errorResponse?.statusCode}"
                        }
                    }
                }

                cont.invokeOnCancellation { handler.post { finish(null) } }

                val loaded = runCatching { wv.loadUrl(pageUrl) }
                if (loaded.isFailure) {
                    val err = loaded.exceptionOrNull()
                    onLog("页面打不开：${err?.javaClass?.simpleName}: ${err?.message ?: ""}")
                    finish(null)
                    return@suspendCancellableCoroutine
                }

                wakeTick = { handler.post { tick.run() } }
                handler.postDelayed(tick, 250)
            }
        }
    }

    private fun jsQuote(s: String): String =
        "\"" + s
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029") + "\""

    /**
     * 全部逻辑放在页面里：取播放列表 → 解析 → 取密钥/初始化段 → 并发 fetch 分片 → 严格按序交给本机。
     * 写成 Promise 链而不是 async/await，老一点的 WebView 也能跑。
     *
     * 播放列表没有 `#EXT-X-ENDLIST` 时按滑动窗口处理：每 4 秒重新取一次，
     * 只补新出现的分片（按序号去重），直到出现 ENDLIST、连续 6 轮没有新增、
     * 或累计时长到 25 分钟。
     */
    private fun pullJs(urls: List<String>, nonce: String): String {
        val arr = urls.joinToString(",") { jsQuote(it) }
        return """
(function(){
  if (window.__vsPull) return 'busy';
  window.__vsPull = 1;
  var VS = window.VS;
  var NONCE = "$nonce";
  var LIST = [$arr];
  var SEG_CONC = 10;
  var began = false;
  var segIndex = 0;   // 跨轮次的全局分片下标，给进度和「前 3 个」日志用
  var fetched = 0;    // 已经交给本机的分片数

  function log(m){ try { VS.log(String(m), NONCE); } catch (e) {} }
  function b64(u8){
    var CH = 0x8000, parts = [];
    for (var i = 0; i < u8.length; i += CH) {
      parts.push(String.fromCharCode.apply(null, u8.subarray(i, Math.min(i + CH, u8.length))));
    }
    return btoa(parts.join(''));
  }
  function abs(u, base){ try { return new URL(u, base).href; } catch(e) { return u; } }
  // 有些 CDN 的 m3u8 开头带 UTF-8 BOM（\uFEFF）或前导空白。
  // 直接 indexOf('#EXTM3U') === 0 会把这种正常播放列表误判成「不是播放列表」。
  function cleanM3u(s){
    s = String(s == null ? '' : s);
    var i = 0;
    while (i < s.length) {
      var c = s.charCodeAt(i);
      if (c === 0xFEFF || c === 0x20 || c === 0x09 || c === 0x0A || c === 0x0D) { i++; continue; }
      break;
    }
    return s.substring(i);
  }
  function wait(ms){ return new Promise(function(res){ setTimeout(res, ms); }); }
  function fetchFlex(u){
    return fetch(u, {credentials:'include'}).catch(function(){
      // CDN 返回 Access-Control-Allow-Origin: * 时，credentials:'include' 会直接抛 Failed to fetch
      return fetch(u, {credentials:'omit'});
    });
  }
  function getText(u){
    return fetchFlex(u).then(function(r){
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.text().then(function(t){ return {text: t, st: r.status, finalUrl: r.url || u}; });
    });
  }
  function getBytes(u){
    return fetchFlex(u).then(function(r){
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.arrayBuffer().then(function(ab){ return {ab: ab, st: r.status}; });
    });
  }
  function tryBytes(u, tries){
    return getBytes(u).catch(function(e){
      if (tries <= 1) {
        var msg = (e && e.message) ? e.message : String(e);
        throw new Error(msg + ' (' + String(u).slice(-48) + ')');
      }
      return wait(400).then(function(){ return tryBytes(u, tries - 1); });
    });
  }
  // 刚加载完时 Cloudflare 验证可能还没过，401 是暂时的
  function tryText(u, tries){
    return getText(u).catch(function(e){
      if (tries <= 1) throw e;
      return wait(2000).then(function(){ return tryText(u, tries - 1); });
    });
  }

  function parse(body, base){
    var lines = body.split('\n');
    var segs = [], variants = [], key = null, init = null;
    var mediaSeq = 0, endlist = false, type = '', target = 0, duration = 0, lastInf = 0;
    for (var i = 0; i < lines.length; i++) {
      var l = lines[i].trim();
      if (!l) continue;
      var colon = l.indexOf(':');
      var val = colon >= 0 ? l.substring(colon + 1) : '';
      if (l === '#EXT-X-ENDLIST') {
        endlist = true;
      } else if (l.indexOf('#EXT-X-MEDIA-SEQUENCE') === 0) {
        mediaSeq = parseInt(val, 10) || 0;
      } else if (l.indexOf('#EXT-X-PLAYLIST-TYPE') === 0) {
        type = val.trim();
      } else if (l.indexOf('#EXT-X-TARGETDURATION') === 0) {
        target = parseInt(val, 10) || 0;
      } else if (l.indexOf('#EXT-X-STREAM-INF') === 0) {
        var m = /BANDWIDTH=(\d+)/.exec(l);
        var next = (lines[i + 1] || '').trim();
        if (next && next.charAt(0) !== '#') {
          variants.push({uri: abs(next, base), bw: m ? parseInt(m[1], 10) : 0});
        }
      } else if (l.indexOf('#EXT-X-KEY') === 0) {
        var mm = /METHOD=([^,]+)/.exec(l);
        var mu = /URI="([^"]+)"/.exec(l);
        var mv = /IV=0x([0-9a-fA-F]+)/.exec(l);
        var km = mm ? mm[1].replace(/\s+/g, '').toUpperCase() : 'NONE';
        var ku = mu ? mu[1] : null;
        var kv = mv ? mv[1] : null;
        if (km === 'NONE' && !ku) {
          // 纯 METHOD=NONE：还没设过真密钥就当没看见，已经设过也不覆盖
        } else if (key === null) {
          key = {method: km, uri: ku, iv: kv};
        } else if (key.method === km && key.uri === ku && key.iv === kv) {
          // 同一把密钥在同段里重复声明：幂等跳过
        } else {
          throw new Error('播放列表里有多个不同的密钥，暂不支持');
        }
      } else if (l.indexOf('#EXT-X-MAP') === 0) {
        var mi = /URI="([^"]+)"/.exec(l);
        if (mi) init = mi[1];
      } else if (l.indexOf('#EXTINF') === 0) {
        lastInf = parseFloat(val) || 0;
      } else if (l.charAt(0) !== '#') {
        segs.push({uri: abs(l, base), seq: mediaSeq + segs.length, dur: lastInf});
        duration += lastInf;
        lastInf = 0;
      }
    }
    return {segs: segs, variants: variants, key: key, init: init, base: base,
            endlist: endlist, type: type, mediaSeq: mediaSeq, target: target, duration: duration};
  }

  // 播给本机看的那份元信息：定位「为什么只有 134 KB」全靠它
  function diagOf(p, url, body, variant){
    return {
      url: url,
      head: body.slice(0, 300).replace(/[\r\n]+/g, ' '),
      endlist: p.endlist,
      type: p.type,
      mediaSeq: String(p.mediaSeq),
      target: String(p.target),
      count: p.segs.length,
      duration: p.duration,
      variant: variant ? variant.uri : '',
      bw: variant ? variant.bw : 0
    };
  }

  // 有界并发拉分片 + 严格按序刷入本机桥（兼顾吞吐、内存上限与序号连续性）
  function takeSegs(list){
    if (!list.length) return Promise.resolve();
    return new Promise(function(resolve, reject){
      var total = list.length;
      var nextLaunch = 0;
      var nextFlush = 0;
      var inFlight = 0;
      var failed = false;
      var ready = {};

      function flush(){
        while (!failed && Object.prototype.hasOwnProperty.call(ready, nextFlush)) {
          var g = ready[nextFlush];
          delete ready[nextFlush];
          var s = list[nextFlush];
          nextFlush++;
          var idx = segIndex++;
          fetched++;
          try {
            VS.seg(idx, b64(new Uint8Array(g.ab)), s.seq, g.st, NONCE);
          } catch (e) {
            failed = true;
            reject(e);
            return;
          }
        }
        if (!failed && nextFlush >= total && inFlight === 0) {
          resolve();
        }
      }

      function pump(){
        while (!failed && inFlight < SEG_CONC && nextLaunch < total && (nextLaunch - nextFlush) < SEG_CONC * 2) {
          (function(slot){
            var s = list[slot];
            inFlight++;
            tryBytes(s.uri, 2).then(function(g){
              inFlight--;
              if (failed) return;
              ready[slot] = g;
              flush();
              pump();
            }, function(e){
              inFlight--;
              if (!failed) {
                failed = true;
                reject(e);
              }
            });
          })(nextLaunch++);
        }
      }

      pump();
    });
  }

  // 滑动窗口：没有 ENDLIST 就每 4 秒重取一次，只补 seq 比 lastSeq 大的新分片
  function follow(url, lastSeq, durSoFar){
    var dry = 0;
    function stop(msg){ log(msg); VS.done(0, NONCE); return null; }
    function round(){
      if (dry >= 6) return stop('连续 6 轮没有新分片，按滑动窗口结束');
      if (durSoFar >= 1500) return stop('累计时长到 25 分钟上限，按滑动窗口结束');
      return wait(4000).then(function(){
        return tryText(url, 2).then(function(g){
          var body = cleanM3u(g.text);
          if (body.indexOf('#EXTM3U') !== 0) throw new Error('重新取到的不是播放列表');
          var q = parse(body, url);
          var fresh = [], j;
          for (j = 0; j < q.segs.length; j++) {
            if (q.segs[j].seq > lastSeq) fresh.push(q.segs[j]);
          }
          if (!fresh.length) {
            dry++;
            return round();
          }
          dry = 0;
          fresh.sort(function(x, y){ return x.seq - y.seq; });
          var addDur = 0;
          for (j = 0; j < fresh.length; j++) addDur += fresh[j].dur;
          return takeSegs(fresh).then(function(){
            lastSeq = fresh[fresh.length - 1].seq;
            durSoFar += addDur;
            VS.total(fetched, NONCE);
            log('滑动窗口新增 ' + fresh.length + ' 个分片，累计 ' + fetched +
                ' 个 / ' + Math.round(durSoFar) + ' 秒');
            if (q.endlist) {
              log('出现 #EXT-X-ENDLIST，取完了');
              VS.done(0, NONCE);
              return null;
            }
            return round();
          });
        });
      });
    }
    return round();
  }

  function proceed(p, diag){
    var info = {count: p.segs.length, key: null, init: null, diag: diag};
    var tasks = [];
    if (p.key && p.key.uri) {
      tasks.push(
        getBytes(abs(p.key.uri, p.base)).then(function(g){
          info.key = {method: p.key.method, iv: p.key.iv, b64: b64(new Uint8Array(g.ab))};
        })
      );
    }
    if (p.init) {
      tasks.push(
        getBytes(abs(p.init, p.base)).then(function(g){
          info.init = b64(new Uint8Array(g.ab));
        })
      );
    }
    return Promise.all(tasks).then(function(){
      began = true;
      VS.start(JSON.stringify(info), NONCE);
      return takeSegs(p.segs).then(function(){
        if (diag.endlist) { VS.done(p.segs.length, NONCE); return null; }
        log('这份播放列表没有 #EXT-X-ENDLIST，按滑动窗口继续追（每 4 秒一轮，最多 6 轮无新增）');
        return follow(p.base, p.segs[p.segs.length - 1].seq, p.duration);
      });
    });
  }

  function extractJsonM3u8(raw){
    try {
      var s = String(raw || '').replace(/\\\//g, '/');
      var m = /https?:\/\/[^"'\s<>\\]+?(?:\.m3u8|\/hls\/)[^"'\s<>\\]*/i.exec(s);
      return m ? m[0] : null;
    } catch (e) {
      return null;
    }
  }

  function runOne(u, depth){
    depth = depth || 0;
    return tryText(u, 3).then(function(g){
      var baseUrl = g.finalUrl || u;
      var body = cleanM3u(g.text);
      if (body.indexOf('#EXTM3U') !== 0) {
        if (depth < 2 && body.charAt(0) === '{') {
          var inner = extractJsonM3u8(body);
          if (inner && inner !== u) {
            log('接口返回 JSON，跟进真实播放地址：' + inner.slice(0, 110));
            return runOne(inner, depth + 1);
          }
        }
        throw new Error('拿到的不是播放列表（开头：' + body.slice(0, 60) + '）');
      }
      var p = parse(body, baseUrl);
      if (p.variants.length) {
        p.variants.sort(function(x, y){ return y.bw - x.bw; });
        var v = p.variants[0];
        log('主列表有 ' + p.variants.length + ' 个 variant，选 BANDWIDTH=' + v.bw + ' 的那个');
        return tryText(v.uri, 2).then(function(g2){
          var subBase = g2.finalUrl || v.uri;
          var b2 = cleanM3u(g2.text);
          if (b2.indexOf('#EXTM3U') !== 0) throw new Error('子播放列表不是 m3u8');
          var q = parse(b2, subBase);
          if (!q.segs.length) throw new Error('子播放列表里没有分片');
          return proceed(q, diagOf(q, subBase, b2, v));
        });
      }
      if (!p.segs.length) throw new Error('播放列表里没有分片');
      return proceed(p, diagOf(p, baseUrl, body, null));
    });
  }

  function runAll(idx){
    if (idx >= LIST.length) throw new Error('候选地址都拿不到播放列表');
    return runOne(LIST[idx]).catch(function(e){
      if (began || idx + 1 >= LIST.length) throw e;
      return runAll(idx + 1);
    });
  }

  try {
    runAll(0).catch(function(e){
      window.__vsPull = 0;
      VS.fail(String(e && e.message ? e.message : e), NONCE);
    });
  } catch (e) {
    window.__vsPull = 0;
    VS.fail(String(e && e.message ? e.message : e), NONCE);
  }
  return 'started';
})()
"""
    }
}
