package com.vidsave.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.LinkedHashMap
import java.util.Locale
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
 * - 自定义安全重定向拦截器（[RedirectInterceptor]）：允许 HTTP→HTTPS 升级与同协议跳转，
 *   严格禁止 HTTPS→HTTP 降级，并在跨域（host/port 变化）跳转时剥离 Cookie、Authorization、
 *   Proxy-Authorization、Origin 与 Referer；
 * - 衍生超时客户端实例按超时组合有界 LRU 缓存复用，共享连接池、Dispatcher 与 DNS 缓存。
 */
object NetClient {

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val DNS_TTL_MS = 5L * 60_000L
    private const val MAX_DNS_ENTRIES = 256
    private const val MAX_TIMEOUT_CLIENTS = 16
    private const val MAX_REDIRECTS = 10
    private const val DEFAULT_MAX_URL_LENGTH = 4096
    private val IPV4_NUMERIC_PART_RE = Regex("^(?:0x[0-9a-f]+|\\d+)$")

    /**
     * 仅供本地 JVM MockWebServer 单元测试放行回环地址的显式开关：
     * - 生产 Android（Dalvik/ART）运行时恒为 `false`（且正式包不包含 MockWebServer）；
     * - 单测可显式设为 `false` 验证 DNS 层回环拦截，或设为 `true` 放行本地回环测试。
     */
    @Volatile
    internal var allowLoopbackForTest: Boolean = isLocalMockWebServerTestEnv()

    private fun isLocalMockWebServerTestEnv(): Boolean {
        val vmName = runCatching { System.getProperty("java.vm.name") }.getOrNull().orEmpty()
        if (vmName.equals("Dalvik", ignoreCase = true)) return false
        return runCatching {
            Class.forName("okhttp3.mockwebserver.MockWebServer")
            true
        }.getOrDefault(false)
    }

    private fun isLoopbackHostname(normalizedHost: String): Boolean {
        val h = normalizedHost.trim().lowercase(Locale.ROOT)
            .removePrefix("[").removeSuffix("]")
            .trimEnd('.')
        return h == "localhost" || h == "127.0.0.1" || h == "::1"
    }

    /**
     * 安全重定向拦截器（支持 301/302/303/307/308，上限 [maxRedirects] 跳）：
     * - 允许 HTTP → HTTPS 升级与同协议跳转；
     * - 严格拒绝 HTTPS → HTTP 降级跳转；
     * - 跨域（host 或 port 不同）跳转时强制剥离 `Cookie`、`Authorization`、`Proxy-Authorization`、`Origin` 与 `Referer` 头。
     */
    internal class RedirectInterceptor(
        private val maxRedirects: Int = MAX_REDIRECTS,
        private val dns: Dns = cachingDns,
        private val blockPrivateRedirect: Boolean = true
    ) : Interceptor {

        override fun intercept(chain: Interceptor.Chain): Response {
            var request = chain.request()
            val initialHost = request.url.host
            if (blockPrivateRedirect &&
                isPrivateOrLocalHost(initialHost) &&
                !(allowLoopbackForTest && isLoopbackHostname(initialHost))
            ) {
                throw UnknownHostException("Blocked non-public address for host: $initialHost")
            }
            var initialHostPublic: Boolean? = null
            var response = chain.proceed(request)
            var followUpCount = 0

            while (isRedirectCode(response.code)) {
                val location = response.header("Location") ?: return response
                val targetUrl = request.url.resolve(location) ?: return response

                val srcScheme = request.url.scheme.lowercase(Locale.ROOT)
                val dstScheme = targetUrl.scheme.lowercase(Locale.ROOT)
                if (srcScheme == "https" && dstScheme == "http") {
                    response.close()
                    throw IOException("Refused HTTPS to HTTP downgrade redirect")
                }
                if (dstScheme != "http" && dstScheme != "https") {
                    return response
                }
                if (++followUpCount > maxRedirects) {
                    response.close()
                    throw IOException("Too many redirects ($maxRedirects)")
                }

                val sameHostAndPort = request.url.host.equals(targetUrl.host, ignoreCase = true) &&
                    request.url.port == targetUrl.port

                if (!sameHostAndPort && blockPrivateRedirect) {
                    if (isPrivateOrLocalHost(targetUrl.host) &&
                        !(allowLoopbackForTest && isLoopbackHostname(targetUrl.host))
                    ) {
                        response.close()
                        throw IOException("Refused redirect to private/loopback address")
                    }
                    val startedPublic = initialHostPublic ?: isPublicHost(initialHost, dns).also {
                        initialHostPublic = it
                    }
                    if (startedPublic && !isPublicHost(targetUrl.host, dns)) {
                        response.close()
                        throw IOException("Refused redirect from public host to private/loopback address")
                    }
                }

                val nextBuilder = request.newBuilder().url(targetUrl)
                val code = response.code
                val origMethod = request.method
                // 307/308 严格保留原 HTTP 方法与请求体；301/302/303 非 GET/HEAD 转为 GET
                if (code != 307 && code != 308 && origMethod != "GET" && origMethod != "HEAD") {
                    nextBuilder.method("GET", null)
                    nextBuilder.removeHeader("Transfer-Encoding")
                    nextBuilder.removeHeader("Content-Length")
                    nextBuilder.removeHeader("Content-Type")
                }

                if (!sameHostAndPort) {
                    nextBuilder.removeHeader("Cookie")
                    nextBuilder.removeHeader("Authorization")
                    nextBuilder.removeHeader("Proxy-Authorization")
                    nextBuilder.removeHeader("Origin")
                    nextBuilder.removeHeader("Referer")
                }

                response.close()
                request = nextBuilder.build()
                response = chain.proceed(request)
            }
            return response
        }

        private fun isRedirectCode(code: Int): Boolean =
            code == 301 || code == 302 || code == 303 || code == 307 || code == 308
    }

    /**
     * 带 TTL 与 SSRF 防护的内存 DNS 缓存：
     * - 解析结果返回前强制校验全部 [InetAddress] 为公网地址（除非处于显式允许的本地测试回环环境），
     *   在 DNS 层彻底阻断首跳私网请求、Fail-Open 与 DNS Rebinding TOCTOU；
     * - 满容时仅按过期时间淘汰最旧条目，绝不整表 `clear()`；
     * - 解析失败或命中私网拦截时不缓存。
     */
    internal class CachingDns(
        private val delegate: Dns = Dns.SYSTEM,
        private val ttlMs: Long = DNS_TTL_MS,
        private val maxEntries: Int = MAX_DNS_ENTRIES,
        private val clock: () -> Long = System::currentTimeMillis,
        private val blockPrivateAddresses: Boolean = true,
        private val allowLoopback: () -> Boolean = { allowLoopbackForTest }
    ) : Dns {

        private data class Entry(val addresses: List<InetAddress>, val expiresAtMs: Long)

        private val cache = LinkedHashMap<String, Entry>(maxEntries, 0.75f, false)

        override fun lookup(hostname: String): List<InetAddress> {
            val key = hostname.trim().lowercase(Locale.ROOT)
            val now = clock()
            val hit = synchronized(cache) {
                cache[key]?.takeIf { now < it.expiresAtMs && it.addresses.isNotEmpty() }
            }
            if (hit != null) {
                validateResolvedAddresses(hostname, key, hit.addresses)
                return hit.addresses
            }
            val resolved = try {
                delegate.lookup(hostname)
            } catch (t: Throwable) {
                evict(key)
                throw t
            }
            if (resolved.isEmpty()) {
                evict(key)
                throw UnknownHostException("Empty DNS result for host: $hostname")
            }
            validateResolvedAddresses(hostname, key, resolved)
            synchronized(cache) {
                cache.remove(key)
                if (cache.size >= maxEntries) {
                    evictExpiredLocked(now)
                    while (cache.size >= maxEntries && cache.isNotEmpty()) {
                        val eldestKey = cache.entries.minByOrNull { it.value.expiresAtMs }?.key ?: break
                        cache.remove(eldestKey)
                    }
                }
                cache[key] = Entry(resolved, now + ttlMs)
            }
            return resolved
        }

        private fun validateResolvedAddresses(
            hostname: String,
            normalizedHost: String,
            addresses: List<InetAddress>
        ) {
            if (!blockPrivateAddresses) return
            val loopbackOk = allowLoopback() && isLoopbackHostname(normalizedHost)
            val hasBlocked = addresses.any { addr ->
                !isPublicAddress(addr) && !(loopbackOk && addr.isLoopbackAddress)
            }
            if (hasBlocked) {
                evict(normalizedHost)
                throw UnknownHostException("Blocked non-public address for host: $hostname")
            }
        }

        private fun evictExpiredLocked(now: Long) {
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                if (now >= it.next().value.expiresAtMs) {
                    it.remove()
                }
            }
        }

        fun evict(hostname: String) {
            val key = hostname.trim().lowercase(Locale.ROOT)
            synchronized(cache) {
                cache.remove(key)
            }
        }

        fun clear() {
            synchronized(cache) {
                cache.clear()
            }
        }

        fun size(): Int = synchronized(cache) { cache.size }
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
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(RedirectInterceptor())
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

    private val http1Pool = ConnectionPool(32, 45, TimeUnit.SECONDS)

    val http1Client: OkHttpClient by lazy {
        client.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(http1Pool)
            .build()
    }

    private val http1TimeoutClients = object : LinkedHashMap<Long, OkHttpClient>(MAX_TIMEOUT_CLIENTS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, OkHttpClient>?): Boolean =
            size > MAX_TIMEOUT_CLIENTS
    }

    /**
     * 强制 HTTP/1.1 独立连接池的超时衍生客户端（专供 HLS 多路并发分片拉流使用）：
     * - 避免 OkHttp 默认 HTTP/2 把同域名 6~16 路并发全部多路复用到单条 TCP 连接上，
     *   被 CDN/代理单连接限速或拥塞窗口（cwnd）锁死；
     * - 45s 较短空闲保活窗口 + 支持按需驱逐空闲连接（[evictHttp1Idle]），自动轮换被限速的 TCP 管道。
     */
    fun withHttp1Timeouts(connectMs: Long, readMs: Long): OkHttpClient {
        val key = (connectMs shl 32) xor (readMs and 0xFFFF_FFFFL)
        synchronized(http1TimeoutClients) {
            http1TimeoutClients[key]?.let { return it }
            val created = http1Client.newBuilder()
                .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                .readTimeout(readMs, TimeUnit.MILLISECONDS)
                .build()
            http1TimeoutClients[key] = created
            return created
        }
    }

    /**
     * 创建独立的单会话 HTTP/1.1 连接池（供多路并发下载/流拉取会话隔离使用，避免单任务驱逐影响全局池）。
     */
    fun newHttp1Pool(maxIdle: Int = 32, keepAliveSec: Long = 45L): ConnectionPool =
        ConnectionPool(maxIdle, keepAliveSec, TimeUnit.SECONDS)

    /**
     * 基于指定 [ConnectionPool] 派生 HTTP/1.1 超时客户端，保留 `Protocol.HTTP_1_1`、
     * `dispatcher`、`cachingDns`、`RedirectInterceptor`、禁止自动重定向与连接失败重试策略。
     */
    fun withHttp1Pool(pool: ConnectionPool, connectMs: Long, readMs: Long): OkHttpClient =
        http1Client.newBuilder()
            .connectionPool(pool)
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .build()

    /**
     * 创建独立的单会话 HTTP/2 连接池（供多池并行打破单 TCP 限速与队头阻塞，并支持按需轮换驱逐）。
     */
    fun newHttp2Pool(maxIdle: Int = 8, keepAliveSec: Long = 60L): ConnectionPool =
        ConnectionPool(maxIdle, keepAliveSec, TimeUnit.SECONDS)

    /**
     * 基于指定 [ConnectionPool] 派生默认 HTTP/2 + HTTP/1.1 协商的超时客户端（不强锁 `Protocol.HTTP_1_1`），
     * 保留 `client` 的 `dispatcher`、`cachingDns`、`RedirectInterceptor`、TLS/Cookie/重定向与重试策略。
     */
    fun withHttp2Pool(
        pool: ConnectionPool,
        connectMs: Long = 12_000L,
        readMs: Long = 15_000L
    ): OkHttpClient =
        client.newBuilder()
            .connectionPool(pool)
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .build()

    /**
     * 异步驱逐指定连接池中的全部空闲连接：派发至 OkHttp 调度线程池执行，
     * 避免阻塞调用方锁或触发主线程 `NetworkOnMainThreadException`。
     */
    fun evictPoolAsync(pool: ConnectionPool) {
        runCatching {
            http1Client.dispatcher.executorService.execute {
                runCatching { pool.evictAll() }
            }
        }.onFailure {
            runCatching { pool.evictAll() }
        }
    }

    /**
     * 驱逐 HTTP/1.1 分片连接池中的空闲连接，迫使后续分片建立新 TCP 连接绕开单连接限速/老化管道。
     */
    fun evictHttp1Idle() {
        evictPoolAsync(http1Pool)
    }

    /**
     * 异步驱逐全局 HTTP/2 与 HTTP/1.1 连接池中的所有空闲连接（例如网络切换/断网时立即清理失效套接字）。
     */
    fun evictAllIdleAsync() {
        runCatching {
            client.dispatcher.executorService.execute {
                runCatching { client.connectionPool.evictAll() }
                runCatching { http1Pool.evictAll() }
            }
        }.onFailure {
            runCatching { client.connectionPool.evictAll() }
            runCatching { http1Pool.evictAll() }
        }
    }

    /**
     * 协程可取消的 OkHttp 异步执行：协程取消时立即调用 [Call.cancel]，实现秒级中断。
     * 调用方负责关闭返回的 [Response]（例如 `resp.use { ... }`）。
     */
    @PublishedApi
    internal suspend fun executeCallCancellable(
        call: Call,
        customClient: OkHttpClient
    ): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            // 协程 cancel() 可能在主线程触发，派发到 OkHttp 调度线程池避免 NetworkOnMainThreadException 被吞
            runCatching {
                customClient.dispatcher.executorService.execute {
                    runCatching { call.cancel() }
                }
            }.onFailure {
                runCatching { call.cancel() }
            }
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
                    // onCancellation 可能在主线程触发，派发到 OkHttp 调度线程池避免 NetworkOnMainThreadException 导致 FD 泄漏
                    runCatching {
                        customClient.dispatcher.executorService.execute {
                            runCatching { res.close() }
                        }
                    }.onFailure {
                        runCatching { res.close() }
                    }
                }
            }
        })
    }

    suspend fun executeCancellable(
        req: Request,
        customClient: OkHttpClient = client
    ): Response = executeCallCancellable(customClient.newCall(req), customClient)

    /**
     * 协程可取消的 OkHttp 请求执行与响应自动关闭封装：
     * 协程取消时通过线程安全的 [Call.cancel] 中断底层流（避免跨线程直接 resp.close() 引发 Okio 竞争），
     * 并在退出时注销回调，消除各调用方重复样板。
     */
    internal suspend inline fun <T> useCancellable(
        req: Request,
        customClient: OkHttpClient = client,
        block: (Response) -> T
    ): T {
        val call = customClient.newCall(req)
        val resp = executeCallCancellable(call, customClient)
        val handle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching {
                    customClient.dispatcher.executorService.execute {
                        runCatching { call.cancel() }
                    }
                }.onFailure {
                    runCatching { call.cancel() }
                }
            }
        }
        return try {
            resp.use {
                currentCoroutineContext().ensureActive()
                block(it)
            }
        } finally {
            handle.dispose()
        }
    }

    /** 清空内存 DNS 缓存（例如切换网络或代理后强制重新解析） */
    fun clearDnsCache() {
        cachingDns.clear()
    }

    /**
     * 校验 [InetAddress] 是否为公网单播地址（拦截 loopback、site-local、link-local、any-local、
     * multicast、CGNAT `100.64.0.0/10`、ULA `fc00::/7` 及 IPv4-mapped IPv6 内网地址）。
     */
    fun isPublicAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return false
        }
        val bytes = addr.address
        return when (bytes.size) {
            4 -> isPublicIpv4(
                bytes[0].toInt() and 0xFF,
                bytes[1].toInt() and 0xFF,
                bytes[2].toInt() and 0xFF
            )
            16 -> {
                // IPv4-mapped IPv6 (::ffff:a.b.c.d)
                val isV4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
                    (bytes[10].toInt() and 0xFF) == 0xFF &&
                    (bytes[11].toInt() and 0xFF) == 0xFF
                if (isV4Mapped) {
                    return isPublicIpv4(
                        bytes[12].toInt() and 0xFF,
                        bytes[13].toInt() and 0xFF,
                        bytes[14].toInt() and 0xFF
                    )
                }
                // IPv4-compatible IPv6 (::a.b.c.d)
                val isV4Compat = (0 until 12).all { bytes[it].toInt() == 0 }
                if (isV4Compat) {
                    return isPublicIpv4(
                        bytes[12].toInt() and 0xFF,
                        bytes[13].toInt() and 0xFF,
                        bytes[14].toInt() and 0xFF
                    )
                }
                // IPv4-translated IPv6 (::ffff:0:0:0/96)
                val isV4Translated = (0 until 8).all { bytes[it].toInt() == 0 } &&
                    (bytes[8].toInt() and 0xFF) == 0xFF &&
                    (bytes[9].toInt() and 0xFF) == 0xFF &&
                    bytes[10].toInt() == 0 &&
                    bytes[11].toInt() == 0
                if (isV4Translated) return false
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                val b2 = bytes[2].toInt() and 0xFF
                val b3 = bytes[3].toInt() and 0xFF
                val b4 = bytes[4].toInt() and 0xFF
                val b5 = bytes[5].toInt() and 0xFF
                // NAT64 well-known prefix 64:ff9b::/96 & local-use prefix 64:ff9b:1::/48
                if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) {
                    val isWellKnownNat64 = (4 until 12).all { bytes[it].toInt() == 0 }
                    val isLocalNat64 = b4 == 0x00 && b5 == 0x01
                    if (isWellKnownNat64 || isLocalNat64) return false
                }
                // 6to4 (2002::/16) & Teredo (2001:0000::/32)
                if (b0 == 0x20 && b1 == 0x02) return false
                if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false
                // 放行 IPv6 双栈 Fake-IP 网段 fc00::/18（兼容 Clash / Sing-box / Mihomo），保留其余 ULA fc00::/7 拦截
                if ((b0 and 0xFE) == 0xFC && !(b0 == 0xFC && b1 == 0x00 && (b2 and 0xC0) == 0x00)) return false
                // Link-local fe80::/10 & deprecated site-local fec0::/10
                if (b0 == 0xFE && ((b1 and 0xC0) == 0x80 || (b1 and 0xC0) == 0xC0)) return false
                // Multicast ff00::/8
                if (b0 == 0xFF) return false
                true
            }
            else -> false
        }
    }

    private fun isPublicIpv4(b0: Int, b1: Int, b2: Int): Boolean = when {
        b0 == 0 -> false                                 // 0.0.0.0/8
        b0 == 10 -> false                                // 10.0.0.0/8
        b0 == 100 && (b1 and 0xC0) == 64 -> false        // 100.64.0.0/10 (CGNAT)
        b0 == 127 -> false                               // 127.0.0.0/8 (loopback)
        b0 == 169 && b1 == 254 -> false                  // 169.254.0.0/16 (link-local)
        b0 == 172 && b1 in 16..31 -> false               // 172.16.0.0/12
        b0 == 192 && b1 == 0 && b2 == 0 -> false         // 192.0.0.0/24
        b0 == 192 && b1 == 168 -> false                  // 192.168.0.0/16
        // 198.18.0.0/15 放行（兼容 Clash / Sing-box / Mihomo Fake-IP 代理模式）
        b0 >= 224 -> false                               // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved
        else -> true
    }

    /**
     * 纯本地（零 DNS）校验主机名或 IP 字面量是否指向本机、局域网或保留地址：
     * - 覆盖 `localhost` / `.localhost` / `.local` / `::1` / `::` / `0.0.0.0`；
     * - 覆盖标准与混淆 IPv4（简写/八进制/十六进制/纯整数）及 IPv6 ULA / link-local / IPv4-mapped IPv6。
     */
    fun isPrivateOrLocalHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return true
        val h = host.trim().lowercase(Locale.ROOT)
            .removePrefix("[").removeSuffix("]")
            .trimEnd('.')
            .substringBefore('%')
        if (h.isEmpty()) return true
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") ||
            h == "::1" || h == "::" || h == "0.0.0.0"
        ) {
            return true
        }
        if (h.contains(':')) {
            val bytes = parseIpv6Bytes(h) ?: return true
            val addr = runCatching { InetAddress.getByAddress(bytes) }.getOrNull() ?: return true
            return !isPublicAddress(addr)
        }
        val parts = h.split('.')
        if (parts.size in 1..4 && parts.all { IPV4_NUMERIC_PART_RE.matches(it) }) {
            if (parts.size < 4) return true
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.startsWith("0x") || (p.length > 1 && p[0] == '0')) return true
                val v = p.toIntOrNull() ?: return true
                if (v !in 0..255) return true
                octets[i] = v
            }
            return !isPublicIpv4(octets[0], octets[1], octets[2])
        }
        return false
    }

    /**
     * 纯本地（零 DNS）解析 IPv6 字面量为 16 字节数组：
     * 支持全写、任意位置 `::` 压缩（含 `0::1`）、以及尾部内嵌点分十进制 IPv4（如 `::127.0.0.1`、`::ffff:127.0.0.1`）。
     * 任何格式非法或含混淆 IPv4（八进制/十六进制/缺段）的输入返回 `null`（由调用方 fail-closed 拦截）。
     */
    private fun parseIpv6Bytes(literal: String): ByteArray? {
        if (literal.isEmpty()) return null
        val doubleColonIdx = literal.indexOf("::")
        if (doubleColonIdx != -1 && literal.indexOf("::", doubleColonIdx + 2) != -1) return null

        fun parseStrictIpv4Tail(v4: String): IntArray? {
            val parts = v4.split('.')
            if (parts.size != 4) return null
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3) return null
                if (p.length > 1 && p[0] == '0') return null
                if (!p.all { it in '0'..'9' }) return null
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                octets[i] = v
            }
            return octets
        }

        fun parseSegmentList(segment: String, allowIpv4Tail: Boolean): List<Int>? {
            if (segment.isEmpty()) return emptyList()
            val rawParts = segment.split(':')
            val out = ArrayList<Int>(rawParts.size + 1)
            for (i in rawParts.indices) {
                val part = rawParts[i]
                if (part.isEmpty()) return null
                if (part.contains('.')) {
                    if (!allowIpv4Tail || i != rawParts.lastIndex) return null
                    val octets = parseStrictIpv4Tail(part) ?: return null
                    out.add((octets[0] shl 8) or octets[1])
                    out.add((octets[2] shl 8) or octets[3])
                } else {
                    if (part.length > 4) return null
                    val v = part.toIntOrNull(16) ?: return null
                    if (v !in 0..0xFFFF) return null
                    out.add(v)
                }
            }
            return out
        }

        val groups = IntArray(8)
        if (doubleColonIdx == -1) {
            val parsed = parseSegmentList(literal, allowIpv4Tail = true) ?: return null
            if (parsed.size != 8) return null
            for (i in 0 until 8) groups[i] = parsed[i]
        } else {
            val leftStr = literal.substring(0, doubleColonIdx)
            val rightStr = literal.substring(doubleColonIdx + 2)
            val left = parseSegmentList(leftStr, allowIpv4Tail = false) ?: return null
            val right = parseSegmentList(rightStr, allowIpv4Tail = true) ?: return null
            if (left.size + right.size >= 8) return null
            for (i in left.indices) groups[i] = left[i]
            val rightStart = 8 - right.size
            for (i in right.indices) groups[rightStart + i] = right[i]
        }

        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            bytes[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
            bytes[i * 2 + 1] = (groups[i] and 0xFF).toByte()
        }
        return bytes
    }

    /** 校验 URL 是否为合法的公网 HTTP/HTTPS 地址（拦截非 http(s) 协议及本机/私网字面量） */
    fun isPublicHttpUrl(url: String?, maxLength: Int = DEFAULT_MAX_URL_LENGTH): Boolean {
        if (url.isNullOrBlank() || url.length > maxLength) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host ?: return false
        return !isPrivateOrLocalHost(host)
    }

    /** 校验主机名解析结果是否全部为公网地址（Fail-Closed：私网/本机字面量或 DNS 解析失败均判为非公网） */
    fun isPublicHost(host: String, dns: Dns = cachingDns): Boolean {
        val h = host.trim().lowercase(Locale.ROOT)
        if (isPrivateOrLocalHost(h)) return false
        val addrs = runCatching { dns.lookup(h) }.getOrNull() ?: return false
        return addrs.isNotEmpty() && addrs.all { isPublicAddress(it) }
    }

    /** 判断两个 URL 是否同主机且同端口（用于跨域 Cookie/凭据防泄漏校验） */
    fun isSameHostAndPort(urlA: String, urlB: String): Boolean = runCatching {
        val a = URI(urlA)
        val b = URI(urlB)
        val schemeA = a.scheme ?: return@runCatching false
        val schemeB = b.scheme ?: return@runCatching false
        if (!schemeA.equals(schemeB, ignoreCase = true)) return@runCatching false
        val hostA = a.host ?: return@runCatching false
        val hostB = b.host ?: return@runCatching false
        if (!hostA.equals(hostB, ignoreCase = true)) return@runCatching false
        effectivePort(a) == effectivePort(b)
    }.getOrDefault(false)

    private fun effectivePort(u: URI): Int {
        if (u.port != -1) return u.port
        return when (u.scheme?.lowercase(Locale.ROOT)) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
    }

    fun browserRequest(
        url: String,
        referer: String? = null,
        cookie: String? = null,
        accept: String = "*/*",
        includeOrigin: Boolean = true
    ): Request.Builder = Request.Builder()
        .url(url)
        .header("User-Agent", MOBILE_UA)
        .header("Accept", accept)
        .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        .apply {
            if (!referer.isNullOrBlank()) {
                val refOrigin = FormatUtil.originOf(referer)
                val targetOrigin = FormatUtil.originOf(url)
                val sameOrigin = refOrigin.equals(targetOrigin, ignoreCase = true)
                header("Referer", referer)
                if (includeOrigin) {
                    header("Origin", refOrigin)
                }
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

    /** 协程可取消版：拉取文本响应并保留 HTTP 状态码 */
    suspend fun getTextResponseCancellable(
        url: String,
        connectMs: Long = 10_000L,
        readMs: Long = 15_000L,
        maxBytes: Int = 2 * 1024 * 1024,
        accept: String = "text/html,*/*;q=0.8",
        referer: String? = null,
        cookie: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): TextResponse? {
        currentCoroutineContext().ensureActive()
        return try {
            val req = browserRequest(url, referer = referer, cookie = cookie, accept = accept).apply {
                for ((k, v) in extraHeaders) header(k, v)
            }.build()
            useCancellable(req, withTimeouts(connectMs, readMs)) { resp ->
                if (!resp.isSuccessful) return@useCancellable TextResponse(resp.code, "")
                val body = resp.body ?: return null
                val baos = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
                val buf = ByteArray(32 * 1024)
                body.byteStream().use { ins ->
                    var total = 0
                    while (total < maxBytes) {
                        currentCoroutineContext().ensureActive()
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
            currentCoroutineContext().ensureActive()
            null
        }
    }

    /** 协程可取消版：拉取文本响应（带字节上限保护） */
    suspend fun getTextCancellable(
        url: String,
        connectMs: Long = 10_000L,
        readMs: Long = 15_000L,
        maxBytes: Int = 2 * 1024 * 1024,
        accept: String = "text/html,*/*;q=0.8",
        referer: String? = null,
        cookie: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): String? {
        val res = getTextResponseCancellable(
            url, connectMs, readMs, maxBytes, accept, referer, cookie, extraHeaders
        ) ?: return null
        return if (res.code in 200..299) res.body else null
    }

    /** 可立即取消的异步前缀探测（基于 [executeCancellable]，只读前 maxBytes 字节，任一命中即可 cancel 其余在途请求） */
    suspend fun peekAsciiCancellable(
        url: String,
        referer: String? = null,
        cookie: String? = null,
        timeoutMs: Long = 8_000L,
        maxBytes: Int = 4096,
        connectMs: Long = timeoutMs,
        readMs: Long = timeoutMs
    ): String? {
        currentCoroutineContext().ensureActive()
        val rangeEnd = (maxBytes - 1).coerceAtLeast(0)
        val req = try {
            browserRequest(url, referer = referer, cookie = cookie, accept = "*/*")
                .header("Range", "bytes=0-$rangeEnd")
                .build()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }
        return try {
            useCancellable(req, withTimeouts(connectMs, readMs)) { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val buf = ByteArray(maxBytes)
                var total = 0
                body.byteStream().use { ins ->
                    while (total < maxBytes) {
                        currentCoroutineContext().ensureActive()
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
            currentCoroutineContext().ensureActive()
            null
        }
    }
}
