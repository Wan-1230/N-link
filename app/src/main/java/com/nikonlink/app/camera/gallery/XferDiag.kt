package com.nikonlink.app.camera.gallery

/**
 * 图传分诊（PRD v4.1 FR-86）。
 *
 * 把 `xfer_capability`（不支持分段）、`xfer_64bit`（32 位上限）、
 * `xfer_transient_disconnect`（瞬时抖动）、`channel_fallback`（通道回退）
 * 四类事件规则化成一句结论，写进 DiagnosticSummary 的「图传分诊」段。
 *
 * 纯 JVM，可单测。
 */
object XferDiag {

    data class Sample(
        val unsupportedPartial: Int = 0,
        val beyond32Bit: Int = 0,
        val transientDisconnect: Int = 0,
        val channelFallback: Int = 0,
        val incomplete: Int = 0,
        val total: Int = 0
    )

    enum class Cause {
        UNSUPPORTED_PARTIAL,
        BEYOND_32BIT,
        FLAKY_LINK,
        CHANNEL_FALLBACK,
        INCOMPLETE,
        OK,
        UNKNOWN
    }

    data class Verdict(val cause: Cause, val hint: String, val action: String) {
        val text: String get() = "$hint → $action"
    }

    fun diagnose(s: Sample): Verdict {
        if (s.total == 0 && s.unsupportedPartial == 0 && s.beyond32Bit == 0 &&
            s.transientDisconnect == 0 && s.channelFallback == 0 && s.incomplete == 0
        ) {
            return Verdict(Cause.UNKNOWN, "未找到图传事件", "在相机连接下完成一次传输后再看")
        }
        // 顺序按「是否改变了传输路径」排：能力位 > 32 位上限 > 掉线 > 回退 > 未凑齐
        if (s.unsupportedPartial > 0) {
            return Verdict(
                Cause.UNSUPPORTED_PARTIAL,
                "机身不支持分段（0x2005 / unsupported，${s.unsupportedPartial} 次）",
                "已记忆并回退整取；这类机型别再依赖续传，优先一次性取完"
            )
        }
        if (s.beyond32Bit > 0) {
            return Verdict(
                Cause.BEYOND_32BIT,
                "文件超出 32 位续传范围（${s.beyond32Bit} 次）",
                "确认该机身是否宣告 0x9431；宣告则打开 64 位偏移路径，未宣告只能整取"
            )
        }
        if (s.transientDisconnect > 0) {
            return Verdict(
                Cause.FLAKY_LINK,
                "链路瞬时抖动 ${s.transientDisconnect} 次（重试后成功）",
                "不是真断链；若同时出现超轮率高，按 AP 监看分诊查省电/带宽"
            )
        }
        if (s.channelFallback > 0) {
            return Verdict(
                Cause.CHANNEL_FALLBACK,
                "主通道失败后回退 ${s.channelFallback} 次",
                "看回退方向：USB→WiFi 多为线材/供电，WiFi→USB 多为信号或频段"
            )
        }
        if (s.incomplete > 0) {
            return Verdict(
                Cause.INCOMPLETE,
                "字节未凑齐 ${s.incomplete} 项",
                "保留 .part 可续；先确认 offset ≤ 文件大小，再排除 32 位上限"
            )
        }
        // 有传输记录但没有任何异常事件 = 正常
        if (s.total > 0) return Verdict(Cause.OK, "本次图传未见异常事件", "无需处理")
        return Verdict(Cause.UNKNOWN, "未找到图传事件", "在相机连接下完成一次传输后再看")
    }

    fun line(s: Sample): String = diagnose(s).let { "[${it.cause}] ${it.hint} → ${it.action}" }
}
