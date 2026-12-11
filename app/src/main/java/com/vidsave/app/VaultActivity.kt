package com.vidsave.app

import com.vidsave.app.util.EdgeToEdgeHelper
import com.vidsave.app.util.MotionFx

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.FileUtils
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.vidsave.app.databinding.ActivityVaultBinding
import com.vidsave.app.databinding.ItemVaultBinding
import com.vidsave.app.util.DownloadQueue
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.MediaExport
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.VaultAuth
import com.vidsave.app.util.VaultCrypto
import com.vidsave.app.util.VaultStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * 私密空间。文件存放在应用专属目录，其他应用（含文件管理器、相册）都看不到。
 *
 * 门禁有两条路：密码 和 指纹，任选其一；另支持可选「伪装密码（诱饵空间）」。
 */
class VaultActivity : AppCompatActivity() {

    private lateinit var b: ActivityVaultBinding
    private lateinit var adapter: Adapter

    private var configured = false
    private var biometricOk = false

    private var unlocked = false
    private var decoyMode = false
    private var leavingForPlayer = false
    private var autoPrompted = false
    private var authBusy = false

    private var allItems: List<VaultStore.Item> = emptyList()
    private var displayedItems: List<VaultStore.Item> = emptyList()
    private var searchQuery = ""
    private var sortMode = Prefs.SORT_TIME
    private var showThumbnails = false
    private var starOnly = false
    private var selectMode = false
    private val selectedIds = LinkedHashSet<String>()
    private var lastHlsCacheBytes = 0L

    private var durationProbeJob: Job? = null
    private var refreshJob: Job? = null
    private var filterJob: Job? = null
    private var hasPlayedCascade = false

    private val thumbCache = object : LruCache<String, Bitmap>(96) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }
    private val thumbDecodeSem = Semaphore(3)

    private val pickVideos = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty() && !decoyMode) importLocalVideos(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityVaultBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applySystemBarPadding(b.root)

        applyPrivacyMask()
        sortMode = Prefs.SORT_TIME
        showThumbnails = Prefs.vaultShowThumbnails(this)

        adapter = Adapter()
        b.list.layoutManager = LinearLayoutManager(this)
        b.list.setHasFixedSize(true)
        b.list.setItemViewCacheSize(16)
        (b.list.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        b.list.adapter = adapter

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (selectMode) {
                    setSelectMode(false)
                } else {
                    finish()
                }
            }
        })

        b.tvLockBack.setOnClickListener { finish() }
        b.tvBack.setOnClickListener {
            if (selectMode) setSelectMode(false) else finish()
        }
        b.btnUnlock.setOnClickListener { onPrimary() }
        b.btnFingerprint.setOnClickListener { askFingerprint() }
        b.tvForgot.setOnClickListener { confirmWipe() }

        val ime = android.widget.TextView.OnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                onPrimary()
                true
            } else {
                false
            }
        }
        b.etPwd.setOnEditorActionListener(ime)
        b.etPwd2.setOnEditorActionListener(ime)

        b.tvMore.setOnClickListener { showVaultSettingsMenu() }
        b.tvClearCache.setOnClickListener { confirmClearHlsCache() }

        b.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty().trim()
                applyFilterAndSort(debounceMs = 120L)
            }
        })

        b.tvStarFilter.setOnClickListener {
            starOnly = !starOnly
            b.tvStarFilter.text = if (starOnly) "★收藏" else "☆收藏"
            b.tvStarFilter.setTextColor(
                if (starOnly) ContextCompat.getColor(this, R.color.brand)
                else b.tvSummary.currentTextColor
            )
            applyFilterAndSort()
        }
        MotionFx.attachPressScale(b.btnUnlock, 0.96f)
        MotionFx.attachPressScale(b.btnFingerprint, 0.96f)
        MotionFx.attachPressScale(b.tvStarFilter, 0.95f)

        b.tvBatchStar.setOnClickListener { batchToggleStarSelected() }
        b.tvBatchRename.setOnClickListener {
            val id = selectedIds.singleOrNull() ?: return@setOnClickListener
            val target = allItems.firstOrNull { it.id == id } ?: return@setOnClickListener
            setSelectMode(false)
            showRenameDialog(target)
        }
        b.tvSelectAll.setOnClickListener { toggleSelectAll() }
        b.tvBatchExport.setOnClickListener { batchExportSelected() }
        b.tvBatchDelete.setOnClickListener { confirmBatchDelete() }

        configured = VaultAuth.isConfigured(this)
        if (configured) {
            showLockScreen()
        } else {
            // 门禁是可选的。没设密码也照样能用，只是不验证身份
            enterVault(decoy = false)
        }
    }

    override fun onResume() {
        super.onResume()
        leavingForPlayer = false
        applyPrivacyMask()
        showThumbnails = Prefs.vaultShowThumbnails(this)
        if (unlocked) refresh()
    }

    override fun onPause() {
        super.onPause()
        // 切后台自动上锁；跳去播放页不算，否则每看一个都要重新验一次
        if (unlocked && !isChangingConfigurations && !leavingForPlayer) lock()
    }

    override fun onDestroy() {
        refreshJob?.cancel()
        filterJob?.cancel()
        durationProbeJob?.cancel()
        thumbCache.evictAll()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 设置菜单（防窥 / 缩略图 / 伪装密码）

    private fun applyPrivacyMask() {
        if (Prefs.vaultPrivacyMask(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun startImportVideos() {
        if (decoyMode) {
            toast("当前没有可导入的文件")
            return
        }
        leavingForPlayer = true
        runCatching { pickVideos.launch(arrayOf("video/*")) }
            .onFailure {
                leavingForPlayer = false
                toast("打不开系统文件选择器")
            }
    }

    private fun showVaultSettingsMenu() {
        val thumbOn = Prefs.vaultShowThumbnails(this)
        val opts = arrayOf(
            "导入本地视频",
            "列表缩略图：${if (thumbOn) "已开启" else "已关闭"}"
        )
        AlertDialog.Builder(this)
            .setTitle("私密空间设置")
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> startImportVideos()
                    1 -> toggleThumbnails()
                }
            }
            .show()
    }

    private fun togglePrivacyMask() {
        val next = !Prefs.vaultPrivacyMask(this)
        Prefs.setVaultPrivacyMask(this, next)
        applyPrivacyMask()
        toast(if (next) "已开启防窥（后台黑屏 + 禁截屏）" else "已关闭防窥")
    }

    private fun toggleThumbnails() {
        showThumbnails = !Prefs.vaultShowThumbnails(this)
        Prefs.setVaultShowThumbnails(this, showThumbnails)
        if (!showThumbnails) thumbCache.evictAll()
        val count = adapter.itemCount
        if (count > 0) adapter.notifyItemRangeChanged(0, count)
        toast(if (showThumbnails) "已开启列表缩略图" else "已关闭列表缩略图")
    }

    private fun manageDecoyPassword() {
        if (!VaultAuth.hasPassword(this)) {
            toast("请先设置私密空间主密码，再设伪装密码")
            return
        }
        if (VaultAuth.hasDecoyPassword(this)) {
            AlertDialog.Builder(this)
                .setTitle("伪装密码（诱饵空间）")
                .setMessage("已开启：在锁屏页输入伪装密码会进入完全空白的私密空间，不暴露真实视频。")
                .setPositiveButton("修改伪装密码") { _, _ -> showSetDecoyDialog() }
                .setNeutralButton("清除伪装密码") { _, _ ->
                    VaultAuth.clearDecoyPassword(this)
                    toast("已清除伪装密码")
                }
                .setNegativeButton("取消", null)
                .show()
        } else {
            showSetDecoyDialog()
        }
    }

    private fun showSetDecoyDialog() {
        val et = EditText(this).apply {
            hint = "输入伪装密码（至少 4 位，不能与主密码相同）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle("设置伪装密码")
            .setMessage("输入该密码解锁时会显示一个空白空间，保护你的真实视频。")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val pwd = et.text?.toString().orEmpty()
                VaultAuth.checkStrength(pwd)?.let {
                    toast(it)
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val sameAsReal = withContext(Dispatchers.Default) {
                        VaultAuth.verify(this@VaultActivity, pwd)
                    }
                    if (sameAsReal) {
                        toast("伪装密码不能与主密码相同")
                        return@launch
                    }
                    withContext(Dispatchers.Default) {
                        VaultAuth.setDecoyPassword(this@VaultActivity, pwd)
                    }
                    toast("伪装密码已保存")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------------------------------------------------------- 导入

    private fun importLocalVideos(uris: List<Uri>) {
        toast("正在导入 ${uris.size} 个视频…")
        lifecycleScope.launch {
            val imported = withContext(Dispatchers.IO) {
                val vaultDir = VaultStore.dir(this@VaultActivity)
                val sem = Semaphore(2)
                coroutineScope {
                    uris.map { uri ->
                        async(Dispatchers.IO) {
                            sem.withPermit {
                                val displayName = queryDisplayName(uri) ?: "video_${System.currentTimeMillis()}.mp4"
                                val ext = displayName.substringAfterLast('.', "mp4")
                                    .lowercase(Locale.ROOT)
                                    .ifBlank { "mp4" }
                                val id = VaultStore.newId()
                                val tmp = File(vaultDir, ".import_$id.$ext.tmp")
                                val dst = File(vaultDir, "$id.$ext")
                                try {
                                    // 直接写入私密目录同分区：Android 10+ 走内核零拷贝，彻底省去跨分区二次拷贝
                                    val copied = contentResolver.openInputStream(uri)?.use { ins ->
                                        FileOutputStream(tmp).use { out ->
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                                FileUtils.copy(ins, out)
                                            } else {
                                                ins.copyTo(out, 256 * 1024)
                                            }
                                        }
                                        true
                                    } ?: false
                                    if (copied && tmp.length() > 0L && tmp.renameTo(dst)) {
                                        VaultStore.Item(
                                            id = id,
                                            name = displayName,
                                            sizeBytes = dst.length(),
                                            addedAt = System.currentTimeMillis(),
                                            mime = MediaExport.mimeOf(dst),
                                            ext = ext,
                                            encrypted = false,
                                            durationMs = VaultStore.probeDurationMs(dst)
                                        )
                                    } else {
                                        null
                                    }
                                } catch (_: Throwable) {
                                    // 单条失败不影响其余视频导入
                                    null
                                } finally {
                                    if (tmp.exists()) runCatching { tmp.delete() }
                                }
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
            }
            if (imported.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    VaultStore.registerMany(this@VaultActivity, imported)
                }
            }
            refresh()
            toast(
                if (imported.isNotEmpty()) "已导入 ${imported.size} 个视频到私密空间（可手动删掉相册原文件）"
                else "导入失败：无法读取所选文件"
            )
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }.getOrNull()

    // ---------------------------------------------------------------- 锁屏

    private fun canBiometric(): Boolean =
        BiometricManager.from(this)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
            BiometricManager.BIOMETRIC_SUCCESS

    private fun showLockScreen() {
        unlocked = false
        decoyMode = false
        if (selectMode) setSelectMode(false)
        b.contentView.visibility = View.GONE
        b.lockView.visibility = View.VISIBLE

        configured = VaultAuth.isConfigured(this)
        biometricOk = canBiometric()

        if (!VaultCrypto.isAvailable()) {
            b.tvLockTitle.text = "这台设备不支持"
            b.tvLockHint.text = "系统 Keystore 不可用，无法建立加密空间。"
            b.btnUnlock.visibility = View.GONE
            b.btnFingerprint.visibility = View.GONE
            b.layoutPwd.visibility = View.GONE
            b.layoutPwd2.visibility = View.GONE
            b.tvForgot.visibility = View.GONE
            return
        }

        if (!configured) {
            renderSetup(false)
        } else if (!VaultAuth.hasPassword(this)) {
            renderSetup(true)
        } else {
            renderUnlock()
        }
    }

    /** 首次进入：设密码（可选，设了才有门禁） */
    private fun renderSetup(upgrading: Boolean) {
        b.tvLockTitle.text = if (upgrading) "补一个密码" else "设置密码保护"
        b.tvLockHint.text = when {
            upgrading -> "这个保险库是旧版本建的，还没有密码。设一个 —— 文件都在，不会被清掉。"
            biometricOk -> "设了密码之后，进来要验证密码或指纹。不设也能用，只是别人拿到手机点开就能看。"
            else -> "设了密码之后，进来要验证。不设也能用，只是别人拿到手机点开就能看。"
        }
        b.layoutPwd.visibility = View.VISIBLE
        b.layoutPwd2.visibility = View.VISIBLE
        b.btnUnlock.visibility = View.VISIBLE
        b.btnUnlock.text = if (upgrading) "保存密码" else "设置密码"
        b.btnFingerprint.visibility = View.GONE
        b.tvForgot.visibility = View.GONE
    }

    /** 已经建过：密码框 + 指纹按钮，两条路都摆在明面上 */
    private fun renderUnlock() {
        b.tvLockTitle.text = "私密空间"
        b.tvLockHint.text = if (biometricOk) {
            "指纹或密码，任选一种。"
        } else {
            "输密码进入。"
        }

        b.layoutPwd.visibility = View.VISIBLE
        b.layoutPwd2.visibility = View.GONE
        b.btnUnlock.visibility = View.VISIBLE
        b.btnUnlock.text = "用密码解锁"
        b.btnFingerprint.visibility = if (biometricOk) View.VISIBLE else View.GONE
        b.tvForgot.text = "清空重来"
        b.tvForgot.visibility = View.VISIBLE

        if (biometricOk && !autoPrompted) {
            autoPrompted = true
            b.lockView.postDelayed({ askFingerprint() }, 450)
        }
    }

    // ---------------------------------------------------------------- 交互

    private fun onPrimary() {
        if (authBusy) return
        val needSetup = !configured || !VaultAuth.hasPassword(this)
        if (needSetup) createWithPassword() else unlockWithPassword()
    }

    private fun createWithPassword() {
        val pwd = b.etPwd.text?.toString().orEmpty()
        val pwd2 = b.etPwd2.text?.toString().orEmpty()

        if (pwd.isEmpty()) {
            toast("先设一个密码")
            return
        }
        VaultAuth.checkStrength(pwd)?.let {
            toast(it)
            return
        }
        if (pwd != pwd2) {
            toast("两次输入不一致")
            b.etPwd2.setText("")
            return
        }

        authBusy = true
        b.btnUnlock.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    VaultAuth.setPassword(this@VaultActivity, pwd)
                }
                configured = true
                toast("已创建。密码记牢，忘了只能清空")
                enterVault(decoy = false)
            } finally {
                authBusy = false
                b.btnUnlock.isEnabled = true
            }
        }
    }

    private fun unlockWithPassword() {
        val pwd = b.etPwd.text?.toString().orEmpty()
        if (pwd.isEmpty()) {
            toast("先输密码")
            return
        }
        authBusy = true
        b.btnUnlock.isEnabled = false
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.Default) {
                    VaultAuth.verifyMode(this@VaultActivity, pwd)
                }
                when (res) {
                    VaultAuth.RESULT_REAL -> enterVault(decoy = false)
                    VaultAuth.RESULT_DECOY -> enterVault(decoy = true)
                    else -> {
                        val fails = VaultAuth.failCount(this@VaultActivity)
                        toast("密码不对" + if (fails >= 3) "（已错 $fails 次）" else "")
                        b.etPwd.setText("")
                    }
                }
            } finally {
                authBusy = false
                b.btnUnlock.isEnabled = true
            }
        }
    }

    private fun askFingerprint() {
        if (!biometricOk) {
            toast("这台设备没有可用的指纹")
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    enterVault(decoy = false)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    when (errorCode) {
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_USER_CANCELED,
                        BiometricPrompt.ERROR_CANCELED -> Unit

                        BiometricPrompt.ERROR_NO_BIOMETRICS -> {
                            biometricOk = false
                            b.btnFingerprint.visibility = View.GONE
                            toast("系统里没有可用指纹，用密码进")
                        }

                        else -> toast(errString.toString())
                    }
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("解锁私密空间")
            .setSubtitle("也可以取消，改用密码")
            .setNegativeButtonText("用密码")
            .setConfirmationRequired(false)
            .build()

        runCatching { prompt.authenticate(info) }
            .onFailure { toast("指纹不可用：" + (it.message ?: "")) }
    }

    private fun enterVault(decoy: Boolean) {
        unlocked = true
        decoyMode = decoy
        autoPrompted = false
        b.etPwd.setText("")
        b.etPwd2.setText("")
        b.lockView.visibility = View.GONE
        b.contentView.visibility = View.VISIBLE
        refresh()
    }

    private fun lock() {
        if (!VaultAuth.isConfigured(this)) return

        refreshJob?.cancel()
        filterJob?.cancel()
        durationProbeJob?.cancel()
        unlocked = false
        decoyMode = false
        autoPrompted = false
        if (selectMode) setSelectMode(false)
        lifecycleScope.launch(Dispatchers.IO) {
            VaultStore.cleanTmp(this@VaultActivity)
        }
        showLockScreen()
    }

    private fun confirmWipe() {
        AlertDialog.Builder(this)
            .setTitle("清空私密空间？")
            .setMessage(
                "会删掉里面所有视频，并且一并清掉密码和（如果有的话）遗留的加密密钥。\n\n" +
                    "这一步不可恢复。"
            )
            .setPositiveButton("确定清空") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        VaultStore.wipeEverything(this@VaultActivity)
                    }
                    configured = false
                    autoPrompted = false
                    showLockScreen()
                    toast("已清空")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------------------------------------------------------- 列表 / 搜索 / 排序 / 缓存

    private fun refresh() {
        if (decoyMode) {
            refreshJob?.cancel()
            allItems = emptyList()
            selectedIds.clear()
            lastHlsCacheBytes = 0L
            applyFilterAndSort()
            updateSummary(0L)
            updateBatchBar()
            return
        }

        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                VaultStore.all(this@VaultActivity)
            }
            if (!unlocked || decoyMode) return@launch
            allItems = loaded
            selectedIds.retainAll(loaded.mapTo(HashSet(loaded.size)) { it.id })
            applyFilterAndSort()
            updateSummary(lastHlsCacheBytes)
            updateBatchBar()

            // 后台统计断点缓存体积
            val cacheBytes = withContext(Dispatchers.IO) {
                VaultStore.hlsCacheSizeBytes(this@VaultActivity)
            }
            if (unlocked && !decoyMode) {
                lastHlsCacheBytes = cacheBytes
                updateSummary(cacheBytes)
            }

            // 懒回填旧视频时长
            probeMissingDurations(loaded)
        }
    }

    private fun probeMissingDurations(items: List<VaultStore.Item>) {
        val pending = items.filter { it.durationMs < 0L }
        if (pending.isEmpty()) return
        if (durationProbeJob?.isActive == true) return

        durationProbeJob = lifecycleScope.launch {
            val updatedCount = withContext(Dispatchers.IO) {
                val sem = Semaphore(4)
                val pairs = coroutineScope {
                    pending.map { item ->
                        async(Dispatchers.IO) {
                            sem.withPermit {
                                val path = VaultStore.playablePath(this@VaultActivity, item) ?: return@withPermit null
                                item.id to VaultStore.probeDurationMs(File(path))
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
                if (pairs.isEmpty()) 0
                else VaultStore.updateDurationsMany(this@VaultActivity, pairs.toMap())
            }
            if (updatedCount > 0 && unlocked && !decoyMode) {
                val latest = withContext(Dispatchers.IO) { VaultStore.all(this@VaultActivity) }
                if (unlocked && !decoyMode) {
                    allItems = latest
                    applyFilterAndSort()
                }
            }
        }
    }

    private fun updateSummary(cacheBytes: Long) {
        val totalBytes = allItems.sumOf { it.sizeBytes }
        val base = if (allItems.isEmpty()) {
            "存放在应用专属目录，其他应用和相册都看不到"
        } else {
            "${allItems.size} 个 · 共 ${HistoryStore.humanSize(totalBytes)}"
        }
        b.tvSummary.text = if (!decoyMode && cacheBytes > 0L) {
            "$base · 断点缓存 ${HistoryStore.humanSize(cacheBytes)}"
        } else {
            base
        }
        b.tvClearCache.visibility = if (!decoyMode && cacheBytes > 0L) View.VISIBLE else View.GONE
    }

    private fun confirmClearHlsCache() {
        if (decoyMode) return
        val cacheBytes = lastHlsCacheBytes
        if (cacheBytes <= 0L) {
            toast("当前没有断点缓存")
            return
        }
        val hasActive = DownloadService.queue.snapshot().any {
            it.state == DownloadQueue.State.RUNNING || it.state == DownloadQueue.State.QUEUED
        }
        val msg = if (hasActive) {
            "当前有正在下载或排队的任务，建议等下载结束或取消后再清理。\n\n" +
                "仍要清理 ${HistoryStore.humanSize(cacheBytes)} 的断点缓存吗？已入库视频不受影响。"
        } else {
            "将清理 ${HistoryStore.humanSize(cacheBytes)} 的 HLS 断点缓存。\n\n" +
                "未下完任务的断点将从头开始，已入库视频不受影响。"
        }
        AlertDialog.Builder(this)
            .setTitle("清理断点缓存？")
            .setMessage(msg)
            .setPositiveButton("清理") { _, _ ->
                lifecycleScope.launch {
                    val freed = withContext(Dispatchers.IO) {
                        VaultStore.clearHlsCache(this@VaultActivity)
                    }
                    lastHlsCacheBytes = 0L
                    toast("已清理 ${HistoryStore.humanSize(freed)} 断点缓存")
                    refresh()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyFilterAndSort(debounceMs: Long = 0L) {
        val source = allItems
        val query = searchQuery
        val onlyStar = starOnly
        val mode = sortMode
        val oldSnapshot = adapter.snapshot()

        filterJob?.cancel()
        filterJob = lifecycleScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val (sorted, diff) = withContext(Dispatchers.Default) {
                val filtered = source.filter { item ->
                    val matchStar = !onlyStar || item.starred
                    val matchQuery = query.isEmpty() || item.name.contains(query, ignoreCase = true)
                    matchStar && matchQuery
                }
                val ordered = when (mode) {
                    Prefs.SORT_SIZE -> filtered.sortedWith(
                        compareByDescending<VaultStore.Item> { it.starred }.thenByDescending { it.sizeBytes }
                    )
                    Prefs.SORT_NAME -> filtered.sortedWith(
                        compareByDescending<VaultStore.Item> { it.starred }.thenBy { it.name.lowercase(Locale.getDefault()) }
                    )
                    else -> filtered.sortedWith(
                        compareByDescending<VaultStore.Item> { it.starred }.thenByDescending { it.addedAt }
                    )
                }
                val diffResult = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                    override fun getOldListSize(): Int = oldSnapshot.size
                    override fun getNewListSize(): Int = ordered.size
                    override fun areItemsTheSame(o: Int, n: Int): Boolean = oldSnapshot[o].id == ordered[n].id
                    override fun areContentsTheSame(o: Int, n: Int): Boolean = oldSnapshot[o] == ordered[n]
                })
                ordered to diffResult
            }

            displayedItems = sorted
            adapter.applyDiff(sorted, diff)
            if (!hasPlayedCascade && sorted.isNotEmpty()) {
                hasPlayedCascade = true
                MotionFx.runStaggerCascade(b.list)
            }

            val empty = sorted.isEmpty()
            b.tvEmpty.visibility = if (empty) View.VISIBLE else View.GONE
            b.list.visibility = if (empty) View.GONE else View.VISIBLE
            if (empty) {
                b.tvEmpty.text = if (source.isNotEmpty() && (query.isNotEmpty() || onlyStar)) {
                    if (onlyStar && query.isEmpty()) "还没有收藏的视频（长按条目可收藏置顶）"
                    else "没有匹配「$query」的视频"
                } else {
                    "空的。\n主页打开「存进私密空间」开关后，下载的视频会直接收进来。"
                }
            }
            updateBatchBar()
        }
    }

    // ---------------------------------------------------------------- 多选批量操作

    private fun setSelectMode(enabled: Boolean, initialId: String? = null) {
        selectMode = enabled
        selectedIds.clear()
        if (enabled && initialId != null) {
            selectedIds.add(initialId)
        }
        b.tvBack.text = if (enabled) "✕ 取消" else "← 返回"
        b.batchBar.visibility = if (enabled) View.VISIBLE else View.GONE
        updateBatchBar()
        val count = adapter.itemCount
        if (count > 0) adapter.notifyItemRangeChanged(0, count)
    }

    private fun toggleItemSelection(id: String) {
        if (!selectedIds.remove(id)) {
            selectedIds.add(id)
        }
        updateBatchBar()
    }

    private fun toggleSelectAll() {
        val visibleIds = displayedItems.map { it.id }
        if (visibleIds.isEmpty()) return
        val allSelected = visibleIds.all { it in selectedIds }
        if (allSelected) {
            selectedIds.removeAll(visibleIds.toSet())
        } else {
            selectedIds.addAll(visibleIds)
        }
        updateBatchBar()
        val count = adapter.itemCount
        if (count > 0) adapter.notifyItemRangeChanged(0, count)
    }

    private fun updateBatchBar() {
        if (!selectMode) return
        val count = selectedIds.size
        b.tvBatchCount.text = "已选 $count 项"
        b.tvBatchRename.visibility = if (count == 1) View.VISIBLE else View.GONE
        val allSelected = displayedItems.isNotEmpty() && displayedItems.all { it.id in selectedIds }
        b.tvSelectAll.text = if (allSelected) "取消全选" else "全选"
        val hasSelection = count > 0
        val allStarred = hasSelection && allItems.filter { it.id in selectedIds }.all { it.starred }
        b.tvBatchStar.text = if (allStarred) "取消收藏" else "收藏"
        b.tvBatchStar.isEnabled = hasSelection
        b.tvBatchStar.alpha = if (hasSelection) 1f else 0.4f
        b.tvBatchExport.isEnabled = hasSelection
        b.tvBatchExport.alpha = if (hasSelection) 1f else 0.4f
        b.tvBatchDelete.isEnabled = hasSelection
        b.tvBatchDelete.alpha = if (hasSelection) 1f else 0.4f
    }

    private fun batchToggleStarSelected() {
        val ids = selectedIds.toSet()
        if (ids.isEmpty()) return
        val targetStar = !allItems.filter { it.id in ids }.all { it.starred }
        setSelectMode(false)
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                VaultStore.setStarredMany(this@VaultActivity, ids, targetStar)
            }
            refresh()
            toast(if (targetStar) "已收藏置顶" else "已取消收藏")
        }
    }

    private fun batchExportSelected() {
        val targets = allItems.filter { it.id in selectedIds }
        if (targets.isEmpty()) return
        toast("正在导出 ${targets.size} 个视频…")
        setSelectMode(false)
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val sem = Semaphore(2)
                coroutineScope {
                    targets.map { item ->
                        async(Dispatchers.IO) {
                            sem.withPermit {
                                VaultStore.exportToDownloads(this@VaultActivity, item) != null
                            }
                        }
                    }.awaitAll().count { it }
                }
            }
            toast(
                if (ok == targets.size) "已导出 $ok 个视频到 下载/VidSave"
                else "导出完成：成功 $ok / ${targets.size}"
            )
        }
    }

    private fun confirmBatchDelete() {
        val ids = selectedIds.toSet()
        if (ids.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("删掉选中的 ${ids.size} 个文件？")
            .setMessage("文件会直接删除，不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    val removed = withContext(Dispatchers.IO) {
                        VaultStore.deleteMany(this@VaultActivity, ids)
                    }
                    setSelectMode(false)
                    refresh()
                    toast("已删除 $removed 个文件")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------------------------------------------------------- 单项操作

    private fun play(item: VaultStore.Item, anchor: View? = null) {
        leavingForPlayer = true
        val playlist = ArrayList(displayedItems.map { it.id })
        val intent = Intent(this, VaultPlayerActivity::class.java).apply {
            putExtra(VaultPlayerActivity.EXTRA_MEDIA_ID, item.id)
            putExtra(VaultPlayerActivity.EXTRA_TITLE, item.name)
            putStringArrayListExtra(VaultPlayerActivity.EXTRA_PLAYLIST_IDS, playlist)
        }
        MotionFx.launchFromView(this, anchor, intent)
    }

    private fun showItemMenu(item: VaultStore.Item) {
        val starLabel = if (item.starred) "取消收藏" else "★ 收藏置顶"
        val options = arrayOf(starLabel, "重命名", "导出到下载目录", "删除")
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        lifecycleScope.launch {
                            val starred = withContext(Dispatchers.IO) {
                                VaultStore.toggleStar(this@VaultActivity, item.id)
                            }
                            refresh()
                            toast(if (starred) "已收藏并置顶" else "已取消收藏")
                        }
                    }
                    1 -> showRenameDialog(item)
                    2 -> exportItem(item)
                    3 -> confirmDelete(item)
                }
            }
            .show()
    }

    private fun showRenameDialog(item: VaultStore.Item) {
        val et = EditText(this).apply {
            setText(item.name)
            setSingleLine(true)
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle("重命名")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val newName = et.text?.toString().orEmpty().trim()
                if (newName.isEmpty()) {
                    toast("名称不能为空")
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        VaultStore.rename(this@VaultActivity, item.id, newName)
                    }
                    if (ok) {
                        refresh()
                        toast("已重命名")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun exportItem(item: VaultStore.Item) {
        lifecycleScope.launch {
            toast("正在导出…")
            val uri = VaultStore.exportToDownloads(this@VaultActivity, item)
            toast(if (uri != null) "已导出到 下载/VidSave" else "导出失败")
        }
    }

    private fun confirmDelete(item: VaultStore.Item) {
        AlertDialog.Builder(this)
            .setTitle("删掉这个文件？")
            .setMessage("${item.name}\n\n文件会直接删除，不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        VaultStore.delete(this@VaultActivity, item)
                    }
                    refresh()
                    toast("已删除")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun decodeThumbnail(item: VaultStore.Item): Bitmap? {
        val diskCache = VaultStore.thumbFile(this, item.id)
        if (diskCache.isFile && diskCache.length() > 0L) {
            runCatching { BitmapFactory.decodeFile(diskCache.absolutePath) }.getOrNull()?.let {
                return it
            }
        }
        val path = VaultStore.playablePath(this, item) ?: return null
        var mmr: MediaMetadataRetriever? = null
        val bmp = try {
            mmr = MediaMetadataRetriever()
            mmr.setDataSource(path)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                mmr.getScaledFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 180, 114)
            } else {
                mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr?.release() }
        }
        if (bmp != null) {
            runCatching {
                val tmp = File(diskCache.parentFile, "${item.id}.jpg.tmp")
                FileOutputStream(tmp).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                }
                if (!tmp.renameTo(diskCache)) runCatching { tmp.delete() }
            }
        }
        return bmp
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- Adapter

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {

        private val data = ArrayList<VaultStore.Item>()

        fun snapshot(): List<VaultStore.Item> = ArrayList(data)

        fun applyDiff(items: List<VaultStore.Item>, diff: DiffUtil.DiffResult) {
            data.clear()
            data.addAll(items)
            diff.dispatchUpdatesTo(this)
        }

        inner class Holder(val v: ItemVaultBinding) : RecyclerView.ViewHolder(v.root) {
            var thumbJob: Job? = null

            fun bind(item: VaultStore.Item) {
                thumbJob?.cancel()
                thumbJob = null
                v.tvName.text = if (item.starred) "★ ${item.name}" else item.name
                val dur = item.durationText()
                v.tvMeta.text = if (dur.isNotEmpty()) {
                    "${item.sizeText()} · $dur · ${item.timeText()}"
                } else {
                    "${item.sizeText()} · ${item.timeText()}"
                }

                v.cbSelect.visibility = if (selectMode) View.VISIBLE else View.GONE
                v.cbSelect.isChecked = item.id in selectedIds
                v.btnPlay.visibility = if (selectMode) View.GONE else View.VISIBLE

                if (showThumbnails) {
                    v.tvIcon.visibility = View.GONE
                    v.ivThumb.visibility = View.VISIBLE
                    v.ivThumb.tag = item.id
                    val cached = thumbCache.get(item.id)
                    if (cached != null) {
                        v.ivThumb.setImageBitmap(cached)
                    } else {
                        v.ivThumb.setImageDrawable(null)
                        thumbJob = lifecycleScope.launch {
                            val bmp = withContext(Dispatchers.IO) {
                                thumbDecodeSem.withPermit { decodeThumbnail(item) }
                            }
                            if (bmp != null) {
                                thumbCache.put(item.id, bmp)
                                if (v.ivThumb.tag == item.id && showThumbnails) {
                                    v.ivThumb.setImageBitmap(bmp)
                                }
                            }
                        }
                    }
                } else {
                    v.ivThumb.visibility = View.GONE
                    v.ivThumb.setImageDrawable(null)
                    v.tvIcon.visibility = View.VISIBLE
                }

                v.btnPlay.setOnClickListener { play(item, v.root) }
                v.root.setOnClickListener {
                    if (selectMode) {
                        toggleItemSelection(item.id)
                        v.cbSelect.isChecked = item.id in selectedIds
                    } else {
                        play(item, v.root)
                    }
                }
                v.root.setOnLongClickListener {
                    it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    if (selectMode) {
                        toggleItemSelection(item.id)
                        v.cbSelect.isChecked = item.id in selectedIds
                    } else {
                        setSelectMode(true, initialId = item.id)
                    }
                    true
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val vb = ItemVaultBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            MotionFx.attachPressScale(vb.root, 0.98f, haptic = false)
            MotionFx.attachPressScale(vb.btnPlay, 0.94f)
            return Holder(vb)
        }

        override fun getItemCount(): Int = data.size

        override fun onBindViewHolder(holder: Holder, position: Int) =
            holder.bind(data[position])

        override fun onViewRecycled(holder: Holder) {
            holder.thumbJob?.cancel()
            holder.thumbJob = null
            super.onViewRecycled(holder)
        }
    }
}
