package com.vidsave.app

import com.vidsave.app.util.EdgeToEdgeHelper
import com.vidsave.app.util.MotionFx

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.FileUtils
import android.provider.OpenableColumns
import android.text.InputType
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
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
import com.vidsave.app.util.VaultSessionLock
import com.vidsave.app.util.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 私密空间。文件存放在应用专属目录，其他应用（含文件管理器、相册）都看不到。
 *
 * 门禁有两条路：密码 和 指纹，任选其一。
 */
class VaultActivity : AppCompatActivity() {

    private lateinit var b: ActivityVaultBinding
    private lateinit var adapter: Adapter

    private var configured = false
    private var biometricOk = false

    @Volatile private var unlocked = false
    private var leavingForPlayer = false
    private var leavingForPicker = false
    private var autoPrompted = false
    private var authBusy = false
    private var pendingImportUris: List<Uri>? = null

    private var allItems: List<VaultStore.Item> = emptyList()
    private var displayedItems: List<VaultStore.Item> = emptyList()
    private var searchQuery = ""
    private var sortMode = Prefs.SORT_TIME
    @Volatile private var showThumbnails = false
    private var starOnly = false
    private var selectMode = false
    private var pickForSubNovaMode: Boolean = false
    private val selectedIds = LinkedHashSet<String>()
    private var lastHlsCacheBytes = 0L

    private var durationProbeJob: Job? = null
    private var refreshJob: Job? = null
    private var filterJob: Job? = null
    private var subNovaJob: Job? = null
    private var importExportJob: Job? = null
    private var activeDialog: AlertDialog? = null
    private var hasPlayedCascade = false

    private val autoFingerprintRunnable = Runnable {
        if (!unlocked &&
            !isFinishing &&
            !isDestroyed &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            VaultAuth.cooldownRemainingMs(this) <= 0L
        ) {
            askFingerprint()
        }
    }

    companion object {
        const val EXTRA_OPEN_SET_PASSWORD = "open_set_password"
        private const val STATE_UNLOCKED = "state_unlocked"
        private const val STATE_SELECT_MODE = "state_select_mode"
        private const val STATE_SELECTED_IDS = "state_selected_ids"
        private const val STATE_STAR_ONLY = "state_star_only"
        private const val STATE_PICK_FOR_SUBNOVA = "state_pick_for_subnova"
        private const val PAYLOAD_MODE = "mode"
        private const val THUMB_MAX_EDGE = 320
        private val SKIP_IMPORT_EXTS = setOf("part", "temp", "ytdl")
    }

    private val thumbCache = object : LruCache<String, Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }
    private val thumbDecodeSem = Semaphore(2)
    private val failedThumbIds = ConcurrentHashMap.newKeySet<String>()
    private val inFlightThumbs = ConcurrentHashMap<String, Deferred<Bitmap?>>()
    private val thumbWriteJobs = ConcurrentHashMap<String, Job>()

    private val pickVideos = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        leavingForPicker = false
        val lockedNow = (VaultAuth.isConfigured(this) && VaultSessionLock.isLocked()) || !unlocked
        if (lockedNow) {
            pendingImportUris = if (uris.isNotEmpty()) uris else null
            if (VaultAuth.isConfigured(this)) {
                lock()
            } else {
                showLockScreen()
            }
            return@registerForActivityResult
        }
        if (uris.isNotEmpty()) importLocalVideos(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyPrivacyMask()
        b = ActivityVaultBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applySystemBarPadding(b.root)
        sortMode = Prefs.vaultSortMode(this)
        showThumbnails = Prefs.vaultShowThumbnails(this)

        adapter = Adapter()
        b.list.layoutManager = LinearLayoutManager(this)
        b.list.setHasFixedSize(true)
        b.list.setItemViewCacheSize(16)
        (b.list.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        b.list.adapter = adapter

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    pickForSubNovaMode -> exitPickForSubNovaMode()
                    selectMode -> setSelectMode(false)
                    else -> {
                        pendingImportUris = null
                        finish()
                    }
                }
            }
        })

        b.tvLockBack.setOnClickListener {
            pendingImportUris = null
            finish()
        }
        b.tvBack.setOnClickListener {
            when {
                pickForSubNovaMode -> exitPickForSubNovaMode()
                selectMode -> setSelectMode(false)
                else -> finish()
            }
        }
        b.tvSubNovaPickCancel.setOnClickListener { exitPickForSubNovaMode() }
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

        b.etSearch.doAfterTextChanged { s ->
            searchQuery = s?.toString().orEmpty().trim()
            if (unlocked) applyFilterAndSort(debounceMs = 120L)
        }

        b.tvStarFilter.setOnClickListener {
            starOnly = !starOnly
            updateStarFilterUi()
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

        if (savedInstanceState != null) {
            starOnly = savedInstanceState.getBoolean(STATE_STAR_ONLY, false)
            if (starOnly) updateStarFilterUi()
        }

        configured = VaultAuth.isConfigured(this)
        val wasUnlocked = savedInstanceState?.getBoolean(STATE_UNLOCKED, false) == true
        val wasSelectMode = savedInstanceState?.getBoolean(STATE_SELECT_MODE, false) == true
        val wasPickForSubNova = savedInstanceState?.getBoolean(STATE_PICK_FOR_SUBNOVA, false) == true
        val savedSelectedIds = savedInstanceState?.getStringArrayList(STATE_SELECTED_IDS).orEmpty()

        when {
            !configured -> {
                // 门禁是可选的。没设密码也照样能用，只是不验证身份
                enterVault()
                restoreActiveMode(wasSelectMode, wasPickForSubNova, savedSelectedIds)
                if (savedInstanceState == null &&
                    intent.getBooleanExtra(EXTRA_OPEN_SET_PASSWORD, false) &&
                    !VaultAuth.hasPassword(this)
                ) {
                    intent.removeExtra(EXTRA_OPEN_SET_PASSWORD)
                    b.root.post {
                        if (!isFinishing && !isDestroyed && unlocked && !VaultAuth.hasPassword(this)) {
                            showChangePasswordDialog()
                        }
                    }
                }
            }

            wasUnlocked && !VaultSessionLock.isLocked() -> {
                enterVault()
                restoreActiveMode(wasSelectMode, wasPickForSubNova, savedSelectedIds)
            }

            else -> showLockScreen()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_UNLOCKED, unlocked)
        outState.putBoolean(STATE_SELECT_MODE, selectMode)
        outState.putStringArrayList(STATE_SELECTED_IDS, ArrayList(selectedIds))
        outState.putBoolean(STATE_STAR_ONLY, starOnly)
        outState.putBoolean(STATE_PICK_FOR_SUBNOVA, pickForSubNovaMode)
    }

    override fun onResume() {
        super.onResume()
        val returnedFromPicker = leavingForPicker
        leavingForPicker = false
        leavingForPlayer = false
        applyPrivacyMask()
        showThumbnails = Prefs.vaultShowThumbnails(this)
        if ((unlocked || returnedFromPicker) && VaultAuth.isConfigured(this) && VaultSessionLock.isLocked()) {
            lock()
            return
        }
        if (unlocked) {
            refresh()
        } else if (configured && VaultAuth.hasPassword(this)) {
            maybeScheduleAutoFingerprint()
        }
    }

    override fun onPause() {
        super.onPause()
        if (::b.isInitialized) {
            b.root.removeCallbacks(autoFingerprintRunnable)
        }
        // 切后台自动上锁；跳去播放页或文件选择器不算，但从文件选择器返回时仍强制校验会话锁
        if (unlocked && !isChangingConfigurations && !leavingForPlayer && !leavingForPicker) {
            if (VaultAuth.isConfigured(this)) {
                lock()
            } else {
                cancelThumbWork()
                lifecycleScope.launch(Dispatchers.IO) {
                    VaultStore.clearTransientCaches(this@VaultActivity)
                }
            }
        }
    }

    private fun updateStarFilterUi() {
        b.tvStarFilter.text = if (starOnly) "★收藏" else "☆收藏"
        b.tvStarFilter.setTextColor(
            if (starOnly) ContextCompat.getColor(this, R.color.brand)
            else b.tvSummary.currentTextColor
        )
    }

    private fun restoreActiveMode(
        wasSelectMode: Boolean,
        wasPickForSubNova: Boolean,
        savedSelectedIds: List<String>
    ) {
        if (wasSelectMode) {
            setSelectMode(true)
            selectedIds.addAll(savedSelectedIds)
            updateBatchBar()
        } else if (wasPickForSubNova) {
            enterPickForSubNovaMode()
        }
    }

    private fun cancelWorkJobs() {
        refreshJob?.cancel()
        filterJob?.cancel()
        durationProbeJob?.cancel()
        subNovaJob?.cancel()
        importExportJob?.cancel()
        importExportJob = null
    }

    private fun showManagedDialog(dialog: AlertDialog) {
        activeDialog?.dismiss()
        if (isFinishing || isDestroyed) {
            activeDialog = null
            return
        }
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.show()
    }

    private fun cancelThumbWork() {
        if (::adapter.isInitialized) {
            adapter.cancelAllThumbJobs()
        }
        inFlightThumbs.values.forEach { it.cancel() }
        inFlightThumbs.clear()
        thumbWriteJobs.values.forEach { it.cancel() }
        thumbWriteJobs.clear()
    }

    private fun checkCooldownToast(
        prefix: String = "输错次数过多，请 ",
        suffix: String = " 秒后再试"
    ): Boolean {
        val rem = VaultAuth.cooldownRemainingMs(this)
        if (rem > 0L) {
            toast("$prefix${(rem + 999L) / 1000L}$suffix")
            return true
        }
        return false
    }

    private suspend fun <T> runVaultIo(
        fallbackError: String,
        onError: (suspend (Throwable) -> Unit)? = null,
        block: suspend () -> T
    ): Result<T> {
        val result = runCatching { withContext(Dispatchers.IO) { block() } }
        result.onFailure { e ->
            if (e is CancellationException) throw e
            onError?.invoke(e)
            toast(e.message ?: fallbackError)
        }
        return result
    }

    override fun onDestroy() {
        if (::b.isInitialized) {
            b.root.removeCallbacks(autoFingerprintRunnable)
        }
        activeDialog?.dismiss()
        activeDialog = null
        pendingImportUris = null
        cancelWorkJobs()
        cancelThumbWork()
        failedThumbIds.clear()
        thumbCache.evictAll()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 设置菜单（防窥 / 缩略图 / 密码）

    private fun applyPrivacyMask() {
        if (VaultAuth.isConfigured(this) || Prefs.vaultPrivacyMask(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun startImportVideos() {
        leavingForPicker = true
        runCatching { pickVideos.launch(arrayOf("video/*")) }
            .onFailure {
                leavingForPicker = false
                toast("打不开系统文件选择器")
            }
    }

    private fun showVaultSettingsMenu() {
        val thumbOn = Prefs.vaultShowThumbnails(this)
        val privacyOn = Prefs.vaultPrivacyMask(this)
        val hasPwd = VaultAuth.hasPassword(this)
        val items = mutableListOf(
            "导入本地视频" to { startImportVideos() },
            "导字幕（发送到 SubNova）" to { showSendToSubNovaPicker() },
            "列表缩略图：${if (thumbOn) "已开启" else "已关闭"}" to { toggleThumbnails() },
            "防窥模糊：${if (privacyOn) "已开启" else "已关闭"}" to { togglePrivacyMask() },
            (if (hasPwd) "修改密码" else "设置密码") to { showChangePasswordDialog() }
        )
        val opts = items.map { it.first }.toTypedArray()
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("私密空间设置")
                .setItems(opts) { _, which ->
                    items.getOrNull(which)?.second?.invoke()
                }
                .create()
        )
    }

    private fun togglePrivacyMask() {
        val next = !Prefs.vaultPrivacyMask(this)
        Prefs.setVaultPrivacyMask(this, next)
        applyPrivacyMask()
        toast(if (next) "已开启防窥模糊（禁止截屏与后台预览）" else "已关闭防窥模糊")
    }

    private fun makePasswordInput(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    private fun dialogInputBox(vararg views: View): LinearLayout {
        val pad = (20 * resources.displayMetrics.density).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            views.forEach { addView(it) }
        }
    }

    private fun showChangePasswordDialog() {
        val hasExisting = VaultAuth.hasPassword(this)
        val etOld = if (hasExisting) makePasswordInput("输入当前密码") else null
        val etNew = makePasswordInput("输入新密码（至少 4 位）")
        val etConfirm = makePasswordInput("再次输入新密码")
        val box = dialogInputBox(*listOfNotNull(etOld, etNew, etConfirm).toTypedArray())

        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle(if (hasExisting) "修改密码" else "设置密码")
                .setView(box)
                .setPositiveButton("保存") { _, _ ->
                    val oldPwd = etOld?.text?.toString().orEmpty()
                    val newPwd = etNew.text?.toString().orEmpty()
                    val confirmPwd = etConfirm.text?.toString().orEmpty()
                    VaultAuth.checkStrength(newPwd)?.let {
                        toast(it)
                        return@setPositiveButton
                    }
                    if (newPwd != confirmPwd) {
                        toast("两次输入的新密码不一致")
                        return@setPositiveButton
                    }
                    lifecycleScope.launch {
                        val ok = withContext(Dispatchers.Default) {
                            if (hasExisting && !VaultAuth.verify(this@VaultActivity, oldPwd)) {
                                false
                            } else {
                                VaultAuth.setPassword(this@VaultActivity, newPwd)
                                true
                            }
                        }
                        if (ok) {
                            configured = true
                            applyPrivacyMask()
                            toast(if (hasExisting) "密码已更新" else "密码已设置")
                        } else {
                            if (!checkCooldownToast("错误次数过多，请 ")) {
                                toast("当前密码不正确")
                            }
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .create()
        )
    }

    private fun isVideoItem(item: VaultStore.Item): Boolean =
        item.mime.startsWith("video/", ignoreCase = true) ||
            MediaExport.isVideo(File("x.${item.ext}"))

    private fun enterPickForSubNovaMode() {
        if (selectMode) setSelectMode(false)
        if (pickForSubNovaMode) return
        pickForSubNovaMode = true
        b.subNovaPickBar.visibility = View.VISIBLE
        b.tvBack.text = "✕ 取消"
        adapter.notifyModeChanged()
    }

    private fun exitPickForSubNovaMode() {
        if (!pickForSubNovaMode) return
        pickForSubNovaMode = false
        b.subNovaPickBar.visibility = View.GONE
        b.tvBack.text = if (selectMode) "✕ 取消" else "← 返回"
        adapter.notifyModeChanged()
    }

    private fun onSubNovaPickClick(item: VaultStore.Item) {
        if (!isVideoItem(item)) {
            toast("仅支持视频导字幕")
            return
        }
        exitPickForSubNovaMode()
        sendItemToSubNova(item)
    }

    private fun showSendToSubNovaPicker() {
        if (allItems.none { isVideoItem(it) }) {
            toast("当前没有可导字幕的视频")
            return
        }
        enterPickForSubNovaMode()
    }

    /** 切换列表缩略图显示开关并局部刷新可见条目 */
    private fun toggleThumbnails() {
        showThumbnails = !Prefs.vaultShowThumbnails(this)
        Prefs.setVaultShowThumbnails(this, showThumbnails)
        if (!showThumbnails) {
            cancelThumbWork()
            thumbCache.evictAll()
            lifecycleScope.launch(Dispatchers.IO) {
                VaultStore.clearThumbnails(this@VaultActivity)
            }
        }
        val count = adapter.itemCount
        if (count > 0) adapter.notifyItemRangeChanged(0, count)
        toast(if (showThumbnails) "已开启列表缩略图" else "已关闭列表缩略图")
    }

    // ---------------------------------------------------------------- 导入

    private fun importLocalVideos(uris: List<Uri>) {
        if (importExportJob?.isActive == true) {
            toast("正在执行导入或导出，请稍候…")
            return
        }
        importExportJob = lifecycleScope.launch {
            if (runVaultIo("私密空间索引不可写，无法导入") {
                    VaultStore.assertIndexWritable(this@VaultActivity)
                }.isFailure
            ) {
                return@launch
            }
            toast("正在导入 ${uris.size} 个视频…")
            val producedItems = CopyOnWriteArrayList<VaultStore.Item>()
            val registered = AtomicBoolean(false)
            try {
                val imported = withContext(Dispatchers.IO) {
                    val vaultDir = VaultStore.dir(this@VaultActivity)
                    val sem = Semaphore(2)
                    coroutineScope {
                        uris.map { uri ->
                            async(Dispatchers.IO) {
                                sem.withPermit {
                                    if (!isActive || !unlocked) return@withPermit null
                                    val displayName = queryDisplayName(uri) ?: "video_${System.currentTimeMillis()}.mp4"
                                    val ext = displayName.substringAfterLast('.', "mp4")
                                        .lowercase(Locale.ROOT)
                                        .ifBlank { "mp4" }
                                    if (ext in SKIP_IMPORT_EXTS) return@withPermit null
                                    val id = VaultStore.newId()
                                    val tmp = File(vaultDir, ".import_$id.$ext.tmp")
                                    try {
                                        if (!VaultCrypto.isAvailable()) return@withPermit null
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
                                        if (!isActive || !unlocked) return@withPermit null
                                        if (!copied || tmp.length() <= 0L) return@withPermit null
                                        val item = VaultStore.encryptFileToItem(
                                            context = this@VaultActivity,
                                            src = tmp,
                                            displayName = displayName,
                                            id = id,
                                            extOverride = ext,
                                            registerNow = false,
                                            deleteSourceOnSuccess = true,
                                            deleteSourceOnFailure = true,
                                            throwOnFailure = false
                                        )
                                        if (item != null) {
                                            if (!isActive || !unlocked) {
                                                runCatching { File(vaultDir, "${item.id}.vse").delete() }
                                                return@withPermit null
                                            }
                                            producedItems.add(item)
                                        }
                                        item
                                    } catch (e: CancellationException) {
                                        throw e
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
                if (!isActive || !unlocked) {
                    throw CancellationException("Vault locked during import")
                }
                if (imported.isNotEmpty()) {
                    val reg = runVaultIo(
                        fallbackError = "导入失败：私密空间索引写入失败",
                        onError = {
                            if (!registered.get()) {
                                withContext(NonCancellable + Dispatchers.IO) {
                                    val vaultDir = VaultStore.dir(this@VaultActivity)
                                    imported.forEach { item ->
                                        runCatching { File(vaultDir, "${item.id}.vse").delete() }
                                    }
                                }
                            }
                            refresh()
                        }
                    ) {
                        withContext(NonCancellable) {
                            VaultStore.registerMany(this@VaultActivity, imported)
                            registered.set(true)
                        }
                    }
                    if (reg.isFailure) return@launch
                }
                refresh()
                toast(
                    if (imported.isNotEmpty()) "已导入 ${imported.size} 个视频到私密空间（可手动删掉相册原文件）"
                    else "导入失败：无法读取所选文件"
                )
            } catch (e: CancellationException) {
                if (!registered.get() && producedItems.isNotEmpty()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        val vaultDir = VaultStore.dir(this@VaultActivity)
                        producedItems.forEach { item ->
                            runCatching { File(vaultDir, "${item.id}.vse").delete() }
                        }
                    }
                }
                throw e
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }.getOrNull()

    // ---------------------------------------------------------------- 锁屏

    private fun canStrongBiometric(): Boolean =
        BiometricManager.from(this)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
            BiometricManager.BIOMETRIC_SUCCESS

    private fun canDeviceCredentialFallback(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            BiometricManager.from(this)
                .canAuthenticate(BiometricManager.Authenticators.DEVICE_CREDENTIAL) ==
                BiometricManager.BIOMETRIC_SUCCESS

    private fun canBiometric(): Boolean =
        canStrongBiometric()

    private fun canAuthenticateForLegacyUpgrade(): Boolean =
        canStrongBiometric() || canDeviceCredentialFallback()

    private fun maybeScheduleAutoFingerprint() {
        if (!::b.isInitialized) return
        b.root.removeCallbacks(autoFingerprintRunnable)
        if (!unlocked &&
            biometricOk &&
            !autoPrompted &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            VaultAuth.cooldownRemainingMs(this) <= 0L
        ) {
            autoPrompted = true
            b.root.postDelayed(autoFingerprintRunnable, 450)
        }
    }

    private fun showLockScreen() {
        unlocked = false
        if (::b.isInitialized) {
            b.root.removeCallbacks(autoFingerprintRunnable)
        }
        cancelThumbWork()
        if (pickForSubNovaMode) exitPickForSubNovaMode()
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
        if (upgrading && !canAuthenticateForLegacyUpgrade()) {
            b.tvLockTitle.text = "无法验证旧保险库"
            b.tvLockHint.text = "当前设备没有可用的生物识别或锁屏凭据，无法验证原身份以补设密码。请先恢复系统生物识别/锁屏，或清空重来。"
            b.layoutPwd.visibility = View.GONE
            b.layoutPwd2.visibility = View.GONE
            b.btnUnlock.visibility = View.GONE
            b.btnFingerprint.visibility = View.GONE
            b.tvForgot.text = "清空重来"
            b.tvForgot.visibility = View.VISIBLE
            return
        }
        b.tvLockTitle.text = if (upgrading) "补一个密码" else "设置密码保护"
        b.tvLockHint.text = when {
            upgrading -> "这个保险库是旧版本建的，还没有密码。验证原身份后即可补设密码 —— 文件都在，不会被清掉。"
            biometricOk -> "设了密码之后，进来要验证密码或指纹。不设也能用，只是别人拿到手机点开就能看。"
            else -> "设了密码之后，进来要验证。不设也能用，只是别人拿到手机点开就能看。"
        }
        b.layoutPwd.visibility = View.VISIBLE
        b.layoutPwd2.visibility = View.VISIBLE
        b.btnUnlock.visibility = View.VISIBLE
        b.btnUnlock.text = if (upgrading) "保存密码" else "设置密码"
        b.btnFingerprint.visibility = View.GONE
        if (upgrading) {
            b.tvForgot.text = "清空重来"
            b.tvForgot.visibility = View.VISIBLE
        } else {
            b.tvForgot.visibility = View.GONE
        }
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

        maybeScheduleAutoFingerprint()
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

        val upgradingLegacy = configured && !VaultAuth.hasPassword(this)
        if (upgradingLegacy) {
            if (!canAuthenticateForLegacyUpgrade()) {
                toast("当前设备无可用生物识别或锁屏凭据，无法免认证接管，请清空重来")
                renderSetup(true)
                return
            }
            authenticateForLegacyUpgrade(pwd)
            return
        }

        commitNewPassword(pwd, upgrading = false)
    }

    private fun commitNewPassword(pwd: String, upgrading: Boolean) {
        authBusy = true
        b.btnUnlock.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    VaultAuth.setPassword(this@VaultActivity, pwd)
                }
                configured = true
                applyPrivacyMask()
                toast(if (upgrading) "密码已保存。请记牢，忘了只能清空" else "已创建。密码记牢，忘了只能清空")
                enterVault()
            } finally {
                authBusy = false
                b.btnUnlock.isEnabled = true
            }
        }
    }

    private fun authenticateForLegacyUpgrade(pwd: String) {
        val useStrong = canStrongBiometric()
        val useCredential = canDeviceCredentialFallback()
        if (!useStrong && !useCredential) {
            toast("当前设备无可用生物识别或锁屏凭据，无法免认证接管，请清空重来")
            renderSetup(true)
            return
        }

        authBusy = true
        b.btnUnlock.isEnabled = false
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    commitNewPassword(pwd, upgrading = true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    authBusy = false
                    b.btnUnlock.isEnabled = true
                    when (errorCode) {
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_USER_CANCELED,
                        BiometricPrompt.ERROR_CANCELED -> Unit
                        else -> toast(errString.toString())
                    }
                }
            }
        )

        val infoBuilder = BiometricPrompt.PromptInfo.Builder()
            .setTitle("验证身份以补设密码")
            .setConfirmationRequired(false)
        if (useStrong && useCredential && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            infoBuilder
                .setSubtitle("请通过生物识别或设备锁屏凭据验证原身份")
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
        } else if (useStrong) {
            infoBuilder
                .setSubtitle("请通过生物识别验证原身份")
                .setNegativeButtonText("取消")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        } else {
            infoBuilder
                .setSubtitle("请通过设备锁屏凭据验证原身份")
                .setAllowedAuthenticators(BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        }

        runCatching { prompt.authenticate(infoBuilder.build()) }
            .onFailure {
                authBusy = false
                b.btnUnlock.isEnabled = true
                toast("身份验证不可用：" + (it.message ?: ""))
            }
    }

    private fun unlockWithPassword() {
        if (checkCooldownToast()) return
        val pwd = b.etPwd.text?.toString().orEmpty()
        if (pwd.isEmpty()) {
            toast("先输密码")
            return
        }
        authBusy = true
        b.btnUnlock.isEnabled = false
        lifecycleScope.launch {
            try {
                val ok = withContext(Dispatchers.Default) {
                    VaultAuth.verify(this@VaultActivity, pwd)
                }
                if (ok) {
                    enterVault()
                } else {
                    if (!checkCooldownToast("输错次数过多，已锁定 ", " 秒")) {
                        val fails = VaultAuth.failCount(this@VaultActivity)
                        toast("密码不对" + if (fails >= 3) "（已错 $fails 次）" else "")
                    }
                    b.etPwd.setText("")
                }
            } finally {
                authBusy = false
                b.btnUnlock.isEnabled = true
            }
        }
    }

    private fun askFingerprint() {
        if (checkCooldownToast()) return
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
                    if (checkCooldownToast()) return
                    VaultAuth.clearFailures(this@VaultActivity)
                    enterVault()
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

        if (!canStrongBiometric()) {
            biometricOk = false
            b.btnFingerprint.visibility = View.GONE
            toast("这台设备没有可用的强生物识别，请使用密码解锁")
            return
        }
        val infoBuilder = BiometricPrompt.PromptInfo.Builder()
            .setTitle("解锁私密空间")
            .setSubtitle("也可以取消，改用密码")
            .setNegativeButtonText("用密码")
            .setConfirmationRequired(false)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)

        runCatching { prompt.authenticate(infoBuilder.build()) }
            .onFailure { toast("生物识别不可用：" + (it.message ?: "")) }
    }

    private fun enterVault() {
        if (::b.isInitialized) {
            b.root.removeCallbacks(autoFingerprintRunnable)
        }
        VaultSessionLock.markUnlocked()
        unlocked = true
        autoPrompted = false
        b.etPwd.setText("")
        b.etPwd2.setText("")
        b.lockView.visibility = View.GONE
        b.contentView.visibility = View.VISIBLE
        val pending = pendingImportUris
        pendingImportUris = null
        refresh()
        if (!pending.isNullOrEmpty()) {
            importLocalVideos(pending)
        }
    }

    private fun lock() {
        VaultSessionLock.lock()
        activeDialog?.dismiss()
        activeDialog = null
        importExportJob?.cancel()
        importExportJob = null
        val isConfigured = VaultAuth.isConfigured(this)
        if (isConfigured) {
            unlocked = false
        }
        cancelThumbWork()
        thumbCache.evictAll()
        lifecycleScope.launch(Dispatchers.IO) {
            VaultStore.clearTransientCaches(this@VaultActivity)
        }
        if (!isConfigured) return

        cancelWorkJobs()
        autoPrompted = false
        allItems = emptyList()
        displayedItems = emptyList()
        if (::adapter.isInitialized) {
            adapter.clearData()
        }
        searchQuery = ""
        if (::b.isInitialized && !b.etSearch.text.isNullOrEmpty()) {
            b.etSearch.setText("")
        }
        if (pickForSubNovaMode) exitPickForSubNovaMode()
        if (selectMode) setSelectMode(false)
        showLockScreen()
    }

    private fun confirmWipe() {
        showManagedDialog(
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
                        pendingImportUris = null
                        configured = false
                        autoPrompted = false
                        showLockScreen()
                        toast("已清空")
                    }
                }
                .setNegativeButton("取消", null)
                .create()
        )
    }

    // ---------------------------------------------------------------- 列表 / 搜索 / 排序 / 缓存

    private fun refresh() {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                VaultStore.all(this@VaultActivity)
            }
            if (!unlocked) return@launch
            allItems = loaded
            selectedIds.retainAll(loaded.mapTo(HashSet(loaded.size)) { it.id })
            applyFilterAndSort()
            updateSummary(lastHlsCacheBytes)
            updateBatchBar()

            // 后台统计断点缓存体积
            val cacheBytes = withContext(Dispatchers.IO) {
                VaultStore.hlsCacheSizeBytes(this@VaultActivity)
            }
            if (unlocked) {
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
            var writeError: Throwable? = null
            val updatedCount = withContext(Dispatchers.IO) {
                val sem = Semaphore(4)
                val pairs = coroutineScope {
                    pending.map { item ->
                        async(Dispatchers.IO) {
                            sem.withPermit {
                                val ds = VaultStore.openMediaSource(this@VaultActivity, item)
                                if (ds != null) {
                                    var mmr: MediaMetadataRetriever? = null
                                    val dur = try {
                                        mmr = MediaMetadataRetriever()
                                        mmr.setDataSource(ds)
                                        val d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                            ?.toLongOrNull() ?: 0L
                                        if (d > 0L) d else 0L
                                    } catch (_: Throwable) {
                                        0L
                                    } finally {
                                        runCatching { mmr?.release() }
                                        runCatching { ds.close() }
                                    }
                                    item.id to dur
                                } else {
                                    val path = VaultStore.playablePath(this@VaultActivity, item)
                                        ?: return@withPermit null
                                    item.id to VaultStore.probeDurationMs(File(path))
                                }
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
                if (pairs.isEmpty()) {
                    0
                } else {
                    runCatching {
                        VaultStore.updateDurationsMany(this@VaultActivity, pairs.toMap())
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        writeError = e
                    }.getOrDefault(0)
                }
            }
            writeError?.let { e ->
                toast(e.message ?: "更新视频时长失败")
            }
            if (updatedCount > 0 && unlocked) {
                val latest = withContext(Dispatchers.IO) { VaultStore.all(this@VaultActivity) }
                if (unlocked) {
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
        b.tvSummary.text = if (cacheBytes > 0L) {
            "$base · 断点缓存 ${HistoryStore.humanSize(cacheBytes)}"
        } else {
            base
        }
        b.tvClearCache.visibility = if (cacheBytes > 0L) View.VISIBLE else View.GONE
    }

    private fun confirmClearHlsCache() {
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
        showManagedDialog(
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
                .create()
        )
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
        if (enabled && pickForSubNovaMode) exitPickForSubNovaMode()
        selectMode = enabled
        selectedIds.clear()
        if (enabled && initialId != null) {
            selectedIds.add(initialId)
        }
        b.tvBack.text = if (enabled) "✕ 取消" else "← 返回"
        b.batchBar.visibility = if (enabled) View.VISIBLE else View.GONE
        updateBatchBar()
        adapter.notifyModeChanged()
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
        adapter.notifyModeChanged()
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
            runVaultIo("更新收藏状态失败") {
                VaultStore.setStarredMany(this@VaultActivity, ids, targetStar)
            }.onSuccess {
                refresh()
                toast(if (targetStar) "已收藏置顶" else "已取消收藏")
            }
        }
    }

    private fun sendItemToSubNova(target: VaultStore.Item) {
        if (!unlocked) return
        if (subNovaJob?.isActive == true) {
            toast("正在准备视频…")
            return
        }
        if (selectMode) setSelectMode(false)
        subNovaJob = lifecycleScope.launch {
            if (!MediaExport.isSubNovaInstalled(this@VaultActivity)) {
                toast("请先安装或升级到 SubNova v8.6")
                return@launch
            }
            val directPath = withContext(Dispatchers.IO) {
                VaultStore.playablePath(this@VaultActivity, target)
            }
            if (!unlocked) return@launch
            toast("正在准备视频…")
            val handoffDir = VaultStore.handoffDir(this@VaultActivity)
            val tmpFile = if (directPath != null) {
                withContext(Dispatchers.IO) {
                    val src = File(directPath)
                    val safeExt = target.ext.ifBlank { src.extension.ifBlank { "mp4" } }
                    val dst = File(handoffDir, "${target.id}_${System.nanoTime()}.$safeExt")
                    try {
                        if (!isActive || !unlocked) return@withContext null
                        MediaExport.copyFileZeroCopy(src, dst)
                        if (!isActive || !unlocked) {
                            runCatching { dst.delete() }
                            return@withContext null
                        }
                        dst
                    } catch (e: CancellationException) {
                        runCatching { dst.delete() }
                        throw e
                    } catch (_: Throwable) {
                        runCatching { dst.delete() }
                        null
                    }
                }
            } else {
                VaultStore.openTemp(this@VaultActivity, target, handoffDir)
            }
            if (tmpFile == null || !tmpFile.isFile) {
                if (unlocked) toast("准备视频失败")
                return@launch
            }
            if (!unlocked) {
                runCatching { tmpFile.delete() }
                return@launch
            }
            runCatching { tmpFile.setLastModified(System.currentTimeMillis()) }
            val handoffUri = runCatching {
                FileProvider.getUriForFile(this@VaultActivity, "${packageName}.fileprovider", tmpFile)
            }.getOrNull()
            VaultStore.markActiveHandoff(tmpFile, handoffUri, this@VaultActivity)
            val res = MediaExport.sendToSubNova(
                this@VaultActivity,
                tmpFile,
                target.name,
                target.mime
            )
            if (res != MediaExport.SubNovaSendResult.OK) {
                VaultStore.clearActiveHandoff(this@VaultActivity)
                runCatching { tmpFile.delete() }
                toast(
                    if (res == MediaExport.SubNovaSendResult.SUBNOVA_UNAVAILABLE) "请先安装或升级到 SubNova v8.6"
                    else "无法发送该视频"
                )
            }
        }
    }

    private fun batchExportSelected() {
        val targets = allItems.filter { it.id in selectedIds }
        if (targets.isEmpty()) return
        if (importExportJob?.isActive == true) {
            toast("正在执行导入或导出，请稍候…")
            return
        }
        toast("正在导出 ${targets.size} 个视频…")
        setSelectMode(false)
        importExportJob = lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val sem = Semaphore(2)
                coroutineScope {
                    targets.map { item ->
                        async(Dispatchers.IO) {
                            sem.withPermit {
                                if (!isActive || !unlocked) return@withPermit false
                                VaultStore.exportToDownloads(
                                    this@VaultActivity,
                                    item,
                                    shouldContinue = { unlocked }
                                ) != null
                            }
                        }
                    }.awaitAll().count { it }
                }
            }
            if (!unlocked) return@launch
            toast(
                if (ok == targets.size) "已导出 $ok 个视频到 下载/VidSave"
                else "导出完成：成功 $ok / ${targets.size}"
            )
        }
    }

    private fun confirmBatchDelete() {
        val ids = selectedIds.toSet()
        if (ids.isEmpty()) return
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("删掉选中的 ${ids.size} 个文件？")
                .setMessage("文件会直接删除，不可恢复。")
                .setPositiveButton("删除") { _, _ ->
                    lifecycleScope.launch {
                        runVaultIo("删除失败：私密空间索引写入失败") {
                            VaultStore.deleteMany(this@VaultActivity, ids)
                        }.onSuccess { removed ->
                            setSelectMode(false)
                            refresh()
                            toast("已删除 $removed 个文件")
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .create()
        )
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

    private fun showRenameDialog(item: VaultStore.Item) {
        val et = EditText(this).apply {
            setText(item.name)
            setSingleLine(true)
            setSelection(text.length)
        }
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("重命名")
                .setView(dialogInputBox(et))
                .setPositiveButton("保存") { _, _ ->
                    val newName = et.text?.toString().orEmpty().trim()
                    if (newName.isEmpty()) {
                        toast("名称不能为空")
                        return@setPositiveButton
                    }
                    lifecycleScope.launch {
                        runVaultIo("重命名失败：私密空间索引写入失败") {
                            VaultStore.rename(this@VaultActivity, item.id, newName)
                        }.onSuccess { ok ->
                            if (ok) {
                                refresh()
                                toast("已重命名")
                            }
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .create()
        )
    }

    /**
     * 缩略图加载：
     * 1. 磁盘 JPEG 缓存直读（无信号量阻塞）；
     * 2. 负缓存跳过已失败条目，并发去重避免重复解码与 .jpg.tmp 写冲突；
     * 3. MMR 硬件解码受 thumbDecodeSem(2) 节流，API 24-26 立即缩放到 320px 并回收原图；
     * 4. JPEG 压缩落盘移至异步，不阻塞当前帧渲染。
     */
    private suspend fun loadThumbnail(item: VaultStore.Item): Bitmap? {
        if (!unlocked || !showThumbnails) return null
        if (item.id in failedThumbIds) return null
        thumbCache.get(item.id)?.let { return it }

        val diskCache = VaultStore.thumbFile(this, item.id)
        val fromDisk = withContext(Dispatchers.IO) { decodeDiskThumbnail(diskCache) }
        if (fromDisk != null) {
            if (!unlocked || !showThumbnails) return null
            thumbCache.put(item.id, fromDisk)
            return fromDisk
        }

        val deferred = synchronized(inFlightThumbs) {
            inFlightThumbs[item.id] ?: lifecycleScope.async(Dispatchers.IO) {
                try {
                    thumbDecodeSem.withPermit {
                        decodeThumbnailFromVideo(item, diskCache)
                    }
                } finally {
                    inFlightThumbs.remove(item.id)
                }
            }.also { inFlightThumbs[item.id] = it }
        }

        val bmp = try {
            deferred.await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (bmp != null) {
            if (!unlocked || !showThumbnails) return null
            thumbCache.put(item.id, bmp)
        }
        return bmp
    }

    private fun decodeDiskThumbnail(diskCache: File): Bitmap? {
        if (!diskCache.isFile || diskCache.length() <= 0L) return null
        return runCatching { BitmapFactory.decodeFile(diskCache.absolutePath) }.getOrNull()
    }

    private fun decodeThumbnailFromVideo(item: VaultStore.Item, diskCache: File): Bitmap? {
        decodeDiskThumbnail(diskCache)?.let { return it }
        var mmr: MediaMetadataRetriever? = null
        var mediaSource: MediaDataSource? = null
        val bmp = try {
            mmr = MediaMetadataRetriever()
            mediaSource = VaultStore.openMediaSource(this, item)
            if (mediaSource != null) {
                mmr.setDataSource(mediaSource)
            } else {
                val path = VaultStore.playablePath(this, item)
                if (path == null) {
                    failedThumbIds.add(item.id)
                    return null
                }
                mmr.setDataSource(path)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                mmr.getScaledFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 180, 114)
            } else {
                mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?.let { VaultStore.scaleDownAndRecycle(it, THUMB_MAX_EDGE) }
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr?.release() }
            runCatching { mediaSource?.close() }
        }
        if (bmp == null) {
            failedThumbIds.add(item.id)
            return null
        }
        // 异步压缩落盘，不阻塞缩略图首帧返回；受锁屏状态与可取消 Job 约束
        if (showThumbnails && unlocked && !VaultSessionLock.isLocked()) {
            val writeJob = lifecycleScope.launch(Dispatchers.IO) {
                try {
                    if (!isActive || !showThumbnails || !unlocked || VaultSessionLock.isLocked()) return@launch
                    runCatching {
                        if (bmp.isRecycled) return@runCatching
                        val tmp = File(diskCache.parentFile, "${item.id}_${System.nanoTime()}.jpg.tmp")
                        try {
                            if (!isActive || !showThumbnails || !unlocked || VaultSessionLock.isLocked()) return@runCatching
                            FileOutputStream(tmp).use { out ->
                                bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                            }
                            if (!isActive || !showThumbnails || !unlocked || VaultSessionLock.isLocked()) {
                                runCatching { tmp.delete() }
                                return@runCatching
                            }
                            if (!tmp.renameTo(diskCache)) runCatching { tmp.delete() }
                        } finally {
                            if (tmp.exists()) runCatching { tmp.delete() }
                        }
                    }
                } finally {
                    thumbWriteJobs.remove(item.id, coroutineContext[Job])
                }
            }
            thumbWriteJobs.put(item.id, writeJob)?.cancel()
        }
        return bmp
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- Adapter

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {

        private val data = ArrayList<VaultStore.Item>()
        private val activeThumbJobs = ConcurrentHashMap.newKeySet<Job>()

        fun snapshot(): List<VaultStore.Item> = ArrayList(data)

        fun cancelAllThumbJobs() {
            activeThumbJobs.forEach { it.cancel() }
            activeThumbJobs.clear()
        }

        fun clearData() {
            cancelAllThumbJobs()
            if (data.isNotEmpty()) {
                data.clear()
                notifyDataSetChanged()
            }
        }

        fun applyDiff(items: List<VaultStore.Item>, diff: DiffUtil.DiffResult) {
            data.clear()
            data.addAll(items)
            diff.dispatchUpdatesTo(this)
        }

        fun notifyModeChanged() {
            val count = itemCount
            if (count > 0) notifyItemRangeChanged(0, count, PAYLOAD_MODE)
        }

        inner class Holder(val v: ItemVaultBinding) : RecyclerView.ViewHolder(v.root) {
            var thumbJob: Job? = null

            private fun renderThumb(bmp: Bitmap?) {
                if (bmp != null) {
                    v.tvIcon.visibility = View.GONE
                    v.ivThumb.visibility = View.VISIBLE
                    v.ivThumb.setImageBitmap(bmp)
                } else {
                    v.ivThumb.visibility = View.GONE
                    v.ivThumb.setImageDrawable(null)
                    v.tvIcon.visibility = View.VISIBLE
                }
            }

            fun bindMode(item: VaultStore.Item) {
                v.cbSelect.visibility = if (selectMode) View.VISIBLE else View.GONE
                v.cbSelect.isChecked = item.id in selectedIds
                v.btnPlay.visibility = if (selectMode || pickForSubNovaMode) View.GONE else View.VISIBLE
            }

            fun bind(item: VaultStore.Item) {
                thumbJob?.let {
                    activeThumbJobs.remove(it)
                    it.cancel()
                }
                thumbJob = null
                v.tvName.text = if (item.starred) "★ ${item.name}" else item.name
                val dur = item.durationText()
                v.tvMeta.text = if (dur.isNotEmpty()) {
                    "${item.sizeText()} · $dur · ${item.timeText()}"
                } else {
                    "${item.sizeText()} · ${item.timeText()}"
                }

                bindMode(item)

                if (showThumbnails && unlocked) {
                    v.ivThumb.tag = item.id
                    val cached = thumbCache.get(item.id)
                    if (cached != null) {
                        renderThumb(cached)
                    } else if (item.id in failedThumbIds) {
                        renderThumb(null)
                    } else {
                        renderThumb(null)
                        val job = lifecycleScope.launch {
                            val bmp = loadThumbnail(item)
                            if (!unlocked || v.ivThumb.tag != item.id || !showThumbnails) return@launch
                            renderThumb(bmp)
                        }
                        thumbJob = job
                        activeThumbJobs.add(job)
                        job.invokeOnCompletion { activeThumbJobs.remove(job) }
                    }
                } else {
                    renderThumb(null)
                }

                v.btnPlay.setOnClickListener {
                    if (pickForSubNovaMode) {
                        onSubNovaPickClick(item)
                    } else {
                        play(item, v.root)
                    }
                }
                v.root.setOnClickListener {
                    if (pickForSubNovaMode) {
                        onSubNovaPickClick(item)
                    } else if (selectMode) {
                        toggleItemSelection(item.id)
                        v.cbSelect.isChecked = item.id in selectedIds
                    } else {
                        play(item, v.root)
                    }
                }
                v.root.setOnLongClickListener {
                    if (pickForSubNovaMode) return@setOnLongClickListener true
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

        override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_MODE }) {
                holder.bindMode(data[position])
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onViewRecycled(holder: Holder) {
            holder.thumbJob?.let {
                activeThumbJobs.remove(it)
                it.cancel()
            }
            holder.thumbJob = null
            super.onViewRecycled(holder)
        }
    }
}
