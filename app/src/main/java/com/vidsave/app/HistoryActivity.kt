package com.vidsave.app

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.vidsave.app.databinding.ActivityHistoryBinding
import com.vidsave.app.databinding.ItemHistoryBinding
import com.vidsave.app.util.EdgeToEdgeHelper
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.LinkParser
import com.vidsave.app.util.MediaExport
import com.vidsave.app.util.MotionFx
import com.vidsave.app.util.Prefs
import com.vidsave.app.util.WindowSniffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 抓取历史。X 官方不给观看记录，这里存的是本应用自己抓到过的媒体地址。
 *
 * 支持搜索、按状态筛选、失败一键全重试、已完成公开视频点击直播、长按多选批量删除，以及下载中条目的实时进度条。
 */
class HistoryActivity : AppCompatActivity() {

    companion object {
        private const val FILTER_ALL = "all"
        private const val FILTER_DONE = "done"
        private const val FILTER_FAILED = "failed"
        private const val FILTER_NEW = "new"

        /**
         * 视图层状态合并：将当前队列中在途（QUEUED / RUNNING）的 URL 经 [LinkParser.dedupKey] 归一化后，
         * 覆盖映射为 [HistoryStore.STATUS_DOWNLOADING]，消除磁盘尚未落盘时并发 reload() 导致的按钮回退闪烁。
         */
        internal fun mergeInFlightStatus(
            items: List<HistoryStore.Item>,
            inFlightUrls: Set<String>
        ): List<HistoryStore.Item> {
            if (items.isEmpty() || inFlightUrls.isEmpty()) return items
            val activeKeys = HashSet<String>(inFlightUrls.size * 2 + 4)
            for (raw in inFlightUrls) {
                if (raw.isNotBlank()) activeKeys.add(LinkParser.dedupKey(raw))
            }
            if (activeKeys.isEmpty()) return items
            return items.map { item ->
                if (item.status == HistoryStore.STATUS_DOWNLOADING) {
                    item
                } else {
                    val hit = LinkParser.dedupKey(item.url) in activeKeys ||
                        (item.pageUrl.isNotBlank() && LinkParser.dedupKey(item.pageUrl) in activeKeys)
                    if (hit) item.copy(status = HistoryStore.STATUS_DOWNLOADING) else item
                }
            }
        }

        /**
         * 乐观状态更新：将目标 URL 集合（按 [LinkParser.dedupKey] 归一化匹配）对应的历史条目立即置为
         * [HistoryStore.STATUS_DOWNLOADING]，并从 [progressMap] 中清除对应的旧进度缓存。
         */
        internal fun markOptimisticDownloading(
            items: List<HistoryStore.Item>,
            targetUrls: Collection<String>,
            progressMap: MutableMap<String, Int>? = null
        ): List<HistoryStore.Item> {
            if (targetUrls.isEmpty()) return items
            val targetKeys = HashSet<String>(targetUrls.size * 2 + 4)
            for (raw in targetUrls) {
                if (raw.isNotBlank()) targetKeys.add(LinkParser.dedupKey(raw))
            }
            if (targetKeys.isEmpty()) return items
            if (progressMap != null) {
                for (key in targetKeys) {
                    progressMap.remove(key)
                }
            }
            if (items.isEmpty()) return items
            return items.map { item ->
                val itemKey = LinkParser.dedupKey(item.url)
                val pageHit = item.pageUrl.isNotBlank() && LinkParser.dedupKey(item.pageUrl) in targetKeys
                if (itemKey in targetKeys || pageHit) {
                    progressMap?.remove(itemKey)
                    if (item.status == HistoryStore.STATUS_DOWNLOADING) {
                        item
                    } else {
                        item.copy(status = HistoryStore.STATUS_DOWNLOADING)
                    }
                } else {
                    item
                }
            }
        }
    }

    private lateinit var b: ActivityHistoryBinding
    private lateinit var adapter: Adapter

    private var allItems: List<HistoryStore.Item> = emptyList()
    private var searchQuery = ""
    private var statusFilter = FILTER_ALL
    private var reloadJob: Job? = null
    private var filterJob: Job? = null
    private var hasPlayedCascade = false
    private var activeDialog: AlertDialog? = null
    private val missedProgressReloaded = HashSet<String>()

    private var selectMode = false
    private val selectedMap = LinkedHashMap<String, String>()
    private var selectedBgColor: Int = Color.TRANSPARENT

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitSelectMode()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applySystemBarPadding(b.root)
        syncSecureFlag()

        selectedBgColor = ContextCompat.getColor(this, R.color.brand_light)
        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        adapter = Adapter()
        b.list.layoutManager = LinearLayoutManager(this)
        b.list.setHasFixedSize(true)
        b.list.setItemViewCacheSize(16)
        (b.list.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        b.list.adapter = adapter

        b.tvBack.setOnClickListener {
            if (selectMode) exitSelectMode() else finish()
        }
        b.tvRetryFailed.setOnClickListener { confirmRetryFailed() }
        b.tvFilter.setOnClickListener { cycleFilter() }
        b.tvSelectAll.setOnClickListener { toggleSelectAll() }
        b.tvDeleteSelected.setOnClickListener { confirmDeleteSelected() }
        b.tvCancelSelect.setOnClickListener { exitSelectMode() }
        MotionFx.attachPressScale(b.tvFilter, 0.95f)
        MotionFx.attachPressScale(b.tvRetryFailed, 0.95f)

        b.etSearch.doAfterTextChanged { s ->
            searchQuery = s?.toString().orEmpty().trim()
            applyFilter(debounceMs = 120L)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadService.events.collect { e ->
                    when (e) {
                        // 进度：按 LinkParser.dedupKey 匹配并只重绘那一条，消除 URL 规范化差异引发的 reload() 风暴
                        is DownloadService.Event.Progress -> {
                            val eventKey = LinkParser.dedupKey(e.url)
                            val inAllDownloading = allItems.any { item ->
                                item.status == HistoryStore.STATUS_DOWNLOADING && (
                                    LinkParser.dedupKey(item.url) == eventKey ||
                                        (item.pageUrl.isNotBlank() && LinkParser.dedupKey(item.pageUrl) == eventKey)
                                    )
                            }
                            if (adapter.onProgress(e.url, e.percent) || inAllDownloading) {
                                missedProgressReloaded.remove(eventKey)
                            } else if (missedProgressReloaded.add(eventKey)) {
                                reload()
                            }
                        }

                        is DownloadService.Event.Done,
                        is DownloadService.Event.Failed,
                        is DownloadService.Event.Finished -> {
                            missedProgressReloaded.clear()
                            reload()
                        }

                        is DownloadService.Event.Queued -> reload()

                        else -> Unit
                    }
                }
            }
        }
    }

    private fun syncSecureFlag() {
        if (Prefs.vaultPrivacyMask(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    override fun onResume() {
        super.onResume()
        syncSecureFlag()
        missedProgressReloaded.clear()
        // 和 MainActivity 一样挂上宿主：用户在这一页点「下载 / 重下」时，
        // 抓流用的 WebView 才有地方寄生（否则 WindowSniffer.host() 是 null，
        // 页面把自己当 hidden，播放器不初始化）。
        WindowSniffer.attach(this)
        reload()
    }

    override fun onPause() {
        WindowSniffer.detach(this)
        super.onPause()
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        reloadJob?.cancel()
        filterJob?.cancel()
        super.onDestroy()
    }

    private fun updateHeaderSummary(items: List<HistoryStore.Item>, done: Int, failed: Int) {
        b.tvRetryFailed.visibility = if (failed > 0) View.VISIBLE else View.GONE
        if (failed > 0) {
            b.tvRetryFailed.text = "重试失败($failed)"
        }

        b.tvSummary.text = if (items.isEmpty()) {
            "X 官方不给观看记录，这里留着你自己抓到过的"
        } else {
            val failPart = if (failed > 0) " · 失败 $failed 条" else ""
            "共 ${items.size} 条 · 已下载 $done 条$failPart"
        }
    }

    private fun applyOptimisticDownloading(targetUrls: Collection<String>) {
        if (targetUrls.isEmpty()) return
        reloadJob?.cancel()
        filterJob?.cancel()
        targetUrls.forEach { url ->
            if (url.isNotBlank()) missedProgressReloaded.remove(LinkParser.dedupKey(url))
        }
        allItems = markOptimisticDownloading(allItems, targetUrls)
        var done = 0
        var failed = 0
        for (it in allItems) {
            when (it.status) {
                HistoryStore.STATUS_DONE -> done++
                HistoryStore.STATUS_FAILED -> failed++
            }
        }
        updateHeaderSummary(allItems, done, failed)
        adapter.markOptimisticDownloading(targetUrls)
    }

    private fun reload() {
        reloadJob?.cancel()
        reloadJob = lifecycleScope.launch {
            val initialActiveUrls = DownloadService.queue.inFlightUrls()
            val loaded = withContext(Dispatchers.IO) {
                HistoryStore.resetStaleDownloading(this@HistoryActivity, initialActiveUrls)
                val rawItems = HistoryStore.all(this@HistoryActivity)
                val mergedActiveUrls = if (initialActiveUrls.isEmpty()) {
                    DownloadService.queue.inFlightUrls()
                } else {
                    initialActiveUrls + DownloadService.queue.inFlightUrls()
                }
                val items = mergeInFlightStatus(rawItems, mergedActiveUrls)
                var done = 0
                var failed = 0
                for (it in items) {
                    when (it.status) {
                        HistoryStore.STATUS_DONE -> done++
                        HistoryStore.STATUS_FAILED -> failed++
                    }
                }
                Triple(items, done, failed)
            }
            allItems = loaded.first
            updateHeaderSummary(allItems, loaded.second, loaded.third)

            if (selectMode) {
                val existingKeys = allItems.mapTo(HashSet(allItems.size * 2 + 4)) {
                    LinkParser.dedupKey(it.url)
                }
                selectedMap.keys.retainAll(existingKeys)
                if (allItems.isEmpty()) {
                    exitSelectMode()
                }
            }

            applyFilter()
        }
    }

    private fun cycleFilter() {
        statusFilter = when (statusFilter) {
            FILTER_ALL -> FILTER_DONE
            FILTER_DONE -> FILTER_FAILED
            FILTER_FAILED -> FILTER_NEW
            else -> FILTER_ALL
        }
        b.tvFilter.text = when (statusFilter) {
            FILTER_DONE -> "已下载"
            FILTER_FAILED -> "失败"
            FILTER_NEW -> "未下载"
            else -> "全部"
        }
        applyFilter()
    }

    private fun applyFilter(debounceMs: Long = 0L) {
        filterJob?.cancel()
        filterJob = lifecycleScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val snapshot = allItems
            val query = searchQuery
            val filter = statusFilter
            val oldList = adapter.currentItems()
            val (filtered, diff) = withContext(Dispatchers.Default) {
                val list = snapshot.filter { item ->
                    val matchStatus = when (filter) {
                        FILTER_DONE -> item.status == HistoryStore.STATUS_DONE
                        FILTER_FAILED -> item.status == HistoryStore.STATUS_FAILED
                        FILTER_NEW -> item.status == HistoryStore.STATUS_NEW
                        else -> true
                    }
                    val matchQuery = query.isEmpty() ||
                        item.title.contains(query, ignoreCase = true) ||
                        item.host.contains(query, ignoreCase = true) ||
                        item.url.contains(query, ignoreCase = true)
                    matchStatus && matchQuery
                }
                val result = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                    override fun getOldListSize(): Int = oldList.size
                    override fun getNewListSize(): Int = list.size
                    override fun areItemsTheSame(o: Int, n: Int): Boolean = oldList[o].url == list[n].url
                    override fun areContentsTheSame(o: Int, n: Int): Boolean = oldList[o] == list[n]
                })
                list to result
            }

            adapter.applyDiff(filtered, diff)
            if (selectMode) {
                updateSelectUi()
            }
            if (!hasPlayedCascade && filtered.isNotEmpty()) {
                hasPlayedCascade = true
                MotionFx.runStaggerCascade(b.list)
            }

            val empty = filtered.isEmpty()
            b.tvEmpty.visibility = if (empty) View.VISIBLE else View.GONE
            b.list.visibility = if (empty) View.GONE else View.VISIBLE
            if (empty) {
                b.tvEmpty.text = if (snapshot.isNotEmpty()) {
                    "当前筛选条件下没有记录"
                } else {
                    "还没有记录。\n去「浏览器嗅探」里刷刷，抓到的会自动记在这。"
                }
            }
        }
    }

    private fun showManagedDialog(builder: AlertDialog.Builder) {
        if (isFinishing || isDestroyed) return
        activeDialog?.dismiss()
        activeDialog = builder.create().apply {
            setOnDismissListener { dialog ->
                if (activeDialog === dialog) activeDialog = null
            }
            show()
        }
    }

    private fun confirmRetryFailed() {
        val failedItems = allItems.filter { it.status == HistoryStore.STATUS_FAILED }
        if (failedItems.isEmpty()) {
            toast("没有失败记录")
            return
        }
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("重试全部失败任务？")
                .setMessage("将把 ${failedItems.size} 条失败记录重新加入下载队列。")
                .setPositiveButton("全部重试") { _, _ ->
                    val started = DownloadService.startBatch(
                        this,
                        failedItems.map { item ->
                            DownloadService.BatchItem(
                                url = item.url,
                                referer = item.pageUrl.takeIf { it.isNotBlank() },
                                useCookies = LinkParser.isOfficialXOrTwitterHost(item.host),
                                hint = item.title
                            )
                        }
                    )
                    if (started) {
                        applyOptimisticDownloading(failedItems.map { it.url })
                        toast("已将 ${failedItems.size} 条任务重新加入队列")
                    } else {
                        toast("启动下载服务失败，请稍后重试")
                    }
                }
                .setNegativeButton("取消", null)
        )
    }

    private fun enterSelectMode(item: HistoryStore.Item) {
        if (!selectMode) {
            selectMode = true
            selectedMap.clear()
            backPressedCallback.isEnabled = true
        }
        selectedMap[LinkParser.dedupKey(item.url)] = item.url
        updateSelectUi()
        adapter.notifySelectionChanged()
    }

    private fun toggleSelect(item: HistoryStore.Item) {
        val key = LinkParser.dedupKey(item.url)
        if (selectedMap.containsKey(key)) {
            selectedMap.remove(key)
        } else {
            selectedMap[key] = item.url
        }
        updateSelectUi()
        adapter.notifySelectionChanged()
    }

    private fun isAllVisibleSelected(): Boolean {
        val visible = adapter.currentItems()
        if (visible.isEmpty()) return false
        return visible.all { selectedMap.containsKey(LinkParser.dedupKey(it.url)) }
    }

    private fun toggleSelectAll() {
        val visible = adapter.currentItems()
        if (visible.isEmpty()) return
        if (isAllVisibleSelected()) {
            for (item in visible) {
                selectedMap.remove(LinkParser.dedupKey(item.url))
            }
        } else {
            for (item in visible) {
                selectedMap[LinkParser.dedupKey(item.url)] = item.url
            }
        }
        updateSelectUi()
        adapter.notifySelectionChanged()
    }

    private fun exitSelectMode() {
        if (!selectMode) return
        selectMode = false
        selectedMap.clear()
        backPressedCallback.isEnabled = false
        updateSelectUi()
        adapter.notifySelectionChanged()
    }

    private fun updateSelectUi() {
        b.selectBar.visibility = if (selectMode) View.VISIBLE else View.GONE
        if (!selectMode) return
        val count = selectedMap.size
        b.tvSelectCount.text = "已选 $count 项"
        b.tvSelectAll.text = if (isAllVisibleSelected()) "取消全选" else "全选"
        b.tvDeleteSelected.isEnabled = count > 0
        b.tvDeleteSelected.alpha = if (count > 0) 1f else 0.4f
    }

    private fun confirmDeleteSelected() {
        val urls = selectedMap.values.toList()
        if (urls.isEmpty()) {
            toast("请先选择要删除的记录")
            return
        }
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("删除所选记录？")
                .setMessage("将删除已选的 ${urls.size} 条历史记录，不动已保存的视频文件。")
                .setPositiveButton("删除") { _, _ ->
                    lifecycleScope.launch {
                        val removed = withContext(Dispatchers.IO) {
                            HistoryStore.deleteMany(this@HistoryActivity, urls)
                        }
                        exitSelectMode()
                        reload()
                        toast("已删除 $removed 条记录")
                    }
                }
                .setNegativeButton("取消", null)
        )
    }

    private fun download(item: HistoryStore.Item) {
        val started = DownloadService.start(
            context = this,
            url = item.url,
            referer = item.pageUrl.takeIf { it.isNotBlank() },
            useCookies = LinkParser.isOfficialXOrTwitterHost(item.host),
            hint = item.title
        )
        if (started) {
            applyOptimisticDownloading(listOf(item.url))
            toast("已加入队列")
        }
    }

    private fun openPublicDownload(item: HistoryStore.Item) {
        if (item.vaulted) {
            startActivity(Intent(this, VaultActivity::class.java))
            return
        }
        val fileName = item.fileName.trim()
        if (fileName.isEmpty()) {
            toast("该记录缺少本地文件名，请到 下载/VidSave 查看")
            return
        }
        lifecycleScope.launch {
            MediaExport.openPublicDownload(this@HistoryActivity, fileName)
        }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ Adapter

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {

        // inner class 里不能有 companion object，用实例字段
        private val payloadProgress = "payload_progress"
        private val payloadSelect = "payload_select"

        private val data = ArrayList<HistoryStore.Item>()
        private val keyToIndex = HashMap<String, Int>()
        private val pageKeyToIndex = HashMap<String, Int>()

        /** 只在内存里，重启就没了 —— 进度本来也属于瞬时状态（按 LinkParser.dedupKey 索引） */
        private val progressMap = HashMap<String, Int>()

        fun currentItems(): List<HistoryStore.Item> = ArrayList(data)

        fun notifySelectionChanged() {
            if (data.isNotEmpty()) {
                notifyItemRangeChanged(0, data.size, payloadSelect)
            }
        }

        fun applyDiff(items: List<HistoryStore.Item>, diff: DiffUtil.DiffResult) {
            data.clear()
            data.addAll(items)
            keyToIndex.clear()
            pageKeyToIndex.clear()
            val live = HashSet<String>()
            items.forEachIndexed { idx, item ->
                val isDownloading = item.status == HistoryStore.STATUS_DOWNLOADING
                val itemKey = LinkParser.dedupKey(item.url)
                val existingItemIdx = keyToIndex[itemKey]
                if (existingItemIdx == null ||
                    (isDownloading && data[existingItemIdx].status != HistoryStore.STATUS_DOWNLOADING)
                ) {
                    keyToIndex[itemKey] = idx
                }
                if (item.pageUrl.isNotBlank()) {
                    val pageKey = LinkParser.dedupKey(item.pageUrl)
                    val existingPageIdx = pageKeyToIndex[pageKey]
                    if (existingPageIdx == null ||
                        (isDownloading && data[existingPageIdx].status != HistoryStore.STATUS_DOWNLOADING)
                    ) {
                        pageKeyToIndex[pageKey] = idx
                    }
                }
                if (isDownloading) live.add(itemKey)
            }
            // 已经不是「下载中」的条目，清掉它的进度缓存
            progressMap.keys.retainAll(live)
            diff.dispatchUpdatesTo(this)
        }

        /**
         * 主线程乐观刷新：将目标 URL 对应条目的内存状态立即置为 STATUS_DOWNLOADING、清除旧进度缓存并局部刷新，
         * 使按钮 0ms 变为「排队中」且置灰防连点。
         */
        fun markOptimisticDownloading(targetUrls: Collection<String>) {
            if (targetUrls.isEmpty() || data.isEmpty()) return
            val targetKeys = HashSet<String>(targetUrls.size * 2 + 4)
            for (u in targetUrls) {
                if (u.isNotBlank()) targetKeys.add(LinkParser.dedupKey(u))
            }
            if (targetKeys.isEmpty()) return

            val updated = HistoryActivity.markOptimisticDownloading(data, targetUrls, progressMap)
            val changedIndices = ArrayList<Int>()
            for (i in data.indices) {
                if (data[i] != updated[i]) {
                    data[i] = updated[i]
                    changedIndices.add(i)
                } else if (
                    LinkParser.dedupKey(data[i].url) in targetKeys ||
                    (data[i].pageUrl.isNotBlank() && LinkParser.dedupKey(data[i].pageUrl) in targetKeys)
                ) {
                    changedIndices.add(i)
                }
            }
            if (changedIndices.isEmpty()) return

            for (idx in changedIndices) {
                val item = data[idx]
                val itemKey = LinkParser.dedupKey(item.url)
                keyToIndex[itemKey] = idx
                if (item.pageUrl.isNotBlank()) {
                    pageKeyToIndex[LinkParser.dedupKey(item.pageUrl)] = idx
                }
            }

            if (changedIndices.size == 1) {
                notifyItemChanged(changedIndices[0])
            } else if (changedIndices.size == data.size) {
                notifyItemRangeChanged(0, data.size)
            } else {
                for (idx in changedIndices) {
                    notifyItemChanged(idx)
                }
            }
        }

        /** @return false 表示列表里还没有这条，调用方应整体刷新 */
        fun onProgress(url: String, percent: Float): Boolean {
            val eventKey = LinkParser.dedupKey(url)
            val idx = keyToIndex[eventKey]?.takeIf { data[it].status == HistoryStore.STATUS_DOWNLOADING }
                ?: pageKeyToIndex[eventKey]?.takeIf { data[it].status == HistoryStore.STATUS_DOWNLOADING }
                ?: return false
            val itemKey = LinkParser.dedupKey(data[idx].url)
            val pct = if (percent >= 0f) percent.toInt() else -1
            if (progressMap[itemKey] == pct) return true
            progressMap[itemKey] = pct
            notifyItemChanged(idx, payloadProgress)
            return true
        }

        inner class Holder(val v: ItemHistoryBinding) : RecyclerView.ViewHolder(v.root) {

            fun bind(item: HistoryStore.Item, progress: Int?) {
                v.tvTitle.text = item.title.ifBlank { HistoryStore.tailOf(item.url) }
                v.tvMeta.text = buildString {
                    append(item.kind)
                    append(" · ")
                    append(item.host.ifBlank { "未知来源" })
                    append(" · ")
                    append(item.timeText())
                    append(" · ")
                    append(item.statusText())
                }

                when (item.status) {
                    HistoryStore.STATUS_DONE -> {
                        v.btnAction.text = "重下"
                        v.btnAction.isEnabled = true
                    }

                    HistoryStore.STATUS_DOWNLOADING -> {
                        v.btnAction.text = if (progress != null && progress >= 0) "下载中" else "排队中"
                        v.btnAction.isEnabled = false
                    }

                    else -> {
                        v.btnAction.text = "下载"
                        v.btnAction.isEnabled = true
                    }
                }

                v.btnAction.setOnClickListener { download(item) }
                v.root.setOnLongClickListener {
                    if (!selectMode) {
                        enterSelectMode(item)
                    } else {
                        toggleSelect(item)
                    }
                    true
                }

                bindSelection(item)
                bindProgress(item.status, progress)
            }

            fun bindSelection(item: HistoryStore.Item) {
                val isSelected = selectMode && selectedMap.containsKey(LinkParser.dedupKey(item.url))
                v.cbSelect.visibility = if (selectMode) View.VISIBLE else View.GONE
                v.cbSelect.isChecked = isSelected
                v.btnAction.visibility = if (selectMode) View.GONE else View.VISIBLE
                v.root.setBackgroundColor(if (isSelected) selectedBgColor else Color.TRANSPARENT)

                if (selectMode) {
                    v.root.setOnClickListener { toggleSelect(item) }
                } else if (item.status == HistoryStore.STATUS_DONE) {
                    v.root.setOnClickListener { openPublicDownload(item) }
                } else {
                    v.root.setOnClickListener(null)
                    v.root.isClickable = false
                }
            }

            fun bindProgress(status: String, progress: Int?) {
                if (status != HistoryStore.STATUS_DOWNLOADING) {
                    v.progressRow.visibility = View.GONE
                    return
                }

                v.progressRow.visibility = View.VISIBLE
                v.btnAction.text = if (progress != null && progress >= 0) "下载中" else "排队中"
                if (progress != null && progress >= 0) {
                    v.pbItem.isIndeterminate = false
                    v.pbItem.progress = progress
                    v.tvPercent.text = "$progress%"
                } else {
                    v.pbItem.isIndeterminate = true
                    v.tvPercent.text = "···"
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val vb = ItemHistoryBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            )
            MotionFx.attachPressScale(vb.root, 0.98f, haptic = false)
            return Holder(vb)
        }

        override fun getItemCount(): Int = data.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = data[position]
            holder.bind(item, progressMap[LinkParser.dedupKey(item.url)])
        }

        override fun onBindViewHolder(
            holder: Holder,
            position: Int,
            payloads: MutableList<Any>
        ) {
            if (payloads.isNotEmpty()) {
                val item = data[position]
                var handled = false
                if (payloads.contains(payloadProgress)) {
                    holder.bindProgress(item.status, progressMap[LinkParser.dedupKey(item.url)])
                    handled = true
                }
                if (payloads.contains(payloadSelect)) {
                    holder.bindSelection(item)
                    handled = true
                }
                if (handled) return
            }
            super.onBindViewHolder(holder, position, payloads)
        }
    }
}
