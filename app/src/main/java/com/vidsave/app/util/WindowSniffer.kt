package com.vidsave.app.util

import android.app.Activity
import android.view.View
import android.view.ViewGroup

/**
 * 让「抓流用的 WebView」寄生在当前可见的 Activity 上。
 *
 * 为什么必须这么做：在 Service 里 new 出来的 WebView 没有挂到任何窗口，
 * 页面会认为自己是 hidden —— `document.visibilityState === "hidden"`、
 * `IntersectionObserver` 永远不触发、`requestAnimationFrame` 被节流。
 * 结果就是「页面加载完了，但一个媒体请求都没有」，播放器压根没初始化。
 *
 * 这里把它 addView 到 Activity 的 content 根布局的**最底层**（index 0），
 * 并设成完全透明（alpha = 0）：Android 认为它在正常显示，用户看不见它。
 *
 * 注意不能用 GONE / INVISIBLE 代替 alpha = 0 —— 那会让页面重新认为自己是 hidden，
 * 播放器又不初始化了（2.4.0 的老问题）。alpha 不参与 visibility 判定。
 */
object WindowSniffer {

    @Volatile
    private var host: Activity? = null

    fun attach(activity: Activity) {
        host = activity
    }

    fun detach(activity: Activity) {
        if (host === activity) host = null
    }

    fun host(): Activity? = host?.takeIf { !it.isFinishing && !it.isDestroyed }

    fun mount(activity: Activity, view: View) {
        runCatching {
            val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
            // 完全透明：用户看不见，但 view 仍然 VISIBLE + attached，
            // document.visibilityState / IntersectionObserver 照常工作。
            // 不抢焦点、不吃触摸，免得挡住上层界面。
            view.alpha = 0f
            view.isFocusable = false
            view.isClickable = false
            if (view.parent == null) {
                root.addView(
                    view,
                    0,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
        }
    }

    fun unmount(view: View) {
        runCatching {
            (view.parent as? ViewGroup)?.removeView(view)
        }
    }
}
