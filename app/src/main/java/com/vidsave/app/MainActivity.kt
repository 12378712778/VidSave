package com.vidsave.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.vidsave.app.databinding.ActivityMainBinding
import com.vidsave.app.util.WindowSniffer
import com.vidsave.app.util.CookieStore
import com.vidsave.app.util.CrashLog
import com.vidsave.app.util.LinkParser
import com.vidsave.app.util.TelegramChannel
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.VaultAuth
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val logLines = ArrayDeque<String>()
    private var logFlushScheduled = false
    private val flushLogRunnable = Runnable {
        logFlushScheduled = false
        b.tvLog.text = logLines.joinToString("\n")
        b.scrollLog.post { b.scrollLog.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 2.0.3 起默认直下私密空间，老用户强制对齐一次
        Prefs.migrateToDirectVault(this)

        b.btnDownload.setOnClickListener { startDownload() }
        b.btnSniff.setOnClickListener {
            val i = Intent(this, SniffActivity::class.java)
            // 输入框里已经有链接就直接带过去打开，手动点一下播放就能抓
            LinkParser.firstUrl(b.etUrl.text?.toString())?.let { u ->
                i.putExtra(SniffActivity.EXTRA_START_URL, u)
            }
            startActivity(i)
        }
        b.tvVault.setOnClickListener {
            startActivity(Intent(this, VaultActivity::class.java))
        }
        b.tvHistory.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }
        b.tvCookie.setOnClickListener {
            startActivity(Intent(this, CookieActivity::class.java))
        }

        b.swVault.isChecked = Prefs.saveToVault(this)
        b.swVault.setOnCheckedChangeListener { _, checked ->
            Prefs.setSaveToVault(this, checked)
            if (checked) {
                if (!VaultAuth.isConfigured(this)) {
                    appendLog("还没设私密空间密码 —— 先去设一个，否则仍然存到下载目录")
                    startActivity(Intent(this, VaultActivity::class.java))
                } else {
                    appendLog("下载完成后会加密收进私密空间")
                }
            } else {
                appendLog("下载改回存到 下载/VidSave")
            }
        }
        b.tvClear.setOnClickListener {
            b.tvLog.removeCallbacks(flushLogRunnable)
            logFlushScheduled = false
            logLines.clear()
            b.tvLog.text = ""
        }
        b.tvCancel.setOnClickListener {
            DownloadService.cancel(this)
            appendLog("已请求取消…")
        }
        b.tvLog.setOnLongClickListener { true }

        bindEngineState()
        bindDownloadEvents()
        refreshCookieLabel()
        handleIncoming(intent)
        askPermissions()

        appendLog("就绪。粘链接 → 下载；或者点「浏览器嗅探」进网页里抓。")

        // 上次要是崩过，把栈摆出来 —— 闪退不留痕迹是最难查的
        CrashLog.take(this)?.let { text ->
            appendLog("❗ 上次崩溃了，完整栈如下：")
            text.lines()
                .filter { it.isNotBlank() }
                .forEach { appendLog("   " + it) }
        }

        // 开关开着却还没设门禁 —— 能用，但没有身份验证，说清楚
        if (Prefs.saveToVault(this) && !VaultAuth.isConfigured(this)) {
            appendLog("私密空间已启用，但还没设密码 —— 进去不用验证。想加锁点「🔒 私密」右上角「设密码」。")
        }
    }

    override fun onResume() {
        super.onResume()
        // 抓流用的 WebView 需要挂在一个可见窗口上，否则页面会被当成 hidden
        WindowSniffer.attach(this)
        refreshCookieLabel()
    }

    override fun onPause() {
        WindowSniffer.detach(this)
        super.onPause()
    }

    override fun onDestroy() {
        b.tvLog.removeCallbacks(flushLogRunnable)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    // ------------------------------------------------------------------ 权限

    private fun askPermissions() {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        if (need.isNotEmpty()) {
            runCatching { requestPermissions(need.toTypedArray(), 1001) }
        }
    }

    // ------------------------------------------------------------------ 外部链接

    private fun handleIncoming(intent: Intent?) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return

        val url = LinkParser.firstUrl(text) ?: return
        b.etUrl.setText(url)
        appendLog("从外部收到链接：$url")
    }

    // ------------------------------------------------------------------ 主操作

    private fun startDownload() {
        val raw = b.etUrl.text?.toString().orEmpty()
        val url = LinkParser.firstUrl(raw)
        if (url.isNullOrBlank()) {
            toast("先粘一个链接进来")
            return
        }

        val kind = LinkParser.kindOf(url)
        appendLog("识别为 ${LinkParser.label(kind)}")

        if (kind == LinkParser.Kind.TELEGRAM) {
            if (TelegramChannel.channelOf(url) != null) {
                appendLog("Telegram 频道：会把最近的帖子列出来，带视频的逐条排队下载（只支持公开频道）")
            } else {
                appendLog("Telegram 单条帖子：交给 yt-dlp 的 telegram:embed（只支持公开帖）")
            }
        }

        val useCookies = kind == LinkParser.Kind.X
        if (useCookies && !CookieStore.exists(this)) {
            appendLog("提示：X 现在大多要登录态才给高清，建议先点下方 Cookies 导一次")
        }

        DownloadService.start(
            context = this,
            url = url,
            useCookies = useCookies,
            hint = url
        )
        appendLog(
            if (DownloadService.isBusy()) "已在队列里排队…" else "已交给下载服务…"
        )
    }

    // ------------------------------------------------------------------ 状态绑定

    private fun bindEngineState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                App.instance.engineState.collect { st ->
                    b.tvEngine.text = when {
                        st == null -> "引擎初始化中…"
                        st.startsWith("ERR") -> "引擎异常"
                        st.isBlank() -> "引擎就绪"
                        else -> "yt-dlp ${st.take(26)}"
                    }
                }
            }
        }
    }

    private fun bindDownloadEvents() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadService.events.collect { e ->
                    when (e) {
                        is DownloadService.Event.Log -> appendLog(e.text)

                        is DownloadService.Event.Progress -> {
                            b.progressBox.visibility = View.VISIBLE
                            if (e.percent >= 0f) {
                                b.pbProgress.isIndeterminate = false
                                b.pbProgress.progress = e.percent.toInt().coerceIn(0, 100)
                                b.tvPercent.text = "${e.percent.toInt()}%"
                            } else {
                                // 有些下载器只给文字不给百分比，那就显示滚动条 + 原文
                                b.pbProgress.isIndeterminate = true
                                b.tvPercent.text = "···"
                            }
                            b.tvProgressDetail.text = e.detail
                        }

                        is DownloadService.Event.Done -> {
                            b.progressBox.visibility = View.GONE
                            appendLog(
                                if (e.vaulted) "🔒 已加密存入私密空间：${e.fileName}"
                                else "✅ 完成：${e.fileName}"
                            )
                            toast(if (e.vaulted) "已加密存入私密空间" else "已存到 下载/VidSave")
                        }

                        is DownloadService.Event.Failed -> {
                            b.progressBox.visibility = View.GONE
                            appendLog("❌ ${e.message}")
                        }

                        is DownloadService.Event.Queued -> {
                            appendLog("已排队，前面还有 ${e.remaining} 个")
                            b.progressBox.visibility = View.VISIBLE
                            b.pbProgress.isIndeterminate = true
                            b.tvPercent.text = "···"
                            b.tvProgressDetail.text = "排队中，前面还有 ${e.remaining} 个"
                        }

                        DownloadService.Event.Finished -> {
                            b.progressBox.visibility = View.GONE
                            appendLog("队列跑完了")
                        }
                    }
                }
            }
        }
    }

    private fun refreshCookieLabel() {
        b.tvCookie.text = "Cookies：${CookieStore.summary(this)}"
    }

    // ------------------------------------------------------------------ 日志

    private fun appendLog(line: String) {
        val stamp = timeFmt.format(Date())
        logLines.addLast("[$stamp] $line")
        while (logLines.size > 400) logLines.removeFirst()
        // 合并短时间内的连续日志重绘，避免高频日志反复拼接 400 行字符串触发全量 TextView 排版
        if (!logFlushScheduled) {
            logFlushScheduled = true
            b.tvLog.postDelayed(flushLogRunnable, 50L)
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }
}
