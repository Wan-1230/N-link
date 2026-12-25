package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * FR-77：MP4 盒结构解析。
 *
 * 两部分：
 * 1. **合成文件**（构造已知盒布局）—— 覆盖 32 位 size / 64 位 largesize / size=0 / 截断 / 非法；
 * 2. **真实文件**（若本机存在 `.mp4`）—— 证明解析器在真实 Nikon/手机视频上也能读到 moov/mdat。
 */
class Mp4BoxTest {

    private fun tmp(): File = File.createTempFile("mp4box", ".mp4").apply { deleteOnExit() }

    private fun writeBox(type: String, payload: ByteArray, large: Boolean = false): ByteArray {
        val header = if (large) {
            ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(1); put(type.toByteArray(Charsets.US_ASCII)); putLong(payload.size + 16L)
            }.array()
        } else {
            ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(payload.size + 8); put(type.toByteArray(Charsets.US_ASCII))
            }.array()
        }
        return header + payload
    }

    /** ftyp 体：major_brand(4) minor(4) compatible(4) */
    private fun ftypPayload(brand: String): ByteArray =
        brand.toByteArray(Charsets.US_ASCII) + ByteArray(4) + "isom".toByteArray(Charsets.US_ASCII)

    @Test
    fun `解析标准布局 ftyp moov mdat`() {
        val f = tmp()
        f.writeBytes(
            writeBox("ftyp", ftypPayload("qt  ")) +
                writeBox("moov", ByteArray(32)) +
                writeBox("mdat", ByteArray(64))
        )
        val s = Mp4Box.readTopLevel(f)
        assertEquals(listOf("ftyp", "moov", "mdat"), s.boxes.map { it.type })
        assertNotNull(s.moov)
        assertNotNull(s.mdat)
        assertEquals("qt  ", s.majorBrand)
        assertTrue(s.remuxable)
        assertEquals(f.length(), s.fileSize)
    }

    @Test
    fun `识别 moov 在文件末尾`() {
        val f = tmp()
        f.writeBytes(
            writeBox("ftyp", ftypPayload("isom")) +
                writeBox("mdat", ByteArray(100)) +
                writeBox("moov", ByteArray(40))
        )
        val s = Mp4Box.readTopLevel(f)
        assertTrue(s.isMoovAtEnd)
        assertTrue(s.remuxable)
    }

    @Test
    fun `识别 64 位 largesize 盒`() {
        val f = tmp()
        f.writeBytes(writeBox("ftyp", ftypPayload("isom")) + writeBox("mdat", ByteArray(16), large = true))
        val s = Mp4Box.readTopLevel(f)
        assertEquals(listOf("ftyp", "mdat"), s.boxes.map { it.type })
        val mdat = s.boxes.last()
        assertTrue(mdat.largeSize)
        assertEquals(16, mdat.headerSize)
        assertEquals(32L, mdat.size)
    }

    @Test
    fun `size 为 0 表示到文件末尾`() {
        val f = tmp()
        val head = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0); put("mdat".toByteArray(Charsets.US_ASCII))
        }.array()
        f.writeBytes(writeBox("ftyp", ftypPayload("isom")) + head + ByteArray(24))
        val s = Mp4Box.readTopLevel(f)
        assertEquals(listOf("ftyp", "mdat"), s.boxes.map { it.type })
        assertEquals(f.length(), s.boxes.last().endOffset)
    }

    @Test
    fun `截断文件不崩 且不可重封装`() {
        val f = tmp()
        val full = writeBox("ftyp", ftypPayload("isom")) + writeBox("mdat", ByteArray(100))
        f.writeBytes(full.copyOf(40)) // 砍掉一半
        val s = Mp4Box.readTopLevel(f)
        assertFalse("截断文件不该声称可重封装", s.remuxable)
    }

    @Test
    fun `非法 size 不死循环`() {
        val f = tmp()
        // size 声明 4（小于头长度 8）
        f.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(4); put("junk".toByteArray(Charsets.US_ASCII))
        }.array())
        val s = Mp4Box.readTopLevel(f)
        assertTrue(s.boxes.isEmpty())
        assertFalse(s.remuxable)
    }

    @Test
    fun `空文件与过短文件返回空概要`() {
        val f = tmp()
        f.writeBytes(ByteArray(0))
        assertFalse(Mp4Box.readTopLevel(f).remuxable)
        f.writeBytes(ByteArray(3))
        assertFalse(Mp4Box.readTopLevel(f).remuxable)
    }

    @Test
    fun `读 moov 子盒`() {
        val f = tmp()
        val mvhd = ByteBuffer.allocate(100).order(ByteOrder.BIG_ENDIAN).apply {
            put(1); put(byteArrayOf(0, 0, 0))          // version 1 + flags
            putLong(0); putLong(0)                     // creation/modification
            putInt(1000)                               // timescale
            putLong(30_000)                            // duration
            put(ByteArray(68))
        }.array()
        val trak = ByteArray(16)
        f.writeBytes(
            writeBox("ftyp", ftypPayload("isom")) +
                writeBox("moov", writeBox("mvhd", mvhd) + writeBox("trak", trak))
        )
        val s = Mp4Box.readTopLevel(f)
        val kids = Mp4Box.children(f, s.moov!!)
        assertEquals(listOf("mvhd", "trak"), kids.map { it.type })
    }

    @Test
    fun `mvhd version 1 读出时间基与时长`() {
        val f = tmp()
        val mvhd = ByteBuffer.allocate(120).order(ByteOrder.BIG_ENDIAN).apply {
            put(1); put(byteArrayOf(0, 0, 0))
            putLong(0); putLong(0)
            putInt(90_000)          // timescale
            putLong(450_000)        // duration = 5s
            put(ByteArray(84))
        }.array()
        f.writeBytes(writeBox("ftyp", ftypPayload("isom")) + writeBox("moov", writeBox("mvhd", mvhd)))
        val s = Mp4Box.readTopLevel(f)
        val mvhdBox = Mp4Box.children(f, s.moov!!).single { it.type == "mvhd" }
        val h = Mp4Box.readMovieHeader(f, mvhdBox)
        assertNotNull(h)
        assertEquals(90_000, h!!.timescale)
        assertEquals(450_000L, h.duration)
    }

    @Test
    fun `mvhd version 0 读出时间基与时长`() {
        val f = tmp()
        val mvhd = ByteBuffer.allocate(108).order(ByteOrder.BIG_ENDIAN).apply {
            put(0); put(byteArrayOf(0, 0, 0))
            putInt(0); putInt(0)     // creation + modification
            putInt(600)              // timescale
            putInt(1200)             // duration = 2s
            put(ByteArray(80))
        }.array()
        f.writeBytes(writeBox("ftyp", ftypPayload("isom")) + writeBox("moov", writeBox("mvhd", mvhd)))
        val s = Mp4Box.readTopLevel(f)
        val mvhdBox = Mp4Box.children(f, s.moov!!).single { it.type == "mvhd" }
        val h = Mp4Box.readMovieHeader(f, mvhdBox)
        assertEquals(600, h!!.timescale)
        assertEquals(1200L, h.duration)
    }

    @Test
    fun `盒头写侧与读侧自洽`() {
        val f = tmp()
        val payload = ByteArray(12) { it.toByte() }
        f.writeBytes(Mp4Box.header("free", payload.size.toLong()) + payload)
        val s = Mp4Box.readTopLevel(f)
        assertEquals(1, s.boxes.size)
        assertEquals("free", s.boxes[0].type)
        assertEquals(20L, s.boxes[0].size)
    }

    @Test
    fun `真实 mp4 文件可解析出 moov 与 mdat`() {
        // 只在样本目录存在时跑；这是「解析器在真实视频上可用」的直接证据
        val dir = File("D:/1/AI数字人/.ui-audit/accept_tmp")
        val real = dir.listFiles { f -> f.extension.equals("mp4", true) }?.firstOrNull()
        assumeTrue("本机没有可用的真实 mp4 样本，跳过", real != null && real.length() > 1024)
        val s = Mp4Box.readTopLevel(real!!)
        assertTrue("真实 MP4 必须有 moov: ${s.boxes.map { it.type }}", s.moov != null)
        assertTrue("真实 MP4 必须有 mdat", s.mdat != null)
        assertTrue(s.remuxable)
        val kids = Mp4Box.children(real, s.moov!!)
        assertTrue("moov 里必须有 mvhd", kids.any { it.type == "mvhd" })
        assertTrue("moov 里必须有 trak", kids.any { it.type == "trak" })
        val mvhd = Mp4Box.readMovieHeader(real, kids.first { it.type == "mvhd" })
        assertNotNull(mvhd)
        assertTrue("时间基应为正数", mvhd!!.timescale > 0)
        assertTrue("时长应为正数", mvhd.duration > 0)
    }
}
