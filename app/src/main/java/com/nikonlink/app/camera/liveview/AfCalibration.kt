package com.nikonlink.app.camera.liveview

import java.util.Locale

/**
 * AF 属性回读标定（PRD v4.1 FR-66）。
 *
 * 现状：`AfReadback` 的 11 个候选码全部 `verified=false`，只能打日志。
 * 本类把「标定」变成一个**可复现、可判读**的过程，而不是靠人翻日志：
 *
 * 1. 每次触摸对焦后记录一份 [Sample]（属性码原始字节 + 当时的下发坐标/回显区域）；
 * 2. 对同一属性码，检查它的值**是否随点击位置变化**（变化 = 与该动作相关）；
 * 3. 再检查变化量与下发/回显坐标是否单调同向（正相关 = 很可能是坐标/索引）；
 * 4. 只有同时满足「多次变化 + 单调同向」，才把该码标为 `verified`。
 *
 * 纯 JVM，可单测；真机只需把日志填进 [Sample] 就能得出结论。
 * **找不到就保持未标定**——绝不把"碰巧变了"当成"对焦点码"。
 */
object AfCalibration {

    /** 一次触摸对焦的观测。 */
    data class Sample(
        /** 属性码 → 原始字节 */
        val readings: Map<Int, ByteArray>,
        /** 本次触发的归一化 x（0..1） */
        val tapX: Float,
        /** 相机回显区域的归一化中心 x（无回显时 null） */
        val echoX: Float?
    )

    data class Verdict(
        val code: Int,
        val label: String,
        val samples: Int,
        /** 取到的值是否随点击变化 */
        val varies: Boolean,
        /** 与 tapX 是否单调同向（相关系数 > 0.9） */
        val monotonic: Boolean,
        val verified: Boolean,
        val note: String
    )

    /** 把原始字节解释成一个可比较的数值（前 1/2/4 字节，大端）。取不到的返回 null。 */
    fun numeric(raw: ByteArray?): Long? {
        if (raw == null || raw.isEmpty()) return null
        val n = minOf(raw.size, 4)
        var v = 0L
        for (i in 0 until n) v = (v shl 8) or (raw[i].toLong() and 0xFF)
        return v
    }

    /**
     * 对一条属性码做标定判定。
     *
     * - 需要 ≥ [MIN_SAMPLES] 次样本，且其中至少 [MIN_DISTINCT] 个不同取值；
     * - 与 tapX 的 Pearson 相关系数绝对值 ≥ [MIN_CORR] 才认为"同向"。
     */
    fun evaluate(code: Int, label: String, samples: List<Sample>): Verdict {
        val values = ArrayList<Pair<Float, Long>>(samples.size)
        for (s in samples) {
            val v = numeric(s.readings[code]) ?: continue
            values.add(s.tapX to v)
        }
        if (values.size < MIN_SAMPLES) {
            return Verdict(code, label, values.size, false, false, false, "样本不足（需 ≥$MIN_SAMPLES）")
        }
        val distinct = values.map { it.second }.distinct().size
        val varies = distinct >= MIN_DISTINCT
        if (!varies) {
            return Verdict(code, label, values.size, false, false, false, "取值恒为 ${values.first().second}，与点击无关")
        }
        val r = correlation(values)
        val monotonic = kotlin.math.abs(r) >= MIN_CORR
        val verified = varies && monotonic
        val note = when {
            verified -> "随点击单调变化（r=${fmt(r)}），可作为对焦点码；需真机复核"
            else -> "取值有变化但不同向（r=${fmt(r)}），不是坐标/索引类"
        }
        return Verdict(code, label, values.size, varies, monotonic, verified, note)
    }

    /** 对全部候选码评估，返回按「可标定优先级」排序的结果。 */
    fun evaluateAll(samples: List<Sample>, candidates: List<AfReadback.Candidate>): List<Verdict> =
        candidates.map { evaluate(it.code, it.label, samples) }
            .sortedWith(compareByDescending<Verdict> { it.verified }
                .thenByDescending { it.monotonic }
                .thenByDescending { it.varies }
                .thenBy { it.code })

    /** 取「已验证」的第一个码；没有则 null（调用方保持降级为只显示点击位置）。 */
    fun pickVerified(verdicts: List<Verdict>): Verdict? = verdicts.firstOrNull { it.verified }

    /** 报告（可直接贴进 evidence/af_calibration.md）。 */
    fun report(verdicts: List<Verdict>): String = buildString {
        appendLine("AF 属性标定结果（样本仅供真机复核，未复核前不得据此绘制对焦框）")
        appendLine("| 属性码 | 名称 | 样本 | 是否变化 | 是否同向 | 可标定 | 说明 |")
        appendLine("|---|---|---:|---|---|---|---|")
        for (v in verdicts) {
            appendLine(
                "| 0x%04X | %s | %d | %s | %s | %s | %s |".format(
                    Locale.US, v.code, v.label, v.samples,
                    yn(v.varies), yn(v.monotonic), yn(v.verified), v.note
                )
            )
        }
        val picked = pickVerified(verdicts)
        appendLine()
        appendLine(if (picked != null) "建议标定码：0x%04X（%s）".format(picked.code, picked.label)
        else "未找到可标定的码 —— 保持只显示点击位置，不做假框。")
    }

    private fun correlation(pairs: List<Pair<Float, Long>>): Double {
        val n = pairs.size
        if (n < 2) return 0.0
        val mx = pairs.sumOf { it.first.toDouble() } / n
        val my = pairs.sumOf { it.second.toDouble() } / n
        var sxy = 0.0
        var sxx = 0.0
        var syy = 0.0
        for ((x, y) in pairs) {
            val dx = x - mx
            val dy = y - my
            sxy += dx * dy
            sxx += dx * dx
            syy += dy * dy
        }
        if (sxx <= 0.0 || syy <= 0.0) return 0.0
        return sxy / kotlin.math.sqrt(sxx * syy)
    }

    private fun yn(b: Boolean) = if (b) "✓" else "—"
    private fun fmt(v: Double) = String.format(Locale.US, "%.2f", v)

    const val MIN_SAMPLES = 6
    const val MIN_DISTINCT = 3
    const val MIN_CORR = 0.90
}
