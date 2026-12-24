package com.nikonlink.app.camera.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-86：图传分诊（不支持分段 / 32 位上限 / 瞬时抖动 / 通道回退 / 未凑齐）。 */
class XferDiagTest {

    @Test
    fun `不支持分段优先于其它原因`() {
        val v = XferDiag.diagnose(
            XferDiag.Sample(unsupportedPartial = 1, beyond32Bit = 2, transientDisconnect = 3)
        )
        assertEquals(XferDiag.Cause.UNSUPPORTED_PARTIAL, v.cause)
        assertTrue(v.action.contains("整取"))
    }

    @Test
    fun `超出 32 位范围给出 0x9431 指引`() {
        val v = XferDiag.diagnose(XferDiag.Sample(beyond32Bit = 4))
        assertEquals(XferDiag.Cause.BEYOND_32BIT, v.cause)
        assertTrue(v.action.contains("0x9431"))
    }

    @Test
    fun `瞬时抖动不是真断链`() {
        val v = XferDiag.diagnose(XferDiag.Sample(transientDisconnect = 5))
        assertEquals(XferDiag.Cause.FLAKY_LINK, v.cause)
        assertTrue(v.action.contains("不是真断链"))
    }

    @Test
    fun `通道回退指出排查方向`() {
        val v = XferDiag.diagnose(XferDiag.Sample(channelFallback = 2))
        assertEquals(XferDiag.Cause.CHANNEL_FALLBACK, v.cause)
        assertTrue(v.action.contains("USB"))
        assertTrue(v.action.contains("WiFi"))
    }

    @Test
    fun `字节未凑齐提示保留可续`() {
        val v = XferDiag.diagnose(XferDiag.Sample(incomplete = 3, total = 10))
        assertEquals(XferDiag.Cause.INCOMPLETE, v.cause)
        assertTrue(v.action.contains(".part"))
    }

    @Test
    fun `完全无数据时判未知`() {
        val v = XferDiag.diagnose(XferDiag.Sample())
        assertEquals(XferDiag.Cause.UNKNOWN, v.cause)
        assertTrue(v.action.contains("传输"))
    }

    @Test
    fun `有传输但无异常事件判 OK`() {
        val v = XferDiag.diagnose(XferDiag.Sample(total = 5))
        assertEquals(XferDiag.Cause.OK, v.cause)
    }

    @Test
    fun `单行文案带方括号原因`() {
        val line = XferDiag.line(XferDiag.Sample(transientDisconnect = 1))
        assertTrue(line.startsWith("[FLAKY_LINK]"))
        assertTrue(line.contains("→"))
    }
}
