package com.vidsave.app.util

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

object EdgeToEdgeHelper {

    /**
     * targetSdk 35+ 默认强制 edge-to-edge。
     * 把状态栏 / 导航栏 / 刘海安全区与软键盘（IME）叠加到根布局原始 padding 上，
     * 避免顶部标题栏与系统状态栏重叠或输入框被软键盘遮挡，同时按昼夜模式设置系统栏图标对比色。
     */
    fun applySystemBarPadding(root: View) {
        val padL = root.paddingLeft
        val padT = root.paddingTop
        val padR = root.paddingRight
        val padB = root.paddingBottom

        applySystemBarAppearance(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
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

    private fun applySystemBarAppearance(root: View) {
        val window = root.context.findActivity()?.window ?: return
        val isNight = (root.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
    }

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext?.findActivity()
        else -> null
    }
}
