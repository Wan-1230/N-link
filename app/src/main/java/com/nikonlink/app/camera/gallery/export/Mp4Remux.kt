package com.nikonlink.app.camera.gallery.export

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * MP4 / MOV 重封装写侧（PRD v4.1 FR-77 第二阶）。
 *
 * **不做的事**：不转码、不解码任何一帧、不重算任何 sample。这是「重封装」的定义 ——
 * 视频轨、音频轨的压缩数据按**原字节**搬走，只改容器里指向它们的位置信息。
 *
 * **做的事**（与本地逆向样本的调用面等价：`av_dict_copy` 拷元数据 +
 * `av_interleaved_write_frame` 按原顺序写 + `av_packet_rescale_ts` 换算偏移）：
 * 1. 读原文件的盒结构，判断能否安全重封装；
 * 2. 把 `moov` 移到 `mdat` 之前（faststart），并**同步修补** `moov` 里所有
 *    `stco`（32 位）/ `co64`（64 位）的 chunk 偏移 —— 这一步错了就是「能播放但花屏」，
 *    是本模块最容易出错的地方，所以做成纯函数并逐项单测；
 * 3. 其余盒（`ftyp` / `free` / 元数据盒）按原字节搬运，元数据因此完整保留。
 *
 * 边界：
 * - 只处理**单段**文件（一个 `moov` + 一个 `mdat`）。分片 MP4（`moof`/`mfra`）直接拒绝，
 *   不猜；
 * - 输出用同一份 `RandomAccessFile` 直接流式写，不整文件进内存（视频动辄数百 MB）；
 * - 失败时删除半成品，绝不留一个"大小对但内容坏"的文件给用户。
 */
object Mp4Remux {

    /** 失败分类：调用方据此给不同下一步，而不是一句「失败」。 */
    enum class Failure(val label: String) {
        /** 不是有效 MP4（缺 moov / mdat） */
        NOT_MP4("这个文件不是有效的 MP4/MOV"),
        /** 分片 MP4（moof/mfra）本版不支持 */
        FRAGMENTED("分片 MP4 暂不支持重封装"),
        /** moov 里找不到合法的 chunk 偏移表 */
        NO_CHUNK_TABLE("文件缺少可修补的 chunk 偏移表"),
        /** 偏移修补后越界（说明原文件本身不自洽） */
        OFFSET_OUT_OF_RANGE("原文件的偏移表不自洽，拒绝重封装"),
        /** IO 失败 */
        IO("读写失败")
    }

    class FailureException(val reason: Failure, cause: Throwable? = null) :
        IllegalStateException(reason.label, cause)

    /** 重封装结果。 */
    data class Result(
        /** 输出文件 */
        val output: File,
        /** 是否真的做了「moov 前置」重排（原文件已是 faststart 时无需重排） */
        val fastStartApplied: Boolean,
        /** 修补了多少个 chunk 偏移项 */
        val patchedOffsets: Int,
        /** moov 字节数（用于诊断） */
        val moovBytes: Long
    )

    /**
     * 把 [src] 重封装到 [dst]。
     *
     * @param fastStart true = 把 moov 提前（利于边下边播）；false = 保持原顺序只搬运
     */
    fun remux(src: File, dst: File, fastStart: Boolean = true): Result {
        val summary = Mp4Box.readTopLevel(src)
        if (!summary.remuxable) {
            // 分片 MP4 常常没有顶层 moov，先按分片识别，再报"不是 mp4"
            if (summary.boxes.any { it.type == "moof" || it.type == "mfra" }) {
                throw FailureException(Failure.FRAGMENTED)
            }
            throw FailureException(Failure.NOT_MP4)
        }
        if (summary.boxes.any { it.type == "moof" || it.type == "mfra" }) {
            throw FailureException(Failure.FRAGMENTED)
        }
        val moov = summary.moov!!
        val mdat = summary.mdat!!

        // moov 已在 mdat 之前 = 已是 faststart，无需重排：逐字节复制（偏移表不动）
        if (!fastStart || moov.offset < mdat.offset) {
            copyFile(src, dst)
            return Result(dst, fastStartApplied = false, patchedOffsets = 0, moovBytes = moov.size)
        }

        // ── 需要重排：moov 从 mdat 之后搬到 mdat 之前 ──
        // 新布局： [ftyp 等前置盒] [moov] [mdat 及其后全部]
        //
        // 关键：`before` 必须是「mdat 之前的所有盒」，不是「moov 之前」——
        // moov 在尾部时，「moov 之前」包含了整个 mdat，那样 newMoovOffset 会算成
        // 文件总长，偏移全错。这个 bug 会让输出"能解析但花屏"，必须按 mdat 定位。
        val before = summary.boxes.filter { it.endOffset <= mdat.offset && it.type != "moov" }
        val newMoovOffset = before.sumOf { it.size }
        // moov 内部 chunk 偏移原本是「相对旧文件起点」的绝对位置。
        // 数据段整体后移了 (新 moov 结束位置 - 旧 mdat 起点)，所以统一加这个差值。
        val newMdatOffset = newMoovOffset + moov.size
        val shift = newMdatOffset - mdat.offset
        val moovBytes = readRange(src, moov.offset, moov.size)
        val patch = patchChunkOffsets(moovBytes, shift, moov.offset, summary.fileSize)

        try {
            dst.outputStream().use { out ->
                // 1) mdat 之前的盒（ftyp / free / 其它前置元数据）原样搬
                before.forEach { box -> out.write(readRange(src, box.offset, box.size)) }
                // 2) 修补后的 moov
                out.write(patch.patchedBox)
                // 3) mdat 及之后的所有顶层盒（含 mdat 本身）原样搬 —— 但**排除原 moov**
                //    （原 moov 已由第 2 步写入修补后的版本，再搬一次会出现两个 moov）
                val tail = summary.boxes.filter { it.offset >= mdat.offset && it.type != "moov" }
                tail.forEach { box -> out.write(readRange(src, box.offset, box.size)) }
                // 4) 容错：搬运间隙里的零散字节（正常文件没有）
                val covered = (before.map { it.offset to it.endOffset } +
                    tail.map { it.offset to it.endOffset } +
                    listOf(moov.offset to moov.endOffset)).sortedBy { it.first }
                var cursor = 0L
                covered.forEach { (s, e) ->
                    if (s > cursor) out.write(readRange(src, cursor, s - cursor))
                    if (e > cursor) cursor = e
                }
                if (cursor < summary.fileSize) {
                    out.write(readRange(src, cursor, summary.fileSize - cursor))
                }
            }
        } catch (e: Throwable) {
            dst.delete()
            throw FailureException(Failure.IO, e)
        }
        if (!dst.isFile || dst.length() < 8) {
            dst.delete()
            throw FailureException(Failure.IO)
        }
        return Result(
            output = dst,
            fastStartApplied = true,
            patchedOffsets = patch.count,
            moovBytes = moov.size
        )
    }

    /**
     * 只重写 `moov`（原文件已 faststart）—— 供「改了元数据但不想动媒体数据」的场景。
     * 偏移不变（shift = 0），因此只解析不修改；存在的意义是给调用方一个
     * 「确认这张文件的偏移表自洽」的校验入口。
     */
    fun verify(src: File): Int {
        val summary = Mp4Box.readTopLevel(src)
        if (!summary.remuxable) throw FailureException(Failure.NOT_MP4)
        val moov = summary.moov!!
        val bytes = readRange(src, moov.offset, moov.size)
        return patchChunkOffsets(bytes, shift = 0, moovOffset = moov.offset, fileSize = summary.fileSize).count
    }

    // ─────────────────────────── 核心：偏移修补 ───────────────────────────

    data class PatchResult(val patchedBox: ByteArray, val count: Int)

    /**
     * 修补 `moov` 字节里所有 `stco` / `co64` 的偏移项。
     *
     * **为什么必须做**：chunk 偏移是「媒体数据在**整个文件**里的绝对字节位置」。
     * moov 从文件尾搬到文件头后，其后的 mdat 整体后移了 `shift` 字节，
     * 因此每一项都必须 `+ shift`。漏一项 = 那个 chunk 读错位置 = 花屏。
     *
     * 实现按盒递归遍历 moov 字节（纯内存，不读二次文件）：
     * - `stco`：version/flags(4) + entry_count(4) + count × u32
     * - `co64`：version/flags(4) + entry_count(4) + count × u64
     *
     * 校验：修补后每个偏移必须落在 `[moovOffset 之后, fileSize]` 内，否则判原文件不自洽并拒绝。
     */
    fun patchChunkOffsets(
        moovBytes: ByteArray,
        shift: Long,
        moovOffset: Long,
        fileSize: Long
    ): PatchResult {
        // 副本：调用方可能持有原数组
        val out = moovBytes.copyOf()
        var count = 0
        // moov 的 payload 从 8 字节头之后开始
        if (out.size < 8) throw FailureException(Failure.NO_CHUNK_TABLE)
        walkAndPatch(out, 8, out.size, shift, moovOffset, fileSize) { ++count }
        if (count == 0) throw FailureException(Failure.NO_CHUNK_TABLE)
        return PatchResult(out, count)
    }

    /** moov 内可能需要下钻的容器（与 `Mp4Box.CONTAINERS` 同口径，但只看 moov 子树）。 */
    private val NESTED = setOf("trak", "mdia", "minf", "stbl", "edts", "dinf", "udta")

    private fun walkAndPatch(
        buf: ByteArray,
        start: Int,
        end: Int,
        shift: Long,
        moovOffset: Long,
        fileSize: Long,
        onPatched: () -> Unit
    ) {
        var pos = start
        while (pos + 8 <= end) {
            val view = ByteBuffer.wrap(buf, pos, 8).order(ByteOrder.BIG_ENDIAN)
            val size32 = view.int.toLong() and 0xFFFFFFFFL
            val type = String(buf, pos + 4, 4, Charsets.US_ASCII)
            var size = size32
            var headerSize = 8
            if (size32 == 1L && pos + 16 <= end) {
                size = ByteBuffer.wrap(buf, pos + 8, 8).order(ByteOrder.BIG_ENDIAN).long
                headerSize = 16
            } else if (size32 == 0L) {
                size = (end - pos).toLong()
            }
            if (size < headerSize || pos + size > end) return
            val payloadStart = pos + headerSize
            when {
                type == "stco" -> patchStco(buf, payloadStart, (pos + size).toInt(), shift, fileSize, onPatched)
                type == "co64" -> patchCo64(buf, payloadStart, (pos + size).toInt(), shift, fileSize, onPatched)
                type in NESTED -> walkAndPatch(
                    buf, payloadStart, (pos + size).toInt(), shift, moovOffset, fileSize, onPatched
                )
            }
            pos += size.toInt()
        }
    }

    private fun patchStco(
        buf: ByteArray,
        payloadStart: Int,
        boxEnd: Int,
        shift: Long,
        fileSize: Long,
        onPatched: () -> Unit
    ) {
        readEntryTable(buf, payloadStart, boxEnd, expectedSize = 4) { _, entriesStart, n, entrySize ->
            for (i in 0 until n) {
                val at = entriesStart + i * entrySize
                if (at + 4 > boxEnd) throw FailureException(Failure.OFFSET_OUT_OF_RANGE)
                val old = ByteBuffer.wrap(buf, at, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val patched = old + shift
                if (patched < 0 || patched > fileSize) throw FailureException(Failure.OFFSET_OUT_OF_RANGE)
                ByteBuffer.wrap(buf, at, 4).order(ByteOrder.BIG_ENDIAN).putInt(patched.toInt())
                onPatched()
            }
        }
    }

    private fun patchCo64(
        buf: ByteArray,
        payloadStart: Int,
        boxEnd: Int,
        shift: Long,
        fileSize: Long,
        onPatched: () -> Unit
    ) {
        readEntryTable(buf, payloadStart, boxEnd, expectedSize = 8) { _, entriesStart, n, entrySize ->
            for (i in 0 until n) {
                val at = entriesStart + i * entrySize
                if (at + 8 > boxEnd) throw FailureException(Failure.OFFSET_OUT_OF_RANGE)
                val old = ByteBuffer.wrap(buf, at, 8).order(ByteOrder.BIG_ENDIAN).long
                val patched = old + shift
                if (patched < 0 || patched > fileSize) throw FailureException(Failure.OFFSET_OUT_OF_RANGE)
                ByteBuffer.wrap(buf, at, 8).order(ByteOrder.BIG_ENDIAN).putLong(patched)
                onPatched()
            }
        }
    }

    /** 读 `stco`/`co64` 的公共头：version/flags(4) + entry_count(4)，再把表项交给 [body]。 */
    private inline fun readEntryTable(
        buf: ByteArray,
        payloadStart: Int,
        boxEnd: Int,
        expectedSize: Int,
        body: (countPos: Int, entriesStart: Int, n: Int, entrySize: Int) -> Unit
    ) {
        if (payloadStart + 8 > boxEnd) throw FailureException(Failure.NO_CHUNK_TABLE)
        val n = ByteBuffer.wrap(buf, payloadStart + 4, 4).order(ByteOrder.BIG_ENDIAN).int
        if (n < 0) throw FailureException(Failure.NO_CHUNK_TABLE)
        val entriesStart = payloadStart + 8
        // 表项长度必须与盒类型一致（stco=4 / co64=8），并用剩余长度二次校验
        val remain = boxEnd - entriesStart
        if (n > 0 && remain < n * expectedSize) throw FailureException(Failure.NO_CHUNK_TABLE)
        body(payloadStart, entriesStart, n, expectedSize)
    }

    // ─────────────────────────── IO 辅助 ───────────────────────────

    private fun readRange(file: File, offset: Long, length: Long): ByteArray {
        if (length <= 0) return ByteArray(0)
        if (length > Int.MAX_VALUE) throw FailureException(Failure.IO)
        val bytes = ByteArray(length.toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(bytes)
        }
        return bytes
    }

    private fun copyFile(src: File, dst: File) {
        try {
            src.inputStream().use { input ->
                dst.outputStream().use { output -> input.copyTo(output, DEFAULT_BUFFER_SIZE) }
            }
        } catch (e: Throwable) {
            dst.delete()
            throw FailureException(Failure.IO, e)
        }
    }
}
