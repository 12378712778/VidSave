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
 * 改成自己拿 256KB 缓冲循环调 cipher.update，快两个数量级。
 */
object VaultCrypto {

    private const val TAG = "VidSave"
    private const val KEY_ALIAS = "vidsave_vault_v1"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val BUF = 256 * 1024

    fun isAvailable(): Boolean = runCatching { obtainKey() }.isSuccess

    /** 供 [VaultChunked] 复用同一把 Keystore 密钥 */
    internal fun obtainKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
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

    /** 加密。失败会清掉半成品 */
    fun encrypt(src: File, dst: File): Boolean {
        if (!src.isFile || src.length() == 0L) return false
        dst.parentFile?.mkdirs()

        return try {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, obtainKey())
            val iv = cipher.iv
            require(iv.size in 1..32) { "unexpected iv size ${iv.size}" }

            FileOutputStream(dst).use { raw ->
                val out = raw.buffered(BUF)
                out.write(iv.size)
                out.write(iv)

                FileInputStream(src).use { input ->
                    pump(input, out, cipher)
                }
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "encrypt failed: ${src.name}", e)
            runCatching { dst.delete() }
            false
        }
    }

    /** 解密。GCM 校验失败（被改过 / 密钥不对）会返回 false */
    fun decrypt(src: File, dst: File): Boolean {
        if (!src.isFile || src.length() < 3) return false
        dst.parentFile?.mkdirs()

        return try {
            FileInputStream(src).use { fis ->
                val lenByte = fis.read()
                require(lenByte in 1..32) { "bad iv length byte: $lenByte" }

                val iv = ByteArray(lenByte)
                readFully(fis, iv)

                val cipher = Cipher.getInstance(TRANSFORM)
                cipher.init(Cipher.DECRYPT_MODE, obtainKey(), GCMParameterSpec(TAG_BITS, iv))

                FileOutputStream(dst).use { raw ->
                    val out = raw.buffered(BUF)
                    pump(fis, out, cipher)
                }
            }
            if (dst.length() == 0L) throw IllegalStateException("empty output")
            true
        } catch (e: Throwable) {
            Log.e(TAG, "decrypt failed: ${src.name}", e)
            runCatching { dst.delete() }
            false
        }
    }

    /** 大块循环，最后 doFinal 把 GCM tag 收尾 */
    private fun pump(input: InputStream, out: OutputStream, cipher: Cipher) {
        val buf = ByteArray(BUF)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            val chunk = cipher.update(buf, 0, n)
            if (chunk != null && chunk.isNotEmpty()) out.write(chunk)
        }
        val tail = cipher.doFinal()
        if (tail != null && tail.isNotEmpty()) out.write(tail)
        out.flush()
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
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)
        true
    }.getOrDefault(false)
}
