package com.nikonlink.app.shared.metrics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BK-05：旁路只认 5 类事件，其余连 Map 都不构造。 */
class ConnEventTapTest {

    @After
    fun tearDown() {
        ConnEventTap.install(null)
    }

    @Test
    fun `只认五类连接事件`() {
        listOf("net_req", "sta_ifaces", "wlan_drop", "link_state", "ptp_tx").forEach {
            assertTrue(it, ConnEventTap.isWatched(it))
        }
        assertFalse(ConnEventTap.isWatched("metric_conn"))
        assertFalse(ConnEventTap.isWatched("setting"))
        assertFalse(ConnEventTap.isWatched("metric_event"))
    }

    @Test
    fun `安装 sink 后转发键值，未关注事件不触发`() {
        val got = mutableListOf<Pair<String, Map<String, String>>>()
        ConnEventTap.install(object : ConnEventTap.Sink {
            override fun onConnEvent(kind: String, detail: Map<String, String>) {
                got.add(kind to detail)
            }
        })

        ConnEventTap.publish("link_state", arrayOf("reason" to "idle_timeout", "missed" to 2))
        ConnEventTap.publish("setting", arrayOf("key" to "share_keep_gps"))

        assertEquals(1, got.size)
        assertEquals("link_state", got[0].first)
        assertEquals("idle_timeout", got[0].second["reason"])
        assertEquals("2", got[0].second["missed"])
    }

    @Test
    fun `未安装 sink 时 publish 不崩溃`() {
        ConnEventTap.install(null)
        ConnEventTap.publish("net_req", arrayOf("caps" to "local-only"))
    }
}
