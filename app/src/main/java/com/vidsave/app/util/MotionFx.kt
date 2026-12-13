package com.vidsave.app.util

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.app.ActivityOptionsCompat
import androidx.recyclerview.widget.RecyclerView

/**
 * 轻量级原生动效工具（零额外依赖，兼容 API 24+，自动尊重系统「移除动画」设置）：
 * 1. [attachPressScale]：弹性微缩触觉反馈（按压 scale(0.96) + 触觉反馈，释放 Overshoot 弹簧回弹）
 * 2. [runStaggerCascade]：物理弹簧交错流（列表首屏入场交错延迟 + 微弹性上滑）
 * 3. [launchFromView]：共享容器无缝展开（从点击卡片/按钮边界平滑缩放展开至目标页面）
 */
object MotionFx {

    private val pressDownInterpolator = DecelerateInterpolator(1.6f)
    private val springReboundInterpolator = OvershootInterpolator(2.2f)
    private val cascadeSpringInterpolator = OvershootInterpolator(0.85f)

    private fun animEnabled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return ValueAnimator.areAnimatorsEnabled()
    }

    /**
     * 给按钮或卡片绑定按压微缩 + 释放弹簧超调回弹 + 轻触觉反馈。
     * 返回 false 不拦截原有 OnClick / OnLongClick / Ripple。
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachPressScale(
        view: View,
        pressedScale: Float = 0.96f,
        haptic: Boolean = true
    ) {
        view.setOnTouchListener { v, event ->
            if (!animEnabled()) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (haptic) {
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                    v.animate().cancel()
                    v.animate()
                        .scaleX(pressedScale)
                        .scaleY(pressedScale)
                        .alpha(0.94f)
                        .setDuration(85L)
                        .setInterpolator(pressDownInterpolator)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .setDuration(260L)
                        .setInterpolator(springReboundInterpolator)
                        .start()
                }
            }
            false
        }
    }

    /**
     * 列表首屏物理弹簧交错入场（Stagger Spring Cascade）。
     * 仅对当前可见前 12 条执行一次，后续快速滑动零开销。
     */
    fun runStaggerCascade(
        recyclerView: RecyclerView,
        staggerMs: Long = 38L,
        durationMs: Long = 320L
    ) {
        if (!animEnabled()) return
        recyclerView.post {
            val count = minOf(recyclerView.childCount, 12)
            if (count <= 0) return@post
            val offsetPx = 24f * recyclerView.resources.displayMetrics.density
            for (i in 0 until count) {
                val child = recyclerView.getChildAt(i) ?: continue
                child.animate().cancel()
                child.alpha = 0f
                child.translationY = offsetPx
                child.scaleX = 0.97f
                child.scaleY = 0.97f
                child.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setStartDelay(i * staggerMs)
                    .setDuration(durationMs)
                    .setInterpolator(cascadeSpringInterpolator)
                    .start()
            }
        }
    }

    /**
     * 从被点击的卡片或按钮容器边界无缝缩放展开到目标 Activity（API 23+ ClipReveal）。
     */
    fun launchFromView(activity: Activity, anchor: View?, intent: Intent) {
        if (animEnabled() && anchor != null && anchor.width > 0 && anchor.height > 0) {
            val opts = ActivityOptionsCompat.makeClipRevealAnimation(
                anchor,
                0,
                0,
                anchor.width,
                anchor.height
            )
            activity.startActivity(intent, opts.toBundle())
        } else {
            activity.startActivity(intent)
        }
    }
}
