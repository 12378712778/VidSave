package com.vidsave.app.util

import android.content.Context

/** 应用级小偏好 */
object Prefs {

    private const val NAME = "vidsave_prefs"
    private const val K_SAVE_TO_VAULT = "save_to_vault"
    private const val K_MIGRATED = "migrated_203"

    private fun p(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** 下载完成后是否直接落进私密空间。默认开 —— 这本来就是这个 app 的主要用途 */
    fun saveToVault(context: Context): Boolean = p(context).getBoolean(K_SAVE_TO_VAULT, true)

    fun setSaveToVault(context: Context, value: Boolean) {
        p(context).edit().putBoolean(K_SAVE_TO_VAULT, value).apply()
    }

    /**
     * 2.0.3 一次性迁移：这个版本起下载直接写进私密目录。
     * 老用户之前如果关过开关，升级后会被重新打开一次，免得又下到相册。
     */
    fun migrateToDirectVault(context: Context) {
        val p = p(context)
        if (p.getBoolean(K_MIGRATED, false)) return
        p.edit()
            .putBoolean(K_SAVE_TO_VAULT, true)
            .putBoolean(K_MIGRATED, true)
            .apply()
    }
}
