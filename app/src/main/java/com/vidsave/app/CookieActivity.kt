package com.vidsave.app

import com.vidsave.app.util.EdgeToEdgeHelper

import android.annotation.SuppressLint
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.vidsave.app.databinding.ActivityCookieBinding
import com.vidsave.app.util.CookieStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 在应用内登录 X，然后把 cookie 存成 yt-dlp 认的 cookies.txt。
 * 也支持从桌面浏览器复制一串 cookie 直接粘进来。
 */
class CookieActivity : AppCompatActivity() {

    private lateinit var b: ActivityCookieBinding

    private val mobileUa =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityCookieBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applySystemBarPadding(b.root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (b.webView.canGoBack()) {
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

    override fun onDestroy() {
        runCatching {
            val wv = b.webView
            wv.stopLoading()
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = b.webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.userAgentString = mobileUa
        s.loadsImagesAutomatically = true

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(b.webView, true)
        }

        b.webView.webViewClient = WebViewClient()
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
            val r = withContext(Dispatchers.IO) {
                CookieStore.exportFromWebView(appCtx, CookieStore.X_URLS)
            }
            when {
                r.count == 0 -> {
                    warn("一条 cookie 都没拿到。先在上面把 X 登录完，等页面加载出来再点导出。")
                }

                !r.hasAuthToken -> {
                    warn(
                        "导出了 ${r.count} 条，但里面没有 auth_token。" +
                            "说明登录态没取到，试试退出登录重新登，或者用「粘贴」手动导入。"
                    )
                }

                else -> {
                    ok("已导出 ${r.count} 条 cookie（含登录态），可以回去下载了。")
                }
            }
            refreshStatus()
        }
    }

    private fun clear() {
        val appCtx = applicationContext
        runCatching { b.webView.clearCache(true) }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                CookieStore.clear(appCtx)
            }
            refreshStatus()
            toast("已清空")
        }
    }

    private fun pasteDialog() {
        val input = EditText(this).apply {
            hint = "auth_token=xxx; ct0=yyy; twid=u%3D123"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 5
            setTextColor(resources.getColor(android.R.color.tab_indicator_text, theme))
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
                    val r = withContext(Dispatchers.IO) {
                        CookieStore.importFromText(appCtx, raw)
                    }
                    if (r.count == 0) {
                        warn("没解析出有效 cookie，格式大概是 name=value; name2=value2")
                    } else {
                        ok(
                            "已导入 ${r.count} 条" +
                                if (r.hasAuthToken) "（含登录态）" else "（没有 auth_token，多半不够用）"
                        )
                    }
                    refreshStatus()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshStatus() {
        val appCtx = applicationContext
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) {
                CookieStore.summary(appCtx)
            }
            b.tvStatus.text = "当前：$summary　登录完点「导出登录状态」。"
        }
    }

    private fun ok(msg: String) {
        b.tvStatus.text = msg
        toast(msg)
    }

    private fun warn(msg: String) {
        b.tvStatus.text = msg
        toast(msg)
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
