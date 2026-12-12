package com.vidsave.app

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.vidsave.app.databinding.ActivityVaultPlayerBinding
import com.vidsave.app.util.CrashLog
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.VaultChunked
import com.vidsave.app.util.VaultChunkedDataSource
import com.vidsave.app.util.VaultSessionLock
import com.vidsave.app.util.VaultStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.min

/**
 * 播放私密空间里的视频（Media3 ExoPlayer）。
 *
 * 三条取源路径（按文件内容判断，不看元数据）：
 * 1. 明文媒体 → 直接把路径交给 ExoPlayer，零解密
 * 2. VSE2 分块加密 → [VaultChunkedDataSource] 流式按块解密，全程不落临时文件
 * 3. VSE1 整块加密 → 解到临时文件再播
 *
 * 交互：双击左/右半屏后退/快进 5 秒，长按 2 倍速，水平滑动拖进度并显示缩略图预览，
 * 单击显隐控制栏，倍速循环，横竖屏切换，断点续播，上一条/下一条切换，防窥遮罩。
 */
@UnstableApi
class VaultPlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "extra_path"
        const val EXTRA_MEDIA_ID = "extra_media_id"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_PLAYLIST_IDS = "extra_playlist_ids"

        private const val SEEK_STEP_MS = 5_000L

        /** 预览缩略图尺寸，小图解码快 */
        private const val PREVIEW_W = 320
        private const val PREVIEW_H = 180

        /** 长按加速用几倍速 */
        private const val BOOST_SPEED = 2f

        /** 水平划满全屏最多对应多少毫秒，防止短视频一划到底 */
        private const val MAX_SWIPE_MS = 180_000L

        /** 续播阈值：小于 2 秒不记，距结尾不足 5 秒或超过 95% 视为看完 */
        private const val RESUME_MIN_MS = 2_000L
        private const val RESUME_END_MARGIN_MS = 5_000L
        private const val RESUME_MIN_DURATION_MS = 10_000L
    }

    private data class ChunkedSource(val file: File, val header: VaultChunked.Header)

    private lateinit var b: ActivityVaultPlayerBinding
    private var player: ExoPlayer? = null
    private var chunkedFactory: VaultChunkedDataSource.Factory? = null
    private var tempPath: String? = null

    /** 当前播放源的真实文件路径，取预览帧要用；VSE2 流式没有路径 */
    private var currentPath: String? = null

    /** 当前私密视频 ID 与播放列表 */
    private var fromVault: Boolean = false
    private var currentMediaId: String? = null
    private var playlistIds: List<String> = emptyList()
    private var currentIndex: Int = -1
    private var loadJob: Job? = null
    private var prewarmJob: Job? = null
    @Volatile private var prewarmedId: String? = null
    @Volatile private var prewarmedPath: String? = null
    @Volatile private var prewarmedInfo: MediaInfo? = null

    private var playbackStarted = false
    private var releasedOnStop = false
    private var tickCount = 0
    private var lastRenderedSec = -1L
    private var lastDurationSec = -1L
    private var lastSavedPosMs = -1L
    private var resumedFromSavedMs = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var seeking = false

    // ---------------------------------------------------------------- 预览

    private val frameCache = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    /**
     * 预览专用单线程 + 常驻 Retriever。
     *
     * 每次取帧都 new 一个 MediaMetadataRetriever 再 setDataSource 的话，
     * 对百兆级 mp4 光解析 moov 就要几百毫秒。现在只开一次文件，之后反复 getScaledFrameAtTime。
     */
    private val previewExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vault-preview").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val previewContext = previewExecutor.asCoroutineDispatcher()

    private var previewWorker: Job? = null
    private val pendingKey = AtomicLong(-1L)

    private var previewRetriever: MediaMetadataRetriever? = null
    private var previewRetrieverPath: String? = null

    // ---------------------------------------------------------------- 倍速

    private val speeds = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 2f)
    private var speedIndex = 1

    // ---------------------------------------------------------------- 手势

    private val gesture by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val half = b.touchArea.width / 2f
                seekBy(if (e.x >= half) SEEK_STEP_MS else -SEEK_STEP_MS)
                return true
            }

            /** 单击切换控制栏：藏起来之后画面四周的黑条就没了 */
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                toggleControls()
                return true
            }

            /** 长按加速，松手恢复 —— 和 QQ 浏览器/主流播放器一致 */
            override fun onLongPress(e: MotionEvent) {
                if (touchMode != TOUCH_NONE) return
                if (player?.isPlaying != true) return

                boosting = true
                applySpeed(BOOST_SPEED)
                showHint("${labelOf(BOOST_SPEED)} 倍速播放中")
            }
        })
    }

    // 触摸手势状态（只保留水平拖动进度）
    private val TOUCH_NONE = 0
    private val TOUCH_SEEK = 1

    private var touchMode = TOUCH_NONE
    private var downX = 0f
    private var downY = 0f
    private var downProgress = 0L
    private var seekTargetMs = 0L
    private var boosting = false

    private val touchSlop by lazy {
        android.view.ViewConfiguration.get(this).scaledTouchSlop.toFloat()
    }

    private var controlsVisible = true
    private var stretchMode = false

    // ---------------------------------------------------------------- 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        try {
            super.onCreate(savedInstanceState)
            fromVault = !intent.getStringExtra(EXTRA_MEDIA_ID).isNullOrBlank()
            if (enforceSessionLock()) return
            setup()
        } catch (e: Throwable) {
            CrashLog.forceWrite(this, "VaultPlayerActivity.onCreate", e)
            runCatching {
                AlertDialog.Builder(this)
                    .setTitle("播放器启动失败")
                    .setMessage("${e.javaClass.name}\n\n${e.message}")
                    .setPositiveButton("返回") { _, _ -> finish() }
                    .setCancelable(false)
                    .show()
            }.onFailure { finish() }
        }
    }

    private fun setup() {
        b = ActivityVaultPlayerBinding.inflate(layoutInflater)
        setContentView(b.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Prefs.vaultPrivacyMask(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        b.tvTitle.text = intent.getStringExtra(EXTRA_TITLE).orEmpty()

        b.tvClose.setOnClickListener { finish() }
        b.btnPlay.setOnClickListener { togglePlay() }
        b.seekBar.setOnSeekBarChangeListener(seekListener)
        val savedSpeed = Prefs.playerSpeed(this)
        speedIndex = speeds.indices.minByOrNull { abs(speeds[it] - savedSpeed) } ?: 1
        b.btnSpeed.text = labelOf(speeds[speedIndex])

        b.btnSpeed.setOnClickListener { cycleSpeed() }
        b.btnScale.setOnClickListener { toggleScale() }
        b.btnPrev.setOnClickListener { switchBy(-1) }
        b.btnNext.setOnClickListener { switchBy(1) }
        b.tvRotate.setOnClickListener { toggleOrientation() }

        b.touchArea.setOnTouchListener { _, ev ->
            gesture.onTouchEvent(ev)
            handleGesture(ev)
        }

        // 顶部/底部控制栏及预览框避让系统栏、挖孔与横屏左右安全区
        val topLeftInit = b.topBar.paddingLeft
        val topTopInit = b.topBar.paddingTop
        val topRightInit = b.topBar.paddingRight
        val topBottomInit = b.topBar.paddingBottom
        val botLeftInit = b.bottomBar.paddingLeft
        val botTopInit = b.bottomBar.paddingTop
        val botRightInit = b.bottomBar.paddingRight
        val botBottomInit = b.bottomBar.paddingBottom
        val previewTopMarginInit =
            (b.previewBox.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            b.topBar.setPadding(
                topLeftInit + safe.left,
                topTopInit + safe.top,
                topRightInit + safe.right,
                topBottomInit
            )
            b.bottomBar.setPadding(
                botLeftInit + safe.left,
                botTopInit,
                botRightInit + safe.right,
                botBottomInit + safe.bottom
            )
            (b.previewBox.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val targetTop = previewTopMarginInit + safe.top
                if (lp.topMargin != targetTop) {
                    lp.topMargin = targetTop
                    b.previewBox.layoutParams = lp
                }
            }
            insets
        }
        ViewCompat.requestApplyInsets(b.root)
        hideSystemBars()
        syncRotateLabel()

        val mediaId = intent.getStringExtra(EXTRA_MEDIA_ID)
        val path = intent.getStringExtra(EXTRA_PATH)

        when {
            !mediaId.isNullOrBlank() -> {
                val passed = intent.getStringArrayListExtra(EXTRA_PLAYLIST_IDS)
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                playlistIds = if (passed.contains(mediaId)) {
                    passed
                } else {
                    VaultStore.all(this).map { it.id }
                }
                currentIndex = playlistIds.indexOf(mediaId)
                currentMediaId = mediaId
                updateNavButtons()
                startFromVault(mediaId)
            }

            !path.isNullOrBlank() -> {
                if (!File(path).isFile) {
                    fail("临时文件不见了，重新点一次播放")
                    return
                }
                tempPath = path
                updateNavButtons()
                b.pbLoading.visibility = View.VISIBLE
                loadJob = lifecycleScope.launch {
                    val info = withContext(previewContext) { inspectAndWarmPreview(path) }
                    startPlayer(info, path)
                }
            }

            else -> fail("没有要播放的内容（mediaId 和 path 都为空）")
        }
    }

    override fun onResume() {
        super.onResume()
        if (enforceSessionLock()) return
        if (releasedOnStop && ::b.isInitialized) {
            releasedOnStop = false
            val id = currentMediaId
            if (fromVault && !id.isNullOrBlank()) {
                startFromVault(id)
            } else {
                val path = intent.getStringExtra(EXTRA_PATH)
                if (!path.isNullOrBlank() && File(path).isFile) {
                    tempPath = path
                    b.pbLoading.visibility = View.VISIBLE
                    loadJob = lifecycleScope.launch {
                        val info = withContext(previewContext) { inspectAndWarmPreview(path) }
                        startPlayer(info, path)
                    }
                } else if (!path.isNullOrBlank()) {
                    finish()
                }
            }
        }
    }

    private fun enforceSessionLock(): Boolean {
        if (fromVault && VaultSessionLock.isLocked()) {
            loadJob?.cancel()
            loadJob = null
            prewarmJob?.cancel()
            prewarmJob = null
            handler.removeCallbacksAndMessages(null)
            runCatching { player?.release() }
            player = null
            chunkedFactory?.release()
            chunkedFactory = null
            playlistIds = emptyList()
            currentIndex = -1
            currentMediaId = null
            finish()
            return true
        }
        return false
    }

    override fun onPause() {
        saveCurrentPosition()
        runCatching { player?.pause() }
        if (::b.isInitialized) {
            b.btnPlay.text = "播放"
        }
        handler.removeCallbacks(tickRunnable)
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            saveCurrentPosition()
            handler.removeCallbacksAndMessages(null)
            loadJob?.cancel()
            loadJob = null
            prewarmJob?.cancel()
            prewarmJob = null
            pendingKey.set(-1L)
            previewWorker?.cancel()
            previewWorker = null
            frameCache.evictAll()
            runCatching {
                previewExecutor.execute {
                    runCatching { previewRetriever?.release() }
                    previewRetriever = null
                    previewRetrieverPath = null
                }
            }
            runCatching {
                player?.stop()
                player?.clearMediaItems()
            }
            chunkedFactory?.release()
            chunkedFactory = null
            deleteTempAsync(tempPath)
            tempPath = null
            currentPath = null
            playbackStarted = false
            releasedOnStop = true
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncRotateLabel()
        hideSystemBars()
        if (::b.isInitialized) {
            ViewCompat.requestApplyInsets(b.root)
        }
    }

    override fun onDestroy() {
        saveCurrentPosition()
        handler.removeCallbacksAndMessages(null)
        loadJob?.cancel()
        loadJob = null
        prewarmJob?.cancel()
        prewarmJob = null
        playbackStarted = false

        pendingKey.set(-1L)
        previewWorker?.cancel()
        previewWorker = null
        frameCache.evictAll()
        runCatching {
            previewExecutor.execute {
                runCatching { previewRetriever?.release() }
                previewRetriever = null
                previewRetrieverPath = null
            }
        }
        previewExecutor.shutdown()

        runCatching { player?.release() }
        player = null
        chunkedFactory?.release()
        chunkedFactory = null

        deleteTempAsync(tempPath)
        tempPath = null
        super.onDestroy()
    }

    private fun deleteTempAsync(path: String?) {
        if (path.isNullOrBlank()) return
        Thread({ runCatching { File(path).delete() } }, "vault-tmp-clean").start()
    }

    // ---------------------------------------------------------------- 上一条 / 下一条 & 续播

    private fun updateNavButtons() {
        val multi = playlistIds.size > 1 && currentIndex in playlistIds.indices
        val vis = if (multi) View.VISIBLE else View.GONE
        b.btnPrev.visibility = vis
        b.btnNext.visibility = vis
        if (multi) {
            val hasPrev = currentIndex > 0
            val hasNext = currentIndex < playlistIds.lastIndex
            b.btnPrev.isEnabled = hasPrev
            b.btnPrev.alpha = if (hasPrev) 1f else 0.35f
            b.btnNext.isEnabled = hasNext
            b.btnNext.alpha = if (hasNext) 1f else 0.35f
        }
    }

    private fun switchBy(delta: Int) {
        if (playlistIds.size <= 1 || currentIndex !in playlistIds.indices) return
        val target = currentIndex + delta
        if (target !in playlistIds.indices) {
            flashHint(if (delta < 0) "已经是第一条了" else "已经是最后一条了")
            return
        }

        saveCurrentPosition()

        handler.removeCallbacksAndMessages(null)
        loadJob?.cancel()
        loadJob = null
        prewarmJob?.cancel()
        prewarmJob = null
        pendingKey.set(-1L)
        previewWorker?.cancel()
        previewWorker = null
        frameCache.evictAll()

        runCatching {
            player?.stop()
            player?.clearMediaItems()
        }
        chunkedFactory?.release()
        chunkedFactory = null
        playbackStarted = false
        tickCount = 0
        lastRenderedSec = -1L
        lastDurationSec = -1L
        lastSavedPosMs = -1L
        resumedFromSavedMs = 0L
        currentPath = null

        deleteTempAsync(tempPath)
        tempPath = null

        b.seekBar.progress = 0
        b.tvTime.text = "00:00 / 00:00"
        b.previewBox.visibility = View.GONE

        currentIndex = target
        val nextId = playlistIds[target]
        currentMediaId = nextId
        val nextItem = VaultStore.findById(this, nextId)
        b.tvTitle.text = nextItem?.name.orEmpty()
        updateNavButtons()
        flashHint(if (delta < 0) "上一条" else "下一条")

        startFromVault(nextId)
    }

    private fun saveCurrentPosition() {
        val id = currentMediaId ?: return
        val p = player ?: return
        if (!playbackStarted) return
        val pos = runCatching { p.currentPosition }.getOrDefault(0L)
        val dur = runCatching { p.duration }.getOrDefault(0L)
        if (dur > 0L && (dur - pos < RESUME_END_MARGIN_MS || pos.toDouble() / dur.toDouble() >= 0.95)) {
            if (lastSavedPosMs != 0L) {
                lastSavedPosMs = 0L
                Prefs.clearPlaybackPosition(this, id)
            }
        } else if (pos > RESUME_MIN_MS) {
            if (lastSavedPosMs < 0L || abs(pos - lastSavedPosMs) >= 2_000L) {
                lastSavedPosMs = pos
                Prefs.setPlaybackPositionMs(this, id, pos)
            }
        }
    }

    // ---------------------------------------------------------------- 取源

    private fun startFromVault(id: String) {
        b.pbLoading.visibility = View.VISIBLE
        loadJob = lifecycleScope.launch {
            val (all, item) = withContext(Dispatchers.IO) {
                val list = VaultStore.all(this@VaultPlayerActivity)
                list to VaultStore.findById(this@VaultPlayerActivity, id)
            }
            if (item == null) {
                fail("找不到这条记录。\n\nid = $id\n库里共 ${all.size} 条")
                return@launch
            }
            if (b.tvTitle.text.isNullOrBlank()) {
                b.tvTitle.text = item.name
            }

            val (f, directPath, vse2Header) = withContext(Dispatchers.IO) {
                val file = VaultStore.dataFile(this@VaultPlayerActivity, item)
                val direct = VaultStore.playablePath(this@VaultPlayerActivity, item)
                val hdr = if (direct == null) VaultChunked.openHeader(file) else null
                Triple(file, direct, hdr)
            }

            if (directPath != null) {
                val cached = if (prewarmedId == id && prewarmedPath == directPath) prewarmedInfo else null
                if (cached != null && cached.ok) {
                    prewarmedId = null
                    prewarmedPath = null
                    prewarmedInfo = null
                }
                // 零阻塞秒播：直接拉起 ExoPlayer（尺寸由 onVideoSizeChanged 自动回调），预览帧解码器改后台异步预热
                startPlayer(cached, directPath)
                lifecycleScope.launch(previewContext) {
                    runCatching { ensureRetriever(directPath) }
                }
                return@launch
            }

            // VSE2：流式解密，不落临时文件
            if (vse2Header != null) {
                startPlayer(null, null, ChunkedSource(f, vse2Header))
                return@launch
            }

            val out = VaultStore.openTemp(this@VaultPlayerActivity, item)
            if (out == null) {
                fail(
                    "解密失败。\n\n文件：${f.name}\n存在：${f.isFile}\n" +
                        "大小：${if (f.isFile) f.length() else 0} 字节\n" +
                        "头部：${hexHead(f)}\n" +
                        "记录标记：encrypted=${item.encrypted}, ext=${item.ext}\n\n" +
                        "可能是密钥已经不匹配（重装过、清过数据都会这样）。"
                )
                return@launch
            }
            tempPath = out.absolutePath
            val info = withContext(previewContext) { inspectAndWarmPreview(out.absolutePath) }
            if (!info.ok) {
                val head = hexHead(out)
                deleteTempAsync(tempPath)
                tempPath = null
                fail("解密出来了但 ExoPlayer 仍读不了：$head")
                return@launch
            }
            startPlayer(info, out.absolutePath)
        }
    }


    /** 后台静默预探测下一条视频的尺寸与可解码性，切「下一条」时跳过阻塞探测直接秒播 */
    private fun prewarmNext() {
        val nextIdx = currentIndex + 1
        if (nextIdx !in playlistIds.indices) return
        val nextId = playlistIds[nextIdx]
        if (prewarmedId == nextId && prewarmedInfo?.ok == true) return

        prewarmJob?.cancel()
        prewarmJob = lifecycleScope.launch(Dispatchers.IO) {
            val nextItem = VaultStore.findById(this@VaultPlayerActivity, nextId) ?: return@launch
            val path = VaultStore.playablePath(this@VaultPlayerActivity, nextItem) ?: return@launch
            val info = probeMediaInfoStateless(path)
            if (info.ok) {
                prewarmedId = nextId
                prewarmedPath = path
                prewarmedInfo = info
            }
        }
    }

    private fun probeMediaInfoStateless(path: String): MediaInfo {
        var mmr: MediaMetadataRetriever? = null
        return try {
            mmr = MediaMetadataRetriever()
            mmr.setDataSource(path)
            val duration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val rawW = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawH = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val rotated = rotation == 90 || rotation == 270
            MediaInfo(
                ok = duration > 0 && rawW > 0 && rawH > 0,
                width = if (rotated) rawH else rawW,
                height = if (rotated) rawW else rawH
            )
        } catch (_: Throwable) {
            MediaInfo(false, 0, 0)
        } finally {
            runCatching { mmr?.release() }
        }
    }

    private data class MediaInfo(val ok: Boolean, val width: Int, val height: Int)

    /**
     * 在预览专用线程里探测可解码性 + 取真实显示尺寸，并直接保留同一个
     * [MediaMetadataRetriever] 作为常驻预览实例，避免拖动进度条时二次解析 moov。
     * 必须处理 rotation：竖拍视频常按「横屏 + rotation=90」存。
     */
    private fun inspectAndWarmPreview(path: String): MediaInfo = runCatching {
        val mmr = ensureRetriever(path) ?: return@runCatching MediaInfo(false, 0, 0)

        val duration =
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val rawW =
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        val rawH =
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        val rotation =
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0

        val rotated = rotation == 90 || rotation == 270
        MediaInfo(
            ok = duration > 0 && rawW > 0 && rawH > 0,
            width = if (rotated) rawH else rawW,
            height = if (rotated) rawW else rawH
        )
    }.getOrDefault(MediaInfo(false, 0, 0))

    // ---------------------------------------------------------------- 播放

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            val exo = player ?: return
            if (state == Player.STATE_READY && !playbackStarted) {
                playbackStarted = true
                b.pbLoading.visibility = View.GONE
                applySpeed(speeds[speedIndex])
                b.btnPlay.text = if (exo.isPlaying || exo.playWhenReady) "暂停" else "播放"

                val id = currentMediaId
                val dur = exo.duration
                if (id != null && dur > 0L) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        VaultStore.updateDuration(this@VaultPlayerActivity, id, dur)
                    }
                    val saved = resumedFromSavedMs
                    if (saved > RESUME_MIN_MS) {
                        if (dur > RESUME_MIN_DURATION_MS && saved < dur - RESUME_END_MARGIN_MS) {
                            lastSavedPosMs = saved
                            flashHint("已续播至 ${fmt(saved)}")
                        } else {
                            exo.seekTo(0L)
                            Prefs.clearPlaybackPosition(this@VaultPlayerActivity, id)
                            lastSavedPosMs = 0L
                        }
                    }
                }

                updateProgressUi(force = true)
                exo.playWhenReady = true
                prewarmNext()
            }
            if (state == Player.STATE_ENDED) {
                handler.removeCallbacks(tickRunnable)
                currentMediaId?.let { Prefs.clearPlaybackPosition(this@VaultPlayerActivity, it) }
                lastSavedPosMs = 0L
                playbackStarted = false
                if (currentIndex + 1 in playlistIds.indices) {
                    switchBy(1)
                } else {
                    finish()
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            b.btnPlay.text = if (isPlaying) "暂停" else "播放"
            handler.removeCallbacks(tickRunnable)
            if (isPlaying) {
                tick()
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                b.surface.setVideoSize(videoSize.width, videoSize.height)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val causeInfo = error.cause?.let { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
            val detail = if (causeInfo != null) "\n底层原因：$causeInfo" else ""
            fail("播放失败（${error.errorCodeName}）。$detail\n\nMKV 这类容器 ExoPlayer 一般支持，失败多半是文件损坏。")
        }
    }

    private fun getOrCreatePlayer(): ExoPlayer {
        player?.let { return it }
        // 本地/VSE2 专属极速起播缓冲策略：首帧与 seek 起播阈值压至 150ms/350ms，拖拽对齐最近关键帧
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 150, 350)
            .build()
        val exo = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .build()
        exo.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        exo.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true
        )
        exo.setHandleAudioBecomingNoisy(true)
        exo.setVideoSurfaceView(b.surface)
        exo.addListener(playerListener)
        player = exo
        return exo
    }

    private fun startPlayer(info: MediaInfo?, path: String?, chunked: ChunkedSource? = null) {
        currentPath = path
        playbackStarted = false
        tickCount = 0
        lastRenderedSec = -1L
        lastDurationSec = -1L
        lastSavedPosMs = -1L
        resumedFromSavedMs = 0L
        handler.removeCallbacks(tickRunnable)

        if (path == null && chunked == null) {
            fail("没有可播放的媒体源")
            return
        }

        val exo = getOrCreatePlayer()
        exo.stop()
        exo.clearMediaItems()
        chunkedFactory?.release()
        chunkedFactory = null

        if (info != null && info.width > 0 && info.height > 0) {
            b.surface.setVideoSize(info.width, info.height)
        }

        if (chunked != null) {
            val factory = VaultChunkedDataSource.Factory(chunked.file, chunked.header)
            chunkedFactory = factory
            val mediaItem = MediaItem.fromUri(Uri.parse("vse2://vault/${chunked.header.plainSize}"))
            val source = ProgressiveMediaSource.Factory(factory).createMediaSource(mediaItem)
            exo.setMediaSource(source)
        } else {
            exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(path!!))))
        }

        // 续播定位提前至 prepare() 之前，直接从断点起播避免首帧二次解码
        val saved = currentMediaId?.let { Prefs.playbackPositionMs(this, it) } ?: 0L
        if (saved > RESUME_MIN_MS) {
            resumedFromSavedMs = saved
            exo.seekTo(saved)
        }

        runCatching {
            exo.prepare()
            exo.playWhenReady = true
        }.onFailure {
            fail("打开失败：${it.javaClass.simpleName} — ${it.message}")
        }
    }

    // ---------------------------------------------------------------- 控制

    /**
     * 手势分流（双击和长按由 [gesture] 处理）：
     * - 水平滑动 → 拖进度，带时间提示和画面预览
     * - 竖直滑动不接管，留白
     *
     * 方向判定要求水平位移超过竖直位移 1.2 倍，避免斜着滑误触发。
     */
    private fun handleGesture(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                downProgress = player?.currentPosition ?: 0L
                touchMode = TOUCH_NONE
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                val w = b.touchArea.width.coerceAtLeast(1)

                if (touchMode == TOUCH_NONE) {
                    if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.2f) {
                        touchMode = TOUCH_SEEK
                        seeking = true
                        b.previewBox.visibility = View.VISIBLE
                    }
                }

                if (touchMode == TOUCH_SEEK) {
                    val dur = player?.duration ?: 0L
                    if (dur <= 0L) return true

                    // 划满全宽 = 半个时长，但最多 3 分钟，免得短视频一划就到头
                    val span = min(dur / 2, MAX_SWIPE_MS)
                    val delta = (dx / w * span.toFloat()).toLong()
                    seekTargetMs = (downProgress + delta).coerceIn(0L, dur)

                    b.tvTime.text = "${fmt(seekTargetMs)} / ${fmt(dur)}"
                    showHint("${fmt(seekTargetMs)} / ${fmt(dur)}")
                    requestPreview(seekTargetMs)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (touchMode == TOUCH_SEEK) {
                    if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        runCatching { player?.seekTo(seekTargetMs) }
                        b.seekBar.progress = seekTargetMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    }
                    b.previewBox.visibility = View.GONE
                    seeking = false
                }

                if (boosting) {
                    boosting = false
                    applySpeed(speeds[speedIndex])
                    fadeOutHint()
                }

                if (touchMode != TOUCH_NONE) fadeOutHint()
                touchMode = TOUCH_NONE
            }
        }
        return true
    }

    /** 单击画面：显示/隐藏控制栏，藏起来后四周只剩视频本身 */
    private fun toggleControls() {
        controlsVisible = !controlsVisible
        if (controlsVisible) updateProgressUi(force = true)
        val target = if (controlsVisible) 1f else 0f

        listOf(b.topBar, b.bottomBar).forEach { bar ->
            bar.animate().cancel()
            if (controlsVisible) bar.visibility = View.VISIBLE
            bar.animate()
                .alpha(target)
                .setDuration(200)
                .withEndAction { if (!controlsVisible) bar.visibility = View.GONE }
                .start()
        }
    }

    /** 适应（保比例留黑边）↔ 铺满（不留黑边但会变形） */
    private fun toggleScale() {
        stretchMode = !stretchMode
        b.surface.stretch = stretchMode
        b.btnScale.text = if (stretchMode) "铺满" else "适应"
        flashHint(if (stretchMode) "铺满：不留黑边，画面会变形" else "适应：保持原比例")
    }

    private fun togglePlay() {
        val p = player ?: return
        runCatching {
            if (p.isPlaying) {
                p.pause()
                saveCurrentPosition()
                b.btnPlay.text = "播放"
            } else {
                p.play()
                applySpeed(speeds[speedIndex])
                b.btnPlay.text = "暂停"
            }
        }
    }

    /** 前后跳转，双击和按钮共用 */
    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration
        if (dur <= 0L) return

        val target = (p.currentPosition + deltaMs).coerceIn(0L, dur)
        runCatching { p.seekTo(target) }

        b.seekBar.progress = target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        b.tvTime.text = "${fmt(target)} / ${fmt(dur)}"

        flashHint(if (deltaMs > 0) "快进 5 秒" else "后退 5 秒")
    }

    /** 持续显示（滑动过程中用），不自动消失 */
    private fun showHint(text: String) {
        val v = b.tvSeekHint
        v.animate().cancel()
        v.alpha = 1f
        v.visibility = View.VISIBLE
        v.text = text
    }

    private fun fadeOutHint() {
        val v = b.tvSeekHint
        v.animate().cancel()
        v.animate()
            .alpha(0f)
            .setDuration(260)
            .withEndAction { v.visibility = View.GONE }
            .start()
    }

    /** 一闪而过（双击、倍速切换、续播提示用） */
    private fun flashHint(text: String) {
        val v = b.tvSeekHint
        v.text = text
        v.visibility = View.VISIBLE
        v.animate().cancel()
        v.alpha = 1f
        v.animate()
            .alpha(0f)
            .setStartDelay(550)
            .setDuration(280)
            .withEndAction { v.visibility = View.GONE }
            .start()
    }

    private fun cycleSpeed() {
        val p = player ?: return

        val next = (speedIndex + 1) % speeds.size
        val speed = speeds[next]

        val ok = runCatching {
            val wasPlaying = p.isPlaying
            applySpeed(speed)
            if (!wasPlaying) p.pause()
        }.isSuccess

        if (ok) {
            speedIndex = next
            b.btnSpeed.text = labelOf(speed)
            Prefs.setPlayerSpeed(this, speed)
        } else {
            flashHint("这台设备不支持倍速")
        }
    }

    private fun applySpeed(speed: Float) {
        val p = player ?: return
        runCatching { p.setPlaybackSpeed(speed) }
    }

    private fun labelOf(speed: Float): String = when (speed) {
        1f -> "1.0x"
        2f -> "2.0x"
        else -> "${speed}x"
    }


    private fun toggleOrientation() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    private fun syncRotateLabel() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        b.tvRotate.text = if (landscape) "竖屏" else "横屏"
    }

    // ---------------------------------------------------------------- 进度 & 预览

    private val tickRunnable = Runnable { tick() }

    private fun updateProgressUi(force: Boolean) {
        val p = player ?: return
        runCatching {
            val dur = p.duration
            val pos = p.currentPosition
            if (dur > 0L) {
                val d = dur.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                if (b.seekBar.max != d) b.seekBar.max = d
                if (controlsVisible || force) {
                    b.seekBar.progress = pos.coerceIn(0L, d.toLong()).toInt()
                    val posSec = pos / 1000L
                    val durSec = dur / 1000L
                    if (force || posSec != lastRenderedSec || durSec != lastDurationSec) {
                        lastRenderedSec = posSec
                        lastDurationSec = durSec
                        b.tvTime.text = "${fmt(pos)} / ${fmt(dur)}"
                    }
                }
            }
        }
    }

    private fun tick() {
        val p = player ?: return
        if (!seeking) {
            updateProgressUi(force = false)
            tickCount++
            if (tickCount % 12 == 0) {
                saveCurrentPosition()
            }
        }
        if (p.isPlaying) {
            handler.postDelayed(tickRunnable, 400)
        }
    }

    private val seekListener = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
            if (!fromUser) return

            val dur = runCatching { player?.duration ?: 0L }.getOrDefault(0L)
            b.tvTime.text = "${fmt(progress.toLong())} / ${fmt(dur)}"
            requestPreview(progress.toLong())
        }

        override fun onStartTrackingTouch(sb: SeekBar?) {
            seeking = true
            b.previewBox.visibility = View.VISIBLE
            // 立刻给一帧，别让预览框空着
            sb?.progress?.let { requestPreview(it.toLong()) }
        }

        override fun onStopTrackingTouch(sb: SeekBar?) {
            seeking = false
            b.previewBox.visibility = View.GONE
            pendingKey.set(-1L)
            runCatching { player?.seekTo((sb?.progress ?: 0).toLong()) }
        }
    }

    /**
     * 拖到哪就取那一帧。
     *
     * 关键设计：
     * - 只把**最新**位置放进 [pendingKey]，worker 循环取走最新的，中间那些直接丢
     * - Retriever 常驻，同一个文件只 setDataSource 一次
     * - 取 320x180 的小图（getScaledFrameAtTime），解码量降到 1/10
     * - 按 800ms 粒度缓存，来回拖不重复解
     */
    private fun requestPreview(positionMs: Long) {
        b.tvPreviewTime.text = fmt(positionMs)

        val path = currentPath ?: return
        val key = (positionMs / 800) * 800
        val cacheKey = "$path#$key"

        frameCache.get(cacheKey)?.let { bmp ->
            b.ivPreview.setImageBitmap(bmp)
            return
        }

        pendingKey.set(key)
        ensurePreviewWorker(path)
    }

    private fun ensurePreviewWorker(path: String) {
        if (previewWorker?.isActive == true) return

        previewWorker = lifecycleScope.launch(previewContext) {
            while (isActive) {
                val key = pendingKey.getAndSet(-1L)
                if (key < 0L) break
                if (!seeking || currentPath != path) break

                val bmp = grabFrame(path, key) ?: continue
                frameCache.put("$path#$key", bmp)

                withContext(Dispatchers.Main) {
                    if (seeking && currentPath == path) b.ivPreview.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun grabFrame(path: String, keyMs: Long): Bitmap? = runCatching {
        val mmr = ensureRetriever(path) ?: return@runCatching null
        val timeUs = keyMs * 1000

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            mmr.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                PREVIEW_W,
                PREVIEW_H
            )
        } else {
            mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?.let { scaleDownAndRecycle(it, PREVIEW_W, PREVIEW_H) }
        }
    }.getOrNull()

    private fun scaleDownAndRecycle(src: Bitmap, maxW: Int, maxH: Int): Bitmap {
        val w = src.width
        val h = src.height
        if ((w <= maxW && h <= maxH) || w <= 0 || h <= 0) return src
        val ratio = minOf(maxW.toFloat() / w.toFloat(), maxH.toFloat() / h.toFloat())
        val dstW = (w * ratio).toInt().coerceAtLeast(1)
        val dstH = (h * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, dstW, dstH, true)
        if (scaled !== src) {
            src.recycle()
        }
        return scaled
    }

    /** 只在预览线程里调用，不存在跨线程复用问题 */
    private fun ensureRetriever(path: String): MediaMetadataRetriever? {
        previewRetriever?.let { if (previewRetrieverPath == path) return it }

        runCatching { previewRetriever?.release() }
        previewRetriever = null
        previewRetrieverPath = null

        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            previewRetriever = mmr
            previewRetrieverPath = path
            mmr
        } catch (_: Throwable) {
            runCatching { mmr.release() }
            null
        }
    }

    // ---------------------------------------------------------------- 杂项

    private fun fmt(ms: Long): String {
        if (ms <= 0) return "00:00"
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    private fun hexHead(file: File): String = runCatching {
        if (!file.isFile || file.length() < 4) return@runCatching "（空文件）"
        FileInputStream(file).use { fis ->
            val buf = ByteArray(12)
            val n = fis.read(buf)
            if (n <= 0) "（读不到）" else buf.take(n).joinToString(" ") { "%02X".format(it) }
        }
    }.getOrDefault("（读取失败）")

    private fun fail(msg: String) {
        handler.removeCallbacksAndMessages(null)
        runCatching { player?.release() }
        player = null
        chunkedFactory?.release()
        chunkedFactory = null
        b.pbLoading.visibility = View.GONE

        runCatching {
            AlertDialog.Builder(this)
                .setTitle("打不开这个视频")
                .setMessage(msg)
                .setPositiveButton("返回") { _, _ -> finish() }
                .setCancelable(false)
                .show()
        }.onFailure { finish() }
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
