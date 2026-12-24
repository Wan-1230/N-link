package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-64a：NP3 曲线的像素应用（亮度映射 + 强度 + 恒等判定）。 */
class Np3CurveTest {

    /** 反相曲线：0→255, 255→0 */
    private fun invert() = IntArray(256) { 255 - it }

    /** 亮度 +20 的曲线 */
    private fun brighten() = IntArray(256) { (it + 20).coerceAtMost(255) }

    @Test
    fun `强度 0 返回原样`() {
        val px = intArrayOf(0xFF404040.toInt())
        val out = Np3Curve.applyToPixels(px, invert(), 0f)
        assertArrayEquals(px, out)
        assertTrue(px !== out)
    }

    @Test
    fun `曲线长度不对时不处理`() {
        val px = intArrayOf(0xFF808080.toInt())
        assertArrayEquals(px, Np3Curve.applyToPixels(px, IntArray(64), 1f))
    }

    @Test
    fun `反相曲线把中灰翻到中灰偏亮`() {
        val px = intArrayOf(0xFF404040.toInt())
        val out = Np3Curve.applyToPixels(px, invert(), 1f)
        val r = (out[0] ushr 16) and 0xFF
        assertTrue("r=$r", r > 150)
    }

    @Test
    fun `提亮曲线让暗部变亮`() {
        val px = intArrayOf(0xFF202020.toInt())
        val out = Np3Curve.applyToPixels(px, brighten(), 1f)
        val r = (out[0] ushr 16) and 0xFF
        assertTrue("r=$r", r > 0x20)
    }

    @Test
    fun `保持色相比例`() {
        // 纯红 (255,0,0)：亮度 76；曲线不动 → 输出应保持正红
        val px = intArrayOf(0xFFFF0000.toInt())
        val identity = IntArray(256) { it }
        val out = Np3Curve.applyToPixels(px, identity, 1f)
        val r = (out[0] ushr 16) and 0xFF
        val g = (out[0] ushr 8) and 0xFF
        val b = out[0] and 0xFF
        assertEqualsInt(255, r)
        assertEqualsInt(0, g)
        assertEqualsInt(0, b)
    }

    @Test
    fun `强度半档落在原值与满档之间`() {
        val px = intArrayOf(0xFF404040.toInt())
        val full = Np3Curve.applyToPixels(px, invert(), 1f)[0]
        val half = Np3Curve.applyToPixels(px, invert(), 0.5f)[0]
        val fullR = (full ushr 16) and 0xFF
        val halfR = (half ushr 16) and 0xFF
        assertTrue("half=$halfR full=$fullR", halfR in 0x40..fullR)
    }

    @Test
    fun `恒等曲线判定`() {
        assertTrue(Np3Curve.isIdentity(IntArray(256) { it }))
        assertFalse(Np3Curve.isIdentity(invert()))
        assertTrue("长度不对时按恒等处理（不改动更安全）", Np3Curve.isIdentity(IntArray(10)))
    }

    @Test
    fun `纯黑不产生除零`() {
        val px = intArrayOf(0xFF000000.toInt())
        val out = Np3Curve.applyToPixels(px, invert(), 1f)
        assertTrue(out[0] != 0)
    }

    private fun assertEqualsInt(expected: Int, actual: Int) {
        org.junit.Assert.assertEquals(expected.toLong(), actual.toLong())
    }
}
