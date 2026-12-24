package com.nikonlink.app.camera.params

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-71：监看期间参数重读节流。两个方向都要测：不能饿死取帧，也不能冻住参数。 */
class ParamRereadGateTest {

    private val gap = CameraParameterManager.LV_PARAM_REREAD_MIN_GAP_MS

    @Test
    fun `没在监看时一律放行`() {
        assertTrue(ParamRereadGate.allow(liveViewRunning = false, nowMs = 1000, lastRereadAtMs = 999))
        assertTrue(ParamRereadGate.allow(liveViewRunning = false, nowMs = 1000, lastRereadAtMs = 0))
    }

    @Test
    fun `监看中首次事件放行`() {
        assertTrue(ParamRereadGate.allow(liveViewRunning = true, nowMs = 1000, lastRereadAtMs = 0))
    }

    @Test
    fun `监看中间隔不足则丢弃`() {
        assertFalse(
            ParamRereadGate.allow(
                liveViewRunning = true, nowMs = 1000 + gap - 1, lastRereadAtMs = 1000
            )
        )
    }

    @Test
    fun `监看中刚好到间隔放行`() {
        assertTrue(
            ParamRereadGate.allow(
                liveViewRunning = true, nowMs = 1000 + gap, lastRereadAtMs = 1000
            )
        )
    }

    @Test
    fun `间隔边界前后各差 1ms`() {
        assertFalse(ParamRereadGate.allow(true, 1000 + gap - 1, 1000))
        assertTrue(ParamRereadGate.allow(true, 1000 + gap, 1000))
    }

    @Test
    fun `时钟回拨不把参数永久冻住`() {
        // nowMs < lastRereadAtMs：宁可多读一次，也不要因为时钟异常永久不更新
        assertTrue(ParamRereadGate.allow(true, nowMs = 500, lastRereadAtMs = 5000))
    }

    @Test
    fun `默认间隔取 1500ms`() {
        assertTrue(gap == 1500L)
    }

    @Test
    fun `自定义间隔生效`() {
        assertFalse(ParamRereadGate.allow(true, 1000, 900, minGapMs = 500))
        assertTrue(ParamRereadGate.allow(true, 1400, 900, minGapMs = 500))
    }

    @Test
    fun `连续事件只有第一个通过`() {
        val base = 10_000L
        var last = 0L
        var passed = 0
        // 模拟用户转拨盘：相机在 300ms 内连推 7 个 DEVICE_PROP_CHANGED
        for (i in 0 until 7) {
            val now = base + i * 50L
            if (ParamRereadGate.allow(true, now, last)) {
                passed++
                last = now
            }
        }
        assertTrue("300ms 内 7 个事件应当只放行 1 个，实际 $passed", passed == 1)
    }

    @Test
    fun `间隔过去后再次放行`() {
        var last = 10_000L
        assertFalse(ParamRereadGate.allow(true, 11_000, last))
        assertTrue(ParamRereadGate.allow(true, 11_500, last))
        last = 11_500
        assertFalse(ParamRereadGate.allow(true, 12_000, last))
        assertTrue(ParamRereadGate.allow(true, 13_000, last))
    }
}
