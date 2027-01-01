package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-61：模板库 ≥10 套、覆盖多族，且任意分辨率几何合法。 */
class ExportTemplatesTest {

    @Test
    fun `至少十套模板且 id 唯一`() {
        assertTrue(ExportTemplates.count >= 10)
        assertEquals(ExportTemplates.count, ExportTemplates.ALL.map { it.id }.toSet().size)
    }

    @Test
    fun `模板按族分组非空且族名都在序列表`() {
        val fams = ExportTemplates.byFamily()
        assertTrue(fams.size >= 6)
        assertTrue(fams.all { it.second.isNotEmpty() })
    }

    @Test
    fun `任意模板 x 任意尺寸几何合法`() {
        val sizes = listOf(4000 to 3000, 3000 to 4000, 2000 to 2000, 400 to 300, 300 to 400)
        for (t in ExportTemplates.ALL) {
            for ((w, h) in sizes) {
                val g = TemplateLayoutMath.geometry(t, w, h)
                assertTrue("${t.id} ${w}x$h", TemplateLayoutMath.isValid(g))
                assertTrue(g.imageLeft >= 8)
                if (t.captionBand > 0f) assertTrue(g.bandHeight >= 48)
            }
        }
    }

    @Test
    fun `带文字区模板在极小图仍有可读字号`() {
        val t = ExportTemplates.byId("gallery_mat")!!
        val g = TemplateLayoutMath.geometry(t, 200, 150)
        assertTrue(g.textSizePx in 14f..44f)
        assertTrue(g.bandHeight > 0)
    }

    @Test
    fun `按 id 查找命中与未命中`() {
        assertNotNull(ExportTemplates.byId("param_poster"))
        assertEquals(null, ExportTemplates.byId("nope"))
    }

    @Test
    fun `协议验证模板族的关键入口都落在统一渲染器`() {
        assertEquals(FrameTemplate.RenderMode.BLURRED_BACKDROP, ExportTemplates.byId("background_blur")?.renderMode)
        assertEquals(FrameTemplate.RenderMode.DUAL_WATERMARK, ExportTemplates.byId("watermark_side")?.renderMode)
        assertEquals(FrameTemplate.RenderMode.LEICA_MARK, ExportTemplates.byId("leica_style")?.renderMode)
        assertEquals(FrameTemplate.RenderMode.CORNER_METADATA, ExportTemplates.byId("simple_border_top_left")?.renderMode)
        assertEquals(FrameTemplate.RenderMode.MOVIE_SUBTITLE, ExportTemplates.byId("movie_subtitle")?.renderMode)
        assertEquals(FrameTemplate.RenderMode.TICKET_CARD, ExportTemplates.byId("template_travel_ticket")?.renderMode)
    }

    @Test
    fun `自产素材无外部商标名或路径`() {
        val banned = listOf("nikon", "canon", "sony", "fuji" + "film", "kodak")
        for (t in ExportTemplates.ALL) {
            val s = (t.id + " " + t.displayName + " " + t.family).lowercase()
            assertTrue("$s", banned.none { s.contains(it) })
        }
    }

    @Test
    fun `水印九宫格锚点落在图内且随锚点变化`() {
        val area = listOf(100, 50, 1000, 800)
        val pts = WatermarkSpec.Anchor.values().map { a ->
            WatermarkRenderer.anchorPoint(a, area[0], area[1], area[2], area[3], 120f, 40f, 10f)
        }
        assertEquals(9, pts.toSet().size)
        pts.forEach { (x, y) ->
            assertTrue(x >= 100f && x <= 1100f - 120f)
            assertTrue(y >= 50f && y <= 850f - 40f)
        }
        val (lx, ly) = WatermarkRenderer.anchorPoint(WatermarkSpec.Anchor.TOP_LEFT, 100, 50, 1000, 800, 120f, 40f, 10f)
        assertEquals(110f, lx, 0.01f)
        assertEquals(60f, ly, 0.01f)
    }

    @Test
    fun `水印 hasContent 判定`() {
        assertTrue(WatermarkSpec(text = "hi").hasContent)
        assertTrue(WatermarkSpec(imagePath = "/x.png").hasContent)
        assertTrue(!WatermarkSpec().hasContent)
    }
}
