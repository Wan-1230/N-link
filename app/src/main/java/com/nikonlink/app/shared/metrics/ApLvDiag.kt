package com.nikonlink.app.shared.metrics

/**
 * AP 监看分诊（PRD v4.1 FR-69）。
 *
 * 把已有的四组事件（`lv_ap_rate` / `ap_wifi` / `lv_profile` / `lv_round`）规则化成
 * **一句可执行的结论**，而不是让人自己对着数字猜。纯 JVM，可单测。
 *
 * 判据来源（2026-10-19 真机日志结论）：
 * - 带宽不足 → 每帧字节大 **且** 每帧耗时大；
 * - 空口省电 → 帧不大但周期性尖刺，或 `lock_stream=false`；
 * - 命令通道排队 → 触摸对焦/参数轮询后的超轮集中（`lvRound` 超时率与帧长不匹配）；
 * - 解码慢 → 取帧快但 `delivered/submitted` 低（由调用方另行传入）。
 */
object ApLvDiag {

    /** 一次 AP 监看的观测快照（缺的字段用 null / 0 表示"不知道"）。 */
    data class Sample(
        val msFrame: Double = Double.NaN,
        val kbFrame: Double = Double.NaN,
        val overrunPct: Double = Double.NaN,
        val lockSession: Boolean? = null,
        val lockStream: Boolean? = null,
        val freqMhz: Int = 0,
        val linkMbps: Int = 0,
        val profileWritten: Boolean? = null,
        val decodeDeliveredRatio: Double = Double.NaN,
        /** FR-72 补齐：单帧解码耗时（ms）。NaN = 未知；有值时能区分"解码慢"与"取帧慢"。 */
        val decodeMs: Double = Double.NaN
    )

    enum class Cause {
        BANDWIDTH,
        POWER_SAVE,
        COMMAND_QUEUE,
        DECODE,
        CAMERA_SIDE,
        OK,
        UNKNOWN
    }

    data class Verdict(val cause: Cause, val hint: String, val action: String) {
        val text: String get() = "$hint → $action"
    }

    // 阈值（真机可调；集中在这里便于以后改成配置项）
    const val BANDWIDTH_KB = 60.0
    const val BANDWIDTH_MS = 90.0
    const val OVERRUN_HIGH = 30.0
    const val OVERRUN_VERY_HIGH = 60.0
    const val GOOD_MS = 80.0
    const val LOW_MBPS = 30
    /** FR-72 补齐：单帧解码耗时达到这个值即判定"解码慢"（与 `DecodePressure.SLOW_MS` 同口径）。 */
    const val DECODE_SLOW_MS = 40.0

    fun diagnose(s: Sample): Verdict {
        val hasRate = !s.msFrame.isNaN()
        val decodeSlow = !s.decodeMs.isNaN() && s.decodeMs >= DECODE_SLOW_MS
        val ratioLow = !s.decodeDeliveredRatio.isNaN() && s.decodeDeliveredRatio < 0.9
        // 1) 解码段。三种情形要分开，否则「上屏率低」永远只能得到同一个建议：
        //    a) 解码确实慢（有耗时证据）→ 降解码精度；
        //    b) 有上屏率但没耗时数据 → 仍按解码处理（旧行为，未知时倾向最可能的一侧）；
        //    c) 上屏率低但解码很快 → 矛盾数据，不猜，让人去看 lv_decode_pressure 段。
        if (decodeSlow) {
            return Verdict(
                Cause.DECODE,
                "单帧解码 ${fmt(s.decodeMs)}ms" +
                    (if (ratioLow) "、上屏率只有 ${(s.decodeDeliveredRatio * 100).toInt()}%" else ""),
                "先降低解码目标尺寸（decode 段日志可确认）；相机端先不动"
            )
        }
        if (ratioLow && s.decodeMs.isNaN()) {
            return Verdict(
                Cause.DECODE,
                "取帧正常但上屏率只有 ${(s.decodeDeliveredRatio * 100).toInt()}%",
                "先降低解码目标尺寸（decode 段日志可确认）；相机端先不动"
            )
        }
        if (ratioLow && !decodeSlow) {
            return Verdict(
                Cause.UNKNOWN,
                "上屏率 ${(s.decodeDeliveredRatio * 100).toInt()}% 但单帧解码仅 ${fmt(s.decodeMs)}ms，两者矛盾",
                "附 lv_decode_pressure 段日志；不要据此降档，先确认采样窗口是否对齐"
            )
        }
        if (!hasRate) {
            return Verdict(Cause.UNKNOWN, "缺少 lv_ap_rate 数据", "请在 AP 下完整跑一次监看再看")
        }
        val big = !s.kbFrame.isNaN() && s.kbFrame >= BANDWIDTH_KB
        val slow = s.msFrame >= BANDWIDTH_MS

        // 2) 带宽：帧大 + 慢
        if (big && slow) {
            val tier = if (s.linkMbps > 0 && s.linkMbps < LOW_MBPS) {
                "协商速率仅 ${s.linkMbps}Mbps，先靠近机身/换 5GHz"
            } else {
                "可下调监看档位（0xD1AC）"
            }
            return Verdict(
                Cause.BANDWIDTH,
                "带宽不足（${fmt(s.kbFrame)}KB/帧、${fmt(s.msFrame)}ms/帧）",
                tier
            )
        }
        // 3) 省电：锁没拿到，或超轮高但帧不大不慢（尖刺型）
        if (s.lockStream == false || s.lockSession == false) {
            return Verdict(
                Cause.POWER_SAVE,
                "WifiLock 未持有（session=${s.lockSession ?: "?"}, stream=${s.lockStream ?: "?"}）",
                "确认 ROM 是否拒绝 WifiLock；拒绝时连续拉取是唯一保底，检查 AP_LV_CONTINUOUS_PULL 是否开"
            )
        }
        // 4) 命令排队：超轮率极高但单帧耗时并不慢（慢是排出来的，不是传出来的）——
        //    这一条必须排在「省电」之前判：否则 OVERRUN_HIGH 分支会先把排队态误判成省电。
        val notSlow = s.msFrame < BANDWIDTH_MS
        if (!s.overrunPct.isNaN() && s.overrunPct >= OVERRUN_VERY_HIGH && notSlow && !big) {
            return Verdict(
                Cause.COMMAND_QUEUE,
                "超轮率 ${fmt(s.overrunPct)}%，单帧 ${fmt(s.msFrame)}ms、${fmt(s.kbFrame)}KB 都正常",
                "触摸对焦/参数轮询与取帧抢同一条串行通道：先降参数轮询频率，或按 ADR 评估优先级通道"
            )
        }
        // 5) 省电/往返抖动：帧不大、单帧不慢，但超轮率高（尖刺型）
        if (!s.overrunPct.isNaN() && s.overrunPct >= OVERRUN_HIGH && !big && notSlow) {
            return Verdict(
                Cause.POWER_SAVE,
                "帧不大（${fmt(s.kbFrame)}KB）但超轮率 ${fmt(s.overrunPct)}%",
                "典型空口省电/往返抖动：确认 2.4G 还是 5G，必要时拉近或改档位"
            )
        }
        // 5) 相机侧：档位写了但没改善
        if (s.profileWritten == true && slow) {
            return Verdict(
                Cause.CAMERA_SIDE,
                "档位已写入但仍慢（${fmt(s.msFrame)}ms/帧）",
                "该档位可能不是更小的一档；用 lv_profile 的取值域重标定后再选"
            )
        }
        if (s.msFrame <= GOOD_MS) {
            return Verdict(Cause.OK, "单帧 ${fmt(s.msFrame)}ms、${fmt(s.kbFrame)}KB，已达目标", "无需处理")
        }
        return Verdict(Cause.UNKNOWN, "未命中已知形态", "附 lv_ap_rate / ap_wifi / lv_profile 三段日志")
    }

    /** 单行日志（写进 DiagnosticSummary 的「AP 监看分诊」段）。 */
    fun line(s: Sample): String {
        val v = diagnose(s)
        return "[${v.cause}] ${v.hint} → ${v.action}"
    }

    private fun fmt(v: Double): String =
        if (v.isNaN()) "?" else String.format(java.util.Locale.US, "%.1f", v)
}
