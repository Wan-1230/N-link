package com.nikonlink.app.shared.metrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-69：AP 监看分诊规则（带宽/省电/命令排队/解码/正常/未知）。 */
class ApLvDiagTest {

    @Test
    fun `带宽不足：帧大且慢`() {
        val v = ApLvDiag.diagnose(ApLvDiag.Sample(msFrame = 180.0, kbFrame = 260.0, overrunPct = 70.0))
        assertEquals(ApLvDiag.Cause.BANDWIDTH, v.cause)
        assertTrue(v.action.contains("0xD1AC"))
    }

    @Test
    fun `带宽不足且协商速率低时提示换频段`() {
        val v = ApLvDiag.diagnose(
            ApLvDiag.Sample(msFrame = 150.0, kbFrame = 200.0, linkMbps = 11)
        )
        assertEquals(ApLvDiag.Cause.BANDWIDTH, v.cause)
        assertTrue(v.action.contains("Mbps"))
    }

    @Test
    fun `WifiLock 未持有判省电`() {
        val v = ApLvDiag.diagnose(
            ApLvDiag.Sample(msFrame = 70.0, kbFrame = 40.0, lockSession = true, lockStream = false)
        )
        assertEquals(ApLvDiag.Cause.POWER_SAVE, v.cause)
        assertTrue(v.action.contains("WifiLock"))
    }

    @Test
    fun `帧不大但超轮率高判省电抖动`() {
        val v = ApLvDiag.diagnose(
            ApLvDiag.Sample(msFrame = 70.0, kbFrame = 40.0, overrunPct = 45.0, lockSession = true, lockStream = true)
        )
        assertEquals(ApLvDiag.Cause.POWER_SAVE, v.cause)
    }

    @Test
    fun `超轮极高但帧小判命令排队`() {
        val v = ApLvDiag.diagnose(
            ApLvDiag.Sample(msFrame = 85.0, kbFrame = 40.0, overrunPct = 75.0, lockSession = true, lockStream = true)
        )
        assertEquals(ApLvDiag.Cause.COMMAND_QUEUE, v.cause)
    }

    @Test
    fun `上屏率低判解码`() {
        val v = ApLvDiag.diagnose(
            ApLvDiag.Sample(msFrame = 70.0, kbFrame = 40.0, decodeDeliveredRatio = 0.6)
        )
        assertEquals(ApLvDiag.Cause.DECODE, v.cause)
    }

    @Test
    fun `档位已写但仍慢判相机侧`() {
        val v = ApLvDiag.diagnose(
            ApLvDiag.Sample(msFrame = 150.0, kbFrame = 30.0, profileWritten = true,
                lockSession = true, lockStream = true)
        )
        assertEquals(ApLvDiag.Cause.CAMERA_SIDE, v.cause)
        assertTrue(v.action.contains("lv_profile"))
    }

    @Test
    fun `正常帧耗时判 OK`() {
        val v = ApLvDiag.diagnose(ApLvDiag.Sample(msFrame = 65.0, kbFrame = 40.0, overrunPct = 10.0))
        assertEquals(ApLvDiag.Cause.OK, v.cause)
    }

    @Test
    fun `缺数据不误报`() {
        val v = ApLvDiag.diagnose(ApLvDiag.Sample())
        assertEquals(ApLvDiag.Cause.UNKNOWN, v.cause)
        assertTrue(v.action.contains("AP"))
    }

    @Test
    fun `单行文案格式包含原因与动作`() {
        val line = ApLvDiag.line(ApLvDiag.Sample(msFrame = 200.0, kbFrame = 300.0))
        assertTrue(line.startsWith("[BANDWIDTH]"))
        assertTrue(line.contains("→"))
    }
}
