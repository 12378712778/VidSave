package com.vidsave.app.util

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 全局共享的 OkHttp 4.12 网络基座（HTTP/2 多路复用 + 连接池复用 + TTL DNS 缓存 + 自动 GZIP）。
 *
 * 相比旧版裸 HttpURLConnection：
 * - 单次 TLS 握手可被 4~12 路并发 Range 分片、X/TG 接口和翻页请求复用；
 * - Dispatcher 放开 maxRequests = 128 / maxRequestsPerHost = 32，避免多任务并发互相排队；
 * - 5 分钟 TTL 内存 DNS 缓存，显著压低多路分片与弱网代理下的重复域名解析耗时；
 * - 衍生超时客户端实例按超时组合缓存复用，共享连接池、Dispatcher 与 DNS 缓存。
 */
object NetClient {

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val DNS_TTL_MS = 5L * 60_000L
    private const val MAX_DNS_ENTRIES = 256

    /** 带 TTL 的内存 DNS 缓存（解析失败不缓存，超时自动回退系统 DNS） */
    internal class CachingDns(
        private val delegate: Dns = Dns.SYSTEM,
        private val ttlMs: Long = DNS_TTL_MS,
        private val maxEntries: Int = MAX_DNS_ENTRIES,
        private val clock: () -> Long = System::currentTimeMillis
    ) : Dns {

        private data class Entry(val addresses: List<InetAddress>, val expiresAtMs: Long)

        private val cache = ConcurrentHashMap<String, Entry>()

        override fun lookup(hostname: String): List<InetAddress> {
            val key = hostname.lowercase(Locale.ROOT)
            val now = clock()
            cache[key]?.let { hit ->
                if (now < hit.expiresAtMs && hit.addresses.isNotEmpty()) {
                    return hit.addresses
                }
            }
            val resolved = try {
                delegate.lookup(hostname)
            } catch (t: Throwable) {
                cache.remove(key)
                throw t
            }
            if (resolved.isNotEmpty()) {
                if (cache.size >= maxEntries) {
                    evictExpired(now)
                    if (cache.size >= maxEntries) {
                        cache.clear()
                    }
                }
                cache[key] = Entry(resolved, now + ttlMs)
            }
            return resolved
        }

        private fun evictExpired(now: Long) {
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                if (now >= it.next().value.expiresAtMs) {
                    it.remove()
                }
            }
        }

        fun evict(hostname: String) {
            cache.remove(hostname.lowercase(Locale.ROOT))
        }

        fun clear() {
            cache.clear()
        }

        fun size(): Int = cache.size
    }

    private val cachingDns = CachingDns()

    val client: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 128
            maxRequestsPerHost = 32
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(48, 5, TimeUnit.MINUTES))
            .dns(cachingDns)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val timeoutClients = ConcurrentHashMap<Long, OkHttpClient>()

    fun withTimeouts(connectMs: Long, readMs: Long): OkHttpClient {
        val key = (connectMs shl 32) xor (readMs and 0xFFFF_FFFFL)
        return timeoutClients.computeIfAbsent(key) {
            client.newBuilder()
                .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                .readTimeout(readMs, TimeUnit.MILLISECONDS)
                .build()
        }
    }

    /** 清空内存 DNS 缓存（例如切换网络或代理后强制重新解析） */
    fun clearDnsCache() {
        cachingDns.clear()
    }

    /** 剔除单个域名的 DNS 缓存 */
    fun evictDns(hostname: String) {
        cachingDns.evict(hostname)
    }

    private val lastEvictMs = AtomicLong(0L)
    private const val EVICT_COOLDOWN_MS = 5_000L

    /** 断流/SSL 异常时带 5s 冷却窗口清理空闲半开连接，防止单路抖动误杀其余并发健康长连接 */
    fun evictIdleConnections() {
        val now = System.currentTimeMillis()
        val prev = lastEvictMs.get()
        if (now - prev < EVICT_COOLDOWN_MS) return
        if (!lastEvictMs.compareAndSet(prev, now)) return
        runCatching { client.connectionPool.evictAll() }
    }

    fun originOf(url: String): String = runCatching {
        val u = URI(url)
        "${u.scheme}://${u.host}"
    }.getOrDefault(url)

    fun browserRequest(
        url: String,
        referer: String? = null,
        cookie: String? = null,
        accept: String = "*/*"
    ): Request.Builder = Request.Builder()
        .url(url)
        .header("User-Agent", MOBILE_UA)
        .header("Accept", accept)
        .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        .apply {
            if (!referer.isNullOrBlank()) {
                header("Referer", referer)
                header("Origin", originOf(referer))
            }
            if (!cookie.isNullOrBlank()) {
                header("Cookie", cookie)
            }
        }

    data class TextResponse(val code: Int, val body: String)

    /** 拉取文本响应并保留 HTTP 状态码（GraphQL 400/404 需要区分后回落 yt-dlp） */
    fun getTextResponse(
        url: String,
        connectMs: Long = 10_000L,
        readMs: Long = 15_000L,
        maxBytes: Int = 2 * 1024 * 1024,
        accept: String = "text/html,*/*;q=0.8",
        referer: String? = null,
        cookie: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): TextResponse? {
        return try {
            val req = browserRequest(url, referer = referer, cookie = cookie, accept = accept).apply {
                for ((k, v) in extraHeaders) header(k, v)
            }.build()
            withTimeouts(connectMs, readMs).newCall(req).execute().use { resp ->
                val body = resp.body ?: return null
                val baos = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
                val buf = ByteArray(32 * 1024)
                body.byteStream().use { ins ->
                    var total = 0
                    while (total < maxBytes) {
                        val n = ins.read(buf, 0, minOf(buf.size, maxBytes - total))
                        if (n <= 0) break
                        baos.write(buf, 0, n)
                        total += n
                    }
                }
                TextResponse(resp.code, baos.toString(Charsets.UTF_8.name()))
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** 拉取文本响应（带字节上限保护，防止误拉大文件撑爆内存） */
    fun getText(
        url: String,
        connectMs: Long = 10_000L,
        readMs: Long = 15_000L,
        maxBytes: Int = 2 * 1024 * 1024,
        accept: String = "text/html,*/*;q=0.8",
        referer: String? = null,
        cookie: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): String? {
        val res = getTextResponse(
            url, connectMs, readMs, maxBytes, accept, referer, cookie, extraHeaders
        ) ?: return null
        return if (res.code in 200..299) res.body else null
    }

    /** 只读前 maxBytes 字节（用于判断 #EXTM3U / 拦截页） */
    fun peekAscii(
        url: String,
        referer: String? = null,
        cookie: String? = null,
        connectMs: Long = 6_000L,
        readMs: Long = 6_000L,
        maxBytes: Int = 4096
    ): String? {
        return try {
            val req = browserRequest(url, referer = referer, cookie = cookie, accept = "*/*").build()
            withTimeouts(connectMs, readMs).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val buf = ByteArray(maxBytes)
                val n = body.byteStream().use { it.read(buf) }
                if (n <= 0) null else String(buf, 0, n, Charsets.ISO_8859_1)
            }
        } catch (_: Throwable) {
            null
        }
    }
}
