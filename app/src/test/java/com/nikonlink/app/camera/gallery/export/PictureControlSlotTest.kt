package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-64b：Picture Control 槽位协议常量与参数形状（复用本地逆向样本的实测结论）。 */
class PictureControlSlotTest {

    @Test
    fun `操作码与逆向样本一致`() {
        assertEquals(0x1014, PictureControlSlot.OP_GET_DEVICE_PROP_DESC)
        assertEquals(0x1015, PictureControlSlot.OP_GET_DEVICE_PROP_VALUE)
        assertEquals(0x1016, PictureControlSlot.OP_SET_DEVICE_PROP)
        assertEquals(0x90CC, PictureControlSlot.OP_READ_SLOT)
        assertEquals(0x90CD, PictureControlSlot.OP_WRITE_SLOT_CLASSIC_Z)
        assertEquals(0x90CE, PictureControlSlot.OP_COMMIT_SLOT)
        assertEquals(0x90CF, PictureControlSlot.OP_SLOT_INDEX)
        assertEquals(0x940E, PictureControlSlot.OP_WRITE_SLOT_LEGACY)
        assertEquals(0xD200, PictureControlSlot.PROP_SELECTION_CURRENT)
        assertEquals(0xD237, PictureControlSlot.PROP_SELECTION_CUSTOM)
    }

    @Test
    fun `两个格式族用不同写操作码`() {
        assertEquals(0x90CD, PictureControlSlot.writeOpcode(PictureControlSlot.Family.CLASSIC_Z))
        assertEquals(0x940E, PictureControlSlot.writeOpcode(PictureControlSlot.Family.LEGACY_V2))
    }

    @Test
    fun `CLASSIC_Z 在参数末尾追加一个字节`() {
        // 样本 J80.a：CLASSIC_Z 才追加，且追加在**末尾**，不是开头
        val out = PictureControlSlot.writeParams(
            PictureControlSlot.Family.CLASSIC_Z, intArrayOf(3, 0), writeDefault = true
        )
        assertEquals(listOf(3, 0, 1), out.toList())
        val out2 = PictureControlSlot.writeParams(
            PictureControlSlot.Family.CLASSIC_Z, intArrayOf(3, 0), writeDefault = false
        )
        assertEquals(listOf(3, 0, 0), out2.toList())
    }

    @Test
    fun `LEGACY_V2 参数原样不改`() {
        val base = intArrayOf(3, 0)
        val out = PictureControlSlot.writeParams(
            PictureControlSlot.Family.LEGACY_V2, base, writeDefault = true
        )
        assertEquals(base.toList(), out.toList())
    }

    @Test
    fun `参数返回副本 调用方改数组不污染`() {
        val base = intArrayOf(5)
        val out = PictureControlSlot.writeParams(PictureControlSlot.Family.LEGACY_V2, base, false)
        out[0] = 9
        assertEquals(5, base[0])
    }

    @Test
    fun `槽位范围是 C1 到 C9`() {
        assertTrue(PictureControlSlot.isValidSlot(1))
        assertTrue(PictureControlSlot.isValidSlot(9))
        assertFalse(PictureControlSlot.isValidSlot(0))
        assertFalse(PictureControlSlot.isValidSlot(10))
        assertEquals("C3", PictureControlSlot.slotName(3))
    }

    @Test
    fun `格式族名解析缺省落到 CLASSIC_Z`() {
        assertEquals(PictureControlSlot.Family.CLASSIC_Z, PictureControlSlot.Family.of("CLASSIC_Z"))
        assertEquals(PictureControlSlot.Family.LEGACY_V2, PictureControlSlot.Family.of("LEGACY_V2"))
        // 未知/空：新固件更常见，且这也是「参数多一字节」的一支，宁可显式选它
        assertEquals(PictureControlSlot.Family.CLASSIC_Z, PictureControlSlot.Family.of(null))
        assertEquals(PictureControlSlot.Family.CLASSIC_Z, PictureControlSlot.Family.of("bogus"))
    }
}
