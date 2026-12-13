package com.vidsave.app

import android.annotation.SuppressLint
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.vidsave.app.databinding.ActivityCookieBinding
import com.vidsave.app.util.CookieStore
import com.vidsave.app.util.EdgeToEdgeHelper
import com.vidsave.app.util.LinkParser
import com.vidsave.app.util.NetClient
import com.vidsave.app.util.WebViewExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.Locale

/**
 * 在应用内登录 X，然后把 cookie 加密保存供 yt-dlp 使用。
 * 也支持从桌面浏览器复制一串 cookie 直接粘进来。
 */
class CookieActivity : AppCompatActivity() {

    companion object {
        internal fun isAllowedLoginUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
            return LinkParser.isOfficialXOrTwitterHost(host) ||
                host == "accounts.google.com" ||
                host == "appleid.apple.com" ||
                host == "arkoselabs.com" || host.endsWith(".arkoselabs.com") ||
                host == "funcaptcha.com" || host.endsWith(".funcaptcha.com")
        }
    }

    private lateinit var b: ActivityCookieBinding
    private var webViewDestroyed = false
    private var pasteCookieDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityCookieBinding.inflate(layoutInflater)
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

        b.btnExport.setOnClickListener { export() }
        b.btnClear.setOnClickListener { clear() }
        b.btnPaste.setOnClickListener { pasteDialog() }
        b.btnDone.setOnClickListener { finish() }

        setupWebView()
        refreshStatus()
        b.webView.loadUrl("https://x.com/i/flow/login")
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
        runCatching { pasteCookieDialog?.dismiss() }
        pasteCookieDialog = null
        if (!webViewDestroyed) {
            webViewDestroyed = true
            WebViewExtractor.destroyWebViewSafely(b.webView)
        }
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = b.webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.userAgentString = NetClient.MOBILE_UA
        s.loadsImagesAutomatically = true

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(b.webView, true)
        }

        b.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val target = request?.url?.toString()
                return !isAllowedLoginUrl(target)
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                if (!webViewDestroyed) {
                    webViewDestroyed = true
                    WebViewExtractor.destroyWebViewSafely(view ?: b.webView)
                    if (!isFinishing && !isDestroyed) {
                        showStatus("浏览器渲染进程异常退出，请返回后重新打开此页面")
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

    private fun export() {
        val appCtx = applicationContext
        lifecycleScope.launch {
            val r = runCatching {
                withContext(Dispatchers.IO) {
                    CookieStore.exportFromWebView(appCtx, CookieStore.X_URLS)
                }
            }.getOrElse {
                val msg = "Cookie 加密保存失败：${it.message ?: "设备密钥库不可用"}"
                showStatus(msg)
                refreshStatus(msg)
                return@launch
            }
            val msg = when {
                r.count == 0 ->
                    "一条 cookie 都没拿到。先在上面把 X 登录完，等页面加载出来再点导出。"

                !r.hasAuthToken ->
                    "导出了 ${r.count} 条，但里面没有 auth_token。" +
                        "说明登录态没取到，试试退出登录重新登，或者用「粘贴」手动导入。"

                else ->
                    "已导出 ${r.count} 条 cookie（含登录态），可以回去下载了。"
            }
            showStatus(msg)
            refreshStatus(msg)
        }
    }

    private fun clear() {
        val appCtx = applicationContext
        runCatching { WebStorage.getInstance().deleteAllData() }
        if (!webViewDestroyed) {
            runCatching {
                b.webView.stopLoading()
                b.webView.clearCache(true)
                b.webView.clearHistory()
                b.webView.clearFormData()
                b.webView.loadUrl("about:blank")
            }
        }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                CookieStore.clear(appCtx)
            }
            if (!isFinishing && !isDestroyed && !webViewDestroyed) {
                runCatching { b.webView.loadUrl("https://x.com/i/flow/login") }
            }
            refreshStatus()
            toast("已清空")
        }
    }

    private fun pasteDialog() {
        if (isFinishing || isDestroyed) return
        runCatching { pasteCookieDialog?.dismiss() }
        pasteCookieDialog = null
        val onSurface = MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorOnSurface,
            0xFF1F2937.toInt()
        )
        val input = EditText(this).apply {
            hint = "auth_token=xxx; ct0=yyy; twid=u%3D123"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 5
            setTextColor(onSurface)
        }

        val wrap = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("粘贴 cookie")
            .setMessage("从浏览器开发者工具里复制 Cookie 请求头的值，或整份 cookies.txt 内容。")
            .setView(wrap)
            .setPositiveButton("导入") { _, _ ->
                val raw = input.text?.toString().orEmpty()
                val appCtx = applicationContext
                lifecycleScope.launch {
                    val r = runCatching {
                        withContext(Dispatchers.IO) {
                            CookieStore.importFromText(appCtx, raw)
                        }
                    }.getOrElse {
                        val msg = "Cookie 加密保存失败：${it.message ?: "设备密钥库不可用"}"
                        showStatus(msg)
                        refreshStatus(msg)
                        return@launch
                    }
                    val msg = if (r.count == 0) {
                        "没解析出有效 cookie，格式大概是 name=value; name2=value2"
                    } else {
                        "已导入 ${r.count} 条" +
                            if (r.hasAuthToken) "（含登录态）" else "（没有 auth_token，多半不够用）"
                    }
                    showStatus(msg)
                    refreshStatus(msg)
                }
            }
            .setNegativeButton("取消", null)
            .create()
            .also { dialog ->
                dialog.setOnDismissListener {
                    if (pasteCookieDialog === dialog) pasteCookieDialog = null
                }
                pasteCookieDialog = dialog
                dialog.show()
            }
    }

    private fun refreshStatus(overrideHint: String? = null) {
        val appCtx = applicationContext
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) {
                CookieStore.summary(appCtx)
            }
            val hint = overrideHint?.takeIf { it.isNotBlank() }
            b.tvStatus.text = if (hint != null) {
                "当前：$summary · $hint"
            } else {
                "当前：$summary　登录完点「导出登录状态」。"
            }
        }
    }

    private fun showStatus(msg: String) {
        b.tvStatus.text = msg
        toast(msg)
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
