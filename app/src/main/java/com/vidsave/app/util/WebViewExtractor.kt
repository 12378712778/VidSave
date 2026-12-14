package com.vidsave.app.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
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

    /**
     * 点掉前置确认遮罩弹窗（如“同意并继续访问”）。
     * 从最深层的元素往上找，谁第一个同时满足「文本匹配确认词」和「能点」就点谁。
     */
    private const val GATE_JS = """
(function(){
  function compact(t){ return (t||'').replace(/\s+/g,''); }
  function visible(el){
    try{ var r = el.getBoundingClientRect(); return r.width > 0 && r.height > 0; }catch(e){ return false; }
  }
  var RE = /(進入|进入|同意|繼續|继续访问|确认|確認|enter|continue|agree)/i;
  var clicked = 0;
  try{
    var all = document.querySelectorAll('button, a, [role=button], [class*=btn], [class*=enter], [class*=confirm], [class*=agree]');
    for (var i=0;i<all.length && clicked < 2;i++){
      var el = all[i];
      var t = compact(el.textContent);
      var al = compact(el.getAttribute && (el.getAttribute('aria-label')||el.getAttribute('title')||''));
      if (!RE.test(t) && !RE.test(al)) continue;
      if (!visible(el)) continue;
      var inner = null;
      try{
        var kids = el.querySelectorAll('button, a, span, [role=button]');
        for (var k=0;k<kids.length;k++){
          var kt = compact(kids[k].textContent);
          if (kt && RE.test(kt) && visible(kids[k])) { inner = kids[k]; break; }
        }
      }catch(e){}
      var target = inner || el;
      try{ target.click(); clicked++; }catch(e){}
      try{
        var ev = document.createEvent('MouseEvents');
        ev.initMouseEvent('click', true, true, window, 0, 0, 0, 0, 0, false, false, false, false, 0, null);
        target.dispatchEvent(ev);
      }catch(e){}
    }
  }catch(e){}
  return clicked ? ('clicked:'+clicked) : 'none';
})()
"""

    private const val HOOK_JS = """
(function(){
  if (window.__vsHooked) return 'ok';
  window.__vsHooked = 1;
  window.__vsUrls = [];
  window.__vsPl = [];
  function norm(u){
    try{
      if (u == null) return '';
      var s = String(u).trim();
      if (!s) return '';
      return new URL(s, location.href).href;
    }catch(e){ return String(u||''); }
  }
  function push(u){
    try{ u = norm(u); if(u.indexOf('http')===0 && window.__vsUrls.length < 400) window.__vsUrls.push(u); }catch(e){}
  }
  function keep(u,t){
    try{
      u = norm(u);
      if(u.indexOf('http')===0 && typeof t === 'string' && t.replace(/^[\uFEFF\s]+/, '').indexOf('#EXTM3U') === 0) window.__vsPl.push({u:u,b:t.slice(0,256)});
    }catch(e){}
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
              var ru = (res && res.url) ? res.url : u;
              if (ru) push(ru);
              var ct = (res.headers.get('content-type')||'').toLowerCase();
              if (ct.indexOf('mpegurl') >= 0 || ct.indexOf('text/plain') >= 0 || ct.indexOf('octet-stream') >= 0) {
                res.clone().text().then(function(t){ keep(ru, t); }).catch(function(){});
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
        try{
          self.addEventListener('load', function(){
            try{
              var ru = self.responseURL || u;
              if (ru) push(ru);
              keep(ru, self.responseText);
            }catch(e){}
          });
        }catch(e){}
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
      if (u) {
        try { u = new URL(u, location.href).href; } catch(e) {}
        out.push(u);
      }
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
     * 部分站点的 CDN 对 HttpURLConnection 回 `401 not authorized`，但
     * `access-control-allow-origin` 说明它接受来自页面的跨域请求。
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
          if (t && t.replace(/^[\uFEFF\s]+/, '').indexOf('#EXTM3U') === 0) {
            window.__vsProbeOk.push(u);
            try{ window.__vsPl.push({u:u,b:t.slice(0,256)}); }catch(e){}
          }
        }).catch(function(){});
    }catch(e){}
  });
})()
"""
    }

    internal fun jsQuote(s: String): String =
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
    private val STATIC_IMAGE_EXT = setOf(
        "ico", "png", "jpg", "jpeg", "webp", "gif", "svg"
    )

    private val STATIC_STYLE_OR_FONT_EXT = setOf(
        "woff", "woff2", "ttf", "otf", "eot", "css", "map"
    )

    private val STATIC_JUNK_EXT = STATIC_IMAGE_EXT + STATIC_STYLE_OR_FONT_EXT

    internal val TRACKER_OR_AD_HOSTS = listOf(
        "googlesyndication", "doubleclick", "google-analytics", "googletagmanager",
        "popads", "adserver",
        "facebook.net", "connect.facebook", "hotjar", "clarity.ms", "mc.yandex",
        "hm.baidu.com", "cnzz.com"
    )

    internal fun isStaticNonMedia(url: String): Boolean {
        val l = url.lowercase()
        // 放行伪装成 .png/.jpg 等后缀的 HLS 播放列表与分片，避免误拦导致播放器拉流失败
        if (l.contains("/hls/") || l.contains("/stream/") || l.contains("m3u8") || l.contains("/api/hls/") ||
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

    /**
     * 供 shouldInterceptRequest 判断是否可短路返回空 200：
     * - 广告/追踪域直接短路；
     * - 图片后缀仅在 Sec-Fetch-Dest == "image" 时短路，若为 "empty" 或缺失/非 "image" 则放行，
     *   避免误杀 fetch/XHR 拉取的伪装图片后缀 HLS 分片或密钥；
     * - 样式/字体后缀仅在 Sec-Fetch-Dest 为 "style"/"font" 时短路。
     */
    internal fun shouldShortCircuitStaticRequest(
        url: String,
        requestHeaders: Map<String, String>?
    ): Boolean {
        val l = url.lowercase(Locale.ROOT)
        if (l.contains("/hls/") || l.contains("/stream/") || l.contains("m3u8") || l.contains("/api/hls/") ||
            l.contains("auth=") || l.contains("exp=") || l.contains("token=") || l.contains("sign=")
        ) {
            return false
        }
        if (TRACKER_OR_AD_HOSTS.any { l.contains(it) }) return true
        val secFetchDest = requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }
            ?.value
            ?.trim()
            ?.lowercase(Locale.ROOT)
        if (secFetchDest == "empty") return false
        val path = l.substringBefore('?').substringBefore('#')
        val dot = path.lastIndexOf('.')
        if (dot < 0 || dot >= path.length - 1) return false
        val ext = path.substring(dot + 1)
        return when {
            ext in STATIC_IMAGE_EXT -> secFetchDest == "image"
            ext in STATIC_STYLE_OR_FONT_EXT -> secFetchDest == "style" || secFetchDest == "font"
            else -> false
        }
    }

    /** 纯广告域与广告路径黑名单（供导航拦截与媒体过滤共用） */
    private val AD_NAV_BLOCK_TOKENS = listOf(
        "popads",
        "doubleclick", "googlesyndication", "adserver",
        "/bn/", "/banner", "/ads/", "/ad/", "-alt.mp4", "advert"
    )

    /** 媒体预览/缩略图词黑名单（仅用于媒体候选评分过滤，不参与导航拦截） */
    private val MEDIA_PREVIEW_TOKENS = listOf(
        "poster", "thumb", "preview", "trailer", "sample"
    )

    private val EMPTY_BYTES = ByteArray(0)

    private val GENERIC_SITE_TITLES = setOf(
        "just a moment...", "loading", "loading...", "attention required!"
    )

    private fun isGenericSiteName(title: String): Boolean {
        if (DownloadEngine.isInvalidPageTitle(title)) return true
        val t = title.trim().lowercase()
        if (t.isEmpty() || t in GENERIC_SITE_TITLES) return true
        return t.contains("just a moment") ||
            t.contains("cloudflare") ||
            t.contains("attention required")
    }

    private fun isAdNavUrlLower(l: String): Boolean =
        AD_NAV_BLOCK_TOKENS.any { l.contains(it) }

    private fun isAdOrJunkMediaLower(l: String): Boolean =
        isAdNavUrlLower(l) || MEDIA_PREVIEW_TOKENS.any { l.contains(it) }

    private val NON_MEDIA_CONFIG_EXT = setOf(
        ".json", ".webmanifest", ".js", ".css", ".html", ".htm", ".xml", ".svg", ".txt"
    )

    internal fun mediaScore(u: String, hlsOnly: Boolean = false): Int {
        val l = u.lowercase(Locale.ROOT)
        if (isAdOrJunkMediaLower(l)) return 0
        val p = l.substringBefore('?').substringBefore('#')
        if (NON_MEDIA_CONFIG_EXT.any { p.endsWith(it) }) return 0
        if (hlsOnly) {
            // 仅 HLS 模式：只匹配 HLS 播放列表，忽略网页内的 .mp4 贴片/横幅广告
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

    /**
     * 优先按媒体 URL 自身域取 Cookie；仅在媒体与页面同主机且同端口时才复用页面 Cookie，
     * 防止把页面登录态 Cookie 跨源泄漏到第三方 CDN。
     */
    internal fun cookieForMedia(
        mediaUrl: String,
        pageUrl: String,
        pageCookies: String? = null
    ): String? {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull()
        val mediaCookie = cm?.let { runCatching { it.getCookie(mediaUrl) }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
        if (mediaCookie != null) return mediaCookie
        if (NetClient.isSameHostAndPort(pageUrl, mediaUrl)) {
            return pageCookies?.takeIf { it.isNotBlank() }
                ?: cm?.let { runCatching { it.getCookie(pageUrl) }.getOrNull() }
                    ?.takeIf { it.isNotBlank() }
        }
        return null
    }

    /** 校验嗅探到的媒体 URL 是否为合法公网 HTTP(S) 地址（兼容本地调试与单测 allowLoopbackForTest） */
    internal fun isAllowedMediaUrl(url: String, pageIsLocal: Boolean = false): Boolean {
        if (NetClient.isPublicHttpUrl(url)) return true
        if (pageIsLocal || NetClient.allowLoopbackForTest) {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return false
            return PagePuller.isLocalDebugUrl(url)
        }
        return false
    }

    /** 判断两个 host 是否同主域（复用 PagePuller 的 SECOND_LEVEL_TLDS，兼容 co.uk/com.cn/pages.dev 等） */
    internal fun isSameSiteHost(hostA: String, hostB: String): Boolean {
        val a = hostA.trim().lowercase(Locale.ROOT)
        val b = hostB.trim().lowercase(Locale.ROOT)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        return PagePuller.registrableHost(a) == PagePuller.registrableHost(b)
    }

    internal data class CandidateState(
        val url: String? = null,
        val score: Int = 0,
        val referer: String? = null,
        val cookie: String? = null
    )

    /**
     * 合并新上报的媒体候选与已捕获上下文：
     * - 同一 URL 高分覆写（如 SCAN_JS force=120 无 Referer/Cookie）绝不把已捕获的非空 Referer/Cookie 清空为 null；
     * - 同 host 切换新 URL 且未携带 Referer 时，同样保留已有 Referer 上下文。
     */
    internal fun mergeCandidate(
        current: CandidateState,
        url: String,
        score: Int,
        reqReferer: String? = null,
        reqCookie: String? = null
    ): Pair<CandidateState, Boolean> {
        val cleanRef = reqReferer?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
        val cleanCk = reqCookie?.trim()?.takeIf { it.isNotBlank() }
        if (score > current.score) {
            val sameUrl = current.url == url
            val sameHost = !sameUrl && current.url != null && NetClient.isSameHostAndPort(current.url, url)
            val nextRef = when {
                cleanRef != null -> cleanRef
                sameUrl || sameHost -> current.referer
                else -> null
            }
            val nextCk = when {
                cleanCk != null -> cleanCk
                sameUrl -> current.cookie
                else -> null
            }
            return CandidateState(url, score, nextRef, nextCk) to true
        }
        if (url == current.url) {
            val nextRef = current.referer ?: cleanRef
            val nextCk = current.cookie ?: cleanCk
            if (nextRef != current.referer || nextCk != current.cookie) {
                return current.copy(referer = nextRef, cookie = nextCk) to false
            }
        }
        return current to false
    }

    /**
     * 导航拦截判定（供 shouldOverrideUrlLoading 与单测共用）：
     * 1) 非公网 http/https（含内网/回环/IPv6 映射地址）一律拦截；
     * 2) 广告与追踪域最高优先级拦截；
     * 3) 主帧重定向仅放行同主域或明确白名单镜像家族跳转，禁止任意第三方域放行；
     * 4) 其余将主帧带离目标站的跨站跳转一律拦截（子帧 iframe 仍允许加载第三方播放器）。
     */
    internal fun shouldBlockNavigation(
        targetUrl: String,
        pageHost: String?,
        isForMainFrame: Boolean,
        isRedirect: Boolean,
        pageScheme: String? = null
    ): Boolean {
        if (!NetClient.isPublicHttpUrl(targetUrl)) return true
        val lowerUrl = targetUrl.lowercase(Locale.ROOT)
        val parsed = runCatching { URI(targetUrl) }.getOrNull() ?: return true
        val targetScheme = parsed.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (pageScheme.equals("https", ignoreCase = true) && targetScheme != "https") {
            return true
        }
        val targetHost = parsed.host?.lowercase(Locale.ROOT).orEmpty()
        if (targetHost.isBlank()) return true
        if (TRACKER_OR_AD_HOSTS.any { targetHost.contains(it) } || isAdNavUrlLower(lowerUrl)) {
            return true
        }
        if (isForMainFrame && isRedirect) {
            if (pageHost.isNullOrBlank()) return false
            return !(isSameSiteHost(pageHost, targetHost) || PagePuller.isAllowedMirrorRedirect(pageHost, targetHost))
        }
        if (isForMainFrame && !pageHost.isNullOrBlank() && !isSameSiteHost(pageHost, targetHost)) {
            return true
        }
        return false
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
        var bestReferer: String? = null
        var bestCookie: String? = null
        val effectivePageUrl = AtomicReference(pageUrl)
        val pageHost = AtomicReference(runCatching { URI(pageUrl).host?.lowercase(Locale.ROOT) }.getOrNull())
        val pageIsLocal = PagePuller.isLocalDebugUrl(pageUrl)
        val timing = object {
            @Volatile
            var lastNewAt: Long = SystemClock.elapsedRealtime()
        }
        var pageTitle: String? = null
        var pageCookies: String? = null
        var pageError: String? = null
        var pagesLoaded = 0
        var seenReq = 0          // JS 钩子记到的 XHR/fetch 数
        var netReq = 0           // shouldInterceptRequest 真正拦到的请求数
        var videoCount = 0
        var gateClicked = false
        val allReq = LinkedHashSet<String>()
        val interceptedUrls = HashSet<String>()
        val trustedProbeUrls = probeUrls.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val startedAt = SystemClock.elapsedRealtime()
        val hostActivity = WindowSniffer.host()
        val mounted = hostActivity != null
        var finished = false
        var webView: WebView? = null

        fun finish(out: Outcome) {
            if (finished) return
            finished = true
            handler.removeCallbacksAndMessages(null)
            webView?.let {
                WindowSniffer.unmount(it)
                destroyWebViewSafely(it, loadBlank = true)
            }
            webView = null
            if (cont.isActive) cont.resume(out)
        }

        fun snapshot(): Outcome {
            var u: String? = null
            var ref: String? = null
            var ck: String? = null
            var s = 0
            var reqCount = 0
            val reqs = synchronized(lock) {
                u = best
                ref = bestReferer
                ck = bestCookie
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
            val curPageUrl = effectivePageUrl.get()
            val effectiveReferer = ref?.takeIf { it.isNotBlank() } ?: curPageUrl
            val samePageOrigin = NetClient.isSameHostAndPort(curPageUrl, effectiveReferer)
            val effectiveCookie = ck?.takeIf { it.isNotBlank() }
                ?: cookieForMedia(u!!, effectiveReferer, if (samePageOrigin) pageCookies else null)
            return Outcome(
                Found(
                    url = u!!,
                    referer = effectiveReferer,
                    cookie = effectiveCookie,
                    title = pageTitle?.takeUnless { isGenericSiteName(it) || DownloadEngine.isInvalidPageTitle(it) }
                ),
                "webview 嗅到 [$s]，共拦截 $reqCount 个请求",
                reqs
            )
        }

        fun pick(
            url: String?,
            force: Int = 0,
            reqReferer: String? = null,
            reqCookie: String? = null
        ) {
            if (url.isNullOrBlank()) return
            val u = url.trim()
            if (!isAllowedMediaUrl(u, pageIsLocal)) return
            val score = if (force > 0) force else mediaScore(u, hlsOnly)
            if (score < 50) return
            var instantWin = false
            synchronized(lock) {
                val cur = CandidateState(best, bestScore, bestReferer, bestCookie)
                val (next, upgraded) = mergeCandidate(cur, u, score, reqReferer, reqCookie)
                best = next.url
                bestScore = next.score
                bestReferer = next.referer
                bestCookie = next.cookie
                if (upgraded) {
                    timing.lastNewAt = SystemClock.elapsedRealtime()
                    Log.i(TAG, "webview sniff -> [$score] ${FormatUtil.redactUrl(u)}")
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
                    // 前置遮罩弹窗可能比首次注入晚出现，前 9 秒且页面尚未出现 <video> 时每轮试一次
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
                                if (t.isNotBlank() && !DownloadEngine.isInvalidPageTitle(t)) {
                                    val cur = pageTitle
                                    val replaceGeneric = cur != null && !isGenericSiteName(t) && (
                                        isGenericSiteName(cur) ||
                                            (cur.length <= 12 && t.length > cur.length)
                                        )
                                    if (cur == null || replaceGeneric) pageTitle = t
                                }
                                seenReq = maxOf(seenReq, o.optInt("n", 0))
                                videoCount = maxOf(videoCount, o.optInt("v", 0))

                                // 仅当 URL 来自调用方受信任 probeUrls 且经 shouldInterceptRequest 真实拦截，才允许 instantWin
                                val pk = o.optJSONArray("k")
                                if (pk != null) {
                                    for (i in 0 until pk.length()) {
                                        val u = pk.optString(i).trim()
                                        if (u.isEmpty()) continue
                                        val verifiedProbe = u in trustedProbeUrls && synchronized(lock) { u in interceptedUrls }
                                        if (verifiedProbe) pick(u, 120) else pick(u)
                                    }
                                }
                                // 禁止页面主世界伪造 __vsPl 无条件触发 force=120 抢占 instantWin：
                                // 仅对真实网络拦截过的非广告/非静态流温和提权至 96（低于 instantWin 阈值 110）
                                val pl = o.optJSONArray("p")
                                if (pl != null) {
                                    for (i in 0 until pl.length()) {
                                        val e = pl.optJSONObject(i) ?: continue
                                        val u = e.optString("u").trim()
                                        if (u.isEmpty()) continue
                                        val wasIntercepted = synchronized(lock) { u in interceptedUrls }
                                        val lowerU = u.lowercase(Locale.ROOT)
                                        if (wasIntercepted && !isAdOrJunkMediaLower(lowerU) && !isStaticNonMedia(u)) {
                                            val boosted = maxOf(mediaScore(u, hlsOnly), 96)
                                            pick(u, boosted)
                                        } else {
                                            pick(u)
                                        }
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

                val (u, s, lastAt) = synchronized(lock) { Triple(best, bestScore, timing.lastNewAt) }
                val stable = now - lastAt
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
                val targetUri = request?.url ?: return false
                val targetUrl = targetUri.toString()
                val isRedirect = request.isRedirect
                val pageScheme = runCatching { URI(effectivePageUrl.get()).scheme }.getOrNull()
                if (shouldBlockNavigation(targetUrl, pageHost.get(), request.isForMainFrame, isRedirect, pageScheme)) {
                    return true
                }
                if (request.isForMainFrame && isRedirect) {
                    effectivePageUrl.set(targetUrl)
                    targetUri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let {
                        pageHost.set(it)
                    }
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val u = request?.url?.toString()
                if (!u.isNullOrBlank()) {
                    val lower = u.lowercase(Locale.ROOT)
                    if (!pageIsLocal &&
                        (lower.startsWith("http://") || lower.startsWith("https://")) &&
                        !NetClient.isPublicHttpUrl(u)
                    ) {
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            403,
                            "Forbidden",
                            emptyMap(),
                            ByteArrayInputStream(EMPTY_BYTES)
                        )
                    }
                    synchronized(lock) {
                        netReq++
                        if (u.startsWith("http")) {
                            if (allReq.size < 300) allReq.add(u)
                            if (interceptedUrls.size < 2000) interceptedUrls.add(u)
                        }
                    }
                    val score = mediaScore(u, hlsOnly)
                    if (score >= 50) {
                        val reqRef = request.requestHeaders?.entries
                            ?.firstOrNull { it.key.equals("referer", ignoreCase = true) }
                            ?.value
                        val reqCk = runCatching { CookieManager.getInstance().getCookie(u) }.getOrNull()
                        pick(u, score, reqReferer = reqRef, reqCookie = reqCk)
                    }
                    // 隐藏嗅探 WebView 跳过明确的图片/样式/字体渲染请求，不误杀 fetch/XHR 伪装分片
                    if (shouldShortCircuitStaticRequest(u, request.requestHeaders)) {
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
                    if (NetClient.isPublicHttpUrl(url)) {
                        effectivePageUrl.set(url)
                        runCatching { URI(url).host?.lowercase(Locale.ROOT) }
                            .getOrNull()
                            ?.takeIf { it.isNotBlank() }
                            ?.let { pageHost.set(it) }
                    }
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                        runCatching { CookieManager.getInstance().flush() }
                    }
                }
                pageCookies = runCatching {
                    CookieManager.getInstance().getCookie(effectivePageUrl.get())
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

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                Log.w(TAG, "webview render process gone")
                finish(Outcome(null, "浏览器渲染进程异常退出"))
                return true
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
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mediaPlaybackRequiresUserGesture = false
        s.loadsImagesAutomatically = false
        s.blockNetworkImage = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.userAgentString = NetClient.MOBILE_UA
        s.cacheMode = WebSettings.LOAD_NO_CACHE

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }
        // WebViewClient 由调用方统一设置：这里若再设一个，会被覆盖或反过来覆盖掉拦截器
        return wv
    }

    /** 统一安全销毁 WebView（停止加载、摘除桥接/父容器并 destroy），供各页面与后台嗅探器共用 */
    internal fun destroyWebViewSafely(
        wv: WebView,
        jsBridgeName: String? = null,
        usingWebMessageListener: Boolean = false,
        loadBlank: Boolean = false
    ) {
        runCatching { wv.stopLoading() }
        if (jsBridgeName != null) {
            runCatching {
                if (usingWebMessageListener && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                    WebViewCompat.removeWebMessageListener(wv, jsBridgeName)
                } else {
                    wv.removeJavascriptInterface(jsBridgeName)
                }
            }
        }
        if (loadBlank) {
            runCatching { wv.loadUrl("about:blank") }
        }
        runCatching { wv.removeAllViews() }
        runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
        runCatching { wv.destroy() }
    }
}
