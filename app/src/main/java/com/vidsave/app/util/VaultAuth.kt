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
 * 4.4.7 起支持失败次数退避冷却：连续输错 5 次冷却 30 秒，10 次冷却 5 分钟，截止时间戳持久化。
 */
object VaultAuth {

    private const val PREF = "vidsave_vault_auth"
    private const val K_SALT = "salt"
    private const val K_HASH = "hash"
    private const val K_KDF_ALG = "kdf_alg"
    private const val K_LEGACY_SALT = "decoy_salt"
    private const val K_LEGACY_HASH = "decoy_hash"
    private const val K_FAILS = "fails"
    private const val K_COOLDOWN_UNTIL = "cooldown_until"
    private const val K_COOLDOWN_UNTIL_ELAPSED = "cooldown_until_elapsed"
    private const val K_COOLDOWN_BOOT_COUNT = "cooldown_boot_count"
    private const val K_CONFIGURED = "configured"
    private const val KDF_SHA256 = "PBKDF2WithHmacSHA256"
    private const val KDF_SHA1 = "PBKDF2WithHmacSHA1"
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val SALT_LEN = 16

    private const val COOLDOWN_TIER1_FAILS = 5
    private const val COOLDOWN_TIER1_MS = 30_000L
    private const val COOLDOWN_TIER2_FAILS = 10
    private const val COOLDOWN_TIER2_MS = 5 * 60_000L

    private val authLock = Any()

    @Volatile
    private var legacyKeysCleaned = false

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

    private fun defaultKdfAlgorithm(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) KDF_SHA256 else KDF_SHA1

    private fun prefs(c: Context): SharedPreferences {
        val p = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (!legacyKeysCleaned) {
            legacyKeysCleaned = true
            if (p.contains(K_LEGACY_SALT) || p.contains(K_LEGACY_HASH)) {
                p.edit()
                    .remove(K_LEGACY_SALT)
                    .remove(K_LEGACY_HASH)
                    .apply()
            }
        }
        return p
    }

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

    /** 纯指纹初始化 */
    fun markConfigured(context: Context) {
        prefs(context).edit().putBoolean(K_CONFIGURED, true).apply()
    }

    fun setPassword(context: Context, password: String) = synchronized(authLock) {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val alg = defaultKdfAlgorithm()
        val hash = derive(password, salt, alg)
        prefs(context).edit()
            .putString(K_SALT, b64(salt))
            .putString(K_HASH, b64(hash))
            .putString(K_KDF_ALG, alg)
            .putBoolean(K_CONFIGURED, true)
            .putInt(K_FAILS, 0)
            .remove(K_COOLDOWN_UNTIL)
            .remove(K_COOLDOWN_UNTIL_ELAPSED)
            .remove(K_COOLDOWN_BOOT_COUNT)
            .apply()
    }

    /** 当前剩余冷却时间（毫秒）；未处于冷却期返回 0L（基于单调时钟 + 重启检测，并钳制上限 <= COOLDOWN_TIER2_MS） */
    fun cooldownRemainingMs(context: Context): Long = synchronized(authLock) {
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
                if (rem > 0L) {
                    return@synchronized rem.coerceAtMost(COOLDOWN_TIER2_MS)
                }
                p.edit()
                    .remove(K_COOLDOWN_UNTIL_ELAPSED)
                    .remove(K_COOLDOWN_UNTIL)
                    .remove(K_COOLDOWN_BOOT_COUNT)
                    .apply()
                return@synchronized 0L
            }
            // 重启后禁止回退信任可篡改壁钟：按当前失败档位重新锚定单调时钟冷却期
            val fails = p.getInt(K_FAILS, 0)
            val tierMs = when {
                fails >= COOLDOWN_TIER2_FAILS -> COOLDOWN_TIER2_MS
                fails >= COOLDOWN_TIER1_FAILS -> COOLDOWN_TIER1_MS
                else -> 0L
            }
            if (tierMs > 0L) {
                val newUntil = nowElapsed + tierMs
                p.edit()
                    .putLong(K_COOLDOWN_UNTIL_ELAPSED, newUntil)
                    .putInt(K_COOLDOWN_BOOT_COUNT, currentBoot)
                    .putLong(K_COOLDOWN_UNTIL, clockMs() + tierMs)
                    .commit()
                return@synchronized tierMs
            }
        }
        if (untilWall <= 0L) return@synchronized 0L
        val rem = untilWall - clockMs()
        if (rem > 0L) {
            rem.coerceAtMost(COOLDOWN_TIER2_MS)
        } else {
            p.edit().remove(K_COOLDOWN_UNTIL).apply()
            0L
        }
    }

    fun clearFailures(context: Context) {
        synchronized(authLock) {
            clearFailures(prefs(context))
        }
    }

    private fun clearFailures(p: SharedPreferences) {
        synchronized(authLock) {
            p.edit()
                .putInt(K_FAILS, 0)
                .remove(K_COOLDOWN_UNTIL)
                .remove(K_COOLDOWN_UNTIL_ELAPSED)
                .remove(K_COOLDOWN_BOOT_COUNT)
                .apply()
        }
    }

    private fun recordFailure(context: Context, p: SharedPreferences) {
        synchronized(authLock) {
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
            editor.commit()
        }
    }

    private fun matchesStoredHash(
        p: SharedPreferences,
        password: String,
        saltKey: String,
        hashKey: String,
        algorithm: String
    ): Boolean {
        val salt = p.getString(saltKey, null)?.let { decode(it) } ?: return false
        val stored = p.getString(hashKey, null)?.let { decode(it) } ?: return false
        return constantTimeEquals(stored, derive(password, salt, algorithm))
    }

    fun verify(context: Context, password: String): Boolean = synchronized(authLock) {
        if (cooldownRemainingMs(context) > 0L) return@synchronized false
        val p = prefs(context)
        if (!p.contains(K_SALT) || !p.contains(K_HASH)) return@synchronized false

        val storedAlg = p.getString(K_KDF_ALG, null)
            ?.takeIf { it == KDF_SHA256 || it == KDF_SHA1 }
        val defaultAlg = defaultKdfAlgorithm()
        var ok: Boolean
        var shouldMigrateToSha256 = false

        if (storedAlg != null) {
            ok = matchesStoredHash(p, password, K_SALT, K_HASH, storedAlg)
            if (ok && storedAlg == KDF_SHA1 && defaultAlg == KDF_SHA256) {
                shouldMigrateToSha256 = true
            }
        } else {
            ok = matchesStoredHash(p, password, K_SALT, K_HASH, defaultAlg)
            if (ok) {
                p.edit().putString(K_KDF_ALG, defaultAlg).apply()
            } else if (defaultAlg == KDF_SHA256) {
                ok = matchesStoredHash(p, password, K_SALT, K_HASH, KDF_SHA1)
                if (ok) {
                    shouldMigrateToSha256 = true
                }
            }
        }

        if (ok) {
            if (shouldMigrateToSha256) {
                val newSalt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
                val newHash = derive(password, newSalt, KDF_SHA256)
                p.edit()
                    .putString(K_SALT, b64(newSalt))
                    .putString(K_HASH, b64(newHash))
                    .putString(K_KDF_ALG, KDF_SHA256)
                    .putInt(K_FAILS, 0)
                    .remove(K_COOLDOWN_UNTIL)
                    .remove(K_COOLDOWN_UNTIL_ELAPSED)
                    .remove(K_COOLDOWN_BOOT_COUNT)
                    .commit()
            } else {
                clearFailures(p)
            }
        } else {
            recordFailure(context, p)
        }
        ok
    }

    /** 校验是否与真实密码相同（同样受失败计数与冷却期限制） */
    fun isRealPassword(context: Context, password: String): Boolean = verify(context, password)

    fun failCount(context: Context): Int = prefs(context).getInt(K_FAILS, 0)

    /** 忘记密码时只能重来：清门禁 + 删密钥 + 清空私密空间 */
    fun reset(context: Context) {
        synchronized(authLock) {
            prefs(context).edit()
                .remove(K_KDF_ALG)
                .remove(K_LEGACY_SALT)
                .remove(K_LEGACY_HASH)
                .clear()
                .apply()
        }
    }

    private fun derive(
        password: String,
        salt: ByteArray,
        algorithm: String = defaultKdfAlgorithm()
    ): ByteArray {
        val chars = password.toCharArray()
        val spec = PBEKeySpec(chars, salt, ITERATIONS, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance(algorithm).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            java.util.Arrays.fill(chars, '\u0000')
        }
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
