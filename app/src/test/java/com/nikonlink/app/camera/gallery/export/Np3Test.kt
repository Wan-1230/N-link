package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FR-64a：NP3 解析。用仓库内的真实样例（978 字节，NCP v1）验证：
 * 名称、TLV 链、tag=2 曲线块（18 字节头 + 256×u16）。
 */
class Np3Test {

    private fun sample(): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("np3/hasselblad_natural.NP3")!!.use { it.readBytes() }

    @Test
    fun `真实样例解析出名称与版本`() {
        val p = Np3.parse(sample())
        assertNotNull(p)
        assertEquals(256, p!!.version)
        assertEquals("123-24Look_24Frames", p.name)
        assertTrue(p.fieldCount >= 20)
    }

    @Test
    fun `TLV 链 tag 唯一且参数项取值正确`() {
        val p = Np3.parse(sample())!!
        val tags = p.fields.map { it.tag }
        assertEquals(tags.distinct(), tags)
        // 参数项：tag×256 编码；曲线块：裸 tag=2
        assertTrue("tags=$tags", tags.contains(3) && tags.contains(32) && tags.contains(2))
        assertTrue(p.field(3)?.contentEquals(byteArrayOf(0x00, 0x20)) == true)
        assertTrue(p.field(30)?.contentEquals(byteArrayOf(0x80.toByte(), 0x01)) == true)
        assertEquals(28, p.field(31)?.size)
    }

    @Test
    fun `曲线块解析出 256 点单调 0-255`() {
        val p = Np3.parse(sample())!!
        assertTrue(p.hasCurve)
        assertEquals(256, p.curve.size)
        assertEquals(0, p.curve.first())
        assertTrue(p.curve.last() >= 250)
        assertEquals(p.curve.toList().sorted(), p.curve.toList())
    }

    @Test
    fun `曲线严格递增处单调不减`() {
        val curve = Np3.parse(sample())!!.curve
        for (i in 1 until curve.size) assertTrue("at $i", curve[i] >= curve[i - 1])
    }

    @Test
    fun `非 NP3 输入被拒绝`() {
        assertNull(Np3.parse(ByteArray(0)))
        assertNull(Np3.parse(ByteArray(64)))
        assertNull(Np3.parse("NCP\u0000".toByteArray() + ByteArray(20)))
        assertNull(Np3.parse(ByteArray(1000) { 0x41 }))
        assertNull(Np3.parse(ByteArray(Np3.MAX_BYTES + 1)))
    }

    @Test
    fun `魔数后乱码不致崩`() {
        val junk = byteArrayOf('N'.code.toByte(), 'C'.code.toByte(), 'P'.code.toByte(), 0) + ByteArray(200) { 0xFF.toByte() }
        assertNull(Np3.parse(junk))
    }

    @Test
    fun `曲线块头不足时返回空`() {
        assertTrue(Np3.parseCurveBlock(ByteArray(10)).isEmpty())
        assertTrue(Np3.parseCurveBlock(ByteArray(Np3.parse(sample())!!.field(Np3.TAG_CURVE)!!.size)).isEmpty())
    }

    @Test
    fun `字段数超出上限时安全截断`() {
        val p = Np3.parse(sample())!!
        assertTrue(p.fields.size <= 128)
    }

    @Test
    fun `文件名转显示名`() {
        assertEquals("Hasselblad natural", Np3.nameFromFile("哈苏/Hasselblad natural.NP3"))
        assertEquals("无扩展名", Np3.nameFromFile("无扩展名"))
        assertEquals("未命名预设", Np3.nameFromFile(""))
    }

    @Test
    fun `describe 含名称与项数`() {
        val d = Np3.parse(sample())!!.describe()
        assertTrue(d.contains("123-24Look"))
        assertTrue(d.contains("项"))
        assertTrue(d.contains("曲线"))
        assertFalse(d.contains("null"))
    }
}
