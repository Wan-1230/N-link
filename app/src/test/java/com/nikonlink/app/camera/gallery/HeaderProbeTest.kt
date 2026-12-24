package com.nikonlink.app.camera.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-81：渐进式头部阶梯与「够用即停」。 */
class HeaderProbeTest {

    @Test
    fun `阶梯是 8 档且递增`() {
        assertEquals(8, HeaderProbe.LADDER.size)
        assertTrue(HeaderProbe.LADDER.toList().zipWithNext().all { (a, b) -> a < b })
        assertEquals(245760, HeaderProbe.LADDER.first())
        assertEquals(16777216, HeaderProbe.LADDER.last())
    }

    @Test
    fun `下一步补读是差分而不是重取`() {
        assertEquals(245760, HeaderProbe.nextReadSize(0, 10_000_000))
        assertEquals(262144 - 245760, HeaderProbe.nextReadSize(245760, 10_000_000))
        assertEquals(0, HeaderProbe.nextReadSize(16777216, 20_000_000))
    }

    @Test
    fun `文件比档位小时按文件大小封顶`() {
        assertEquals(100_000, HeaderProbe.nextReadSize(0, 100_000))
        assertEquals(0, HeaderProbe.nextReadSize(50_000, 40_000))
    }

    @Test
    fun `TIFF 头足够时判为可解析`() {
        // II*\0 + IFD0 offset=8 + count=1 + 一整条 12 字节条目
        val tiff = ByteArray(8 + 2 + 12) { 0 }
        tiff[0] = 'I'.code.toByte(); tiff[1] = 'I'.code.toByte()
        tiff[2] = 42; tiff[3] = 0
        tiff[4] = 8; tiff[5] = 0; tiff[6] = 0; tiff[7] = 0
        tiff[8] = 1; tiff[9] = 0
        assertTrue(HeaderProbe.isSufficient(tiff))
    }

    @Test
    fun `TIFF IFD 越界时判为不够`() {
        val tiff = ByteArray(8 + 2) { 0 }
        tiff[0] = 'I'.code.toByte(); tiff[1] = 'I'.code.toByte()
        tiff[2] = 42
        tiff[4] = 8
        tiff[8] = 5; tiff[9] = 0 // 声明 5 条却没有条目数据
        assertFalse(HeaderProbe.isSufficient(tiff))
    }

    @Test
    fun `JPEG 出现 SOS 即够`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02)
        assertTrue(HeaderProbe.isSufficient(jpeg))
    }

    @Test
    fun `JPEG 完整 APP1 段即够`() {
        // SOI + APP1(len=0x0008) + 6 字节载荷
        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x08,
            1, 2, 3, 4, 5, 6
        )
        assertTrue(HeaderProbe.isSufficient(jpeg))
    }

    @Test
    fun `只有 SOI 没有段时不够`() {
        assertFalse(HeaderProbe.isSufficient(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0)))
        assertFalse(HeaderProbe.isSufficient(ByteArray(0)))
    }
}

/** FR-81：4MB LRU 缓存。 */
class HeaderCacheTest {

    @Test
    fun `命中与容量上限`() {
        val cache = HeaderCache(capacityBytes = 1000)
        assertTrue(cache.put(1, ByteArray(400)))
        assertTrue(cache.put(2, ByteArray(400)))
        assertEquals(800, cache.totalBytes())
        // 再加一条会挤掉最旧的
        assertTrue(cache.put(3, ByteArray(400)))
        assertTrue(cache.totalBytes() <= 1000)
        assertNull(cache.get(1))
        assertTrue(cache.get(3) != null)
    }

    @Test
    fun `单条超过 4MB 不入缓存`() {
        val cache = HeaderCache()
        assertFalse(cache.put(7, ByteArray(HeaderCache.MAX_ENTRY + 1)))
        assertEquals(0, cache.size())
    }

    @Test
    fun `clear 与 remove`() {
        val cache = HeaderCache()
        cache.put(1, ByteArray(10))
        cache.put(2, ByteArray(10))
        cache.remove(1)
        assertEquals(1, cache.size())
        cache.clear()
        assertEquals(0, cache.size())
    }
}

/** FR-83：返回码分类与范围校验。 */
class PartialFailureTest {

    @Test
    fun `返回码三分`() {
        assertEquals(PartialFailure.Outcome.OK, PartialFailure.classify(0x2001))
        assertEquals(PartialFailure.Outcome.BUSY_RETRY, PartialFailure.classify(0x2019))
        assertEquals(PartialFailure.Outcome.UNSUPPORTED, PartialFailure.classify(0x2005))
        assertEquals(PartialFailure.Outcome.LINK_BROKEN, PartialFailure.classify(0x2009))
    }

    @Test
    fun `异常消息兜底分类`() {
        assertEquals(PartialFailure.Outcome.UNSUPPORTED, PartialFailure.classifyMessage("partial unsupported"))
        assertEquals(PartialFailure.Outcome.BUSY_RETRY, PartialFailure.classifyMessage("DeviceBusy"))
        assertEquals(PartialFailure.Outcome.LINK_BROKEN, PartialFailure.classifyMessage("socket closed"))
    }

    @Test
    fun `范围校验拒绝越界 offset 与超长 chunk`() {
        assertTrue(PartialFailure.isRangeValid(0, 1024, 4096))
        assertTrue(PartialFailure.isRangeValid(3072, 1024, 4096))
        assertFalse(PartialFailure.isRangeValid(4096, 1024, 4096))
        assertFalse(PartialFailure.isRangeValid(0, 8192, 4096))
        assertFalse(PartialFailure.isRangeValid(-1, 1024, 4096))
        assertFalse(PartialFailure.isRangeValid(0, 0, 4096))
    }

    @Test
    fun `会话记忆一旦置位保持到 reset`() {
        val m = PartialFailure.Memory()
        assertFalse(m.unsupported)
        m.note(PartialFailure.Outcome.UNSUPPORTED)
        assertTrue(m.unsupported)
        m.note(PartialFailure.Outcome.OK)
        assertTrue(m.unsupported)
        m.reset()
        assertFalse(m.unsupported)
    }
}

/** FR-82：自适应分块升降档与 hysteresis。 */
class AdaptiveChunkTest {

    @Test
    fun `连续快块三次后升一档`() {
        val c = AdaptiveChunk(1024 * 1024)
        val fast = 200L to 1024 * 1024 // 1MB / 200ms ≈ 5MB/s
        // 需要 ≥6MB/s：1MB/150ms ≈ 6.8MB/s
        repeat(3) { c.onBlock(true, 150L, 1024 * 1024) }
        assertTrue("current=${c.current}", c.current > 1024 * 1024)
    }

    @Test
    fun `失败立即降档`() {
        val c = AdaptiveChunk(4 * 1024 * 1024)
        c.onBlock(false, 0L, 0)
        assertTrue(c.current < 4 * 1024 * 1024)
    }

    @Test
    fun `busy 与 unsupported 都降档`() {
        val a = AdaptiveChunk(4 * 1024 * 1024)
        a.onBlock(true, 100L, 1024 * 1024, busy = true)
        assertTrue(a.current < 4 * 1024 * 1024)
        val b = AdaptiveChunk(4 * 1024 * 1024)
        b.onBlock(true, 100L, 1024 * 1024, unsupported = true)
        assertTrue(b.current < 4 * 1024 * 1024)
    }

    @Test
    fun `慢块不升档`() {
        val c = AdaptiveChunk(1024 * 1024)
        repeat(5) { c.onBlock(true, 2000L, 1024 * 1024) } // 0.5MB/s
        assertEquals(1024 * 1024, c.current)
    }

    @Test
    fun `降档有下限不越界`() {
        val c = AdaptiveChunk(262144) // 已在最小档
        repeat(5) { c.onBlock(false, 0L, 0) }
        assertTrue(c.current >= 245760)
    }

    @Test
    fun `升档有上限`() {
        val c = AdaptiveChunk(16 * 1024 * 1024)
        repeat(9) { c.onBlock(true, 100L, 16 * 1024 * 1024) }
        assertTrue(c.current <= 16 * 1024 * 1024)
    }

    @Test
    fun `msPerKb 计算`() {
        val c = AdaptiveChunk()
        assertEquals(1.0, c.msPerKb(1024L, 1024 * 1024), 0.0001)
        assertEquals(0.0, c.msPerKb(0L, 1024), 0.0001)
    }
}
