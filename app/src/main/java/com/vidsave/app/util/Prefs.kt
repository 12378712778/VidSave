package com.vidsave.app.util

import android.content.Context
import java.net.URI
import java.util.Locale

/** 应用级小偏好 */
object Prefs {

    private const val NAME = "vidsave_prefs"
    private const val PLAYBACK_POS_PREF = "vidsave_playback_pos"

    private const val K_SAVE_TO_VAULT = "save_to_vault"
    private const val K_MIGRATED = "migrated_203"
    private const val K_X_GRAPHQL_QUERY_ID = "x_graphql_query_id"
    private const val K_VAULT_PRIVACY_MASK = "vault_privacy_mask"
    private const val K_VAULT_SORT_MODE = "vault_sort_mode"
    private const val K_VAULT_SHOW_THUMBS = "vault_show_thumbs"
    private const val K_MAX_CONCURRENT = "max_concurrent_tasks"
    private const val K_QUALITY_PREF = "quality_pref"
    private const val K_PLAYER_SPEED = "player_speed"
    private const val K_PLAYER_AUTO_NEXT = "player_auto_next"
    internal const val K_BATTERY_OPT_PROMPTED = "battery_opt_prompted"

    const val SORT_TIME = "time"
    const val SORT_SIZE = "size"
    const val SORT_NAME = "name"

    const val QUALITY_BEST = "best"
    const val QUALITY_720 = "720"
    const val QUALITY_480 = "480"

    /**
     * TweetResultByRestId 的内置兜底 queryId。
     * X 的 queryId 会随前端发版轮换，真实最新值由 SniffActivity 拦截 `x.com/i/api/graphql/...`
     * 请求时自动写进 Prefs；这里只保证「从没打开过嗅探页」时也有一条可用值。
     */
    const val DEFAULT_X_GRAPHQL_QUERY_ID = "0hWvDhmW8YQ-S_ib3azIrw"

    private val X_GRAPHQL_RE = Regex("""/i/api/graphql/([A-Za-z0-9_\-]+)/TweetResultByRestId""")

    private fun p(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    private fun posPref(c: Context) = c.getSharedPreferences(PLAYBACK_POS_PREF, Context.MODE_PRIVATE)

    private fun isXOrTwitterHost(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull() ?: return false
        return host == "x.com" || host.endsWith(".x.com") ||
            host == "twitter.com" || host.endsWith(".twitter.com")
    }

    fun xGraphqlQueryId(context: Context): String =
        p(context).getString(K_X_GRAPHQL_QUERY_ID, DEFAULT_X_GRAPHQL_QUERY_ID)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_X_GRAPHQL_QUERY_ID

    /**
     * 从内置浏览器拦到的 X GraphQL 请求里自动学习最新 queryId。
     * 只认 x.com / twitter.com 的 `.../graphql/<queryId>/TweetResultByRestId`。
     */
    fun captureXGraphqlQueryId(context: Context, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        if (!isXOrTwitterHost(url)) return false
        val qid = X_GRAPHQL_RE.find(url)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return false
        if (qid == xGraphqlQueryId(context)) return false
        p(context).edit().putString(K_X_GRAPHQL_QUERY_ID, qid).apply()
        return true
    }

    /** 下载完成后是否直接落进私密空间。默认开 —— 这本来就是这个 app 的主要用途 */
    fun saveToVault(context: Context): Boolean = p(context).getBoolean(K_SAVE_TO_VAULT, true)

    fun setSaveToVault(context: Context, value: Boolean) {
        p(context).edit().putBoolean(K_SAVE_TO_VAULT, value).apply()
    }

    /** 是否开启防截屏保护（FLAG_SECURE：禁止截屏、录屏及多任务切后台模糊/黑屏），统一作用于私密空间、播放器与历史页，不依赖密码状态。默认关闭 */
    fun vaultPrivacyMask(context: Context): Boolean =
        p(context).getBoolean(K_VAULT_PRIVACY_MASK, false)

    fun setVaultPrivacyMask(context: Context, value: Boolean) {
        p(context).edit().putBoolean(K_VAULT_PRIVACY_MASK, value).apply()
    }

    /** 私密空间列表是否显示视频缩略图。默认关闭（只显示锁图标） */
    fun vaultShowThumbnails(context: Context): Boolean =
        p(context).getBoolean(K_VAULT_SHOW_THUMBS, false)

    fun setVaultShowThumbnails(context: Context, value: Boolean) {
        p(context).edit().putBoolean(K_VAULT_SHOW_THUMBS, value).apply()
    }

    /** 后台同时下载任务数（1 / 2 / 3 路），默认 3 */
    fun maxConcurrentTasks(context: Context): Int =
        p(context).getInt(K_MAX_CONCURRENT, 3).coerceIn(1, 3)

    fun setMaxConcurrentTasks(context: Context, count: Int) {
        p(context).edit().putInt(K_MAX_CONCURRENT, count.coerceIn(1, 3)).apply()
    }

    /** 下载画质偏好：best / 720 / 480，默认 best */
    fun qualityPref(context: Context): String =
        when (val q = p(context).getString(K_QUALITY_PREF, QUALITY_BEST)) {
            QUALITY_720, QUALITY_480 -> q
            else -> QUALITY_BEST
        }

    fun setQualityPref(context: Context, pref: String) {
        val safe = when (pref) {
            QUALITY_720, QUALITY_480 -> pref
            else -> QUALITY_BEST
        }
        p(context).edit().putString(K_QUALITY_PREF, safe).apply()
    }


    /** 播放器倍速记忆（默认 1.0f） */
    fun playerSpeed(context: Context): Float =
        p(context).getFloat(K_PLAYER_SPEED, 1.0f).coerceIn(0.5f, 3.0f)

    fun setPlayerSpeed(context: Context, speed: Float) {
        p(context).edit().putFloat(K_PLAYER_SPEED, speed.coerceIn(0.5f, 3.0f)).apply()
    }

    /** 播放器播完后是否自动连播下一条（默认关闭） */
    fun playerAutoNext(context: Context): Boolean =
        p(context).getBoolean(K_PLAYER_AUTO_NEXT, false)

    fun setPlayerAutoNext(context: Context, enabled: Boolean) {
        p(context).edit().putBoolean(K_PLAYER_AUTO_NEXT, enabled).apply()
    }

    /** 是否已弹过系统忽略电池优化授权弹窗（默认 false） */
    fun batteryOptPrompted(ctx: Context): Boolean =
        p(ctx).getBoolean(K_BATTERY_OPT_PROMPTED, false)

    fun setBatteryOptPrompted(ctx: Context, value: Boolean) {
        p(ctx).edit().putBoolean(K_BATTERY_OPT_PROMPTED, value).apply()
    }

    /** 私密空间列表排序方式：time / size / name */
    fun vaultSortMode(context: Context): String =
        when (val m = p(context).getString(K_VAULT_SORT_MODE, SORT_TIME)) {
            SORT_SIZE, SORT_NAME -> m
            else -> SORT_TIME
        }

    fun setVaultSortMode(context: Context, mode: String) {
        val safe = when (mode) {
            SORT_SIZE, SORT_NAME -> mode
            else -> SORT_TIME
        }
        p(context).edit().putString(K_VAULT_SORT_MODE, safe).apply()
    }

    /** 读取指定私密视频的上次播放进度（毫秒），无记录返回 0L */
    fun playbackPositionMs(context: Context, mediaId: String): Long {
        if (mediaId.isBlank()) return 0L
        return posPref(context).getLong(mediaId, 0L).coerceAtLeast(0L)
    }

    /** 保存指定私密视频的播放进度（毫秒） */
    fun setPlaybackPositionMs(context: Context, mediaId: String, positionMs: Long) {
        if (mediaId.isBlank()) return
        if (positionMs <= 0L) {
            clearPlaybackPosition(context, mediaId)
            return
        }
        posPref(context).edit().putLong(mediaId, positionMs).apply()
    }

    /** 清除指定私密视频的续播进度 */
    fun clearPlaybackPosition(context: Context, mediaId: String) {
        if (mediaId.isBlank()) return
        posPref(context).edit().remove(mediaId).apply()
    }

    /** 批量清除多个私密视频的续播进度（单次 SharedPreferences 事务） */
    fun clearPlaybackPositions(context: Context, mediaIds: Collection<String>) {
        if (mediaIds.isEmpty()) return
        val editor = posPref(context).edit()
        var changed = false
        for (id in mediaIds) {
            if (id.isNotBlank()) {
                editor.remove(id)
                changed = true
            }
        }
        if (changed) editor.apply()
    }

    /** 清空全部私密视频续播进度 */
    fun clearAllPlaybackPositions(context: Context) {
        posPref(context).edit().clear().apply()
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
