package com.nikonlink.app.shared.metrics

/**
 * PRD v4.0 BK-26：把导出日志压成一段可读结论（参考实现有同类的「本地规则日志分析」）。
 *
 * 三条硬约束：
 * 1. **纯函数、无 Android 依赖、不联网**：输入导出文本，输出结论；可在 JVM 单测里逐条验。
 * 2. **只回显结构化字段**（阶段名、原因码、通道名、数值），不回显 `detail` / SSID / IP /
 *    文件名 / 序列号。原始行可能含这些，摘要一律不引用原文。
 * 3. 命中不了就明说「未命中已知失败模式」，不编原因、不猜机型。
 *
 * 为什么放在指标模块而不是连接层：它只读文本，不碰任何 socket / 状态机；
 * 以后规则要加，也只改这一个文件。
 */
object DiagnosticSummary {

    /** 导出文本 = 「时间 phase k=v ...」；只认这个形状，其余行跳过。 */
    private val LINE = Regex("""^\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} (\S+)(.*)$""")

    /**
     * 只抓需要的键。`\b` 在 `_` 前不算边界，所以 `fail_reason=` 不会被误当成 `reason=`。
     * 值不含空格：本文件的规则只依赖短字段，长文本（detail）不解析。
     */
    private val KV = Regex(
        """\b(reason|stage|channel|ms|probes|revisits|outcome|overrun|kb_frame|ms_frame|code|op|phase|caps|registered|lock_session|lock_stream|freq|mbps|written|delivered|submitted|kind|ex)="?([^\s"]*)"""
    )

    /** 单次导出的解析上限：3×512KB 环最多几万行，够用且防止异常输入拖死。 */
    private const val MAX_LINES = 60_000

    /** 只要命中其中之一，就不能说「没找到事件」——纯 ptp_tx / metric_lv 的日志也是有效现场。 */
    private val KNOWN_PHASES = setOf(
        "conn_result", "hostreg", "net_req", "wlan_drop",
        "metric_transfer", "metric_lv", "ptp_tx", "data_fail",
        "lv_ap_rate", "ap_wifi", "lv_profile_write", "ap_lv_diag", "lv_decode_pressure",
        "xfer_capability", "xfer_64bit", "xfer_transient_disconnect", "channel_fallback"
    )

    /**
     * FR-79：可读报告（在 [summarize] 的基础上追加可选的额外段落）。
     * 目前支持「AF 标定」段（由监看页提供）；为 null 时不输出该段。
     */
    fun summarize(logText: String, afCalibration: String? = null): String {
        val base = summarizeLog(logText)
        if (afCalibration.isNullOrBlank()) return base
        return buildString {
            append(base)
            appendLine()
            appendLine("===== AF 属性标定（本地计算，仅诊断）=====")
            appendLine(afCalibration.trim())
        }
    }

    private fun summarizeLog(logText: String): String {
        var connTotal = 0
        var connOk = 0
        var connFail = 0
        var maxProbes = 0
        val byChannel = LinkedHashMap<String, Int>()
        val failReasons = LinkedHashMap<String, Int>()
        val hostRegFail = LinkedHashMap<String, Int>()
        val netCaps = LinkedHashMap<String, Int>()
        var netUnregistered = 0
        var wlanDrop = 0
        var transferTotal = 0
        var transferFail = 0
        var transferIncomplete = 0
        var lastOverrun = Double.NaN
        var lastKbFrame = Double.NaN
        var apMsFrame = Double.NaN
        var apKbFrame = Double.NaN
        var apOverrun = Double.NaN
        var apLockSession: Boolean? = null
        var apLockStream: Boolean? = null
        var apFreq = 0
        var apMbps = 0
        var apProfileWritten: Boolean? = null
        var apDecodeRatio = Double.NaN
        var apDecodeMs = Double.NaN
        var decodeDegradeEvents = 0
        var decodeRecoverEvents = 0
        var xUnsupportedPartial = 0
        var xBeyond32 = 0
        var xTransient = 0
        var xFallback = 0
        val ptpNonOk = LinkedHashMap<String, Int>()

        var foundAny = false
        var scanned = 0
        for (line in logText.lineSequence()) {
            if (scanned++ >= MAX_LINES) break
            val m = LINE.find(line) ?: continue
            val phase = m.groupValues[1]
            if (phase in KNOWN_PHASES) foundAny = true
            val kv = KV.findAll(m.groupValues[2]).associate { it.groupValues[1] to it.groupValues[2] }
            when (phase) {
                "conn_result" -> {
                    connTotal++
                    val channel = kv["channel"]?.take(16) ?: "?"
                    byChannel[channel] = (byChannel[channel] ?: 0) + 1
                    val stage = kv["stage"] ?: "?"
                    if (stage == "READY") {
                        connOk++
                    } else {
                        connFail++
                        val reason = (kv["reason"] ?: "UNKNOWN").take(24)
                        val key = "$reason@$stage"
                        failReasons[key] = (failReasons[key] ?: 0) + 1
                    }
                    kv["probes"]?.toIntOrNull()?.let { if (it > maxProbes) maxProbes = it }
                }
                "hostreg" -> {
                    val p = kv["phase"] ?: ""
                    if (p.endsWith("_fail")) hostRegFail[p] = (hostRegFail[p] ?: 0) + 1
                }
                "net_req" -> {
                    val caps = kv["caps"] ?: "?"
                    netCaps[caps] = (netCaps[caps] ?: 0) + 1
                    if (kv["registered"] == "false") netUnregistered++
                }
                "wlan_drop" -> wlanDrop++
                "metric_transfer" -> {
                    transferTotal++
                    when (val o = kv["outcome"]) {
                        "ok" -> Unit
                        "incomplete" -> { transferFail++; transferIncomplete++ }
                        else -> if (o != null) transferFail++
                    }
                }
                "metric_lv" -> {
                    kv["overrun"]?.toDoubleOrNull()?.let { lastOverrun = it }
                    kv["kb_frame"]?.toDoubleOrNull()?.let { lastKbFrame = it }
                }
                "lv_ap_rate" -> {
                    kv["ms_frame"]?.toDoubleOrNull()?.let { apMsFrame = it }
                    kv["kb_frame"]?.toDoubleOrNull()?.let { apKbFrame = it }
                }
                "ap_wifi" -> {
                    kv["lock_session"]?.let { apLockSession = it == "true" }
                    kv["lock_stream"]?.let { apLockStream = it == "true" }
                    kv["freq"]?.toIntOrNull()?.let { apFreq = it }
                    kv["mbps"]?.toIntOrNull()?.let { apMbps = it }
                }
                "lv_profile_write" -> {
                    kv["written"]?.let { apProfileWritten = it == "true" }
                }
                // FR-72 补齐：解码压力段（只在翻转时写，一条一条看）
                "lv_decode_pressure" -> {
                    if (apDecodeRatio.isNaN()) kv["ratio"]?.toDoubleOrNull()?.let { apDecodeRatio = it }
                    if (apDecodeMs.isNaN()) kv["avg_ms"]?.toDoubleOrNull()?.let { apDecodeMs = it }
                    when (kv["degraded"]) {
                        "true" -> decodeDegradeEvents++
                        "false" -> decodeRecoverEvents++
                    }
                }
                "xfer_capability" -> {
                    if (kv["kind"] == "unsupported_partial") xUnsupportedPartial++
                }
                "xfer_64bit" -> {
                    if (kv["ex"] == "false") xBeyond32++
                }
                "xfer_transient_disconnect" -> xTransient++
                "channel_fallback" -> xFallback++
                "ptp_tx", "data_fail" -> {
                    val code = kv["code"] ?: continue
                    if (code != "0x2001") ptpNonOk[code] = (ptpNonOk[code] ?: 0) + 1
                }
            }
        }

        return buildString {
            appendLine("===== 诊断摘要（本地规则，不上传）=====")
            if (!foundAny) {
                appendLine("未在导出文本里找到连接/传输事件。请确认导出的是本应用的日志，且本次运行确实连过相机。")
                return@buildString
            }
            appendLine("连接：$connTotal 次尝试，成功 $connOk，失败 $connFail" +
                if (connTotal > 0) "，成功率 ${pct(connOk, connTotal)}" else "")
            if (byChannel.isNotEmpty()) {
                appendLine("  通道分布：" + byChannel.entries.joinToString("  ") { "${it.key}×${it.value}" })
            }
            if (failReasons.isNotEmpty()) {
                appendLine("  主要失败：" + top(failReasons, 3).joinToString("；") { "${it.first}(${it.second})" })
            }
            if (maxProbes > 0) {
                appendLine("  探测：单次尝试最多 $maxProbes 次" +
                    if (maxProbes > 2) "（>2 会反复占用机身唯一 PTP/IP 客户端槽，建议降低重试密度）" else "")
            }
            if (hostRegFail.isNotEmpty()) {
                appendLine("  主机注册：" + hostRegFail.entries.joinToString("  ") { "${it.key}×${it.value}" } +
                    "（prepare 失败多为相机不在主机配置向导；confirm 失败多为等待不足）")
            }
            if (netCaps.isNotEmpty() || netUnregistered > 0 || wlanDrop > 0) {
                appendLine("  网络：" +
                    (if (netCaps.isEmpty()) "" else netCaps.entries.joinToString("  ") { "${it.key}×${it.value}" }) +
                    (if (netUnregistered > 0) "；未注册×$netUnregistered" else "") +
                    (if (wlanDrop > 0) "；WiFi 掉线×$wlanDrop" else ""))
            }
            if (transferTotal > 0) {
                appendLine("  传输：$transferTotal 个对象，失败 $transferFail" +
                    (if (transferIncomplete > 0) "（其中字节未凑齐 $transferIncomplete，占 ${pct(transferIncomplete, transferTotal)}）" else "") )
            }
            if (!lastOverrun.isNaN()) {
                appendLine("  监看：超轮率 ${fmt(lastOverrun)}%" +
                    (if (!lastKbFrame.isNaN()) "，平均帧长 ${fmt(lastKbFrame)}KB" else "") +
                    lvHint(lastOverrun, lastKbFrame))
            }
            // FR-69：AP 监看分诊（有 AP 数据才输出，避免 STA/USB 用户看到无意义段落）
            val apKnown = !apMsFrame.isNaN() || apLockSession != null || apProfileWritten != null
            if (apKnown) {
                val verdict = ApLvDiag.diagnose(
                    ApLvDiag.Sample(
                        msFrame = apMsFrame,
                        kbFrame = apKbFrame,
                        overrunPct = if (apOverrun.isNaN()) lastOverrun else apOverrun,
                        lockSession = apLockSession,
                        lockStream = apLockStream,
                        freqMhz = apFreq,
                        linkMbps = apMbps,
                        profileWritten = apProfileWritten,
                        decodeDeliveredRatio = apDecodeRatio,
                        decodeMs = apDecodeMs
                    )
                )
                appendLine("  AP 监看分诊：${verdict.text}")
                // FR-72 补齐：解码压力单独一行。上屏率低有两个完全相反的原因，
                // 这一行给出的是"解码器自己花了多少时间"，是两者唯一的分界线。
                if (!apDecodeMs.isNaN() || decodeDegradeEvents + decodeRecoverEvents > 0) {
                    appendLine("  解码段：单帧解码 ${fmtMs(apDecodeMs)}" +
                        (if (apDecodeRatio.isNaN()) "" else "，上屏率 ${fmtPct(apDecodeRatio)}") +
                        (if (decodeDegradeEvents > 0) "，降精度×$decodeDegradeEvents" else "") +
                        (if (decodeRecoverEvents > 0) "，恢复×$decodeRecoverEvents" else "") +
                        "（降精度只改清晰度上限，不动链路）")
                }
            }
            // FR-86：图传分诊（有任一事件才输出）
            val xferKnown = xUnsupportedPartial + xBeyond32 + xTransient + xFallback + transferIncomplete > 0
            if (xferKnown) {
                val v = com.nikonlink.app.camera.gallery.XferDiag.diagnose(
                    com.nikonlink.app.camera.gallery.XferDiag.Sample(
                        unsupportedPartial = xUnsupportedPartial,
                        beyond32Bit = xBeyond32,
                        transientDisconnect = xTransient,
                        channelFallback = xFallback,
                        incomplete = transferIncomplete,
                        total = transferTotal
                    )
                )
                appendLine("  图传分诊：${v.text}")
            }
            if (ptpNonOk.isNotEmpty()) {
                appendLine("  PTP 非 OK 响应：" + top(ptpNonOk, 3).joinToString("  ") { "${it.first}×${it.second}" } +
                    "（0x2019=相机忙，0x201f=事务被取消，0x2009=句柄无效）")
            }
            appendLine("  结论：" + conclusion(connFail, hostRegFail.isNotEmpty(), maxProbes, transferIncomplete, lastOverrun))
        }
    }

    private fun conclusion(
        connFail: Int,
        hostRegFailed: Boolean,
        maxProbes: Int,
        incomplete: Int,
        overrun: Double
    ): String = when {
        hostRegFailed -> "先按提示完成主机注册（相机须停在「WiFi 连接（STA mode）」或「连接至 PC」向导等待画面），再重连。"
        connFail > 0 && maxProbes > 2 -> "连接失败伴随探测过密：先降低重试/探测密度，避免反复占用机身唯一客户端槽。"
        connFail > 0 -> "按上面的失败阶段与原因码定位；同一原因连续出现时，先冷却约 35 秒再试，不要快重放。"
        incomplete > 0 -> "传输有字节未凑齐：优先检查链路稳定性与大文件续传范围，不要只重试。"
        !overrun.isNaN() && overrun > 30 -> "连接正常但监看超轮率偏高：结合帧长判断是带宽还是往返问题。"
        else -> "未命中已知失败模式。请附相机型号、手机型号与复现步骤。"
    }

    private fun lvHint(overrun: Double, kbFrame: Double): String = when {
        overrun <= 30 -> ""
        kbFrame.isNaN() -> "（超轮率偏高，缺帧长数据，无法区分带宽/往返）"
        kbFrame >= 60 -> " → 倾向带宽瓶颈（考虑降低监看尺寸）"
        else -> " → 倾向往返/省电瓶颈（帧不大但每轮超时）"
    }

    private fun top(map: Map<String, Int>, n: Int): List<Pair<String, Int>> =
        map.entries.sortedByDescending { it.value }.take(n).map { it.key to it.value }

    private fun pct(part: Int, total: Int): String =
        if (total <= 0) "—" else String.format(java.util.Locale.US, "%.1f%%", part * 100.0 / total)

    private fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.1f", v)

    /** FR-72 补齐：解码耗时带单位；未知时明说，不显示 0。 */
    private fun fmtMs(v: Double): String = if (v.isNaN()) "未知" else "${fmt(v)}ms"

    private fun fmtPct(v: Double): String =
        if (v.isNaN()) "未知" else "${(v * 100).toInt()}%"
}
