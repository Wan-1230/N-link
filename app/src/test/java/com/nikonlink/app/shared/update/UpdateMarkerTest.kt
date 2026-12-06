package com.nikonlink.app.shared.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BK-25：标记可选；不写时必须完全退回旧行为。 */
class UpdateMarkerTest {

    private val digest = "b9ae134c2f4e5a6b7c8d9e0f1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d"

    @Test
    fun `三种 SHA-256 写法都能解析`() {
        assertEquals(digest, UpdateMarker.sha256("SHA-256: $digest"))
        assertEquals(digest, UpdateMarker.sha256("sha256=$digest"))
        assertEquals(digest, UpdateMarker.sha256("校验和：${digest.uppercase()}"))
    }

    @Test
    fun `没有标记或长度不对返回 null`() {
        assertNull(UpdateMarker.sha256(null))
        assertNull(UpdateMarker.sha256("普通更新说明"))
        assertNull(UpdateMarker.sha256("SHA-256: abc123"))
    }

    @Test
    fun `强制更新四种写法`() {
        assertTrue(UpdateMarker.forceUpdate("force_update: true"))
        assertTrue(UpdateMarker.forceUpdate("force-update=1"))
        assertTrue(UpdateMarker.forceUpdate("强制更新：是"))
        assertFalse(UpdateMarker.forceUpdate("force_update: false"))
        assertFalse(UpdateMarker.forceUpdate("普通更新说明"))
        assertFalse(UpdateMarker.forceUpdate(null))
    }
}
