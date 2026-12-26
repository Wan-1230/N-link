package com.nikonlink.app.camera.gallery.export

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * MP4 / MOV 容器的最小盒结构解析（PRD v4.1 FR-77 第一阶：重封装前置）。
 *
 * **为什么先做这一层**：视频出片的正确做法是「不转码、只重封装」——
 * 把渲染后的视频轨和原片的音频/元数据按原时间基重新交错写出。
 * 这一步的前提是**能读懂原容器**：每轨的 sample 表在哪、时间基多少、
 * 哪些盒必须原样搬运（`ftyp` / `moov` 里的元数据）、哪些要重算（`stco`/`co64` 偏移）。
 *
 * 本类只做「读」：遍历顶层盒、读出 `moov` 位置与轨道概要。写侧见 [Mp4RemuxPlan]。
 *
 * 全部纯 JVM（`RandomAccessFile` 即可），可单测；不依赖 FFmpeg，不碰 Android。
 *
 * 事实来源：本地逆向样本的视频重封装由一个独立原生库完成，其可见调用面是
 * `avformat_write_header` / `av_interleaved_write_frame` / `av_packet_rescale_ts` /
 * `av_dict_copy` —— 即「读原容器 → 逐包换算时间基 → 交错写新容器 → 拷元数据」。
 * 本类对应第一步。
 */
object Mp4Box {

    /** 一个顶层（或指定层）盒。 */
    data class Box(
        val type: String,
        val offset: Long,
        val size: Long,
        /** 32 位 size 字段为 1 时使用 64 位 largesize */
        val largeSize: Boolean = false
    ) {
        val endOffset: Long get() = offset + size
        /** 盒头长度（8 或 16 字节） */
        val headerSize: Int get() = if (largeSize) 16 else 8
    }

    /** 容器概要。 */
    data class Summary(
        val boxes: List<Box>,
        /** `moov` 在文件里的位置（null = 没有，说明不是有效 MP4） */
        val moov: Box?,
        /** `mdat` 位置 */
        val mdat: Box?,
        /** `ftyp` 的 major brand（如 `qt  ` / `isom`） */
        val majorBrand: String?,
        val fileSize: Long
    ) {
        val isMoovAtEnd: Boolean
            get() = moov != null && mdat != null && moov.offset > mdat.offset

        /** 是否可作为重封装源（有 moov + mdat 才谈得上）。 */
        val remuxable: Boolean get() = moov != null && mdat != null
    }

    /**
     * 读顶层盒列表。
     *
     * 两种非法情形必须**明确失败而不是猜**：
     * - 盒 size < 头长度（会死循环）；
     * - 盒超出文件末尾（截断文件）。
     */
    fun readTopLevel(file: File): Summary {
        if (!file.isFile || file.length() < 8) {
            return Summary(emptyList(), null, null, null, file.length())
        }
        RandomAccessFile(file, "r").use { raf ->
            val boxes = mutableListOf<Box>()
            var pos = 0L
            val total = raf.length()
            while (pos + 8 <= total) {
                raf.seek(pos)
                val size32 = raf.readInt().toLong() and 0xFFFFFFFFL
                val typeBytes = ByteArray(4).also { raf.readFully(it) }
                val type = String(typeBytes, Charsets.US_ASCII)
                var size = size32
                var large = false
                if (size32 == 1L) {
                    // 64 位 largesize
                    size = raf.readLong()
                    large = true
                } else if (size32 == 0L) {
                    // size=0 表示「一直到文件末尾」
                    size = total - pos
                }
                val headerSize = if (large) 16 else 8
                if (size < headerSize) return Summary(boxes, null, null, null, total)
                if (pos + size > total) return Summary(boxes, null, null, null, total)
                boxes += Box(type, pos, size, large)
                pos += size
            }
            val moov = boxes.firstOrNull { it.type == "moov" }
            val mdat = boxes.firstOrNull { it.type == "mdat" }
            val brand = boxes.firstOrNull { it.type == "ftyp" }?.let { readMajorBrand(raf, it) }
            return Summary(boxes, moov, mdat, brand, total)
        }
    }

    private fun readMajorBrand(raf: RandomAccessFile, ftyp: Box): String? = runCatching {
        // ftyp 体：major_brand(4) minor_version(4) compatible_brands...
        raf.seek(ftyp.offset + ftyp.headerSize)
        val b = ByteArray(4).also { raf.readFully(it) }
        String(b, Charsets.US_ASCII)
    }.getOrNull()

    /**
     * 读 `moov` 下的直接子盒（用于定位 `mvhd` / `trak`）。
     * 层级只看一层：`moov` 内不会再嵌套别的容器到需要递归的程度。
     */
    fun children(file: File, parent: Box): List<Box> {
        if (parent.headerSize >= parent.size) return emptyList()
        RandomAccessFile(file, "r").use { raf ->
            val out = mutableListOf<Box>()
            var pos = parent.offset + parent.headerSize
            val end = parent.endOffset
            while (pos + 8 <= end) {
                raf.seek(pos)
                val size32 = raf.readInt().toLong() and 0xFFFFFFFFL
                val type = String(ByteArray(4).also { raf.readFully(it) }, Charsets.US_ASCII)
                var size = size32
                var large = false
                if (size32 == 1L) {
                    size = raf.readLong()
                    large = true
                } else if (size32 == 0L) {
                    size = end - pos
                }
                if (size < (if (large) 16 else 8) || pos + size > end) break
                out += Box(type, pos, size, large)
                pos += size
            }
            return out
        }
    }

    /** `mvhd` 的时间基与时长（用于重封装时换算时间戳）。 */
    data class MovieHeader(val timescale: Int, val duration: Long)

    /**
     * 解析 `mvhd`。支持 version 0（32 位）与 version 1（64 位）。
     * 失败返回 null（不猜时间基——猜错会让整段视频音画错位）。
     */
    fun readMovieHeader(file: File, mvhd: Box): MovieHeader? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(mvhd.offset + mvhd.headerSize)
            val version = raf.readUnsignedByte()
            raf.skipBytes(3) // flags
            if (version == 1) {
                raf.skipBytes(16)               // creation + modification (64-bit each)
                val timescale = raf.readInt()
                val duration = raf.readLong()
                MovieHeader(timescale, duration)
            } else {
                raf.skipBytes(8)                // creation + modification (32-bit each)
                val timescale = raf.readInt()
                val duration = raf.readInt().toLong() and 0xFFFFFFFFL
                MovieHeader(timescale, duration)
            }
        }
    }.getOrNull()

    /** 把 4 字节类型名与 size 写成盒头（写侧用）。 */
    fun header(type: String, payloadSize: Long): ByteArray {
        require(type.length == 4) { "box type must be 4 chars" }
        val buf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        buf.putInt((payloadSize + 8).toInt())
        buf.put(type.toByteArray(Charsets.US_ASCII))
        return buf.array()
    }

    /** 需要递归下钻的容器盒类型（其余视为叶子）。 */
    private val CONTAINERS = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex",
        "moof", "traf", "udta", "meta", "ilst"
    )

    /**
     * 递归遍历，回调每个盒及其在文件中的位置。
     *
     * 只对 [CONTAINERS] 下钻：`stsd`/`stco`/`stsz` 这类虽然内部有结构，
     * 但它们的「子项」不是盒，继续下钻会把二进制数据当盒头解析出错。
     */
    fun walk(file: File, onBox: (Box) -> Unit) {
        val top = readTopLevel(file)
        fun rec(box: Box) {
            onBox(box)
            if (box.type in CONTAINERS) {
                children(file, box).forEach { rec(it) }
            }
        }
        top.boxes.forEach { rec(it) }
    }

    /** 找出所有 `stco` / `co64` 盒（chunk 偏移表，重封装时必须改这些）。 */
    fun chunkOffsetTables(file: File): List<Box> {
        val out = mutableListOf<Box>()
        walk(file) { if (it.type == "stco" || it.type == "co64") out += it }
        return out
    }
}
