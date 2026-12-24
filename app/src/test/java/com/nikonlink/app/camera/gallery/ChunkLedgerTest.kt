package com.nikonlink.app.camera.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-80/84：分段写入的偏移记账（成败判定 / 半块截断 / 尾判 / 偏移不倒退）。 */
class ChunkLedgerTest {

    @Test
    fun `正常写入推进偏移`() {
        val r = ChunkLedger.settle(offsetBefore = 1000, offsetAfter = 5000, commandOk = true)
        assertEquals(ChunkLedger.Outcome.WRITTEN, r.outcome)
        assertEquals(4000, r.written)
        assertEquals(5000, r.nextOffset)
    }

    @Test
    fun `相机 OK 但零字节判文件尾而不是错误`() {
        // 判成错误会无限重试；这是"取完了"的唯一可靠信号
        val r = ChunkLedger.settle(1000, 1000, commandOk = true)
        assertEquals(ChunkLedger.Outcome.END_OF_FILE, r.outcome)
        assertEquals(0, r.written)
        assertEquals(1000, r.nextOffset)
    }

    @Test
    fun `命令失败但落了半块要回退到起点`() {
        // 半块 + 下一次从头写 = 拼出重复字节，文件大小对但内容坏
        val r = ChunkLedger.settle(offsetBefore = 2000, offsetAfter = 3500, commandOk = false)
        assertEquals(ChunkLedger.Outcome.TRUNCATED_RETRY, r.outcome)
        assertEquals(1500, r.written)
        assertEquals(2000, r.nextOffset)
    }

    @Test
    fun `命令失败且没写直接重试同一起点`() {
        val r = ChunkLedger.settle(2000, 2000, commandOk = false)
        assertEquals(ChunkLedger.Outcome.FAILED_NO_WRITE, r.outcome)
        assertEquals(0, r.written)
        assertEquals(2000, r.nextOffset)
    }

    @Test
    fun `偏移倒退不产生负增量`() {
        // 文件系统异常/时钟问题导致 size() 变小：按"没写"处理，绝不产生负数偏移
        val r = ChunkLedger.settle(offsetBefore = 5000, offsetAfter = 3000, commandOk = true)
        assertEquals(ChunkLedger.Outcome.END_OF_FILE, r.outcome)
        assertEquals(0, r.written)
        assertEquals(5000, r.nextOffset)
    }

    @Test
    fun `偏移倒退在失败时也不算出负增量`() {
        val r = ChunkLedger.settle(5000, 3000, commandOk = false)
        assertEquals(ChunkLedger.Outcome.FAILED_NO_WRITE, r.outcome)
        assertEquals(5000, r.nextOffset)
    }

    @Test
    fun `取完判定用大于等于`() {
        assertTrue(ChunkLedger.isComplete(1000, 1000))
        // 相机多回填充字节也不该死循环
        assertTrue(ChunkLedger.isComplete(1004, 1000))
        assertFalse(ChunkLedger.isComplete(999, 1000))
    }

    @Test
    fun `未知大小不判完成`() {
        assertFalse(ChunkLedger.isComplete(0, 0))
        assertFalse(ChunkLedger.isComplete(100, 0))
    }

    @Test
    fun `多块累加后偏移单调不倒退`() {
        var offset = 0L
        var size = 0L
        repeat(5) {
            size += 4096
            val r = ChunkLedger.settle(offset, size, commandOk = true)
            assertEquals(ChunkLedger.Outcome.WRITTEN, r.outcome)
            assertTrue(r.nextOffset > offset)
            offset = r.nextOffset
        }
        assertEquals(20480, offset)
    }

    @Test
    fun `失败块回退后重试能回到正确总量`() {
        var offset = 8192L
        // 第 3 块失败但落了 2000 字节
        val bad = ChunkLedger.settle(offset, offset + 2000, commandOk = false)
        assertEquals(8192, bad.nextOffset)
        offset = bad.nextOffset
        // 重试同一起点，这次写满
        val good = ChunkLedger.settle(offset, offset + 4096, commandOk = true)
        assertEquals(12288, good.nextOffset)
        assertEquals(4096, good.written)
    }
}
