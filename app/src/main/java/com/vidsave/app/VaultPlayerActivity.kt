package com.vidsave.app

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.vidsave.app.databinding.ActivityVaultPlayerBinding
import com.vidsave.app.util.CrashLog
import com.vidsave.app.util.VaultChunked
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
 * 播放私密空间里的视频。
 *
 * 三条取源路径（按文件内容判断，不看元数据）：
 * 1. 明文媒体 → 直接把路径交给播放器，零解密
 * 2. VSE2 分块加密 → 流式 MediaDataSource，按块解
 * 3. VSE1 整块加密 → 解到临时文件再播
 *
 * 交互：双击左/右半屏后退/快进 5 秒，拖进度条看画面预览，倍速，横竖屏切换。
 */
class VaultPlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "extra_path"
        const val EXTRA_MEDIA_ID = "extra_media_id"
        const val EXTRA_TITLE = "extra_title"

        private const val SEEK_STEP_MS = 5_000L

        /** 预览缩略图尺寸，小图解码快 */
        private const val PREVIEW_W = 320
        private const val PREVIEW_H = 180

        /** 长按加速用几倍速 */
        private const val BOOST_SPEED = 2f

        /** 水平划满全屏最多对应多少毫秒，防止短视频一划到底 */
        private const val MAX_SWIPE_MS = 180_000
    }

    private lateinit var b: ActivityVaultPlayerBinding
    private var player: MediaPlayer? = null
    private var source: VaultChunked.MediaSource? = null
    private var tempPath: String? = null

    /** 当前播放源的真实文件路径，取预览帧要用；VSE2 流式没有路径 */
    private var currentPath: String? = null

    private var pendingPrepare: ((MediaPlayer) -> Unit)? = null
    private var surfaceAttached = false

    private val handler = Handler(Looper.getMainLooper())
    private var seeking = false

    // ---------------------------------------------------------------- 预览

    private val frameCache = object : LruCache<Long, Bitmap>(24) {
        override fun sizeOf(key: Long, value: Bitmap): Int = 1
    }

    /**
     * 预览专用单线程 + 常驻 Retriever。
     *
     * 之前每次取帧都 new 一个 MediaMetadataRetriever 再 setDataSource，
     * 对百兆级 mp4 光解析 moov 就要几百毫秒 —— 这才是"不灵敏"的真凶，
     * 跟手机性能没关系。现在只开一次文件，之后反复 getScaledFrameAtTime。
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
    private var downProgress = 0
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
        b.tvTitle.text = intent.getStringExtra(EXTRA_TITLE).orEmpty()

        b.tvClose.setOnClickListener { finish() }
        b.btnPlay.setOnClickListener { togglePlay() }
        b.seekBar.setOnSeekBarChangeListener(seekListener)
        b.btnSpeed.setOnClickListener { cycleSpeed() }
        b.btnScale.setOnClickListener { toggleScale() }
        b.tvRotate.setOnClickListener { toggleOrientation() }
        b.btnBack5.setOnClickListener { seekBy(-SEEK_STEP_MS) }
        b.btnFwd5.setOnClickListener { seekBy(SEEK_STEP_MS) }

        b.touchArea.setOnTouchListener { _, ev ->
            gesture.onTouchEvent(ev)
            handleGesture(ev)
        }

        hideSystemBars()
        syncRotateLabel()

        val mediaId = intent.getStringExtra(EXTRA_MEDIA_ID)
        val path = intent.getStringExtra(EXTRA_PATH)

        when {
            !mediaId.isNullOrBlank() -> startFromVault(mediaId)

            !path.isNullOrBlank() -> {
                if (!File(path).isFile) {
                    fail("临时文件不见了，重新点一次播放")
                    return
                }
                tempPath = path
                b.pbLoading.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val info = withContext(previewContext) { inspectAndWarmPreview(path) }
                    startPlayer(info, path) { it.setDataSource(path) }
                }
            }

            else -> fail("没有要播放的内容（mediaId 和 path 都为空）")
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncRotateLabel()
        hideSystemBars()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        pendingPrepare = null
        surfaceAttached = false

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

        runCatching {
            player?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        player = null
        runCatching { source?.close() }
        source = null
        tempPath?.let { p ->
            Thread({ runCatching { File(p).delete() } }, "vault-tmp-clean").start()
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 取源

    private fun startFromVault(id: String) {
        val all = VaultStore.all(this)
        val item = all.firstOrNull { it.id == id }
        if (item == null) {
            fail("找不到这条记录。\n\nid = $id\n库里共 ${all.size} 条")
            return
        }

        val f = VaultStore.dataFile(this, item)
        val directPath = VaultStore.playablePath(this, item)
        if (directPath != null) {
            b.pbLoading.visibility = View.VISIBLE
            lifecycleScope.launch {
                val info = withContext(previewContext) { inspectAndWarmPreview(directPath) }
                if (!info.ok) {
                    fail(
                        "系统播放器读不了这个文件。\n\n文件：${f.name}\n" +
                            "大小：${f.length()} 字节\n头部：${hexHead(f)}\n\n" +
                            "头部不是标准 mp4/mkv 的话，多半是加密残留格式。"
                    )
                    return@launch
                }
                startPlayer(info, directPath) { it.setDataSource(directPath) }
            }
            return
        }

        val src = VaultStore.openMediaSource(this, item)
        if (src != null) {
            source = src
            // 流式数据源没有文件路径，预览帧取不了
            startPlayer(null, null) { it.setDataSource(src) }
            return
        }

        lifecycleScope.launch {
            b.pbLoading.visibility = View.VISIBLE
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
            val info = withContext(previewContext) { inspectAndWarmPreview(out.absolutePath) }
            if (!info.ok) {
                fail("解密出来了但系统播放器仍读不了：${hexHead(out)}")
                return@launch
            }
            tempPath = out.absolutePath
            startPlayer(info, out.absolutePath) { it.setDataSource(out.absolutePath) }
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

    /**
     * **不能**在 onCreate 里直接 setDisplay —— 那时 SurfaceView 的 surface 还没创建，
     * 会抛 IllegalArgumentException: The surface has been released。必须等 surfaceCreated。
     */
    private fun startPlayer(
        info: MediaInfo?,
        path: String?,
        prepare: (MediaPlayer) -> Unit
    ) {
        currentPath = path

        val p = MediaPlayer()
        player = p
        pendingPrepare = prepare
        surfaceAttached = false

        if (info != null && info.width > 0 && info.height > 0) {
            b.surface.setVideoSize(info.width, info.height)
        }

        // 以播放器实际上报的尺寸为准（元数据里的 rotation 有时和真实渲染方向不一致）
        p.setOnVideoSizeChangedListener { _, width, height ->
            if (width > 0 && height > 0) b.surface.setVideoSize(width, height)
        }

        p.setOnPreparedListener {
            b.pbLoading.visibility = View.GONE
            runCatching { it.start() }
            applySpeed(speeds[speedIndex])
            b.btnPlay.text = "暂停"
            tick()
        }

        p.setOnCompletionListener { finish() }

        p.setOnErrorListener { _, what, extra ->
            fail("播放失败（$what / $extra）。MKV 这类容器系统播放器可能不支持。")
            true
        }

        val holder = b.surface.holder

        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = attachSurface(h)
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, h2: Int) = Unit

            override fun surfaceDestroyed(h: SurfaceHolder) {
                surfaceAttached = false
                runCatching { player?.setDisplay(null) }
            }
        })

        if (holder.surface?.isValid == true) attachSurface(holder)
    }

    private fun attachSurface(holder: SurfaceHolder) {
        if (surfaceAttached) return
        val p = player ?: return

        val bound = runCatching { p.setDisplay(holder) }.isSuccess
        if (!bound) {
            fail("绑定画面失败，surface 不可用。")
            return
        }
        surfaceAttached = true

        val prepare = pendingPrepare ?: return
        pendingPrepare = null

        runCatching {
            prepare(p)
            p.prepareAsync()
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
                downProgress = player?.currentPosition ?: 0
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
                    val dur = runCatching { player?.duration ?: 0 }.getOrDefault(0)
                    if (dur <= 0) return true

                    // 划满全宽 = 半个时长，但最多 3 分钟，免得短视频一划就到头
                    val span = min(dur / 2, MAX_SWIPE_MS)
                    val delta = (dx / w * span).toLong()
                    seekTargetMs = (downProgress + delta).coerceIn(0L, dur.toLong())

                    b.tvTime.text = "${fmt(seekTargetMs)} / ${fmt(dur.toLong())}"
                    showHint("${fmt(seekTargetMs)} / ${fmt(dur.toLong())}")
                    requestPreview(seekTargetMs)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (touchMode == TOUCH_SEEK) {
                    runCatching { player?.seekTo(seekTargetMs.toInt()) }
                    b.seekBar.progress = seekTargetMs.toInt()
                    b.previewBox.visibility = View.GONE
                    seeking = false
                }

                if (boosting) {
                    boosting = false
                    applySpeed(speeds[speedIndex])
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
                b.btnPlay.text = "播放"
            } else {
                p.start()
                applySpeed(speeds[speedIndex])
                b.btnPlay.text = "暂停"
            }
        }
    }

    /** 前后跳转，双击和按钮共用 */
    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = runCatching { p.duration }.getOrDefault(0)
        if (dur <= 0) return

        // currentPosition / duration / seekTo 全是 Int，这里统一用 Int 算
        val target = (p.currentPosition + deltaMs.toInt()).coerceIn(0, dur)
        runCatching { p.seekTo(target) }

        b.seekBar.progress = target
        b.tvTime.text = "${fmt(target.toLong())} / ${fmt(dur.toLong())}"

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

    /** 一闪而过（双击、倍速切换用） */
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
        } else {
            flashHint("这台设备不支持倍速")
        }
    }

    private fun applySpeed(speed: Float) {
        val p = player ?: return
        runCatching {
            p.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f)
        }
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

    private fun tick() {
        val p = player ?: return
        if (!seeking) {
            runCatching {
                val dur = p.duration
                val pos = p.currentPosition
                if (dur > 0) {
                    if (b.seekBar.max != dur) b.seekBar.max = dur
                    b.seekBar.progress = pos
                    b.tvTime.text = "${fmt(pos.toLong())} / ${fmt(dur.toLong())}"
                }
            }
        }
        handler.postDelayed(tickRunnable, 400)
    }

    private val seekListener = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
            if (!fromUser) return

            val dur = runCatching { player?.duration ?: 0 }.getOrDefault(0)
            b.tvTime.text = "${fmt(progress.toLong())} / ${fmt(dur.toLong())}"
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
            runCatching { player?.seekTo(sb?.progress ?: 0) }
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

        frameCache.get(key)?.let { bmp ->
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
                if (!seeking) break

                val bmp = grabFrame(path, key) ?: continue
                frameCache.put(key, bmp)

                withContext(Dispatchers.Main) {
                    if (seeking) b.ivPreview.setImageBitmap(bmp)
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
        }
    }.getOrNull()

    /** 只在预览线程里调用，不存在跨线程复用问题 */
    private fun ensureRetriever(path: String): MediaMetadataRetriever? {
        previewRetriever?.let { if (previewRetrieverPath == path) return it }

        runCatching { previewRetriever?.release() }
        previewRetriever = null
        previewRetrieverPath = null

        return runCatching {
            MediaMetadataRetriever().also {
                it.setDataSource(path)
                previewRetriever = it
                previewRetrieverPath = path
            }
        }.getOrNull()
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
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
            )
    }
}
