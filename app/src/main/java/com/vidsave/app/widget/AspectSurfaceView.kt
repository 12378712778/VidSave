package com.vidsave.app.widget

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView

/**
 * 按视频原始宽高比测量的 SurfaceView。
 *
 * 原生 SurfaceView 直接 match_parent 的话，MediaPlayer 会把画面**拉伸填满**整块 surface，
 * 竖屏视频放到长屏幕上就被横向拽扁了。VideoView 自带比例处理，SurfaceView 没有，
 * 只能自己在 onMeasure 里算 —— 容器比视频宽就按高度定、留左右黑边，反之按宽度定。
 */
class AspectSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    private var videoWidth = 0
    private var videoHeight = 0

    /**
     * true  = 铺满容器，画面会被拉伸变形
     * false = 按原始比例，留黑边（默认）
     */
    var stretch: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (videoWidth == width && videoHeight == height) return
        videoWidth = width
        videoHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = MeasureSpec.getSize(widthMeasureSpec)
        val availH = MeasureSpec.getSize(heightMeasureSpec)

        if (availW <= 0 || availH <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }

        if (stretch) {
            setMeasuredDimension(availW, availH)
            return
        }

        if (videoWidth <= 0 || videoHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }

        val videoRatio = videoWidth.toFloat() / videoHeight
        val containerRatio = availW.toFloat() / availH

        if (containerRatio > videoRatio) {
            // 容器比视频宽 —— 撑满高度，左右留黑边
            setMeasuredDimension((availH * videoRatio).toInt().coerceAtLeast(1), availH)
        } else {
            // 容器比视频高 —— 撑满宽度，上下留黑边
            setMeasuredDimension(availW, (availW / videoRatio).toInt().coerceAtLeast(1))
        }
    }
}
