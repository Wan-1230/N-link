package com.nikonlink.app.capture

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import com.nikonlink.app.R
import com.nikonlink.app.databinding.FragmentRemoteBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "land-mdpi")
class RemoteCaptureLayoutTest {

    @Test
    fun `平板横屏时模式滑块跟随标签高度且下方操作保留触控区域`() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_NLink)
        val binding = FragmentRemoteBinding.inflate(LayoutInflater.from(context))
        // 高度充足时，滚动区的剩余空间曾被照片和视频的选中背景占满。
        binding.root.measure(
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(768, View.MeasureSpec.EXACTLY)
        )
        binding.root.layout(0, 0, binding.root.measuredWidth, binding.root.measuredHeight)

        assertEquals(binding.btnModePhoto.height, binding.modeIndicator.height)
        val minHeight = context.resources.getDimensionPixelSize(R.dimen.touch_target_min)
        for (control in listOf(binding.chipDisplayMode, binding.btnTimer, binding.btnModeAction, binding.btnShutter)) {
            assertTrue(context.resources.getResourceEntryName(control.id), control.height >= minHeight)
        }
    }
}
