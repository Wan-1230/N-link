package com.nikonlink.app.device

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import com.nikonlink.app.R
import com.nikonlink.app.databinding.FragmentDashboardBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "port-mdpi")
class DashboardLayoutTest {

    @Test
    fun `窄屏大字换行后所有连接按钮都占满整行高度`() {
        RuntimeEnvironment.setFontScale(1.45f)
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_NLink)
        val binding = FragmentDashboardBinding.inflate(LayoutInflater.from(context))
        // 固定复现手机上 Wi-Fi 标签占四行、USB 标签占两行的情况，避免依赖测试机字体。
        binding.tabWifiSta.minLines = 4
        binding.root.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(710, View.MeasureSpec.EXACTLY)
        )
        binding.root.layout(0, 0, binding.root.measuredWidth, binding.root.measuredHeight)

        val minHeight = context.resources.getDimensionPixelSize(R.dimen.touch_target_primary)
        assertTrue(binding.modeTabs.height >= minHeight)
        for (tab in listOf(binding.tabWifiAp, binding.tabWifiSta, binding.tabUsb)) {
            assertEquals(binding.modeTabs.height, tab.height)
        }
    }
}
