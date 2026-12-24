package com.nikonlink.app.camera.liveview

import com.nikonlink.app.camera.gallery.export.CubeLut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * FR-60 显示侧：实时监看 LUT 的烘焙与查表。
 *
 * 重点验证三件事：
 * 1. 恒等表必须逐通道不偏（否则「开了等于没开」这个兜底本身就是错的）；
 * 2. 烘焙表与逐像素三线性的误差 ≤ 一个量化步（4 位 → 8/255），证明两者是同一套算法；
 * 3. 查表不碰 alpha，也不越界。
 */
class LvLutPreviewTest {

    @Test
    fun `表尺寸按 16 级三通道`() {
        assertEquals(16, LvLutPreview.LEVELS)
        assertEquals(4096, LvLutPreview.TABLE_SIZE)
        assertEquals(4096, LvLutPreview.identity().size)
    }

    @Test
    fun `恒等表不改变纯色`() {
        val table = LvLutPreview.identity()
        val pixels = intArrayOf(
            0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF808080.toInt(),
            0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt()
        )
        LvLutPreview.applyPixels(pixels, table)
        // 量化误差允许 1 级（中点取样时 0 和 255 是精确端点）
        for ((i, c) in pixels.withIndex()) {
            val expectR = (listOf(0x00, 0xFF, 0x80, 0xFF, 0x00, 0x00))[i]
            val actualR = (c ushr 16) and 0xFF
            assertTrue("idx=$i r=$actualR expect=$expectR", abs(actualR - expectR) <= 8)
        }
    }

    @Test
    fun `恒等表保留 alpha`() {
        val table = LvLutPreview.identity()
        val pixels = intArrayOf(0x00112233, 0x7F445566)
        LvLutPreview.applyPixels(pixels, table)
        // alpha 位必须原样保留（0x00 与 0x7F），只有 rgb 被表改写
        assertEquals(0x00, pixels[0] ushr 24)
        assertEquals(0x7F, pixels[1] ushr 24)
        // rgb 侧落在恒等表的量化步内：0x11 → ~0x11，0x44 → ~0x44
        assertTrue(abs(((pixels[0] ushr 16) and 0xFF) - 0x11) <= 8)
        assertTrue(abs(((pixels[1] ushr 16) and 0xFF) - 0x44) <= 8)
    }

    @Test
    fun `反转表真的反转`() {
        val table = LvLutPreview.bake { r, g, b -> ((255 - r) shl 16) or ((255 - g) shl 8) or (255 - b) }
        val pixels = intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())
        LvLutPreview.applyPixels(pixels, table)
        // 黑 → 白，白 → 黑（量化容差 8）
        assertTrue(((pixels[0] ushr 16) and 0xFF) >= 247)
        assertTrue(((pixels[0] ushr 8) and 0xFF) >= 247)
        assertTrue((pixels[0] and 0xFF) >= 247)
        assertTrue(((pixels[1] ushr 16) and 0xFF) <= 8)
        assertTrue((pixels[1] and 0xFF) <= 8)
    }

    @Test
    fun `烘焙表与 CubeLut 逐像素一致（量化步内）`() {
        val lut = CubeLut.parse(gammaCube())
        assertNotNull("测试用 .cube 必须能解析", lut)
        val cube = lut!!
        val table = LvLutPreview.bake { r, g, b -> cube.mapRgb(r, g, b) }

        // 抽样 27 个颜色网格点对比
        for (r in listOf(0, 64, 128, 192, 255)) {
            for (g in listOf(0, 128, 255)) {
                for (b in listOf(0, 128, 255)) {
                    val direct = cube.mapRgb(r, g, b)
                    val pixel = intArrayOf(0xFF000000.toInt() or (r shl 16) or (g shl 8) or b)
                    LvLutPreview.applyPixels(pixel, table)
                    val got = pixel[0] and 0xFFFFFF
                    val dr = abs(((got shr 16) and 0xFF) - ((direct shr 16) and 0xFF))
                    val dg = abs(((got shr 8) and 0xFF) - ((direct shr 8) and 0xFF))
                    val db = abs((got and 0xFF) - (direct and 0xFF))
                    // 单点查表用的是量化后的输入，回推误差最多一个量化步（16）
                    assertTrue("rgb=$r,$g,$b dr=$dr dg=$dg db=$db", dr <= 16 && dg <= 16 && db <= 16)
                }
            }
        }
    }

    @Test
    fun `大数组不越界`() {
        val table = LvLutPreview.identity()
        val pixels = IntArray(64 * 48) { 0xFF336699.toInt() }
        LvLutPreview.applyPixels(pixels, table)
        assertEquals(64 * 48, pixels.size)
    }

    @Test
    fun `查表比逐像素三线性快至少两倍（同像素数对比）`() {
        val lut = CubeLut.parse(gammaCube())!!
        val table = LvLutPreview.bake { r, g, b -> lut.mapRgb(r, g, b) }
        val n = 60_000
        val pixels = IntArray(n) { i -> 0xFF000000.toInt() or ((i * 37) and 0xFFFFFF) }
        val directSrc = IntArray(n) { i -> 0xFF000000.toInt() or ((i * 53) and 0xFFFFFF) }

        // JIT 预热：不预热的话第一次跑的是解释执行，测出来的是编译器不是算法
        repeat(3) {
            LvLutPreview.applyPixels(pixels.copyOf(), table)
            for (p in directSrc) lut.mapRgb((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
        }

        val t0 = System.nanoTime()
        LvLutPreview.applyPixels(pixels.copyOf(), table)
        val lookupNs = System.nanoTime() - t0

        val t1 = System.nanoTime()
        for (p in directSrc) lut.mapRgb((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
        val directNs = System.nanoTime() - t1

        assertTrue(
            "同样 $n 像素：查表 ${lookupNs / 1000}µs，三线性 ${directNs / 1000}µs",
            lookupNs * 2 < directNs
        )
    }

    @Test
    fun `烘焙强度 0 等于恒等表`() {
        // FR-60：强度 0 = 旁路，且与恒等表逐像素一致（不是"近似"）
        val cube = CubeLut.parse(gammaCube())!!
        val t0 = LvLutPreview.bakeLerp({ r, g, b -> cube.mapRgb(r, g, b) }, 0f)
        val ident = LvLutPreview.identity()
        for (i in t0.indices) assertEquals("idx=$i", ident[i], t0[i])
    }

    @Test
    fun `烘焙强度 1 等于全量 bake`() {
        val cube = CubeLut.parse(gammaCube())!!
        val full = LvLutPreview.bake { r, g, b -> cube.mapRgb(r, g, b) }
        val withStrength = LvLutPreview.bakeLerp({ r, g, b -> cube.mapRgb(r, g, b) }, 1f)
        for (i in full.indices) assertEquals("idx=$i", full[i], withStrength[i])
    }

    @Test
    fun `强度 0点5 落在原值与全量之间`() {
        val cube = CubeLut.parse(gammaCube())!!
        val half = LvLutPreview.bakeLerp({ r, g, b -> cube.mapRgb(r, g, b) }, 0.5f)
        // 中间灰度：gamma2.0 会把 64 提亮到 ~128，半强度应在两者之间
        val pixel = intArrayOf(0xFF404040.toInt())
        val src = pixel[0]
        LvLutPreview.applyPixels(pixel, half)
        val got = pixel[0] and 0xFF
        val fullPix = intArrayOf(src)
        LvLutPreview.applyPixels(fullPix, LvLutPreview.bake { r, g, b -> cube.mapRgb(r, g, b) })
        val full = fullPix[0] and 0xFF
        // 半强度 ≤ 全量，且 > 原始 64
        assertTrue("half=$got full=$full", got >= 0x40 && got <= full)
        assertTrue("half=$got 应显著高于原值 64", got > 0x40)
    }

    @Test
    fun `强度越界被夹取`() {
        val cube = CubeLut.parse(gammaCube())!!
        val neg = LvLutPreview.bakeLerp({ r, g, b -> cube.mapRgb(r, g, b) }, -3f)
        val ident = LvLutPreview.identity()
        for (i in neg.indices) assertEquals(ident[i], neg[i])
        val over = LvLutPreview.bakeLerp({ r, g, b -> cube.mapRgb(r, g, b) }, 9f)
        val full = LvLutPreview.bake { r, g, b -> cube.mapRgb(r, g, b) }
        for (i in over.indices) assertEquals(full[i], over[i])
    }

    /** 33 级 gamma 2.0 的 .cube 文本（自产，仅测试用）。 */
    private fun gammaCube(): String {
        val n = 33
        return buildString {
            appendLine("TITLE \"test gamma 2\"")
            appendLine("LUT_3D_SIZE $n")
            appendLine("DOMAIN_MIN 0.0 0.0 0.0")
            appendLine("DOMAIN_MAX 1.0 1.0 1.0")
            for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
                val rf = r.toDouble() / (n - 1)
                val gf = g.toDouble() / (n - 1)
                val bf = b.toDouble() / (n - 1)
                appendLine(
                    String.format(
                        java.util.Locale.US, "%.6f %.6f %.6f",
                        kotlin.math.sqrt(rf), kotlin.math.sqrt(gf), kotlin.math.sqrt(bf)
                    )
                )
            }
        }
    }
}
