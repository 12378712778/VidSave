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
 * 上层是不透明的应用界面，用户看不见它，但 Android 认为它在正常显示。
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
