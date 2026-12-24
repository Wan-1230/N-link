package com.nikonlink.app.camera.liveview

import com.nikonlink.app.shared.metrics.ApLvDiag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** FR-70：监看档位阶梯与 `0x1014` 取值域解析。 */
class LvProfileTierTest {

    private fun profile(cur: Int?, values: List<Int>) =
        LvProfileTier.Profile(current = cur, writable = true, values = values)

    @Test
    fun `有更小档时选最大的一档`() {
        val p = profile(3, listOf(1, 2, 3, 4, 5))
        assertEquals(2, LvProfileTier.nextSmaller(p))
    }

    @Test
    fun `已在最小档时无可降`() {
        val p = profile(1, listOf(1, 2, 3))
        assertNull(LvProfileTier.nextSmaller(p))
    }

    @Test
    fun `回退选更大的最小一档`() {
        val p = profile(2, listOf(1, 2, 3, 4))
        assertEquals(3, LvProfileTier.nextBigger(p))
    }

    @Test
    fun `带宽不足且有更小档才降档`() {
        val p = profile(3, listOf(1, 2, 3))
        assertTrue(LvProfileTier.shouldDowngrade(ApLvDiag.Cause.BANDWIDTH, p))
        assertFalse(LvProfileTier.shouldDowngrade(ApLvDiag.Cause.POWER_SAVE, p))
        assertFalse(LvProfileTier.shouldDowngrade(ApLvDiag.Cause.OK, p))
    }

    @Test
    fun `域未知或当前未知不降档`() {
        assertFalse(LvProfileTier.shouldDowngrade(ApLvDiag.Cause.BANDWIDTH, profile(null, listOf(1, 2))))
        assertFalse(LvProfileTier.shouldDowngrade(ApLvDiag.Cause.BANDWIDTH, profile(3, emptyList())))
    }

    @Test
    fun `允许域覆盖时分档更保守`() {
        val p = profile(4, listOf(1, 2, 3, 4))
        assertEquals(2, LvProfileTier.nextSmaller(p, allowed = listOf(1, 2)))
    }

    @Test
    fun `解析 0x1014 枚举域`() {
        // 构造：8 字节头 + form=0x02 + u16 count + count×u16（小端）
        val buf = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0, 0xD1AC.toShort())
        buf.putShort(2, 0x0004)      // UINT16
        buf.put(4, 0)                 // getSet
        buf.putInt(5, 3)              // 默认值
        buf.put(9, 0x02)              // form = Enumeration
        buf.putShort(10, 5)           // count
        listOf(1, 2, 3, 4, 5).forEachIndexed { i, v -> buf.putShort(12 + i * 2, v.toShort()) }
        assertEquals(listOf(1, 2, 3, 4, 5), LvProfileTier.parseValues(buf.array()))
    }

    @Test
    fun `解析非枚举应答返回空表`() {
        val buf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0, 0xD1AC.toShort())
        for (i in 8 until 16) buf.put(i, 0x09)
        assertTrue(LvProfileTier.parseValues(buf.array()).isEmpty())
    }

    @Test
    fun `空输入不崩`() {
        assertTrue(LvProfileTier.parseValues(null).isEmpty())
        assertTrue(LvProfileTier.parseValues(ByteArray(4)).isEmpty())
    }

    @Test
    fun `描述文案覆盖三种状态`() {
        assertTrue(LvProfileTier.describe(profile(null, emptyList()), null).contains("未知"))
        assertTrue(LvProfileTier.describe(profile(1, listOf(1)), null).contains("无更小档"))
        assertTrue(LvProfileTier.describe(profile(3, listOf(1, 2, 3)), 2).contains("3 → 目标 2"))
    }
}
