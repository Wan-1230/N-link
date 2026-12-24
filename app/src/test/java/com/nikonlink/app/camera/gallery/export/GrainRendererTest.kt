package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-63：颗粒固定种子可复现、强度 0 恒等、暗部加权。 */
class GrainRendererTest {

    private val w = 8
    private val h = 6
    private val flat = IntArray(w * h) { 0xFF404040.toInt() }

    @Test
    fun `强度为零返回原样`() {
        val out = GrainRenderer.applyToPixels(flat, w, h, 0)
        assertTrue(flat.contentEquals(out))
        assertTrue(flat !== out) // 返回副本，免得调用方误以为原地改
    }

    @Test
    fun `同参数两次输出逐像素一致`() {
        val a = GrainRenderer.applyToPixels(flat, w, h, 40)
        val b = GrainRenderer.applyToPixels(flat, w, h, 40)
        assertTrue(GrainRenderer.deterministic(a, b))
    }

    @Test
    fun `不同种子输出不同`() {
        val a = GrainRenderer.applyToPixels(flat, w, h, 40, seed = 1)
        val b = GrainRenderer.applyToPixels(flat, w, h, 40, seed = 2)
        assertTrue(!GrainRenderer.deterministic(a, b))
    }

    @Test
    fun `颗粒确实改变像素且幅度受强度约束`() {
        val out = GrainRenderer.applyToPixels(flat, w, h, 100, seed = 7)
        var changed = 0
        var maxDelta = 0
        for (i in flat.indices) {
            val dr = ((out[i] ushr 16) and 0xFF) - ((flat[i] ushr 16) and 0xFF)
            if (dr != 0) changed++
            maxDelta = maxOf(maxDelta, kotlin.math.abs(dr))
        }
        assertTrue(changed > 0)
        assertTrue("maxDelta=$maxDelta", maxDelta <= 36)
    }

    @Test
    fun `暗部颗粒幅度大于亮部`() {
        val dark = IntArray(w * h) { 0xFF101010.toInt() }
        val bright = IntArray(w * h) { 0xFFF0F0F0.toInt() }
        val d = GrainRenderer.applyToPixels(dark, w, h, 100, seed = 5)
        val b = GrainRenderer.applyToPixels(bright, w, h, 100, seed = 5)
        val dMax = d.maxOf { kotlin.math.abs(((it ushr 16) and 0xFF) - 0x10) }
        val bMax = b.maxOf { kotlin.math.abs(((it ushr 16) and 0xFF) - 0xF0) }
        assertTrue("dark=$dMax bright=$bMax", dMax > bMax)
    }

    @Test
    fun `强度越界被夹到 0 到 100`() {
        val a = GrainRenderer.applyToPixels(flat, w, h, 100, seed = 3)
        val b = GrainRenderer.applyToPixels(flat, w, h, 999, seed = 3)
        assertTrue(GrainRenderer.deterministic(a, b))
        assertEquals(a.size, b.size)
    }

    @Test
    fun `粗度 1 与旧默认逐像素一致`() {
        // 默认粗度 1 必须与旧行为逐像素相同（不传参 = 不改变旧导出）
        val a = GrainRenderer.applyToPixels(flat, w, h, 40, seed = 9)
        val b = GrainRenderer.applyToPixels(flat, w, h, 40, seed = 9, coarseness = 1)
        assertTrue(GrainRenderer.deterministic(a, b))
    }

    @Test
    fun `粗度大于 1 时块内像素变化一致`() {
        val c = GrainRenderer.applyToPixels(flat, w, h, 80, seed = 11, coarseness = 2)
        // 2×2 块内：同一行的相邻两像素应该得到相同增量
        for (y in 0 until h) {
            for (x in 0 until w step 2) {
                val i = y * w + x
                val j = y * w + x + 1
                val di = ((c[i] ushr 16) and 0xFF) - 0x40
                val dj = ((c[j] ushr 16) and 0xFF) - 0x40
                assertEquals("y=$y x=$x", di, dj)
            }
        }
    }

    @Test
    fun `粗度 4 与粗度 1 输出不同`() {
        val fine = GrainRenderer.applyToPixels(flat, w, h, 60, seed = 13, coarseness = 1)
        val coarse = GrainRenderer.applyToPixels(flat, w, h, 60, seed = 13, coarseness = 4)
        assertTrue(!GrainRenderer.deterministic(fine, coarse))
    }

    @Test
    fun `亮部权重 0 时亮部几乎无颗粒`() {
        val bright = IntArray(w * h) { 0xFFF5F5F5.toInt() }
        val out = GrainRenderer.applyToPixels(bright, w, h, 100, seed = 17, highlightShare = 0)
        val maxDelta = out.maxOf { kotlin.math.abs(((it ushr 16) and 0xFF) - 0xF5) }
        // 亮部权重 0% → weight=1-luma ≈ 0.04，最大幅度 36×0.04 ≈ 1.4 → 取整后 ≤1
        assertTrue("maxDelta=$maxDelta", maxDelta <= 1)
    }

    @Test
    fun `亮部权重 100 时亮部与暗部同重`() {
        val dark = IntArray(w * h) { 0xFF303030.toInt() }
        val bright = IntArray(w * h) { 0xFFC0C0C0.toInt() }
        val d = GrainRenderer.applyToPixels(dark, w, h, 100, seed = 19, highlightShare = 100)
        val b = GrainRenderer.applyToPixels(bright, w, h, 100, seed = 19, highlightShare = 100)
        val dMax = d.maxOf { kotlin.math.abs(((it ushr 16) and 0xFF) - 0x30) }
        val bMax = b.maxOf { kotlin.math.abs(((it ushr 16) and 0xFF) - 0xC0) }
        assertEquals(dMax, bMax)
    }

    @Test
    fun `粗度越界被夹到 1 到 4`() {
        val a = GrainRenderer.applyToPixels(flat, w, h, 50, seed = 23, coarseness = 0)
        val b = GrainRenderer.applyToPixels(flat, w, h, 50, seed = 23, coarseness = 1)
        assertTrue(GrainRenderer.deterministic(a, b))
        val c = GrainRenderer.applyToPixels(flat, w, h, 50, seed = 23, coarseness = 99)
        val d = GrainRenderer.applyToPixels(flat, w, h, 50, seed = 23, coarseness = 4)
        assertTrue(GrainRenderer.deterministic(c, d))
    }
}
