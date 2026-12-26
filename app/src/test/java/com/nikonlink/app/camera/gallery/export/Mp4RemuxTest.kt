package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * FR-77 写侧：MP4 重封装（moov 前置 + chunk 偏移修补）。
 *
 * 三条核心断言：
 * 1. **重排后 stco/co64 偏移必须指向真正的媒体数据**（这是"能播放但花屏"的唯一分界）；
 * 2. 元数据盒（`ftyp` / `udta` 等）原字节保留；
 * 3. 任何失败都不留半成品文件。
 */
class Mp4RemuxTest {

    private fun tmp(suffix: String = ".mp4"): File =
        File.createTempFile("remux", suffix).apply { deleteOnExit() }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val h = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(payload.size + 8); put(type.toByteArray(Charsets.US_ASCII))
        }.array()
        return h + payload
    }

    private fun fullBox(type: String, version: Int, body: ByteArray): ByteArray {
        val vf = byteArrayOf(version.toByte(), 0, 0, 0)
        return box(type, vf + body)
    }

    /** 构造 stco（32 位偏移） */
    private fun stco(offsets: List<Long>): ByteArray {
        val body = ByteBuffer.allocate(4 + offsets.size * 4).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(offsets.size)
            offsets.forEach { putInt(it.toInt()) }
        }.array()
        return fullBox("stco", 0, body)
    }

    /** 构造 co64（64 位偏移） */
    private fun co64(offsets: List<Long>): ByteArray {
        val body = ByteBuffer.allocate(4 + offsets.size * 8).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(offsets.size)
            offsets.forEach { putLong(it) }
        }.array()
        return fullBox("co64", 0, body)
    }

    /** 把 stco/co64 包进 stbl/minf/mdia/trak 的完整层级（真实文件的形状）。 */
    private fun trakWith(table: ByteArray): ByteArray =
        box("trak", box("mdia", box("minf", box("stbl", table))))

    /** mvhd 最小可用体（version 0）：creation/modification(8) timescale(4) duration(4) + 余量 */
    private fun mvhd(timescale: Int = 1000, duration: Int = 5000): ByteArray {
        val body = ByteBuffer.allocate(96).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0); putInt(0)
            putInt(timescale); putInt(duration)
            put(ByteArray(80))
        }.array()
        return fullBox("mvhd", 0, body)
    }

    private fun ftyp(): ByteArray =
        box("ftyp", "isom".toByteArray() + ByteArray(4) + "isomiso2".toByteArray())

    /** 读某个 stco/co64 里的偏移列表（用于断言修补结果）。 */
    private fun readOffsets(file: File, type: String): List<Long> {
        val out = mutableListOf<Long>()
        Mp4Box.walk(file) { b ->
            if (b.type == type) {
                val bytes = ByteArray(b.size.toInt())
                java.io.RandomAccessFile(file, "r").use { it.seek(b.offset); it.readFully(bytes) }
                val start = b.headerSize
                val n = ByteBuffer.wrap(bytes, start + 4, 4).order(ByteOrder.BIG_ENDIAN).int
                val es = if (type == "stco") 4 else 8
                for (i in 0 until n) {
                    val at = start + 8 + i * es
                    out += if (es == 4) {
                        ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    } else {
                        ByteBuffer.wrap(bytes, at, 8).order(ByteOrder.BIG_ENDIAN).long
                    }
                }
            }
        }
        return out
    }

    // ─────────────────── 偏移修补（纯函数，最重要） ───────────────────

    @Test
    fun `stco 偏移整体平移`() {
        val moov = box("moov", trakWith(stco(listOf(1000L, 2000L, 3000L))))
        val r = Mp4Remux.patchChunkOffsets(moov, shift = 500, moovOffset = 0, fileSize = 100_000)
        assertEquals(3, r.count)
        // 直接从修补后的字节里读回，确认每项都 +500
        val patched = r.patchedBox
        val body = ByteBuffer.wrap(patched).order(ByteOrder.BIG_ENDIAN)
        val vals = (0 until 3).map { i ->
            // moov(8) trak(8) mdia(8) minf(8) stbl(8) stco(8) version/flags(4) count(4) 后开始
            body.getInt(8 + 8 + 8 + 8 + 8 + 8 + 4 + 4 + i * 4).toLong() and 0xFFFFFFFFL
        }
        assertEquals(listOf(1500L, 2500L, 3500L), vals)
    }

    @Test
    fun `co64 偏移整体平移`() {
        val moov = box("moov", trakWith(co64(listOf(10_000_000_000L))))
        val r = Mp4Remux.patchChunkOffsets(moov, shift = 4096, moovOffset = 0, fileSize = 20_000_000_000)
        assertEquals(1, r.count)
        val patched = r.patchedBox
        val at = 8 + 8 + 8 + 8 + 8 + 8 + 4 + 4
        val v = ByteBuffer.wrap(patched).order(ByteOrder.BIG_ENDIAN).getLong(at)
        assertEquals(10_000_004_096L, v)
    }

    @Test
    fun `多个 trak 的偏移表都被修补`() {
        val moov = box(
            "moov",
            mvhd() +
                trakWith(stco(listOf(100L))) +
                trakWith(stco(listOf(200L, 300L)))
        )
        val r = Mp4Remux.patchChunkOffsets(moov, shift = 50, moovOffset = 0, fileSize = 100_000)
        assertEquals(3, r.count)
    }

    @Test
    fun `没有偏移表时明确失败而不是静默通过`() {
        val moov = box("moov", mvhd())
        val e = runCatching { Mp4Remux.patchChunkOffsets(moov, 0, 0, 1000) }.exceptionOrNull()
        assertTrue(e is Mp4Remux.FailureException)
        assertEquals(Mp4Remux.Failure.NO_CHUNK_TABLE, (e as Mp4Remux.FailureException).reason)
    }

    @Test
    fun `偏移越界时拒绝重封装`() {
        // fileSize 比偏移还小 → 修补后越界，说明原文件不自洽
        val moov = box("moov", trakWith(stco(listOf(9000L))))
        val e = runCatching { Mp4Remux.patchChunkOffsets(moov, shift = 0, 0, 1000) }.exceptionOrNull()
        assertEquals(
            Mp4Remux.Failure.OFFSET_OUT_OF_RANGE,
            (e as Mp4Remux.FailureException).reason
        )
    }

    @Test
    fun `原始数组不被就地改写`() {
        val moov = box("moov", trakWith(stco(listOf(1000L))))
        val snapshot = moov.copyOf()
        Mp4Remux.patchChunkOffsets(moov, shift = 500, moovOffset = 0, fileSize = 100_000)
        assertTrue("入参必须保持不变", moov.contentEquals(snapshot))
    }

    // ─────────────────── 整文件重封装 ───────────────────

    @Test
    fun `moov 在尾时被搬到头部且偏移正确`() {
        val src = tmp()
        // 布局：[ftyp][mdat 100B][moov]，moov 里的偏移指向 mdat 内的位置
        val mdatPayload = ByteArray(100) { it.toByte() }
        val ftypBytes = ftyp()
        val mdatBytes = box("mdat", mdatPayload)
        val mdatStart = ftypBytes.size.toLong()
        val mediaOffset = mdatStart + 8 // mdat 头之后
        val moovBytes = box("moov", mvhd() + trakWith(stco(listOf(mediaOffset))))
        src.writeBytes(ftypBytes + mdatBytes + moovBytes)

        val dst = tmp()
        val r = Mp4Remux.remux(src, dst, fastStart = true)
        assertTrue(r.fastStartApplied)
        assertEquals(1, r.patchedOffsets)

        val s2 = Mp4Box.readTopLevel(dst)
        assertEquals(listOf("ftyp", "moov", "mdat"), s2.boxes.map { it.type })
        assertTrue("moov 必须在 mdat 之前", s2.moov!!.offset < s2.mdat!!.offset)

        // 关键：修补后的偏移必须仍指向 mdat 内的媒体数据
        val newOffsets = readOffsets(dst, "stco")
        assertEquals(1, newOffsets.size)
        val newMdat = s2.mdat!!
        val expect = newMdat.offset + 8
        assertEquals("偏移必须重算到新位置", expect, newOffsets[0])

        // 目标处的字节必须与原媒体数据一致（这才是"数据没搬错"）
        val dstBytes = dst.readBytes()
        val orig = src.readBytes()
        assertEquals(
            orig[mediaOffset.toInt()].toInt(),
            dstBytes[newOffsets[0].toInt()].toInt()
        )
    }

    @Test
    fun `moov 已在前时不动偏移只复制`() {
        val src = tmp()
        val ftypBytes = ftyp()
        val mediaOffset = ftypBytes.size.toLong() + 8L
        val moovBytes = box("moov", mvhd() + trakWith(stco(listOf(mediaOffset))))
        src.writeBytes(ftypBytes + moovBytes + box("mdat", ByteArray(64)))

        val dst = tmp()
        val r = Mp4Remux.remux(src, dst, fastStart = true)
        assertFalse("已是 faststart 不该再重排", r.fastStartApplied)
        assertEquals(0, r.patchedOffsets)
        assertEquals(src.length(), dst.length())
        assertTrue(src.readBytes().contentEquals(dst.readBytes()))
    }

    @Test
    fun `元数据盒原字节保留`() {
        val src = tmp()
        val ftypBytes = ftyp()
        val udtaBytes = box("udta", "N-Link 测试水印".toByteArray(Charsets.UTF_8))
        val mediaOffset = (ftypBytes.size + udtaBytes.size).toLong() + 8L
        val moovBytes = box("moov", mvhd() + trakWith(stco(listOf(mediaOffset))))
        src.writeBytes(ftypBytes + udtaBytes + box("mdat", ByteArray(64)) + moovBytes)

        val dst = tmp()
        Mp4Remux.remux(src, dst, fastStart = true)
        val out = dst.readBytes()
        val needle = "N-Link 测试水印".toByteArray(Charsets.UTF_8)
        assertTrue("udta 内容必须原样出现", indexOf(out, needle) >= 0)
    }

    @Test
    fun `非 mp4 文件明确拒绝`() {
        val src = tmp()
        src.writeBytes(ByteArray(64) { 0x41 })
        val e = runCatching { Mp4Remux.remux(src, tmp()) }.exceptionOrNull()
        assertTrue(e is Mp4Remux.FailureException)
        assertEquals(Mp4Remux.Failure.NOT_MP4, (e as Mp4Remux.FailureException).reason)
    }

    @Test
    fun `分片 mp4 明确拒绝 不猜`() {
        val src = tmp()
        src.writeBytes(ftyp() + box("moof", ByteArray(32)) + box("mdat", ByteArray(32)))
        val e = runCatching { Mp4Remux.remux(src, tmp()) }.exceptionOrNull()
        assertEquals(
            Mp4Remux.Failure.FRAGMENTED,
            (e as Mp4Remux.FailureException).reason
        )
    }

    @Test
    fun `失败时不留半成品文件`() {
        val src = tmp()
        src.writeBytes(ftyp() + box("mdat", ByteArray(16)))
        val dst = tmp()
        runCatching { Mp4Remux.remux(src, dst) }
        assertFalse("缺 moov 必须不产出文件", dst.exists() && dst.length() > 0)
    }

    @Test
    fun `verify 对自洽文件返回偏移项数`() {
        val src = tmp()
        val ftypBytes = ftyp()
        val moovBytes = box(
            "moov",
            mvhd() + trakWith(stco(listOf(ftypBytes.size.toLong() + 8, ftypBytes.size.toLong() + 20)))
        )
        src.writeBytes(ftypBytes + moovBytes + box("mdat", ByteArray(64)))
        assertEquals(2, Mp4Remux.verify(src))
    }

    // ─────────────────── 真实文件 ───────────────────

    @Test
    fun `真实 mp4 重封装后仍可解析且偏移指向 mdat 内`() {
        val dir = File("D:/1/AI数字人/.ui-audit/accept_tmp")
        val real = dir.listFiles { f -> f.extension.equals("mp4", true) && f.length() > 10_000 }
            ?.minByOrNull { it.length() }
        assumeTrue("本机没有可用真实 mp4 样本，跳过", real != null)

        val dst = File.createTempFile("realremux", ".mp4").apply { deleteOnExit() }
        val r = Mp4Remux.remux(real!!, dst, fastStart = true)

        val s = Mp4Box.readTopLevel(dst)
        assertTrue("输出必须是有效 mp4", s.remuxable)
        assertTrue("moov 必须在前", s.moov!!.offset < s.mdat!!.offset)
        assertEquals("ftyp 必须先出现", "ftyp", s.boxes.first().type)

        // 所有 stco 偏移都必须落在 mdat 范围内（这是"不花屏"的硬条件）
        val mdat = s.mdat!!
        val stcoOffsets = readOffsets(dst, "stco") + readOffsets(dst, "co64")
        assertTrue("真实文件应有偏移项", stcoOffsets.isNotEmpty())
        stcoOffsets.forEach { off ->
            assertTrue(
                "偏移 $off 必须落在 mdat [$ {mdat.offset}, ${mdat.endOffset}] 内",
                off >= mdat.offset + 8 && off <= mdat.endOffset
            )
        }
        if (r.fastStartApplied) assertTrue("重排后应修补过偏移", r.patchedOffsets > 0)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
