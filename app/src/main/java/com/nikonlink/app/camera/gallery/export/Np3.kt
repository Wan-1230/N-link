package com.nikonlink.app.camera.gallery.export

/**
 * Nikon 优化校准（`.NP3`）结构解析（PRD v4.1 FR-64a）。
 *
 * 实测格式（对样例逐字节核对）：
 * ```
 * 0x00  "NCP\0"            魔数
 * 0x04  u32 版本（=1）
 * 0x08  u32 未知（样例 = 4）
 * 0x0C  4 字节 ASCII（样例 "0310"）
 * 0x10  u32 未知（样例 512）
 * 0x14  u32 名称长度 n
 * 0x18  n 字节 UTF-8 名称（样例 "123-24Look_24Frames"）
 * 之后  TLV 链：u16 tag + u32 len + len 字节 payload（tag 递增）
 * 末尾  u16 大端单调表 = 色调曲线采样（升序，最后一项约 0x68xx/0x6c..）
 * ```
 *
 * **诚实边界**：TLV 里各 tag 的语义（锐化/清晰度/对比度/饱和度等）**未经真机标定**，
 * 本类只把 tag → 字节 原样暴露，不声称某一项是「锐化」。唯一被验证可用的是
 * 尾部**单调曲线**（形态与数值范围都符合 8→16bit 色调映射），因此
 * [Np3Preset.curve] 是唯一参与渲染的部分；其余字段留给后续标定。
 */
object Np3 {

    private val MAGIC = byteArrayOf('N'.code.toByte(), 'C'.code.toByte(), 'P'.code.toByte(), 0)

    const val MAX_BYTES = 256 * 1024
    const val CURVE_POINTS = 256

    data class Field(val tag: Int, val payload: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Field && other.tag == tag && other.payload.contentEquals(payload)

        override fun hashCode(): Int = tag * 31 + payload.contentHashCode()
    }

    data class Np3Preset(
        val version: Int,
        val name: String,
        val fields: List<Field>,
        /** 256 点色调曲线（8bit 输入 → 8bit 输出，已归一化）；空表示该文件没有可识别曲线。 */
        val curve: IntArray
    ) {
        val fieldCount: Int get() = fields.size
        val hasCurve: Boolean get() = curve.size == CURVE_POINTS

        fun field(tag: Int): ByteArray? = fields.firstOrNull { it.tag == tag }?.payload

        fun describe(): String = buildString {
            append(name.ifBlank { "未命名预设" })
            append(" · v").append(version)
            append(" · ").append(fieldCount).append(" 项")
            if (hasCurve) append(" · 曲线")
        }
    }

    /**
     * 解析。返回 null 表示不是合法 NP3（魔数/长度/结构不符）。
     * 结构可疑时一律拒绝，不猜——错误的色彩映射比"没有预设"更糟。
     *
     * 实测布局（对样例逐字节核对，2026-12-25）：
     * - `0x00` `NCP\0`；`0x04` u32 版本（样例 = 0x00000100，按大端即 256）
     * - `0x14` u32 名称长度；`0x18` 名称
     * - 之后是 **8 字节一组的 TLV**：`u32 tag(值×256) + u32 len + payload`
     *   （例：`00000300 00000002 0020` → tag 3, len 2, 值 0x0020 = 32）
     * - `tag=2` 的 payload 是**曲线块**：18 字节头（`"I0" 00 ff 00 ff 01 01 04 00 00 3a 17 b6 9a ff d0 00`）
     *   + 256 个 u16 单调表（0 → 约 0x68xx）。这 256 点是唯一被验证可用、
     *   且能直接当 8→8bit 映射表用的部分。
     */
    fun parse(bytes: ByteArray): Np3Preset? {
        if (bytes.size < 32 || bytes.size > MAX_BYTES) return null
        for (i in MAGIC.indices) if (bytes[i] != MAGIC[i]) return null

        val version = readU32(bytes, 4) ?: return null
        if (version !in 1..4096) return null

        val nameLen = readU32(bytes, 0x14) ?: return null
        if (nameLen !in 0..1024 || 0x18 + nameLen > bytes.size) return null
        val name = runCatching {
            String(bytes, 0x18, nameLen, Charsets.UTF_8).trimEnd('\u0000', '\uFFFD').trim()
        }.getOrDefault("")

        val fields = readTlv(bytes, 0x18 + nameLen)
        val curve = fields.firstOrNull { it.tag == TAG_CURVE }?.let { parseCurveBlock(it.payload) }
            ?: IntArray(0)
        return Np3Preset(version, name, fields, curve)
    }

    /** `tag=2`：曲线块（18 字节头 + 256×u16）。 */
    const val TAG_CURVE = 2
    private const val CURVE_HEADER = 18

    /**
     * TLV 链：`u32 tag + u32 len + payload`。
     *
     * 实测编码不统一（样例逐条核对）：参数项写成 `真实 tag × 256`（如 `0x00000300` → tag 3），
     * 而**曲线块写成裸 tag=2**（`0x00000002`）。因此这里两种都接受：
     * 低 8 位为 0 → 除以 256；否则按原值。不强制单调（曲线块排在参数项之后）。
     */
    private fun readTlv(bytes: ByteArray, from: Int): List<Field> {
        val out = ArrayList<Field>()
        var p = from
        val seen = HashSet<Int>()
        while (p + 8 <= bytes.size) {
            val rawTag = readU32(bytes, p) ?: break
            val len = readU32(bytes, p + 4) ?: break
            if (len < 0 || len > 4096 || p + 8 + len > bytes.size) break
            val tag = if (rawTag != 0 && rawTag and 0xFF == 0) rawTag ushr 8 else rawTag
            if (tag < 0 || tag > 1024 || !seen.add(tag)) break
            out.add(Field(tag, bytes.copyOfRange(p + 8, p + 8 + len)))
            p += 8 + len
            if (out.size >= 128) break
        }
        return out
    }

    /** 曲线块：跳过头，取 256 个 u16 并归一化到 0..255。 */
    fun parseCurveBlock(payload: ByteArray): IntArray {
        if (payload.size < CURVE_HEADER + CURVE_POINTS * 2) return IntArray(0)
        val raw = IntArray(CURVE_POINTS)
        for (i in 0 until CURVE_POINTS) {
            val off = CURVE_HEADER + i * 2
            raw[i] = ((payload[off].toInt() and 0xFF) shl 8) or (payload[off + 1].toInt() and 0xFF)
        }
        for (i in 1 until CURVE_POINTS) if (raw[i] < raw[i - 1]) return IntArray(0)
        val min = raw.first().toFloat()
        val maxV = raw.last().toFloat()
        if (maxV - min < 0x0800) return IntArray(0)
        val out = IntArray(CURVE_POINTS)
        for (i in 0 until CURVE_POINTS) {
            out[i] = (((raw[i] - min) / (maxV - min)) * 255f).toInt().coerceIn(0, 255)
        }
        return out
    }

    private fun readU16(b: ByteArray, off: Int): Int? {
        if (off + 2 > b.size) return null
        return ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)
    }

    private fun readU32(b: ByteArray, off: Int): Int? {
        if (off + 4 > b.size) return null
        val v = ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)
        return if (v < 0) null else v
    }

    /** 文件名 → 预设显示名（去掉扩展名）。 */
    fun nameFromFile(fileName: String): String {
        val base = fileName.substringAfterLast('/').substringAfterLast('\\')
        return base.substringBeforeLast('.', base).ifBlank { base }.ifBlank { "未命名预设" }
    }
}
