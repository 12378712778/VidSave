package com.vidsave.app.util

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.MutableContextWrapper
import android.os.Build
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.vidsave.app.R
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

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

    private val lock = Any()
    private val lifecycleRegistered = AtomicBoolean(false)

    @Volatile
    private var hostRef: WeakReference<Activity>? = null

    private val mountedViews = WeakHashMap<Activity, MutableSet<View>>()

    private class TouchTransparentContainer(context: Context) : FrameLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false
    }

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            onHostDestroy(activity)
        }
    }

    private fun ensureLifecycleRegistered(activity: Activity) {
        if (lifecycleRegistered.compareAndSet(false, true)) {
            runCatching {
                activity.application?.registerActivityLifecycleCallbacks(lifecycleCallbacks)
            }.onFailure {
                lifecycleRegistered.set(false)
            }
        }
    }

    /**
     * 统一使用 MutableContextWrapper 包裹带 App 主题的 applicationContext，
     * 彻底切断长寿命 WebView 对 Activity 的强引用链。
     */
    fun wrapContext(context: Context): MutableContextWrapper {
        val appCtx = context.applicationContext ?: context
        return MutableContextWrapper(ContextThemeWrapper(appCtx, R.style.Theme_VidSave))
    }

    fun attach(activity: Activity) {
        ensureLifecycleRegistered(activity)
        hostRef = WeakReference(activity)
    }

    /**
     * 供 onPause 调用：仅解绑 hostRef，不强拆已挂载的嗅探 WebView，
     * 避免弹权限框/对话框时误卸载正在运行的抓取任务。
     */
    fun detach(activity: Activity) {
        if (hostRef?.get() === activity) {
            hostRef = null
        }
    }

    /**
     * 供 onDestroy / ActivityLifecycleCallbacks.onActivityDestroyed 调用：
     * 将挂载在该 Activity 上的 WebView 从父容器移除，并重置 MutableContextWrapper 的 baseContext 回 applicationContext。
     */
    fun onHostDestroy(activity: Activity) {
        if (hostRef?.get() === activity) {
            hostRef = null
        }
        val toRemove = synchronized(lock) {
            mountedViews.remove(activity)?.toList().orEmpty()
        }
        for (v in toRemove) {
            detachViewAndContainer(v)
            resetContext(v)
        }
    }

    fun host(): Activity? = hostRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

    fun mount(activity: Activity, view: View) {
        if (activity.isFinishing || activity.isDestroyed) return
        ensureLifecycleRegistered(activity)
        runCatching {
            val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
            // 完全透明：用户看不见，但 view 仍然 VISIBLE + attached，
            // document.visibilityState / IntersectionObserver 照常工作。
            // 不抢焦点、不吃触摸，免得挡住上层界面。
            view.alpha = 0f
            view.isFocusable = false
            view.isClickable = false
            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            if (view.parent == null) {
                // 铁律：必须直接挂在 android.R.id.content 的 index 0（最底层、被不透明界面盖住），
                // 不能包一层容器，否则 L3 结构断言与 document.visibilityState 同时失效。
                root.addView(
                    view,
                    0,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
            synchronized(lock) {
                val set = mountedViews.getOrPut(activity) {
                    Collections.newSetFromMap(WeakHashMap())
                }
                set.add(view)
            }
        }
    }

    fun unmount(view: View) {
        synchronized(lock) {
            val it = mountedViews.values.iterator()
            while (it.hasNext()) {
                val set = it.next()
                set.remove(view)
                if (set.isEmpty()) it.remove()
            }
        }
        detachViewAndContainer(view)
        resetContext(view)
    }

    private fun detachViewAndContainer(view: View) {
        runCatching {
            val parent = view.parent as? ViewGroup
            if (parent is TouchTransparentContainer) {
                parent.removeView(view)
                (parent.parent as? ViewGroup)?.removeView(parent)
            } else {
                parent?.removeView(view)
            }
        }
    }

    private fun resetContext(view: View) {
        var ctx: Context? = view.context
        while (ctx is ContextWrapper) {
            if (ctx is MutableContextWrapper) {
                val appCtx = ctx.applicationContext
                if (appCtx != null && ctx.baseContext !== appCtx) {
                    runCatching { ctx.baseContext = appCtx }
                }
                break
            }
            ctx = ctx.baseContext
        }
    }
}
