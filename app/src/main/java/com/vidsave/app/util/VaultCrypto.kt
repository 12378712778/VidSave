package com.vidsave.app.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 私密空间的加解密。
 *
 * 密钥由 Android Keystore 生成并保管，永远不出安全容器。
 * 文件布局：[1 字节 IV 长度][IV][AES-256-GCM 密文 + 16 字节 tag]
 *
 * 这里刻意**不用** CipherInputStream / CipherOutputStream：
 * 它们内部缓冲区只有 512 字节，每次 update 还会新分配数组，
 * 解一个 20MB 视频要跑四万多次，在手机上就是几十秒的卡死。
 * 改成自己拿 256KB 缓冲 + 复用输出数组循环调 cipher.update，零循环内分配。
 */
object VaultCrypto {

    private const val TAG = "VidSave"
    private const val KEY_ALIAS = "vidsave_vault_v1"
    private const val COOKIE_KEY_ALIAS = "vidsave_cookie_v1"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val BUF = 256 * 1024

    private class CryptoBuffers {
        val inBuf = ByteArray(BUF)
        var outBuf = ByteArray(BUF + 64)
    }

    private val THREAD_BUFFERS = object : ThreadLocal<CryptoBuffers>() {
        override fun initialValue(): CryptoBuffers = CryptoBuffers()
    }

    @Volatile
    private var cachedKey: SecretKey? = null
    private val keyLock = Any()

    @Volatile
    private var cachedCookieKey: SecretKey? = null
    private val cookieKeyLock = Any()

    fun isAvailable(): Boolean = runCatching { obtainKey() }.isSuccess

    private fun loadOrCreateKey(alias: String): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null) return existing

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return gen.generateKey()
    }

    /** 供 [VaultChunked] 复用同一把 Keystore 密钥（内存缓存，避免每块都走 Binder IPC） */
    internal fun obtainKey(): SecretKey {
        cachedKey?.let { return it }
        synchronized(keyLock) {
            cachedKey?.let { return it }
            return loadOrCreateKey(KEY_ALIAS).also { cachedKey = it }
        }
    }

    /** 供 [CookieStore] 使用的独立 Keystore 密钥，与保险箱 KEK 解耦，清空保险箱时不会销毁 */
    internal fun obtainCookieKey(): SecretKey {
        cachedCookieKey?.let { return it }
        synchronized(cookieKeyLock) {
            cachedCookieKey?.let { return it }
            return loadOrCreateKey(COOKIE_KEY_ALIAS).also { cachedCookieKey = it }
        }
    }

    /**
     * 仅查询已存在的旧保险箱 KEK（不自动新建），供 [CookieStore] 迁移旧版 cookies.enc 使用。
     *
     * 仅在 Keystore 确认不存在该别名时返回 `null`；Keystore 瞬态/I/O/权限异常直接向上抛出，
     * 避免调用方将瞬态错误误判为“无旧密钥”而误删旧库。
     */
    internal fun obtainExistingVaultKey(): SecretKey? {
        cachedKey?.let { return it }
        return synchronized(keyLock) {
            cachedKey?.let { return@synchronized it }
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!ks.containsAlias(KEY_ALIAS)) return@synchronized null
            val entry = ks.getEntry(KEY_ALIAS, null)
            (entry as? KeyStore.SecretKeyEntry)?.secretKey?.also { cachedKey = it }
        }
    }

    private class DecryptCancelledException : RuntimeException()

    /**
     * 解密（VSE1 原子落盘）。
     *
     * 先解密到同目录 `.tmp` 临时文件，待 `cipher.doFinal()` GCM 验签完全通过后再原子
     * `renameTo` 到目标文件；任何验签失败、异常或取消均删除临时文件，绝不留下未验签明文。
     */
    fun decrypt(
        src: File,
        dst: File,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (!src.isFile || src.length() < 3 || isCancelled()) {
            runCatching { dst.delete() }
            return false
        }
        val parent = dst.parentFile
        parent?.mkdirs()
        val tmp = File(parent, "${dst.name}.${System.nanoTime()}.tmp")

        return try {
            FileInputStream(src).use { fis ->
                if (isCancelled()) throw DecryptCancelledException()
                val lenByte = fis.read()
                require(lenByte in 1..32) { "bad iv length byte: $lenByte" }

                val iv = ByteArray(lenByte)
                readFully(fis, iv)

                val cipher = Cipher.getInstance(TRANSFORM)
                cipher.init(Cipher.DECRYPT_MODE, obtainKey(), GCMParameterSpec(TAG_BITS, iv))

                FileOutputStream(tmp).use { raw ->
                    val out = raw.buffered(BUF)
                    pump(fis, out, cipher, isCancelled)
                }
            }
            if (isCancelled()) throw DecryptCancelledException()
            if (tmp.length() == 0L) throw IllegalStateException("empty output")
            if (!FormatUtil.atomicMove(tmp, dst)) {
                throw IllegalStateException("atomic rename failed: ${tmp.name} -> ${dst.name}")
            }
            true
        } catch (_: DecryptCancelledException) {
            runCatching { tmp.delete() }
            runCatching { dst.delete() }
            false
        } catch (e: Throwable) {
            Log.e(TAG, "decrypt failed: ${src.name}", e)
            runCatching { tmp.delete() }
            runCatching { dst.delete() }
            false
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    /** 大块循环 + ThreadLocal 复用输入输出缓冲，最后 doFinal 把 GCM tag 收尾 */
    private fun pump(
        input: InputStream,
        out: OutputStream,
        cipher: Cipher,
        isCancelled: () -> Boolean = { false }
    ) {
        val bufs = THREAD_BUFFERS.get()!!
        val inBuf = bufs.inBuf
        val need = maxOf(BUF + 32, cipher.getOutputSize(BUF) + 32)
        if (bufs.outBuf.size < need) bufs.outBuf = ByteArray(need)
        val outBuf = bufs.outBuf
        try {
            while (true) {
                if (isCancelled()) throw DecryptCancelledException()
                val n = input.read(inBuf)
                if (n < 0) break
                if (n == 0) continue
                val produced = cipher.update(inBuf, 0, n, outBuf, 0)
                if (produced > 0) out.write(outBuf, 0, produced)
            }
            if (isCancelled()) throw DecryptCancelledException()
            val tailLen = cipher.doFinal(outBuf, 0)
            if (tailLen > 0) out.write(outBuf, 0, tailLen)
            out.flush()
        } finally {
            inBuf.fill(0)
            outBuf.fill(0)
        }
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var read = 0
        while (read < target.size) {
            val n = input.read(target, read, target.size - read)
            require(n > 0) { "unexpected end of stream" }
            read += n
        }
    }

    /** 删掉 Keystore 里的密钥 —— 之前加密的文件全部作废 */
    fun destroyKey(): Boolean = runCatching {
        synchronized(keyLock) {
            cachedKey = null
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)
        }
        true
    }.getOrDefault(false)
}
