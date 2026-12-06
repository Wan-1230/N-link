package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-50：版式尺寸在不同分辨率下保持可读，且小图不被夹成 0。 */
class FrameLayoutMathTest {

    @Test
    fun `原样模式不扩边`() {
        val spec = FrameLayoutMath.spec(ExportStyle.NONE, 2048, 1365)
        assertEquals(0, spec.left)
        assertEquals(0, spec.bottom)
        assertTrue(!spec.hasFrame)
    }

    @Test
    fun `参数条按高度一成取并夹到可读区间`() {
        val spec = FrameLayoutMath.spec(ExportStyle.PARAM_BAR, 2048, 1365)
        assertTrue(spec.bottom in 72..280)
        assertTrue(spec.textSizePx in 16f..44f)
        assertEquals(0, spec.left)
    }

    @Test
    fun `白边按短边比例且底部留出文字区`() {
        val spec = FrameLayoutMath.spec(ExportStyle.WHITE_BORDER, 2048, 1365)
        assertTrue(spec.left >= 12)
        assertTrue(spec.bottom > spec.left)
        assertTrue(spec.textSizePx in 14f..40f)
    }

    @Test
    fun `极小图不产生零边距`() {
        val spec = FrameLayoutMath.spec(ExportStyle.WHITE_BORDER, 200, 150)
        assertTrue(spec.left >= 12)
        assertTrue(spec.bottom >= spec.left * 2)
        assertTrue(spec.textSizePx >= 14f)
    }

    @Test
    fun `横竖构图都为正尺寸`() {
        listOf(4000 to 3000, 3000 to 4000, 1080 to 1920).forEach { (w, h) ->
            ExportStyle.entries.forEach { style ->
                val s = FrameLayoutMath.spec(style, w, h)
                assertTrue("$style $w x $h", s.left >= 0 && s.right >= 0 && s.bottom >= 0)
            }
        }
    }
}
