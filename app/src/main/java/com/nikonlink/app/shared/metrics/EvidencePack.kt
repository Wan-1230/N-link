package com.nikonlink.app.shared.metrics

import com.nikonlink.app.camera.liveview.AfCalibration
import com.nikonlink.app.camera.liveview.AfConsistency
import com.nikonlink.app.camera.liveview.LvProfileTier
import com.nikonlink.app.device.ptp.OpcodeProbe
import java.util.Locale

/**
 * 真机证据包生成器（PRD v4.1 §八 与 §七 M0 的落地产物）。
 *
 * **要解决的问题**：PRD 要求 5 份 evidence（AF 标定 / AF 矩阵 / 档位域 / 操作码探测 /
 * 图传与监看三段日志）。原来的做法是让人在真机上手动点、手动抄、手动贴进 Markdown，
 * 结果要么漏项、要么抄错、要么"看起来跑过了"。这里把五段拼成**一个文件**，
 * 每段都带"这份数据能证明什么 / 不能证明什么"，缺数据时显式写「未采集」。
 *
 * 三条硬约束：
 * 1. **纯函数、无 Android 依赖、不联网**：输入是各模块已产出的只读快照，输出文本；
 * 2. **缺数据必须显式写"未采集"，不能留空**：空白段落最容易被误读成"通过"；
 * 3. **不含敏感字段**：不写 SSID / IP / 文件名 / 序列号（这些不在输入里，也不在这里拼）。
 *
 * 与 [DiagnosticSummary] 的分工：那个是「从日志文本反推结论」，这个是「把已有结论装订成册」。
 */
object EvidencePack {

    /** 一次真机会话能采到的全部证据（缺的用 null / 空表示"没采"）。 */
    data class Input(
        val device: String = "",
        val firmware: String = "",
        val capturedAt: String = "",
        /** FR-66：AF 属性标定结论（`AfCalibration.Verdict` 列表） */
        val afCalibration: List<AfCalibration.Verdict> = emptyList(),
        /** FR-68：矩阵格子 → 判定（key 用 `AfConsistency.Cell.label`） */
        val afMatrix: Map<String, AfConsistency.Verdict> = emptyMap(),
        /** FR-70：`0xD1AC` 档位域回读 */
        val lvProfile: LvProfileTier.Profile = LvProfileTier.Profile(),
        /** FR-75：相机宣告支持的操作码（`GetDeviceInfo` 的 SupportedOperations） */
        val advertisedOpcodes: Set<Int>? = null,
        /** FR-69/70/72：AP 监看分诊结论 */
        val apVerdict: ApLvDiag.Verdict? = null,
        /** FR-72：单帧解码耗时（ms） */
        val decodeMs: Double = Double.NaN,
        /** FR-81~84：分段/64 位偏移/自适应分块的实际观测 */
        val transferNotes: List<String> = emptyList(),
        /** FR-85/86：传输↔监看让路与瞬时断连观测 */
        val linkNotes: List<String> = emptyList()
    )

    /**
     * 装订成一份 Markdown。
     *
     * 结构固定为「元信息 → 五段证据 → 待补清单」：最后一段把所有未采集项列出来，
     * 让人一眼看到这次窗口还差什么，而不是翻完整份才发现某段是空的。
     */
    fun render(input: Input): String = buildString {
        appendLine("# N-Link v4.1 真机证据包")
        appendLine()
        appendLine("| 项 | 值 |")
        appendLine("|---|---|")
        appendLine("| 采集时间 | ${input.capturedAt.ifBlank { "未填" }} |")
        appendLine("| 机型 | ${input.device.ifBlank { "未填" }} |")
        appendLine("| 固件 | ${input.firmware.ifBlank { "未填" }} |")
        appendLine("| 版本 | v4.1.0（全部新闸门默认关，本包数据来自手动开闸后） |")
        appendLine()
        appendLine("> 本文件由 App 内「生成证据包」产出，全部为本地计算，不含 SSID / IP / 文件名 / 序列号。")
        appendLine("> 每段末尾都写了「能证明什么 / 不能证明什么」，引用时请连边界一起引用。")
        appendLine()

        val missing = mutableListOf<String>()

        // ─── 段 1：AF 属性标定（FR-66） ───
        appendLine("## 1. AF 属性标定（FR-66）")
        appendLine()
        if (input.afCalibration.isEmpty()) {
            missing += "AF 属性标定（需连续 6 次以上触摸对焦）"
            appendLine("**未采集**：本会话没有触摸对焦样本。")
            appendLine()
            appendLine("采集方法：进入监看 → 在不同位置连续触摸对焦 ≥6 次（建议 12 次，覆盖画面四角与中心）。")
        } else {
            appendLine(AfCalibration.report(input.afCalibration).trim())
            appendLine()
            appendLine("**能证明**：该属性码的取值是否随点击位置单调同向变化（r≥0.90、≥6 样本、≥3 个不同取值）。")
            appendLine("**不能证明**：它在别的机型上也成立；也不证明它是「对焦点坐标」而不是「区域索引」。")
        }
        appendLine()

        // ─── 段 2：AF 一致性矩阵（FR-68） ───
        appendLine("## 2. 对焦点一致性矩阵（FR-68）")
        appendLine()
        val matrix = AfConsistency.matrix()
        appendLine(AfConsistency.report(matrix, input.afMatrix).trim())
        appendLine()
        if (input.afMatrix.isEmpty()) {
            missing += "AF 一致性矩阵（54 格，至少跑满单通道 18 格）"
        }
        appendLine("**能证明**：在这台机、这一组缩放/朝向/AF 模式下，框的中心偏差与形状是否在容差内。")
        appendLine("**不能证明**：未跑的格（含其它通道）也一致；矩阵未跑满时不得对外声称「三通道一致」。")
        appendLine()

        // ─── 段 3：监看档位域（FR-70） ───
        appendLine("## 3. 监看档位 `0xD1AC` 取值域（FR-70）")
        appendLine()
        val p = input.lvProfile
        if (!p.known) {
            missing += "0xD1AC 档位域回读（需 AP 通道 + 该机型支持此属性）"
            appendLine("**未采集**：没有回读到取值域（属性不存在、只读、或本次不是 AP 通道）。")
            appendLine()
            appendLine("采集方法：AP 连机 → 进监看 → 导出日志，看 `lv_profile` 行的 `cur/values/min/max/step`。")
        } else {
            appendLine("| 项 | 值 |")
            appendLine("|---|---|")
            appendLine("| 当前档 | ${p.current ?: "未读到"} |")
            appendLine("| 可写 | ${if (p.writable) "是" else "否"} |")
            appendLine("| 取值域 | ${p.values.joinToString(", ")} |")
            appendLine("| 有更小档 | ${if (p.hasSmaller) "是" else "否"} |")
            appendLine()
            appendLine("**能证明**：这台机上 `0xD1AC` 接受哪些值、当前在哪一档、能不能往下调。")
            appendLine("**不能证明**：档位数值与「分辨率高低」的对应方向。`LvProfileTier.ORDER` 假设"
                + "「数值越大分辨率越高」，若本机实测相反，必须改 `ORDER` 而不是改判定逻辑。")
        }
        appendLine()

        // ─── 段 4：操作码探测（FR-75） ───
        appendLine("## 4. 新操作码宣告情况（FR-75，只读）")
        appendLine()
        if (input.advertisedOpcodes == null) {
            missing += "新操作码宣告清单（需 GetDeviceInfo 的 SupportedOperations）"
            appendLine("**未采集**：没有拿到 `SupportedOperations`。")
        } else {
            appendLine(OpcodeProbe.report(input.advertisedOpcodes).trim())
            appendLine()
            appendLine("**能证明**：这六条码是否出现在机身的 SupportedOperations 里。")
            appendLine("**不能证明**：宣告了不等于能用（参数/时序可能不同）；未宣告则一定不该发。"
                + "本版只出清单，不发命令。")
        }
        appendLine()

        // ─── 段 5：AP 监看分诊 + 图传（FR-69/70/72/81~86） ───
        appendLine("## 5. AP 监看与图传观测（FR-69/70/72/81~86）")
        appendLine()
        val ap = input.apVerdict
        if (ap == null && input.transferNotes.isEmpty() && input.linkNotes.isEmpty()) {
            missing += "AP 监看与图传观测（需 AP 通道跑一次监看 + 传一个大文件）"
            appendLine("**未采集**：本次没有 AP 监看或图传数据。")
        }
        if (ap != null) {
            appendLine("### 5.1 AP 监看分诊")
            appendLine()
            appendLine("- 结论：`${ap.cause}`")
            appendLine("- 依据：${ap.hint}")
            appendLine("- 建议：${ap.action}")
            if (!input.decodeMs.isNaN()) {
                appendLine("- 单帧解码：${fmt(input.decodeMs)}ms（≥${ApLvDiag.DECODE_SLOW_MS}ms 判解码慢）")
            }
            appendLine()
            appendLine("**能证明**：按现有阈值，这次卡顿最像哪一类（带宽/省电/命令排队/解码/相机侧）。")
            appendLine("**不能证明**：阈值本身对不对。阈值集中写在 `ApLvDiag` 里，真机数据够了应当回头校。")
            appendLine()
        }
        if (input.transferNotes.isNotEmpty()) {
            appendLine("### 5.2 图传（FR-81~84）")
            appendLine()
            input.transferNotes.forEach { appendLine("- $it") }
            appendLine()
        }
        if (input.linkNotes.isNotEmpty()) {
            appendLine("### 5.3 链路与让路（FR-85/86）")
            appendLine()
            input.linkNotes.forEach { appendLine("- $it") }
            appendLine()
        }
        appendLine()

        // ─── 待补清单 ───
        appendLine("## 待补清单")
        appendLine()
        if (missing.isEmpty()) {
            appendLine("本次窗口五段全部采到。")
        } else {
            appendLine("以下 ${missing.size} 项本次**未采集**（不是「通过」，是「没有」）：")
            appendLine()
            missing.forEach { appendLine("- [ ] $it") }
        }
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.1f", v)
}
