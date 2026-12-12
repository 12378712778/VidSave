package com.vidsave.app.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地域名信任自学习账本（纯本地，不上云）。
 *
 * - 正向记忆：用户成功下载过的小众视频站域名自动入库（LRU 最多 200 个），
 *   下次剪贴板再出现该站链接直接按高置信度秒弹。
 * - 负向记忆：陌生域名在剪贴板弹窗中被用户点「取消」达到 2 次后自动静默拉黑，
 *   不再反复打扰；若日后用户手动下载成功，会自动解除拉黑并升为信任域名。
 * - 泛内容大站（X、Telegram、YouTube 等）不写入本表，避免其首页/搜索页被误放行。
 */
object DomainTrustStore {

    private const val PREFS_NAME = "vidsave_domain_trust"
    private const val KEY_TRUSTED = "trusted_hosts_lru"
    private const val KEY_DISMISS = "dismiss_counts"
    private const val KEY_SEEDED = "seeded_from_history"
    private const val MAX_TRUSTED = 200
    private const val MAX_DISMISS = 200
    private const val MUTE_THRESHOLD = 2

    private data class Snapshot(
        val seeded: Boolean,
        val trustedList: List<String>,
        val trustedSet: Set<String>,
        val dismissCounts: Map<String, Int>,
        val mutedSet: Set<String>
    )

    private val lock = Any()

    @Volatile
    private var cache: Snapshot? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun buildSnapshot(
        seeded: Boolean,
        trustedList: List<String>,
        dismissCounts: Map<String, Int>
    ): Snapshot {
        val immutableTrusted = trustedList.toList()
        val trustedSet = HashSet<String>(immutableTrusted.size * 2 + 4).apply { addAll(immutableTrusted) }
        val immutableDismiss = LinkedHashMap<String, Int>(dismissCounts)
        val mutedSet = HashSet<String>()
        for ((k, v) in immutableDismiss) {
            if (v >= MUTE_THRESHOLD) mutedSet += k
        }
        return Snapshot(
            seeded = seeded,
            trustedList = immutableTrusted,
            trustedSet = trustedSet,
            dismissCounts = immutableDismiss,
            mutedSet = mutedSet
        )
    }

    private fun loadLocked(context: Context): Snapshot {
        cache?.let { return it }
        val sp = prefs(context)
        val seeded = sp.getBoolean(KEY_SEEDED, false)
        val trusted = readTrustedFromPrefs(sp.getString(KEY_TRUSTED, null))
        val dismiss = readDismissFromPrefs(sp.getString(KEY_DISMISS, null))
        return buildSnapshot(seeded, trusted, dismiss).also { cache = it }
    }

    /** 确保老用户升级后，之前在历史记录里成功下载过的小众站立刻生效；仅在无异常时写入 KEY_SEEDED */
    private fun ensureSeededLocked(context: Context): Snapshot {
        val cur = loadLocked(context)
        if (cur.seeded) return cur
        val sp = prefs(context)
        val existing = cur.trustedList.toMutableList()
        val ok = runCatching {
            val doneItems = HistoryStore.all(context).filter { it.status == HistoryStore.STATUS_DONE }
            for (item in doneItems.asReversed()) {
                val host = LinkParser.baseHostOf(item.pageUrl.ifBlank { item.url })
                if (host.isNotBlank() && !LinkParser.isMultiPurposeHost(host) && !LinkParser.isBlacklistedHost(host)) {
                    existing.remove(host)
                    existing.add(0, host)
                }
            }
            while (existing.size > MAX_TRUSTED) existing.removeAt(existing.lastIndex)
            val arr = JSONArray()
            existing.forEach { arr.put(it) }
            sp.edit()
                .putString(KEY_TRUSTED, arr.toString())
                .putBoolean(KEY_SEEDED, true)
                .apply()
            true
        }.getOrDefault(false)
        if (!ok) return cur
        return buildSnapshot(true, existing, cur.dismissCounts).also { cache = it }
    }

    fun trustedHosts(context: Context): Set<String> {
        cache?.let { if (it.seeded) return it.trustedSet }
        return synchronized(lock) { ensureSeededLocked(context).trustedSet }
    }

    fun mutedHosts(context: Context): Set<String> {
        cache?.let { return it.mutedSet }
        return synchronized(lock) { loadLocked(context).mutedSet }
    }

    /** 下载成功后调用：自动信任该小众域名并清除历史误拒计数 */
    fun recordSuccess(context: Context, url: String) {
        val host = LinkParser.baseHostOf(url)
        if (host.isBlank() || LinkParser.isMultiPurposeHost(host) || LinkParser.isBlacklistedHost(host)) return
        // O(1) 快速路径：已在队首且不在 dismiss 表时零锁零 IO 直接返回
        cache?.let { snap ->
            if (snap.seeded && snap.trustedList.firstOrNull() == host && host !in snap.dismissCounts) return
        }
        synchronized(lock) {
            val snap = ensureSeededLocked(context)
            val alreadyFirst = snap.trustedList.firstOrNull() == host
            val hadDismiss = host in snap.dismissCounts
            if (alreadyFirst && !hadDismiss) return

            val nextTrusted = if (alreadyFirst) {
                snap.trustedList
            } else {
                val list = ArrayList<String>(minOf(snap.trustedList.size + 1, MAX_TRUSTED))
                list.add(host)
                for (h in snap.trustedList) {
                    if (h != host && list.size < MAX_TRUSTED) list.add(h)
                }
                list
            }

            val nextDismiss = if (hadDismiss) {
                LinkedHashMap(snap.dismissCounts).apply { remove(host) }
            } else {
                snap.dismissCounts
            }

            val newSnap = buildSnapshot(snap.seeded, nextTrusted, nextDismiss)
            cache = newSnap

            val editor = prefs(context).edit()
            if (!alreadyFirst) {
                editor.putString(KEY_TRUSTED, encodeTrusted(nextTrusted))
            }
            if (hadDismiss) {
                editor.putString(KEY_DISMISS, encodeDismiss(nextDismiss))
            }
            editor.apply()
        }
    }

    /** 用户在剪贴板提示中点「取消」时调用：累计 2 次自动静默该未知域名 */
    fun recordDismiss(context: Context, url: String) {
        val host = LinkParser.baseHostOf(url)
        if (host.isBlank() || LinkParser.isMultiPurposeHost(host)) return
        synchronized(lock) {
            val snap = ensureSeededLocked(context)
            if (host in snap.trustedSet) return

            val nextDismiss = LinkedHashMap(snap.dismissCounts)
            val nextCount = (nextDismiss.remove(host) ?: 0) + 1
            nextDismiss[host] = nextCount
            while (nextDismiss.size > MAX_DISMISS) {
                val eldest = nextDismiss.keys.iterator().next()
                nextDismiss.remove(eldest)
            }

            cache = buildSnapshot(snap.seeded, snap.trustedList, nextDismiss)
            prefs(context).edit().putString(KEY_DISMISS, encodeDismiss(nextDismiss)).apply()
        }
    }

    fun clear(context: Context) = synchronized(lock) {
        cache = null
        prefs(context).edit().clear().apply()
    }

    private fun readTrustedFromPrefs(raw: String?): MutableList<String> {
        if (raw.isNullOrBlank()) return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val h = arr.optString(i)
                if (h.isNotBlank()) list += h
            }
            list
        }.getOrElse { mutableListOf() }
    }

    private fun readDismissFromPrefs(raw: String?): LinkedHashMap<String, Int> {
        if (raw.isNullOrBlank()) return LinkedHashMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, Int>(obj.length() * 2 + 4)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optInt(k, 0)
                if (k.isNotBlank() && v > 0) map[k] = v
            }
            while (map.size > MAX_DISMISS) {
                val eldest = map.keys.iterator().next()
                map.remove(eldest)
            }
            map
        }.getOrElse { LinkedHashMap() }
    }

    private fun encodeTrusted(list: List<String>): String {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun encodeDismiss(map: Map<String, Int>): String {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        return obj.toString()
    }
}
