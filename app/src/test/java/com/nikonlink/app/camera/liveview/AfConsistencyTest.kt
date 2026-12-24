package com.nikonlink.app.camera.liveview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-68：对焦点一致性判定与矩阵骨架。 */
class AfConsistencyTest {

    private fun rect(cx: Float, cy: Float, w: Float = 0.1f, h: Float = 0.1f) =
        LiveViewHeader.NormalizedRect(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)

    @Test
    fun `四角与中心都在容差内则通过`() {
        val pairs = listOf(
            AfConsistency.Pair(0.1f, 0.1f, rect(0.105f, 0.098f)),
            AfConsistency.Pair(0.9f, 0.1f, rect(0.895f, 0.103f)),
            AfConsistency.Pair(0.1f, 0.9f, rect(0.102f, 0.898f)),
            AfConsistency.Pair(0.9f, 0.9f, rect(0.901f, 0.899f)),
            AfConsistency.Pair(0.5f, 0.5f, rect(0.5f, 0.5f))
        )
        val v = AfConsistency.evaluate(pairs)
        assertTrue(v.note, v.passed)
        assertEquals(5, v.samples)
    }

    @Test
    fun `中心偏差超过 2% 判失败`() {
        val v = AfConsistency.evaluate(listOf(AfConsistency.Pair(0.5f, 0.5f, rect(0.55f, 0.5f))))
        assertFalse(v.passed)
        assertTrue(v.note.contains("中心超差"))
    }

    @Test
    fun `取最坏方向而不是平均`() {
        // 一个格偏 5%，其余全准 → 仍必须判失败（平均会把问题抹平）
        val pairs = listOf(
            AfConsistency.Pair(0.5f, 0.5f, rect(0.5f, 0.5f)),
            AfConsistency.Pair(0.5f, 0.5f, rect(0.5f, 0.5f)),
            AfConsistency.Pair(0.5f, 0.5f, rect(0.55f, 0.5f))
        )
        val v = AfConsistency.evaluate(pairs)
        assertFalse(v.passed)
        assertTrue(v.maxCenterDelta > 0.04f)
    }

    @Test
    fun `宽度或高度退化成线判形状异常`() {
        // 偏移量读错位的典型表现：width 巨大、height 极小
        val bad = LiveViewHeader.NormalizedRect(0.4f, 0.495f, 0.6f, 0.505f)
        val v = AfConsistency.evaluate(listOf(AfConsistency.Pair(0.5f, 0.5f, bad)))
        assertFalse(v.passed)
        assertTrue(v.note.contains("形状异常"))
    }

    @Test
    fun `无样本判失败而不是通过`() {
        val v = AfConsistency.evaluate(emptyList())
        assertFalse(v.passed)
        assertTrue(v.note.contains("无样本"))
    }

    @Test
    fun `默认矩阵 54 格`() {
        assertEquals(3 * 3 * 2 * 3, AfConsistency.matrix().size)
    }

    @Test
    fun `漏格必须显式列出`() {
        val all = AfConsistency.matrix()
        val ran = setOf(all[0].label, all[1].label)
        val missing = AfConsistency.missing(all, ran)
        assertEquals(all.size - 2, missing.size)
        val text = AfConsistency.report(all, mapOf(all[0].label to AfConsistency.evaluate(emptyList())))
        assertTrue(text.contains("未跑"))
        assertTrue(text.contains("不得声称"))
    }

    @Test
    fun `报告中通过失败未跑三态都可区分`() {
        val all = AfConsistency.matrix(zooms = listOf(1f), orientations = listOf("横屏"), afModes = listOf("单点"))
        val ok = AfConsistency.evaluate(listOf(AfConsistency.Pair(0.5f, 0.5f, rect(0.5f, 0.5f))))
        val text = AfConsistency.report(
            all,
            mapOf("AP 1.0x 横屏 单点" to ok, "STA 1.0x 横屏 单点" to AfConsistency.evaluate(emptyList()))
        )
        assertTrue(text.contains("| AP 1.0x 横屏 单点 | 通过 |"))
        assertTrue(text.contains("| STA 1.0x 横屏 单点 | 失败 |"))
        assertTrue(text.contains("| USB 1.0x 横屏 单点 | 未跑 |"))
    }

    @Test
    fun `分组标签与矩阵格子拼法一致`() {
        // 这是「跑了却显示未跑」的唯一防线：现场攒样本时用的是
        // "$channel $zoomText $orientation $mode" 拼法，矩阵生成也必须是同一套。
        val all = AfConsistency.matrix(zooms = listOf(1f), orientations = listOf("横屏"), afModes = listOf("单点"))
        val cell = all.first { it.channel == "AP" }
        assertEquals("AP 1.0x 横屏 单点", cell.label)
        // 现场侧的拼法（与 LiveViewManager.recordAfConsistencySample 一致）
        val zoom = 1f
        val zoomText = if (zoom % 1f == 0f) "${zoom.toInt()}.0x" else "${zoom}x"
        val onSite = "AP $zoomText 横屏 单点"
        assertEquals(cell.label, onSite)
    }

    @Test
    fun `3 倍缩放拼出 3x 而不是 3dot0x`() {
        val all = AfConsistency.matrix()
        assertTrue(all.any { it.label.contains("3.0x") })
    }
}
