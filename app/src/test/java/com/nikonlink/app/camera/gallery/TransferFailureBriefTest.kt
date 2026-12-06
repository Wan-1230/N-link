package com.nikonlink.app.camera.gallery

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-50：协议上限与链路中断必须说成两件事，续传可能性要写清楚。 */
class TransferFailureBriefTest {

    @Test
    fun `范围外说明是协议上限且给已出进度`() {
        val text = TransferFailureBrief.text(
            DownloadOutcome.BeyondResumeRange,
            received = 2L * 1024 * 1024 * 1024,
            total = 4L * 1024 * 1024 * 1024
        )
        assertTrue(text, text.contains("2GB"))
        assertTrue(text, text.contains("已出 2.00 GB / 4.00 GB"))
        assertTrue(text, text.contains("50%"))
        assertFalse("不能把协议上限说成网络问题", text.contains("可续传"))
    }

    @Test
    fun `链路中断明确可续传`() {
        val text = TransferFailureBrief.text(
            DownloadOutcome.LinkBroken,
            received = 512 * 1024,
            total = 1024 * 1024
        )
        assertTrue(text, text.contains("可续传"))
        assertTrue(text, text.contains("50%"))
    }

    @Test
    fun `总大小为 0 时不除以零`() {
        val text = TransferFailureBrief.text(DownloadOutcome.LinkBroken, 0, 0)
        assertTrue(text, text.contains("—"))
    }

    @Test
    fun `完成态不报失败`() {
        assertTrue(TransferFailureBrief.text(DownloadOutcome.Complete, 1, 1).contains("已完成"))
    }
}
