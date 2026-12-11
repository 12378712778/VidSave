package com.vidsave.app

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.vidsave.app.databinding.ActivityHistoryBinding
import com.vidsave.app.databinding.ItemHistoryBinding
import com.vidsave.app.util.DownloadQueue
import com.vidsave.app.util.EdgeToEdgeHelper
import com.vidsave.app.util.MotionFx
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.WindowSniffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 抓取历史。X 官方不给观看记录，这里存的是本应用自己抓到过的媒体地址。
 *
 * 支持搜索、按状态筛选、失败一键全重试，以及下载中条目的实时进度条。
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(b.root)
        EdgeToEdgeHelper.applySystemBarPadding(b.root)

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

        b.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty().trim()
                applyFilter(debounceMs = 120L)
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadService.events.collect { e ->
                    when (e) {
                        // 进度：只重绘那一条，不整体刷新
                        is DownloadService.Event.Progress -> {
                            if (!adapter.onProgress(e.url, e.percent)) reload()
                        }

                        is DownloadService.Event.Done,
                        is DownloadService.Event.Failed,
                        is DownloadService.Event.Finished,
                        is DownloadService.Event.Queued -> reload()

                        else -> Unit
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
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
        reloadJob?.cancel()
        filterJob?.cancel()
        super.onDestroy()
    }

    private fun reload() {
        reloadJob?.cancel()
        reloadJob = lifecycleScope.launch {
            val activeUrls = DownloadService.queue.snapshot()
                .filter { it.state == DownloadQueue.State.QUEUED || it.state == DownloadQueue.State.RUNNING }
                .map { it.task.url }
                .toSet()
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
                "共 ${allItems.size} 条 · 已下载 $done 条$failPart · 长按删一条"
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
        val snapshot = allItems
        val query = searchQuery
        val filter = statusFilter
        val oldList = adapter.currentItems()

        filterJob?.cancel()
        filterJob = lifecycleScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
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

    private fun confirmRetryFailed() {
        val failedItems = allItems.filter { it.status == HistoryStore.STATUS_FAILED }
        if (failedItems.isEmpty()) {
            toast("没有失败记录")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("重试全部失败任务？")
            .setMessage("将把 ${failedItems.size} 条失败记录重新加入下载队列。")
            .setPositiveButton("全部重试") { _, _ ->
                DownloadService.startBatch(
                    this,
                    failedItems.map { item ->
                        DownloadService.Companion.BatchItem(
                            url = item.url,
                            referer = item.pageUrl.takeIf { it.isNotBlank() },
                            useCookies = item.host.contains("twitter", true) || item.host.contains("x.com", true),
                            hint = item.title
                        )
                    }
                )
                toast("已将 ${failedItems.size} 条任务重新加入队列")
                reload()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClear() {
        if (allItems.isEmpty()) {
            toast("本来就是空的")
            return
        }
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
            .show()
    }

    private fun confirmDelete(item: HistoryStore.Item) {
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
            .show()
    }

    private fun download(item: HistoryStore.Item) {
        DownloadService.start(
            context = this,
            url = item.url,
            referer = item.pageUrl.takeIf { it.isNotBlank() },
            useCookies = item.host.contains("twitter", true) || item.host.contains("x.com", true),
            hint = item.title
        )
        toast("已加入队列")
        reload()
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ Adapter

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {

        // inner class 里不能有 companion object，用实例字段
        private val payloadProgress = "payload_progress"

        private val data = ArrayList<HistoryStore.Item>()
        private val urlToIndex = HashMap<String, Int>()

        /** 只在内存里，重启就没了 —— 进度本来也属于瞬时状态 */
        private val progressMap = HashMap<String, Int>()

        fun currentItems(): List<HistoryStore.Item> = ArrayList(data)

        fun applyDiff(items: List<HistoryStore.Item>, diff: DiffUtil.DiffResult) {
            data.clear()
            data.addAll(items)
            urlToIndex.clear()
            val live = HashSet<String>()
            items.forEachIndexed { idx, item ->
                urlToIndex[item.url] = idx
                if (item.status == HistoryStore.STATUS_DOWNLOADING) live.add(item.url)
            }
            // 已经不是「下载中」的条目，清掉它的进度缓存
            progressMap.keys.retainAll(live)
            diff.dispatchUpdatesTo(this)
        }

        /** @return false 表示列表里还没有这条，调用方应整体刷新 */
        fun onProgress(url: String, percent: Float): Boolean {
            val idx = urlToIndex[url] ?: return false
            val pct = if (percent >= 0f) percent.toInt() else -1
            if (progressMap[url] == pct) return true
            progressMap[url] = pct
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
            holder.bind(item, progressMap[item.url])
        }

        override fun onBindViewHolder(
            holder: Holder,
            position: Int,
            payloads: MutableList<Any>
        ) {
            if (payloads.contains(payloadProgress)) {
                val item = data[position]
                holder.bindProgress(item.status, progressMap[item.url])
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }
    }
}
