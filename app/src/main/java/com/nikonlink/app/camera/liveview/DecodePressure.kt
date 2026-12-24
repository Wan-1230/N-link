package com.nikonlink.app.camera.liveview

/**
 * 解码压力判定（PRD v4.1 FR-72 补齐段）。
 *
 * 为什么需要这个类：`LvFrameDecoder` 只有「被顶掉的帧数」一个侧面证据
 * （`delivered/submitted`）。这个比例低有两种截然不同的原因：
 *
 * 1. **解码太慢**：单帧解码耗时超过取帧间隔，队列永远是满的、永远在丢帧；
 * 2. **取帧太慢**：解码器其实很闲，是链路没送来新帧（AP 带宽/往返问题）。
 *
 * 两者的修法完全相反（前者降解码分辨率，后者降监看档位/改链路），
 * 只看上屏率会把它们混成一句「上屏率低」。所以这里把**单帧解码耗时**也纳入判定，
 * 并给出「要不要降一档解码精度」的结论。
 *
 * 纯 JVM：没有 Android 依赖，可直接单测；阈值集中在此，真机可调。
 */
object DecodePressure {

    /** 单帧解码耗时达到这个值就认为解码器跟不上（640×424 在低端机上常见 25–40ms）。 */
    const val SLOW_MS = 40.0

    /** 上屏率低于这个值认为在丢帧。与 [com.nikonlink.app.shared.metrics.ApLvDiag] 同口径。 */
    const val LOW_RATIO = 0.90

    /** 恢复门槛：上屏率回到 98% 且单帧解码回到 25ms 以内，才允许恢复精度（留迟滞）。 */
    const val RECOVER_RATIO = 0.98
    const val RECOVER_MS = 25.0

    /** 连续多少个窗口满足恢复条件才真的恢复（防止在阈值附近来回抖）。 */
    const val RECOVER_WINDOWS = 2

    /** 一个观测窗口的输入。缺的字段用 NaN 表示「不知道」，不做假设。 */
    data class Window(
        val deliveredRatio: Double = Double.NaN,
        val avgDecodeMs: Double = Double.NaN
    )

    /** 判定结论。 */
    data class Verdict(
        /** 是否应当降一档解码精度（inSampleSize 再 ×2） */
        val degrade: Boolean,
        /** 结论行（写日志/诊断摘要） */
        val reason: String
    ) {
        companion object {
            val NONE = Verdict(false, "解码正常")
        }
    }

    /**
     * 单窗口判定。
     *
     * 注意：`avgDecodeMs` 比上屏率**更可信**——上屏率会被「取帧慢」稀释成低值，
     * 而解码耗时只反映解码器自己的开销。所以两个条件任一成立都判降档，
     * 但文案要区分开，否则用户在日志里看到的还是同一句话。
     */
    fun evaluate(w: Window): Verdict {
        val slow = !w.avgDecodeMs.isNaN() && w.avgDecodeMs >= SLOW_MS
        val lossy = !w.deliveredRatio.isNaN() && w.deliveredRatio < LOW_RATIO
        if (!slow && !lossy) return Verdict.NONE
        val reason = when {
            slow && lossy ->
                "单帧解码 ${fmt(w.avgDecodeMs)}ms 且上屏率 ${pct(w.deliveredRatio)}：解码器跟不上"
            slow ->
                "单帧解码 ${fmt(w.avgDecodeMs)}ms（上屏率 ${pct(w.deliveredRatio)}）：解码器跟不上"
            else ->
                "上屏率 ${pct(w.deliveredRatio)} 但单帧解码 ${fmt(w.avgDecodeMs)}ms：丢帧不是解码造成的"
        }
        return Verdict(true, reason)
    }

    /**
     * 带迟滞的状态机：调用方每个窗口喂一次，拿回「当前是否应当降精度」。
     *
     * 只有 `degrade` 成立才降；恢复要求连续 [RECOVER_WINDOWS] 个窗口都满足恢复条件，
     * 避免在阈值附近每窗口翻转一次（每次翻转都会让画面清晰度跳一下）。
     */
    class Governor {
        /** 当前是否处于降精度状态 */
        var degraded: Boolean = false
            private set

        private var goodWindows = 0

        /** 最近一次结论（供日志） */
        var lastReason: String = ""
            private set

        fun onWindow(w: Window): Boolean {
            val v = evaluate(w)
            if (v.degrade) {
                goodWindows = 0
                degraded = true
                lastReason = v.reason
                return degraded
            }
            // 本窗口正常：只有在「已经降过」时才需要数恢复窗口
            if (!degraded) {
                goodWindows = 0
                lastReason = v.reason
                return false
            }
            val recovered = !w.deliveredRatio.isNaN() && w.deliveredRatio >= RECOVER_RATIO &&
                !w.avgDecodeMs.isNaN() && w.avgDecodeMs < RECOVER_MS
            if (!recovered) {
                goodWindows = 0
                lastReason = v.reason
                return degraded
            }
            goodWindows++
            if (goodWindows >= RECOVER_WINDOWS) {
                degraded = false
                goodWindows = 0
                lastReason = "连续 $RECOVER_WINDOWS 个窗口恢复正常，解码精度已恢复"
            } else {
                lastReason = "恢复中（$goodWindows/$RECOVER_WINDOWS）"
            }
            return degraded
        }

        fun reset() {
            degraded = false
            goodWindows = 0
            lastReason = ""
        }
    }

    private fun fmt(v: Double) = if (v.isNaN()) "?" else String.format(java.util.Locale.US, "%.1f", v)

    private fun pct(v: Double) =
        if (v.isNaN()) "?" else "${(v * 100).toInt()}%"
}
