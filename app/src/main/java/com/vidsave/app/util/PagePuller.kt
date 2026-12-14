package com.vidsave.app.util

import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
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
    private const val IDLE_TIMEOUT_MS = 150_000L
    private const val PAGE_TIMEOUT_MS = 30_000L
    private const val PROGRESS_EVERY_MS = 500L
    private const val INJECT_RETRY_INTERVAL_MS = 8_000L
    private const val MAX_INJECT_RETRIES = 2
    private const val MSG_QUEUE_CAPACITY = 32
    private const val MSG_MAX_PENDING_BYTES = 48L * 1024 * 1024
    /** JS 侧未确认消息字节上限（与 Kotlin 侧统一按 JSON 字符串 UTF-16 length * 2 口径计量，留 12MB 余量） */
    private const val JS_MAX_UNACKED_MSG_BYTES = 36L * 1024 * 1024

    /** 小于这个就算「可疑的小播放列表」，日志里要明确说出来 */
    private const val SMALL_SEGMENTS = 8
    private const val SHORT_SECONDS = 10.0

    private val SECOND_LEVEL_TLDS = setOf(
        // 常见国家/地区二级公共后缀
        "co.uk", "org.uk", "ac.uk", "gov.uk",
        "co.jp", "ne.jp", "or.jp", "go.jp",
        "co.kr", "or.kr",
        "com.cn", "net.cn", "org.cn", "gov.cn",
        "com.tw", "org.tw",
        "com.hk", "org.hk",
        "com.au", "net.au", "org.au",
        "co.nz", "com.sg", "com.my", "com.br", "com.mx", "co.in", "com.tr",
        // 常见多租户托管平台公共后缀（避免不同租户被误判同站）
        "pages.dev", "github.io", "workers.dev", "netlify.app", "vercel.app",
        "herokuapp.com", "blogspot.com", "appspot.com", "cloudfront.net",
        "azurewebsites.net", "firebaseapp.com", "web.app", "r2.dev",
        "fly.dev", "onrender.com", "repl.co"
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
    internal fun anchorInjectedAt(current: Long, now: Long): Long =
        if (current == 0L) now else current

    /**
     * 判断是否应触发脚本重注：
     * - 仅在页面已加载、尚未收到首条播放列表元信息（bridgeCount == 0）且已完成过首次注入时才重试；
     * - 使用独立的 lastInjectAttemptAt 控制 8 秒重试节流，并限制最大重试次数（默认最多重注 2 次，总计 3 次），
     *   避免 injectedAt 锚定首次时间后在 8 秒后每 500ms 狂注脚本。
     */
    internal fun shouldRetryInject(
        pageLoaded: Boolean,
        bridgeCount: Int,
        injectedAt: Long,
        lastInjectAttemptAt: Long,
        injectRetries: Int,
        now: Long,
        retryIntervalMs: Long = INJECT_RETRY_INTERVAL_MS,
        maxRetries: Int = MAX_INJECT_RETRIES
    ): Boolean {
        if (!pageLoaded || bridgeCount != 0) return false
        if (injectedAt <= 0L || lastInjectAttemptAt <= 0L) return false
        if (injectRetries >= maxRetries) return false
        return now - lastInjectAttemptAt > retryIntervalMs
    }

    /** 明确白名单镜像家族：仅允许同主域或同家族内跨 TLD 重定向，禁止任意 SLD 同名域放行 */
    private val ALLOWED_MIRROR_FAMILIES: List<Set<String>> = listOf(
        setOf("media.example.org", "media.example.net"),
        setOf("video.example.com", "video.example.net")
    )

    internal fun isAllowedMirrorRedirect(currentHost: String?, targetHost: String?): Boolean {
        val cur = currentHost?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        val req = targetHost?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (cur.isEmpty() || req.isEmpty()) return false
        if (WebViewExtractor.isSameSiteHost(cur, req)) return true
        val curBase = registrableHost(cur)
        val reqBase = registrableHost(req)
        return ALLOWED_MIRROR_FAMILIES.any { family -> curBase in family && reqBase in family }
    }

    internal fun isLocalDebugUrl(url: String?): Boolean {
        val host = runCatching { URI(url.orEmpty()).host?.lowercase(Locale.ROOT)?.trim('[', ']', '.') }
            .getOrNull() ?: return false
        return host == "localhost" || host == "127.0.0.1" || host == "::1"
    }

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

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } }
    }

    internal fun registrableHost(host: String): String {
        if (isIpLiteral(host)) return host
        val parts = host.split('.').filter { it.isNotEmpty() }
        if (parts.size < 2) return host
        val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        return if (parts.size >= 3 && lastTwo in SECOND_LEVEL_TLDS) {
            "${parts[parts.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    private fun allowedOriginRulesFor(pageUrl: String): Set<String> {
        val uri = runCatching { URI(pageUrl) }.getOrNull() ?: return emptySet()
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return emptySet()
        if (scheme != "http" && scheme != "https") return emptySet()
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return emptySet()
        val portSuffix = if (uri.port != -1) ":${uri.port}" else ""
        val rules = LinkedHashSet<String>()
        rules += "$scheme://$host$portSuffix"
        if (!isIpLiteral(host)) {
            val base = registrableHost(host)
            if (base.contains('.') && base !in SECOND_LEVEL_TLDS) {
                rules += "$scheme://$base$portSuffix"
                rules += "$scheme://*.$base$portSuffix"
            }
        }
        return rules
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

    /** 共享 `.hls_cache_*` 断点续传元数据（供 DownloadEngine 传入 PagePuller 复用已完成分片） */
    data class ResumeCacheSpec(
        val cacheDir: File,
        val variant: String,
        val count: Int,
        val firstSeg: String,
        val lastSeg: String,
        val byteRange: String = "none",
        val existingIndices: Set<Int> = emptySet(),
        val existingBytes: Long = 0L
    )

    /** 共享缓存模式拉流完成结果（通知调用方调用 HlsDownloader.finalizeCachedSegments 或处理单文件回退） */
    data class CachePullResult(
        val cacheDir: File,
        val totalSegs: Int,
        val isFmp4: Boolean,
        val hasInitMap: Boolean,
        val fallbackToSingleFile: Boolean = false
    )

    /**
     * 页面 JS 通过它把分片交给本机。方法跑在 WebView 的 JS 线程或专用消息写盘线程上，
     * 不是主线程，所以直接写文件没问题。
     */
    class Bridge(
        private val out: File,
        private val onLog: (String) -> Unit,
        private val onProgress: (Float, String) -> Unit,
        private val onStateChanged: (() -> Unit)? = null,
        private val expectedNonce: String? = null,
        private val maxBytes: Long = DEFAULT_MAX_BYTES,
        private val cacheDir: File? = null,
        existingIndices: Set<Int> = emptySet(),
        existingBytes: Long = 0L,
        private val onCacheReset: (() -> Unit)? = null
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

        /** 总有效字节数（缓存模式下含已复用字节 + 本次新写入字节） */
        @Volatile
        var written = if (cacheDir != null) existingBytes.coerceAtLeast(0L) else 0L
            private set

        /** 本次会话新写入的字节数（用于实时网速计算，避免已复用分片拉高瞬时网速） */
        @Volatile
        var sessionBytes = 0L
            private set

        /** 已完成分片总数（缓存模式下含已复用片数 + 本次新完成片数） */
        @Volatile
        var doneCount = if (cacheDir != null) existingIndices.size else 0
            private set

        @Volatile
        var isCacheMode = cacheDir != null
            private set

        @Volatile
        var cacheResetTriggered = false
            private set

        @Volatile
        var hasInitMap = false
            private set

        @Volatile
        var isFmp4 = false
            private set

        @Volatile
        var lastAt = SystemClock.elapsedRealtime()
            private set

        /** 本次会话真正落盘的分片数（初始化段不算） */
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
        private val completedIndices = HashSet<Int>(if (cacheDir != null) existingIndices else emptySet())
        private var reusedBytes = if (cacheDir != null) existingBytes.coerceAtLeast(0L) else 0L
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
        private var nextSeq: Long? = null
        private var startedAtMs = 0L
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
                    applyKeyLocked(o.optJSONObject("key"))
                    // 坑：JS 里没有 EXT-X-MAP 时传的是 `"init": null`，
                    // optString 会把它变成字符串 "null"，Base64 一解正好 3 个字节
                    // (9e e9 65)，直接糊在 .ts 开头，整条流就错位了。
                    // 只认真正的字符串。
                    val initRaw = o.opt("init")
                    val initB64 = if (initRaw is String) initRaw else ""
                    val initFlag = o.optBoolean("hasInitMap", false)
                    val diag = o.optJSONObject("diag")
                    isSlidingWindow = diag != null && !diag.optBoolean("endlist", true)
                    val totalSeconds = diag?.optDouble("duration", 0.0) ?: 0.0

                    if (isCacheMode) {
                        val dir = cacheDir ?: throw IllegalStateException("缓存目录未初始化")
                        dir.mkdirs()
                        started = true
                        val nowMono = SystemClock.elapsedRealtime()
                        startedAtMs = nowMono
                        lastAt = nowMono

                        onLog(
                            "播放列表共 $count 个分片" +
                                (if (keyMethod == "NONE") "，未加密" else "，加密方式 $keyMethod") +
                                "（共享缓存模式，已复用 ${completedIndices.size} 片）"
                        )
                        logPlaylist(diag)
                        if (count < SMALL_SEGMENTS || totalSeconds < SHORT_SECONDS) {
                            onLog(
                                "这个播放列表只有 $count 个分片 / ${fmtSec(totalSeconds)} 秒，" +
                                    "可能是预览或滑动窗口，不一定是完整视频"
                            )
                        }

                        if (initB64.isNotBlank()) {
                            val initBytes = Base64.decode(initB64, Base64.DEFAULT)
                            writeAtomicallyLocked(
                                File(dir, "init.mp4.tmp"),
                                File(dir, "init.mp4"),
                                initBytes
                            )
                            hasInitSegment = true
                            hasInitMap = true
                            isFmp4 = true
                        } else if (initFlag || File(dir, "init.mp4").let { it.isFile && it.length() > 0L }) {
                            hasInitSegment = true
                            hasInitMap = true
                            isFmp4 = true
                        }
                    } else {
                        out.parentFile?.mkdirs()
                        if (out.exists()) out.delete()
                        fos = FileOutputStream(out, true)
                        started = true
                        val nowMono = SystemClock.elapsedRealtime()
                        startedAtMs = nowMono
                        lastAt = nowMono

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
                            hasInitMap = true
                            isFmp4 = true
                            write(Base64.decode(initB64, Base64.DEFAULT))
                        }
                    }
                } catch (t: Throwable) {
                    failInternal("初始化失败：${t.javaClass.simpleName}: ${t.message ?: ""}")
                }
            }
        }

        /** JS 发现播放列表与 resumeCache 强校验不匹配时回调：清理旧缓存分片并回退单 .ts 从头拉取 */
        @JavascriptInterface
        fun cacheReset(reason: String, nonce: String) {
            if (!isNonceValid(nonce)) return
            cacheResetInternal(reason)
        }

        private fun cacheResetInternal(reason: String) {
            var shouldCallback = false
            synchronized(ioLock) {
                if (finished || !isCacheMode) return
                cacheResetTriggered = true
                isCacheMode = false
                closeQuietly()
                val dir = cacheDir
                if (dir != null && dir.isDirectory) {
                    dir.listFiles()?.forEach { f ->
                        if (f.isFile && (
                                f.name.endsWith(".seg") ||
                                    f.name.endsWith(".seg.tmp") ||
                                    f.name == "init.mp4" ||
                                    f.name == "init.mp4.tmp" ||
                                    f.name == "manifest.meta"
                                )
                        ) {
                            runCatching { f.delete() }
                        }
                    }
                }
                completedIndices.clear()
                reusedBytes = 0L
                sessionBytes = 0L
                written = 0L
                doneCount = 0
                segs = 0
                minSegBytes = Int.MAX_VALUE
                maxSegBytes = 0
                nextSeq = null
                started = false
                hasInitSegment = false
                hasInitMap = false
                isFmp4 = false
                lastProgressAt = 0L
                lastAt = SystemClock.elapsedRealtime()
                val why = reason.ifBlank { "播放列表结构变化" }
                onLog("断点缓存强校验未通过（$why），已清空旧缓存并回退单文件从头拉取")
                shouldCallback = true
            }
            if (shouldCallback) {
                runCatching { onCacheReset?.invoke() }
            }
        }

        /** 页面里想说什么就直接说（滑动窗口轮次、选中的变体等） */
        @JavascriptInterface
        fun log(msg: String, nonce: String) {
            if (!isNonceValid(nonce)) return
            onLog(msg)
        }

        private fun applyKeyLocked(k: JSONObject?) {
            if (k == null) {
                keyMethod = "NONE"
                key = null
                keySpec = null
                keyIv = null
                return
            }
            keyMethod = k.optString("method", "NONE").uppercase(Locale.ROOT)
            if (keyMethod == "NONE") {
                key = null
                keySpec = null
                keyIv = null
                return
            }
            val decodedKey = Base64.decode(k.optString("b64", ""), Base64.DEFAULT)
            key = decodedKey
            keySpec = if (decodedKey.size == 16 && keyMethod.startsWith("AES-128")) {
                SecretKeySpec(decodedKey, "AES")
            } else {
                null
            }
            // 同样的问题：没写 IV 时是 JSON null，optString 会给字符串 "null"，
            // 丢进 hexToIv 直接 NumberFormatException。没 IV 就走「按分片序号推 IV」。
            val ivRaw = k.opt("iv")
            val iv = if (ivRaw is String) ivRaw.trim() else ""
            keyIv = if (iv.isBlank()) null else hexToIv(iv)
        }

        /** 滑动窗口或多密钥播放列表出现新 #EXT-X-KEY 时更新当前解密密钥 */
        @JavascriptInterface
        fun key(keyJson: String, nonce: String) {
            if (!isNonceValid(nonce)) return
            keyInternal(keyJson)
        }

        private fun keyInternal(keyJson: String) {
            synchronized(ioLock) {
                if (finished) return
                try {
                    val k = if (keyJson.isBlank()) null else JSONObject(keyJson)
                    applyKeyLocked(k)
                    lastAt = SystemClock.elapsedRealtime()
                } catch (t: Throwable) {
                    failInternal("密钥更新失败：${t.javaClass.simpleName}: ${t.message ?: ""}")
                }
            }
        }

        /** 滑动窗口里分片总数会变，进度分母跟着更新 */
        @JavascriptInterface
        fun total(n: Int, nonce: String) {
            if (!isNonceValid(nonce)) return
            if (n > count) count = n
        }

        @JavascriptInterface
        fun seg(index: Int, b64: String, seq: Long, status: Int, nonce: String) {
            if (!isNonceValid(nonce)) return
            segInternal(index, b64, seq, status)
        }

        private fun segInternal(index: Int, b64: String, seq: Long, status: Int) {
            synchronized(ioLock) {
                if (finished) return
                try {
                    if (isCacheMode) {
                        val totalCount = count
                        if (index < 0 || (totalCount > 0 && index >= totalCount)) {
                            failInternal("分片下标越界：index=$index total=$totalCount")
                            return
                        }
                        val raw = Base64.decode(b64, Base64.DEFAULT)
                        val k = key
                        val decoded = if (k == null || keyMethod == "NONE") {
                            raw
                        } else {
                            val ivBytes = keyIv ?: seqToIv(seq)
                            val encrypted = HlsDownloader.stripOuterImageHeaderIfEncrypted(raw, k, ivBytes)
                            decrypt(encrypted, seq)
                        }
                        val plain = if (hasInitSegment) decoded else HlsDownloader.stripFakeHeaderIfTs(decoded)
                        if (!isFmp4 && looksLikeFmp4(plain)) {
                            isFmp4 = true
                        }
                        val dir = cacheDir ?: throw IllegalStateException("缓存目录未初始化")
                        if (!dir.exists()) dir.mkdirs()
                        val segName = String.format(Locale.US, "%06d.seg", index)
                        writeAtomicallyLocked(
                            File(dir, "$segName.tmp"),
                            File(dir, segName),
                            plain
                        )
                        lastAt = SystemClock.elapsedRealtime()

                        segs++
                        completedIndices.add(index)
                        doneCount = completedIndices.size
                        if (raw.size < minSegBytes) minSegBytes = raw.size
                        if (raw.size > maxSegBytes) maxSegBytes = raw.size
                        if (segs <= 3) onLog("分片 #$index 状态码 $status｜${raw.size} 字节")

                        val now = SystemClock.elapsedRealtime()
                        val total = if (count > 0) maxOf(count, doneCount) else doneCount
                        val isFinalVod = !isSlidingWindow && total > 0 && doneCount >= total
                        if (lastProgressAt == 0L || now - lastProgressAt > PROGRESS_EVERY_MS || isFinalVod) {
                            lastProgressAt = now
                            val pct = if (total > 0) (doneCount * 100f / total).coerceIn(0f, 100f) else -1f
                            val elapsedMs = if (startedAtMs > 0L) (now - startedAtMs).coerceAtLeast(1000L) else 1000L
                            val speedBytesPerSec = (sessionBytes * 1000L / elapsedMs).coerceAtLeast(0L)
                            val countLabel = if (total > 0) "$doneCount/$total" else "$doneCount"
                            val detail = "[download] 分片 $countLabel · ${FormatUtil.humanSize(written)} · ${FormatUtil.humanSize(speedBytesPerSec)}/s"
                            onProgress(pct, detail)
                        }
                        return
                    }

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
                    val k = key
                    val decoded = if (k == null || keyMethod == "NONE") {
                        raw
                    } else {
                        val ivBytes = keyIv ?: seqToIv(seq)
                        val encrypted = HlsDownloader.stripOuterImageHeaderIfEncrypted(raw, k, ivBytes)
                        decrypt(encrypted, seq)
                    }
                    val plain = if (hasInitSegment) decoded else HlsDownloader.stripFakeHeaderIfTs(decoded)
                    if (!isFmp4 && looksLikeFmp4(plain)) {
                        isFmp4 = true
                    }
                    write(plain)
                    nextSeq = seq + 1L
                    lastAt = SystemClock.elapsedRealtime()

                    segs++
                    doneCount = segs
                    if (raw.size < minSegBytes) minSegBytes = raw.size
                    if (raw.size > maxSegBytes) maxSegBytes = raw.size
                    // 只打头 3 个：既够定性，又不至于把日志刷爆
                    if (segs <= 3) onLog("分片 #$index 状态码 $status｜${raw.size} 字节")

                    val now = SystemClock.elapsedRealtime()
                    val isFinalVod = !isSlidingWindow && count > 0 && index + 1 >= count
                    if (lastProgressAt == 0L || now - lastProgressAt > PROGRESS_EVERY_MS || isFinalVod) {
                        lastProgressAt = now
                        val total = if (count > 0) maxOf(count, index + 1) else 0
                        val pct = if (total > 0) ((index + 1) * 100f / total).coerceIn(0f, 100f) else -1f
                        val elapsedMs = if (startedAtMs > 0L) (now - startedAtMs).coerceAtLeast(1000L) else 1000L
                        val speedBytesPerSec = (sessionBytes * 1000L / elapsedMs).coerceAtLeast(0L)
                        val countLabel = if (total > 0) "${index + 1}/$total" else "${index + 1}"
                        val detail = "[download] 分片 $countLabel · ${FormatUtil.humanSize(written)} · ${FormatUtil.humanSize(speedBytesPerSec)}/s"
                        onProgress(pct, detail)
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
         * 删掉写到一半的临时文件。失败 / 超时 / 卡住都要过这里，
         * 缓存模式下仅清理 `*.seg.tmp` / `init.mp4.tmp`，严禁删除已完成分片与 `cacheDir`。
         */
        fun dropPartial() {
            synchronized(ioLock) {
                dropPartialLocked()
            }
        }

        /** 原子终止写入并清理残片，避免迟到的 JS 回调在删文件后复活临时文件 */
        fun cancelAndDrop(cancelled: Boolean = false) {
            synchronized(ioLock) {
                finished = true
                dropPartialLocked(cancelled = cancelled)
            }
        }

        private fun dropPartialLocked(cancelled: Boolean = false) {
            closeQuietly()
            if (isCacheMode) {
                val dir = cacheDir
                if (dir != null && dir.isDirectory) {
                    var cleanedTmp = 0
                    dir.listFiles()?.forEach { f ->
                        if (f.isFile && (f.name.endsWith(".seg.tmp") || f.name == "init.mp4.tmp")) {
                            if (runCatching { f.delete() }.getOrDefault(false)) {
                                cleanedTmp++
                            }
                        }
                    }
                    if (cancelled) {
                        onLog("页内拉流已中断，已保留已完成断点分片（$doneCount 片），清理临时残片 $cleanedTmp 个")
                    } else if (cleanedTmp > 0) {
                        onLog("已清理未完成的临时分片 $cleanedTmp 个，已完成断点分片已保留")
                    }
                }
                return
            }
            val len = out.length()
            if (out.exists()) {
                runCatching { out.delete() }
                if (cancelled) {
                    onLog("页内拉流已中断，已清理未完成临时文件（${len / 1024} KB）；页内兜底暂不支持断点续传")
                } else {
                    onLog("已删除未完成的临时文件（${len / 1024} KB）")
                }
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

        private fun writeAtomicallyLocked(tmp: File, dst: File, data: ByteArray) {
            if (reusedBytes + sessionBytes + data.size > maxBytes) {
                throw IllegalStateException("超过体积上限")
            }
            var renamed = false
            try {
                FileOutputStream(tmp).use { outStream ->
                    outStream.write(data)
                    outStream.flush()
                }
                renamed = tmp.renameTo(dst)
                if (!renamed && dst.exists()) {
                    runCatching { dst.delete() }
                    renamed = tmp.renameTo(dst)
                }
                if (!renamed) {
                    throw java.io.IOException("原子重命名失败：${tmp.name} -> ${dst.name}")
                }
            } finally {
                if (!renamed) {
                    runCatching { tmp.delete() }
                }
            }
            sessionBytes += data.size
            written = reusedBytes + sessionBytes
        }

        private fun write(b: ByteArray) {
            val f = fos ?: throw IllegalStateException("文件还没打开")
            f.write(b)
            sessionBytes += b.size
            written += b.size
            if (written > maxBytes) throw IllegalStateException("超过体积上限")
        }

        private fun looksLikeFmp4(data: ByteArray): Boolean {
            if (data.size < 8) return false
            if (data[0] == 0x47.toByte()) return false
            val b4 = data[4].toInt().toChar()
            val b5 = data[5].toInt().toChar()
            val b6 = data[6].toInt().toChar()
            val b7 = data[7].toInt().toChar()
            val box = "$b4$b5$b6$b7"
            return box == "ftyp" || box == "styp" || box == "moof" || box == "sidx" || box == "mdat"
        }

        private fun decrypt(raw: ByteArray, seq: Long): ByteArray {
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

        /** 没写 IV 时，HLS 用分片的媒体序号当 IV（16 字节大端，Long 避免大序号溢出） */
        private fun seqToIv(seq: Long): ByteArray {
            val iv = seqIvBuf
            iv.fill(0)
            iv[8] = (seq ushr 56).toByte()
            iv[9] = (seq ushr 48).toByte()
            iv[10] = (seq ushr 40).toByte()
            iv[11] = (seq ushr 32).toByte()
            iv[12] = (seq ushr 24).toByte()
            iv[13] = (seq ushr 16).toByte()
            iv[14] = (seq ushr 8).toByte()
            iv[15] = seq.toByte()
            return iv
        }

        /** 供 WebMessageListener 隔离通道转发 JSON 消息 */
        internal fun dispatchMessage(raw: String?) {
            dispatchMessageOp(raw)
        }

        /** 转发 JSON 消息并返回操作类型，供背压通道仅对分片消息回发 ACK */
        internal fun dispatchMessageOp(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val nonce = obj.optString("nonce", "")
            val op = obj.optString("op")
            when (op) {
                "start" -> start(obj.optString("info", ""), nonce)
                "cacheReset" -> cacheReset(obj.optString("reason", ""), nonce)
                "key" -> key(obj.optString("key", ""), nonce)
                "log" -> log(obj.optString("msg", ""), nonce)
                "total" -> total(obj.optInt("n", 0), nonce)
                "seg" -> seg(
                    index = obj.optInt("index", 0),
                    b64 = obj.optString("b64", ""),
                    seq = obj.optLong("seq", 0L),
                    status = obj.optInt("status", 200),
                    nonce = nonce
                )
                "done" -> done(obj.optInt("n", 0), nonce)
                "fail" -> fail(obj.optString("msg", ""), nonce)
            }
            return op
        }
    }

    /**
     * 在 [pageUrl] 这个页面里把 [playlistUrls] 指向的 HLS 播放列表整个取下来，
     * 按顺序写进 [out]（.ts）。
     *
     * @return 写成功的文件；失败返回 null，原因已经通过 [onLog] 说清楚了
     */
    /**
     * 共享 `.hls_cache_*` 断点续传便捷入口：将缺失分片原子落盘到 [resumeCache].cacheDir，
     * 返回 [CachePullResult]（含是否回退单文件模式、fMP4/init 标识），失败返回 null。
     */
    suspend fun pullToCache(
        context: android.content.Context,
        pageUrl: String,
        playlistUrls: List<String>,
        out: File,
        resumeCache: ResumeCacheSpec,
        timeoutMs: Long = 25 * 60_000L,
        qualityPref: String? = null,
        onLog: (String) -> Unit,
        onProgress: (Float, String) -> Unit,
        onCacheFallbackReset: (() -> Unit)? = null
    ): CachePullResult? {
        var result: CachePullResult? = null
        val file = pull(
            context = context,
            pageUrl = pageUrl,
            playlistUrls = playlistUrls,
            out = out,
            timeoutMs = timeoutMs,
            onLog = onLog,
            onProgress = onProgress,
            resumeCache = resumeCache,
            qualityPref = qualityPref,
            onCacheFallbackReset = onCacheFallbackReset,
            onCacheComplete = { result = it }
        )
        return if (file != null) result else null
    }

    suspend fun pull(
        context: android.content.Context,
        pageUrl: String,
        playlistUrls: List<String>,
        out: File,
        timeoutMs: Long = 25 * 60_000L,
        onLog: (String) -> Unit,
        onProgress: (Float, String) -> Unit,
        resumeCache: ResumeCacheSpec? = null,
        qualityPref: String? = null,
        onCacheFallbackReset: (() -> Unit)? = null,
        onCacheComplete: ((CachePullResult) -> Unit)? = null
    ): File? {
        val dynamicMaxBytes = withContext(Dispatchers.IO) { computeMaxBytes(resumeCache?.cacheDir ?: out) }
        val nonce = generateNonce()
        val wakeTickRef = AtomicReference<(() -> Unit)?>(null)
        val bridge = Bridge(
            out = out,
            onLog = onLog,
            onProgress = onProgress,
            onStateChanged = { wakeTickRef.get()?.invoke() },
            expectedNonce = nonce,
            maxBytes = dynamicMaxBytes,
            cacheDir = resumeCache?.cacheDir,
            existingIndices = resumeCache?.existingIndices ?: emptySet(),
            existingBytes = resumeCache?.existingBytes ?: 0L,
            onCacheReset = onCacheFallbackReset
        )
        var resultFile: File? = null
        var cancelled = false
        try {
            resultFile = withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<File?> { cont ->
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                val startedAt = SystemClock.elapsedRealtime()
                val script = pullJs(playlistUrls, nonce, resumeCache, qualityPref)
                val effectivePageUrl = AtomicReference(pageUrl)

                var finished = false
                var webView: WebView? = null
                var usingWebMessageListener = false
                var msgExecutor: ExecutorService? = null
                var pageLoaded = false
                var pageStartedAt = 0L
                var loadedAt = 0L
                var injectedAt = 0L
                var lastInjectAttemptAt = 0L
                var injectRetries = 0
                var pageError: String? = null
                val pendingMsgBytes = AtomicLong(0L)
                val pageIsLocal = isLocalDebugUrl(pageUrl)

                fun finish(result: File?) {
                    if (finished) return
                    finished = true
                    wakeTickRef.set(null)
                    handler.removeCallbacksAndMessages(null)
                    webView?.let {
                        WindowSniffer.unmount(it)
                        WebViewExtractor.destroyWebViewSafely(
                            it,
                            jsBridgeName = BRIDGE,
                            usingWebMessageListener = usingWebMessageListener,
                            loadBlank = true
                        )
                    }
                    webView = null
                    msgExecutor?.shutdownNow()
                    msgExecutor = null
                    if (cont.isActive) cont.resume(result)
                }

                fun tryInjectScript(now: Long): Boolean {
                    val curUrl = runCatching { webView?.url }.getOrNull()
                    if (!isSameTargetSite(curUrl, effectivePageUrl.get())) {
                        onLog("当前页面已跳转到非目标站点（${curUrl?.take(80) ?: "unknown"}），拒绝注入拉片脚本")
                        finish(null)
                        return false
                    }
                    val isRetry = injectedAt > 0L
                    injectedAt = anchorInjectedAt(injectedAt, now)
                    lastInjectAttemptAt = now
                    if (isRetry) injectRetries++
                    runCatching { webView?.evaluateJavascript(script, null) }
                    return true
                }

                val tick = object : Runnable {
                    override fun run() {
                        if (finished) return
                        val now = SystemClock.elapsedRealtime()
                        val idleMs = if (injectedAt > 0L) (now - maxOf(injectedAt, bridge.lastAt)).coerceAtLeast(0L) else 0L
                        when {
                            bridge.finished -> {
                                val err = bridge.error
                                when {
                                    err != null -> {
                                        onLog("页面内取分片失败：$err")
                                        finish(null)
                                    }
                                    bridge.isCacheMode -> {
                                        val targetCacheDir = resumeCache?.cacheDir
                                        if (targetCacheDir == null || (bridge.written <= 0L && bridge.segs <= 0)) {
                                            onLog("页面内取分片未产出有效缓存分片")
                                            finish(null)
                                        } else if (bridge.count > 0 && bridge.doneCount < bridge.count) {
                                            onLog("页面内共享缓存分片未下全（${bridge.doneCount}/${bridge.count} 片）")
                                            finish(null)
                                        } else {
                                            val minSeg = if (bridge.segs > 0) bridge.minSegBytes else 0
                                            onLog(
                                                "页面内共享缓存拉流完成（共 ${bridge.doneCount}/${bridge.count} 片，" +
                                                    "本次新拉 ${bridge.segs} 片 / ${FormatUtil.humanSize(bridge.sessionBytes)}，" +
                                                    "总计 ${FormatUtil.humanSize(bridge.written)}）" +
                                                    "｜单分片最小 $minSeg / 最大 ${bridge.maxSegBytes} 字节"
                                            )
                                            onCacheComplete?.invoke(
                                                CachePullResult(
                                                    cacheDir = targetCacheDir,
                                                    totalSegs = bridge.count,
                                                    isFmp4 = bridge.isFmp4,
                                                    hasInitMap = bridge.hasInitMap,
                                                    fallbackToSingleFile = false
                                                )
                                            )
                                            finish(targetCacheDir)
                                        }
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
                                        if (resumeCache != null) {
                                            onCacheComplete?.invoke(
                                                CachePullResult(
                                                    cacheDir = resumeCache.cacheDir,
                                                    totalSegs = bridge.count,
                                                    isFmp4 = bridge.isFmp4,
                                                    hasInitMap = bridge.hasInitMap,
                                                    fallbackToSingleFile = true
                                                )
                                            )
                                        }
                                        finish(out)
                                    }
                                }
                            }

                            now - startedAt > timeoutMs -> {
                                onLog("页面内取分片超时（${timeoutMs / 60_000} 分钟）")
                                finish(null)
                            }

                            injectedAt > 0L && idleMs > IDLE_TIMEOUT_MS -> {
                                onLog("页面内取分片卡住了（${idleMs / 1000}s 没有新分片）")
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
                                } else if (shouldRetryInject(
                                        pageLoaded = pageLoaded,
                                        bridgeCount = bridge.count,
                                        injectedAt = injectedAt,
                                        lastInjectAttemptAt = lastInjectAttemptAt,
                                        injectRetries = injectRetries,
                                        now = now
                                    )
                                ) {
                                    // 上一轮还没开始就哑了，按 8 秒节流再催一次（最多重注 2 次，JS 里有防重入）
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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching { wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) }
                }
                wv.settings.allowFileAccess = false
                wv.settings.allowContentAccess = false
                if (host != null) WindowSniffer.mount(host, wv)

                fun registerWebMessageListener(targetWv: WebView, targetUrl: String, replaceExisting: Boolean): Boolean {
                    val rules = allowedOriginRulesFor(targetUrl)
                    val exec = msgExecutor
                    if (rules.isEmpty() || exec == null) return false
                    if (replaceExisting) {
                        runCatching { WebViewCompat.removeWebMessageListener(targetWv, BRIDGE) }
                    }
                    WebViewCompat.addWebMessageListener(
                        targetWv,
                        BRIDGE,
                        rules
                    ) { _, message, sourceOrigin, isMainFrame, replyProxy ->
                        if (!isMainFrame) return@addWebMessageListener
                        if (!isSameTargetSite(sourceOrigin.toString(), effectivePageUrl.get())) return@addWebMessageListener
                        val payload = message.data
                        val payloadBytes = (payload?.length?.toLong() ?: 0L) * 2L
                        if (!exec.isShutdown && !finished && !bridge.finished) {
                            val nextPending = pendingMsgBytes.addAndGet(payloadBytes)
                            if (nextPending > MSG_MAX_PENDING_BYTES) {
                                pendingMsgBytes.addAndGet(-payloadBytes)
                                onLog("页面拉片待处理消息超过内存上限（${MSG_MAX_PENDING_BYTES / (1024 * 1024)} MB），已触发背压保护")
                                finish(null)
                                return@addWebMessageListener
                            }
                            try {
                                exec.execute {
                                    var op: String? = null
                                    try {
                                        op = bridge.dispatchMessageOp(payload)
                                    } finally {
                                        pendingMsgBytes.addAndGet(-payloadBytes)
                                        if (op == "seg" && !finished && !bridge.finished) {
                                            handler.post {
                                                if (!finished && !bridge.finished) {
                                                    runCatching { replyProxy.postMessage("ack") }
                                                }
                                            }
                                        }
                                    }
                                }
                            } catch (_: RejectedExecutionException) {
                                pendingMsgBytes.addAndGet(-payloadBytes)
                                if (!exec.isShutdown && !finished && !bridge.finished) {
                                    onLog("页面拉片消息队列已满（$MSG_QUEUE_CAPACITY），已触发背压保护")
                                    finish(null)
                                }
                            }
                        }
                    }
                    return true
                }

                val originRules = allowedOriginRulesFor(pageUrl)
                if (originRules.isNotEmpty() && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                    msgExecutor = ThreadPoolExecutor(
                        1,
                        1,
                        0L,
                        TimeUnit.MILLISECONDS,
                        ArrayBlockingQueue(MSG_QUEUE_CAPACITY),
                        ThreadPoolExecutor.AbortPolicy()
                    )
                    usingWebMessageListener = registerWebMessageListener(wv, pageUrl, replaceExisting = false)
                } else {
                    wv.addJavascriptInterface(bridge, BRIDGE)
                    usingWebMessageListener = false
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val reqUrl = request?.url?.toString()
                        val scheme = request?.url?.scheme?.lowercase(Locale.ROOT)
                        if (scheme != null && scheme != "http" && scheme != "https") return true
                        if (request?.isForMainFrame == true && !isSameTargetSite(reqUrl, effectivePageUrl.get())) {
                            val isRedirect = request.isRedirect
                            val curUri = runCatching { URI(effectivePageUrl.get()) }.getOrNull()
                            val curHost = curUri?.host?.lowercase(Locale.ROOT)
                            val curScheme = curUri?.scheme?.lowercase(Locale.ROOT)
                            val reqHost = runCatching { URI(reqUrl.orEmpty()).host?.lowercase(Locale.ROOT) }.getOrNull()
                            // 仅放行同主域或明确白名单镜像家族跨 TLD 重定向（如 media.example.org -> media.example.net），严禁向任意第三方域重绑通信桥与注入 NONCE
                            val isMirrorRedirect = isAllowedMirrorRedirect(curHost, reqHost)
                            if (isRedirect && isMirrorRedirect && !reqUrl.isNullOrBlank() &&
                                !WebViewExtractor.shouldBlockNavigation(
                                    reqUrl,
                                    curHost,
                                    isForMainFrame = true,
                                    isRedirect = true,
                                    pageScheme = curScheme
                                )
                            ) {
                                effectivePageUrl.set(reqUrl)
                                if (usingWebMessageListener && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                                    runCatching { registerWebMessageListener(wv, reqUrl, replaceExisting = true) }
                                }
                                onLog("放行主帧镜像重定向：${reqUrl.take(80)}")
                                return false
                            }
                            onLog("拦截跨域重定向：${reqUrl?.take(80) ?: "unknown"}")
                            return true
                        }
                        if (request?.isForMainFrame == true && !reqUrl.isNullOrBlank()) {
                            val curUri = runCatching { URI(effectivePageUrl.get()) }.getOrNull()
                            val reqUri = runCatching { URI(reqUrl) }.getOrNull()
                            val curScheme = curUri?.scheme?.lowercase(Locale.ROOT)
                            val reqScheme = reqUri?.scheme?.lowercase(Locale.ROOT)
                            val curPort = curUri?.port ?: -1
                            val reqPort = reqUri?.port ?: -1
                            if (curScheme != null && reqScheme != null && (curScheme != reqScheme || curPort != reqPort)) {
                                val curHost = curUri.host?.lowercase(Locale.ROOT)
                                if (WebViewExtractor.shouldBlockNavigation(
                                        reqUrl,
                                        curHost,
                                        isForMainFrame = true,
                                        isRedirect = request.isRedirect,
                                        pageScheme = curScheme
                                    )
                                ) {
                                    onLog("拦截主帧协议/端口异常跳转：${reqUrl.take(80)}")
                                    return true
                                }
                                effectivePageUrl.set(reqUrl)
                                if (usingWebMessageListener && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                                    runCatching { registerWebMessageListener(wv, reqUrl, replaceExisting = true) }
                                }
                                onLog("主帧同站协议/端口升级，已重绑通信桥：${reqUrl.take(80)}")
                            }
                        }
                        return false
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val rawUrl = request?.url?.toString() ?: return null
                        val u = rawUrl.lowercase(Locale.ROOT)
                        if (!pageIsLocal &&
                            (u.startsWith("http://") || u.startsWith("https://")) &&
                            !NetClient.isPublicHttpUrl(rawUrl)
                        ) {
                            return WebResourceResponse(
                                "text/plain",
                                "utf-8",
                                403,
                                "Forbidden",
                                emptyMap(),
                                java.io.ByteArrayInputStream(ByteArray(0))
                            )
                        }
                        // 严禁拦截伪装成 .png/.jpg/.gif 等图片后缀的 HLS 播放列表与媒体分片
                        if (u.contains("/stream/") || playlistUrls.any { it.equals(rawUrl, ignoreCase = true) }) {
                            return null
                        }
                        if (WebViewExtractor.shouldShortCircuitStaticRequest(rawUrl, request.requestHeaders) ||
                            u.contains("playhubconnect") || u.contains("bkcdn.net")
                        ) {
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

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?
                    ): Boolean {
                        Log.w(TAG, "puller webview render process gone")
                        onLog("浏览器渲染进程异常退出，已终止拉片")
                        finish(null)
                        return true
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

                wakeTickRef.set { handler.post { tick.run() } }
                handler.postDelayed(tick, 250)
                }
            }
            return resultFile
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelled = true
            throw e
        } finally {
            // 没产出完整文件时在返回前同步完成清理，杜绝迟到清理误删回退下载器复用的目标文件
            if (resultFile == null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { bridge.cancelAndDrop(cancelled = cancelled) }
                }
            }
        }
    }

    /**
     * 全部逻辑放在页面里：取播放列表 → 解析 → 取密钥/初始化段 → 并发 fetch 分片 → 严格按序交给本机。
     * 写成 Promise 链而不是 async/await，老一点的 WebView 也能跑。
     *
     * 播放列表没有 `#EXT-X-ENDLIST` 时按滑动窗口处理：每 4 秒重新取一次，
     * 只补新出现的分片（按序号去重），直到出现 ENDLIST、连续 6 轮没有新增、
     * 或累计时长到 25 分钟。
     */
    private fun pullJs(urls: List<String>, nonce: String): String =
        pullJs(urls, nonce, null, null)

    private fun pullJs(
        urls: List<String>,
        nonce: String,
        resumeCache: ResumeCacheSpec?,
        qualityPref: String?
    ): String {
        val arr = urls.joinToString(",") { WebViewExtractor.jsQuote(it) }
        val resumeJson = if (resumeCache != null) {
            val existingArr = JSONArray()
            for (idx in resumeCache.existingIndices.sorted()) {
                existingArr.put(idx)
            }
            val hasInitFile = File(resumeCache.cacheDir, "init.mp4").let { it.isFile && it.length() > 0L }
            JSONObject().apply {
                put("variant", resumeCache.variant)
                put("count", resumeCache.count)
                put("firstSeg", resumeCache.firstSeg)
                put("lastSeg", resumeCache.lastSeg)
                put("byteRange", resumeCache.byteRange)
                put("existing", existingArr)
                put("hasInitMap", hasInitFile)
            }.toString()
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029")
                .replace("</", "<\\/")
        } else {
            "null"
        }
        val qualityJs = if (!qualityPref.isNullOrBlank()) WebViewExtractor.jsQuote(qualityPref) else "null"
        return """
(function(){
  if (window.__vsPull) return 'busy';
  window.__vsPull = 1;
  var VS = window.VS;
  var NONCE = "$nonce";
  var LIST = [$arr];
  var RESUME = $resumeJson;
  var QUALITY_PREF = $qualityJs;
  var SEG_CONC = 4;
  var MAX_UNACKED_SEGS = 8;
  var MAX_BUFFERED_BYTES = 24 * 1024 * 1024;
  var MAX_UNACKED_BYTES = $JS_MAX_UNACKED_MSG_BYTES;
  var began = false;
  var segIndex = 0;   // 跨轮次的全局分片下标，给进度和「前 3 个」日志用
  var fetched = 0;    // 已经交给本机的分片数
  var keyCache = {};  // uri -> base64 key，支持滑动窗口与单列表密钥轮换
  var activeKeySig = 'NONE||';
  var HAS_PM = !!(VS && typeof VS.postMessage === 'function');
  var unackedSegs = 0;
  var unackedBytes = 0;
  var unackedQueue = [];
  var onAckCallbacks = [];
  if (HAS_PM) {
    VS.onmessage = function(ev){
      var d = ev && ev.data;
      if (d === 'ack') {
        if (unackedSegs > 0) unackedSegs--;
        if (unackedQueue.length > 0) {
          unackedBytes -= unackedQueue.shift();
          if (unackedBytes < 0) unackedBytes = 0;
        }
        var cbs = onAckCallbacks.splice(0, onAckCallbacks.length);
        for (var k = 0; k < cbs.length; k++) {
          try { cbs[k](); } catch (e) {}
        }
      }
    };
  }

  function send(op, payload, legacyFn){
    if (HAS_PM) {
      payload.op = op;
      payload.nonce = NONCE;
      var wire = JSON.stringify(payload);
      VS.postMessage(wire);
      return wire.length * 2;
    } else {
      legacyFn();
      return 0;
    }
  }
  function vsStart(info){ send('start', {info:info}, function(){ VS.start(info, NONCE); }); }
  function vsCacheReset(reason){ var s = String(reason || ''); send('cacheReset', {reason:s}, function(){ if (typeof VS.cacheReset === 'function') VS.cacheReset(s, NONCE); }); }
  function vsKey(keyJson){ send('key', {key:keyJson}, function(){ VS.key(keyJson, NONCE); }); }
  function log(m){ try { var s = String(m); send('log', {msg:s}, function(){ VS.log(s, NONCE); }); } catch (e) {} }
  function vsTotal(n){ send('total', {n:n}, function(){ VS.total(n, NONCE); }); }
  function vsSeg(idx, data, seq, st){ return send('seg', {index:idx, b64:data, seq:seq, status:st}, function(){ VS.seg(idx, data, seq, st, NONCE); }); }
  function vsDone(n){ send('done', {n:n}, function(){ VS.done(n, NONCE); }); }
  function vsFail(msg){ var s = String(msg); send('fail', {msg:s}, function(){ VS.fail(s, NONCE); }); }

  var VOLATILE_PARAMS = {
    token: 1, exp: 1, expires: 1, sign: 1, sig: 1, signature: 1,
    auth: 1, key: 1, t: 1, ts: 1, time: 1, hdnts: 1, hdnea: 1,
    hash: 1, md5: 1, e: 1, st: 1
  };
  function stripQueryAndFrag(u){
    var s = String(u == null ? '' : u).trim();
    var h = s.indexOf('#');
    if (h >= 0) s = s.substring(0, h);
    var q = s.indexOf('?');
    if (q >= 0) s = s.substring(0, q);
    return s;
  }
  function stripMetaSegUrl(u){
    return stripQueryAndFrag(String(u == null ? '' : u).trim().replace(/@-?\d+:-?\d+$/, ''));
  }
  function normalizeVariantUrl(u){
    var s = String(u == null ? '' : u).trim();
    var pipe = s.indexOf('|');
    if (pipe >= 0) s = s.substring(0, pipe);
    try { s = new URL(s).href; } catch (_) {}
    var h = s.indexOf('#');
    if (h >= 0) s = s.substring(0, h);
    var q = s.indexOf('?');
    if (q < 0) return s;
    var base = s.substring(0, q);
    var rawQuery = s.substring(q + 1);
    if (!rawQuery) return base;
    var parts = rawQuery.split('&');
    var kept = [];
    for (var i = 0; i < parts.length; i++) {
      var part = parts[i];
      if (!part) continue;
      var eq = part.indexOf('=');
      var k = (eq >= 0 ? part.substring(0, eq) : part).toLowerCase();
      if (!VOLATILE_PARAMS[k]) kept.push(part);
    }
    return kept.length ? (base + '?' + kept.join('&')) : base;
  }

  var PAGE_HOST = (function(){ try { return String(location.hostname || '').toLowerCase(); } catch(e){ return ''; } })();
  var PAGE_IS_LOCAL = (PAGE_HOST === 'localhost' || PAGE_HOST === '127.0.0.1' || PAGE_HOST === '::1' || PAGE_HOST === '[::1]');
  function isPrivateHost(h){
    h = String(h || '').trim().toLowerCase().replace(/^\[|\]$/g, '').replace(/\.$/, '').split('%')[0];
    if (!h || h === 'localhost' || h.slice(-10) === '.localhost' || h === '::1' || h === '::' || h === '0.0.0.0') return true;
    return /^(127\.|10\.|0\.|192\.168\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.)/.test(h) ||
      (h.indexOf(':') >= 0 && /^(fc|fd|fe[89ab])/.test(h)) || /^::ffff:/i.test(h);
  }
  function assertSafeUrl(u){
    var parsed;
    try { parsed = new URL(u, location.href); } catch(e) { throw new Error('非法地址'); }
    var proto = (parsed.protocol || '').toLowerCase();
    if (proto !== 'http:' && proto !== 'https:') throw new Error('不支持的协议: ' + proto);
    if (!PAGE_IS_LOCAL && isPrivateHost(parsed.hostname)) {
      throw new Error('拒绝访问内网或回环地址: ' + parsed.hostname);
    }
    return parsed.href;
  }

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
    var trimmed = s.substring(i);
    if (trimmed.indexOf('#EXTM3U') === 0) return trimmed;
    var idx = s.indexOf('#EXTM3U');
    return (idx > 0 && idx <= 4096) ? s.substring(idx) : trimmed;
  }
  var SEG_TIMEOUT_MS = 45000;
  var TEXT_TIMEOUT_MS = 20000;
  var credsByOrigin = {};
  function originOf(safeUrl){ try { return new URL(safeUrl).origin || ''; } catch(_) { return ''; } }
  function wait(ms){ return new Promise(function(res){ setTimeout(res, ms); }); }
  function fetchTimed(safeUrl, creds, timeoutMs){
    var opts = {credentials: creds};
    if (typeof AbortController !== 'function' || !timeoutMs) {
      return fetch(safeUrl, opts);
    }
    var ctrl = new AbortController();
    opts.signal = ctrl.signal;
    var timer = setTimeout(function(){ try { ctrl.abort(); } catch(_) {} }, timeoutMs);
    function clear(){ clearTimeout(timer); }
    return fetch(safeUrl, opts).then(function(r){
      return {resp: r, clear: clear};
    }, function(e){
      clear();
      throw e;
    });
  }
  function fetchFlex(u, timeoutMs){
    var t0 = Date.now();
    var safeUrl;
    try { safeUrl = assertSafeUrl(u); } catch(e) { return Promise.reject(e); }
    var origin = originOf(safeUrl);
    var cached = origin ? credsByOrigin[origin] : null;
    var first = cached || 'include';
    return fetchTimed(safeUrl, first, timeoutMs).then(function(wrap){
      var r = wrap && wrap.resp ? wrap.resp : wrap;
      if (origin && !cached && r && r.ok) credsByOrigin[origin] = first;
      return wrap;
    }, function(err){
      // 按 origin 隔离缓存；仅尚未缓存该源且非超时中止时，在剩余预算内回退 omit，确保单次尝试严格不超过 timeoutMs
      var isAbort = err && (err.name === 'AbortError' || String(err.message || '').toLowerCase().indexOf('abort') >= 0);
      var remain = timeoutMs ? (timeoutMs - (Date.now() - t0)) : 0;
      if (!cached && first === 'include' && !isAbort && (!timeoutMs || remain > 1000)) {
        return fetchTimed(safeUrl, 'omit', timeoutMs ? remain : 0).then(function(wrap){
          var r = wrap && wrap.resp ? wrap.resp : wrap;
          if (origin && r && r.ok) credsByOrigin[origin] = 'omit';
          return wrap;
        });
      }
      throw err;
    });
  }
  function unwrapResp(wrap, readFn){
    var r = wrap && wrap.resp ? wrap.resp : wrap;
    var clear = wrap && wrap.clear ? wrap.clear : function(){};
    if (!r.ok) {
      if (r.body && typeof r.body.cancel === 'function') { try { r.body.cancel(); } catch(_) {} }
      clear();
      throw new Error('HTTP ' + r.status);
    }
    return readFn(r).then(function(v){ clear(); return v; }, function(e){ clear(); throw e; });
  }
  function getText(u){
    return fetchFlex(u, TEXT_TIMEOUT_MS).then(function(wrap){
      return unwrapResp(wrap, function(r){
        return r.text().then(function(t){ return {text: t, st: r.status, finalUrl: r.url || u}; });
      });
    });
  }
  function getBytes(u){
    return fetchFlex(u, SEG_TIMEOUT_MS).then(function(wrap){
      return unwrapResp(wrap, function(r){
        return r.arrayBuffer().then(function(ab){ return {ab: ab, st: r.status}; });
      });
    });
  }
  function tryBytes(u, tries, attempt){
    var cur = attempt || 1;
    return getBytes(u).catch(function(e){
      if (tries <= 1) {
        var msg = (e && e.message) ? e.message : String(e);
        throw new Error(msg + ' (' + String(u).slice(-48) + ')');
      }
      return wait(400 * cur).then(function(){ return tryBytes(u, tries - 1, cur + 1); });
    });
  }
  // 刚加载完时 Cloudflare 验证可能还没过，401 是暂时的
  function tryText(u, tries){
    return getText(u).catch(function(e){
      if (tries <= 1) throw e;
      return wait(2000).then(function(){ return tryText(u, tries - 1); });
    });
  }

  function keySigOf(k){
    if (!k || !k.method || k.method === 'NONE') return 'NONE||';
    return k.method + '|' + (k.uri || '') + '|' + (k.iv || '');
  }

  function ensureKeysLoaded(segList){
    var needed = [];
    var seen = {};
    for (var i = 0; i < segList.length; i++) {
      var k = segList[i] && segList[i].key;
      if (k && k.method && k.method !== 'NONE' && k.uri && !keyCache[k.uri] && !seen[k.uri]) {
        seen[k.uri] = 1;
        needed.push(k.uri);
      }
    }
    if (!needed.length) return Promise.resolve();
    var tasks = [];
    for (var j = 0; j < needed.length; j++) {
      (function(keyUrl){
        tasks.push(
          tryBytes(keyUrl, 2).then(function(g){
            keyCache[keyUrl] = b64(new Uint8Array(g.ab));
          })
        );
      })(needed[j]);
    }
    return Promise.all(tasks);
  }

  function parse(body, base){
    var lines = body.split('\n');
    var segs = [], variants = [], firstKey = null, curKey = null, init = null, initAbs = null;
    var mediaSeq = 0, endlist = false, type = '', target = 0, duration = 0, lastInf = 0;
    var hasByteRange = false, multiInit = false;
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
      } else if (l.indexOf('#EXT-X-BYTERANGE') === 0) {
        hasByteRange = true;
      } else if (l.indexOf('#EXT-X-STREAM-INF') === 0) {
        var m = /BANDWIDTH=(\d+)/.exec(l);
        var mr = /RESOLUTION=\d+x(\d+)/i.exec(l);
        var next = (lines[i + 1] || '').trim();
        if (next && next.charAt(0) !== '#') {
          variants.push({
            uri: abs(next, base),
            bw: m ? parseInt(m[1], 10) : 0,
            height: mr ? parseInt(mr[1], 10) : 0
          });
        }
      } else if (l.indexOf('#EXT-X-KEY') === 0) {
        var mm = /METHOD=([^,]+)/.exec(l);
        var mu = /URI="([^"]+)"/.exec(l);
        var mv = /IV=0x([0-9a-fA-F]+)/i.exec(l);
        var km = mm ? mm[1].replace(/\s+/g, '').toUpperCase() : 'NONE';
        var ku = mu ? abs(mu[1], base) : null;
        var kv = mv ? mv[1] : null;
        if (km === 'NONE') {
          curKey = {method: 'NONE', uri: null, iv: null};
        } else {
          curKey = {method: km, uri: ku, iv: kv};
          if (firstKey === null) firstKey = curKey;
        }
      } else if (l.indexOf('#EXT-X-MAP') === 0) {
        var mi = /URI="([^"]+)"/.exec(l);
        if (mi) {
          var mapAbs = abs(mi[1], base);
          if (init === null) {
            init = mi[1];
            initAbs = mapAbs;
          } else if (mapAbs !== initAbs) {
            multiInit = true;
          }
          if (l.indexOf('BYTERANGE=') >= 0) hasByteRange = true;
        }
      } else if (l.indexOf('#EXTINF') === 0) {
        lastInf = parseFloat(val) || 0;
      } else if (l.charAt(0) !== '#') {
        segs.push({uri: abs(l, base), seq: mediaSeq + segs.length, dur: lastInf, key: curKey});
        duration += lastInf;
        lastInf = 0;
      }
    }
    return {segs: segs, variants: variants, key: firstKey, init: init, base: base,
            endlist: endlist, type: type, mediaSeq: mediaSeq, target: target, duration: duration,
            hasByteRange: hasByteRange, multiInit: multiInit};
  }

  function pickVariant(variants){
    if (RESUME && RESUME.variant) {
      var targetNorm = normalizeVariantUrl(RESUME.variant);
      for (var i = 0; i < variants.length; i++) {
        if (normalizeVariantUrl(variants[i].uri) === targetNorm) {
          return variants[i];
        }
      }
    }
    var maxH = 0;
    if (QUALITY_PREF && QUALITY_PREF !== 'best') {
      maxH = parseInt(String(QUALITY_PREF), 10) || 0;
    }
    if (maxH > 0) {
      var withHeight = [];
      for (var j = 0; j < variants.length; j++) {
        if (variants[j].height > 0) withHeight.push(variants[j]);
      }
      if (withHeight.length) {
        var under = [];
        for (var k = 0; k < withHeight.length; k++) {
          if (withHeight[k].height <= maxH) under.push(withHeight[k]);
        }
        if (under.length) {
          under.sort(function(x, y){ return (y.height - x.height) || (y.bw - x.bw); });
          return under[0];
        }
        withHeight.sort(function(x, y){ return (x.height - y.height) || (x.bw - y.bw); });
        return withHeight[0];
      }
      var byBwAsc = variants.slice().sort(function(x, y){ return x.bw - y.bw; });
      if (maxH <= 480) return byBwAsc[0];
      if (maxH <= 720) return byBwAsc[Math.floor(byBwAsc.length / 2)];
      return byBwAsc[byBwAsc.length - 1];
    }
    var byBwDesc = variants.slice().sort(function(x, y){ return y.bw - x.bw; });
    return byBwDesc[0];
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

  // 有界并发拉分片 + 严格按序刷入本机桥（兼顾吞吐、内存上限、UTF-16 字节对齐背压、密钥轮换与序号连续性）
  function takeSegs(list){
    if (!list.length) return Promise.resolve();
    return ensureKeysLoaded(list).then(function(){
    return new Promise(function(resolve, reject){
      var total = list.length;
      var nextLaunch = 0;
      var nextFlush = 0;
      var inFlight = 0;
      var readyBytes = 0;
      var failed = false;
      var ackWaiting = false;
      var ready = {};

      function estimateWireUtf16Bytes(rawBytes){
        // 与 Kotlin 侧 (payload.length * 2L) 对齐：Base64 膨胀约 4/3，叠加 JSON 外壳后乘以 2
        var b64Len = Math.ceil(rawBytes / 3) * 4;
        return (b64Len + 160) * 2;
      }

      function canSendSeg(nextWireBytes){
        if (!HAS_PM) return true;
        if (unackedSegs >= MAX_UNACKED_SEGS) return false;
        if (unackedSegs > 0 && (unackedBytes + nextWireBytes) > MAX_UNACKED_BYTES) return false;
        return true;
      }

      function onAckResume(){
        ackWaiting = false;
        if (failed) return;
        flush();
        pump();
      }

      function flush(){
        while (!failed && Object.prototype.hasOwnProperty.call(ready, nextFlush)) {
          var peek = ready[nextFlush];
          var peekRawBytes = (peek && peek.ab && peek.ab.byteLength) ? peek.ab.byteLength : 0;
          var estWireBytes = estimateWireUtf16Bytes(peekRawBytes);
          if (!canSendSeg(estWireBytes)) {
            if (!ackWaiting) {
              ackWaiting = true;
              onAckCallbacks.push(onAckResume);
            }
            return;
          }
          var g = ready[nextFlush];
          delete ready[nextFlush];
          var segBytes = peekRawBytes;
          readyBytes -= segBytes;
          if (readyBytes < 0) readyBytes = 0;
          var s = list[nextFlush];
          nextFlush++;
          var idx = (typeof s.origIdx === 'number') ? s.origIdx : (segIndex++);
          fetched++;
          try {
            var segKeySig = keySigOf(s.key);
            if (segKeySig !== activeKeySig) {
              var kObj = (!s.key || !s.key.method || s.key.method === 'NONE')
                ? {method: 'NONE', iv: null, b64: ''}
                : {method: s.key.method, iv: s.key.iv, b64: keyCache[s.key.uri] || ''};
              vsKey(JSON.stringify(kObj));
              activeKeySig = segKeySig;
              log('检测到 #EXT-X-KEY 密钥轮换：' + kObj.method);
            }
            var wireBytes = vsSeg(idx, b64(new Uint8Array(g.ab)), s.seq, g.st);
            if (HAS_PM) {
              var tracked = wireBytes > 0 ? wireBytes : estWireBytes;
              unackedSegs++;
              unackedBytes += tracked;
              unackedQueue.push(tracked);
            }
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
        while (!failed && inFlight < SEG_CONC && nextLaunch < total &&
               (nextLaunch - nextFlush) < SEG_CONC * 2 &&
               (readyBytes < MAX_BUFFERED_BYTES || (nextLaunch === nextFlush && inFlight === 0))) {
          (function(slot){
            var s = list[slot];
            inFlight++;
            tryBytes(s.uri, 3).then(function(g){
              inFlight--;
              if (failed) return;
              ready[slot] = g;
              readyBytes += (g && g.ab && g.ab.byteLength) ? g.ab.byteLength : 0;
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
    });
  }

  // 滑动窗口：没有 ENDLIST 就每 4 秒重取一次，只补 seq 比 lastSeq 大的新分片
  function follow(url, lastSeq, durSoFar){
    var dry = 0;
    function stop(msg){ log(msg); vsDone(0); return null; }
    function round(){
      if (dry >= 6) return stop('连续 6 轮没有新分片，按滑动窗口结束');
      if (durSoFar >= 1500) return stop('累计时长到 25 分钟上限，按滑动窗口结束');
      return wait(4000).then(function(){
        return tryText(url, 2).then(function(g){
          var body = cleanM3u(g.text);
          if (body.indexOf('#EXTM3U') !== 0) throw new Error('重新取到的不是播放列表');
          var q = parse(body, g.finalUrl || url);
          var fresh = [], j;
          for (j = 0; j < q.segs.length; j++) {
            if (q.segs[j].seq > lastSeq) fresh.push(q.segs[j]);
          }
          if (!fresh.length) {
            if (q.endlist) {
              return stop('出现 #EXT-X-ENDLIST，取完了');
            }
            dry++;
            return round();
          }
          dry = 0;
          fresh.sort(function(x, y){ return x.seq - y.seq; });
          var addDur = 0;
          for (j = 0; j < fresh.length; j++) addDur += fresh[j].dur;
          vsTotal(fetched + fresh.length);
          return takeSegs(fresh).then(function(){
            lastSeq = fresh[fresh.length - 1].seq;
            durSoFar += addDur;
            vsTotal(fetched);
            log('滑动窗口新增 ' + fresh.length + ' 个分片，累计 ' + fetched +
                ' 个 / ' + Math.round(durSoFar) + ' 秒');
            if (q.endlist) {
              log('出现 #EXT-X-ENDLIST，取完了');
              vsDone(0);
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
    var useResume = false;
    var resetReason = '';
    if (RESUME) {
      var firstClean = p.segs.length ? stripQueryAndFrag(p.segs[0].uri) : '';
      var lastClean = p.segs.length ? stripQueryAndFrag(p.segs[p.segs.length - 1].uri) : '';
      var expFirst = stripMetaSegUrl(RESUME.firstSeg);
      var expLast = stripMetaSegUrl(RESUME.lastSeg);
      if (!p.endlist) {
        resetReason = '播放列表缺少 #EXT-X-ENDLIST';
      } else if (p.segs.length !== RESUME.count) {
        resetReason = '分片总数不一致（缓存 ' + RESUME.count + ' / 当前 ' + p.segs.length + '）';
      } else if (firstClean !== expFirst || lastClean !== expLast) {
        resetReason = '首尾分片地址不一致';
      } else if (String(RESUME.byteRange || 'none') !== 'none' || p.hasByteRange) {
        resetReason = '包含 BYTERANGE 分片';
      } else if (p.multiInit) {
        resetReason = '包含多个不同的 #EXT-X-MAP';
      } else {
        useResume = true;
      }
    }

    var targetSegs = p.segs;
    if (useResume) {
      var existingSet = {};
      var exArr = RESUME.existing || [];
      for (var ei = 0; ei < exArr.length; ei++) {
        existingSet[exArr[ei]] = 1;
      }
      targetSegs = [];
      for (var si = 0; si < p.segs.length; si++) {
        p.segs[si].origIdx = si;
        if (!existingSet[si]) {
          targetSegs.push(p.segs[si]);
        }
      }
      log('断点强校验通过：共 ' + p.segs.length + ' 片，复用 ' + (p.segs.length - targetSegs.length) +
          ' 片，需补拉 ' + targetSegs.length + ' 片');
    }

    var info = {
      count: p.segs.length,
      key: null,
      init: null,
      hasInitMap: !!p.init,
      resumeMode: useResume,
      diag: diag
    };
    var firstSegKey = useResume
      ? ((targetSegs.length && targetSegs[0].key) ? targetSegs[0].key : null)
      : ((p.segs.length && p.segs[0].key) ? p.segs[0].key : p.key);
    var tasks = [ensureKeysLoaded(targetSegs)];
    var needInitFetch = !!p.init && !(useResume && RESUME.hasInitMap);
    if (needInitFetch) {
      tasks.push(
        tryBytes(abs(p.init, p.base), 2).then(function(g){
          info.init = b64(new Uint8Array(g.ab));
        })
      );
    }
    return Promise.all(tasks).then(function(){
      if (firstSegKey && firstSegKey.method && firstSegKey.method !== 'NONE' && firstSegKey.uri) {
        info.key = {
          method: firstSegKey.method,
          iv: firstSegKey.iv,
          b64: keyCache[firstSegKey.uri] || ''
        };
        activeKeySig = keySigOf(firstSegKey);
      } else {
        activeKeySig = 'NONE||';
      }
      if (RESUME && !useResume) {
        vsCacheReset(resetReason || '播放列表已变化');
        RESUME = null;
      }
      began = true;
      vsStart(JSON.stringify(info));
      return takeSegs(targetSegs).then(function(){
        if (diag.endlist || useResume) { vsDone(p.segs.length); return null; }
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
        var v = pickVariant(p.variants);
        log('主列表有 ' + p.variants.length + ' 个 variant，选 BANDWIDTH=' + v.bw +
            (v.height ? (' (' + v.height + 'p)') : '') + ' 的那个');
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
      vsFail(String(e && e.message ? e.message : e));
    });
  } catch (e) {
    window.__vsPull = 0;
    vsFail(String(e && e.message ? e.message : e));
  }
  return 'started';
})()
"""
    }
}
