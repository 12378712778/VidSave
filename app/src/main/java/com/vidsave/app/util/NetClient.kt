package com.vidsave.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 全局共享的 OkHttp 4.12 网络基座（HTTP/2 多路复用 + 连接池复用 + TTL DNS 缓存 + 自动 GZIP）。
 *
 * 相比旧版裸 HttpURLConnection：
 * - 单次 TLS 握手可被 4~12 路并发 Range 分片、X/TG 接口和翻页请求复用；
 * - Dispatcher 放开 maxRequests = 128 / maxRequestsPerHost = 32，避免多任务并发互相排队；
 * - 5 分钟 TTL 内存 DNS 缓存，显著压低多路分片与弱网代理下的重复域名解析耗时；
 * - 衍生超时客户端实例按超时组合有界 LRU 缓存复用，共享连接池、Dispatcher 与 DNS 缓存。
 */
object NetClient {

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val DNS_TTL_MS = 5L * 60_000L
    private const val MAX_DNS_ENTRIES = 256
    private const val MAX_TIMEOUT_CLIENTS = 16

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
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val timeoutClients = object : LinkedHashMap<Long, OkHttpClient>(MAX_TIMEOUT_CLIENTS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, OkHttpClient>?): Boolean =
            size > MAX_TIMEOUT_CLIENTS
    }

    fun withTimeouts(connectMs: Long, readMs: Long): OkHttpClient {
        val key = (connectMs shl 32) xor (readMs and 0xFFFF_FFFFL)
        synchronized(timeoutClients) {
            timeoutClients[key]?.let { return it }
            val created = client.newBuilder()
                .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                .readTimeout(readMs, TimeUnit.MILLISECONDS)
                .build()
            timeoutClients[key] = created
            return created
        }
    }

    /**
     * 协程可取消的 OkHttp 异步执行：协程取消时立即调用 [Call.cancel]，实现秒级中断。
     * 调用方负责关闭返回的 [Response]（例如 `resp.use { ... }`）。
     */
    suspend fun executeCancellable(
        req: Request,
        customClient: OkHttpClient = client
    ): Response = suspendCancellableCoroutine { cont ->
        val call = customClient.newCall(req)
        cont.invokeOnCancellation {
            runCatching { call.cancel() }
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (!cont.isActive) {
                    runCatching { response.close() }
                    return
                }
                cont.resume(response) { _, res, _ ->
                    runCatching { res.close() }
                }
            }
        })
    }

    /** 清空内存 DNS 缓存（例如切换网络或代理后强制重新解析） */
    fun clearDnsCache() {
        cachingDns.clear()
    }

    /** 剔除单个域名的 DNS 缓存 */
    fun evictDns(hostname: String) {
        cachingDns.evict(hostname)
    }

    /**
     * 保留签名兼容；OkHttp 连接池自身会自动回收失效/半开连接，
     * 不再无差别 evictAll() 误杀其余并发健康长连接。
     */
    fun evictIdleConnections() {
        // no-op: avoid destroying healthy multiplexed connections in the shared pool
    }

    fun originOf(url: String): String = runCatching {
        val u = URI(url)
        val scheme = u.scheme
        val host = u.host
        if (scheme == null || host == null) return@runCatching url
        val port = u.port
        val isDefaultPort = port == -1 ||
            (scheme.equals("http", ignoreCase = true) && port == 80) ||
            (scheme.equals("https", ignoreCase = true) && port == 443)
        if (isDefaultPort) "$scheme://$host" else "$scheme://$host:$port"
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
                val refOrigin = originOf(referer)
                val targetOrigin = originOf(url)
                val sameOrigin = refOrigin.equals(targetOrigin, ignoreCase = true)
                header("Referer", referer)
                header("Origin", refOrigin)
                header("Sec-Fetch-Site", if (sameOrigin) "same-origin" else "cross-site")
                header("Sec-Fetch-Mode", "cors")
                header("Sec-Fetch-Dest", "empty")
            } else {
                header("Sec-Fetch-Site", "none")
                header("Sec-Fetch-Mode", "navigate")
                header("Sec-Fetch-Dest", "document")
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
        } catch (e: CancellationException) {
            throw e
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

    /** 只读前 maxBytes 字节（用于判断 #EXTM3U / 拦截页；带 Range 避免截断流销毁连接池，循环读满缓冲防拆包误判） */
    fun peekAscii(
        url: String,
        referer: String? = null,
        cookie: String? = null,
        connectMs: Long = 6_000L,
        readMs: Long = 6_000L,
        maxBytes: Int = 4096
    ): String? {
        return try {
            val rangeEnd = (maxBytes - 1).coerceAtLeast(0)
            val req = browserRequest(url, referer = referer, cookie = cookie, accept = "*/*")
                .header("Range", "bytes=0-$rangeEnd")
                .build()
            withTimeouts(connectMs, readMs).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val buf = ByteArray(maxBytes)
                var total = 0
                body.byteStream().use { ins ->
                    while (total < maxBytes) {
                        val n = ins.read(buf, total, maxBytes - total)
                        if (n <= 0) break
                        total += n
                    }
                }
                if (total <= 0) null else String(buf, 0, total, Charsets.ISO_8859_1)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** 可立即取消的异步前缀探测（用于多路并发 probePlaylist，任一命中即可 cancel 其余在途请求） */
    suspend fun peekAsciiCancellable(
        url: String,
        referer: String? = null,
        cookie: String? = null,
        timeoutMs: Long = 8000L
    ): String? {
        val maxBytes = 4096
        val req = try {
            browserRequest(url, referer = referer, cookie = cookie, accept = "*/*")
                .header("Range", "bytes=0-4095")
                .build()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }
        val call = withTimeouts(timeoutMs, timeoutMs).newCall(req)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val body = resp.body ?: return@use null
                            val buf = ByteArray(maxBytes)
                            var total = 0
                            body.byteStream().use { ins ->
                                while (total < maxBytes) {
                                    val n = ins.read(buf, total, maxBytes - total)
                                    if (n <= 0) break
                                    total += n
                                }
                            }
                            if (total <= 0) null else String(buf, 0, total, Charsets.ISO_8859_1)
                        }
                    } catch (_: Throwable) {
                        null
                    }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }
    }
}
