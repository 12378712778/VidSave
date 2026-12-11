package com.vidsave.app.util

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

object EdgeToEdgeHelper {

    /**
     * targetSdk 35+ 默认强制 edge-to-edge。
     * 把状态栏 / 导航栏 / 刘海安全区叠加到根布局原始 padding 上，
     * 避免顶部标题栏与系统状态栏时间/电量图标重叠。
     */
    fun applySystemBarPadding(root: View) {
        val padL = root.paddingLeft
        val padT = root.paddingTop
        val padR = root.paddingRight
        val padB = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                padL + bars.left,
                padT + bars.top,
                padR + bars.right,
                padB + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }
}
