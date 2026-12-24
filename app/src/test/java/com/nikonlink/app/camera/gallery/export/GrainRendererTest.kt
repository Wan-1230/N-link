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
}
