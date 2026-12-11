package com.vidsave.app.util

import android.content.Context
import android.os.Build
import android.util.Base64
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 私密空间的门禁：密码只用来拦 UI 入口。
 *
 * 不存密码明文，只留 PBKDF2 的 salt 和派生值，校验用恒定时间比较。
 * 3.6.0 起支持可选「伪装密码（诱饵空间）」：输伪装密码进入完全空白的诱饵界面，不暴露真实视频。
 */
object VaultAuth {

    private const val PREF = "vidsave_vault_auth"
    private const val K_SALT = "salt"
    private const val K_HASH = "hash"
    private const val K_DECOY_SALT = "decoy_salt"
    private const val K_DECOY_HASH = "decoy_hash"
    private const val K_FAILS = "fails"
    private const val K_CONFIGURED = "configured"
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val SALT_LEN = 16

    const val RESULT_FAIL = 0
    const val RESULT_REAL = 1
    const val RESULT_DECOY = 2

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /**
     * 是否已经初始化过。
     * 指纹模式只置 [K_CONFIGURED]，不设密码；老版本装过密码的依然算已初始化。
     */
    fun isConfigured(context: Context): Boolean {
        val p = prefs(context)
        return p.getBoolean(K_CONFIGURED, false) || (p.contains(K_SALT) && p.contains(K_HASH))
    }

    /** 有没有设过备用密码（纯指纹模式返回 false） */
    fun hasPassword(context: Context): Boolean = prefs(context).contains(K_HASH)

    /** 有没有设过伪装密码 */
    fun hasDecoyPassword(context: Context): Boolean = prefs(context).contains(K_DECOY_HASH)

    /** 纯指纹初始化 */
    fun markConfigured(context: Context) {
        prefs(context).edit().putBoolean(K_CONFIGURED, true).apply()
    }

    fun setPassword(context: Context, password: String) {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val hash = derive(password, salt)
        prefs(context).edit()
            .putString(K_SALT, b64(salt))
            .putString(K_HASH, b64(hash))
            .putBoolean(K_CONFIGURED, true)
            .putInt(K_FAILS, 0)
            .apply()
    }

    fun setDecoyPassword(context: Context, password: String) {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val hash = derive(password, salt)
        prefs(context).edit()
            .putString(K_DECOY_SALT, b64(salt))
            .putString(K_DECOY_HASH, b64(hash))
            .apply()
    }

    fun clearDecoyPassword(context: Context) {
        prefs(context).edit()
            .remove(K_DECOY_SALT)
            .remove(K_DECOY_HASH)
            .apply()
    }

    fun verify(context: Context, password: String): Boolean {
        val p = prefs(context)
        val salt = p.getString(K_SALT, null)?.let { decode(it) } ?: return false
        val stored = p.getString(K_HASH, null)?.let { decode(it) } ?: return false

        val actual = derive(password, salt)
        val ok = constantTimeEquals(stored, actual)

        p.edit().putInt(K_FAILS, if (ok) 0 else p.getInt(K_FAILS, 0) + 1).apply()
        return ok
    }

    fun verifyDecoy(context: Context, password: String): Boolean {
        val p = prefs(context)
        val salt = p.getString(K_DECOY_SALT, null)?.let { decode(it) } ?: return false
        val stored = p.getString(K_DECOY_HASH, null)?.let { decode(it) } ?: return false
        val actual = derive(password, salt)
        return constantTimeEquals(stored, actual)
    }

    /**
     * 综合验证：先比对真实密码，不中再比对伪装密码；两者都不中才记一次错误计数。
     */
    fun verifyMode(context: Context, password: String): Int {
        val p = prefs(context)
        val realSalt = p.getString(K_SALT, null)?.let { decode(it) }
        val realHash = p.getString(K_HASH, null)?.let { decode(it) }
        if (realSalt != null && realHash != null) {
            if (constantTimeEquals(realHash, derive(password, realSalt))) {
                p.edit().putInt(K_FAILS, 0).apply()
                return RESULT_REAL
            }
        }

        if (verifyDecoy(context, password)) {
            p.edit().putInt(K_FAILS, 0).apply()
            return RESULT_DECOY
        }

        p.edit().putInt(K_FAILS, p.getInt(K_FAILS, 0) + 1).apply()
        return RESULT_FAIL
    }

    fun failCount(context: Context): Int = prefs(context).getInt(K_FAILS, 0)

    /** 忘记密码时只能重来：清门禁 + 删密钥 + 清空私密空间 */
    fun reset(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun derive(password: String, salt: ByteArray): ByteArray {
        val algorithm =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) "PBKDF2WithHmacSHA256"
            else "PBKDF2WithHmacSHA1"
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return SecretKeyFactory.getInstance(algorithm).generateSecret(spec).encoded
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

    private fun decode(s: String) = Base64.decode(s, Base64.NO_WRAP)

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    /** 密码强度提示，只做最低限度拦截 */
    fun checkStrength(password: String): String? = when {
        password.length < 4 -> "太短了，至少 4 位"
        password.length > 64 -> "太长了"
        else -> null
    }
}
