package com.nikonlink.app.shared.metrics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BK-26：诊断摘要只回显结构化字段，且结论要能落到可执行动作。 */
class DiagnosticSummaryTest {

    private fun line(phase: String, body: String): String =
        "12-04 00:10:00.000 $phase $body"

    @Test
    fun `空文本明确说没找到，不编结论`() {
        val text = DiagnosticSummary.summarize("")
        assertTrue(text.contains("未在导出文本里找到"))
    }

    @Test
    fun `连接成功失败按 READY 判定并给主要失败`() {
        val log = listOf(
            line("conn_result", "channel=WiFi/STA stage=READY ms=900 reason=OK caller=USER_TAP probes=1"),
            line("conn_result", "channel=WiFi/STA stage=READY ms=1100 reason=OK caller=USER_TAP probes=1"),
            line("conn_result", "channel=WiFi/STA stage=HANDSHAKE ms=12000 reason=INIT_EVENT caller=USER_TAP probes=4")
        ).joinToString("\n")

        val text = DiagnosticSummary.summarize(log)
        assertTrue(text, text.contains("3 次尝试，成功 2，失败 1"))
        assertTrue(text, text.contains("INIT_EVENT@HANDSHAKE(1)"))
        assertTrue(text, text.contains("最多 4 次"))
    }

    @Test
    fun `detail 里的 SSID 与 IP 不得回显`() {
        val log = line(
            "conn_result",
            "channel=WiFi/STA stage=TCP ms=6000 reason=TIMEOUT probes=1 " +
                "detail=ssid=NIKON_ABC ip=192.168.1.5 file=DCIM_0001.JPG"
        )
        val text = DiagnosticSummary.summarize(log)
        assertFalse(text, text.contains("NIKON_ABC"))
        assertFalse(text, text.contains("192.168"))
        assertFalse(text, text.contains("DCIM_0001"))
    }

    @Test
    fun `主机注册失败优先给注册动作`() {
        val log = listOf(
            line("hostreg", "phase=prepare_fail code=0x201f"),
            line("conn_result", "channel=WiFi/STA stage=HANDSHAKE ms=800 reason=INITFAIL probes=1")
        ).joinToString("\n")
        val text = DiagnosticSummary.summarize(log)
        assertTrue(text, text.contains("prepare_fail×1"))
        assertTrue(text, text.contains("主机注册"))
    }

    @Test
    fun `传输字节未凑齐单独报，不混成普通过失`() {
        val log = listOf(
            line("metric_transfer", "channel=WiFi/STA bytes=1048576 ms=900 mbps=1.1 outcome=ok"),
            line("metric_transfer", "channel=WiFi/STA bytes=524288 ms=3000 mbps=0.2 outcome=incomplete")
        ).joinToString("\n")
        val text = DiagnosticSummary.summarize(log)
        assertTrue(text, text.contains("字节未凑齐 1"))
    }

    @Test
    fun `监看超轮高且帧大时指向带宽`() {
        val log = line("metric_lv", "rounds=100 late=45 frames=99 failed=0 fps=15.0 overrun=45.0 kb_frame=80.0")
        val text = DiagnosticSummary.summarize(log)
        assertTrue(text, text.contains("超轮率 45.0%"))
        assertTrue(text, text.contains("带宽瓶颈"))
    }

    @Test
    fun `PTP 非 OK 响应按码计数`() {
        val log = listOf(
            line("ptp_tx", "op=0x9203 tx=3 code=0x2019"),
            line("ptp_tx", "op=0x9203 tx=4 code=0x2019"),
            line("ptp_tx", "op=0x1002 tx=5 code=0x2001")
        ).joinToString("\n")
        val text = DiagnosticSummary.summarize(log)
        assertTrue(text, text.contains("0x2019×2"))
    }
}
