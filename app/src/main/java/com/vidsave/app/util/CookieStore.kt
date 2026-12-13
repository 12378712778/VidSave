package com.vidsave.app.util

import android.content.Context
import android.webkit.CookieManager
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 管理 cookies（Netscape 格式，yt-dlp 认这个）。
 *
 * 4.5.0 安全加固：
 * - 设备支持 Android Keystore 时，使用 [VaultCrypto]（AES-256-GCM）静态加密落盘为 `cookies.enc`；
 * - 首次读取若存在历史明文 `cookies.txt`，自动迁移为 `cookies.enc` 并立即删除旧明文；
 * - 在 Keystore 不可用环境（如 Robolectric JVM 单测）平滑回退 `cookies.txt` 保持兼容；
 * - 写入 Netscape 字段前严格清洗 `\t`、`\r`、`\n`，杜绝行/列注入；
 * - 提供 [withTempCookieFile] 供 yt-dlp 按需解密写出临时文件并在 `finally` 中立即销毁。
 */
object CookieStore {

    private const val FILE_NAME = "cookies.txt"
    private const val ENC_FILE_NAME = "cookies.enc"
    private const val CRYPTO_TRANSFORM = "AES/GCM/NoPadding"
    private const val CRYPTO_TAG_BITS = 128
    private const val CRYPTO_TAG_BYTES = CRYPTO_TAG_BITS / 8
    private val COOKIE_AAD = "VSC1".toByteArray(Charsets.US_ASCII)
    private val lock = Any()

    /** 仅供 JVM 单测显式注入测试密钥（生产环境为 null，强制走 Android Keystore Fail-Closed） */
    @Volatile
    internal var testKeyProvider: (() -> SecretKey)? = null

    /** 仅供 JVM 单测模拟旧版 Vault KEK 平滑迁移 */
    @Volatile
    internal var testLegacyVaultKeyProvider: (() -> SecretKey?)? = null

    private fun resolveKey(): SecretKey? {
        val provider = testKeyProvider
        if (provider != null) {
            return runCatching { provider() }.getOrNull()
        }
        return runCatching { VaultCrypto.obtainCookieKey() }.getOrNull()
    }

    private sealed class LegacyKeyOutcome {
        data class Found(val key: SecretKey) : LegacyKeyOutcome()
        data object Absent : LegacyKeyOutcome()
        data object TransientError : LegacyKeyOutcome()
    }

    private fun resolveLegacyVaultKey(): LegacyKeyOutcome {
        val legacyProvider = testLegacyVaultKeyProvider
        if (legacyProvider != null) {
            return try {
                val key = legacyProvider()
                if (key != null) LegacyKeyOutcome.Found(key) else LegacyKeyOutcome.Absent
            } catch (_: Throwable) {
                LegacyKeyOutcome.TransientError
            }
        }
        if (testKeyProvider != null) return LegacyKeyOutcome.Absent
        return try {
            val existing = VaultCrypto.obtainExistingVaultKey()
            if (existing != null) {
                LegacyKeyOutcome.Found(existing)
            } else {
                // 显式探测 Keystore 可用性，区分“确实无旧密钥”与“Keystore 瞬态异常”，避免误删有效 cookies.enc
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val entry = (ks.getEntry("vidsave_vault_v1", null) as? KeyStore.SecretKeyEntry)?.secretKey
                if (entry != null) LegacyKeyOutcome.Found(entry) else LegacyKeyOutcome.Absent
            }
        } catch (_: Throwable) {
            LegacyKeyOutcome.TransientError
        }
    }

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun encFile(context: Context): File = File(context.filesDir, ENC_FILE_NAME)

    private fun hasEncLocked(context: Context): Boolean =
        encFile(context).let { it.isFile && it.length() > 0L }

    private fun hasPlainLocked(context: Context): Boolean =
        file(context).let { it.isFile && it.length() > 0L }

    private fun activeStorageFileLocked(context: Context): File? = when {
        hasEncLocked(context) -> encFile(context)
        hasPlainLocked(context) -> file(context)
        else -> null
    }

    fun exists(context: Context): Boolean = synchronized(lock) {
        hasEncLocked(context) || hasPlainLocked(context)
    }

    data class ExportResult(
        val count: Int,
        val hasAuthToken: Boolean,
        val domains: Set<String>
    )

    internal fun sanitizeField(raw: String): String =
        raw.replace("\t", "")
            .replace("\r", "")
            .replace("\n", "")
            .replace("\u0000", "")
            .trim()

    private fun tempDir(context: Context): File =
        File(context.cacheDir, "cookie_tmp").apply { mkdirs() }

    /** 清理 `cacheDir/cookie_tmp` 下因超时或异常崩溃遗留的临时明文 Cookie 文件 */
    fun cleanTempCookieFiles(context: Context) {
        val dir = File(context.cacheDir, "cookie_tmp")
        if (!dir.exists()) return
        if (dir.isFile) {
            runCatching { dir.delete() }
            return
        }
        dir.listFiles()?.forEach { child ->
            runCatching { child.deleteRecursively() }
        }
    }

    private fun writeEncryptedAtomicallyLocked(context: Context, content: String, key: SecretKey): Boolean {
        val encTarget = encFile(context)
        encTarget.parentFile?.mkdirs()
        val encTmp = File(encTarget.parentFile, "$ENC_FILE_NAME.tmp.${System.nanoTime()}")
        return try {
            val cipher = Cipher.getInstance(CRYPTO_TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(COOKIE_AAD)
            val iv = cipher.iv
            require(iv.size in 1..32) { "unexpected cookie iv size ${iv.size}" }
            val ct = cipher.doFinal(content.toByteArray(Charsets.UTF_8))
            FileOutputStream(encTmp).use { out ->
                out.write(iv.size)
                out.write(iv)
                out.write(ct)
                out.flush()
            }
            if (!encTmp.isFile || encTmp.length() == 0L) {
                runCatching { encTmp.delete() }
                return false
            }
            if (!FormatUtil.atomicMove(encTmp, encTarget)) {
                return false
            }
            runCatching { file(context).delete() }
            true
        } catch (_: Throwable) {
            runCatching { encTmp.delete() }
            false
        } finally {
            if (encTmp.exists()) runCatching { encTmp.delete() }
        }
    }

    private sealed class DecryptOutcome {
        data class Success(val plain: String, val usedAad: Boolean) : DecryptOutcome()
        /** 明确的密文损坏、认证标签校验失败（AEADBadTagException）或文件格式/长度非法 */
        object Corrupted : DecryptOutcome()
        /** Keystore / Provider 瞬态异常或 IO 错误，严禁据此删除 cookies.enc */
        object TransientError : DecryptOutcome()
    }

    private fun decryptBytes(
        all: ByteArray,
        iv: ByteArray,
        ivLen: Int,
        key: SecretKey,
        useAad: Boolean
    ): DecryptOutcome {
        return try {
            val cipher = Cipher.getInstance(CRYPTO_TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(CRYPTO_TAG_BITS, iv))
            if (useAad) {
                cipher.updateAAD(COOKIE_AAD)
            }
            val plain = cipher.doFinal(all, 1 + ivLen, all.size - 1 - ivLen)
            DecryptOutcome.Success(String(plain, Charsets.UTF_8), usedAad = useAad)
        } catch (_: AEADBadTagException) {
            DecryptOutcome.Corrupted
        } catch (_: KeyStoreException) {
            DecryptOutcome.TransientError
        } catch (_: GeneralSecurityException) {
            DecryptOutcome.TransientError
        } catch (_: ProviderException) {
            DecryptOutcome.TransientError
        } catch (_: Throwable) {
            DecryptOutcome.TransientError
        }
    }

    private fun readEncryptedLocked(enc: File, key: SecretKey): DecryptOutcome {
        if (!enc.isFile) return DecryptOutcome.TransientError
        if (enc.length() < 1L + 1L + CRYPTO_TAG_BYTES) return DecryptOutcome.Corrupted
        val all = try {
            enc.readBytes()
        } catch (_: IOException) {
            return DecryptOutcome.TransientError
        } catch (_: Throwable) {
            return DecryptOutcome.TransientError
        }
        if (all.size < 1 + 1 + CRYPTO_TAG_BYTES) return DecryptOutcome.Corrupted
        val ivLen = all[0].toInt() and 0xFF
        if (ivLen !in 1..32 || 1 + ivLen + CRYPTO_TAG_BYTES > all.size) {
            return DecryptOutcome.Corrupted
        }
        val iv = all.copyOfRange(1, 1 + ivLen)

        // 先尝试带 AAD 解密；若认证标签校验失败，兼容回退无 AAD 解密旧版 cookies.enc
        val withAad = decryptBytes(all, iv, ivLen, key, useAad = true)
        if (withAad !is DecryptOutcome.Corrupted) return withAad
        return decryptBytes(all, iv, ivLen, key, useAad = false)
    }

    private data class CookieEntry(
        val domain: String,
        val includeSubdomains: String,
        val path: String,
        val secure: String,
        val expiry: String,
        val name: String,
        val value: String
    ) {
        fun mergeKey(): Triple<String, String, String> =
            Triple(domain.trimStart('.').lowercase(Locale.ROOT), path, name)

        fun toNetscapeLine(): String =
            "$domain\t$includeSubdomains\t$path\t$secure\t$expiry\t$name\t$value"
    }

    private fun parseNetscapeEntries(content: String?): List<CookieEntry> {
        if (content.isNullOrBlank()) return emptyList()
        val entries = ArrayList<CookieEntry>()
        for (rawLine in content.lines()) {
            var line = rawLine.replace("\r", "").replace("\u0000", "")
            val trimmedStart = line.trimStart()
            if (trimmedStart.isEmpty()) continue
            if (trimmedStart.startsWith("#HttpOnly_", ignoreCase = true)) {
                line = trimmedStart.substring("#HttpOnly_".length)
            } else if (trimmedStart.startsWith("#")) {
                continue
            }
            val cols = line.split('\t')
            if (cols.size < 7) continue
            val c0 = sanitizeField(cols[0])
            val c1 = sanitizeField(cols[1]).ifEmpty { "TRUE" }
            val c2 = sanitizeField(cols[2]).ifEmpty { "/" }
            val c3 = sanitizeField(cols[3]).ifEmpty { "TRUE" }
            val c4 = sanitizeField(cols[4]).ifEmpty { "0" }
            val c5 = sanitizeField(cols[5])
            val c6 = sanitizeField(cols[6])
            if (c0.isEmpty() || c5.isEmpty() || c6.isEmpty()) continue
            entries += CookieEntry(c0, c1, c2, c3, c4, c5, c6)
        }
        return entries
    }

    /** 检查 Cookie 头字符串（如 CookieManager.getCookie 返回值）是否真的包含非空 auth_token */
    fun hasXAuthToken(cookieHeader: String?): Boolean {
        if (cookieHeader.isNullOrBlank()) return false
        for (part in cookieHeader.split(';')) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val name = sanitizeField(part.substring(0, idx))
            val value = sanitizeField(part.substring(idx + 1))
            if (name == "auth_token" && value.isNotEmpty()) return true
        }
        return false
    }

    /**
     * 按 `(domain.lowercase(), path, name)` 与已有加密存储合并后严格 Fail-Closed 落盘：
     * - 保留其他站点既有 Cookie，避免全量覆写丢失；
     * - 若本次新写入不包含 X/Twitter 的 `auth_token`，绝不删除或覆盖已有 `.x.com`/`.twitter.com` 的 `auth_token` 与 `ct0`；
     * - 密钥不可用或加密失败时严禁回退明文 `cookies.txt` 或删除已有 `cookies.enc`，直接抛出 [IOException]。
     */
    private fun mergeAndWriteAtomically(
        context: Context,
        incoming: List<CookieEntry>,
        headerComment: String
    ) {
        synchronized(lock) {
            val existingText = when (val r = readContentResultLocked(context)) {
                is ReadOutcome.Ok -> r.content
                ReadOutcome.TransientError ->
                    throw IOException("Cookie 加密存储暂时不可用，拒绝覆盖已有登录态")
            }
            val existing = parseNetscapeEntries(existingText)
            val merged = LinkedHashMap<Triple<String, String, String>, CookieEntry>()
            for (entry in existing) {
                merged[entry.mergeKey()] = entry
            }

            val incomingHasXAuthToken = incoming.any {
                LinkParser.isOfficialXOrTwitterHost(it.domain) && it.name == "auth_token" && it.value.isNotEmpty()
            }
            val existingHasXAuthToken = merged.values.any {
                LinkParser.isOfficialXOrTwitterHost(it.domain) && it.name == "auth_token" && it.value.isNotEmpty()
            }

            for (entry in incoming) {
                val key = entry.mergeKey()
                if (!incomingHasXAuthToken &&
                    LinkParser.isOfficialXOrTwitterHost(entry.domain) &&
                    (entry.name == "auth_token" || entry.name == "ct0") &&
                    (existingHasXAuthToken || merged.containsKey(key))
                ) {
                    continue
                }
                merged[key] = entry
            }

            val sb = StringBuilder("# Netscape HTTP Cookie File\n")
            sb.append("# ").append(headerComment).append("\n\n")
            for (entry in merged.values) {
                sb.append(entry.toNetscapeLine()).append('\n')
            }

            val key = resolveKey()
                ?: throw IOException("Cookie 加密存储不可用，拒绝明文落盘")
            if (!writeEncryptedAtomicallyLocked(context, sb.toString(), key)) {
                throw IOException("Cookie 加密落盘失败")
            }
            cachedSummary = null
            cachedXAuth = null
        }
    }

    private sealed class ReadOutcome {
        data class Ok(val content: String?) : ReadOutcome()
        data object TransientError : ReadOutcome()
    }

    private fun readContentLocked(context: Context): String? =
        (readContentResultLocked(context) as? ReadOutcome.Ok)?.content

    private fun readContentResultLocked(context: Context): ReadOutcome {
        val enc = encFile(context)
        if (enc.isFile && enc.length() > 0L) {
            val key = resolveKey() ?: return ReadOutcome.TransientError
            when (val primary = readEncryptedLocked(enc, key)) {
                is DecryptOutcome.Success -> {
                    if (!primary.usedAad) {
                        if (writeEncryptedAtomicallyLocked(context, primary.plain, key)) {
                            cachedSummary = null
                            cachedXAuth = null
                        }
                    }
                    return ReadOutcome.Ok(primary.plain)
                }
                is DecryptOutcome.TransientError -> {
                    // Keystore / Provider 瞬态异常：严禁删除 cookies.enc
                    return ReadOutcome.TransientError
                }
                is DecryptOutcome.Corrupted -> Unit
            }

            when (val legacyKeyOutcome = resolveLegacyVaultKey()) {
                is LegacyKeyOutcome.TransientError -> {
                    // 获取旧密钥遇到瞬态异常：立即中止，绝不删除 cookies.enc
                    return ReadOutcome.TransientError
                }
                is LegacyKeyOutcome.Found -> {
                    when (val legacy = readEncryptedLocked(enc, legacyKeyOutcome.key)) {
                        is DecryptOutcome.Success -> {
                            if (writeEncryptedAtomicallyLocked(context, legacy.plain, key)) {
                                cachedSummary = null
                                cachedXAuth = null
                            }
                            return ReadOutcome.Ok(legacy.plain)
                        }
                        is DecryptOutcome.TransientError -> {
                            // 旧密钥解密出现瞬态异常：严禁删除 cookies.enc
                            return ReadOutcome.TransientError
                        }
                        is DecryptOutcome.Corrupted -> Unit
                    }
                }
                is LegacyKeyOutcome.Absent -> Unit
            }

            // 密钥正常获取且确认为密文损坏/格式非法/认证标签校验失败，才删除无法恢复的旧文件
            runCatching { enc.delete() }
            cachedSummary = null
            cachedXAuth = null
            return ReadOutcome.Ok(null)
        }

        val plain = file(context)
        if (plain.isFile && plain.length() > 0L) {
            val content = runCatching { plain.readText() }.getOrNull() ?: return ReadOutcome.TransientError
            // 首次读取旧明文 cookies.txt：若密钥可用则自动迁移为 cookies.enc 并删除旧明文
            val key = resolveKey()
            if (key != null && writeEncryptedAtomicallyLocked(context, content, key)) {
                cachedSummary = null
                cachedXAuth = null
            }
            return ReadOutcome.Ok(content)
        }
        return ReadOutcome.Ok(null)
    }

    /**
     * 按需解密写出临时 Netscape cookie 文件并在 [block] 返回或抛异常后立即删除，
     * 避免长期在磁盘保留明文 `cookies.txt`。
     */
    fun <T> withTempCookieFile(context: Context, block: (File?) -> T): T {
        val content = synchronized(lock) { readContentLocked(context) }
        if (content.isNullOrBlank()) return block(null)
        val tmp = File(tempDir(context), "ytdlp_${System.nanoTime()}_${Thread.currentThread().id}.txt")
        return try {
            tmp.createNewFile()
            tmp.setReadable(false, false)
            tmp.setReadable(true, true)
            tmp.setWritable(false, false)
            tmp.setWritable(true, true)
            tmp.writeText(content)
            block(tmp)
        } finally {
            runCatching { tmp.delete() }
        }
    }

    /**
     * 把 api.x.com / api.twitter.com 这类子域统一收敛到主域。
     *
     * 之前是直接 `"." + host`，结果 api.x.com 的 cookie 被写成 `.api.x.com`，
     * yt-dlp 请求 x.com 时匹配不上，同一个 cookie 还会以两个 domain 各存一份。
     */
    private fun normalizeDomain(host: String): String {
        val h = sanitizeField(host).lowercase(Locale.ROOT)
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

        val seen = HashSet<String>()
        val domains = mutableSetOf<String>()
        val entries = ArrayList<CookieEntry>()
        var hasAuth = false

        for (u in urls) {
            val raw = runCatching { cm.getCookie(u) }.getOrNull()
            if (raw.isNullOrBlank()) continue

            val host = runCatching { URI(u).host }.getOrNull() ?: continue
            val domain = sanitizeField(normalizeDomain(host))
            if (domain.isEmpty()) continue
            domains += domain

            for (part in raw.split(";")) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                val name = sanitizeField(part.substring(0, idx))
                val value = sanitizeField(part.substring(idx + 1))
                if (name.isEmpty() || value.isEmpty()) continue
                if (!seen.add("$domain|$name")) continue

                val expiry = (System.currentTimeMillis() / 1000L + 365L * 24 * 3600).toString()
                entries += CookieEntry(
                    domain = domain,
                    includeSubdomains = "TRUE",
                    path = "/",
                    secure = "TRUE",
                    expiry = expiry,
                    name = name,
                    value = value
                )
                if (name == "auth_token") hasAuth = true
            }
        }

        if (entries.isEmpty()) return ExportResult(0, false, emptySet())

        mergeAndWriteAtomically(context, entries, "exported by VidSave")
        return ExportResult(entries.size, hasAuth, domains)
    }

    /**
     * 手动粘贴。接受两种输入：
     *  1) 浏览器里复制的 "name=value; name2=value2" 串
     *  2) 已经是 Netscape 格式的多行文本
     */
    fun importFromText(context: Context, text: String, defaultDomain: String = ".x.com"): ExportResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ExportResult(0, false, emptySet())
        val safeDefaultDomain = sanitizeField(defaultDomain).ifEmpty { ".x.com" }

        if (trimmed.startsWith("#") || trimmed.contains("\t")) {
            val entries = parseNetscapeEntries(trimmed)
            if (entries.isEmpty()) return ExportResult(0, false, emptySet())
            val domains = entries.mapTo(mutableSetOf()) { it.domain }
            val hasAuth = entries.any { it.name == "auth_token" }
            mergeAndWriteAtomically(context, entries, "imported by VidSave")
            return ExportResult(entries.size, hasAuth, domains.ifEmpty { setOf(safeDefaultDomain) })
        }

        val entries = ArrayList<CookieEntry>()
        var hasAuth = false
        val expiry = (System.currentTimeMillis() / 1000L + 365L * 24 * 3600).toString()

        for (part in trimmed.split(";", "\n")) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val name = sanitizeField(part.substring(0, idx))
            val value = sanitizeField(part.substring(idx + 1))
            if (name.isEmpty() || value.isEmpty()) continue
            if (name.contains(' ')) continue

            entries += CookieEntry(
                domain = safeDefaultDomain,
                includeSubdomains = "TRUE",
                path = "/",
                secure = "TRUE",
                expiry = expiry,
                name = name,
                value = value
            )
            if (name == "auth_token") hasAuth = true
        }

        if (entries.isEmpty()) return ExportResult(0, false, emptySet())
        mergeAndWriteAtomically(context, entries, "imported by VidSave")
        return ExportResult(entries.size, hasAuth, setOf(safeDefaultDomain))
    }

    fun clear(context: Context) {
        synchronized(lock) {
            cachedSummary = null
            cachedXAuth = null
            runCatching { file(context).delete() }
            runCatching { encFile(context).delete() }
            runCatching { tempDir(context).deleteRecursively() }
        }
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies {
                runCatching { cm.flush() }
            }
        }
    }

    @Volatile
    private var cachedSummary: Pair<String, String>? = null

    private fun fileCacheKeyLocked(context: Context): String? {
        val f = activeStorageFileLocked(context) ?: return null
        return "${f.absolutePath}|${f.lastModified()}|${f.length()}"
    }

    fun summary(context: Context): String = synchronized(lock) {
        val key = fileCacheKeyLocked(context)
        if (key == null) {
            cachedSummary = null
            return "未导入"
        }
        cachedSummary?.let { if (it.first == key) return it.second }

        val content = readContentLocked(context)
        if (content.isNullOrBlank()) {
            cachedSummary = null
            return "未导入"
        }
        val entries = parseNetscapeEntries(content)
        val n = entries.size
        val hasAuth = entries.any { it.name == "auth_token" && it.value.isNotEmpty() }
        val hasCt0 = entries.any { it.name == "ct0" && it.value.isNotEmpty() }

        // X 的接口要 auth_token + ct0 配对，缺 ct0 会 403
        val result = when {
            hasAuth && hasCt0 -> "$n 条 · 完整"
            hasAuth -> "$n 条 · 缺 ct0"
            else -> "$n 条 · 无登录"
        }
        cachedSummary = (fileCacheKeyLocked(context) ?: key) to result
        result
    }

    data class XAuth(
        val authToken: String,
        val ct0: String,
        val cookieHeader: String
    )

    @Volatile
    private var cachedXAuth: Pair<String, XAuth?>? = null

    /** 从加密/兼容存储读取 X 登录态（auth_token + ct0），按文件时间戳缓存 */
    fun readXAuth(context: Context): XAuth? = synchronized(lock) {
        val key = fileCacheKeyLocked(context)
        if (key == null) {
            cachedXAuth = null
            return null
        }
        cachedXAuth?.let { if (it.first == key) return it.second }

        val content = readContentLocked(context)
        if (content.isNullOrBlank()) {
            cachedXAuth = null
            return null
        }
        var xAuthToken: String? = null
        var xCt0: String? = null
        var fallbackAuthToken: String? = null
        var fallbackCt0: String? = null
        val xPairs = LinkedHashMap<String, String>()
        val fallbackPairs = LinkedHashMap<String, String>()
        for (entry in parseNetscapeEntries(content)) {
            val rawDomain = entry.domain
            val parsedHost = if (rawDomain.contains("://")) {
                runCatching { URI(rawDomain).host }.getOrNull().orEmpty()
            } else {
                rawDomain
            }
            if (!LinkParser.isOfficialXOrTwitterHost(parsedHost)) continue
            val normalizedHost = parsedHost.trim().trimStart('.').trimEnd('.').lowercase(Locale.ROOT)
            val isXDomain = normalizedHost == "x.com" || normalizedHost.endsWith(".x.com")
            if (isXDomain) {
                xPairs[entry.name] = entry.value
                if (entry.name == "auth_token") xAuthToken = entry.value
                if (entry.name == "ct0") xCt0 = entry.value
            } else {
                fallbackPairs[entry.name] = entry.value
                if (entry.name == "auth_token") fallbackAuthToken = entry.value
                if (entry.name == "ct0") fallbackCt0 = entry.value
            }
        }
        val res = when {
            !xAuthToken.isNullOrBlank() && !xCt0.isNullOrBlank() ->
                XAuth(xAuthToken, xCt0, xPairs.entries.joinToString("; ") { "${it.key}=${it.value}" })
            !fallbackAuthToken.isNullOrBlank() && !fallbackCt0.isNullOrBlank() ->
                XAuth(fallbackAuthToken, fallbackCt0, fallbackPairs.entries.joinToString("; ") { "${it.key}=${it.value}" })
            else -> null
        }
        cachedXAuth = (fileCacheKeyLocked(context) ?: key) to res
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
