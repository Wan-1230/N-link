package com.nikonlink.app.camera.liveview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-72 补齐：解码压力判定与带迟滞的降档状态机。 */
class DecodePressureTest {

    @Test
    fun `解码慢且丢帧要降档`() {
        val v = DecodePressure.evaluate(DecodePressure.Window(deliveredRatio = 0.7, avgDecodeMs = 55.0))
        assertTrue(v.degrade)
        assertTrue(v.reason.contains("解码器跟不上"))
    }

    @Test
    fun `解码慢但不丢帧也要降档`() {
        // 只有耗时证据：解码器还在勉强跟上，但已经没有余量，先降再观察
        val v = DecodePressure.evaluate(DecodePressure.Window(deliveredRatio = 0.99, avgDecodeMs = 42.0))
        assertTrue(v.degrade)
        assertTrue(v.reason.contains("42.0ms"))
    }

    @Test
    fun `上屏率低但解码很快时不猜`() {
        val v = DecodePressure.evaluate(DecodePressure.Window(deliveredRatio = 0.5, avgDecodeMs = 8.0))
        assertTrue(v.degrade)
        // 文案必须点明"丢帧不是解码造成的"，否则用户会去调错旋钮
        assertTrue(v.reason.contains("不是解码造成"))
    }

    @Test
    fun `缺数据不误报`() {
        val v = DecodePressure.evaluate(DecodePressure.Window())
        assertFalse(v.degrade)
        assertEquals(DecodePressure.Verdict.NONE, v)
    }

    @Test
    fun `正常窗口不降档`() {
        val v = DecodePressure.evaluate(DecodePressure.Window(deliveredRatio = 0.99, avgDecodeMs = 12.0))
        assertFalse(v.degrade)
    }

    @Test
    fun `状态机降档后单窗口正常不立即恢复`() {
        val g = DecodePressure.Governor()
        assertTrue(g.onWindow(DecodePressure.Window(0.7, 60.0)))
        assertTrue(g.degraded)
        // 一个窗口恢复不够：要连续 RECOVER_WINDOWS 个
        assertTrue(g.onWindow(DecodePressure.Window(0.995, 12.0)))
        assertTrue(g.degraded)
        assertTrue(g.lastReason.contains("恢复中"))
    }

    @Test
    fun `连续两个恢复窗口才真的恢复`() {
        val g = DecodePressure.Governor()
        g.onWindow(DecodePressure.Window(0.7, 60.0))
        g.onWindow(DecodePressure.Window(0.995, 12.0))
        val still = g.onWindow(DecodePressure.Window(0.995, 12.0))
        assertFalse(still)
        assertFalse(g.degraded)
    }

    @Test
    fun `恢复途中再次变慢则重新计数`() {
        val g = DecodePressure.Governor()
        g.onWindow(DecodePressure.Window(0.7, 60.0))
        g.onWindow(DecodePressure.Window(0.995, 12.0))   // 1 个好窗口
        g.onWindow(DecodePressure.Window(0.6, 70.0))     // 又变慢 → 清零
        assertTrue(g.degraded)
        val still = g.onWindow(DecodePressure.Window(0.995, 12.0))
        assertTrue(still)
    }

    @Test
    fun `恢复阈值卡在 98% 与 25ms`() {
        val g = DecodePressure.Governor()
        g.onWindow(DecodePressure.Window(0.7, 60.0))
        // 97% 不到恢复线
        assertTrue(g.onWindow(DecodePressure.Window(0.97, 10.0)))
        // 26ms 不到恢复线
        assertTrue(g.onWindow(DecodePressure.Window(0.995, 26.0)))
    }

    @Test
    fun `未降档时正常窗口不进入恢复计数`() {
        val g = DecodePressure.Governor()
        repeat(5) { assertFalse(g.onWindow(DecodePressure.Window(0.995, 10.0))) }
        assertFalse(g.degraded)
    }

    @Test
    fun `reset 清空状态`() {
        val g = DecodePressure.Governor()
        g.onWindow(DecodePressure.Window(0.7, 60.0))
        g.reset()
        assertFalse(g.degraded)
        assertEquals("", g.lastReason)
    }
}
