package com.nikonlink.app.camera.liveview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-67：帧头 afMode 语义、可点性、模式名清单、误差判定。 */
class AfModeMapTest {

    @Test
    fun `三种已知帧头模式`() {
        assertEquals(AfModeMap.FrameMode.NORMAL, AfModeMap.frameMode(0))
        assertEquals(AfModeMap.FrameMode.SUBJECT, AfModeMap.frameMode(1))
        assertEquals(AfModeMap.FrameMode.AUTO_TRACK, AfModeMap.frameMode(2))
    }

    @Test
    fun `主体检测不可点，其余可点`() {
        assertTrue(AfModeMap.isTappable(0))
        assertFalse(AfModeMap.isTappable(1))
        assertTrue(AfModeMap.isTappable(2))
    }

    @Test
    fun `未知模式按可点处理不拦人`() {
        assertEquals(AfModeMap.FrameMode.UNKNOWN, AfModeMap.frameMode(9))
        assertTrue(AfModeMap.isTappable(9))
        assertEquals("未知模式", AfModeMap.label(9))
    }

    @Test
    fun `多点上限标记只有主体与自动区为真`() {
        assertFalse(AfModeMap.FrameMode.NORMAL.multiArea)
        assertTrue(AfModeMap.FrameMode.SUBJECT.multiArea)
        assertTrue(AfModeMap.FrameMode.AUTO_TRACK.multiArea)
    }

    @Test
    fun `模式名清单覆盖单体与自动区`() {
        val names = AfModeMap.FOCUS_MODE_NAMES
        assertTrue(names.size >= 20)
        assertTrue(names.any { it.contains("单次") })
        assertTrue(names.any { it.contains("3D") })
        assertTrue(names.any { it.contains("154") } == false)
        assertTrue(names.any { it.contains("153") })
    }

    @Test
    fun `误差判定在容差内与外`() {
        assertTrue(AfModeMap.withinTolerance(0.5f, 0.51f))
        assertTrue(AfModeMap.withinTolerance(0.5f, 0.48f))
        assertFalse(AfModeMap.withinTolerance(0.5f, 0.530f))
        assertEquals(0.02f, AfModeMap.TOLERANCE, 1e-6f)
    }
}
