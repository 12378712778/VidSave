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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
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
            val callCanceled = AtomicBoolean(false)
            val caughtCancel = AtomicBoolean(false)

            val testClient = OkHttpClient.Builder()
                .eventListener(object : EventListener() {
                    override fun callStart(call: Call) {
                        callStarted.countDown()
                    }

                    override fun canceled(call: Call) {
                        callCanceled.set(true)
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
            assertTrue("协程取消时应立即取消底层 OkHttp Call", callCanceled.get())
            assertTrue("取消耗时过长（${elapsedMs}ms），未立即中断", elapsedMs < 3_000L)
        } finally {
            runCatching { server.shutdown() }
        }
    }
}
