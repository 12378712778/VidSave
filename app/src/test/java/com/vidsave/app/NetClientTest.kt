package com.vidsave.app

import com.vidsave.app.util.NetClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class NetClientTest {

    @Test
    fun cachingDns_hitsCacheWithinTtlAndRefreshesAfterExpiry() {
        val now = AtomicLong(1_000L)
        val lookups = AtomicInteger(0)
        val addr1 = listOf(InetAddress.getByAddress("example.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        val addr2 = listOf(InetAddress.getByAddress("example.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 35)))

        val delegate = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val n = lookups.incrementAndGet()
                return if (n == 1) addr1 else addr2
            }
        }
        val dns = NetClient.CachingDns(delegate = delegate, ttlMs = 5_000L, clock = { now.get() })

        assertEquals(addr1, dns.lookup("Example.COM"))
        assertEquals(addr1, dns.lookup("example.com"))
        assertEquals("TTL 内应命中缓存只查一次", 1, lookups.get())

        now.addAndGet(5_001L)
        assertEquals(addr2, dns.lookup("example.com"))
        assertEquals("TTL 过期后应重新解析", 2, lookups.get())

        dns.evict("EXAMPLE.COM")
        dns.lookup("example.com")
        assertEquals("手动剔除后应重新解析", 3, lookups.get())
    }

    @Test
    fun cachingDns_doesNotCacheFailuresAndRecoversImmediately() {
        val now = AtomicLong(1_000L)
        val lookups = AtomicInteger(0)
        val okAddr = listOf(InetAddress.getByAddress("cdn.test", byteArrayOf(1, 1, 1, 1)))

        val delegate = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (lookups.incrementAndGet() == 1) {
                    throw UnknownHostException(hostname)
                }
                return okAddr
            }
        }
        val dns = NetClient.CachingDns(delegate = delegate, ttlMs = 60_000L, clock = { now.get() })

        var threw = false
        try {
            dns.lookup("cdn.test")
        } catch (_: UnknownHostException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(0, dns.size())

        assertEquals(okAddr, dns.lookup("cdn.test"))
        assertEquals(2, lookups.get())
        assertEquals(1, dns.size())
    }

    @Test
    fun withTimeouts_reusesClientInstancesForIdenticalTimeouts() {
        val c1 = NetClient.withTimeouts(10_000L, 15_000L)
        val c2 = NetClient.withTimeouts(10_000L, 15_000L)
        val c3 = NetClient.withTimeouts(12_000L, 45_000L)

        assertSame(c1, c2)
        assertNotSame(c1, c3)
    }

    @Test
    fun executeCancellable_cancelsUnderlyingOkHttpCallAndThrowsCancellationException() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(10, TimeUnit.SECONDS)
                    .setBody("delayed")
            )
            val callStarted = CountDownLatch(1)
            // 取消动作由 OkHttp 调度线程池异步派发，canceled 事件可能晚于 cancelAndJoin 返回，用闩锁等待而非立即读标志
            val callCanceled = CountDownLatch(1)
            val caughtCancel = AtomicBoolean(false)

            val testClient = OkHttpClient.Builder()
                .eventListener(object : EventListener() {
                    override fun callStart(call: Call) {
                        callStarted.countDown()
                    }

                    override fun canceled(call: Call) {
                        callCanceled.countDown()
                    }
                })
                .build()

            val req = Request.Builder().url(server.url("/slow")).build()
            val startMs = System.currentTimeMillis()
            val job = launch(Dispatchers.IO) {
                try {
                    NetClient.executeCancellable(req, testClient).use { }
                } catch (e: CancellationException) {
                    caughtCancel.set(true)
                    throw e
                }
            }

            assertTrue("请求应在 3 秒内发出", callStarted.await(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
            val elapsedMs = System.currentTimeMillis() - startMs

            assertTrue("协程取消时应抛出 CancellationException", caughtCancel.get())
            assertTrue("协程取消时应立即取消底层 OkHttp Call", callCanceled.await(2, TimeUnit.SECONDS))
            assertTrue("取消耗时过长（${elapsedMs}ms），未立即中断", elapsedMs < 3_000L)
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun isPublicAddress_allowsFakeIpRangeAndBlocksPrivateRanges() {
        assertTrue(NetClient.isPublicAddress(InetAddress.getByName("198.18.0.1")))
        assertTrue(NetClient.isPublicAddress(InetAddress.getByName("198.19.255.254")))
        assertTrue(NetClient.isPublicAddress(InetAddress.getByName("fc00::1")))

        assertFalse(NetClient.isPublicAddress(InetAddress.getByName("10.0.0.1")))
        assertFalse(NetClient.isPublicAddress(InetAddress.getByName("100.64.0.1")))
        assertFalse(NetClient.isPublicAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(NetClient.isPublicAddress(InetAddress.getByName("169.254.1.1")))
        assertFalse(NetClient.isPublicAddress(InetAddress.getByName("172.16.0.1")))
        assertFalse(NetClient.isPublicAddress(InetAddress.getByName("192.168.1.1")))
        assertFalse(NetClient.isPublicAddress(InetAddress.getByName("fd00::1")))
        assertFalse(NetClient.isPublicAddress(InetAddress.getByName("::ffff:127.0.0.1")))
    }

    // ---------------------------------------------------------------- SniffActivity.isAllowedXHost & HTTP 升级（4.4.8）

    @Test
    fun sniffActivity_isAllowedXHost_acceptsHttpsXAndTwitter() {
        assertTrue(SniffActivity.isAllowedXHost("https://x.com"))
        assertTrue(SniffActivity.isAllowedXHost("https://x.com/user/status/123456"))
        assertTrue(SniffActivity.isAllowedXHost("https://mobile.x.com/home"))
        assertTrue(SniffActivity.isAllowedXHost("https://twitter.com/i/flow/login"))
        assertTrue(SniffActivity.isAllowedXHost("https://api.twitter.com/graphql/abc"))
        assertTrue(SniffActivity.isAllowedXHost("HTTPS://X.COM/explore"))
    }

    @Test
    fun sniffActivity_isAllowedXHost_rejectsHttpAndSpoofedDomains() {
        // 必须拒绝非 HTTPS
        assertFalse(SniffActivity.isAllowedXHost("http://x.com"))
        assertFalse(SniffActivity.isAllowedXHost("http://x.com/user/status/123456"))
        assertFalse(SniffActivity.isAllowedXHost("http://twitter.com/home"))
        assertFalse(SniffActivity.isAllowedXHost("http://mobile.x.com/home"))

        // 必须拒绝伪造子串域名与无关域名
        assertFalse(SniffActivity.isAllowedXHost("https://evil-x.com/user"))
        assertFalse(SniffActivity.isAllowedXHost("https://notx.com/user"))
        assertFalse(SniffActivity.isAllowedXHost("https://x.com.evil.com/user"))
        assertFalse(SniffActivity.isAllowedXHost("https://faketwitter.com/home"))
        assertFalse(SniffActivity.isAllowedXHost("https://twitter.com.attacker.org/home"))
        assertFalse(SniffActivity.isAllowedXHost("https://example.com/?next=https://x.com"))

        // 必须拒绝非法协议或空值
        assertFalse(SniffActivity.isAllowedXHost("javascript:alert(1)"))
        assertFalse(SniffActivity.isAllowedXHost("file:///etc/hosts"))
        assertFalse(SniffActivity.isAllowedXHost(""))
        assertFalse(SniffActivity.isAllowedXHost("   "))
        assertFalse(SniffActivity.isAllowedXHost(null))
    }

    @Test
    fun mainActivity_upgradeHttpToHttps_upgradesExternalAndSkipsLocalhost() {
        assertEquals(
            "https://example.com/video/1.mp4",
            MainActivity.upgradeHttpToHttps("http://example.com/video/1.mp4")
        )
        assertEquals(
            "https://already.secure.com/a",
            MainActivity.upgradeHttpToHttps("https://already.secure.com/a")
        )
        assertEquals(
            "http://localhost:8080/test.mp4",
            MainActivity.upgradeHttpToHttps("http://localhost:8080/test.mp4")
        )
        assertEquals(
            "http://127.0.0.1:8080/test.mp4",
            MainActivity.upgradeHttpToHttps("http://127.0.0.1:8080/test.mp4")
        )
    }

    // ---------------------------------------------------------------- 重定向策略与同源校验（4.5.0 / 4.5.3 / 4.6.2）

    @Test
    fun netClient_redirectPolicy_allowsHttpToHttps_rejectsHttpsToHttp_andStripsCrossDomainCookie() {
        val textPlain = "text/plain".toMediaType()
        val mockDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(
                InetAddress.getByAddress(hostname, byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
            )
        }

        // 3a. 允许 HTTP -> HTTPS 升级重定向
        val upgradeSeen = mutableListOf<String>()
        val upgradeClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(mockDns)
            .addInterceptor(NetClient.RedirectInterceptor(dns = mockDns))
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val urlStr = req.url.toString()
                upgradeSeen += urlStr
                if (urlStr == "http://upgrade.example.test/video") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://upgrade.example.test/video")
                        .body("".toResponseBody(textPlain))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("upgraded".toResponseBody(textPlain))
                        .build()
                }
            })
            .build()

        upgradeClient.newCall(NetClient.browserRequest("http://upgrade.example.test/video").build())
            .execute()
            .use { resp ->
                assertEquals("HTTP -> HTTPS 应允许跟随并返回 200", 200, resp.code)
                assertEquals("upgraded", resp.body?.string())
            }
        assertEquals(
            listOf("http://upgrade.example.test/video", "https://upgrade.example.test/video"),
            upgradeSeen
        )

        // 3b. 拒绝 HTTPS -> HTTP 降级重定向
        val downgradeSeen = mutableListOf<String>()
        val downgradeClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(mockDns)
            .addInterceptor(NetClient.RedirectInterceptor(dns = mockDns))
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val urlStr = req.url.toString()
                downgradeSeen += urlStr
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "http://secure.example.test/downgrade")
                    .body("".toResponseBody(textPlain))
                    .build()
            })
            .build()

        val downgradeResult = runCatching {
            downgradeClient.newCall(NetClient.browserRequest("https://secure.example.test/start").build())
                .execute()
                .use { it.code }
        }
        assertFalse(
            "HTTPS -> HTTP 降级目标绝不能被请求，实际: $downgradeSeen",
            downgradeSeen.any { it.startsWith("http://") }
        )
        assertTrue(
            "HTTPS -> HTTP 应严格抛出 IOException，实际: $downgradeResult",
            downgradeResult.exceptionOrNull() is IOException
        )

        // 3c. 跨域 302 自动剥离 Cookie
        val receivedCookies = LinkedHashMap<String, String?>()
        val cookieClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(mockDns)
            .addInterceptor(NetClient.RedirectInterceptor(dns = mockDns))
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                receivedCookies[host] = req.header("Cookie")
                if (host == "origin.example.test") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://cdn.thirdparty.test/media.mp4")
                        .body("".toResponseBody(textPlain))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("media".toResponseBody(textPlain))
                        .build()
                }
            })
            .build()

        val req = NetClient.browserRequest(
            url = "https://origin.example.test/start",
            cookie = "auth_token=secret123; ct0=csrf456"
        ).build()
        cookieClient.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals("auth_token=secret123; ct0=csrf456", receivedCookies["origin.example.test"])
        assertTrue("跨域跳转目标应收到请求", receivedCookies.containsKey("cdn.thirdparty.test"))
        assertNull("跨域 302 必须自动剥离 Cookie", receivedCookies["cdn.thirdparty.test"])
    }

    @Test
    fun redirectInterceptor_blocks302FromPublicHostToPrivateIpOrPrivateResolvedHost() {
        val textPlain = "text/plain".toMediaType()
        val publicAddr = listOf(InetAddress.getByAddress("public.example.test", byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        val privateAddr = listOf(InetAddress.getByAddress("internal.example.test", byteArrayOf(10, 0, 0, 42)))

        val mockDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname.lowercase()) {
                "public.example.test" -> publicAddr
                "internal.example.test" -> privateAddr
                else -> throw UnknownHostException(hostname)
            }
        }

        // 1. 公网域名 -> 302 到解析为私网 IP (10.0.0.42) 的域名
        val seenResolved = mutableListOf<String>()
        val resolvedClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(mockDns)
            .addInterceptor(NetClient.RedirectInterceptor(dns = mockDns, blockPrivateRedirect = true))
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                seenResolved += req.url.toString()
                if (req.url.host == "public.example.test") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://internal.example.test/metadata")
                        .body("".toResponseBody(textPlain))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("leaked".toResponseBody(textPlain))
                        .build()
                }
            })
            .build()

        var thrownResolved: IOException? = null
        try {
            resolvedClient.newCall(NetClient.browserRequest("https://public.example.test/start").build())
                .execute()
                .use { }
        } catch (e: IOException) {
            thrownResolved = e
        }
        assertTrue("公网域名 302 跳转至私网解析域名必须抛 IOException，实际: $thrownResolved", thrownResolved != null)
        assertEquals(
            "302 目标私网域名绝不能被发起请求",
            listOf("https://public.example.test/start"),
            seenResolved
        )

        // 2. 公网域名 -> 302 到私网 IP 字面量 (192.168.1.10)
        val seenLiteral = mutableListOf<String>()
        val literalClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(mockDns)
            .addInterceptor(NetClient.RedirectInterceptor(dns = mockDns, blockPrivateRedirect = true))
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                seenLiteral += req.url.toString()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://192.168.1.10/admin")
                    .body("".toResponseBody(textPlain))
                    .build()
            })
            .build()

        var thrownLiteral: IOException? = null
        try {
            literalClient.newCall(NetClient.browserRequest("https://public.example.test/start").build())
                .execute()
                .use { }
        } catch (e: IOException) {
            thrownLiteral = e
        }
        assertTrue("公网域名 302 跳转至私网 IP 字面量必须抛 IOException，实际: $thrownLiteral", thrownLiteral != null)
        assertEquals(
            "302 目标私网 IP 绝不能被发起请求",
            listOf("https://public.example.test/start"),
            seenLiteral
        )
    }

    @Test
    fun cachingDns_blocksDnsRebindingFromPublicToPrivateAddress() {
        val now = AtomicLong(1_000L)
        val lookups = AtomicInteger(0)
        val publicAddr = listOf(InetAddress.getByAddress("rebind.example.test", byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        val privateAddr = listOf(InetAddress.getByAddress("rebind.example.test", byteArrayOf(10, 0, 0, 8)))
        val mixedAddr = listOf(
            InetAddress.getByAddress("rebind.example.test", byteArrayOf(93, 184.toByte(), 216.toByte(), 34)),
            InetAddress.getByAddress("rebind.example.test", byteArrayOf(192.toByte(), 168.toByte(), 1, 1))
        )

        val rebindingDelegate = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (lookups.incrementAndGet()) {
                1 -> publicAddr
                2 -> privateAddr
                else -> mixedAddr
            }
        }
        val cachingDns = NetClient.CachingDns(
            delegate = rebindingDelegate,
            ttlMs = 1_000L,
            clock = { now.get() },
            blockPrivateAddresses = true,
            allowLoopback = { false }
        )

        // 首次解析为公网 IP：放行并缓存
        assertEquals(publicAddr, cachingDns.lookup("rebind.example.test"))
        assertTrue(NetClient.isPublicHost("rebind.example.test", cachingDns))
        assertEquals(1, cachingDns.size())

        // TTL 过期后二次解析发生 DNS Rebinding（切到私网 IP 10.0.0.8）：必须在 DNS 层直接拦截并清空缓存
        now.addAndGet(1_001L)
        var rebindThrown: UnknownHostException? = null
        try {
            cachingDns.lookup("rebind.example.test")
        } catch (e: UnknownHostException) {
            rebindThrown = e
        }
        assertTrue("DNS Rebinding 切到私网 IP 必须抛出 UnknownHostException，实际: $rebindThrown", rebindThrown != null)
        assertEquals("拦截后不得缓存污染记录", 0, cachingDns.size())

        // 混合返回（同时含公网与私网 IP）也必须拦截
        var mixedThrown: UnknownHostException? = null
        try {
            cachingDns.lookup("rebind.example.test")
        } catch (e: UnknownHostException) {
            mixedThrown = e
        }
        assertTrue("DNS 返回公网+私网混合地址必须抛出 UnknownHostException，实际: $mixedThrown", mixedThrown != null)
        assertFalse("isPublicHost 对 DNS Rebinding 结果必须返回 false", NetClient.isPublicHost("rebind.example.test", cachingDns))
        assertEquals(0, cachingDns.size())
    }

    @Test
    fun netClient_isSameHostAndPort_checksSchemeStrictly() {
        assertFalse(NetClient.isSameHostAndPort("http://example.com:443", "https://example.com"))
        assertFalse(NetClient.isSameHostAndPort("https://example.com:80", "http://example.com"))
        assertTrue(NetClient.isSameHostAndPort("https://example.com/a", "https://example.com:443/b"))
        assertTrue(NetClient.isSameHostAndPort("http://example.com/a", "http://example.com:80/b"))
    }

    @Test
    fun isPrivateOrLocalHost_blocksIpv6SsrfEdgeCasesAndAllowsFakeIp() {
        // IPv6 回环压缩、IPv4-compatible、弃用 site-local 与 multicast 必须拦截
        assertTrue("0::1 应被拦截", NetClient.isPrivateOrLocalHost("0::1"))
        assertTrue("::127.0.0.1 应被拦截", NetClient.isPrivateOrLocalHost("::127.0.0.1"))
        assertTrue("fec0::1 应被拦截", NetClient.isPrivateOrLocalHost("fec0::1"))
        assertTrue("ff02::1 应被拦截", NetClient.isPrivateOrLocalHost("ff02::1"))

        // 兼容代理 Fake-IP 网段继续放行
        assertFalse("198.18.0.1 Fake-IP 应放行", NetClient.isPrivateOrLocalHost("198.18.0.1"))
        assertFalse("fc00::1 Fake-IP 应放行", NetClient.isPrivateOrLocalHost("fc00::1"))
    }

    @Test
    fun redirectInterceptor_crossOriginRedirectStripsAllSensitiveHeaders() {
        val originServer = MockWebServer()
        val targetServer = MockWebServer()
        originServer.start()
        targetServer.start()
        try {
            val targetUrl = targetServer.url("/media.mp4").toString()
            originServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", targetUrl)
            )
            targetServer.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("ok")
            )

            val originUrl = originServer.url("/start").toString()
            val req = NetClient.browserRequest(
                url = originUrl,
                referer = originUrl,
                cookie = "sid=secret-session"
            )
                .header("Authorization", "Bearer top-secret")
                .header("Proxy-Authorization", "Basic cHJveHk6c2VjcmV0")
                .build()

            NetClient.client.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("ok", resp.body?.string())
            }

            val firstReq = originServer.takeRequest(3, TimeUnit.SECONDS)
            val secondReq = targetServer.takeRequest(3, TimeUnit.SECONDS)
            assertTrue("源站应收到首次请求", firstReq != null)
            assertTrue("跨端口目标站应收到重定向请求", secondReq != null)

            // 确认源站确实带上了全部敏感头
            assertEquals("sid=secret-session", firstReq!!.getHeader("Cookie"))
            assertEquals("Bearer top-secret", firstReq.getHeader("Authorization"))
            assertEquals("Basic cHJveHk6c2VjcmV0", firstReq.getHeader("Proxy-Authorization"))
            assertTrue(!firstReq.getHeader("Origin").isNullOrBlank())
            assertEquals(originUrl, firstReq.getHeader("Referer"))

            // 跨端口重定向（!sameHostAndPort）后必须同步剥离全部 5 个敏感头
            assertNull("跨域重定向应剥离 Cookie", secondReq!!.getHeader("Cookie"))
            assertNull("跨域重定向应剥离 Authorization", secondReq.getHeader("Authorization"))
            assertNull("跨域重定向应剥离 Proxy-Authorization", secondReq.getHeader("Proxy-Authorization"))
            assertNull("跨域重定向应剥离 Origin", secondReq.getHeader("Origin"))
            assertNull("跨域重定向应剥离 Referer", secondReq.getHeader("Referer"))
        } finally {
            runCatching { originServer.shutdown() }
            runCatching { targetServer.shutdown() }
        }
    }

    @Test
    fun cachingDns_blocksLoopbackAtDnsLayerWhenAllowLoopbackDisabled() {
        val prev = NetClient.allowLoopbackForTest
        NetClient.allowLoopbackForTest = false
        NetClient.clearDnsCache()
        try {
            for (url in listOf("http://127.0.0.1:80/blocked", "http://localhost:80/blocked")) {
                var thrown: IOException? = null
                try {
                    NetClient.client.newCall(Request.Builder().url(url).build()).execute().use { }
                } catch (e: IOException) {
                    thrown = e
                }
                assertTrue(
                    "关闭回环测试开关后，$url 应由 DNS 层直接抛出 UnknownHostException，实际: $thrown",
                    thrown is UnknownHostException
                )
            }
        } finally {
            NetClient.allowLoopbackForTest = prev
            NetClient.clearDnsCache()
        }
    }

    @Test
    fun isPublicHttpUrl_allowsOnlyIpv6FakeIpFc00Slash18AndBlocksOtherUla() {
        assertTrue("fc00::1 属于 fc00::/18 Fake-IP 应放行", NetClient.isPublicHttpUrl("https://[fc00::1]/v.mp4"))
        assertTrue("fc00:3fff::1 属于 fc00::/18 上界应放行", NetClient.isPublicHttpUrl("https://[fc00:3fff::1]/v.mp4"))
        assertFalse("fc00:4000::1 超出 fc00::/18 应拦截", NetClient.isPublicHttpUrl("https://[fc00:4000::1]/v.mp4"))
        assertFalse("fc01::1 属于普通 ULA 应拦截", NetClient.isPublicHttpUrl("https://[fc01::1]/v.mp4"))
        assertFalse("fd00::1 属于普通 ULA 应拦截", NetClient.isPublicHttpUrl("https://[fd00::1]/v.mp4"))
    }

    // ---------------------------------------------------------------- HTTP/1.1 独立连接池与超时客户端（4.6.5）

    @Test
    fun http1Client_enforcesHttp11_distinctPool_andRetainsRedirectInterceptor() {
        val h1 = NetClient.http1Client
        assertEquals(listOf(Protocol.HTTP_1_1), h1.protocols)
        assertNotSame(
            "http1Client 应使用独立连接池而非共享 client 连接池",
            NetClient.client.connectionPool,
            h1.connectionPool
        )
        assertFalse("http1Client 应禁用 OkHttp 自动重定向", h1.followRedirects)
        assertFalse("http1Client 应禁用 OkHttp 自动 SSL 重定向", h1.followSslRedirects)
        assertSame("http1Client 应复用全局 DNS 缓存", NetClient.client.dns, h1.dns)
        assertTrue(
            "http1Client 应保留 RedirectInterceptor",
            h1.interceptors.any { it is NetClient.RedirectInterceptor }
        )

        // 验证 http1Client 跨域 302 自动剥离全部 5 个敏感请求头
        val originServer = MockWebServer()
        val targetServer = MockWebServer()
        originServer.start()
        targetServer.start()
        try {
            val targetUrl = targetServer.url("/seg0.ts").toString()
            originServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", targetUrl)
            )
            targetServer.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("h1-ok")
            )

            val originUrl = originServer.url("/start").toString()
            val req = NetClient.browserRequest(
                url = originUrl,
                referer = originUrl,
                cookie = "sid=h1-secret"
            )
                .header("Authorization", "Bearer h1-token")
                .header("Proxy-Authorization", "Basic aDE6c2VjcmV0")
                .build()

            h1.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("h1-ok", resp.body?.string())
            }

            val firstReq = originServer.takeRequest(3, TimeUnit.SECONDS)
            val secondReq = targetServer.takeRequest(3, TimeUnit.SECONDS)
            assertTrue("源站应收到首次请求", firstReq != null)
            assertTrue("目标站应收到重定向请求", secondReq != null)
            assertEquals("sid=h1-secret", firstReq!!.getHeader("Cookie"))
            assertNull("http1Client 跨域重定向应剥离 Cookie", secondReq!!.getHeader("Cookie"))
            assertNull("http1Client 跨域重定向应剥离 Authorization", secondReq.getHeader("Authorization"))
            assertNull("http1Client 跨域重定向应剥离 Proxy-Authorization", secondReq.getHeader("Proxy-Authorization"))
            assertNull("http1Client 跨域重定向应剥离 Origin", secondReq.getHeader("Origin"))
            assertNull("http1Client 跨域重定向应剥离 Referer", secondReq.getHeader("Referer"))
        } finally {
            runCatching { originServer.shutdown() }
            runCatching { targetServer.shutdown() }
        }

        // 验证 http1Client 保留的 RedirectInterceptor 拒绝 HTTPS -> HTTP 降级重定向
        val textPlain = "text/plain".toMediaType()
        val downgradeSeen = mutableListOf<String>()
        val downgradeProbeClient = h1.newBuilder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                downgradeSeen += req.url.toString()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "http://secure.example.test/downgrade")
                    .body("".toResponseBody(textPlain))
                    .build()
            })
            .build()

        val downgradeResult = runCatching {
            downgradeProbeClient.newCall(NetClient.browserRequest("https://secure.example.test/start").build())
                .execute()
                .use { it.code }
        }
        assertFalse(
            "http1Client 绝不能请求 HTTPS -> HTTP 降级目标，实际: $downgradeSeen",
            downgradeSeen.any { it.startsWith("http://") }
        )
        assertTrue(
            "http1Client 遇 HTTPS -> HTTP 降级应抛 IOException，实际: $downgradeResult",
            downgradeResult.exceptionOrNull() is IOException
        )
    }

    @Test
    fun withHttp1Timeouts_cachesEqualTimeoutsAndEnforcesHttp11() {
        val c1 = NetClient.withHttp1Timeouts(12_000L, 45_000L)
        val c2 = NetClient.withHttp1Timeouts(12_000L, 45_000L)
        val c3 = NetClient.withHttp1Timeouts(10_000L, 30_000L)

        assertSame("相同超时参数应返回同一缓存实例", c1, c2)
        assertNotSame("不同超时参数应返回不同实例", c1, c3)
        assertEquals(listOf(Protocol.HTTP_1_1), c1.protocols)
        assertEquals(listOf(Protocol.HTTP_1_1), c3.protocols)
        assertEquals(12_000, c1.connectTimeoutMillis)
        assertEquals(45_000, c1.readTimeoutMillis)
        assertFalse(c1.followRedirects)
        assertFalse(c1.followSslRedirects)
        assertSame(NetClient.http1Client.connectionPool, c1.connectionPool)
    }

    @Test
    fun withHttp1Pool_bindsIsolatedPoolWhilePreservingRedirectPolicyAndDns() {
        val pool = NetClient.newHttp1Pool()
        val otherPool = NetClient.newHttp1Pool(maxIdle = 16, keepAliveSec = 30L)
        val isolated = NetClient.withHttp1Pool(pool, 12_000L, 45_000L)

        assertEquals(listOf(Protocol.HTTP_1_1), isolated.protocols)
        assertSame("应绑定至指定隔离连接池", pool, isolated.connectionPool)
        assertNotSame("隔离连接池不应与默认 client 共享", NetClient.client.connectionPool, isolated.connectionPool)
        assertNotSame("隔离连接池不应与默认 http1Client 共享", NetClient.http1Client.connectionPool, isolated.connectionPool)
        assertNotSame("两次 newHttp1Pool 应返回独立连接池", pool, otherPool)
        assertFalse("隔离池客户端应保留 followRedirects == false", isolated.followRedirects)
        assertFalse("隔离池客户端应保留 followSslRedirects == false", isolated.followSslRedirects)
        assertSame("隔离池客户端应复用全局 DNS 缓存", NetClient.client.dns, isolated.dns)
        assertTrue(
            "隔离池客户端应保留 RedirectInterceptor",
            isolated.interceptors.any { it is NetClient.RedirectInterceptor }
        )
        assertEquals(12_000, isolated.connectTimeoutMillis)
        assertEquals(45_000, isolated.readTimeoutMillis)

        NetClient.evictPoolAsync(pool)
        NetClient.evictPoolAsync(otherPool)
    }
}
