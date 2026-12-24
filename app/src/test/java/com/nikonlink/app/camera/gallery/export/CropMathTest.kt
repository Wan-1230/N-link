package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-62：裁剪几何、宽高比、直线校正内接矩形、无损判定。 */
class CropMathTest {

    @Test
    fun `退化矩形回退整幅`() {
        assertEquals(CropMath.FULL, CropMath.sanitize(CropMath.Rect(0.5f, 0.5f, 0.5f, 0.5f)))
        assertEquals(CropMath.FULL, CropMath.sanitize(CropMath.Rect(0.5f, 0.2f, 0.5f, 0.8f)))
    }

    @Test
    fun `反向输入被纠正为正矩形`() {
        val r = CropMath.sanitize(CropMath.Rect(0.8f, 0.6f, 0.2f, 0.4f))
        assertEquals(0.2f, r.left, 0.0001f)
        assertEquals(0.4f, r.top, 0.0001f)
        assertEquals(0.8f, r.right, 0.0001f)
        assertEquals(0.6f, r.bottom, 0.0001f)
    }

    @Test
    fun `超出 0-1 被夹回`() {
        val r = CropMath.sanitize(CropMath.Rect(-0.5f, -0.5f, 1.5f, 1.5f))
        assertEquals(0f, r.left, 0.0001f)
        assertEquals(1f, r.right, 0.0001f)
    }

    @Test
    fun `一比一比例在 3x2 源图上得到正方形`() {
        val r = CropMath.applyAspect(
            CropMath.Rect(0.1f, 0.1f, 0.9f, 0.9f), CropMath.Aspect.R1_1, 3000, 2000
        )
        val px = CropMath.toPixels(r, 3000, 2000)
        assertEquals(px[2], px[3])
    }

    @Test
    fun `比例修正不越界`() {
        listOf(CropMath.Aspect.R4_3, CropMath.Aspect.R3_2, CropMath.Aspect.R1_1, CropMath.Aspect.R16_9).forEach { a ->
            val r = CropMath.applyAspect(CropMath.FULL, a, 6000, 4000)
            val px = CropMath.toPixels(r, 6000, 4000)
            assertTrue("$a x", px[0] >= 0 && px[0] + px[2] <= 6000)
            assertTrue("$a y", px[1] >= 0 && px[1] + px[3] <= 4000)
        }
    }

    @Test
    fun `自由比例不改几何`() {
        val src = CropMath.Rect(0.2f, 0.3f, 0.7f, 0.9f)
        assertEquals(CropMath.sanitize(src), CropMath.applyAspect(src, CropMath.Aspect.FREE, 4000, 3000))
    }

    @Test
    fun `像素换算夹在边界内`() {
        val px = CropMath.toPixels(CropMath.Rect(0f, 0f, 1f, 1f), 100, 50)
        assertTrue(px[0] == 0 && px[1] == 0)
        assertEquals(100, px[2])
        assertEquals(50, px[3])
    }

    @Test
    fun `校正角度越大内接矩形越小`() {
        val a = CropMath.maxInnerRectForStraighten(0f, 4000, 3000)
        val b = CropMath.maxInnerRectForStraighten(10f, 4000, 3000)
        val c = CropMath.maxInnerRectForStraighten(30f, 4000, 3000)
        assertEquals(CropMath.FULL, a)
        assertTrue(b.width < a.width)
        assertTrue(c.width < b.width)
        assertTrue(c.width > 0.05f)
    }

    @Test
    fun `零度与负角度等价于不裁`() {
        assertEquals(CropMath.FULL, CropMath.maxInnerRectForStraighten(0f, 3000, 3000))
        val neg = CropMath.maxInnerRectForStraighten(-5f, 3000, 3000)
        val pos = CropMath.maxInnerRectForStraighten(5f, 3000, 3000)
        assertEquals(pos.width, neg.width, 0.0001f)
    }

    @Test
    fun `整度对齐且 16 像素对齐才可无损`() {
        val aligned = CropMath.Rect(0f, 0f, 1600f / 4000f, 1600f / 4000f)
        assertFalse(CropMath.requiresReencode(90f, aligned, 4000, 4000))
        assertTrue("任意角度必须重编码", CropMath.requiresReencode(12f, aligned, 4000, 4000))
        val unaligned = CropMath.Rect(0f, 0f, 1000f / 4000f, 1000f / 4000f)
        assertTrue(CropMath.requiresReencode(90f, unaligned, 4000, 4000))
    }

    @Test
    fun `描述文案包含保留比例与角度`() {
        val s = CropMath.describe(CropMath.Rect(0f, 0f, 0.5f, 0.5f), 5f)
        assertTrue(s.contains("25%"))
        assertTrue(s.contains("5°"))
        assertFalse(CropMath.describe(CropMath.FULL, 0f).contains("校正"))
    }
}
