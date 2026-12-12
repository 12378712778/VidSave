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
    private const val MUTE_THRESHOLD = 2

    private val lock = Any()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 确保老用户升级后，之前在历史记录里成功下载过的小众站立刻生效 */
    private fun ensureSeededLocked(context: Context) {
        val sp = prefs(context)
        if (sp.getBoolean(KEY_SEEDED, false)) return
        val existing = readTrustedLocked(context)
        runCatching {
            val doneItems = HistoryStore.all(context).filter { it.status == HistoryStore.STATUS_DONE }
            for (item in doneItems.asReversed()) {
                val host = LinkParser.baseHostOf(item.pageUrl.ifBlank { item.url })
                if (host.isNotBlank() && !LinkParser.isMultiPurposeHost(host) && !LinkParser.isBlacklistedHost(host)) {
                    existing.remove(host)
                    existing.add(0, host)
                }
            }
            while (existing.size > MAX_TRUSTED) existing.removeAt(existing.lastIndex)
            writeTrustedLocked(context, existing)
        }
        sp.edit().putBoolean(KEY_SEEDED, true).apply()
    }

    fun trustedHosts(context: Context): Set<String> = synchronized(lock) {
        ensureSeededLocked(context)
        readTrustedLocked(context).toSet()
    }

    fun mutedHosts(context: Context): Set<String> = synchronized(lock) {
        val obj = readDismissLocked(context)
        val out = HashSet<String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (obj.optInt(k, 0) >= MUTE_THRESHOLD) out += k
        }
        out
    }

    /** 下载成功后调用：自动信任该小众域名并清除历史误拒计数 */
    fun recordSuccess(context: Context, url: String) = synchronized(lock) {
        val host = LinkParser.baseHostOf(url)
        if (host.isBlank() || LinkParser.isMultiPurposeHost(host) || LinkParser.isBlacklistedHost(host)) return
        ensureSeededLocked(context)
        val list = readTrustedLocked(context)
        list.remove(host)
        list.add(0, host)
        while (list.size > MAX_TRUSTED) list.removeAt(list.lastIndex)
        writeTrustedLocked(context, list)

        val dismiss = readDismissLocked(context)
        if (dismiss.has(host)) {
            dismiss.remove(host)
            writeDismissLocked(context, dismiss)
        }
    }

    /** 用户在剪贴板提示中点「取消」时调用：累计 2 次自动静默该未知域名 */
    fun recordDismiss(context: Context, url: String) = synchronized(lock) {
        val host = LinkParser.baseHostOf(url)
        if (host.isBlank() || LinkParser.isMultiPurposeHost(host)) return
        ensureSeededLocked(context)
        val trusted = readTrustedLocked(context)
        if (host in trusted) return
        val dismiss = readDismissLocked(context)
        val next = dismiss.optInt(host, 0) + 1
        dismiss.put(host, next)
        writeDismissLocked(context, dismiss)
    }

    fun clear(context: Context) = synchronized(lock) {
        prefs(context).edit().clear().apply()
    }

    private fun readTrustedLocked(context: Context): MutableList<String> {
        val raw = prefs(context).getString(KEY_TRUSTED, null) ?: return mutableListOf()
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

    private fun writeTrustedLocked(context: Context, list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs(context).edit().putString(KEY_TRUSTED, arr.toString()).apply()
    }

    private fun readDismissLocked(context: Context): JSONObject {
        val raw = prefs(context).getString(KEY_DISMISS, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
    }

    private fun writeDismissLocked(context: Context, obj: JSONObject) {
        prefs(context).edit().putString(KEY_DISMISS, obj.toString()).apply()
    }
}
