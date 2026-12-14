package com.vidsave.app

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.Prefs
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 忽略电池优化自动权限申请流程与持久化标记单测：
 * 1. Prefs.batteryOptPrompted 默认值、置 true 持久化、置回 false；
 * 2. 自动化测试环境守卫（Test Harness / InstrumentationRegistry）；
 * 3. 弹窗决策守卫（API 级别、测试环境、已豁免、已提示、首次放行并落盘）。
 */
@RunWith(RobolectricTestRunner::class)
class BatteryOptimizationPromptTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("vidsave_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    // ---------------------------------------------------------------- Prefs 持久化

    @Test
    fun prefs_batteryOptPrompted_defaultsFalseAndPersistsRoundTrip() {
        assertFalse("默认应为未提示状态", Prefs.batteryOptPrompted(context))

        Prefs.setBatteryOptPrompted(context, true)
        assertTrue("写入 true 后应持久化为 true", Prefs.batteryOptPrompted(context))
        assertTrue(
            "底层 SharedPreferences 应包含持久化 key",
            context.getSharedPreferences("vidsave_prefs", Context.MODE_PRIVATE)
                .getBoolean(Prefs.K_BATTERY_OPT_PROMPTED, false)
        )

        Prefs.setBatteryOptPrompted(context, false)
        assertFalse("置回 false 后应读取为 false", Prefs.batteryOptPrompted(context))
    }

    // ---------------------------------------------------------------- 自动化测试守卫

    @Test
    fun automatedTestGuard_returnsTrueWhenUserTestHarnessEnabled() {
        val detected = MainActivity.isRunningInAutomatedTest(
            isUserTestHarness = { true },
            hasInstrumentationRegistry = { false }
        )
        assertTrue("isUserTestHarness 为 true 时应判定为自动化测试环境", detected)
    }

    @Test
    fun automatedTestGuard_returnsTrueWhenInstrumentationRegistryPresent() {
        val detected = MainActivity.isRunningInAutomatedTest(
            isUserTestHarness = { false },
            hasInstrumentationRegistry = { true }
        )
        assertTrue("InstrumentationRegistry 命中时应判定为自动化测试环境", detected)
    }

    @Test
    fun automatedTestGuard_returnsFalseWhenBothProbesFalse() {
        val detected = MainActivity.isRunningInAutomatedTest(
            isUserTestHarness = { false },
            hasInstrumentationRegistry = { false }
        )
        assertFalse("两个探针均为 false 时应放行", detected)
    }

    @Test
    fun automatedTestGuard_handlesProbeExceptionsGracefully() {
        val detected = MainActivity.isRunningInAutomatedTest(
            isUserTestHarness = { throw SecurityException("denied") },
            hasInstrumentationRegistry = { throw IllegalStateException("no instrumentation") }
        )
        assertFalse("探针抛异常时应安全降级为 false", detected)
    }

    // ---------------------------------------------------------------- 决策守卫逻辑

    @Test
    fun decisionGuard_skipsWhenAlreadyIgnoringBatteryOptimizations() {
        var marked = false
        val shouldPrompt = MainActivity.shouldRequestBatteryOptimizationExemption(
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            isAutomatedTest = { false },
            isIgnoringBatteryOptimizations = { true },
            alreadyPrompted = { Prefs.batteryOptPrompted(context) },
            markPrompted = {
                marked = true
                Prefs.setBatteryOptPrompted(context, true)
            }
        )
        assertFalse("已豁免电池优化时不应弹窗", shouldPrompt)
        assertFalse("已豁免时不应写入已提示标记", marked)
        assertFalse(Prefs.batteryOptPrompted(context))
    }

    @Test
    fun decisionGuard_skipsWhenAlreadyPrompted() {
        Prefs.setBatteryOptPrompted(context, true)
        var markedAgain = false
        val shouldPrompt = MainActivity.shouldRequestBatteryOptimizationExemption(
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            isAutomatedTest = { false },
            isIgnoringBatteryOptimizations = { false },
            alreadyPrompted = { Prefs.batteryOptPrompted(context) },
            markPrompted = { markedAgain = true }
        )
        assertFalse("已提示过时不应重复弹窗", shouldPrompt)
        assertFalse("已提示过时不应重复落盘", markedAgain)
    }

    @Test
    fun decisionGuard_promptsOnceAndMarksPersistedWhenNotIgnoringAndNotPrompted() {
        val first = MainActivity.shouldRequestBatteryOptimizationExemption(
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            isAutomatedTest = { false },
            isIgnoringBatteryOptimizations = { false },
            alreadyPrompted = { Prefs.batteryOptPrompted(context) },
            markPrompted = { Prefs.setBatteryOptPrompted(context, true) }
        )
        assertTrue("未豁免且未提示过时应允许弹窗", first)
        assertTrue("允许弹窗后必须将已提示状态持久化到 Prefs", Prefs.batteryOptPrompted(context))

        val second = MainActivity.shouldRequestBatteryOptimizationExemption(
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            isAutomatedTest = { false },
            isIgnoringBatteryOptimizations = { false },
            alreadyPrompted = { Prefs.batteryOptPrompted(context) },
            markPrompted = { Prefs.setBatteryOptPrompted(context, true) }
        )
        assertFalse("第二次检查时因已持久化标记，不应再次弹窗", second)
    }

    @Test
    fun decisionGuard_skipsInAutomatedTestEnvironmentWithoutMarking() {
        var marked = false
        val shouldPrompt = MainActivity.shouldRequestBatteryOptimizationExemption(
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            isAutomatedTest = { true },
            isIgnoringBatteryOptimizations = { false },
            alreadyPrompted = { Prefs.batteryOptPrompted(context) },
            markPrompted = {
                marked = true
                Prefs.setBatteryOptPrompted(context, true)
            }
        )
        assertFalse("自动化测试环境中不应弹窗", shouldPrompt)
        assertFalse("自动化测试环境跳过时不应污染已提示标记", marked)
        assertFalse(Prefs.batteryOptPrompted(context))
    }

    @Test
    fun decisionGuard_skipsBelowAndroidM() {
        var marked = false
        val shouldPrompt = MainActivity.shouldRequestBatteryOptimizationExemption(
            sdkInt = Build.VERSION_CODES.LOLLIPOP_MR1,
            isAutomatedTest = { false },
            isIgnoringBatteryOptimizations = { false },
            alreadyPrompted = { Prefs.batteryOptPrompted(context) },
            markPrompted = { marked = true }
        )
        assertFalse("API < 23 时不应弹窗", shouldPrompt)
        assertFalse(marked)
    }
}
