package com.nikonlink.app.camera.gallery

import com.nikonlink.app.camera.gallery.PreviewShareExporter.GpsPresence
import org.junit.Assert.assertEquals
import org.junit.Test

/** FR-08b：读数失败不能被当成「缺失」去重复写。 */
class GpsMarkerTest {

    @Test
    fun `两个标签都没有是缺失`() {
        assertEquals(GpsPresence.MISSING, GpsMarker.classify(false, false, false))
    }

    @Test
    fun `标签存在且能解析是已有`() {
        assertEquals(GpsPresence.EXISTING, GpsMarker.classify(true, true, true))
        assertEquals(GpsPresence.EXISTING, GpsMarker.classify(true, false, true))
    }

    @Test
    fun `有标签但解析失败是读不出`() {
        assertEquals(GpsPresence.UNREADABLE, GpsMarker.classify(true, true, false))
        assertEquals(GpsPresence.UNREADABLE, GpsMarker.classify(false, true, false))
    }
}
