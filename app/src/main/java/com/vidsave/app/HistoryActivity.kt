package com.vidsave.app

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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
import com.vidsave.app.util.VaultAuth
import com.vidsave.app.util.WindowSniffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 抓取历史。X 官方不给观看记录，这里存的是本应用自己抓到过的媒体地址。
 *
 * 支持搜索、按状态筛选、失败一键全重试、已完成公开视频点击直播，以及下载中条目的实时进度条。
 */
class HistoryActivity : AppCompatActivity() {

    private companion object {
        const val FILTER_ALL = "all"
        const val FILTER_DONE = "done"
        const val FILTER_FAILED = "failed"
        const val FILTER_NEW = "new"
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applySystemBarPadding(b.root)
        syncSecureFlag()

        adapter = Adapter()
        b.list.layoutManager = LinearLayoutManager(this)
        b.list.setHasFixedSize(true)
        b.list.setItemViewCacheSize(16)
        (b.list.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        b.list.adapter = adapter

        b.tvBack.setOnClickListener { finish() }
        b.tvClearAll.setOnClickListener { confirmClear() }
        b.tvRetryFailed.setOnClickListener { confirmRetryFailed() }
        b.tvFilter.setOnClickListener { cycleFilter() }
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
        if (VaultAuth.isConfigured(this)) {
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

    private fun reload() {
        reloadJob?.cancel()
        reloadJob = lifecycleScope.launch {
            val activeUrls = DownloadService.queue.inFlightUrls()
            val loaded = withContext(Dispatchers.IO) {
                HistoryStore.resetStaleDownloading(this@HistoryActivity, activeUrls)
                val items = HistoryStore.all(this@HistoryActivity)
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
            val done = loaded.second
            val failed = loaded.third

            b.tvRetryFailed.visibility = if (failed > 0) View.VISIBLE else View.GONE
            if (failed > 0) {
                b.tvRetryFailed.text = "重试失败($failed)"
            }

            b.tvSummary.text = if (allItems.isEmpty()) {
                "X 官方不给观看记录，这里留着你自己抓到过的"
            } else {
                val failPart = if (failed > 0) " · 失败 $failed 条" else ""
                "共 ${allItems.size} 条 · 已下载 $done 条$failPart · 点已下载项播放 · 长按删一条"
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
                    DownloadService.startBatch(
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
                    toast("已将 ${failedItems.size} 条任务重新加入队列")
                    reload()
                }
                .setNegativeButton("取消", null)
        )
    }

    private fun confirmClear() {
        if (allItems.isEmpty()) {
            toast("本来就是空的")
            return
        }
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("清空历史？")
                .setMessage("只删记录，不动已经存进私密空间的视频。")
                .setPositiveButton("清空") { _, _ ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { HistoryStore.clear(this@HistoryActivity) }
                        reload()
                        toast("已清空")
                    }
                }
                .setNegativeButton("取消", null)
        )
    }

    private fun confirmDelete(item: HistoryStore.Item) {
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("删掉这条记录？")
                .setMessage(item.title)
                .setPositiveButton("删除") { _, _ ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { HistoryStore.delete(this@HistoryActivity, item.url) }
                        reload()
                    }
                }
                .setNegativeButton("取消", null)
        )
    }

    private fun download(item: HistoryStore.Item) {
        DownloadService.start(
            context = this,
            url = item.url,
            referer = item.pageUrl.takeIf { it.isNotBlank() },
            useCookies = LinkParser.isOfficialXOrTwitterHost(item.host),
            hint = item.title
        )
        toast("已加入队列")
        reload()
    }

    private fun openPublicDownload(item: HistoryStore.Item) {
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

        private val data = ArrayList<HistoryStore.Item>()
        private val keyToIndex = HashMap<String, Int>()
        private val pageKeyToIndex = HashMap<String, Int>()

        /** 只在内存里，重启就没了 —— 进度本来也属于瞬时状态（按 LinkParser.dedupKey 索引） */
        private val progressMap = HashMap<String, Int>()

        fun currentItems(): List<HistoryStore.Item> = ArrayList(data)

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
                v.root.setOnClickListener(
                    if (item.status == HistoryStore.STATUS_DONE) {
                        View.OnClickListener { openPublicDownload(item) }
                    } else {
                        null
                    }
                )
                v.root.setOnLongClickListener {
                    confirmDelete(item)
                    true
                }

                bindProgress(item.status, progress)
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
            if (payloads.contains(payloadProgress)) {
                val item = data[position]
                holder.bindProgress(item.status, progressMap[LinkParser.dedupKey(item.url)])
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }
    }
}
