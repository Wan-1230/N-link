package com.nikonlink.app.device.ptp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-75：新操作码探测清单与「宣告 ≠ 可用」判定。 */
class OpcodeProbeTest {

    private val codes = listOf(0x941C, 0x9428, 0x9424, 0x9425, 0x941E, 0x9439)

    @Test
    fun `清单覆盖六条码且不重复`() {
        val list = OpcodeProbe.ENTRIES.map { it.code }
        assertEquals(6, list.size)
        assertEquals(codes.sorted(), list.sorted())
        assertEquals(list.distinct(), list)
    }

    @Test
    fun `每条都有名称与用途`() {
        OpcodeProbe.ENTRIES.forEach {
            assertTrue(it.name.isNotBlank())
            assertTrue(it.purpose.isNotBlank())
        }
    }

    @Test
    fun `宣告的码可探测`() {
        val advertised = setOf(0x941C, 0x9424)
        assertEquals(OpcodeProbe.Status.ADVERTISED, OpcodeProbe.status(0x941C, advertised))
        assertTrue(OpcodeProbe.shouldProbe(0x941C, advertised))
        assertTrue(OpcodeProbe.shouldProbe(0x9424, advertised))
    }

    @Test
    fun `未宣告的码不探测`() {
        val advertised = setOf(0x941C)
        assertEquals(OpcodeProbe.Status.NOT_ADVERTISED, OpcodeProbe.status(0x9428, advertised))
        assertFalse(OpcodeProbe.shouldProbe(0x9428, advertised))
    }

    @Test
    fun `能力表未知时不拦`() {
        assertEquals(OpcodeProbe.Status.UNKNOWN, OpcodeProbe.status(0x941C, null))
        assertTrue(OpcodeProbe.shouldProbe(0x941C, null))
    }

    @Test
    fun `报告包含表格与结论列`() {
        val rep = OpcodeProbe.report(setOf(0x941C, 0x9428))
        assertTrue(rep.contains("| 操作码 |"))
        assertTrue(rep.contains("0x941C"))
        assertTrue(rep.contains("已宣告"))
        assertTrue(rep.contains("未宣告"))
        assertTrue(rep.contains("宣告 ≠ 可用"))
    }

    @Test
    fun `空能力表时全部按未宣告`() {
        assertFalse(OpcodeProbe.shouldProbe(0x941C, emptySet()))
    }
}
