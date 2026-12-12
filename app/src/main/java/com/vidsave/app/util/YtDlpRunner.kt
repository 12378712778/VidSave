package com.vidsave.app.util

import android.content.Context
import android.util.Log
import com.vidsave.app.util.MediaExport
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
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

    fun activeProcIds(): List<String> = synchronized(procLock) { activeProcs.toList() }

    fun kill(procId: String) {
        synchronized(procLock) {
            cancelledProcs.add(procId)
            activeProcs.remove(procId)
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
            val list = activeProcs.toList()
            cancelledProcs.addAll(list)
            activeProcs.clear()
            list
        }
        snapshot.forEach { pid -> runCatching { YoutubeDL.getInstance().destroyProcessById(pid) } }
    }

    private fun qualityHeightFilter(): String = when (runCatching { Prefs.qualityPref(context) }.getOrDefault(Prefs.QUALITY_BEST)) {
        Prefs.QUALITY_720 -> "[height<=720]"
        Prefs.QUALITY_480 -> "[height<=480]"
        else -> ""
    }

    // ---------------------------------------------------------------- 请求构建

    fun buildRequest(
        url: String,
        outDir: File,
        stem: String,
        referer: String?,
        useCookies: Boolean,
        preferBest: Boolean
    ): YoutubeDLRequest = YoutubeDLRequest(url).apply {
        addOption("-o", File(outDir, "$stem.%(ext)s").absolutePath)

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

        addOption("--no-mtime")
        addOption("--no-playlist")
        addOption("--no-warnings")
        addOption("--merge-output-format", "mp4")
        addOption("--concurrent-fragments", "8")
        addOption("--buffer-size", "256K")
        addOption("--retries", "10")
        addOption("--fragment-retries", "20")
        addOption("--socket-timeout", "30")
        addOption("--extractor-retries", "3")

        applyHeaders(this, referer)
        if (useCookies) {
            val cf = CookieStore.file(context)
            if (cf.isFile) addOption("--cookies", cf.absolutePath)
        }
    }

    fun buildStreamRequest(
        url: String,
        outDir: File,
        stem: String,
        referer: String?,
        useCookies: Boolean,
        kind: String
    ): YoutubeDLRequest = YoutubeDLRequest(url).apply {
        val tag = if (kind == "v") "v" else "a"
        val hFilter = qualityHeightFilter()
        addOption("-o", File(outDir, "$stem.$tag.%(ext)s").absolutePath)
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
        addOption("--no-mtime")
        addOption("--no-playlist")
        addOption("--no-warnings")
        addOption("--concurrent-fragments", "8")
        addOption("--buffer-size", "256K")
        addOption("--retries", "10")
        addOption("--fragment-retries", "20")
        addOption("--socket-timeout", "30")
        addOption("--extractor-retries", "3")

        applyHeaders(this, referer)
        if (useCookies) {
            val cf = CookieStore.file(context)
            if (cf.isFile) addOption("--cookies", cf.absolutePath)
        }
    }

    fun buildSimpleRequest(
        url: String,
        outDir: File,
        stem: String,
        referer: String?,
        useCookies: Boolean
    ): YoutubeDLRequest = YoutubeDLRequest(url).apply {
        val hFilter = qualityHeightFilter()
        addOption("-o", File(outDir, "$stem.%(ext)s").absolutePath)
        val fmt = if (hFilter.isNotEmpty()) {
            "b$hFilter[protocol^=http]/b$hFilter/b[protocol^=http]/b"
        } else {
            "b[protocol^=http]/b"
        }
        addOption("-f", fmt)
        addOption("--no-mtime")
        addOption("--no-playlist")
        addOption("--no-warnings")
        addOption("--retries", "10")
        addOption("--socket-timeout", "30")

        applyHeaders(this, referer)
        if (useCookies) {
            val cf = CookieStore.file(context)
            if (cf.isFile) addOption("--cookies", cf.absolutePath)
        }
    }

    fun buildHlsRequest(found: WebViewExtractor.Found, outDir: File, base: String): YoutubeDLRequest =
        YoutubeDLRequest(found.url).apply {
            addOption("-o", File(outDir, "$base.%(ext)s").absolutePath)
            val hFilter = qualityHeightFilter()
            val ffmpegUsable = FfmpegCheck.status(context).usable
            val fmt = if (ffmpegUsable) {
                if (hFilter.isNotEmpty()) "bv*$hFilter+ba/b$hFilter/bv*+ba/b" else "bv*+ba/b"
            } else {
                if (hFilter.isNotEmpty()) "b$hFilter/b" else "b"
            }
            addOption("-f", fmt)
            if (ffmpegUsable) {
                addOption("--merge-output-format", "mp4")
            } else {
                addOption("--hls-prefer-native")
            }
            addOption("--no-mtime")
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--concurrent-fragments", "8")
            addOption("--fragment-retries", "20")
            addOption("--buffer-size", "256K")
            addOption("--retries", "10")
            addOption("--socket-timeout", "30")

            found.referer?.let {
                addOption("--add-header", "Referer:$it")
                addOption("--add-header", "Origin:${originOf(it)}")
            }
            found.cookie?.let { addOption("--add-header", "Cookie:$it") }
        }

    private fun applyHeaders(req: YoutubeDLRequest, referer: String?) {
        if (!referer.isNullOrBlank()) {
            req.addOption("--add-header", "Referer:$referer")
            req.addOption("--add-header", "Origin:${originOf(referer)}")
        }
    }

    // ---------------------------------------------------------------- 执行

    /**
     * 包一层 execute：退出码非 0 收成 [Run]；用户取消则转成 [kotlinx.coroutines.CancellationException]。
     */
    fun run(
        request: YoutubeDLRequest,
        procId: String,
        onLine: (Float, Long, String?) -> Unit
    ): Run {
        synchronized(procLock) {
            if (cancelledProcs.contains(procId)) {
                cancelledProcs.remove(procId)
                throw kotlinx.coroutines.CancellationException("已取消")
            }
            activeProcs.add(procId)
        }
        return try {
            // 注册后再次复核 tombstone，防止 kill() 抢跑导致孤儿进程
            val alreadyCancelled = synchronized(procLock) { cancelledProcs.contains(procId) }
            if (alreadyCancelled) {
                throw kotlinx.coroutines.CancellationException("已取消")
            }
            val r = YoutubeDL.getInstance().execute(request, procId) { p, eta, line ->
                if (synchronized(procLock) { cancelledProcs.contains(procId) }) {
                    runCatching { YoutubeDL.getInstance().destroyProcessById(procId) }
                }
                onLine(p, eta, line)
            }
            Run(r.exitCode, "")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: YoutubeDL.CanceledException) {
            throw kotlinx.coroutines.CancellationException("已取消")
        } catch (t: Throwable) {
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

        fun freshFiles(): List<File> = (outDir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.length() > 0 && it.name !in before }
            .filter { vaultId == null || it.name.startsWith("$vaultId.") }
            .filter {
                !it.name.endsWith(".part") &&
                    !it.name.contains(".part-Frag") &&
                    !it.name.endsWith(".meta") &&
                    !it.name.endsWith(".ytdl") &&
                    !it.name.endsWith(".temp") &&
                    !it.name.endsWith(".hls_tmp.ts")
            }

        stage("探测 ffmpeg")
        val ffmpeg = withTimeoutOrNull(12_000) {
            withContext(Dispatchers.IO) { FfmpegCheck.status(context) }
        } ?: FfmpegCheck.Status(false, FfmpegCheck.pageSize(), "探测超时（12s）")
        currentCoroutineContext().ensureActive()
        if (!ffmpeg.usable) {
            log("ffmpeg 不可用（本机页大小 ${ffmpeg.pageSize}）：${ffmpeg.reason.take(170)}")
            log("这一单改走「画面/声音分开下 + 本机合并」，不需要 ffmpeg")
        }

        if (ffmpeg.usable) {
            currentCoroutineContext().ensureActive()
            stage("yt-dlp 开始解析并下载")
            var run = run(buildRequest(url, outDir, stem, referer, useCookies, true), procId) { p, eta, line ->
                onLine(p, eta, line)
            }

            // 最高画质那路是 HLS 分片，断流就换单文件重来 —— 宁可码率低点也要下完
            if (run.exitCode != 0 && needsMp4Fallback(lastError.ifBlank { run.error })) {
                currentCoroutineContext().ensureActive()
                log("最高画质走的是 HLS 分片，断流了。改用单文件 mp4 重试…")
                if (vaultId != null) {
                    if (parallelWorkers <= 1) VaultStore.cleanPartials(context, keepVaultIds)
                } else {
                    MediaExport.cleanWorkDir(outDir)
                }
                currentCoroutineContext().ensureActive()
                run = run(buildRequest(url, outDir, stem, referer, useCookies, false), procId) { p, eta, line ->
                    onLine(p, eta, line)
                }
            }

            if (run.error.isNotBlank() && lastError.isBlank()) lastError = run.error
            log("yt-dlp 退出码 = ${run.exitCode}")
            if (run.exitCode != 0 && run.error.isNotBlank()) {
                log("yt-dlp 报错：${extractErrorLine(run.error)}")
            }
            return Outcome(freshFiles().maxByOrNull { it.length() }, lastError)
        }

        // ---- 没有 ffmpeg：画面/声音分开下 + MediaMuxer 合流
        currentCoroutineContext().ensureActive()
        stage("下载画面流")
        val vRes = run(buildStreamRequest(url, outDir, stem, referer, useCookies, "v"), procId) { p, eta, line ->
            onLine(p, eta, line)
        }
        if (vRes.error.isNotBlank() && lastError.isBlank()) lastError = vRes.error
        log("画面流退出码 = ${vRes.exitCode}")
        currentCoroutineContext().ensureActive()

        val vPart = freshFiles().filter { it.name.contains(".v.") }.maxByOrNull { it.length() }

        // 画面文件里已经有音轨（bv* 回落到了 b），就不用再下一遍声音
        val vHasAudio = vPart != null && Mp4Mux.hasAudio(vPart)
        var aPart: File? = null
        if (vPart != null && !vHasAudio) {
            currentCoroutineContext().ensureActive()
            stage("下载声音流")
            val aRes = run(buildStreamRequest(url, outDir, stem, referer, useCookies, "a"), procId) { p, eta, line ->
                onLine(p, eta, line)
            }
            if (aRes.error.isNotBlank() && lastError.isBlank()) lastError = aRes.error
            log("声音流退出码 = ${aRes.exitCode}")
            currentCoroutineContext().ensureActive()
            aPart = freshFiles().filter { it.name.contains(".a.") }.maxByOrNull { it.length() }
        }

        if (vPart == null) {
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
            log("画面 ${humanSize(vPart.length())} + 声音 ${humanSize(aPart.length())}，本机合并中…")
            stage("本机合并中")
            val r = Mp4Mux.mux(vPart, aPart, dst)
            if (r.ok) {
                log("已合并成一个 mp4（${humanSize(dst.length())}）")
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
                run(buildSimpleRequest(url, outDir, stem, referer, useCookies), procId) { p, eta, line ->
                    onLine(p, eta, line)
                }
                freshFiles()
                    .filter { !it.name.contains(".v.") && !it.name.contains(".a.") }
                    .maxByOrNull { it.length() }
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
        log("走 HLS：交给 yt-dlp 拼分片…")
        val res = run(buildHlsRequest(found, outDir, base), procId) { p, eta, line ->
            onLine(p, eta, line)
        }
        currentCoroutineContext().ensureActive()
        log("HLS 退出码 = ${res.exitCode}")
        if (res.exitCode != 0 && res.error.isNotBlank()) {
            log("HLS 报错：${extractErrorLine(res.error)}")
        }

        val got = pickNew(outDir, before, vaultId)
        // yt-dlp 失败时会把已经收到的分片留在磁盘上。以前不管退出码直接 pickNew，
        // 于是 6KB 的残片被当成成品写进私密空间。现在残片一律丢弃。
        val g = got ?: run {
            if (res.exitCode != 0) log("下载没走完，没有产物")
            return null
        }
        if (res.exitCode != 0) {
            if (g.length() < MIN_PLAUSIBLE_BYTES) {
                log("下载没走完，丢弃残片：${g.name}（${humanSize(g.length())}）")
                runCatching { g.delete() }
                return null
            }
            log("退出码非 0，但产物有 ${humanSize(g.length())}，继续校验")
        }
        currentCoroutineContext().ensureActive()
        return maybeRemuxTs(g, outDir, base, log)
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
     * 把 yt-dlp 的英文报错翻成人话，并且直接告诉用户下一步该干什么。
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
                "「分开下 + 本机合并」了；如果还看到这句，把主页左上角那行「合并✗」截图发我。"

        else -> raw
    }

    // ---------------------------------------------------------------- 小工具

    fun maybeRemuxTs(f: File?, outDir: File, base: String, log: (String) -> Unit): File? {
        if (f == null) return null
        if (!f.extension.equals("ts", true)) return f

        val dst = File(outDir, "$base.mp4")
        log("HLS 落的是 TS 分片，正在重封装成 mp4…")
        val r = Mp4Mux.remuxToMp4(f, dst)
        return if (r.ok) {
            log("重封装完成（${humanSize(dst.length())}）")
            runCatching { f.delete() }
            dst
        } else {
            log("重封装失败：${r.message}，先保留 TS 原文件")
            f
        }
    }

    private fun pickNew(outDir: File, before: Set<String>, vaultId: String? = null): File? =
        (outDir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.length() > 0 && it.name !in before }
            .filter { vaultId == null || it.name.startsWith("$vaultId.") }
            .filter {
                !it.name.endsWith(".part") &&
                    !it.name.contains(".part-Frag") &&
                    !it.name.endsWith(".ytdl") &&
                    !it.name.endsWith(".meta") &&
                    !it.name.endsWith(".temp") &&
                    !it.name.endsWith(".hls_tmp.ts")
            }
            .maxByOrNull { it.length() }

    private fun extractErrorLine(raw: String): String =
        raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("ERROR", ignoreCase = true) }
            ?: raw.trim()

    private fun originOf(referer: String): String = runCatching {
        val u = java.net.URI(referer)
        "${u.scheme}://${u.host}"
    }.getOrDefault(referer)

    private fun humanSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024)
        bytes >= 1024 -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    companion object {
        /** 小于这个体积的不可能是完整视频，只会是 HLS 残片 */
        const val MIN_PLAUSIBLE_BYTES = 300_000L

        /** 时长读得出来时，短于这个也算残片 */
        const val MIN_PLAUSIBLE_SECONDS = 4.0
    }
}
