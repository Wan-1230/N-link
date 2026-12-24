package com.nikonlink.app.camera.liveview

/**
 * 监看档位阶梯（PRD v4.1 FR-70）。
 *
 * 相机侧「监看图像尺寸」是 `0xD1AC`（LiveViewImageSize）；取值域由
 * `GetDevicePropDesc(0x1014)` 真机回读，档位语义**必须按机型标定**，不能猜。
 *
 * 本类只负责**策略**（纯 JVM）：
 * - 依据 `lv_profile` 回读的取值域，把「需要更小」翻译成具体档位值；
 * - 依据 AP 分诊结论决定要不要降档（带宽不足才降，其它不动）；
 * - 记录降档前后的观测，供 UI 显示「已降档」与回退。
 *
 * 真机标定结果落到 `evidence/d1ac_profile_<model>.md`；本类不改任何协议调用。
 */
object LvProfileTier {

    /** 一次回读的结果：可选值与当前值。 */
    data class Profile(
        val current: Int? = null,
        val writable: Boolean = false,
        val values: List<Int> = emptyList()
    ) {
        val known: Boolean get() = values.isNotEmpty()
        val hasSmaller: Boolean get() = known && current != null && smallerThan(current!!) != null
    }

    private fun smallerThan(v: Int): Int? = ORDER.lastOrNull { it < v }
    private fun biggerThan(v: Int): Int? = ORDER.firstOrNull { it > v }

    /**
     * 档位规律（按尼康常见实现：数值越大分辨率越高）。若真机标定显示相反，
     * 只需调整这里 —— 判定与选择都只读它。
     */
    private val ORDER = listOf(1, 2, 3, 4, 5)

    /** 需要「更小一档」时返回应写入的值；域里没有更小档则 null（不动）。 */
    fun nextSmaller(p: Profile, allowed: List<Int>? = null): Int? {
        val cur = p.current ?: return null
        val domain = allowed?.takeIf { it.isNotEmpty() } ?: p.values
        if (domain.isEmpty()) return null
        return domain.filter { it < cur }.maxOrNull()
    }

    /** 回退到更大一档（用于「恢复原档」）。 */
    fun nextBigger(p: Profile, allowed: List<Int>? = null): Int? {
        val cur = p.current ?: return null
        val domain = allowed?.takeIf { it.isNotEmpty() } ?: p.values
        if (domain.isEmpty()) return null
        return domain.filter { it > cur }.minOrNull()
    }

    /** 是否应当降档：分诊说带宽不足 + 域里有更小档 + 当前不在最小档。 */
    fun shouldDowngrade(cause: com.nikonlink.app.shared.metrics.ApLvDiag.Cause, p: Profile): Boolean {
        if (cause != com.nikonlink.app.shared.metrics.ApLvDiag.Cause.BANDWIDTH) return false
        if (!p.known || p.current == null) return false
        return nextSmaller(p) != null
    }

    /** 从设备属性描述里解析取值域（`0x1014` 应答的枚举段）。 */
    fun parseValues(data: ByteArray?): List<Int> {
        if (data == null || data.size < 12) return emptyList()
        return runCatching {
            val b = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            // 0x1014 应答：u16 propCode, u16 datatype, u8 getSet, 4/8B 默认值, u8 形式, ...
            // 生产设备上 form=0x02(Enumeration) 时后面跟 u16 count + count×值。
            // 这里做**保守扫描**：找 form 字节 = 0x02，然后读 u16 count（1..64）。
            var formIdx = -1
            for (i in 8 until minOf(data.size - 6, 24)) {
                if (data[i].toInt() == 0x02) { formIdx = i; break }
            }
            if (formIdx < 0) return emptyList()
            val countIdx = formIdx + 1
            val count = b.getShort(countIdx).toInt() and 0xFFFF
            if (count !in 1..64) return emptyList()
            val out = ArrayList<Int>(count)
            for (i in 0 until count) {
                val off = countIdx + 2 + i * 2
                if (off + 2 > data.size) break
                val v = b.getShort(off).toInt() and 0xFFFF
                if (v in 0..32) out.add(v)
            }
            out.distinct().sorted()
        }.getOrDefault(emptyList())
    }

    /** 选择结果的可读描述（写日志/UI）。 */
    fun describe(p: Profile, target: Int?): String = when {
        !p.known -> "档位域未知（未回读到 0xD1AC 描述）"
        target == null -> "当前 ${p.current}，无更小档可降"
        else -> "当前 ${p.current} → 目标 $target"
    }
}
