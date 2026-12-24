package com.nikonlink.app.camera.liveview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-66：AF 属性标定判定（变化性 + 单调同向 + 报告）。 */
class AfCalibrationTest {

    private fun bytes(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())

    /** 造 n 个样本：codeA 随 tapX 线性变化，codeB 恒定，codeC 乱序。 */
    private fun samples(n: Int = 8): List<AfCalibration.Sample> {
        val out = ArrayList<AfCalibration.Sample>()
        val noise = intArrayOf(3, 9, 1, 7, 2, 8, 0, 5)
        for (i in 0 until n) {
            val tap = (i + 0.5f) / n
            out.add(
                AfCalibration.Sample(
                    readings = mapOf(
                        0xD007 to bytes(100 + i * 300),   // 随点击单调增
                        0xD008 to bytes(42),              // 恒定
                        0xD061 to bytes(noise[i] * 1000)  // 乱序
                    ),
                    tapX = tap,
                    echoX = tap + 0.01f
                )
            )
        }
        return out
    }

    @Test
    fun `随点击单调变化的码被标定`() {
        val v = AfCalibration.evaluate(0xD007, "AF Point", samples())
        assertTrue(v.varies)
        assertTrue(v.monotonic)
        assertTrue(v.verified)
        assertTrue(v.note.contains("单调"))
    }

    @Test
    fun `恒定取值不标定`() {
        val v = AfCalibration.evaluate(0xD008, "AF Mode", samples())
        assertFalse(v.varies)
        assertFalse(v.verified)
        assertTrue(v.note.contains("与点击无关"))
    }

    @Test
    fun `乱序变化不算同向`() {
        val v = AfCalibration.evaluate(0xD061, "AF Area vendor", samples())
        assertTrue(v.varies)
        assertFalse(v.monotonic)
        assertFalse(v.verified)
    }

    @Test
    fun `样本不足时不标定`() {
        val v = AfCalibration.evaluate(0xD007, "AF Point", samples().take(3))
        assertFalse(v.verified)
        assertTrue(v.note.contains("样本不足"))
    }

    @Test
    fun `缺该码读数的样本被跳过`() {
        val v = AfCalibration.evaluate(0xFFFF, "missing", samples())
        assertFalse(v.verified)
        assertEquals(0, v.samples)
    }

    @Test
    fun `evaluateAll 把可标定的排在最前并给出唯一选择`() {
        val cands = listOf(
            AfReadback.Candidate(0xD007, "AF Point"),
            AfReadback.Candidate(0xD008, "AF Mode"),
            AfReadback.Candidate(0xD061, "vendor")
        )
        val all = AfCalibration.evaluateAll(samples(), cands)
        assertEquals(0xD007, all.first().code)
        assertTrue(all.first().verified)
        val picked = AfCalibration.pickVerified(all)
        assertEquals(0xD007, picked!!.code)
    }

    @Test
    fun `无可用码时 pickVerified 返回 null 且报告说明降级`() {
        val cands = listOf(
            AfReadback.Candidate(0xD008, "AF Mode"),
            AfReadback.Candidate(0xD061, "vendor")
        )
        val all = AfCalibration.evaluateAll(samples(), cands)
        assertNull(AfCalibration.pickVerified(all))
        val rep = AfCalibration.report(all)
        assertTrue(rep.contains("未找到可标定的码"))
        assertTrue(rep.contains("不做假框"))
    }

    @Test
    fun `报告包含表格与建议行`() {
        val cands = listOf(AfReadback.Candidate(0xD007, "AF Point"))
        val rep = AfCalibration.report(AfCalibration.evaluateAll(samples(), cands))
        assertTrue(rep.contains("| 属性码 |"))
        assertTrue(rep.contains("0xD007"))
        assertTrue(rep.contains("建议标定码"))
    }

    @Test
    fun `numeric 取前四字节大端`() {
        assertEquals(0x1234L, AfCalibration.numeric(byteArrayOf(0x12, 0x34)))
        assertEquals(0x12345678L, AfCalibration.numeric(byteArrayOf(0x12, 0x34, 0x56, 0x78)))
        assertEquals(0x12L, AfCalibration.numeric(byteArrayOf(0x12)))
        assertNull(AfCalibration.numeric(null))
        assertNull(AfCalibration.numeric(ByteArray(0)))
    }

    @Test
    fun `反向单调也能识别`() {
        val list = (0 until 8).map { i ->
            AfCalibration.Sample(
                readings = mapOf(0xD1A2 to bytes(800 - i * 90)),
                tapX = (i + 0.5f) / 8,
                echoX = null
            )
        }
        val v = AfCalibration.evaluate(0xD1A2, "LV AF state", list)
        assertTrue(v.verified)
    }
}
