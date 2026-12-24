package com.nikonlink.app.camera.gallery

import java.util.Locale

/**
 * 渐进式头部探测（PRD v4.1 FR-81）。
 *
 * 旧实现只会一次性读固定 128KB 头部（`LENS_EXIF_HEAD_BYTES`）。NEF 的 MakerNote、
 * 长 EXIF、内嵌 JPEG 大预览在部分机型上超过 128KB，头部读不全就解析不出镜头/EXIF。
 * 这里按 240KB→16MB 8 档阶梯**逐步加读差分**（不是重复整取），一旦能解析出所需信息即停。
 *
 * 全纯 JVM（不依赖 Android / Bitmap），可单测。
 */
object HeaderProbe {

    /** 阶梯：240KB、256KB、512KB、1M、2M、4M、8M、16M（与档案里的 8 档一致）。 */
    val LADDER: IntArray = intArrayOf(
        245760, 262144, 524288, 1048576, 2097152, 4194304, 8388608, 16777216
    )

    /** 最大单次探测总量（16MB）；文件比这还小就停在实际大小。 */
    val MAX: Int get() = LADDER.last()

    /** 给定当前已读字节数，下一步应补读多少（0 = 不再读）。 */
    fun nextReadSize(alreadyRead: Int, fileSize: Long): Int {
        if (fileSize in 1 until alreadyRead) return 0
        val step = LADDER.firstOrNull { it > alreadyRead } ?: return 0
        val target = if (fileSize in 1..step.toLong()) fileSize.toInt() else step
        return (target - alreadyRead).coerceAtLeast(0)
    }

    /** 当前已读字节数落在第几档（0-based；超出最大档返回 LADDER.size）。 */
    fun tierOf(alreadyRead: Int): Int = LADDER.indexOfFirst { alreadyRead < it }.let {
        if (it < 0) LADDER.size else it
    }

    /**
     * 判断这段头部是否已经「够解析」。
     *
     * 支持两类：
     * - JPEG：SOI（FF D8）之后存在 EOI（FF D9）即整段 JPEG 完整；
     *   若没有 EOI，只有 SOS（FF DA）也算可开始解 EXIF（EXIF 在 SOS 之前的 APP1 里）。
     * - TIFF/NEF：头 4 字节是 `II*\0` / `MM\0*`，若在已读字节内找到第一个 IFD 的目录区
     *   （即长度足够覆盖 TIFF 头声明的 IFD0 偏移 + 目录表）则认为 EXIF 可读。
     *
     * 拿不准时返回 false，让调用方继续下一档（保守：多读一点好过误判）。
     */
    fun isSufficient(head: ByteArray): Boolean {
        if (head.isEmpty()) return false
        // JPEG
        if (head.size >= 4 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) {
            var i = 2
            while (i + 1 < head.size) {
                if (head[i] == 0xFF.toByte()) {
                    val m = head[i + 1].toInt() and 0xFF
                    // APP1(EXIF) 段完整？
                    if (m == 0xE1) {
                        val lenOff = i + 2
                        if (lenOff + 2 <= head.size) {
                            val len = ((head[lenOff].toInt() and 0xFF) shl 8) or
                                (head[lenOff + 1].toInt() and 0xFF)
                            if (len >= 2 && lenOff + len <= head.size) return true
                        }
                    }
                    if (m == 0xDA) return true        // SOS：EXIF 已结束
                    if (m == 0xD9) return true        // EOI：整段 JPEG 完整
                }
                i++
            }
            return false
        }
        // TIFF/NEF
        if (head.size >= 8) {
            val little = head[0] == 'I'.code.toByte() && head[1] == 'I'.code.toByte()
            val big = head[0] == 'M'.code.toByte() && head[1] == 'M'.code.toByte()
            if (little || big) {
                val magic = if (little) {
                    (head[2].toInt() and 0xFF) or ((head[3].toInt() and 0xFF) shl 8)
                } else {
                    ((head[2].toInt() and 0xFF) shl 8) or (head[3].toInt() and 0xFF)
                }
                if (magic == 42) {
                    val ifdOff = readU32(head, 4, little)
                    if (ifdOff > 0 && ifdOff + 2 <= head.size) {
                        // IFD0 表头（count）+ 至少 1 个 12 字节条目
                        val count = readU16(head, ifdOff, little)
                        if (count in 1..4096 && ifdOff + 2 + count * 12 <= head.size) return true
                    }
                }
            }
        }
        return false
    }

    private fun readU16(b: ByteArray, off: Int, little: Boolean): Int {
        val a = b[off].toInt() and 0xFF
        val c = b[off + 1].toInt() and 0xFF
        return if (little) a or (c shl 8) else (a shl 8) or c
    }

    private fun readU32(b: ByteArray, off: Int, little: Boolean): Int {
        val v0 = b[off].toInt() and 0xFF
        val v1 = b[off + 1].toInt() and 0xFF
        val v2 = b[off + 2].toInt() and 0xFF
        val v3 = b[off + 3].toInt() and 0xFF
        return if (little) v0 or (v1 shl 8) or (v2 shl 16) or (v3 shl 24)
        else (v0 shl 24) or (v1 shl 16) or (v2 shl 8) or v3
    }
}

/**
 * 头部/缩略缓存 LRU（FR-81）：总字节 ≤ [capacityBytes]（4MB），单条 > 4MB 不入缓存。
 * 纯 JVM、线程安全（synchronized）；键是对象 handle。
 */
class HeaderCache(private val capacityBytes: Int = DEFAULT_CAPACITY) {

    companion object {
        const val DEFAULT_CAPACITY = 4 * 1024 * 1024
        /** 单条超过该大小不入缓存（与档案一致） */
        const val MAX_ENTRY = 4 * 1024 * 1024
    }

    private val map = object : LinkedHashMap<Int, ByteArray>(16, 0.75f, true) {}

    @Synchronized
    fun put(handle: Int, bytes: ByteArray): Boolean {
        if (bytes.size > MAX_ENTRY || bytes.size > capacityBytes) return false
        map.remove(handle)
        map[handle] = bytes
        trim()
        return true
    }

    @Synchronized
    fun get(handle: Int): ByteArray? = map[handle]

    @Synchronized
    fun clear() = map.clear()

    @Synchronized
    fun size(): Int = map.size

    @Synchronized
    fun totalBytes(): Int = map.values.sumOf { it.size }

    @Synchronized
    fun remove(handle: Int): ByteArray? = map.remove(handle)

    private fun trim() {
        while (map.values.sumOf { it.size } > capacityBytes && map.size > 1) {
            val first = map.keys.firstOrNull() ?: break
            map.remove(first)
        }
    }
}

/**
 * 分段返回码分类（FR-83）。
 *
 * 0x2005（InvalidTransactionId / "partial unsupported"）在部分机身上意味着「不支持分段」，
 * 应**会话内记忆**并回退整取（0x1009），而不是把每个文件都撞一次、更不是当链路断了。
 * 0x2019（DeviceBusy）是可重试；其它归 LinkBroken（保留 .part 可续）。
 */
object PartialFailure {

    const val RC_OK = 0x2001
    const val RC_DEVICE_BUSY = 0x2019
    const val RC_INVALID_TRANSACTION = 0x2005

    enum class Outcome { OK, BUSY_RETRY, UNSUPPORTED, LINK_BROKEN }

    fun classify(responseCode: Int): Outcome = when (responseCode) {
        RC_OK -> Outcome.OK
        RC_DEVICE_BUSY -> Outcome.BUSY_RETRY
        RC_INVALID_TRANSACTION -> Outcome.UNSUPPORTED
        else -> Outcome.LINK_BROKEN
    }

    /** 从异常消息兜底判断（某些通道不抛码只抛文本）。 */
    fun classifyMessage(message: String?): Outcome {
        val m = message.orEmpty().lowercase(Locale.ROOT)
        return when {
            m.contains("unsupported") || m.contains("not supported") || m.contains("0x2005") -> Outcome.UNSUPPORTED
            m.contains("busy") || m.contains("0x2019") -> Outcome.BUSY_RETRY
            else -> Outcome.LINK_BROKEN
        }
    }

    /** 续传请求的边界校验：offset 必须在 [0, size] 内，chunk 不能超过请求范围。 */
    fun isRangeValid(offset: Long, chunk: Int, fileSize: Long): Boolean {
        if (offset < 0 || chunk <= 0) return false
        if (fileSize > 0 && offset >= fileSize) return false
        val remaining = if (fileSize > 0) fileSize - offset else Long.MAX_VALUE
        return chunk.toLong() <= remaining
    }

    /** 会话内「该机身不支持分段」记忆（调用方在连接建立时 reset）。 */
    class Memory {
        @Volatile
        var unsupported: Boolean = false
            private set

        fun note(outcome: Outcome): Boolean {
            if (outcome == Outcome.UNSUPPORTED) unsupported = true
            return unsupported
        }

        fun reset() {
            unsupported = false
        }
    }
}

/**
 * 自适应分块（FR-82）。
 *
 * 旧实现：按频段固定 4MB/8MB，失败减半。这里改成按**每块实测吞吐**升降档：
 * - 连续 K 块快（ms/KB 低于阈值）且无 DeviceBusy/无减半 → 升一档（上限 16MB）；
 * - 单块慢或 DeviceBusy / 0x2005 → 降一档（下限 240KB）；
 * - hysteresis：连续 2 次满足才升档，避免 AP/5GHz 抖动来回震荡。
 */
class AdaptiveChunk(
    initialBytes: Int = 4 * 1024 * 1024,
    private val minBytes: Int = 262144,
    private val maxBytes: Int = 16 * 1024 * 1024
) {
    companion object {
        /** 8 档阶梯（与 FR-81 同尺）：240K 256K 512K 1M 2M 4M 8M 16M */
        val LADDER: IntArray = intArrayOf(245760, 262144, 524288, 1048576, 2097152, 4194304, 8388608, 16777216)

        /** 升档阈值：单块平均吞吐高于 6 MB/s（即 ms/KB < 0.163）视为"跑得动更大块" */
        const val FAST_KB_PER_SEC = 6144.0
        /** 连续多少次快才升档 */
        const val FAST_STREAK_TO_UP = 3
    }

    var current: Int = initialBytes.coerceIn(minBytes, maxBytes)
        private set

    private var fastStreak = 0

    /** 一次分块结果回调：ok=成功；busy=0x2019；unsupported=0x2005；elapsedMs=该块耗时；bytes=该块字节。 */
    fun onBlock(ok: Boolean, elapsedMs: Long, bytes: Int, busy: Boolean = false, unsupported: Boolean = false) {
        if (!ok || busy || unsupported) {
            fastStreak = 0
            down()
            return
        }
        if (elapsedMs <= 0L || bytes <= 0) {
            fastStreak = 0
            return
        }
        val kbPerSec = (bytes / 1024.0) / (elapsedMs / 1000.0)
        if (kbPerSec >= FAST_KB_PER_SEC) {
            fastStreak++
            if (fastStreak >= FAST_STREAK_TO_UP) {
                fastStreak = 0
                up()
            }
        } else {
            fastStreak = 0
        }
    }

    private fun up() {
        val next = LADDER.firstOrNull { it > current } ?: return
        current = next.coerceAtMost(maxBytes)
    }

    private fun down() {
        val next = LADDER.lastOrNull { it < current && it >= minBytes } ?: return
        current = next
    }

    /** 每档的 ms/KB 基准（日志用）。 */
    fun msPerKb(elapsedMs: Long, bytes: Int): Double {
        if (bytes <= 0 || elapsedMs <= 0) return 0.0
        return elapsedMs / (bytes / 1024.0)
    }

}
