package com.vidsave.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.vidsave.app.databinding.ActivitySniffBinding
import com.vidsave.app.util.CookieStore
import com.vidsave.app.util.EdgeToEdgeHelper
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.LinkParser
import com.vidsave.app.util.NetClient
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.VideoJson
import com.vidsave.app.util.WebViewExtractor
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 内置浏览器 + 双通道嗅探。
 *
 * 通道一：shouldInterceptRequest 抓页面直接请求的 .mp4/.m3u8。
 * 通道二（关键）：注入 JS 钩住 fetch/XHR，把 X 的 GraphQL 响应体捞出来，
 *   从里面解析 video_info.variants —— 这样时间线里没点开的视频也能拿到直链，
 *   不用一条条点播。
 */
class SniffActivity : AppCompatActivity() {

    companion object {
        private const val BRIDGE_NAME = "VidSaveBridge"
        private const val MAX_ITEMS = 200
        private const val MAX_PAYLOAD = 3_000_000
        private const val MAX_URL_LENGTH = 4096

        /** 主页输入框里已经粘了链接时，直接带过来打开，省得再输一遍 */
        const val EXTRA_START_URL = "start_url"
        private val HANDLE_RE = Regex("^[A-Za-z0-9_]{1,15}$")
        private val X_ALLOWED_ORIGIN_RULES = setOf(
            "https://x.com",
            "https://*.x.com",
            "https://twitter.com",
            "https://*.twitter.com"
        )

        internal fun isAllowedXHost(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            return LinkParser.isOfficialXOrTwitterHost(uri.host)
        }

        internal fun isPublicHttpUrl(url: String?): Boolean =
            NetClient.isPublicHttpUrl(url, MAX_URL_LENGTH)
    }

    private lateinit var b: ActivitySniffBinding
    private val handler = Handler(Looper.getMainLooper())
    private val parser = Executors.newSingleThreadExecutor()

    private class Found(
        val url: String,
        val priority: Int,
        val fromApi: Boolean,
        val summary: String,
        val referer: String?
    )

    private class RowBind(var url: String = "", var referer: String? = null)

    private val found = Collections.synchronizedMap(LinkedHashMap<String, Found>())
    private val uiScheduled = AtomicBoolean(false)
    private var desktopUa = false
    private var autoScrolling = false
    private var cookiesSynced = false
    private var usingWebMessageListener = false
    private var webViewDestroyed = false

    @Volatile
    private var currentPageUrl: String? = null

    @Volatile
    private var pendingNavigationUrl: String? = null

    private val desktopUaString =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    // ------------------------------------------------------------------ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySniffBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applySystemBarPadding(b.root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!webViewDestroyed && b.webView.canGoBack()) {
                    b.webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        b.btnClose.setOnClickListener { finish() }
        b.btnGo.setOnClickListener { openInput() }
        b.etUrl.setOnEditorActionListener { _, _, _ ->
            openInput()
            true
        }
        b.tvDesktop.setOnClickListener { toggleUa() }
        b.btnBulk.setOnClickListener { bulkDialog() }
        b.btnAutoScroll.setOnClickListener { toggleAutoScroll() }
        b.btnDownloadAll.setOnClickListener { downloadAll() }

        setupWebView()
        val start = intent.getStringExtra(EXTRA_START_URL)?.trim()?.takeIf { it.isNotBlank() }
        openUrl(start ?: "https://x.com")
    }

    override fun onResume() {
        super.onResume()
        if (!webViewDestroyed) b.webView.onResume()
    }

    override fun onPause() {
        if (!webViewDestroyed) b.webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        parser.shutdownNow()
        if (!webViewDestroyed) {
            webViewDestroyed = true
            WebViewExtractor.destroyWebViewSafely(
                b.webView,
                if (usingWebMessageListener) BRIDGE_NAME else null,
                usingWebMessageListener
            )
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 校验

    private fun runOnParser(block: () -> Unit) {
        if (parser.isShutdown) return
        try {
            parser.execute(block)
        } catch (_: RejectedExecutionException) {
            // Activity 销毁后忽略迟到任务
        }
    }

    // ------------------------------------------------------------------ WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = b.webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mediaPlaybackRequiresUserGesture = false
        s.loadsImagesAutomatically = true
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.userAgentString = if (desktopUa) desktopUaString else NetClient.MOBILE_UA

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(b.webView, true)
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(
                b.webView,
                BRIDGE_NAME,
                X_ALLOWED_ORIGIN_RULES
            ) { _, message, sourceOrigin, isMainFrame, _ ->
                if (!isMainFrame) return@addWebMessageListener
                val originStr = sourceOrigin.toString()
                if (!isAllowedXHost(originStr)) return@addWebMessageListener
                handleWebMessage(message.data, currentPageUrl?.takeIf { isAllowedXHost(it) } ?: originStr)
            }
            usingWebMessageListener = true
        } else {
            // 旧 WebView 不支持 WEB_MESSAGE_LISTENER 时不再注册全局 addJavascriptInterface，
            // 防止第三方 iframe 注入伪造媒体链接，直接降级为纯 shouldInterceptRequest 拦截嗅探
            usingWebMessageListener = false
        }

        b.webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val u = request?.url?.toString()
                if (!u.isNullOrBlank()) {
                    val lower = u.lowercase(Locale.ROOT)
                    if ((lower.startsWith("http://") || lower.startsWith("https://")) &&
                        !isPublicHttpUrl(u)
                    ) {
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            403,
                            "Forbidden",
                            emptyMap(),
                            ByteArrayInputStream(ByteArray(0))
                        )
                    }
                    // 顺手学习 X 最新的 GraphQL queryId（TweetResultByRestId），供直连快通道使用
                    Prefs.captureXGraphqlQueryId(this@SniffActivity, u)
                    val referer = request.requestHeaders?.get("Referer")
                        ?: request.requestHeaders?.get("referer")
                        ?: currentPageUrl
                    consider(u, fromApi = false, referer = referer)
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!url.isNullOrBlank()) {
                    currentPageUrl = url
                    pendingNavigationUrl = null
                }
                if (isAllowedXHost(url)) {
                    if (usingWebMessageListener) {
                        runCatching { view?.evaluateJavascript(hookJs, null) }
                    }
                } else if (autoScrolling) {
                    resetAutoScrollUi()
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank()) {
                    currentPageUrl = url
                    pendingNavigationUrl = null
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank()) {
                    currentPageUrl = url
                    pendingNavigationUrl = null
                }
                if (isAllowedXHost(url)) {
                    injectHook()
                } else if (autoScrolling) {
                    resetAutoScrollUi()
                }
                syncCookies(url)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                // 拦掉非 http/https 协议、内网/回环地址以及 HTTPS -> HTTP 降级跳转（含首跳 302）
                val target = request?.url?.toString()
                if (!isPublicHttpUrl(target)) return true
                val cur = currentPageUrl ?: pendingNavigationUrl
                if (cur != null &&
                    cur.startsWith("https://", ignoreCase = true) &&
                    target != null &&
                    target.startsWith("http://", ignoreCase = true)
                ) {
                    return true
                }
                return false
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                if (!webViewDestroyed) {
                    webViewDestroyed = true
                    handler.removeCallbacksAndMessages(null)
                    uiScheduled.set(false)
                    autoScrolling = false
                    b.btnAutoScroll.text = "自动滚动"
                    b.pbLoad.progress = 0
                    b.pbLoad.visibility = View.GONE
                    WebViewExtractor.destroyWebViewSafely(
                        view ?: b.webView,
                        if (usingWebMessageListener) BRIDGE_NAME else null,
                        usingWebMessageListener
                    )
                    if (!isFinishing && !isDestroyed) {
                        toast("浏览器渲染进程异常退出，请重新打开嗅探页")
                    }
                }
                return true
            }
        }

        b.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                b.pbLoad.progress = newProgress
                b.pbLoad.visibility =
                    if (newProgress in 1..98) View.VISIBLE else View.GONE
            }
        }
    }

    private fun openInput() {
        val t = b.etUrl.text?.toString()?.trim().orEmpty()
        if (t.isEmpty()) {
            toast("输入一个网址")
            return
        }
        openUrl(t)
    }

    private fun openUrl(raw: String) {
        val url = when {
            raw.startsWith("http://", ignoreCase = true) -> MainActivity.upgradeHttpToHttps(raw)
            raw.startsWith("https://", ignoreCase = true) -> raw
            raw.contains(".") && !raw.contains(" ") -> "https://$raw"
            else -> "https://www.google.com/search?q=" + android.net.Uri.encode(raw)
        }
        if (!isPublicHttpUrl(url)) {
            toast("拒绝访问内网或非法地址")
            return
        }
        if (webViewDestroyed) {
            toast("浏览器渲染进程已退出，请重新打开嗅探页")
            return
        }
        // 导航前清空 currentPageUrl 并记录 pendingNavigationUrl，确保首跳 https -> http 302 降级仍被拦截
        currentPageUrl = null
        pendingNavigationUrl = url
        b.etUrl.setText(url)
        b.etUrl.clearFocus()
        b.webView.loadUrl(url)
    }

    private fun toggleUa() {
        if (webViewDestroyed) {
            toast("浏览器渲染进程已退出，请重新打开嗅探页")
            return
        }
        desktopUa = !desktopUa
        b.webView.settings.userAgentString = if (desktopUa) desktopUaString else NetClient.MOBILE_UA
        b.tvDesktop.text = if (desktopUa) "移动版 UA" else "桌面版 UA"
        b.webView.reload()
        toast(if (desktopUa) "已切桌面版" else "已切回移动版")
    }

    // ------------------------------------------------------------------ JS 钩子

    /**
     * 在嗅探页登录 X 之后，顺手把登录态导出给 yt-dlp 用。
     *
     * 之前两条通道是完全独立的：嗅探页有真登录态，但主页粘贴链接走 yt-dlp 时还是访客，
     * 于是报 "No video could be found in this tweet"。这里把 cookies 打通。
     */
    private fun syncCookies(url: String?) {
        if (!isAllowedXHost(url)) return

        val appCtx = applicationContext
        runOnParser {
            runCatching {
                val cm = CookieManager.getInstance()
                val hasAuthToken = CookieStore.X_URLS.any { xUrl ->
                    CookieStore.hasXAuthToken(runCatching { cm.getCookie(xUrl) }.getOrNull())
                }
                // 未登录访客仅有 guest_id 等 Cookie 时严禁导出覆盖已导入的 X 登录态
                if (!hasAuthToken) return@runCatching
                val r = CookieStore.exportFromWebView(appCtx, CookieStore.X_URLS)
                if (r.hasAuthToken && !cookiesSynced) {
                    cookiesSynced = true
                    handler.post { toast("已同步 X 登录态，主页粘链接也能下了") }
                }
            }
        }
    }

    private fun injectHook() {
        if (webViewDestroyed) return
        if (usingWebMessageListener) {
            runCatching { b.webView.evaluateJavascript(hookJs, null) }
        }
        if (autoScrolling) {
            runCatching { b.webView.evaluateJavascript(scrollJs, null) }
            scheduleScrollStatusPoll()
        }
    }

    private val hookJs: String = """
        (function(){
          if (window.__vsHooked) return;
          window.__vsHooked = true;
          function report(t){
            try {
              if (!t || t.length >= 3000000 || t.indexOf('video_info') < 0) return;
              var br = window.VidSaveBridge;
              if (!br) return;
              if (typeof br.postMessage === 'function') {
                br.postMessage(JSON.stringify({type:'payload', text:t}));
              } else if (typeof br.onPayload === 'function') {
                br.onPayload(t);
              }
            } catch(e){}
          }
          try {
            var of = window.fetch;
            window.fetch = function(){
              var args = arguments;
              var p = of.apply(this, args);
              try {
                p.then(function(resp){
                  try {
                    var u = (args[0] && args[0].url) || String(args[0]);
                    if (u && u.indexOf('/graphql/') >= 0) {
                      resp.clone().text().then(report).catch(function(){});
                    }
                  } catch(e){}
                }).catch(function(){});
              } catch(e){}
              return p;
            };
          } catch(e){}
          try {
            var oo = XMLHttpRequest.prototype.open;
            var os = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(m, u){
              this.__vsUrl = u;
              return oo.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function(){
              var self = this;
              this.addEventListener('load', function(){
                try {
                  if (String(self.__vsUrl || '').indexOf('/graphql/') >= 0) report(self.responseText);
                } catch(e){}
              });
              return os.apply(this, arguments);
            };
          } catch(e){}
        })();
    """.trimIndent()

    private val scrollJs: String = """
        (function(){
          if (window.__vsScroll) clearInterval(window.__vsScroll);
          window.__vsScrollState = 'running';
          var steps = 0;
          var maxSteps = 80;
          var lastHeight = 0;
          var stuckCount = 0;
          window.__vsScroll = setInterval(function(){
            var doc = document.documentElement;
            var h = doc ? doc.scrollHeight : 0;
            var atBottom = (window.innerHeight + window.scrollY) >= (h - 4);
            if (h === lastHeight && atBottom) {
              stuckCount++;
            } else {
              stuckCount = 0;
            }
            lastHeight = h;
            steps++;
            if (steps >= maxSteps || stuckCount >= 5) {
              clearInterval(window.__vsScroll);
              window.__vsScroll = null;
              window.__vsScrollState = 'stopped';
              try {
                var br = window.VidSaveBridge;
                if (br && typeof br.postMessage === 'function') {
                  br.postMessage(JSON.stringify({type:'scrollStopped'}));
                }
              } catch(e){}
              return;
            }
            window.scrollTo(0, h);
          }, 1400);
        })();
    """.trimIndent()

    private val stopScrollJs: String = """
        (function(){
          if (window.__vsScroll) { clearInterval(window.__vsScroll); window.__vsScroll = null; }
          window.__vsScrollState = 'stopped';
        })();
    """.trimIndent()

    private val scrollStatusPoller = object : Runnable {
        override fun run() {
            if (!autoScrolling || webViewDestroyed || isFinishing || isDestroyed) return
            runCatching {
                b.webView.evaluateJavascript("(function(){ return window.__vsScrollState || ''; })()") { raw ->
                    if (raw == "\"stopped\"") {
                        resetAutoScrollUi()
                    } else if (autoScrolling && !webViewDestroyed && !isFinishing && !isDestroyed) {
                        handler.postDelayed(this, 1500)
                    }
                }
            }
        }
    }

    private fun scheduleScrollStatusPoll() {
        handler.removeCallbacks(scrollStatusPoller)
        if (autoScrolling && !webViewDestroyed && !isFinishing && !isDestroyed) {
            handler.postDelayed(scrollStatusPoller, 1500)
        }
    }

    private fun resetAutoScrollUi() {
        handler.removeCallbacks(scrollStatusPoller)
        if (autoScrolling) {
            autoScrolling = false
            b.btnAutoScroll.text = "自动滚动"
        }
    }

    private fun handleWebMessage(raw: String?, pageUrl: String) {
        if (raw.isNullOrBlank() || raw.length > MAX_PAYLOAD + 1024) return
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "payload" -> handlePayload(obj.optString("text", ""), pageUrl)
            "scrollStopped" -> handleScrollStopped()
        }
    }

    private fun handlePayload(text: String?, pageUrl: String?) {
        if (!isAllowedXHost(pageUrl)) return
        if (text.isNullOrBlank() || text.length > MAX_PAYLOAD) return
        runOnParser {
            val hits = runCatching { VideoJson.extract(text) }.getOrDefault(emptyList())
            if (hits.isEmpty()) return@runOnParser

            var added = 0
            synchronized(found) {
                for (h in hits) {
                    if (found.size >= MAX_ITEMS) break
                    if (!isPublicHttpUrl(h.url)) continue
                    if (found.containsKey(h.url)) continue
                    found[h.url] = Found(
                        url = h.url,
                        priority = 1000 + h.bitrate / 1000,
                        fromApi = true,
                        summary = describe(h.url, true),
                        referer = pageUrl
                    )
                    added++
                }
            }
            if (added > 0) scheduleRefresh()
        }
    }

    private fun handleScrollStopped() {
        handler.post {
            if (isFinishing || isDestroyed) return@post
            resetAutoScrollUi()
        }
    }

    // ------------------------------------------------------------------ 嗅探收集

    private fun consider(url: String, fromApi: Boolean, referer: String?) {
        if (!isPublicHttpUrl(url)) return
        if (WebViewExtractor.isStaticNonMedia(url)) return
        val p = WebViewExtractor.mediaScore(url)
        if (p < 50) return

        synchronized(found) {
            if (found.containsKey(url)) return
            if (found.size >= MAX_ITEMS) return
            found[url] = Found(url, p, fromApi, describe(url, fromApi), referer)
        }
        scheduleRefresh()
    }

    private fun scheduleRefresh() {
        if (!uiScheduled.compareAndSet(false, true)) return
        handler.postDelayed({
            uiScheduled.set(false)
            if (isFinishing || isDestroyed) return@postDelayed
            rebuildList()
        }, 400)
    }

    private fun rebuildList() {
        val snapshot = synchronized(found) { ArrayList(found.values) }
        snapshot.sortWith(compareByDescending<Found> { it.priority }.thenBy { it.url })
        val items = snapshot

        val apiCount = items.count { it.fromApi }
        val header = when {
            items.isEmpty() -> getString(R.string.sniff_idle)
            apiCount > 0 -> "共 ${items.size} 个（接口解析 $apiCount）"
            else -> "抓到 ${items.size} 个地址"
        }
        if (b.tvFound.text != header) b.tvFound.text = header

        val existingCount = b.mediaList.childCount
        // 复用已创建的列表行 View 与点击绑定，避免每次刷新重复构造 URI 与 200 个闭包
        items.forEachIndexed { idx, item ->
            val row: LinearLayout
            val title: TextView
            val btn: MaterialButton
            val bind: RowBind
            if (idx < existingCount) {
                row = b.mediaList.getChildAt(idx) as LinearLayout
                title = row.getChildAt(0) as TextView
                btn = row.getChildAt(1) as MaterialButton
                bind = btn.tag as RowBind
            } else {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(5), 0, dp(5))
                }
                title = TextView(this).apply {
                    textSize = 11.5f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                bind = RowBind()
                btn = MaterialButton(this).apply {
                    text = "下载"
                    textSize = 11f
                    minWidth = 0
                    minimumWidth = 0
                    insetTop = 0
                    insetBottom = 0
                    setPadding(dp(14), 0, dp(14), 0)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)
                    )
                    tag = bind
                    setOnClickListener {
                        if (bind.url.isNotEmpty()) download(bind.url, bind.referer)
                    }
                }
                row.addView(title)
                row.addView(btn)
                b.mediaList.addView(row)
            }
            bind.url = item.url
            bind.referer = item.referer
            val label = "${idx + 1}. ${item.summary}"
            if (title.text != label) title.text = label
        }
        if (existingCount > items.size) {
            b.mediaList.removeViews(items.size, existingCount - items.size)
        }
    }

    private fun describe(url: String, fromApi: Boolean): String {
        val host = runCatching { URI(url).host }.getOrNull() ?: ""
        val path = url.substringBefore('?')
        val kind = when {
            path.endsWith(".m3u8") -> "HLS"
            path.endsWith(".mpd") -> "DASH"
            path.endsWith(".webm") -> "WEBM"
            else -> "MP4"
        }
        val tail = path.substringAfterLast('/').take(34)
        val tag = if (fromApi) "接口" else "请求"
        return "$kind·$tag · $host\n$tail"
    }

    // ------------------------------------------------------------------ 批量抓号

    private fun bulkDialog() {
        val onSurface = MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorOnSurface,
            0xFF1F2937.toInt()
        )
        val input = EditText(this).apply {
            hint = "@用户名，或 x.com/用户名"
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(onSurface)
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("抓某个账号的历史视频")
            .setMessage(
                "会打开这个人的「媒体」页并自动往下滚，边滚边从接口里解析视频直链。\n\n" +
                    "前提：这个 WebView 里已经登录 X。没登录只能看到一点点。\n" +
                    "滚够之后点「停止滚动」，再点「全部下载」。"
            )
            .setView(wrap)
            .setPositiveButton("开始") { _, _ ->
                val target = toMediaUrl(input.text?.toString().orEmpty())
                if (target == null) {
                    toast("格式不对，填 @用户名 或者 x.com/用户名")
                    return@setPositiveButton
                }
                startBulk(target)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toMediaUrl(input: String): String? {
        var s = input.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("@")) s = s.substring(1)

        if (HANDLE_RE.matches(s)) {
            return "https://x.com/$s/media"
        }

        val withScheme = when {
            s.startsWith("http://", ignoreCase = true) -> MainActivity.upgradeHttpToHttps(s)
            s.startsWith("https://", ignoreCase = true) -> s
            s.contains(".") && !s.contains(" ") -> "https://$s"
            else -> return null
        }
        if (!isAllowedXHost(withScheme)) return null
        val base = withScheme.substringBefore('?').substringBefore('#').trimEnd('/')
        if (base.endsWith("/media") || base.contains("/media/")) return base
        return "$base/media"
    }

    private fun startBulk(url: String) {
        if (isFinishing || isDestroyed) return
        if (webViewDestroyed) {
            toast("浏览器渲染进程已退出，请重新打开嗅探页")
            return
        }
        found.clear()
        rebuildList()
        b.tvFound.text = "开始抓取：$url"
        openUrl(url)
        if (!autoScrolling) toggleAutoScroll()
        toast("开始滚动，边滚边解析")
    }

    private fun toggleAutoScroll() {
        if (webViewDestroyed) {
            toast("浏览器渲染进程已退出，请重新打开嗅探页")
            return
        }
        autoScrolling = !autoScrolling
        b.btnAutoScroll.text = if (autoScrolling) "停止滚动" else "自动滚动"
        if (autoScrolling) {
            if (isAllowedXHost(currentPageUrl)) {
                injectHook()
            } else {
                runCatching { b.webView.evaluateJavascript(scrollJs, null) }
                scheduleScrollStatusPoll()
            }
            toast("开始自动往下滚")
        } else {
            handler.removeCallbacks(scrollStatusPoller)
            runCatching { b.webView.evaluateJavascript(stopScrollJs, null) }
            toast("已停止滚动")
        }
    }

    // ------------------------------------------------------------------ 下载

    private fun shouldUseCookies(
        url: String,
        referer: String?,
        cookieCache: MutableMap<String, Boolean>? = null
    ): Boolean {
        if (isAllowedXHost(url) || isAllowedXHost(referer)) {
            return true
        }
        if (LinkParser.kindOf(url) == LinkParser.Kind.X ||
            (referer != null && LinkParser.kindOf(referer) == LinkParser.Kind.X)
        ) {
            return true
        }
        if (!LinkParser.isDirectMedia(url)) return false
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return false
        val candidates = listOfNotNull(url, referer).distinct()
        return candidates.any { candidate ->
            val cacheKey = runCatching {
                val uri = URI(candidate)
                val scheme = uri.scheme?.lowercase(Locale.ROOT)
                val host = uri.host?.lowercase(Locale.ROOT)
                if (!scheme.isNullOrBlank() && !host.isNullOrBlank()) "$scheme://$host" else candidate
            }.getOrDefault(candidate)
            cookieCache?.get(cacheKey) ?: run {
                val hasCookie = !runCatching { cm.getCookie(candidate) }.getOrNull().isNullOrBlank()
                cookieCache?.put(cacheKey, hasCookie)
                hasCookie
            }
        }
    }

    private fun download(url: String, referer: String?) {
        HistoryStore.record(
            context = this,
            url = url,
            title = HistoryStore.tailOf(url),
            pageUrl = referer.orEmpty(),
            kind = HistoryStore.kindOfUrl(url),
            host = HistoryStore.hostOf(url)
        )
        DownloadService.start(
            context = this,
            url = url,
            referer = referer,
            useCookies = shouldUseCookies(url, referer),
            hint = url.take(90)
        )
        toast("已加入队列")
    }

    private fun downloadAll() {
        val items = synchronized(found) { found.values.toList() }
        if (items.isEmpty()) {
            toast("还没抓到东西。先滚一滚，或者点开视频播一下。")
            return
        }
        HistoryStore.recordMany(
            context = this,
            entries = items.map { item ->
                HistoryStore.Item(
                    url = item.url,
                    title = HistoryStore.tailOf(item.url),
                    pageUrl = item.referer.orEmpty(),
                    kind = HistoryStore.kindOfUrl(item.url),
                    host = HistoryStore.hostOf(item.url),
                    foundAt = System.currentTimeMillis(),
                    status = HistoryStore.STATUS_NEW,
                    fileName = "",
                    sizeBytes = 0L,
                    vaulted = false
                )
            }
        )
        val cookieCache = HashMap<String, Boolean>()
        DownloadService.startBatch(
            this,
            items.map { item ->
                DownloadService.BatchItem(
                    url = item.url,
                    referer = item.referer,
                    useCookies = shouldUseCookies(item.url, item.referer, cookieCache),
                    hint = item.url.take(90)
                )
            }
        )
        toast("已排队 ${items.size} 个，回主页看进度")
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
}
