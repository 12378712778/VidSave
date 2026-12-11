package com.vidsave.app

import com.vidsave.app.util.EdgeToEdgeHelper

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.vidsave.app.databinding.ActivitySniffBinding
import com.vidsave.app.util.CookieStore
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.LinkParser
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.VideoJson
import java.net.URI
import java.util.Collections
import java.util.concurrent.Executors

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
        private const val MAX_ITEMS = 200
        private const val MAX_PAYLOAD = 3_000_000
        /** 主页输入框里已经粘了链接时，直接带过来打开，省得再输一遍 */
        const val EXTRA_START_URL = "start_url"
        private val HANDLE_RE = Regex("^[A-Za-z0-9_]{1,15}$")
    }

    private lateinit var b: ActivitySniffBinding
    private val handler = Handler(Looper.getMainLooper())
    private val parser = Executors.newSingleThreadExecutor()

    private class Found(
        val url: String,
        val priority: Int,
        val fromApi: Boolean,
        val summary: String
    )

    private class RowBind(var url: String = "", var referer: String? = null)

    private val found = Collections.synchronizedMap(LinkedHashMap<String, Found>())
    private val persisted = HashSet<String>()
    private var uiScheduled = false
    private var desktopUa = false
    private var autoScrolling = false
    private var cookiesSynced = false

    private val mobileUa =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private val desktopUaString =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    // ------------------------------------------------------------------ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySniffBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applySystemBarPadding(b.root)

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

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        parser.shutdownNow()
        runCatching {
            b.webView.loadUrl("about:blank")
            b.webView.stopLoading()
            b.webView.destroy()
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = b.webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.loadsImagesAutomatically = true
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.userAgentString = if (desktopUa) desktopUaString else mobileUa

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(b.webView, true)
        }

        b.webView.addJavascriptInterface(Bridge(), "VidSaveBridge")

        b.webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val u = request?.url?.toString()
                if (!u.isNullOrBlank()) {
                    // 顺手学习 X 最新的 GraphQL queryId（TweetResultByRestId），供直连快通道使用
                    Prefs.captureXGraphqlQueryId(this@SniffActivity, u)
                    consider(u, fromApi = false)
                }
                return null
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectHook()
                syncCookies(url)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                // 拦掉 tg: / intent: / twitter: 等唤起 App 协议，防止 t.me 自动跳转把页面炸成 ERR_UNKNOWN_URL_SCHEME
                val scheme = request?.url?.scheme?.lowercase()
                return scheme != null && scheme != "http" && scheme != "https"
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
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            raw.contains(".") && !raw.contains(" ") -> "https://$raw"
            else -> "https://www.google.com/search?q=" + android.net.Uri.encode(raw)
        }
        b.etUrl.setText(url)
        b.etUrl.clearFocus()
        b.webView.loadUrl(url)
    }

    private fun toggleUa() {
        desktopUa = !desktopUa
        b.webView.settings.userAgentString = if (desktopUa) desktopUaString else mobileUa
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
        if (url.isNullOrBlank()) return
        if (!url.contains("x.com") && !url.contains("twitter.com")) return

        val appCtx = applicationContext
        parser.execute {
            runCatching {
                val r = CookieStore.exportFromWebView(appCtx, CookieStore.X_URLS)
                if (r.hasAuthToken && !cookiesSynced) {
                    cookiesSynced = true
                    handler.post { toast("已同步 X 登录态，主页粘链接也能下了") }
                }
            }
        }
    }

    private fun injectHook() {
        runCatching { b.webView.evaluateJavascript(hookJs, null) }
        if (autoScrolling) runCatching { b.webView.evaluateJavascript(scrollJs, null) }
    }

    private val hookJs: String = """
        (function(){
          if (window.__vsHooked) return;
          window.__vsHooked = true;
          function report(t){
            try { if (t && t.length < 3000000 && t.indexOf('video_info') >= 0) window.VidSaveBridge.onPayload(t); } catch(e){}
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
          window.__vsScroll = setInterval(function(){
            window.scrollTo(0, document.documentElement.scrollHeight);
          }, 1400);
        })();
    """.trimIndent()

    private val stopScrollJs: String = """
        (function(){
          if (window.__vsScroll) { clearInterval(window.__vsScroll); window.__vsScroll = null; }
        })();
    """.trimIndent()

    private inner class Bridge {
        @JavascriptInterface
        fun onPayload(text: String?) {
            if (text.isNullOrBlank() || text.length > MAX_PAYLOAD) return
            parser.execute {
                val hits = runCatching { VideoJson.extract(text) }.getOrDefault(emptyList())
                if (hits.isEmpty()) return@execute

                var added = 0
                synchronized(found) {
                    for (h in hits) {
                        if (found.size >= MAX_ITEMS) break
                        if (found.containsKey(h.url)) continue
                        found[h.url] = Found(h.url, 1000 + h.bitrate / 1000, fromApi = true, summary = describe(h.url, true))
                        added++
                    }
                }
                if (added > 0) scheduleRefresh()
            }
        }
    }

    // ------------------------------------------------------------------ 嗅探收集

    private fun consider(url: String, fromApi: Boolean) {
        // 按扩展名过滤只对老式站有效：带签名的播放列表常常没有 .m3u8 后缀
        val l = url.lowercase()
        val base = LinkParser.sniffPriority(url)
        val p = when {
            base >= 50 -> base
            l.contains("m3u8") -> 94
            l.contains("mp4") -> 92
            l.contains("/hls/") -> 88
            l.contains("playlist") || l.contains("manifest") -> 84
            else -> 0
        }
        if (p < 50) return

        synchronized(found) {
            if (found.containsKey(url)) return
            if (found.size >= MAX_ITEMS) return
            found[url] = Found(url, p, fromApi, describe(url, fromApi))
        }
        scheduleRefresh()
    }

    private fun scheduleRefresh() {
        if (uiScheduled) return
        uiScheduled = true
        handler.postDelayed({
            uiScheduled = false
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

        persistNew(items)

        val referer = b.webView.url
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
            bind.referer = referer
            val label = "${idx + 1}. ${item.summary}"
            if (title.text != label) title.text = label
        }
        if (existingCount > items.size) {
            b.mediaList.removeViews(items.size, existingCount - items.size)
        }
    }

    /** 抓到的地址落盘，X 官方不给观看记录，这里自己留一份 */
    private fun persistNew(items: List<Found>) {
        val fresh = ArrayList<HistoryStore.Item>(16)
        for (it in items) {
            if (!persisted.add(it.url)) continue
            fresh += HistoryStore.Item(
                url = it.url,
                title = HistoryStore.tailOf(it.url),
                pageUrl = b.webView.url.orEmpty(),
                kind = HistoryStore.kindOfUrl(it.url),
                host = HistoryStore.hostOf(it.url),
                foundAt = System.currentTimeMillis(),
                status = HistoryStore.STATUS_NEW,
                fileName = "",
                sizeBytes = 0L
            )
            if (fresh.size >= 40) break
        }
        if (fresh.isEmpty()) return
        val appCtx = applicationContext
        parser.execute { runCatching { HistoryStore.recordMany(appCtx, fresh) } }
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
        val input = EditText(this).apply {
            hint = "@用户名，或 x.com/用户名"
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(resources.getColor(android.R.color.tab_indicator_text, theme))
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

        if (s.startsWith("http")) {
            val base = s.substringBefore('?').trimEnd('/')
            if (base.contains("/media")) return base
            return "$base/media"
        }
        if (HANDLE_RE.matches(s)) {
            return "https://x.com/$s/media"
        }
        return null
    }

    private fun startBulk(url: String) {
        found.clear()
        rebuildList()
        appendFound("开始抓取：$url")
        openUrl(url)
        if (!autoScrolling) toggleAutoScroll()
        toast("开始滚动，边滚边解析")
    }

    private fun appendFound(text: String) {
        b.tvFound.text = text
    }

    private fun toggleAutoScroll() {
        autoScrolling = !autoScrolling
        b.btnAutoScroll.text = if (autoScrolling) "停止滚动" else "自动滚动"
        if (autoScrolling) {
            injectHook()
            runCatching { b.webView.evaluateJavascript(scrollJs, null) }
            toast("开始自动往下滚")
        } else {
            runCatching { b.webView.evaluateJavascript(stopScrollJs, null) }
            toast("已停止滚动")
        }
    }

    // ------------------------------------------------------------------ 下载

    private fun download(url: String, referer: String?) {
        DownloadService.start(
            context = this,
            url = url,
            referer = referer,
            useCookies = false,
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
        val referer = b.webView.url
        DownloadService.startBatch(
            this,
            items.map { item ->
                DownloadService.Companion.BatchItem(
                    url = item.url,
                    referer = referer,
                    useCookies = false,
                    hint = item.url.take(90)
                )
            }
        )
        toast("已排队 ${items.size} 个，回主页看进度")
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
}
