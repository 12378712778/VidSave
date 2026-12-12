package com.vidsave.app.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import java.io.ByteArrayInputStream
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume

/**
 * yt-dlp 认不出的站点，用「挂在窗口上的 WebView」自己嗅一遍。
 *
 * 三条通道，缺一不可：
 *  1. shouldInterceptRequest —— 覆盖所有 frame 的所有网络请求（含 iframe 里的播放器）
 *  2. JS 钩子 —— 抓 fetch/XHR 的地址与响应体（识别没有扩展名的播放列表）
 *  3. 页面内 fetch 探测 —— 用页面自己的 Cookie / Origin 去要带鉴权的播放列表
 *
 * 【v2.4.0 修复】以前 buildWebView() 里装了一个带 shouldInterceptRequest 的 client，
 * extractOnMain() 紧接着又用 `wv.webViewClient = object : WebViewClient(){...}` 覆盖了它，
 * 于是通道 1 完全失效 —— 这就是日志里「页面请求 0 个」的原因。
 * 现在只设置一个 client，所有回调集中在一起。
 *
 * 失败时 [Outcome.requests] 会带出真实抓到的请求，直接打进日志，不用再盲猜。
 */
object WebViewExtractor {

    private const val TAG = "VidSave"

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    data class Found(
        val url: String,
        val referer: String?,
        val cookie: String?,
        val title: String?
    )

    data class Outcome(
        val found: Found?,
        val message: String,
        /** 失败诊断用：这次真的拦到了哪些请求 */
        val requests: List<String> = emptyList()
    )


    private const val HOOK_JS = """
(function(){
  if (window.__vsHooked) return 'ok';
  window.__vsHooked = 1;
  window.__vsUrls = [];
  window.__vsPl = [];
  function push(u){
    try{ u = String(u||''); if(u.indexOf('http')===0 && window.__vsUrls.length < 400) window.__vsUrls.push(u); }catch(e){}
  }
  function keep(u,t){
    try{ if(typeof t === 'string' && t.indexOf('#EXTM3U') === 0) window.__vsPl.push({u:String(u),b:t.slice(0,256)}); }catch(e){}
  }
  try{
    var of = window.fetch;
    if (of && !of.__vsWrapped) {
      var wf = function(input, init){
        var u = (input && input.url) ? input.url : input;
        push(u);
        var pr = of.apply(this, arguments);
        try{
          pr.then(function(res){
            try{
              var ct = (res.headers.get('content-type')||'').toLowerCase();
              if (ct.indexOf('mpegurl') >= 0 || ct.indexOf('text/plain') >= 0 || ct.indexOf('octet-stream') >= 0) {
                res.clone().text().then(function(t){ keep(u, t); }).catch(function(){});
              }
            }catch(e){}
          }).catch(function(){});
        }catch(e){}
        return pr;
      };
      wf.__vsWrapped = 1;
      window.fetch = wf;
    }
  }catch(e){}
  try{
    var oo = XMLHttpRequest.prototype.open;
    if (!oo.__vsWrapped) {
      var no = function(m,u){
        push(u);
        var self = this;
        try{ self.addEventListener('load', function(){ try{ keep(u, self.responseText); }catch(e){} }); }catch(e){}
        return oo.apply(this, arguments);
      };
      no.__vsWrapped = 1;
      XMLHttpRequest.prototype.open = no;
    }
  }catch(e){}
  return 'ok';
})()
"""

    /**
     * 扫 DOM + resource timing，逼页面开始播放，并把钩子记到的东西一起带回来。
     * 返回 {u:资源地址, t:标题, p:播放列表(url+body), x:钩子请求, n:钩子请求数,
     *       v:video 元素数, k:页面内 fetch 探测成功的播放列表}
     */
    private const val SCAN_JS = """
(function(){
  var out = [];
  try{
    var es = performance.getEntriesByType('resource') || [];
    for (var i=0;i<es.length;i++){ if (es[i] && es[i].name) out.push(es[i].name); }
  }catch(e){}
  try{
    var vs = document.querySelectorAll('video,source');
    for (var j=0;j<vs.length;j++){
      var v = vs[j];
      var u = v.currentSrc || v.src || v.getAttribute('src');
      if (u) out.push(u);
      if (v.tagName === 'VIDEO') { try { v.muted = true; v.play(); } catch(e) {} }
    }
    if (vs.length === 0) {
      var cands = document.querySelectorAll('[class*=play],[class*=poster],[class*=cover],[id*=play],[aria-label*=play],[class*=player]');
      for (var k=0;k<cands.length && k<4;k++){
        var el = cands[k];
        var r0 = el.getBoundingClientRect();
        if (r0.width > 80 && r0.height > 80) { try { el.click(); } catch(e) {} }
      }
    }
  }catch(e){}
  var vc = 0;
  try { vc = document.querySelectorAll('video').length; }catch(e){}
  var pl = [], xs = [], pk = [];
  try { pl = (window.__vsPl || []).slice(-3); } catch(e){}
  try { xs = (window.__vsUrls || []).slice(-60); } catch(e){}
  try { pk = (window.__vsProbeOk || []).slice(-3); } catch(e){}
  return JSON.stringify({u: out, t: (document.title||''), p: pl, x: xs,
                         n: (window.__vsUrls||[]).length, v: vc, k: pk});
})()
"""

    /**
     * 用页面自己的身份（Cookie / Origin / Sec-Fetch-*）直接要播放列表。
     *
     * video.example.com 的 CDN 对 HttpURLConnection 回 `401 not authorized`，但
     * `access-control-allow-origin: https://video.example.com` 说明它接受来自页面的跨域请求。
     * 从页面里 fetch 会带上浏览器自动附加的鉴权信息，有可能直接通过。
     * 判据只看响应体是不是 #EXTM3U，不看状态码文案。
     */
    private fun probeJs(urls: List<String>): String {
        if (urls.isEmpty()) return "(function(){})()"
        val arr = urls.joinToString(",") { jsQuote(it) }
        return """
(function(){
  window.__vsProbeOk = window.__vsProbeOk || [];
  if (window.__vsProbeOk.length > 0) return;
  // 页面刚加载时 Cloudflare 验证可能还没过，401 只是暂时的；
  // 每一轮扫描都重试一次，最多 8 轮（约 10s），成功即停
  window.__vsProbeTry = (window.__vsProbeTry || 0) + 1;
  if (window.__vsProbeTry > 8) return;
  window.__vsPl = window.__vsPl || [];
  var list = [$arr];
  list.forEach(function(u){
    try{
      fetch(u, {credentials:'include', mode:'cors'})
        .then(function(r){ return r.ok ? r.text() : null; })
        .then(function(t){
          if (t && t.indexOf('#EXTM3U') === 0) {
            window.__vsProbeOk.push(u);
            try{ window.__vsPl.push({u:u,b:t.slice(0,256)}); }catch(e){}
          }
        }).catch(function(){});
    }catch(e){}
  });
})()
"""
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
     * 无后缀的签名播放地址也要认。按扩展名过滤只对老式站有效，
     * 现代播放器（hls.js / MSE）经常用 `/hls/<id>/index?sig=...` 这种形式。
     */
    private val STATIC_JUNK_EXT = setOf(
        "woff", "woff2", "ttf", "otf", "eot", "ico",
        "png", "jpg", "jpeg", "webp", "gif", "svg", "css", "map"
    )

    private val TRACKER_OR_AD_HOSTS = listOf(
        "googlesyndication", "doubleclick", "google-analytics", "googletagmanager",
        "adnet-a", "adnet-b", "adnet-c", "popads", "adserver",
        "facebook.net", "connect.facebook", "hotjar", "clarity.ms", "mc.yandex",
        "hm.baidu.com", "cnzz.com"
    )

    private fun isStaticNonMedia(url: String): Boolean {
        val l = url.lowercase()
        // 放行伪装成 .png/.jpg 等后缀的 HLS 播放列表与分片，避免误拦导致播放器拉流失败
        if (l.contains("/hls/") || l.contains("m3u8") || l.contains("/api/hls/") ||
            l.contains("auth=") || l.contains("exp=") || l.contains("token=") || l.contains("sign=")
        ) {
            return false
        }
        if (TRACKER_OR_AD_HOSTS.any { l.contains(it) }) return true
        val path = l.substringBefore('?')
        val dot = path.lastIndexOf('.')
        if (dot < 0 || dot >= path.length - 1) return false
        return path.substring(dot + 1) in STATIC_JUNK_EXT
    }

    private val AD_OR_JUNK_TOKENS = listOf(
        "playhubconnect", "bkcdn.net", "adnet-a", "adnet-b", "adnet-c", "popads",
        "doubleclick", "googlesyndication", "adserver",
        "/bn/", "/banner", "/ads/", "/ad/", "-alt.mp4",
        "poster", "thumb", "preview", "trailer", "sample", "advert"
    )

    private val EMPTY_BYTES = ByteArray(0)

    private val GENERIC_SITE_TITLES = setOf(
        "just a moment...", "loading", "loading...", "attention required!"
    )

    private fun isGenericSiteName(title: String): Boolean {
        val t = title.trim().lowercase()
        if (t.isEmpty() || t in GENERIC_SITE_TITLES) return true
        return t.contains("just a moment") ||
            t.contains("cloudflare") ||
            t.contains("attention required") ||
            t.startsWith("示例视频站 -") ||
            t.startsWith("video.example.com")
    }

    private fun isAdOrJunkMediaLower(l: String): Boolean =
        AD_OR_JUNK_TOKENS.any { l.contains(it) }

    private fun mediaScore(u: String, hlsOnly: Boolean = false): Int {
        val l = u.lowercase()
        if (isAdOrJunkMediaLower(l)) return 0
        val p = l.substringBefore('?')
        if (hlsOnly) {
            // rou 一系正片永远是 HLS 流；网页里的 .mp4 全是贴片/横幅广告，直接忽略
            val hasSig = l.contains("auth=") || l.contains("exp=") || l.contains("token=") || l.contains("sign=")
            val isHlsIndex = p.contains("/hls/") && (
                p.contains("index") || p.contains("master") || p.contains("playlist")
                )
            return when {
                (l.contains("m3u8") || isHlsIndex) && hasSig -> 110
                l.contains("m3u8") -> 94
                isHlsIndex -> 90
                l.contains("playlist") || l.contains("manifest") -> 84
                p.contains("/hls/") -> 60
                else -> 0
            }
        }
        val lp = LinkParser.sniffPriority(u)
        return when {
            l.contains("m3u8") -> 94
            p.contains("/hls/") && (
                p.contains("index") || p.contains("master") || p.contains("playlist")
                ) -> 90
            l.contains("mp4") -> 92
            lp >= 50 -> minOf(lp, 92)
            l.contains("playlist") || l.contains("manifest") -> 84
            p.contains("/hls/") -> 60
            else -> 0
        }
    }

    /** 失败时挑最值得看的请求，媒体类排前面 */
    private fun interesting(all: Collection<String>): List<String> {
        val hot = all.filter { u ->
            val l = u.lowercase()
            l.contains("m3u8") || l.contains("/hls/") || l.contains(".ts") ||
                l.contains("segment") || l.contains("chunk") || l.contains("mp4") ||
                l.contains("playlist") || l.contains("stream") || l.contains("video") ||
                l.contains("token") || l.contains("sign")
        }
        val hotSet = hot.toSet()
        return (hot + all.filterNot { it in hotSet })
            .distinct()
            .filterNot {
                it.endsWith(".woff2") || it.endsWith(".css") ||
                    it.endsWith(".ico") || it.endsWith(".png")
            }
            .take(14)
    }

    suspend fun extract(
        context: Context,
        pageUrl: String,
        timeoutMs: Long = 26_000,
        probeUrls: List<String> = emptyList(),
        hlsOnly: Boolean = false
    ): Outcome = withContext(Dispatchers.Main) {
        extractOnMain(context, pageUrl, timeoutMs, probeUrls, hlsOnly)
    }

    private suspend fun extractOnMain(
        context: Context,
        pageUrl: String,
        timeoutMs: Long,
        probeUrls: List<String>,
        hlsOnly: Boolean
    ): Outcome = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        val lock = Any()
        val probeScript = probeJs(probeUrls)

        var best: String? = null
        var bestScore = 0
        var lastNewAt = SystemClock.elapsedRealtime()
        var pageTitle: String? = null
        var pageCookies: String? = null
        var pageError: String? = null
        var pagesLoaded = 0
        var seenReq = 0          // JS 钩子记到的 XHR/fetch 数
        var netReq = 0           // shouldInterceptRequest 真正拦到的请求数
        var videoCount = 0
        var gateClicked = false
        val allReq = LinkedHashSet<String>()
        val startedAt = SystemClock.elapsedRealtime()
        val hostActivity = WindowSniffer.host()
        val mounted = hostActivity != null
        var finished = false
        var webView: WebView? = null

        fun finish(out: Outcome) {
            if (finished) return
            finished = true
            handler.removeCallbacksAndMessages(null)
            webView?.let { WindowSniffer.unmount(it) }
            runCatching {
                webView?.stopLoading()
                webView?.loadUrl("about:blank")
                webView?.destroy()
            }
            webView = null
            if (cont.isActive) cont.resume(out)
        }

        fun snapshot(): Outcome {
            var u: String? = null
            var s = 0
            var reqCount = 0
            val reqs = synchronized(lock) {
                u = best
                s = bestScore
                reqCount = netReq
                interesting(allReq)
            }
            val secs = (SystemClock.elapsedRealtime() - startedAt) / 1000
            if (u == null) {
                val why = when {
                    pageError != null -> "页面打不开：$pageError"
                    pagesLoaded == 0 -> "页面 ${secs}s 内没加载完（网络或验证卡住）"
                    else -> "页面加载完了，${secs}s 内没找到播放地址" +
                        "（拦截 $reqCount 个请求｜video $videoCount 个｜JS钩子 $seenReq 个｜" +
                        "宿主${if (mounted) "已挂载" else "未挂载"}）"
                }
                return Outcome(null, why, reqs)
            }
            return Outcome(
                Found(
                    url = u!!,
                    referer = pageUrl,
                    cookie = pageCookies
                        ?: runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull(),
                    title = pageTitle?.takeUnless { isGenericSiteName(it) }
                ),
                "webview 嗅到 [$s]，共拦截 $reqCount 个请求",
                reqs
            )
        }

        fun pick(url: String?, force: Int = 0) {
            if (url.isNullOrBlank()) return
            val u = url.trim()
            if (!u.startsWith("http")) return
            val score = if (force > 0) force else mediaScore(u, hlsOnly)
            if (score < 50) return
            var instantWin = false
            synchronized(lock) {
                if (score > bestScore) {
                    best = u
                    bestScore = score
                    lastNewAt = SystemClock.elapsedRealtime()
                    Log.i(TAG, "webview sniff -> [$score] $u")
                    if (score >= 110) instantWin = true
                }
            }
            // 已经拿到经 #EXTM3U 验证的播放列表，立即结束，省去数秒空等
            if (instantWin) {
                handler.post { if (!finished) finish(snapshot()) }
            }
        }

        val tick = object : Runnable {
            override fun run() {
                if (finished) return
                val now = SystemClock.elapsedRealtime()
                val wv = webView
                if (wv != null) {
                    runCatching { wv.evaluateJavascript(HOOK_JS, null) }
                    if (probeUrls.isNotEmpty()) {
                        runCatching { wv.evaluateJavascript(probeScript, null) }
                    }
                    // 前置遮罩可能比首次注入晚出现，前 9 秒且页面尚未出现 <video> 时每轮试一次
                    if (!gateClicked && now - startedAt < 9_000) {
                        runCatching {
                            wv.evaluateJavascript(GATE_JS) { r ->
                                if (r != null && r.contains("clicked:")) gateClicked = true
                            }
                        }
                    }
                    runCatching {
                        wv.evaluateJavascript(SCAN_JS) { raw ->
                            if (raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                            runCatching {
                                val parsed = JSONTokener(raw).nextValue()
                                val o = when (parsed) {
                                    is JSONObject -> parsed
                                    is String -> JSONObject(parsed)
                                    else -> return@runCatching
                                }
                                val t = o.optString("t", "").trim()
                                if (t.isNotBlank()) {
                                    val cur = pageTitle
                                    val replaceGeneric = cur != null && !isGenericSiteName(t) && (
                                        isGenericSiteName(cur) ||
                                            (cur.length <= 12 && t.length > cur.length)
                                        )
                                    if (cur == null || replaceGeneric) pageTitle = t
                                }
                                seenReq = maxOf(seenReq, o.optInt("n", 0))
                                videoCount = maxOf(videoCount, o.optInt("v", 0))

                                // 页面内 fetch 探测成功的播放列表，优先级最高
                                val pk = o.optJSONArray("k")
                                if (pk != null) {
                                    for (i in 0 until pk.length()) pick(pk.optString(i), 120)
                                }
                                // 钩子抓到、响应体以 #EXTM3U 开头的请求
                                val pl = o.optJSONArray("p")
                                if (pl != null) {
                                    for (i in 0 until pl.length()) {
                                        val e = pl.optJSONObject(i) ?: continue
                                        pick(e.optString("u"), 120)
                                    }
                                }
                                val xs = o.optJSONArray("x")
                                if (xs != null) {
                                    for (i in 0 until xs.length()) pick(xs.optString(i))
                                }
                                val arr = o.optJSONArray("u") ?: return@runCatching
                                for (i in 0 until arr.length()) pick(arr.optString(i))
                            }
                        }
                    }
                }

                val (u, s) = synchronized(lock) { best to bestScore }
                val stable = now - lastNewAt
                if (u != null && s >= 100) {
                    finish(snapshot())
                } else if (u != null && s >= 95 && stable > 1000) {
                    finish(snapshot())
                } else if (u != null && s >= 70 && stable > 1200) {
                    finish(snapshot())
                } else if (now - startedAt > timeoutMs) {
                    finish(snapshot())
                } else {
                    handler.postDelayed(this, 350)
                }
            }
        }

        // Service 里裸 new 出来的 WebView 会被页面当成 hidden，播放器不初始化。
        // 优先挂到当前可见 Activity 的最底层（被不透明界面盖住，用户看不见）。
        val created = runCatching { buildWebView(hostActivity ?: context) }
        if (created.isFailure) {
            val e = created.exceptionOrNull()
            Log.w(TAG, "webview unavailable", e)
            finish(
                Outcome(
                    null,
                    "WebView 起不来：${e?.javaClass?.simpleName}: ${e?.message ?: ""}"
                )
            )
            return@suspendCancellableCoroutine
        }

        webView = created.getOrNull()
        val wv = webView
        if (wv == null) {
            finish(Outcome(null, "WebView 是 null"))
            return@suspendCancellableCoroutine
        }
        if (hostActivity != null) WindowSniffer.mount(hostActivity, wv)
        Log.i(TAG, "webview host = ${if (mounted) "activity" else "detached"}")

        // 【唯一的 WebViewClient】所有回调集中在这里，不要再在别处覆盖
        wv.webViewClient = object : WebViewClient() {

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                // 拦掉 tg: / intent: 等唤端协议，避免页面被重定向成 ERR_UNKNOWN_URL_SCHEME
                val scheme = request?.url?.scheme?.lowercase()
                return scheme != null && scheme != "http" && scheme != "https"
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): android.webkit.WebResourceResponse? {
                val u = request?.url?.toString()
                if (!u.isNullOrBlank()) {
                    synchronized(lock) {
                        netReq++
                        if (allReq.size < 300 && u.startsWith("http")) allReq.add(u)
                    }
                    pick(u)
                    // 隐藏嗅探 WebView 跳过图片与字体下载，加快页面与播放器初始化
                    if (isStaticNonMedia(u)) {
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(EMPTY_BYTES))
                    }
                }
                return null
            }

            override fun onPageStarted(
                view: WebView?,
                url: String?,
                favicon: android.graphics.Bitmap?
            ) {
                super.onPageStarted(view, url, favicon)
                // 越早装越好：播放器的 XHR 往往在 onPageFinished 之前就发了
                view?.evaluateJavascript(HOOK_JS, null)
                if (probeUrls.isNotEmpty()) view?.evaluateJavascript(probeScript, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(HOOK_JS, null)
                if (probeUrls.isNotEmpty()) view?.evaluateJavascript(probeScript, null)
                pagesLoaded++
                if (!url.isNullOrBlank()) {
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                        runCatching { CookieManager.getInstance().flush() }
                    }
                }
                pageCookies = runCatching {
                    CookieManager.getInstance().getCookie(pageUrl)
                }.getOrNull()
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
                errorResponse: android.webkit.WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true) {
                    pageError = "HTTP ${errorResponse?.statusCode}"
                }
            }
        }

        cont.invokeOnCancellation { handler.post { finish(Outcome(null, "已取消")) } }

        val loaded = runCatching { wv.loadUrl(pageUrl) }
        if (loaded.isFailure) {
            finish(Outcome(null, "loadUrl 失败：${loaded.exceptionOrNull()?.message ?: ""}"))
            return@suspendCancellableCoroutine
        }

        handler.postDelayed({
            if (!finished) {
                runCatching { tick.run() }
            }
        }, 350)

        handler.postDelayed({ if (!finished) finish(snapshot()) }, timeoutMs + 2000)
    }

    @SuppressLint("SetJavaScriptEnabled")
    internal fun buildWebView(context: Context): WebView {
        // 统一使用 MutableContextWrapper 包裹带 App 主题的 applicationContext，
        // 避免 Service/Activity Context 直接建 WebView 导致的主题异常或 Activity 强引用泄漏
        val wv = WebView(WindowSniffer.wrapContext(context))
        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.loadsImagesAutomatically = false
        s.blockNetworkImage = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.userAgentString = MOBILE_UA
        s.cacheMode = WebSettings.LOAD_NO_CACHE

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }
        // WebViewClient 由调用方统一设置：这里若再设一个，会被覆盖或反过来覆盖掉拦截器
        return wv
    }
}
