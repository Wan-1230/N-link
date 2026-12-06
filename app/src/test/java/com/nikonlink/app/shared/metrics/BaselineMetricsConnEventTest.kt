package com.nikonlink.app.shared.metrics

import com.nikonlink.app.shared.common.AppEventLogger
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BK-05：5 类连接事件进入指标块，且只输出白名单字段。 */
class BaselineMetricsConnEventTest {

    @After
    fun tearDown() {
        ConnEventTap.install(null)
    }

    private fun metrics(): BaselineMetrics = BaselineMetrics(mockk<AppEventLogger>(relaxed = true))

    @Test
    fun `五类事件按类计数并给最近一条`() {
        val m = metrics()
        m.onConnEvent(
            "net_req",
            mapOf("caps" to "local-only", "registered" to "true", "ssid" to "NIKON_1234")
        )
        m.onConnEvent("ptp_tx", mapOf("op" to "0x9203", "code" to "0x2001", "tx" to "7"))

        val text = m.render()
        assertTrue(text.contains("net_req×1"))
        assertTrue(text.contains("ptp_tx×1"))
        // 白名单外字段必须被丢掉
        assertFalse(text.contains("NIKON_1234"))
        assertFalse(text.contains("tx=7"))
    }

    @Test
    fun `网卡地址只计条数不落原文`() {
        val m = metrics()
        m.onConnEvent(
            "sta_ifaces",
            mapOf("gen" to "12", "s" to "3", "ifaces" to "wlan0/192.168.1.5,wlan1/10.0.0.2")
        )
        val text = m.render()
        assertTrue(text.contains("ifaces=2"))
        assertFalse(text.contains("192.168"))
        assertFalse(text.contains("10.0.0"))
    }

    @Test
    fun `非关注事件直接忽略`() {
        val m = metrics()
        m.onConnEvent("metric_conn", mapOf("x" to "1"))
        assertTrue(m.render().contains("【连接事件】共 n=0"))
    }

    @Test
    fun `事件窗口超出后丢弃最旧`() {
        val m = metrics()
        repeat(BaselineMetrics.CONN_EVENT_LIMIT + 7) {
            m.onConnEvent("wlan_drop", mapOf("fields" to "reason=$it;"))
        }
        assertTrue(m.render().contains("【连接事件】共 n=${BaselineMetrics.CONN_EVENT_LIMIT}"))
        // 最旧那条（reason=0）应已被丢弃
        assertFalse(m.render().contains("fields=reason=0;"))
    }
}
