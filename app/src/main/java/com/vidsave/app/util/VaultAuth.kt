package com.vidsave.app.util

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 私密空间的门禁：密码只用来拦 UI 入口。
 *
 * 不存密码明文，只留 PBKDF2 的 salt 和派生值，校验用恒定时间比较。
 * 3.6.0 起支持可选「伪装密码（诱饵空间）」：输伪装密码进入完全空白的诱饵界面，不暴露真实视频。
 * 4.4.7 起支持失败次数退避冷却：连续输错 5 次冷却 30 秒，10 次冷却 5 分钟，截止时间戳持久化。
 */
object VaultAuth {

    private const val PREF = "vidsave_vault_auth"
    private const val K_SALT = "salt"
    private const val K_HASH = "hash"
    private const val K_DECOY_SALT = "decoy_salt"
    private const val K_DECOY_HASH = "decoy_hash"
    private const val K_FAILS = "fails"
    private const val K_COOLDOWN_UNTIL = "cooldown_until"
    private const val K_COOLDOWN_UNTIL_ELAPSED = "cooldown_until_elapsed"
    private const val K_COOLDOWN_BOOT_COUNT = "cooldown_boot_count"
    private const val K_CONFIGURED = "configured"
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val SALT_LEN = 16

    private const val COOLDOWN_TIER1_FAILS = 5
    private const val COOLDOWN_TIER1_MS = 30_000L
    private const val COOLDOWN_TIER2_FAILS = 10
    private const val COOLDOWN_TIER2_MS = 5 * 60_000L

    const val RESULT_FAIL = 0
    const val RESULT_REAL = 1
    const val RESULT_DECOY = 2

    /** 仅测试注入时钟用；生产环境恒为 System.currentTimeMillis() */
    @Volatile
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    /** 仅测试注入单调时钟用；生产环境恒为 SystemClock.elapsedRealtime() */
    @Volatile
    internal var elapsedMs: () -> Long = { SystemClock.elapsedRealtime() }

    /** 仅测试注入重启计数用；生产环境读取 Settings.Global.BOOT_COUNT */
    @Volatile
    internal var bootCountProvider: (Context) -> Int = { ctx ->
        runCatching {
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
    }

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
            .remove(K_COOLDOWN_UNTIL)
            .remove(K_COOLDOWN_UNTIL_ELAPSED)
            .remove(K_COOLDOWN_BOOT_COUNT)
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

    /** 当前剩余冷却时间（毫秒）；未处于冷却期返回 0L（基于单调时钟 + 重启检测，并钳制上限 <= COOLDOWN_TIER2_MS） */
    fun cooldownRemainingMs(context: Context): Long {
        val p = prefs(context)
        val untilElapsed = p.getLong(K_COOLDOWN_UNTIL_ELAPSED, 0L)
        val untilWall = p.getLong(K_COOLDOWN_UNTIL, 0L)
        if (untilElapsed > 0L) {
            val savedBoot = p.getInt(K_COOLDOWN_BOOT_COUNT, -1)
            val currentBoot = bootCountProvider(context)
            val nowElapsed = elapsedMs()
            val rebooted = (savedBoot >= 0 && currentBoot >= 0 && savedBoot != currentBoot) ||
                (untilElapsed - nowElapsed > COOLDOWN_TIER2_MS)
            if (!rebooted) {
                val rem = untilElapsed - nowElapsed
                return if (rem > 0L) rem.coerceAtMost(COOLDOWN_TIER2_MS) else 0L
            }
            if (untilWall <= 0L) return 0L
            val wallRem = untilWall - clockMs()
            return if (wallRem > 0L) wallRem.coerceAtMost(COOLDOWN_TIER2_MS) else 0L
        }
        if (untilWall <= 0L) return 0L
        val rem = untilWall - clockMs()
        return if (rem > 0L) rem.coerceAtMost(COOLDOWN_TIER2_MS) else 0L
    }

    private fun clearFailures(p: SharedPreferences) {
        p.edit()
            .putInt(K_FAILS, 0)
            .remove(K_COOLDOWN_UNTIL)
            .remove(K_COOLDOWN_UNTIL_ELAPSED)
            .remove(K_COOLDOWN_BOOT_COUNT)
            .apply()
    }

    private fun recordFailure(context: Context, p: SharedPreferences) {
        val fails = p.getInt(K_FAILS, 0) + 1
        val cooldownMs = when {
            fails >= COOLDOWN_TIER2_FAILS -> COOLDOWN_TIER2_MS
            fails >= COOLDOWN_TIER1_FAILS -> COOLDOWN_TIER1_MS
            else -> 0L
        }
        val editor = p.edit().putInt(K_FAILS, fails)
        if (cooldownMs > 0L) {
            editor.putLong(K_COOLDOWN_UNTIL_ELAPSED, elapsedMs() + cooldownMs)
            editor.putInt(K_COOLDOWN_BOOT_COUNT, bootCountProvider(context))
            editor.putLong(K_COOLDOWN_UNTIL, clockMs() + cooldownMs)
        }
        editor.apply()
    }

    fun verify(context: Context, password: String): Boolean {
        if (cooldownRemainingMs(context) > 0L) return false
        val p = prefs(context)
        val salt = p.getString(K_SALT, null)?.let { decode(it) } ?: return false
        val stored = p.getString(K_HASH, null)?.let { decode(it) } ?: return false

        val actual = derive(password, salt)
        val ok = constantTimeEquals(stored, actual)

        if (ok) {
            clearFailures(p)
        } else {
            recordFailure(context, p)
        }
        return ok
    }

    /** 校验是否与真实密码相同（同样受失败计数与冷却期限制，防止通过查重接口绕过退避） */
    fun isRealPassword(context: Context, password: String): Boolean {
        if (cooldownRemainingMs(context) > 0L) return false
        val p = prefs(context)
        val salt = p.getString(K_SALT, null)?.let { decode(it) } ?: return false
        val stored = p.getString(K_HASH, null)?.let { decode(it) } ?: return false
        val ok = constantTimeEquals(stored, derive(password, salt))
        if (ok) {
            clearFailures(p)
        } else {
            recordFailure(context, p)
        }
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
     * 综合验证：先检查退避冷却，再比对真实密码，不中再比对伪装密码；两者都不中才记一次错误计数。
     */
    fun verifyMode(context: Context, password: String): Int {
        if (cooldownRemainingMs(context) > 0L) return RESULT_FAIL
        val p = prefs(context)
        val realSalt = p.getString(K_SALT, null)?.let { decode(it) }
        val realHash = p.getString(K_HASH, null)?.let { decode(it) }
        if (realSalt != null && realHash != null) {
            if (constantTimeEquals(realHash, derive(password, realSalt))) {
                clearFailures(p)
                return RESULT_REAL
            }
        }

        if (verifyDecoy(context, password)) {
            clearFailures(p)
            return RESULT_DECOY
        }

        recordFailure(context, p)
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
