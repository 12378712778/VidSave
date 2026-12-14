package com.vidsave.app.util

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * yt-dlp 执行封装：请求构建、进程生命周期、HLS 断流回落、无 ffmpeg 时音画分流 + [Mp4Mux] 合流。
 *
 * 所有异常都收成 [Run] 返回值 —— youtubedl-android 在退出码 > 0 时会直接抛
 * `YoutubeDLException`，若任其抛出，外层所有兜底（换单文件、扒页面、WebView 嗅探）都会变成死代码。
 */
class YtDlpRunner(private val context: Context) {

    data class Run(val exitCode: Int, val error: String)

    data class Outcome(val file: File?, val lastError: String)

    private val procLock = Any()
    /** 正在跑的 yt-dlp 进程 id；Service 取消/暂停时按 id 精准 kill */
    private val activeProcs: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** 已发出取消信号的进程 tombstone，消除 run() 与 kill() 之间的 TOCTOU 竞态 */
    private val cancelledProcs = HashSet<String>()

    fun kill(procId: String) {
        synchronized(procLock) {
            cancelledProcs.add(procId)
            // 不在进程真正终止前将 procId 移出 activeProcs，保留至 run() finally 清理，防止建连挂起漏杀产生孤儿进程
        }
        runCatching { YoutubeDL.getInstance().destroyProcessById(procId) }
    }

    /** 恢复任务或任务协程完全退场后清理残留 tombstone，防止 pause→resume 误杀及集合泄漏 */
    fun clearCancelled(procId: String) {
        synchronized(procLock) {
            cancelledProcs.remove(procId)
        }
    }

    internal fun isCancelled(procId: String): Boolean =
        synchronized(procLock) { cancelledProcs.contains(procId) }

    /** 一键杀掉所有活跃 yt-dlp 进程（例如 DownloadService.onDestroy() 时调用） */
    fun killAll() {
        val snapshot = synchronized(procLock) {
            cancelledProcs.addAll(activeProcs)
            (activeProcs + cancelledProcs).toList()
        }
        snapshot.forEach { pid -> runCatching { YoutubeDL.getInstance().destroyProcessById(pid) } }
    }

    private fun qualityHeightFilter(): String = when (runCatching { Prefs.qualityPref(context) }.getOrDefault(Prefs.QUALITY_BEST)) {
        Prefs.QUALITY_720 -> "[height<=720]"
        Prefs.QUALITY_480 -> "[height<=480]"
        else -> ""
    }

    /**
     * 通过 `CookieStore.withTempCookieFile(context)` 在加密存储上生成临时明文 Cookie 文件，
     * 供 yt-dlp `--cookies` 参数读取并在块结束后立即删除，避免明文常驻磁盘。
     */
    private fun <T> withCookieFile(useCookies: Boolean, block: (File?) -> T): T {
        if (!useCookies) return block(null)
        return CookieStore.withTempCookieFile(context, block)
    }

    private fun attachCookieOption(req: YoutubeDLRequest, useCookies: Boolean, cookieFile: File?) {
        if (!useCookies) return
        if (cookieFile != null && cookieFile.isFile && cookieFile.length() > 0L) {
            req.addOption("--cookies", cookieFile.absolutePath)
        }
    }

    private fun isLoopbackHost(host: String): Boolean {
        val h = host.trim().lowercase(Locale.ROOT)
            .removePrefix("[").removeSuffix("]")
            .trimEnd('.')
        return h == "localhost" || h == "127.0.0.1" || h == "::1"
    }

    /**
     * 校验 URL 是否为合法的公网 HTTP/HTTPS 地址：
     * - 基于 [NetClient.isPublicHttpUrl] 拦截非 http(s) 协议、控制字符与本机/私网字面量（保留 Fake-IP 兼容）；
     * - 仅在本地单测显式开启 [NetClient.allowLoopbackForTest] 时放行回环主机。
     */
    internal fun isPublicHttpUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim()
        if (trimmed.contains('\r') || trimmed.contains('\n') || trimmed.contains('\u0000')) return false
        if (NetClient.isPublicHttpUrl(trimmed)) return true
        if (!NetClient.allowLoopbackForTest) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host ?: return false
        return isLoopbackHost(host)
    }

    /**
     * 启动 yt-dlp 子进程前的 DNS 级公网主机校验（拦截解析到内网/回环地址的域名，兼容 Fake-IP 与单测回环开关）。
     */
    internal fun isPublicTargetHost(url: String): Boolean {
        if (!isPublicHttpUrl(url)) return false
        val trimmed = url.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return false
        if (NetClient.allowLoopbackForTest && isLoopbackHost(host)) return true
        return NetClient.isPublicHost(host)
    }

    internal fun sanitizeHeaderValue(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw
            .replace("\r", "")
            .replace("\n", "")
            .replace("\u0000", "")
            .trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun sanitizeCookieField(raw: String): String =
        raw.replace("\t", "")
            .replace("\r", "")
            .replace("\n", "")
            .replace("\u0000", "")
            .trim()

    private fun extractCookieHostAndSecure(targetUrl: String): Pair<String, Boolean>? {
        val trimmed = targetUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull()
        val rawHost = uri?.host?.takeIf { it.isNotBlank() }
            ?: LinkParser.hostOf(trimmed).takeIf { it.isNotBlank() }
            ?: INLINE_HOST_RE.find(trimmed)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: return null
        val host = sanitizeCookieField(rawHost).lowercase(Locale.ROOT)
        if (host.isEmpty()) return null
        val isHttps = uri?.scheme?.equals("https", ignoreCase = true)
            ?: trimmed.startsWith("https://", ignoreCase = true)
        return host to isHttps
    }

    /**
     * 将单次 HLS 请求携带的 HTTP `Cookie` 头写入仅限目标主机的 Netscape 临时 Cookie 文件，
     * 通过 `--cookies` 传给 yt-dlp（避免 `--add-header Cookie:` 全局广播到跨域分片/重定向目标），
     * 并在 `finally` 中安全删除临时文件。
     */
    private inline fun <T> withInlineCookieFile(
        targetUrl: String,
        rawCookie: String?,
        block: (File?) -> T
    ): T {
        val cleanCookie = sanitizeHeaderValue(rawCookie) ?: return block(null)
        val (host, isHttps) = extractCookieHostAndSecure(targetUrl) ?: return block(null)
        val secureFlag = if (isHttps) "TRUE" else "FALSE"

        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        var count = 0
        for (part in cleanCookie.split(';')) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val name = sanitizeCookieField(part.substring(0, idx))
            val value = sanitizeCookieField(part.substring(idx + 1))
            if (name.isEmpty() || value.isEmpty()) continue
            sb.append(host)
                .append("\tFALSE\t/\t")
                .append(secureFlag)
                .append("\t0\t")
                .append(name)
                .append('\t')
                .append(value)
                .append('\n')
            count++
        }
        if (count == 0) return block(null)

        val tmpDir = File(context.cacheDir, "cookie_tmp").apply { mkdirs() }
        val tmp = File(tmpDir, "ytdlp_hls_${System.nanoTime()}_${Thread.currentThread().id}.txt")
        return try {
            tmp.createNewFile()
            runCatching {
                tmp.setReadable(false, false)
                tmp.setReadable(true, true)
                tmp.setWritable(false, false)
                tmp.setWritable(true, true)
                tmp.setExecutable(false, false)
            }
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            block(tmp)
        } finally {
            runCatching { tmp.delete() }
        }
    }

    // ---------------------------------------------------------------- 请求构建

    private fun escapeOuttmpl(raw: String): String = raw.replace("%", "%%")

    private fun buildOutputTemplate(outDir: File, fileBase: String, escapeBase: Boolean): String {
        val dirPath = escapeOuttmpl(outDir.absolutePath).trimEnd(File.separatorChar)
        val safeBase = if (escapeBase) escapeOuttmpl(fileBase) else fileBase
        return "$dirPath${File.separator}$safeBase.%(ext)s"
    }

    fun buildRequest(
        url: String,
        outDir: File,
        stem: String,
        referer: String?,
        useCookies: Boolean,
        preferBest: Boolean,
        cookieFile: File? = null
    ): YoutubeDLRequest {
        require(isPublicHttpUrl(url)) { "Only public http/https URLs are allowed" }
        return YoutubeDLRequest(url.trim()).apply {
        addOption("-o", buildOutputTemplate(outDir, stem, escapeBase = false))

        val hFilter = qualityHeightFilter()
        if (preferBest) {
            val fmt = if (hFilter.isNotEmpty()) {
                "bv*$hFilter+ba/b$hFilter/bv*+ba/b"
            } else {
                "bv*+ba/b"
            }
            addOption("-f", fmt)
        } else {
            val fmt = if (hFilter.isNotEmpty()) {
                "bv*$hFilter[protocol^=http]+ba[protocol^=http]/b$hFilter[protocol^=http]/bv*$hFilter+ba/bv*[protocol^=http]+ba[protocol^=http]/b[protocol^=http]/bv*+ba/b"
            } else {
                "bv*[protocol^=http]+ba[protocol^=http]/b[protocol^=http]/bv*+ba/b"
            }
            addOption("-f", fmt)
        }

        addOption("--merge-output-format", "mp4")
        applyCommonOptions(this, withFragments = true)
        addOption("--extractor-retries", "3")

        applyHeaders(this, referer)
        attachCookieOption(this, useCookies, cookieFile)
        }
    }

    fun buildStreamRequest(
        url: String,
        outDir: File,
        stem: String,
        referer: String?,
        useCookies: Boolean,
        kind: String,
        cookieFile: File? = null
    ): YoutubeDLRequest {
        require(isPublicHttpUrl(url)) { "Only public http/https URLs are allowed" }
        return YoutubeDLRequest(url.trim()).apply {
        val tag = if (kind == "v") "v" else "a"
        val hFilter = qualityHeightFilter()
        addOption("-o", buildOutputTemplate(outDir, "$stem.$tag", escapeBase = false))
        val fmt = if (kind == "v") {
            if (hFilter.isNotEmpty()) {
                "bv*[vcodec^=avc1]$hFilter[protocol^=http]/bv*[vcodec^=avc1]$hFilter/" +
                    "bv*$hFilter[protocol^=http]/bv*$hFilter/" +
                    "b$hFilter[protocol^=http]/b$hFilter/" +
                    "bv*[vcodec^=avc1]/bv*/b"
            } else {
                "bv*[vcodec^=avc1][protocol^=http]/bv*[vcodec^=avc1]/" +
                    "bv*[protocol^=http]/bv*/b[protocol^=http]/b"
            }
        } else {
            "ba[acodec^=mp4a][protocol^=http]/ba[acodec^=mp4a]/ba[protocol^=http]/ba/b"
        }
        addOption("-f", fmt)
        applyCommonOptions(this, withFragments = true)
        addOption("--extractor-retries", "3")

        applyHeaders(this, referer)
        attachCookieOption(this, useCookies, cookieFile)
        }
    }

    fun buildSimpleRequest(
        url: String,
        outDir: File,
        stem: String,
        referer: String?,
        useCookies: Boolean,
        cookieFile: File? = null
    ): YoutubeDLRequest {
        require(isPublicHttpUrl(url)) { "Only public http/https URLs are allowed" }
        return YoutubeDLRequest(url.trim()).apply {
        val hFilter = qualityHeightFilter()
        addOption("-o", buildOutputTemplate(outDir, stem, escapeBase = false))
        val fmt = if (hFilter.isNotEmpty()) {
            "b$hFilter[protocol^=http]/b$hFilter/b[protocol^=http]/b"
        } else {
            "b[protocol^=http]/b"
        }
        addOption("-f", fmt)
        applyCommonOptions(this, withFragments = false)

        applyHeaders(this, referer)
        attachCookieOption(this, useCookies, cookieFile)
        }
    }

    suspend fun buildHlsRequest(
        found: WebViewExtractor.Found,
        outDir: File,
        base: String,
        cookieFile: File? = null
    ): YoutubeDLRequest {
        require(isPublicHttpUrl(found.url)) { "Only public http/https URLs are allowed" }
        val ffmpegUsable = FfmpegCheck.cachedStatus(context)?.usable
            ?: withTimeoutOrNull(12_000L) {
                runInterruptible(Dispatchers.IO) { FfmpegCheck.status(context).usable }
            } ?: false
        return YoutubeDLRequest(found.url.trim()).apply {
            addOption("-o", buildOutputTemplate(outDir, base, escapeBase = true))
            val hFilter = qualityHeightFilter()
            val fmt = if (ffmpegUsable) {
                if (hFilter.isNotEmpty()) "bv*$hFilter+ba/b$hFilter/bv*+ba/b" else "bv*+ba/b"
            } else {
                if (hFilter.isNotEmpty()) "b$hFilter/b" else "b"
            }
            addOption("-f", fmt)
            // 无论 ffmpeg 是否可用均强制走 yt-dlp 原生 HLS 下载器，避免 FFmpeg 7.1.1+ 拒拉 .jpeg 伪装分片
            addOption("--downloader", "m3u8:native")
            if (ffmpegUsable) {
                addOption("--merge-output-format", "mp4")
            }
            applyCommonOptions(this, withFragments = true)
            addOption("--user-agent", NetClient.MOBILE_UA)

            applyHeaders(this, found.referer)
            attachCookieOption(this, useCookies = cookieFile != null, cookieFile = cookieFile)
        }
    }

    private fun applyCommonOptions(req: YoutubeDLRequest, withFragments: Boolean) {
        req.addOption("--no-mtime")
        req.addOption("--no-playlist")
        req.addOption("--no-warnings")
        req.addOption("--retries", "10")
        req.addOption("--socket-timeout", "30")
        if (withFragments) {
            req.addOption("--concurrent-fragments", "8")
            req.addOption("--buffer-size", "256K")
            req.addOption("--fragment-retries", "20")
        }
    }

    private fun applyHeaders(req: YoutubeDLRequest, referer: String?) {
        val cleanReferer = sanitizeHeaderValue(referer) ?: return
        req.addOption("--add-header", "Referer:$cleanReferer")
        val cleanOrigin = sanitizeHeaderValue(FormatUtil.originOf(cleanReferer))
        if (!cleanOrigin.isNullOrBlank()) {
            req.addOption("--add-header", "Origin:$cleanOrigin")
        }
    }

    // ---------------------------------------------------------------- 执行

    /**
     * 包一层 execute：退出码非 0 收成 [Run]；用户取消则转成 [CancellationException]。
     */
    fun run(
        request: YoutubeDLRequest,
        procId: String,
        targetUrl: String? = null,
        onLine: (Float, Long, String?) -> Unit
    ): Run {
        synchronized(procLock) {
            if (cancelledProcs.contains(procId)) {
                cancelledProcs.remove(procId)
                throw CancellationException("已取消")
            }
            activeProcs.add(procId)
        }
        return try {
            if (targetUrl != null && !isPublicTargetHost(targetUrl)) {
                return Run(1, "拒绝访问内网或回环地址")
            }
            // 完成阻塞 DNS 校验、真正调用 execute() 前二次锁内复检 cancelledProcs 并确保注册 activeProcs
            synchronized(procLock) {
                if (cancelledProcs.contains(procId)) {
                    throw CancellationException("已取消")
                }
                activeProcs.add(procId)
            }
            val r = YoutubeDL.getInstance().execute(request, procId) { p, eta, line ->
                if (synchronized(procLock) { cancelledProcs.contains(procId) }) {
                    runCatching { YoutubeDL.getInstance().destroyProcessById(procId) }
                }
                onLine(p, eta, line)
            }
            if (synchronized(procLock) { cancelledProcs.contains(procId) }) {
                throw CancellationException("已取消")
            }
            Run(r.exitCode, "")
        } catch (e: CancellationException) {
            throw e
        } catch (_: YoutubeDL.CanceledException) {
            throw CancellationException("已取消")
        } catch (t: Throwable) {
            if (synchronized(procLock) { cancelledProcs.contains(procId) }) {
                throw CancellationException("已取消")
            }
            Run(1, t.message ?: t.javaClass.simpleName)
        } finally {
            synchronized(procLock) {
                activeProcs.remove(procId)
                cancelledProcs.remove(procId)
            }
        }
    }

    /**
     * 主下载通道：ffmpeg 可用走 yt-dlp 合并；不可用走「画面/声音分流 + MediaMuxer」。
     * 返回最终文件与最后一次错误原文（错误原文交给 [friendlyError] 翻人话）。
     */
    suspend fun downloadPrimary(
        url: String,
        outDir: File,
        stem: String,
        vaultId: String?,
        before: Set<String>,
        useCookies: Boolean,
        referer: String?,
        procId: String,
        parallelWorkers: Int,
        log: (String) -> Unit,
        stage: (String) -> Unit,
        onLine: (Float, Long, String?) -> Unit,
        keepVaultIds: Set<String> = emptySet()
    ): Outcome {
        var lastError = ""
        if (!isPublicHttpUrl(url)) {
            log("拒绝非法或内网链接（仅允许公网 http/https）")
            return Outcome(null, "不支持的地址：仅允许公网 http/https 链接")
        }
        currentCoroutineContext().ensureActive()
        val hostAllowed = withContext(Dispatchers.IO) { isPublicTargetHost(url) }
        currentCoroutineContext().ensureActive()
        if (!hostAllowed) {
            log("拒绝解析到内网或回环地址的链接")
            return Outcome(null, "拒绝访问内网或回环地址")
        }

        fun freshFiles(): List<File> = listFreshFiles(outDir, before, vaultId)
        fun allAttemptFiles(): List<File> = listAllAttemptFiles(outDir, before, vaultId)

        stage("探测 ffmpeg")
        val ffmpeg = FfmpegCheck.cachedStatus(context)
            ?: withTimeoutOrNull(12_000L) {
                runInterruptible(Dispatchers.IO) { FfmpegCheck.status(context) }
            } ?: FfmpegCheck.Status(false, FfmpegCheck.pageSize(), "探测超时（12s）")
        currentCoroutineContext().ensureActive()
        if (!ffmpeg.usable) {
            log("ffmpeg 不可用（本机页大小 ${ffmpeg.pageSize}）：${ffmpeg.reason.take(170)}")
            log("这一单改走「画面/声音分开下 + 本机合并」，不需要 ffmpeg")
        }

        if (ffmpeg.usable) {
            currentCoroutineContext().ensureActive()
            stage("yt-dlp 开始解析并下载")
            var run = withCookieFile(useCookies) { cf ->
                run(buildRequest(url, outDir, stem, referer, useCookies, true, cf), procId, url) { p, eta, line ->
                    onLine(p, eta, line)
                }
            }
            currentCoroutineContext().ensureActive()

            // 最高画质那路是 HLS 分片，断流就换单文件重来 —— 宁可码率低点也要下完
            if (run.exitCode != 0 && needsMp4Fallback(run.error)) {
                currentCoroutineContext().ensureActive()
                log("最高画质走的是 HLS 分片，断流了。改用单文件 mp4 重试…")
                if (vaultId != null) {
                    val keepOtherVaultIds = keepVaultIds - vaultId
                    if (parallelWorkers <= 1) {
                        VaultStore.cleanPartials(context, keepOtherVaultIds)
                    }
                    cleanVaultAttemptPartials(outDir, before, vaultId)
                } else {
                    MediaExport.cleanWorkDir(outDir)
                }
                currentCoroutineContext().ensureActive()
                run = withCookieFile(useCookies) { cf ->
                    run(buildRequest(url, outDir, stem, referer, useCookies, false, cf), procId, url) { p, eta, line ->
                        onLine(p, eta, line)
                    }
                }
                currentCoroutineContext().ensureActive()
            }

            if (run.error.isNotBlank() && lastError.isBlank()) lastError = run.error
            log("yt-dlp 退出码 = ${run.exitCode}")
            if (run.exitCode != 0) {
                if (run.error.isNotBlank()) {
                    log("yt-dlp 报错：${extractErrorLine(run.error)}")
                }
                // 非零退出码时可能残留未合并的无声视频轨或损坏中间文件（含 .part/.part-Frag/.ytdl/.temp），严禁当成成品交付并同步清理残片
                allAttemptFiles().forEach { runCatching { it.delete() } }
                return Outcome(null, lastError)
            }
            return Outcome(freshFiles().maxByOrNull { it.length() }, lastError)
        }

        // ---- 没有 ffmpeg：画面/声音分开下 + MediaMuxer 合流
        currentCoroutineContext().ensureActive()
        stage("下载画面流")
        val vRes = withCookieFile(useCookies) { cf ->
            run(buildStreamRequest(url, outDir, stem, referer, useCookies, "v", cf), procId, url) { p, eta, line ->
                onLine(p, eta, line)
            }
        }
        if (vRes.error.isNotBlank() && lastError.isBlank()) lastError = vRes.error
        log("画面流退出码 = ${vRes.exitCode}")
        currentCoroutineContext().ensureActive()
        if (vRes.exitCode != 0) {
            if (vRes.error.isNotBlank()) {
                log("画面流报错：${extractErrorLine(vRes.error)}")
            }
            // 非零退出码严禁交付残缺画面文件，清理残留（含 .part/.part-Frag/.ytdl/.temp）后返回失败
            allAttemptFiles().filter { it.name.contains(".v.") }.forEach { runCatching { it.delete() } }
            return Outcome(null, lastError)
        }

        val vPart = freshFiles().filter { it.name.contains(".v.") }.maxByOrNull { it.length() }

        // 画面文件里已经有音轨（bv* 回落到了 b），就不用再下一遍声音
        val vHasAudio = vPart != null && Mp4Mux.hasAudio(vPart)
        var aPart: File? = null
        if (vPart != null && !vHasAudio) {
            currentCoroutineContext().ensureActive()
            stage("下载声音流")
            val aRes = withCookieFile(useCookies) { cf ->
                run(buildStreamRequest(url, outDir, stem, referer, useCookies, "a", cf), procId, url) { p, eta, line ->
                    onLine(p, eta, line)
                }
            }
            if (aRes.error.isNotBlank() && lastError.isBlank()) lastError = aRes.error
            log("声音流退出码 = ${aRes.exitCode}")
            currentCoroutineContext().ensureActive()
            if (aRes.exitCode != 0) {
                if (aRes.error.isNotBlank()) {
                    log("声音流报错：${extractErrorLine(aRes.error)}")
                }
                // 声音流退出码非 0 严禁交付残缺产物，清理中间文件（含 .part/.part-Frag/.ytdl/.temp）后返回失败
                allAttemptFiles().filter { it.name.contains(".a.") || it.name.contains(".v.") }
                    .forEach { runCatching { it.delete() } }
                return Outcome(null, lastError)
            }
            aPart = freshFiles().filter { it.name.contains(".a.") }.maxByOrNull { it.length() }
        }

        if (vPart == null) {
            allAttemptFiles().filter { it.name.contains(".v.") }.forEach { runCatching { it.delete() } }
            log("两遍都没拿到画面，这条大概被限流了")
            return Outcome(null, lastError)
        }

        val baseName = vPart.name.substringBefore(".v.")
        val out = if (vHasAudio) {
            val dst = File(outDir, "$baseName.${vPart.extension}")
            if (vPart.renameTo(dst)) dst else vPart
        } else if (aPart != null) {
            currentCoroutineContext().ensureActive()
            val dst = File(outDir, "$baseName.mp4")
            log("画面 ${FormatUtil.humanSize(vPart.length())} + 声音 ${FormatUtil.humanSize(aPart.length())}，本机合并中…")
            stage("本机合并中")
            val ctx = currentCoroutineContext()
            val r = Mp4Mux.mux(vPart, aPart, dst) { !ctx.isActive }
            if (r.ok) {
                log("已合并成一个 mp4（${FormatUtil.humanSize(dst.length())}）")
                runCatching { vPart.delete() }
                runCatching { aPart.delete() }
                dst
            } else {
                currentCoroutineContext().ensureActive()
                log("本机合并失败：${r.message}。退回带声音的单文件…")
                runCatching { dst.delete() }
                runCatching { vPart.delete() }
                runCatching { aPart.delete() }
                currentCoroutineContext().ensureActive()
                val simpleRes = withCookieFile(useCookies) { cf ->
                    run(buildSimpleRequest(url, outDir, stem, referer, useCookies, cf), procId, url) { p, eta, line ->
                        onLine(p, eta, line)
                    }
                }
                currentCoroutineContext().ensureActive()
                if (simpleRes.error.isNotBlank()) lastError = simpleRes.error
                log("单文件回退退出码 = ${simpleRes.exitCode}")
                if (simpleRes.exitCode != 0) {
                    if (simpleRes.error.isNotBlank()) {
                        log("单文件回退报错：${extractErrorLine(simpleRes.error)}")
                    }
                    allAttemptFiles()
                        .filter { !it.name.contains(".v.") && !it.name.contains(".a.") }
                        .forEach { runCatching { it.delete() } }
                    null
                } else {
                    freshFiles()
                        .filter { !it.name.contains(".v.") && !it.name.contains(".a.") }
                        .maxByOrNull { it.length() }
                }
            }
        } else {
            log("这条只有画面、没有独立音轨，直接用画面文件")
            vPart
        }
        return Outcome(out, lastError)
    }

    /** HLS：交给 yt-dlp 拼分片，没有 ffmpeg 时落 .ts，再由本机重封装成 mp4 */
    suspend fun downloadHls(
        found: WebViewExtractor.Found,
        outDir: File,
        base: String,
        before: Set<String>,
        procId: String,
        log: (String) -> Unit,
        onLine: (Float, Long, String?) -> Unit,
        vaultId: String? = null
    ): File? {
        currentCoroutineContext().ensureActive()
        if (!isPublicHttpUrl(found.url)) {
            log("拒绝非法或内网 HLS 链接（仅允许公网 http/https）")
            return null
        }
        val hostAllowed = withContext(Dispatchers.IO) { isPublicTargetHost(found.url) }
        currentCoroutineContext().ensureActive()
        if (!hostAllowed) {
            log("拒绝解析到内网或回环地址的 HLS 链接")
            return null
        }
        log("走 HLS：交给 yt-dlp 拼分片…")
        val res = withInlineCookieFile(found.url, found.cookie) { cf ->
            val hlsReq = buildHlsRequest(found, outDir, base, cf)
            run(hlsReq, procId, found.url) { p, eta, line ->
                onLine(p, eta, line)
            }
        }
        currentCoroutineContext().ensureActive()
        log("HLS 退出码 = ${res.exitCode}")
        if (res.exitCode != 0 && res.error.isNotBlank()) {
            log("HLS 报错：${extractErrorLine(res.error)}")
        }

        // 统一要求 exitCode == 0 才交付成品；非 0 时一律丢弃全部新产生残片，严禁把残缺产物当成成功交付
        if (res.exitCode != 0) {
            listAllAttemptFiles(outDir, before, vaultId).forEach { partial ->
                log("HLS 下载未成功（退出码 ${res.exitCode}），丢弃残片：${partial.name}（${FormatUtil.humanSize(partial.length())}）")
                runCatching { partial.delete() }
            }
            return null
        }

        val g = pickNew(outDir, before, vaultId) ?: run {
            log("HLS 下载完成但未找到输出文件")
            return null
        }
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        return maybeRemuxTs(g, outDir, base, log) { !ctx.isActive }
    }

    // ---------------------------------------------------------------- 判定与文案

    /** 是不是「HLS 分片这条路走不通」，值得换成单文件再试一次。 */
    fun needsMp4Fallback(err: String): Boolean {
        val e = err.lowercase()
        return e.contains("connection abort") ||
            e.contains("unable to download video data") ||
            e.contains("did not get any data blocks") ||
            e.contains("fragment") ||
            e.contains("timed out")
    }

    /**
     * 把 yt-dlp 的英文报错翻成通俗中文，并且直接告诉用户下一步该干什么。
     * [hadCookies] 用来区分「本来就该带却没带」和「带了还是不行」。
     */
    fun friendlyError(raw: String, hadCookies: Boolean): String = when {
        raw.contains("No video could be found", ignoreCase = true) ->
            if (hadCookies) {
                "带了登录态还是摸不到视频。多半是 cookies 过期了 —— 回「浏览器嗅探」里打开 x.com " +
                    "重新登录一次会自动同步；也可能这条推文本身就没有视频。"
            } else {
                "这条推文被 X 标成了敏感内容或年龄限制，访客身份只会拿到一个占位符（TweetTombstone），" +
                    "拿不到视频流。普通公开视频访客是能下的，这类不行 —— 去「Cookies」导入登录态即可。"
            }

        raw.contains("Software caused connection abort", ignoreCase = true) ||
            raw.contains("unable to download video data", ignoreCase = true) ->
            "下载被中途掐断了（网络掉线，或者 X 的 CDN 限流）。检查 VPN 是否稳定后重试；" +
                "如果反复在同一个位置断，多半是那条线路到 X 的 CDN 不稳。"

        raw.contains("Did not get any data blocks", ignoreCase = true) ->
            "HLS 分片一个都没下下来。已经优先走 mp4 直连了，还报这个说明 CDN 那边直接拒了。"

        raw.contains("Unable to download JSON metadata", ignoreCase = true) ->
            "抓不到推文数据，可能被限流或网络断了。等两分钟再试，或者换嗅探通道。"

        raw.contains("timed out", ignoreCase = true) || raw.contains("timeout", ignoreCase = true) ->
            "网络超时。X 必须走代理，检查 VPN 是不是全局模式（分流模式常常把 yt-dlp 漏掉）。"

        raw.contains("HTTP Error 429", ignoreCase = true) ->
            "被 X 限流了（429）。等几分钟，或者直接用嗅探通道。"

        raw.contains("HTTP Error 403", ignoreCase = true) ->
            "被拒（403）。多半是缺登录态，或者这条推文有访问限制。"

        raw.contains("HTTP Error 404", ignoreCase = true) ->
            "404，推文可能被删了或者链接不对。"

        raw.contains("Sign in to confirm", ignoreCase = true) ->
            "平台要求登录。去「Cookies」导入登录态。"

        raw.contains("Unsupported URL", ignoreCase = true) ->
            "yt-dlp 不认这个页面，内置浏览器也没嗅到视频流。先在「浏览器嗅探」里打开一次，" +
                "确认视频能正常播放再回来下载。"

        raw.contains("ffmpeg", ignoreCase = true) && raw.contains("not", ignoreCase = true) ->
            "这台机的 ffmpeg 二进制跑不起来，所以 yt-dlp 没法自己合并。启动时已经自动切到" +
                "「音画分流 + 本机合并」；若仍遇到此提示，反馈问题时请附上主页左上角「合并✗」状态截图。"

        else -> raw
    }

    // ---------------------------------------------------------------- 小工具

    fun maybeRemuxTs(
        f: File?,
        outDir: File,
        base: String,
        log: (String) -> Unit,
        isCancelled: () -> Boolean = { false }
    ): File? {
        if (f == null) return null
        if (!f.extension.equals("ts", true)) return f

        val dst = File(outDir, "$base.mp4")
        log("HLS 落的是 TS 分片，正在重封装成 mp4…")
        if (HlsDownloader.remuxSingleTsWithFfmpeg(
                context = context,
                srcTs = f,
                dstMp4 = dst,
                faststart = false,
                onLog = log,
                isCancelled = isCancelled
            )
        ) {
            log("重封装完成（ffmpeg 无损，${FormatUtil.humanSize(dst.length())}）")
            runCatching { f.delete() }
            return dst
        }
        if (isCancelled()) {
            runCatching { dst.delete() }
            return f
        }
        val r = Mp4Mux.remuxToMp4(f, dst, isCancelled)
        return if (r.ok) {
            log("重封装完成（${FormatUtil.humanSize(dst.length())}）")
            runCatching { f.delete() }
            dst
        } else {
            log("重封装失败：${r.message}，先保留 TS 原文件")
            f
        }
    }

    private fun cleanVaultAttemptPartials(outDir: File, before: Set<String>, vaultId: String) {
        listAllAttemptFiles(outDir, before, vaultId).forEach { runCatching { it.delete() } }
    }

    /**
     * 列出本次尝试新产生的所有文件（含 .part / .part-Frag* / .ytdl / .temp / .hls_tmp.ts 及 0 字节残片），
     * 专用于失败分支彻底清理残片；仅排除 .meta 元数据与前置快照 [before]。
     */
    internal fun listAllAttemptFiles(outDir: File, before: Set<String>, vaultId: String? = null): List<File> =
        (outDir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name !in before && !it.name.endsWith(".meta") }
            .filter { vaultId == null || it.name.startsWith("$vaultId.") }

    private fun listFreshFiles(outDir: File, before: Set<String>, vaultId: String? = null): List<File> =
        listAllAttemptFiles(outDir, before, vaultId)
            .filter { it.length() > 0 }
            .filter {
                !it.name.endsWith(".part") &&
                    !it.name.contains(".part-Frag") &&
                    !it.name.endsWith(".ytdl") &&
                    !it.name.endsWith(".temp") &&
                    !it.name.endsWith(".hls_tmp.ts")
            }

    private fun pickNew(outDir: File, before: Set<String>, vaultId: String? = null): File? =
        listFreshFiles(outDir, before, vaultId).maxByOrNull { it.length() }

    private fun extractErrorLine(raw: String): String =
        raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("ERROR", ignoreCase = true) }
            ?: raw.trim()

    companion object {
        private val INLINE_HOST_RE =
            Regex("""^https?://(?:[^/@\s]+@)?(\[[^\]\s]+\]|[^/:?\s#]+)""", RegexOption.IGNORE_CASE)

        /** 小于这个体积的不可能是完整视频，只会是 HLS 残片 */
        const val MIN_PLAUSIBLE_BYTES = 300_000L

        /** 时长读得出来时，短于这个也算残片 */
        const val MIN_PLAUSIBLE_SECONDS = 4.0
    }
}
