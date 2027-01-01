package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 内置滤镜：50 条 内置滤镜规范 CuratedNp3FilterDefinition 数据 + 渲染链（HSL 八段 +
 * 影调曲线 + 强度混合）。像素期望值由样本解析 `C0854Ql0.d()/e()` 同式基准实现算出。
 */
class CuratedFilterTest {

    private val samples = intArrayOf(
        0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF808080.toInt(), 0xFF404040.toInt(),
        0xFFC08040.toInt(), 0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(),
        0xFF00FFFF.toInt(), 0xFFFFFF00.toInt(), 0xFF203A6B.toInt(), 0xFF6B8E23.toInt(),
        0xFFA0522D.toInt(), 0xFFE0C8B0.toInt(), 0xFF101418.toInt()
    )

    private fun pixels(vararg hex: Long) = IntArray(hex.size) { hex[it].toInt() }

    private fun assertNear(expected: IntArray, actual: IntArray, tolerance: Int = 1) {
        assertEquals("size", expected.size, actual.size)
        for (i in expected.indices) {
            val e = expected[i]
            val a = actual[i]
            if (e == a) continue
            val channels = listOf(16, 8, 0)
            val sameAlpha = (e ushr 24) == (a ushr 24)
            val close = channels.all {
                abs(((e ushr it) and 0xFF) - ((a ushr it) and 0xFF)) <= tolerance
            }
            assertTrue("index=$i expected=0x${e.toUInt().toString(16)} actual=0x${a.toUInt().toString(16)}", sameAlpha && close)
        }
    }

    @Test
    fun `目录包含 50 个滤镜与两条解码路径`() {
        assertEquals(50, CuratedFilters.ALL.size)
        val names = CuratedFilters.ALL.map { it.name }.toSet()
        assertEquals(50, names.size)
        assertTrue("Forest Verdure" in names)
        assertTrue("Amber Negative" in names)
        assertTrue("Teal and Orange" in names)
        assertTrue("Honey Warm" in names)
        assertEquals(21, CuratedFilters.ALL.count { it.toneCurve != null })
        assertEquals(29, CuratedFilters.ALL.count { it.toneCurve == null })
        for (filter in CuratedFilters.ALL) {
            assertEquals(64, filter.id.length)
            assertEquals(8, filter.hue.size)
            assertEquals(8, filter.chroma.size)
            assertEquals(8, filter.brightness.size)
            filter.toneCurve?.let { curve ->
                assertEquals(257, curve.size)
                assertTrue(curve.all { it in 0..32767 })
            }
            assertTrue(filter.saturation in -100..100)
            assertNotNull(CuratedFilters.byId(filter.id))
            assertNotNull(CuratedFilters.byName(filter.name))
        }
        assertNull(CuratedFilters.byId("not-a-filter"))
    }

    @Test
    fun `滤镜 id 与样本解析 C2028f1 的 sha256 派生一致`() {
        val forest = CuratedFilters.byName("Forest Verdure")!!
        assertEquals("1ecd940d47f9572952b54c2f1e2dcabf5ea9570eca99439bfef3caa13803dba3", forest.id)
        assertArrayEquals(intArrayOf(-60, -44, -67, 53, 0, -9, 36, 0), CuratedFilters.byName("Dusk Ember")!!.hue)
        assertTrue(CuratedFilters.byName("Dusk Ember")!!.toneCurve == null)
    }

    @Test
    fun `Forest Verdure 有独立曲线时逐像素匹配样本解析参考`() {
        val filter = CuratedFilters.byName("Forest Verdure")!!
        val expected = pixels(
            0xFF000000, 0xFFFFFFFF, 0xFFB3B3B3, 0xFF545454, 0xFFE4B789,
            0xFFFF9572, 0xFF38E771, 0xFF2F63FF, 0xFF36FFFF, 0xFFFFE359,
            0xFF134576, 0xFF82AB2A, 0xFFDB8950, 0xFFF4E6D7, 0xFF0F1317
        )
        assertNear(expected, CuratedFilterRenderer.applyToPixels(samples, filter, 100))
    }

    @Test
    fun `Dusk Ember 无独立曲线时走对比度高光阴影白黑合成`() {
        val filter = CuratedFilters.byName("Dusk Ember")!!
        val expected = pixels(
            0xFF000000, 0xFFEBEBEB, 0xFF777777, 0xFF353535, 0xFFBE562E,
            0xFFEB0041, 0xFF00EB38, 0xFF0006DC, 0xFF00EBEB, 0xFFEBA100,
            0xFF132C59, 0xFF738A16, 0xFF9D261E, 0xFFD7B4A5, 0xFF0A0D10
        )
        assertNear(expected, CuratedFilterRenderer.applyToPixels(samples, filter, 100))
    }

    @Test
    fun `Teal and Orange 与 Bleached Silver 逐像素匹配参考`() {
        val teal = CuratedFilters.byName("Teal and Orange")!!
        assertNear(
            pixels(
                0xFF000000, 0xFFFFFFFF, 0xFF7F7F7F, 0xFF3A3A3A, 0xFFD4782C,
                0xFFFF2719, 0xFF00FF00, 0xFF1044FF, 0xFF00FFFF, 0xFFFFFF00,
                0xFF184577, 0xFF69901C, 0xFFB34F23, 0xFFEBCBAD, 0xFF0C1013
            ),
            CuratedFilterRenderer.applyToPixels(samples, teal, 100)
        )
        val silver = CuratedFilters.byName("Bleached Silver")!!
        assertNear(
            pixels(
                0xFF000000, 0xFFF7F7F7, 0xFF787878, 0xFF323232, 0xFF957751,
                0xFFB1312F, 0xFF339E37, 0xFF373EAE, 0xFF31AEAF, 0xFFB6B832,
                0xFF242F44, 0xFF4D5F2D, 0xFF734D39, 0xFFD1C7B9, 0xFF0A0C0D
            ),
            CuratedFilterRenderer.applyToPixels(samples, silver, 100)
        )
    }

    @Test
    fun `Warm Portrait、British Mono、Golden Dusk 逐像素匹配参考`() {
        assertNear(
            pixels(
                0xFF000000, 0xFFEFEFEF, 0xFF8A8A8A, 0xFF3B3B3B, 0xFFC88A4D,
                0xFFFF1414, 0xFF18FC1D, 0xFF1414FF, 0xFF14FFFF, 0xFFFFFF14,
                0xFF1C3665, 0xFF6A8E22, 0xFFA6552E, 0xFFE7D3BF, 0xFF0D1014
            ),
            CuratedFilterRenderer.applyToPixels(samples, CuratedFilters.byName("Warm Portrait")!!, 100)
        )
        assertNear(
            pixels(
                0xFF0C0C0C, 0xFFE1E1E1, 0xFF7C7C7C, 0xFF434343, 0xFF7D7C7C,
                0xFF767575, 0xFF7A7E7A, 0xFF7A7A7E, 0xFF7A7E7E, 0xFF767674,
                0xFF474849, 0xFF555554, 0xFF646363, 0xFFB9B9B9, 0xFF1C1C1C
            ),
            CuratedFilterRenderer.applyToPixels(samples, CuratedFilters.byName("British Mono")!!, 100)
        )
        assertNear(
            pixels(
                0xFF000000, 0xFFFFFFFF, 0xFF929292, 0xFF424242, 0xFFCC863F,
                0xFFFF2323, 0xFFA3FF47, 0xFF1313FF, 0xFF23FFFF, 0xFFFFCA28,
                0xFF1D386B, 0xFFA0A02E, 0xFFAA532A, 0xFFEBD7C2, 0xFF0F1317
            ),
            CuratedFilterRenderer.applyToPixels(samples, CuratedFilters.byName("Golden Dusk")!!, 100)
        )
    }

    @Test
    fun `强度 0 返回原样副本且不共享数组`() {
        val filter = CuratedFilters.byName("Forest Verdure")!!
        val out = CuratedFilterRenderer.applyToPixels(samples, filter, 0)
        assertArrayEquals(samples, out)
        assertTrue(samples !== out)
    }

    @Test
    fun `强度 50 与参考一致且 99 按偶数档等价于 100`() {
        val filter = CuratedFilters.byName("Forest Verdure")!!
        assertNear(
            pixels(
                0xFF000000, 0xFFFFFFFF, 0xFF999999, 0xFF4A4A4A, 0xFFD29B65,
                0xFFFF4B39, 0xFF1CF338, 0xFF1731FF, 0xFF1BFFFF, 0xFFFFF12C,
                0xFF1A4070, 0xFF769C27, 0xFFBD6E3F, 0xFFEAD7C4, 0xFF0F1317
            ),
            CuratedFilterRenderer.applyToPixels(samples, filter, 50)
        )
        assertArrayEquals(
            CuratedFilterRenderer.applyToPixels(samples, filter, 100),
            CuratedFilterRenderer.applyToPixels(samples, filter, 99)
        )
        val min = pixels(
            0xFF000000, 0xFFFFFFFF, 0xFF818181, 0xFF404040, 0xFFC18141,
            0xFFFF0302, 0xFF01FF02, 0xFF0102FF, 0xFF01FFFF, 0xFFFFFE02,
            0xFF203A6B, 0xFF6B8F23, 0xFFA1532E, 0xFFE0C9B1, 0xFF101418
        )
        assertNear(min, CuratedFilterRenderer.applyToPixels(samples, filter, 2))
        assertNear(min, CuratedFilterRenderer.applyToPixels(samples, filter, 1))
    }

    @Test
    fun `透明度保留与全透明像素跳过`() {
        val filter = CuratedFilters.byName("Golden Dusk")!!
        val input = intArrayOf(0x00000000, 0x80C08040.toInt(), 0xFF808080.toInt())
        val kept = CuratedFilterRenderer.applyToPixels(input, filter, 100, preserveAlpha = true)
        assertEquals(0, kept[0])
        assertEquals(0x80, kept[1] ushr 24)
        assertEquals(0xFF, kept[2] ushr 24)
        val opaque = CuratedFilterRenderer.applyToPixels(input, filter, 100, preserveAlpha = false)
        assertEquals(0xFF, opaque[0] ushr 24)
        assertEquals(0xFF, opaque[1] ushr 24)
        assertTrue("preserveAlpha=false 时全透明像素应被着色", opaque[0] != 0)
    }

    @Test
    fun `灰度像素保持中性`() {
        val gray = pixels(0xFF808080, 0xFF404040, 0xFFE0E0E0)
        for (filter in listOfNotNull(CuratedFilters.byName("Forest Verdure"), CuratedFilters.byName("British Mono"))) {
            val out = CuratedFilterRenderer.applyToPixels(gray, filter, 100)
            for (px in out) {
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                assertTrue("${filter.name}: r=$r g=$g b=$b", abs(r - g) <= 1 && abs(g - b) <= 1)
            }
        }
    }

    @Test
    fun `全部 50 个滤镜一键跑通不越界并保留 alpha`() {
        val input = samples.copyOf()
        for (filter in CuratedFilters.ALL) {
            val out = CuratedFilterRenderer.applyToPixels(input, filter, 100)
            assertEquals(input.size, out.size)
            for (i in out.indices) {
                assertEquals(0xFF, out[i] ushr 24)
            }
            assertFalse("${filter.name} 未产生任何变化", out.contentEquals(input))
        }
    }
}
