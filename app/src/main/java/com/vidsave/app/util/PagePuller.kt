package com.vidsave.app.util

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

/**
 * 页面内取分片：外部下载器（yt-dlp / HttpURLConnection）拿不到分片时，
 * 让页面自己用它的身份把每个分片 fetch 回来，再通过 JS 桥交给本机落盘。
 *
 * 为什么这条路可能通：video.example.com 的 CDN 对外部请求回 401，但响应头写着
 * `access-control-allow-origin: https://video.example.com` —— 它认的是「来自页面的请求」。
 * 页面里 fetch 会带上浏览器自己附加的 Cookie / Origin / Sec-Fetch-*，一个都不漏。
 *
 * 分片是按播放列表顺序主动取的，不依赖播放器缓冲到哪、放到哪。
 */
object PagePuller {

    private const val TAG = "VidSave"
    private const val BRIDGE = "VS"
    private const val MAX_BYTES = 20L * 1024 * 1024 * 1024
    private const val IDLE_TIMEOUT_MS = 90_000L
    private const val PAGE_TIMEOUT_MS = 30_000L
    private const val PROGRESS_EVERY_MS = 500L

    /**
     * 页面 JS 通过它把分片交给本机。方法跑在 WebView 的 JS 线程上，不是主线程，
     * 所以直接写文件没问题。
     */
    class Bridge(
        private val out: File,
        private val onLog: (String) -> Unit,
        private val onProgress: (Float, String) -> Unit
    ) {
        @Volatile
        var finished = false
            private set

        @Volatile
        var error: String? = null
            private set

        @Volatile
        var count = 0
            private set

        @Volatile
        var written = 0L
            private set

        @Volatile
        var lastAt = SystemClock.elapsedRealtime()
            private set

        private var started = false
        private var fos: FileOutputStream? = null
        private var key: ByteArray? = null
        private var keyIv: ByteArray? = null
        private var keyMethod = "NONE"
        private var lastProgressAt = 0L

        @JavascriptInterface
        fun start(infoJson: String) {
            if (started) return
            try {
                val o = JSONObject(infoJson)
                count = o.optInt("count", 0)
                val k = o.optJSONObject("key")
                if (k != null) {
                    keyMethod = k.optString("method", "NONE").uppercase()
                    key = Base64.decode(k.optString("b64", ""), Base64.DEFAULT)
                    val iv = k.optString("iv", "")
                    keyIv = if (iv.isBlank()) null else hexToIv(iv)
                }
                val initB64 = o.optString("init", "")

                out.parentFile?.mkdirs()
                if (out.exists()) out.delete()
                fos = FileOutputStream(out, true)
                started = true
                lastAt = SystemClock.elapsedRealtime()

                if (initB64.isNotBlank()) write(Base64.decode(initB64, Base64.DEFAULT))
                onLog(
                    "播放列表共 $count 个分片" +
                        if (keyMethod == "NONE") "，未加密" else "，加密方式 $keyMethod"
                )
            } catch (t: Throwable) {
                fail("初始化失败：${t.javaClass.simpleName}: ${t.message ?: ""}")
            }
        }

        @JavascriptInterface
        fun seg(index: Int, b64: String, seq: Int) {
            try {
                val raw = Base64.decode(b64, Base64.DEFAULT)
                val plain = if (key == null || keyMethod == "NONE") raw else decrypt(raw, seq)
                write(plain)
                lastAt = SystemClock.elapsedRealtime()

                val now = System.currentTimeMillis()
                if (now - lastProgressAt > PROGRESS_EVERY_MS) {
                    lastProgressAt = now
                    val pct = if (count > 0) (index + 1) * 100f / count else -1f
                    onProgress(pct, "分片 ${index + 1}/$count")
                }
            } catch (t: Throwable) {
                fail("分片 $index 处理失败：${t.javaClass.simpleName}: ${t.message ?: ""}")
            }
        }

        @JavascriptInterface
        fun done(n: Int) {
            closeQuietly()
            finished = true
        }

        @JavascriptInterface
        fun fail(msg: String) {
            error = msg
            closeQuietly()
            finished = true
        }

        private fun write(b: ByteArray) {
            val f = fos ?: throw IllegalStateException("文件还没打开")
            f.write(b)
            written += b.size
            if (written > MAX_BYTES) throw IllegalStateException("超过体积上限")
        }

        private fun decrypt(raw: ByteArray, seq: Int): ByteArray {
            if (!keyMethod.startsWith("AES-128")) {
                throw IllegalStateException("不支持的加密方式 $keyMethod")
            }
            val k = key ?: throw IllegalStateException("没有密钥")
            if (k.size != 16) throw IllegalStateException("密钥长度 ${k.size} 不是 16 字节")
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(keyIv ?: seqToIv(seq)))
            return c.doFinal(raw)
        }

        private fun closeQuietly() {
            runCatching { fos?.flush() }
            runCatching { fos?.close() }
            fos = null
        }

        private fun hexToIv(s: String): ByteArray {
            val h = s.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
            return ByteArray(16) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }

        /** 没写 IV 时，HLS 用分片的媒体序号当 IV（16 字节大端） */
        private fun seqToIv(seq: Int): ByteArray {
            val iv = ByteArray(16)
            iv[12] = (seq ushr 24).toByte()
            iv[13] = (seq ushr 16).toByte()
            iv[14] = (seq ushr 8).toByte()
            iv[15] = seq.toByte()
            return iv
        }
    }

    /**
     * 在 [pageUrl] 这个页面里把 [playlistUrls] 指向的 HLS 播放列表整个取下来，
     * 按顺序写进 [out]（.ts）。
     *
     * @return 写成功的文件；失败返回 null，原因已经通过 [onLog] 说清楚了
     */
    suspend fun pull(
        context: android.content.Context,
        pageUrl: String,
        playlistUrls: List<String>,
        out: File,
        timeoutMs: Long = 25 * 60_000L,
        onLog: (String) -> Unit,
        onProgress: (Float, String) -> Unit
    ): File? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            val bridge = Bridge(out, onLog, onProgress)
            val startedAt = SystemClock.elapsedRealtime()
            val script = pullJs(playlistUrls)

            var finished = false
            var webView: WebView? = null
            var pageLoaded = false
            var loadedAt = 0L
            var injectedAt = 0L
            var pageError: String? = null

            fun finish(result: File?) {
                if (finished) return
                finished = true
                handler.removeCallbacksAndMessages(null)
                webView?.let { WindowSniffer.unmount(it) }
                runCatching {
                    webView?.stopLoading()
                    webView?.loadUrl("about:blank")
                    webView?.destroy()
                }
                webView = null
                if (cont.isActive) cont.resume(result)
            }

            val tick = object : Runnable {
                override fun run() {
                    if (finished) return
                    val now = SystemClock.elapsedRealtime()
                    when {
                        bridge.finished -> {
                            val err = bridge.error
                            when {
                                err != null -> {
                                    onLog("页面内取分片失败：$err")
                                    finish(null)
                                }
                                out.length() <= 0L -> {
                                    onLog("页面内取分片没写出任何数据")
                                    finish(null)
                                }
                                else -> {
                                    onLog("页面内取分片完成（${out.length() / 1024} KB）")
                                    finish(out)
                                }
                            }
                        }

                        now - startedAt > timeoutMs -> {
                            onLog("页面内取分片超时（${timeoutMs / 60_000} 分钟）")
                            finish(null)
                        }

                        bridge.written > 0L && now - bridge.lastAt > IDLE_TIMEOUT_MS -> {
                            onLog("页面内取分片卡住了（${IDLE_TIMEOUT_MS / 1000}s 没有新分片）")
                            finish(null)
                        }

                        !pageLoaded && now - startedAt > PAGE_TIMEOUT_MS -> {
                            val why = pageError?.let { "：$it" } ?: ""
                            onLog("页面 ${PAGE_TIMEOUT_MS / 1000}s 内没加载完$why")
                            finish(null)
                        }

                        else -> {
                            // 页面加载完再等 2.5s：Cloudflare 的验证脚本可能还在跑
                            if (pageLoaded && injectedAt == 0L && now - loadedAt > 2_500) {
                                injectedAt = now
                                runCatching { webView?.evaluateJavascript(script, null) }
                            } else if (pageLoaded && bridge.count == 0 && now - injectedAt > 8_000) {
                                // 上一轮还没开始就哑了，再催一次（JS 里有防重入）
                                injectedAt = now
                                runCatching { webView?.evaluateJavascript(script, null) }
                            }
                            handler.postDelayed(this, 500)
                        }
                    }
                }
            }

            val host = WindowSniffer.host()
            val created = runCatching { WebViewExtractor.buildWebView(host ?: context) }
            val wv = created.getOrNull()
            if (wv == null) {
                val e = created.exceptionOrNull()
                Log.w(TAG, "puller webview unavailable", e)
                onLog("WebView 起不来：${e?.javaClass?.simpleName}: ${e?.message ?: ""}")
                if (cont.isActive) cont.resume(null)
                return@suspendCancellableCoroutine
            }

            webView = wv
            if (host != null) WindowSniffer.mount(host, wv)
            wv.addJavascriptInterface(bridge, BRIDGE)
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!pageLoaded) {
                        pageLoaded = true
                        loadedAt = SystemClock.elapsedRealtime()
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        pageError = "${error?.errorCode} ${error?.description ?: ""}"
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame == true) {
                        pageError = "HTTP ${errorResponse?.statusCode}"
                    }
                }
            }

            cont.invokeOnCancellation { handler.post { finish(null) } }

            runCatching { wv.loadUrl(pageUrl) }
                .onFailure { onLog("页面打不开：${it.javaClass.simpleName}: ${it.message ?: ""}") }

            handler.postDelayed(tick, 1_000)
        }
    }

    private fun jsQuote(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /**
     * 全部逻辑放在页面里：取播放列表 → 解析 → 取密钥/初始化段 → 逐个分片 fetch → 交给本机。
     * 写成 Promise 链而不是 async/await，老一点的 WebView 也能跑。
     */
    private fun pullJs(urls: List<String>): String {
        val arr = urls.joinToString(",") { jsQuote(it) }
        return """
(function(){
  if (window.__vsPull) return 'busy';
  window.__vsPull = 1;
  var VS = window.VS;
  var LIST = [$arr];
  var began = false;

  function b64(u8){
    var s = '', CH = 0x8000;
    for (var i = 0; i < u8.length; i += CH) {
      s += String.fromCharCode.apply(null, u8.subarray(i, Math.min(i + CH, u8.length)));
    }
    return btoa(s);
  }
  function abs(u, base){ try { return new URL(u, base).href; } catch(e) { return u; } }
  function wait(ms){ return new Promise(function(res){ setTimeout(res, ms); }); }
  function getText(u){
    return fetch(u, {credentials:'include'}).then(function(r){
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.text();
    });
  }
  function getBytes(u){
    return fetch(u, {credentials:'include'}).then(function(r){
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.arrayBuffer();
    });
  }
  // 刚加载完时 Cloudflare 验证可能还没过，401 是暂时的
  function tryText(u, tries){
    return getText(u).catch(function(e){
      if (tries <= 1) throw e;
      return wait(2000).then(function(){ return tryText(u, tries - 1); });
    });
  }

  function parse(body, base){
    var lines = body.split('\n');
    var segs = [], variants = [], key = null, init = null, seq = 0;
    for (var i = 0; i < lines.length; i++) {
      var l = lines[i].trim();
      if (!l) continue;
      if (l.indexOf('#EXT-X-MEDIA-SEQUENCE:') === 0) {
        seq = parseInt(l.substring(22), 10) || 0;
      } else if (l.indexOf('#EXT-X-STREAM-INF:') === 0) {
        var m = /BANDWIDTH=(\d+)/.exec(l);
        var next = (lines[i + 1] || '').trim();
        if (next && next.charAt(0) !== '#') {
          variants.push({uri: abs(next, base), bw: m ? parseInt(m[1], 10) : 0});
        }
      } else if (l.indexOf('#EXT-X-KEY:') === 0) {
        if (key) throw new Error('播放列表里有多个密钥，暂不支持');
        var mm = /METHOD=([^,]+)/.exec(l);
        var mu = /URI="([^"]+)"/.exec(l);
        var mv = /IV=0x([0-9a-fA-F]+)/.exec(l);
        key = {method: mm ? mm[1] : 'NONE', uri: mu ? mu[1] : null, iv: mv ? mv[1] : null};
      } else if (l.indexOf('#EXT-X-MAP:') === 0) {
        var mi = /URI="([^"]+)"/.exec(l);
        if (mi) init = mi[1];
      } else if (l.charAt(0) !== '#') {
        segs.push({uri: abs(l, base), seq: seq + segs.length});
      }
    }
    return {segs: segs, variants: variants, key: key, init: init, base: base};
  }

  function proceed(p){
    var info = {count: p.segs.length, key: null, init: null};
    var chain = Promise.resolve();
    if (p.key && p.key.uri) {
      chain = chain.then(function(){
        return getBytes(abs(p.key.uri, p.base)).then(function(ab){
          info.key = {method: p.key.method, iv: p.key.iv, b64: b64(new Uint8Array(ab))};
        });
      });
    }
    if (p.init) {
      chain = chain.then(function(){
        return getBytes(abs(p.init, p.base)).then(function(ab){
          info.init = b64(new Uint8Array(ab));
        });
      });
    }
    chain = chain.then(function(){ began = true; VS.start(JSON.stringify(info)); });

    var i = 0;
    function next(){
      if (i >= p.segs.length) { VS.done(p.segs.length); return null; }
      var s = p.segs[i];
      return getBytes(s.uri).then(function(ab){
        VS.seg(i, b64(new Uint8Array(ab)), s.seq);
        i++;
        return next();
      });
    }
    return chain.then(next);
  }

  function runOne(u){
    return tryText(u, 3).then(function(body){
      if (body.indexOf('#EXTM3U') !== 0) throw new Error('拿到的不是播放列表');
      var p = parse(body, u);
      if (p.variants.length) {
        p.variants.sort(function(a, b){ return b.bw - a.bw; });
        var v = p.variants[0].uri;
        return tryText(v, 2).then(function(b2){
          if (b2.indexOf('#EXTM3U') !== 0) throw new Error('子播放列表不是 m3u8');
          return proceed(parse(b2, v));
        });
      }
      if (!p.segs.length) throw new Error('播放列表里没有分片');
      return proceed(p);
    });
  }

  function runAll(idx){
    if (idx >= LIST.length) throw new Error('候选地址都拿不到播放列表');
    return runOne(LIST[idx]).catch(function(e){
      if (began || idx + 1 >= LIST.length) throw e;
      return runAll(idx + 1);
    });
  }

  try {
    runAll(0).catch(function(e){
      window.__vsPull = 0;
      VS.fail(String(e && e.message ? e.message : e));
    });
  } catch (e) {
    window.__vsPull = 0;
    VS.fail(String(e && e.message ? e.message : e));
  }
  return 'started';
})()
"""
    }
}
