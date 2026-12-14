package com.vidsave.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.vidsave.app.databinding.ActivityMainBinding
import com.vidsave.app.databinding.ItemQueueBinding
import com.vidsave.app.util.CookieStore
import com.vidsave.app.util.CrashLog
import com.vidsave.app.util.DomainTrustStore
import com.vidsave.app.util.DownloadQueue
import com.vidsave.app.util.EdgeToEdgeHelper
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.LinkParser
import com.vidsave.app.util.MediaExport
import com.vidsave.app.util.MotionFx
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.TelegramChannel
import com.vidsave.app.util.VaultAuth
import com.vidsave.app.util.WindowSniffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MainActivity : AppCompatActivity() {

    companion object {
        private const val MAX_CLIPBOARD_CHARS = 100 * 1024
        private const val REQ_PERMISSIONS = 1001

        @Volatile
        private var lastHandledClipHash: String? = null

        /**
         * 判断当前进程是否运行在自动化测试环境中（如 UI Automator / Espresso / Test Harness），
         * 避免在测试流程中拉起系统原生弹窗遮挡界面。
         */
        internal fun isRunningInAutomatedTest(
            isUserTestHarness: () -> Boolean = {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    runCatching { ActivityManager.isRunningInUserTestHarness() }.getOrDefault(false)
            },
            hasInstrumentationRegistry: () -> Boolean = {
                runCatching {
                    val cls = Class.forName("androidx.test.platform.app.InstrumentationRegistry")
                    cls.getMethod("getInstrumentation").invoke(null) != null
                }.getOrDefault(false)
            }
        ): Boolean = runCatching { isUserTestHarness() }.getOrDefault(false) ||
            runCatching { hasInstrumentationRegistry() }.getOrDefault(false)

        /**
         * 决策是否应拉起系统“忽略电池优化”授权弹窗。
         * 仅在 API >= M、非自动化测试、未豁免且未提示过时调用 [markPrompted] 落盘并返回 true。
         */
        internal fun shouldRequestBatteryOptimizationExemption(
            sdkInt: Int = Build.VERSION.SDK_INT,
            isAutomatedTest: () -> Boolean = { isRunningInAutomatedTest() },
            isIgnoringBatteryOptimizations: () -> Boolean,
            alreadyPrompted: () -> Boolean,
            markPrompted: () -> Unit
        ): Boolean {
            if (sdkInt < Build.VERSION_CODES.M) return false
            if (isAutomatedTest()) return false
            if (isIgnoringBatteryOptimizations()) return false
            if (alreadyPrompted()) return false
            markPrompted()
            return true
        }

        /**
         * 对外部传入的非本机 http:// 链接默认升级为 https://，
         * 避免被 network_security_config.xml 静默阻断明文流量。
         */
        internal fun upgradeHttpToHttps(url: String): String {
            if (!url.startsWith("http://", ignoreCase = true)) return url
            val afterScheme = url.substring(7)
            val authority = afterScheme
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
            if (authority.isBlank()) return url
            val hostPort = authority.substringAfterLast('@')
            val fallbackHost = if (hostPort.startsWith("[")) {
                val end = hostPort.indexOf(']')
                if (end > 0) hostPort.substring(0, end + 1) else hostPort
            } else {
                hostPort.substringBefore(':')
            }
            val host = (runCatching { URI(url).host }.getOrNull() ?: fallbackHost)
                .trim()
                .lowercase(Locale.ROOT)
            if (host.isEmpty()) return url
            if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]") {
                return url
            }
            return "https://" + afterScheme
        }
    }

    private data class CompletedOutput(val uri: String, val mime: String)

    private lateinit var b: ActivityMainBinding
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val logLines = ArrayDeque<String>()
    private var lastSyncedLogSeq = 0L
    private var logFlushScheduled = false
    private var clipboardDialogShowing = false
    private var activeDialog: AlertDialog? = null
    private var isEnqueueing = false
    private var userToggledVault = false
    private var lastRootHeight = 0
    private var lastQueueCount = 0
    private val queueHolders = HashMap<Int, QueueRowHolder>()
    private val activeQueueIds = HashSet<Int>()
    private val doneOutputsByFileName = ConcurrentHashMap<String, CompletedOutput>()

    private val rootLayoutChangeListener = View.OnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
        val h = bottom - top
        if (h > 0 && h != lastRootHeight) {
            lastRootHeight = h
            if (lastQueueCount > 0) {
                b.root.post { updateQueueScrollHeight(lastQueueCount) }
            }
        }
    }

    private val flushLogRunnable = Runnable {
        logFlushScheduled = false
        b.tvLog.text = logLines.joinToString("\n")
        b.scrollLog.post { b.scrollLog.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applySystemBarPadding(b.root)
        b.root.addOnLayoutChangeListener(rootLayoutChangeListener)

        b.btnDownload.setOnClickListener { startDownload() }
        b.btnSniff.setOnClickListener {
            val i = Intent(this, SniffActivity::class.java)
            // 输入框里已经有链接就直接带过去打开，手动点一下播放就能抓
            LinkParser.firstUrl(b.etUrl.text?.toString())?.let { u ->
                i.putExtra(SniffActivity.EXTRA_START_URL, upgradeHttpToHttps(u))
            }
            MotionFx.launchFromView(this, b.btnSniff, i)
        }
        b.tvVault.setOnClickListener {
            MotionFx.launchFromView(this, b.tvVault, Intent(this, VaultActivity::class.java))
        }
        b.tvHistory.setOnClickListener {
            MotionFx.launchFromView(this, b.tvHistory, Intent(this, HistoryActivity::class.java))
        }
        b.tvCookie.setOnClickListener {
            MotionFx.launchFromView(this, b.tvCookie, Intent(this, CookieActivity::class.java))
        }
        b.tvQueueClearDone.setOnClickListener {
            val removed = DownloadService.queue.removeFinished()
            DownloadService.cleanupRemovedFailedTasks(this, removed)
        }

        MotionFx.attachPressScale(b.btnDownload, 0.96f)
        MotionFx.attachPressScale(b.btnSniff, 0.96f)
        MotionFx.attachPressScale(b.tvVault, 0.95f)
        MotionFx.attachPressScale(b.tvHistory, 0.95f)
        MotionFx.attachPressScale(b.tvCancel, 0.95f)
        MotionFx.attachPressScale(b.tvClear, 0.95f)

        b.tvClear.setOnClickListener {
            b.tvLog.removeCallbacks(flushLogRunnable)
            logFlushScheduled = false
            logLines.clear()
            DownloadService.clearLogs()
            b.tvLog.text = ""
        }
        b.tvCancel.setOnClickListener {
            DownloadService.cancel(this)
            appendLog("已请求取消…")
        }
        b.tvLog.setOnLongClickListener { true }

        bindDownloadEvents()
        bindQueue()
        if (savedInstanceState == null) {
            handleIncoming(intent)
        }
        askPermissions()

        appendLog("就绪")

        val vaultSwitchListener = CompoundButton.OnCheckedChangeListener { _, checked ->
            userToggledVault = true
            lifecycleScope.launch {
                val configured = withContext(Dispatchers.IO) {
                    Prefs.setSaveToVault(this@MainActivity, checked)
                    if (checked) VaultAuth.isConfigured(this@MainActivity) else true
                }
                if (isFinishing || isDestroyed) return@launch
                if (checked) {
                    if (!configured) {
                        appendLog("还没设置私密空间密码 —— 建议立即设置密码加锁")
                        showVaultSetPasswordDialog()
                    } else {
                        appendLog("下载完成后会加密收进私密空间")
                    }
                } else {
                    appendLog("下载改回存到 下载/VidSave")
                }
            }
        }
        b.swVault.setOnCheckedChangeListener(vaultSwitchListener)

        // 冷启动主线程零阻塞：偏好迁移、并发数同步、门禁状态提示与崩溃日志全部放到 IO 协程
        lifecycleScope.launch {
            val (saveToVault, vaultConfigured, crashText) = withContext(Dispatchers.IO) {
                Prefs.migrateToDirectVault(this@MainActivity)
                DownloadService.syncMaxConcurrent(this@MainActivity)
                val save = Prefs.saveToVault(this@MainActivity)
                val configured = VaultAuth.isConfigured(this@MainActivity)
                val crash = CrashLog.take(this@MainActivity)
                Triple(save, configured, crash)
            }
            if (isFinishing || isDestroyed) return@launch

            if (!userToggledVault) {
                b.swVault.setOnCheckedChangeListener(null)
                b.swVault.isChecked = saveToVault
                b.swVault.setOnCheckedChangeListener(vaultSwitchListener)
            }

            // 上次要是崩过，把栈摆出来 —— 闪退不留痕迹是最难查的
            if (crashText != null) {
                appendLog("❗ 上次崩溃了，完整栈如下：")
                crashText.lines()
                    .filter { it.isNotBlank() }
                    .forEach { appendLog("   " + it) }
            }

            // 开关开着却还没设门禁 —— 能用，但没有身份验证，说清楚
            val effectiveSaveToVault = if (userToggledVault) b.swVault.isChecked else saveToVault
            if (effectiveSaveToVault && !vaultConfigured) {
                appendLog("私密空间已启用，但还没设置密码 —— 进去不用验证。想加锁点「🔒 私密」右上角「设置」→「设置密码」。")
            }
        }
    }

    private fun showSingleDialog(dialog: AlertDialog, onDismiss: (() -> Unit)? = null) {
        if (isFinishing || isDestroyed) return
        activeDialog?.dismiss()
        dialog.setOnDismissListener {
            onDismiss?.invoke()
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()
    }

    private fun showVaultSetPasswordDialog() {
        if (isFinishing || isDestroyed) return
        val dialog = AlertDialog.Builder(this)
            .setTitle("尚未设置私密空间密码")
            .setMessage("已开启「存进私密空间」，但尚未设置访问密码。建议立即设置密码，确保私密视频受到锁屏保护。")
            .setPositiveButton("去设置密码") { _, _ ->
                val intent = Intent(this, VaultActivity::class.java).apply {
                    putExtra(VaultActivity.EXTRA_OPEN_SET_PASSWORD, true)
                }
                startActivity(intent)
            }
            .setNegativeButton("稍后再说", null)
            .create()
        showSingleDialog(dialog)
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

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            window.decorView.post { checkClipboardForLinks() }
        }
    }

    private fun clipFingerprint(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (byte in digest) {
                val v = byte.toInt() and 0xFF
                append("0123456789abcdef"[v ushr 4])
                append("0123456789abcdef"[v and 0x0F])
            }
        }
        return "${text.length}:$hex"
    }

    /** 窗口获焦时用四层本地漏斗检测剪贴板中的视频链接，自动过滤电商/文章/首页并支持一键确认全下完 */
    private fun checkClipboardForLinks() {
        if (clipboardDialogShowing || isFinishing || isDestroyed) return
        val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return
        if (clip.itemCount <= 0) return
        val raw = runCatching { clip.getItemAt(0)?.coerceToText(this)?.toString() }.getOrNull()?.trim()
        if (raw.isNullOrBlank() || raw.length > MAX_CLIPBOARD_CHARS) return

        lifecycleScope.launch {
            val (fingerprint, batch) = withContext(Dispatchers.IO) {
                val fp = clipFingerprint(raw)
                if (fp == lastHandledClipHash) {
                    fp to null
                } else {
                    val trusted = DomainTrustStore.trustedHosts(this@MainActivity)
                    val muted = DomainTrustStore.mutedHosts(this@MainActivity)
                    fp to LinkParser.classifyClipboard(raw, trusted, muted)
                }
            }
            if (batch == null || fingerprint == lastHandledClipHash) return@launch
            lastHandledClipHash = fingerprint
            if (batch.isEmpty || clipboardDialogShowing || isFinishing || isDestroyed) return@launch

            val urls = batch.all.map { upgradeHttpToHttps(it) }.distinct()
            val preview = buildString {
                append(
                    urls.take(3).joinToString("\n") { u ->
                        if (u.length > 56) u.take(56) + "…" else u
                    }
                )
                if (urls.size > 3) append("\n…等共 ${urls.size} 条视频链接")
                if (batch.ignoredCount > 0) append("\n（已自动过滤 ${batch.ignoredCount} 条非视频链接）")
            }

            if (isFinishing || isDestroyed) return@launch
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(if (urls.size == 1) "检测到视频链接" else "检测到 ${urls.size} 条视频链接")
                .setMessage(preview)
                .setPositiveButton(if (urls.size == 1) "立即下载" else "全部下载（${urls.size}）") { _, _ ->
                    lifecycleScope.launch {
                        if (urls.size == 1) {
                            handleSingleOrPromptDupSuspend(urls[0], clearInput = false)
                        } else {
                            enqueueBatchUrlsSuspend(urls, clearInput = false)
                        }
                    }
                }
                .setNeutralButton("仅填入") { _, _ ->
                    b.etUrl.setText(urls.joinToString("\n"))
                    appendLog("已从剪贴板填入 ${urls.size} 条链接")
                }
                .setNegativeButton("取消") { _, _ ->
                    // 若本次弹窗仅由模糊特征（LIKELY）触发，按域名去重后记录一次负反馈；累计 2 次自动静默该陌生站
                    if (batch.high.isEmpty() && batch.likely.isNotEmpty()) {
                        val likelySnapshot = batch.likely.distinctBy { LinkParser.baseHostOf(it) }
                        lifecycleScope.launch(Dispatchers.IO) {
                            likelySnapshot.forEach { DomainTrustStore.recordDismiss(this@MainActivity, it) }
                        }
                    }
                }
                .create()
            clipboardDialogShowing = true
            showSingleDialog(dialog) {
                clipboardDialogShowing = false
            }
        }
    }

    override fun onDestroy() {
        WindowSniffer.onHostDestroy(this)
        b.root.removeOnLayoutChangeListener(rootLayoutChangeListener)
        b.tvLog.removeCallbacks(flushLogRunnable)
        activeDialog?.dismiss()
        activeDialog = null
        queueHolders.clear()
        activeQueueIds.clear()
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
            val requested = runCatching {
                requestPermissions(need.toTypedArray(), REQ_PERMISSIONS)
                true
            }.getOrDefault(false)
            if (!requested) {
                b.root.post { maybeRequestBatteryOptimizationExemption() }
            }
        } else {
            b.root.post { maybeRequestBatteryOptimizationExemption() }
        }
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            b.root.post { maybeRequestBatteryOptimizationExemption() }
        }
    }

    @SuppressLint("BatteryLife")
    private fun maybeRequestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (isFinishing || isDestroyed) return
        val shouldPrompt = shouldRequestBatteryOptimizationExemption(
            sdkInt = Build.VERSION.SDK_INT,
            isAutomatedTest = { isRunningInAutomatedTest() },
            isIgnoringBatteryOptimizations = {
                val pm = getSystemService(PowerManager::class.java)
                if (pm == null) {
                    true
                } else {
                    runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(true)
                }
            },
            alreadyPrompted = { Prefs.batteryOptPrompted(this) },
            markPrompted = { Prefs.setBatteryOptPrompted(this, true) }
        )
        if (!shouldPrompt) return

        val openedPrimary = runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
            true
        }.getOrDefault(false)
        if (openedPrimary) return

        val openedFallback1 = runCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            true
        }.getOrDefault(false)
        if (openedFallback1) return

        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    private fun checkBatteryOptimizationBeforeDownload() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        val ignoring = runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(true)
        if (ignoring) return

        appendLog("提示：建议允许后台耗电，防止切后台下载变慢")
        if (!Prefs.batteryOptPrompted(this)) {
            maybeRequestBatteryOptimizationExemption()
        }
    }

    // ------------------------------------------------------------------ 外部链接

    private fun handleIncoming(intent: Intent?) {
        val action = runCatching { intent?.action }.getOrNull() ?: return
        val text = runCatching {
            when (action) {
                Intent.ACTION_SEND -> intent?.getStringExtra(Intent.EXTRA_TEXT)
                Intent.ACTION_VIEW -> intent?.dataString
                else -> null
            }
        }.getOrNull() ?: return

        val rawUrl = LinkParser.firstUrl(text) ?: return
        val url = upgradeHttpToHttps(rawUrl)
        b.etUrl.setText(url)
        if (url != rawUrl) {
            appendLog("从外部收到 HTTP 链接，已自动升级为 HTTPS（仅支持 HTTPS 传输）：$url")
        } else {
            appendLog("从外部收到链接：$url")
        }
    }

    // ------------------------------------------------------------------ 主操作

    private fun startDownload() {
        if (isEnqueueing) return
        val raw = b.etUrl.text?.toString().orEmpty()
        if (raw.isBlank()) {
            toast("先粘一个或多个链接进来")
            return
        }
        isEnqueueing = true
        lifecycleScope.launch {
            try {
                val (urls, upgradedCount) = withContext(Dispatchers.IO) {
                    val parsed = LinkParser.allUrls(raw)
                    var upgraded = 0
                    val mapped = parsed.map { u ->
                        val next = upgradeHttpToHttps(u)
                        if (next != u) upgraded++
                        next
                    }.distinct()
                    mapped to upgraded
                }
                if (isFinishing || isDestroyed) return@launch
                if (urls.isEmpty()) {
                    toast("先粘一个或多个链接进来")
                    return@launch
                }
                if (upgradedCount > 0) {
                    appendLog("已自动将 $upgradedCount 条 http:// 链接升级为 https://（仅支持 HTTPS 传输）")
                }
                if (urls.size == 1) {
                    handleSingleOrPromptDupSuspend(urls[0], clearInput = true)
                } else {
                    enqueueBatchUrlsSuspend(urls, clearInput = true)
                }
            } finally {
                isEnqueueing = false
            }
        }
    }

    private suspend fun handleSingleOrPromptDupSuspend(url: String, clearInput: Boolean) {
        val safeUrl = upgradeHttpToHttps(url)
        val dup = withContext(Dispatchers.IO) {
            HistoryStore.findByUrl(this@MainActivity, safeUrl)?.takeIf {
                it.status == HistoryStore.STATUS_DONE
            }
        }
        if (isFinishing || isDestroyed) return
        if (dup != null) {
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle("这条链接已经下载过")
                .setMessage("历史记录显示「${dup.title.ifBlank { safeUrl }}」已于 ${dup.timeText()} 下载完成。\n\n还要重新下载吗？")
                .setPositiveButton("继续重下") { _, _ ->
                    enqueueUrl(safeUrl)
                    if (clearInput) b.etUrl.setText("")
                }
                .setNegativeButton("取消", null)
                .create()
            showSingleDialog(dialog)
            return
        }
        enqueueUrl(safeUrl)
        if (clearInput) b.etUrl.setText("")
    }

    /** 多链接一键批量入队：自动过滤已下载重复项，单次 IPC 交给 DownloadService */
    private suspend fun enqueueBatchUrlsSuspend(urls: List<String>, clearInput: Boolean) {
        val safeUrls = urls.map { upgradeHttpToHttps(it) }.distinct()
        val (fresh, skippedCount, needCookieHint) = withContext(Dispatchers.IO) {
            val toDownload = ArrayList<String>(safeUrls.size)
            var skipped = 0
            for (u in safeUrls) {
                val done = HistoryStore.findByUrl(this@MainActivity, u)?.status == HistoryStore.STATUS_DONE
                if (done) skipped++ else toDownload += u
            }
            val hasX = (toDownload.ifEmpty { safeUrls }).any { LinkParser.kindOf(it) == LinkParser.Kind.X }
            val cookieWarn = hasX && !CookieStore.exists(this@MainActivity)
            Triple(toDownload, skipped, cookieWarn)
        }
        if (isFinishing || isDestroyed) return
        if (fresh.isEmpty()) {
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle("这 ${safeUrls.size} 条链接都已下载过")
                .setMessage("历史记录显示所选链接全部已完成，还要全部重新下载吗？")
                .setPositiveButton("全部重下") { _, _ ->
                    dispatchBatchItems(safeUrls, needCookieHint)
                    if (clearInput) b.etUrl.setText("")
                }
                .setNegativeButton("取消", null)
                .create()
            showSingleDialog(dialog)
            return
        }
        dispatchBatchItems(fresh, needCookieHint)
        if (clearInput) b.etUrl.setText("")
        val tip = if (skippedCount > 0) {
            "已批量加入 ${fresh.size} 条任务（跳过 $skippedCount 条已下载）"
        } else {
            "已批量加入 ${fresh.size} 条任务"
        }
        appendLog(tip)
        toast(tip)
    }

    private fun dispatchBatchItems(urls: List<String>, needCookieHint: Boolean) {
        checkBatteryOptimizationBeforeDownload()
        if (needCookieHint) {
            appendLog("提示：X 现在大多要登录态才给高清，建议先点下方 Cookies 导一次")
        }
        val items = urls.map { raw ->
            val u = upgradeHttpToHttps(raw)
            DownloadService.BatchItem(
                url = u,
                useCookies = LinkParser.kindOf(u) == LinkParser.Kind.X,
                hint = u
            )
        }
        DownloadService.startBatch(this, items)
    }

    private fun enqueueUrl(rawUrl: String) {
        checkBatteryOptimizationBeforeDownload()
        val url = upgradeHttpToHttps(rawUrl)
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
        if (useCookies) {
            lifecycleScope.launch {
                val hasCookie = withContext(Dispatchers.IO) { CookieStore.exists(this@MainActivity) }
                if (!hasCookie && !isFinishing && !isDestroyed) {
                    appendLog("提示：X 现在大多要登录态才给高清，建议先点下方 Cookies 导一次")
                }
            }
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

    private fun bindDownloadEvents() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                syncServiceLogs()
                DownloadService.events.collect { e ->
                    when (e) {
                        is DownloadService.Event.Log -> syncServiceLogs()

                        is DownloadService.Event.Progress -> Unit

                        is DownloadService.Event.Done -> {
                            syncServiceLogs()
                            if (!e.vaulted && !e.galleryUri.isNullOrBlank() && e.fileName.isNotBlank()) {
                                doneOutputsByFileName[e.fileName] = CompletedOutput(e.galleryUri, e.mime.ifBlank { "video/*" })
                            }
                            toast(if (e.vaulted) "已加密存入私密空间" else "已存到 下载/VidSave")
                        }

                        is DownloadService.Event.Failed -> syncServiceLogs()

                        is DownloadService.Event.Queued -> syncServiceLogs()

                        DownloadService.Event.Finished -> syncServiceLogs()
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ 任务队列

    private fun bindQueue() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadService.queue.updates.collect { entries -> renderQueue(entries) }
            }
        }
    }

    private class QueueRowHolder(
        val id: Int,
        val vb: ItemQueueBinding,
        var latestEntry: DownloadQueue.Entry,
        var latestTitle: String = "",
        var lastState: DownloadQueue.State? = null,
        var lastProgressInt: Int = Int.MIN_VALUE,
        var lastDetail: String? = null,
        var lastError: String? = null
    )

    private fun View.showIf(show: Boolean) {
        val target = if (show) View.VISIBLE else View.GONE
        if (visibility != target) visibility = target
    }

    private fun retryQueueEntry(entry: DownloadQueue.Entry) {
        val task = entry.task
        val upgradedUrl = upgradeHttpToHttps(task.url)
        val safeUrl = LinkParser.normalize(upgradedUrl).ifBlank { upgradedUrl }
        val useCookies = task.useCookies || LinkParser.kindOf(safeUrl) == LinkParser.Kind.X
        val hint = task.hint ?: safeUrl
        val directUrl = task.directUrl?.takeIf { it.isNotBlank() }?.let { upgradeHttpToHttps(it) }

        val dupKey = LinkParser.dedupKey(safeUrl) to directUrl
        val alreadyActive = DownloadService.queue.snapshot().any { e ->
            (e.state == DownloadQueue.State.QUEUED ||
                e.state == DownloadQueue.State.RUNNING ||
                e.state == DownloadQueue.State.PAUSED) &&
                (LinkParser.dedupKey(e.task.url) to e.task.directUrl) == dupKey
        }
        if (alreadyActive) {
            DownloadService.queue.removeTerminal(entry.id)
            toast("该任务已在下载队列中")
            return
        }

        // 走受 pendingStartCount 保护的同步入队 + 单条唤醒，消除异步入队与服务退场/清盘竞态
        val started = DownloadService.enqueueAndStartSingle(
            context = this,
            url = safeUrl,
            referer = task.referer,
            useCookies = useCookies,
            hint = hint,
            directUrl = directUrl,
            vaultId = task.vaultId,
            hlsCacheDirName = task.hlsCacheDirName
        )
        if (!started) {
            toast("系统限制启动后台下载服务，请保持应用在前台后重试")
            return
        }
        DownloadService.queue.removeTerminal(entry.id)
        checkBatteryOptimizationBeforeDownload()
        appendLog("已重新加入队列：${entry.title}")
        toast("已重新加入队列")
    }

    private fun showFailedDetailDialog(entry: DownloadQueue.Entry) {
        if (isFinishing || isDestroyed) return
        val fullError = entry.error?.takeIf { it.isNotBlank() }
            ?: entry.detail.takeIf { it.isNotBlank() }
            ?: "未知错误"
        val dialog = AlertDialog.Builder(this)
            .setTitle("下载失败详情")
            .setMessage("任务：${entry.title}\n\n链接：${entry.task.url}\n\n原因：$fullError")
            .setPositiveButton("重试") { _, _ -> retryQueueEntry(entry) }
            .setNegativeButton("关闭", null)
            .create()
        showSingleDialog(dialog)
    }

    private fun openCompletedQueueEntry(entry: DownloadQueue.Entry) {
        if (entry.task.vaultId != null) {
            startActivity(Intent(this, VaultActivity::class.java))
            return
        }
        lifecycleScope.launch {
            val (fileName, cachedTarget) = withContext(Dispatchers.IO) {
                val hist = HistoryStore.findByUrl(this@MainActivity, entry.task.url)
                val name = hist?.fileName?.takeIf { it.isNotBlank() }
                val cached = name?.let { doneOutputsByFileName[it] }
                name to cached?.let { Uri.parse(it.uri) to it.mime }
            }
            if (isFinishing || isDestroyed) return@launch
            if (fileName == null && cachedTarget == null) {
                toast("文件已移动或删除")
                return@launch
            }
            MediaExport.openPublicDownload(
                activity = this@MainActivity,
                fileName = fileName.orEmpty(),
                cachedTarget = cachedTarget,
                missingMessage = "文件已移动或删除"
            )
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun updateQueueScrollHeight(entryCount: Int) {
        if (entryCount <= 0) return
        val rootH = b.root.height
        if (rootH <= 0) return
        val headerH = if (b.queueHeader.visibility == View.VISIBLE) {
            b.queueHeader.height.takeIf { it > 0 } ?: dp(24)
        } else {
            0
        }
        val topUsed = if (b.queueBox.top > 0) {
            b.queueBox.top + headerH
        } else {
            b.root.paddingTop + dp(200) + headerH
        }
        // 保底给底部快捷栏和日志框留足至少 120dp，小屏或弹键盘时不挤没日志区
        val quickBarH = b.quickBar.height.takeIf { it > 0 } ?: dp(40)
        val reservedBottom = maxOf(dp(120), quickBarH + dp(80)) + b.root.paddingBottom + dp(14)
        val maxAllowed = (rootH - topUsed - reservedBottom).coerceAtLeast(dp(56))
        val cap = minOf(maxAllowed, (rootH * 0.34f).toInt().coerceAtLeast(dp(56)), dp(290))

        val targetHeight = if (entryCount <= 3 && maxAllowed >= dp(220)) {
            ViewGroup.LayoutParams.WRAP_CONTENT
        } else {
            cap
        }
        val lp = b.queueScroll.layoutParams
        if (lp.height != targetHeight) {
            lp.height = targetHeight
            b.queueScroll.layoutParams = lp
        }
    }

    private fun renderQueue(entries: List<DownloadQueue.Entry>) {
        lastQueueCount = entries.size
        b.queueBox.showIf(entries.isNotEmpty())
        if (entries.isEmpty()) {
            if (b.queueList.childCount > 0) b.queueList.removeAllViews()
            queueHolders.clear()
            activeQueueIds.clear()
            b.queueHeader.showIf(false)
            return
        }
        var finishedCount = 0
        for (e in entries) {
            if (e.state == DownloadQueue.State.DONE || e.state == DownloadQueue.State.FAILED) {
                finishedCount++
            }
        }
        val activeCount = entries.size - finishedCount
        val showHeader = finishedCount > 0 || entries.size >= 4
        b.queueHeader.showIf(showHeader)
        if (showHeader) {
            val summaryText = buildString {
                if (activeCount > 0) append("进行中 $activeCount")
                if (finishedCount > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("已结束 $finishedCount")
                }
                if (entries.size >= 4) append("（可上下滑动）")
            }
            if (b.tvQueueSummary.text != summaryText) b.tvQueueSummary.text = summaryText
            b.tvQueueClearDone.showIf(finishedCount > 0)
        }
        if (b.root.height > 0) {
            updateQueueScrollHeight(entries.size)
        } else {
            b.root.post { updateQueueScrollHeight(lastQueueCount) }
        }

        // 复用集合：先移除已不在队列中的旧子 View，避免后续 O(N^2) indexOfChild
        activeQueueIds.clear()
        for (e in entries) activeQueueIds.add(e.id)
        for (i in b.queueList.childCount - 1 downTo 0) {
            val h = b.queueList.getChildAt(i).tag as? QueueRowHolder
            if (h == null || h.id !in activeQueueIds) {
                b.queueList.removeViewAt(i)
                if (h != null) queueHolders.remove(h.id)
            }
        }

        entries.forEachIndexed { index, e ->
            val h = queueHolders[e.id] ?: ItemQueueBinding.inflate(layoutInflater, b.queueList, false).let { vb ->
                val holder = QueueRowHolder(
                    id = e.id,
                    vb = vb,
                    latestEntry = e,
                    latestTitle = e.title
                )
                vb.tvQueueTitle.text = e.title
                vb.tvQueuePause.setOnClickListener {
                    DownloadService.pauseTask(this, holder.id)
                    appendLog("已请求暂停：${holder.latestTitle}")
                }
                vb.tvQueueResume.setOnClickListener {
                    checkBatteryOptimizationBeforeDownload()
                    DownloadService.resumeTask(this, holder.id)
                    appendLog("继续下载：${holder.latestTitle}")
                }
                vb.tvQueueRetry.setOnClickListener {
                    retryQueueEntry(holder.latestEntry)
                }
                vb.tvQueueCancel.setOnClickListener {
                    DownloadService.cancelTask(this, holder.id)
                    appendLog("已取消：${holder.latestTitle}")
                }
                vb.root.setOnClickListener {
                    val cur = holder.latestEntry
                    when (cur.state) {
                        DownloadQueue.State.FAILED -> showFailedDetailDialog(cur)
                        DownloadQueue.State.DONE -> openCompletedQueueEntry(cur)
                        else -> Unit
                    }
                }
                vb.root.tag = holder
                queueHolders[e.id] = holder
                b.queueList.addView(vb.root, minOf(index, b.queueList.childCount))
                holder
            }
            // O(1) 顺序检查：仅当实际位置变化时才调整子 View
            if (b.queueList.getChildAt(index) !== h.vb.root) {
                b.queueList.removeView(h.vb.root)
                b.queueList.addView(h.vb.root, minOf(index, b.queueList.childCount))
            }

            h.latestEntry = e
            if (h.latestTitle != e.title) {
                h.latestTitle = e.title
                h.vb.tvQueueTitle.text = e.title
            }

            val pInt = if (e.progress >= 0f) e.progress.toInt().coerceIn(0, 100) else -1
            if (h.lastState == e.state &&
                h.lastProgressInt == pInt &&
                h.lastDetail == e.detail &&
                h.lastError == e.error
            ) {
                return@forEachIndexed
            }

            val stateChanged = h.lastState != e.state
            h.lastState = e.state
            h.lastProgressInt = pInt
            h.lastDetail = e.detail
            h.lastError = e.error

            val stateText = when (e.state) {
                DownloadQueue.State.QUEUED -> "排队中"
                DownloadQueue.State.RUNNING -> {
                    val d = e.detail.trim()
                    when {
                        pInt >= 0 && d.contains("%") -> d
                        pInt >= 0 -> "$pInt%  $d".trim()
                        else -> d.ifBlank { "下载中" }
                    }
                }
                DownloadQueue.State.PAUSED -> e.detail.takeIf { it.isNotBlank() && it != "已暂停" } ?: "已暂停（断点保留）"
                DownloadQueue.State.DONE -> "已完成 · 点击打开"
                DownloadQueue.State.FAILED -> "失败：${e.error ?: ""}（点此看详情）"
            }
            if (h.vb.tvQueueState.text != stateText) h.vb.tvQueueState.text = stateText

            val showPb = e.state == DownloadQueue.State.RUNNING ||
                (e.state == DownloadQueue.State.PAUSED && pInt >= 0)
            h.vb.pbQueueProgress.showIf(showPb)
            if (showPb) {
                if (pInt >= 0) {
                    if (h.vb.pbQueueProgress.isIndeterminate) h.vb.pbQueueProgress.isIndeterminate = false
                    if (h.vb.pbQueueProgress.progress != pInt) h.vb.pbQueueProgress.progress = pInt
                } else if (!h.vb.pbQueueProgress.isIndeterminate) {
                    h.vb.pbQueueProgress.isIndeterminate = true
                }
            }

            if (stateChanged) {
                h.vb.tvQueuePause.showIf(e.state == DownloadQueue.State.QUEUED || e.state == DownloadQueue.State.RUNNING)
                h.vb.tvQueueResume.showIf(e.state == DownloadQueue.State.PAUSED)
                h.vb.tvQueueRetry.showIf(e.state == DownloadQueue.State.FAILED)
                h.vb.tvQueueCancel.showIf(e.state != DownloadQueue.State.DONE && e.state != DownloadQueue.State.FAILED)
            }
        }
    }

    private fun refreshCookieLabel() {
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) { CookieStore.summary(this@MainActivity) }
            b.tvCookie.text = "Cookies：$summary"
        }
    }

    // ------------------------------------------------------------------ 日志

    private fun syncServiceLogs() {
        val missed = DownloadService.logsAfter(lastSyncedLogSeq)
        if (missed.isEmpty()) return
        missed.forEach { rec ->
            logLines.addLast(rec.formatted)
            lastSyncedLogSeq = rec.seq
        }
        while (logLines.size > 400) logLines.removeFirst()
        scheduleLogFlush()
    }

    private fun appendLog(line: String) {
        val stamp = timeFmt.format(Date())
        logLines.addLast("[$stamp] $line")
        while (logLines.size > 400) logLines.removeFirst()
        scheduleLogFlush()
    }

    private fun scheduleLogFlush() {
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
