package com.vidsave.app.util

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * 全局共享的 OkHttp 4.12 网络基座（HTTP/2 多路复用 + 连接池复用 + 自动 GZIP）。
 *
 * 相比旧版裸 HttpURLConnection：
 * - 单次 TLS 握手可被 4~6 路并发 Range 分片、X/TG 接口和翻页请求复用；
 * - Dispatcher 放开 maxRequestsPerHost = 16，避免 2 路并发任务 × 6 路分片互相排队；
 * - 透明支持 HTTP/2 与 GZIP 解压，降低 HTML/JSON 解析延时。
 */
object NetClient {

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    val client: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(24, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun withTimeouts(connectMs: Long, readMs: Long): OkHttpClient =
        client.newBuilder()
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .build()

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
        return try {
            val req = browserRequest(url, referer = referer, cookie = cookie, accept = accept).apply {
                for ((k, v) in extraHeaders) header(k, v)
            }.build()
            withTimeouts(connectMs, readMs).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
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
                baos.toString(Charsets.UTF_8.name())
            }
        } catch (_: Throwable) {
            null
        }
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
