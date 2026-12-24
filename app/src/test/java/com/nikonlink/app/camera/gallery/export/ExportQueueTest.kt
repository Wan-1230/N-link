package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-76/78：批量队列状态机、暂停于当前项、失败重试、「已出 N/M」。 */
class ExportQueueTest {

    private fun q() = ExportQueue(listOf("a.jpg", "b.jpg", "c.jpg"))

    @Test
    fun `完成与失败计数与文案`() {
        val q = q()
        q.start(0); q.finish(0, true)
        q.start(1); q.finish(1, false, "源图解码失败")
        assertEquals(1, q.doneCount())
        assertEquals(1, q.failedCount())
        assertEquals("已出 1/3 · 失败 1", q.progressText())
        assertTrue(q.firstFailure()!!.contains("b.jpg"))
    }

    @Test
    fun `暂停于当前项：请求后 shouldStop 为真且幂等`() {
        val q = q()
        assertFalse(q.shouldStop())
        assertTrue(q.requestPause())
        assertTrue(q.shouldStop())
        assertTrue(q.requestPause())
        q.clearPause()
        assertFalse(q.shouldStop())
    }

    @Test
    fun `取消优先于暂停`() {
        val q = q()
        q.requestPause()
        q.cancel()
        assertTrue(q.shouldStop())
        assertFalse(q.requestPause())
    }

    @Test
    fun `重试失败把 FAILED 重新排队并清错误`() {
        val q = q()
        q.start(0); q.finish(0, false, "写入相册被拒")
        q.start(1); q.finish(1, true)
        assertEquals(1, q.retryFailed())
        assertEquals(2, q.activeCount()) // 被重试的 + 原本还没跑的
        assertEquals(0, q.failedCount())
    }

    @Test
    fun `跳过与完成不混算`() {
        val q = q()
        q.skip(0, "RAW/视频跳过")
        q.start(1); q.finish(1, true)
        assertEquals(1, q.doneCount())
        assertEquals(1, q.skippedCount())
        assertEquals(1, q.activeCount())
    }

    @Test
    fun `异常归类四类`() {
        assertEquals(ExportQueue.FailKind.TEMPLATE_MISSING, ExportQueue.classify("template missing"))
        assertEquals(ExportQueue.FailKind.SOURCE_DECODE, ExportQueue.classify("解码失败"))
        assertEquals(ExportQueue.FailKind.WRITE_DENIED, ExportQueue.classify("Permission denied"))
        assertEquals(ExportQueue.FailKind.BATCH_ABORT, ExportQueue.classify("cancelled"))
        assertEquals(ExportQueue.FailKind.UNKNOWN, ExportQueue.classify("??? "))
        assertEquals(ExportQueue.FailKind.UNKNOWN, ExportQueue.classify(null))
    }

    @Test
    fun `复位清空暂停与取消`() {
        val q = q()
        q.requestPause(); q.cancel()
        q.reset()
        assertFalse(q.shouldStop())
    }
}
