package com.vidsave.app.util

import android.content.Context
import android.webkit.CookieManager
import java.io.File
import java.net.URI
import java.util.Locale

/**
 * 管理 cookies.txt（Netscape 格式，yt-dlp 认这个）。
 *
 * 来源有两种：内置 WebView 登录 X 后自动导出，或用户手动粘贴。
 */
object CookieStore {

    private const val FILE_NAME = "cookies.txt"
    private val lock = Any()

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun exists(context: Context): Boolean = synchronized(lock) {
        file(context).let { it.isFile && it.length() > 0L }
    }

    data class ExportResult(
        val count: Int,
        val hasAuthToken: Boolean,
        val domains: Set<String>
    )

    private fun writeAtomically(context: Context, content: String) {
        synchronized(lock) {
            val target = file(context)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "$FILE_NAME.tmp.${System.nanoTime()}")
            try {
                tmp.writeText(content)
                if (!tmp.renameTo(target)) {
                    target.writeText(content)
                    tmp.delete()
                }
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            } finally {
                cachedSummary = null
                cachedXAuth = null
            }
        }
    }

    private fun isXOrTwitterHost(host: String): Boolean {
        val h = host.trim().trimStart('.').lowercase(Locale.ROOT)
        if (h.isEmpty()) return false
        return h == "x.com" || h.endsWith(".x.com") ||
            h == "twitter.com" || h.endsWith(".twitter.com")
    }

    /**
     * 把 api.x.com / api.twitter.com 这类子域统一收敛到主域。
     *
     * 之前是直接 `"." + host`，结果 api.x.com 的 cookie 被写成 `.api.x.com`，
     * yt-dlp 请求 x.com 时匹配不上，同一个 cookie 还会以两个 domain 各存一份。
     */
    private fun normalizeDomain(host: String): String {
        val h = host.lowercase(Locale.ROOT)
        return when {
            h == "x.com" || h.endsWith(".x.com") -> ".x.com"
            h == "twitter.com" || h.endsWith(".twitter.com") -> ".twitter.com"
            h == "t.co" || h.endsWith(".t.co") -> ".t.co"
            h.count { it == '.' } >= 1 -> ".$h"
            else -> h
        }
    }

    /**
     * 从 WebView 的 CookieManager 导出。
     * Android 的 getCookie() 会连 HttpOnly 的 cookie 一起返回，所以 auth_token 能拿到。
     */
    fun exportFromWebView(context: Context, urls: List<String>): ExportResult {
        val cm = CookieManager.getInstance()
        runCatching { cm.flush() }

        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        sb.append("# exported by VidSave\n\n")

        val seen = HashSet<String>()
        val domains = mutableSetOf<String>()
        var count = 0

        for (u in urls) {
            val raw = runCatching { cm.getCookie(u) }.getOrNull()
            if (raw.isNullOrBlank()) continue

            val host = runCatching { URI(u).host }.getOrNull() ?: continue
            val domain = normalizeDomain(host)
            domains += domain

            for (part in raw.split(";")) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                val name = part.substring(0, idx).trim()
                val value = part.substring(idx + 1).trim()
                if (name.isEmpty() || value.isEmpty()) continue
                if (!seen.add("$domain|$name")) continue

                val expiry = System.currentTimeMillis() / 1000L + 365L * 24 * 3600
                sb.append(domain).append('\t')
                    .append("TRUE").append('\t')
                    .append('/').append('\t')
                    .append("TRUE").append('\t')
                    .append(expiry).append('\t')
                    .append(name).append('\t')
                    .append(value).append('\n')
                count++
            }
        }

        if (count == 0) return ExportResult(0, false, emptySet())

        val content = sb.toString()
        writeAtomically(context, content)
        return ExportResult(count, content.contains("\tauth_token\t"), domains)
    }

    /**
     * 手动粘贴。接受两种输入：
     *  1) 浏览器里复制的 "name=value; name2=value2" 串
     *  2) 已经是 Netscape 格式的多行文本
     */
    fun importFromText(context: Context, text: String, defaultDomain: String = ".x.com"): ExportResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ExportResult(0, false, emptySet())

        if (trimmed.startsWith("#") || trimmed.contains("\t")) {
            writeAtomically(context, trimmed + "\n")
            val lines = trimmed.lines().count { it.isNotBlank() && !it.startsWith("#") }
            return ExportResult(lines, trimmed.contains("auth_token"), setOf(defaultDomain))
        }

        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        sb.append("# imported by VidSave\n\n")
        var count = 0
        val expiry = System.currentTimeMillis() / 1000L + 365L * 24 * 3600

        for (part in trimmed.split(";", "\n")) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val name = part.substring(0, idx).trim()
            val value = part.substring(idx + 1).trim()
            if (name.isEmpty() || value.isEmpty()) continue
            if (name.contains(' ')) continue

            sb.append(defaultDomain).append('\t')
                .append("TRUE").append('\t')
                .append('/').append('\t')
                .append("TRUE").append('\t')
                .append(expiry).append('\t')
                .append(name).append('\t')
                .append(value).append('\n')
            count++
        }

        if (count == 0) return ExportResult(0, false, emptySet())
        val content = sb.toString()
        writeAtomically(context, content)
        return ExportResult(count, content.contains("\tauth_token\t"), setOf(defaultDomain))
    }

    fun clear(context: Context) {
        synchronized(lock) {
            cachedSummary = null
            cachedXAuth = null
            runCatching { file(context).delete() }
        }
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
    }

    @Volatile
    private var cachedSummary: Pair<String, String>? = null

    fun summary(context: Context): String = synchronized(lock) {
        val f = file(context)
        if (!f.isFile) {
            cachedSummary = null
            return "未导入"
        }
        val len = f.length()
        if (len == 0L) {
            cachedSummary = null
            return "未导入"
        }
        val key = "${f.absolutePath}|${f.lastModified()}|$len"
        cachedSummary?.let { if (it.first == key) return it.second }

        val lines = runCatching { f.readLines() }.getOrDefault(emptyList())
        var n = 0
        var hasAuth = false
        var hasCt0 = false
        for (line in lines) {
            if (line.isBlank() || line.startsWith("#")) continue
            n++
            if (!hasAuth && line.contains("\tauth_token\t")) hasAuth = true
            if (!hasCt0 && line.contains("\tct0\t")) hasCt0 = true
        }

        // X 的接口要 auth_token + ct0 配对，缺 ct0 会 403
        val result = when {
            hasAuth && hasCt0 -> "$n 条 · 完整"
            hasAuth -> "$n 条 · 缺 ct0"
            else -> "$n 条 · 无登录"
        }
        cachedSummary = key to result
        result
    }

    data class XAuth(
        val authToken: String,
        val ct0: String,
        val cookieHeader: String
    )

    @Volatile
    private var cachedXAuth: Pair<String, XAuth?>? = null

    /** 从 cookies.txt 读取 X 登录态（auth_token + ct0），按文件时间戳缓存 */
    fun readXAuth(context: Context): XAuth? = synchronized(lock) {
        val f = file(context)
        if (!f.isFile) {
            cachedXAuth = null
            return null
        }
        val len = f.length()
        if (len == 0L) {
            cachedXAuth = null
            return null
        }
        val key = "${f.absolutePath}|${f.lastModified()}|$len"
        cachedXAuth?.let { if (it.first == key) return it.second }

        val lines = runCatching { f.readLines() }.getOrDefault(emptyList())
        var authToken: String? = null
        var ct0: String? = null
        val pairs = LinkedHashMap<String, String>()
        for (line in lines) {
            if (line.isBlank() || line.startsWith("#")) continue
            val cols = line.split('\t')
            if (cols.size < 7) continue
            val rawDomain = cols[0].trim()
            val parsedHost = if (rawDomain.contains("://")) {
                runCatching { URI(rawDomain).host }.getOrNull().orEmpty()
            } else {
                rawDomain
            }
            if (!isXOrTwitterHost(parsedHost)) continue
            val name = cols[5].trim()
            val value = cols[6].trim()
            if (name.isEmpty() || value.isEmpty()) continue
            pairs[name] = value
            if (name == "auth_token") authToken = value
            if (name == "ct0") ct0 = value
        }
        val res = if (!authToken.isNullOrBlank() && !ct0.isNullOrBlank()) {
            XAuth(authToken, ct0, pairs.entries.joinToString("; ") { "${it.key}=${it.value}" })
        } else {
            null
        }
        cachedXAuth = key to res
        res
    }

    /** 给 WebView 用的：X 相关的 cookie 导出地址 */
    val X_URLS = listOf(
        "https://x.com",
        "https://api.x.com",
        "https://twitter.com",
        "https://api.twitter.com"
    )
}
