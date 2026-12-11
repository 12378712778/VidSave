package com.vidsave.app

import android.os.Bundle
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
import com.vidsave.app.databinding.ActivityHistoryBinding
import com.vidsave.app.databinding.ItemHistoryBinding
import com.vidsave.app.util.HistoryStore
import com.vidsave.app.util.WindowSniffer
import kotlinx.coroutines.launch

/**
 * 抓取历史。X 官方不给观看记录，这里存的是本应用自己抓到过的媒体地址。
 *
 * 正在下载的那条会实时显示进度条和百分比 —— 以前只有一句「下载中」，
 * 停在这一页完全看不出在动还是卡住了。
 */
class HistoryActivity : AppCompatActivity() {

    private lateinit var b: ActivityHistoryBinding
    private lateinit var adapter: Adapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(b.root)

        adapter = Adapter()
        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = adapter

        b.tvBack.setOnClickListener { finish() }
        b.tvClearAll.setOnClickListener { confirmClear() }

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

    private fun reload() {
        val items = HistoryStore.all(this)
        adapter.submit(items)

        b.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        b.list.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE

        val done = items.count { it.status == HistoryStore.STATUS_DONE }
        b.tvSummary.text = if (items.isEmpty()) {
            "X 官方不给观看记录，这里留着你自己抓到过的"
        } else {
            "共 ${items.size} 条 · 已下载 $done 条 · 点右侧下载，长按删一条"
        }
    }

    private fun confirmClear() {
        if (HistoryStore.all(this).isEmpty()) {
            toast("本来就是空的")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清空历史？")
            .setMessage("只删记录，不动已经存进私密空间的视频。")
            .setPositiveButton("清空") { _, _ ->
                HistoryStore.clear(this)
                reload()
                toast("已清空")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDelete(item: HistoryStore.Item) {
        AlertDialog.Builder(this)
            .setTitle("删掉这条记录？")
            .setMessage(item.title)
            .setPositiveButton("删除") { _, _ ->
                HistoryStore.delete(this, item.url)
                reload()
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

        /** 只在内存里，重启就没了 —— 进度本来也属于瞬时状态 */
        private val progressMap = HashMap<String, Int>()

        fun submit(items: List<HistoryStore.Item>) {
            val old = ArrayList(data)
            data.clear()
            data.addAll(items)

            // 已经不是「下载中」的条目，清掉它的进度缓存
            val live = items
                .filter { it.status == HistoryStore.STATUS_DOWNLOADING }
                .map { it.url }
                .toSet()
            progressMap.keys.retainAll(live)

            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = old.size
                override fun getNewListSize(): Int = data.size
                override fun areItemsTheSame(o: Int, n: Int): Boolean = old[o].url == data[n].url
                override fun areContentsTheSame(o: Int, n: Int): Boolean = old[o] == data[n]
            })
            diff.dispatchUpdatesTo(this)
        }

        /** @return false 表示列表里还没有这条，调用方应整体刷新 */
        fun onProgress(url: String, percent: Float): Boolean {
            val idx = data.indexOfFirst { it.url == url }
            if (idx < 0) return false

            progressMap[url] = if (percent >= 0f) percent.toInt() else -1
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
