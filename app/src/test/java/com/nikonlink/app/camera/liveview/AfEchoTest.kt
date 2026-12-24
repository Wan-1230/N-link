package com.nikonlink.app.camera.liveview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** FR-65：AF 回显多框/跟踪/主体/旋转/屏幕映射。 */
class AfEchoTest {

    private fun info(
        afMode: Int,
        selected: Int,
        tracking: Int,
        areas: List<Array<Int>>,
        rotation: Int = 0,
        focusDrive: Int = 0,
        focusState: Int = 2
    ): LiveViewHeader.Info {
        val header = ByteBuffer.allocate(1536).order(ByteOrder.BIG_ENDIAN)
        header.putShort(0, 2)
        header.putInt(8, 1024)
        header.putInt(12, 64)
        header.putShort(16, 4000)
        header.putShort(18, 3000)
        header.putShort(20, 4000)
        header.putShort(22, 3000)
        header.putShort(24, 2000)
        header.putShort(26, 1500)
        header.putShort(28, 1600)
        header.putShort(30, 1200)
        header.put(40, 1)
        header.put(41, focusDrive.toByte())
        header.put(42, focusState.toByte())
        header.put(43, afMode.toByte())
        header.put(44, areas.size.toByte())
        header.put(45, selected.toByte())
        header.put(46, tracking.toByte())
        areas.forEachIndexed { i, a ->
            val off = 48 + i * 8
            header.putShort(off, a[0].toShort())
            header.putShort(off + 2, a[1].toShort())
            header.putShort(off + 4, a[2].toShort())
            header.putShort(off + 6, a[3].toShort())
        }
        if (rotation != 0) header.put(839, rotation.toByte())
        return LiveViewHeader.parse(header.array())!!
    }

    @Test
    fun `单点 AF 返回一个主框且尺寸取相机回显宽高`() {
        // 区域 400x300，中心 (2000,1500) → 归一化中心 0.5,0.5；宽 0.1 高 0.1
        val i = info(0, 0, 0, listOf(arrayOf(400, 300, 2000, 1500)))
        val boxes = AfEcho.boxesOf(i)
        assertEquals(1, boxes.size)
        val b = boxes[0]
        assertEquals(AfEcho.Kind.PRIMARY, b.kind)
        assertTrue(b.selected)
        assertEquals(0.5f, b.centerX, 0.001f)
        assertEquals(0.5f, b.centerY, 0.001f)
        assertEquals(0.1f, b.width, 0.001f)
        assertEquals(0.1f, b.height, 0.001f)
    }

    @Test
    fun `多点 AF 返回主次框且主框排前`() {
        val i = info(0, 1, 0, listOf(
            arrayOf(400, 300, 1000, 1000),
            arrayOf(400, 300, 3000, 2000),
            arrayOf(400, 300, 2000, 2500)
        ))
        val boxes = AfEcho.boxesOf(i)
        assertEquals(3, boxes.size)
        assertTrue(boxes[0].selected)
        assertEquals(1, boxes[0].index)
        assertEquals(AfEcho.Kind.SECONDARY, boxes[2].kind)
    }

    @Test
    fun `跟踪模式选中区域为 TRACKING`() {
        val i = info(2, 0, 2, listOf(arrayOf(300, 300, 2000, 1500)))
        val b = AfEcho.boxesOf(i)[0]
        assertEquals(AfEcho.Kind.TRACKING, b.kind)
    }

    @Test
    fun `主体检测模式为 SUBJECT`() {
        val i = info(1, 0, 0, listOf(arrayOf(300, 300, 2000, 1500)))
        assertEquals(AfEcho.Kind.SUBJECT, AfEcho.boxesOf(i)[0].kind)
    }

    @Test
    fun `无合法区域时返回空表不画假框`() {
        val i = info(0, 0, 0, listOf(arrayOf(0, 0, 10, 10)))
        assertTrue(AfEcho.boxesOf(i).isEmpty())
    }

    @Test
    fun `旋转 90 度互换宽高且中心按顺时针旋转映射`() {
        val r = LiveViewHeader.NormalizedRect(0.1f, 0.2f, 0.3f, 0.6f)
        val rot = AfEcho.rotateRect(r, 90)
        assertEquals(0.4f, rot.left, 0.0001f)
        assertEquals(0.1f, rot.top, 0.0001f)
        assertEquals(0.8f, rot.right, 0.0001f)
        assertEquals(0.3f, rot.bottom, 0.0001f)
        // 顺时针 90°：原中心 (0.2,0.4) → (0.6,0.2)
        assertEquals(1f - r.centerY, rot.centerX, 0.0001f)
        assertEquals(r.centerX, rot.centerY, 0.0001f)
        // 宽高互换
        assertEquals(r.height, rot.width, 0.0001f)
        assertEquals(r.width, rot.height, 0.0001f)
    }

    @Test
    fun `脏 rotation 值按不旋转处理`() {
        val r = LiveViewHeader.NormalizedRect(0.1f, 0.2f, 0.3f, 0.6f)
        val rot = AfEcho.rotateRect(r, 45)
        assertEquals(r, rot)
    }

    @Test
    fun `归一化框映射到屏幕矩形`() {
        val b = AfEcho.Box(0.25f, 0.25f, 0.75f, 0.75f, AfEcho.Kind.PRIMARY, 0, true)
        val s = AfEcho.toScreen(b, 100f, 200f, 500f, 600f)
        assertEquals(200f, s[0], 0.001f)
        assertEquals(300f, s[1], 0.001f)
        assertEquals(400f, s[2], 0.001f)
        assertEquals(500f, s[3], 0.001f)
    }

    @Test
    fun `对焦状态三态映射`() {
        assertEquals(AfEcho.FocusUi.DRIVING, AfEcho.focusStateOf(info(0, 0, 0, emptyList(), focusDrive = 1)))
        assertEquals(AfEcho.FocusUi.FOCUSED, AfEcho.focusStateOf(info(0, 0, 0, emptyList(), focusDrive = 0, focusState = 2)))
        assertEquals(AfEcho.FocusUi.FAILED, AfEcho.focusStateOf(info(0, 0, 0, emptyList(), focusDrive = 0, focusState = 3)))
    }

    @Test
    fun `最多画八个框`() {
        val many = (0 until 12).map { arrayOf(100, 100, 500 + it * 200, 800) }
        val i = info(0, 0, 0, many)
        assertTrue(AfEcho.boxesOf(i).size <= AfEcho.MAX_BOXES)
    }
}
