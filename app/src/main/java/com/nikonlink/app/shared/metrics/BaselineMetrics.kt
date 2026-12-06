package com.nikonlink.app.shared.metrics

import com.nikonlink.app.shared.common.AppEventLogger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * PRD v2.5 FR-01：连接耗时 / 传输速率 / 监看掉帧三项基线的进程内聚合。
 *
 * 口径的唯一真源是 `docs/指标口径-v2.5.md`，本文件里的常量与之一一对应；
 * 纯采集、不改变任何行为、不上传（原始记录同时以 `metric_*` 行写入既有日志环）。
 */
@Singleton
class BaselineMetrics @Inject constructor(
    private val eventLogger: AppEventLogger
) : ConnEventTap.Sink {

    init {
        // BK-05：接住日志侧的 5 类连接事件。单例构造一次，之后只读转发、不落盘。
        ConnEventTap.install(this)
    }

    companion object {
        /** 百分位的样本上限：超出即丢弃最旧，保证内存与导出文本都有界。 */
        const val CONN_LIMIT = 200
        const val TRANSFER_LIMIT = 500

        /** BK-05：连接域事件窗口。与连接样本同量级，避免导出文本过长。 */
        const val CONN_EVENT_LIMIT = 200

        /** 监看取帧的目标间隔：`LiveViewManager` 的帧间隔直接引用本常量，二者不会漂移。口径见文档 §3。 */
        const val LV_TARGET_INTERVAL_MS = 66L

        private const val MB = 1024.0 * 1024.0

        // BK-05 脱敏白名单：导出文本里只可能出现这些键
        private val NET_REQ_KEYS = setOf("caps", "registered", "timeout", "hold", "reuse")
        private val LINK_STATE_KEYS = setOf("reason", "ev_silence_ms", "cmd_idle_ms", "missed", "bulk")
        private val PTP_TX_KEYS = setOf("op", "code")
    }

    data class ConnSample(
        val channel: String,
        val outcome: String,
        val totalMs: Long,
        val stageMs: Map<String, Long>,
        /** FR-18h：本轮对机身 15740 发起的 TCP 探测次数。 */
        val probes: Int = 0,
        /** FR-18g：> 0 说明这条样本跨了多个连接循环，分阶段耗时不可信，只有总耗时可信。 */
        val revisits: Int = 0,
        /** FR-18f：`机型/ROM 家族`，让报障日志能按设备归因。 */
        val device: String = "unknown"
    )

    data class TransferSample(
        val channel: String,
        val bytes: Long,
        val elapsedMs: Long,
        val outcome: String
    )

    /**
     * BK-05：连接域事件样本。只存**脱敏后**的字段（见 [sanitize]），
     * 原样字段（网卡地址、SSID/BSSID）不进入内存，也不会进导出文本。
     */
    data class ConnEventSample(
        val kind: String,
        val detail: Map<String, String>,
        val atMs: Long
    )

    private val connSamples = ArrayDeque<ConnSample>()
    private val transferSamples = ArrayDeque<TransferSample>()
    private val connEvents = ArrayDeque<ConnEventSample>()

    // 监看计数只在取帧协程里自增，但导出在主线程读 —— 给可见性而不是给原子性
    @Volatile private var lvRounds = 0L
    @Volatile private var lvLateRounds = 0L
    @Volatile private var lvFrames = 0L
    @Volatile private var lvFailures = 0L

    /** 已交付帧的总字节数（口径见 [lvFrameBytes]）。 */
    @Volatile private var lvBytes = 0L

    @Volatile
    private var lvStartedAtMs = 0L

    fun recordConn(sample: ConnSample) {
        synchronized(connSamples) {
            connSamples.addLast(sample)
            while (connSamples.size > CONN_LIMIT) connSamples.removeFirst()
        }
        eventLogger.event(
            "metric_conn",
            "channel" to sample.channel,
            "outcome" to sample.outcome,
            "total" to sample.totalMs,
            "stages" to sample.stageMs.entries.joinToString(",") { "${it.key}=${it.value}" },
            "probes" to sample.probes,
            "revisits" to sample.revisits
        )
    }

    fun recordTransfer(sample: TransferSample) {
        synchronized(transferSamples) {
            transferSamples.addLast(sample)
            while (transferSamples.size > TRANSFER_LIMIT) transferSamples.removeFirst()
        }
        eventLogger.event(
            "metric_transfer",
            "channel" to sample.channel,
            "bytes" to sample.bytes,
            "ms" to sample.elapsedMs,
            "mbps" to mbps(sample),
            "outcome" to sample.outcome
        )
    }

    /**
     * BK-05：连接域事件入口。由 [ConnEventTap] 从日志写入侧转发，不主动采集。
     *
     * 只保留白名单字段：`sta_ifaces` 的网卡地址只折算成条数；`wlan_drop` 的 fields
     * 已是「键名 + 长度/数值」的脱敏串。原始字段在这一层就被丢弃，导出文本无从泄露。
     */
    override fun onConnEvent(kind: String, detail: Map<String, String>) {
        // 双保险：Tap 已过滤一次，这里再拦一次，防止有人直接调 onConnEvent 塞进无关事件
        if (!ConnEventTap.isWatched(kind)) return
        val safe = sanitize(kind, detail)
        synchronized(connEvents) {
            connEvents.addLast(ConnEventSample(kind, safe, System.currentTimeMillis()))
            while (connEvents.size > CONN_EVENT_LIMIT) connEvents.removeFirst()
        }
        eventLogger.event(
            "metric_event",
            "kind" to kind,
            "detail" to safe.entries.joinToString(",") { "${it.key}=${it.value}" }
        )
    }

    fun lvSessionStarted() {
        if (lvStartedAtMs == 0L) lvStartedAtMs = System.currentTimeMillis()
    }

    /** 一轮取帧的耗时；[late] 由调用方在间隔控制点判定（含失败轮）。 */
    fun lvRound(elapsedMs: Long) {
        lvRounds++
        if (elapsedMs >= LV_TARGET_INTERVAL_MS) lvLateRounds++
    }

    fun lvFrameDelivered() {
        lvFrames++
    }

    /**
     * 累计已交付帧的字节数（2026-10-19）。
     *
     * 与 `fps` / `超轮率` 组合起来才能定性「卡顿」是哪一类：
     * - 帧很大 + 超轮率高 = 带宽不够（要降监看尺寸）；
     * - 帧不大 + 超轮率仍高 = 往返/省电问题（改链路参数）。
     * 没有这个数，AP 与 STA 的卡顿差异只能靠猜。
     */
    fun lvFrameBytes(bytes: Int) {
        if (bytes > 0) lvBytes += bytes
    }

    fun lvFrameFailed() {
        lvFailures++
    }

    fun lvSessionEnded() {
        val started = lvStartedAtMs
        if (started <= 0L) return
        lvStartedAtMs = 0L
        val durationMs = System.currentTimeMillis() - started
        eventLogger.event(
            "metric_lv",
            "rounds" to lvRounds,
            "late" to lvLateRounds,
            "frames" to lvFrames,
            "failed" to lvFailures,
            "ms" to durationMs,
            "fps" to fmt(if (durationMs > 0) lvFrames * 1000.0 / durationMs else 0.0),
            "overrun" to fmt(lvDropRate()),
            // 平均帧长（KB）：帧大+超轮高=带宽瓶颈；帧小+超轮高=往返/省电瓶颈
            "kb_frame" to fmt(if (lvFrames > 0) lvBytes.toDouble() / lvFrames / 1024.0 else 0.0)
        )
        lvRounds = 0
        lvLateRounds = 0
        lvFrames = 0
        lvFailures = 0
        lvBytes = 0
    }

    /** 超轮率 = 取帧耗时 ≥ 目标间隔的轮次 / 总轮次（口径见文档 §3）。 */
    fun lvDropRate(): Double = if (lvRounds > 0) lvLateRounds * 100.0 / lvRounds else 0.0

    fun render(): String = buildString {
        appendLine("===== 指标基线（v2.5 FR-01）=====")
        appendLine("导出时刻：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        appendLine("窗口：本次启动以来；连接≤$CONN_LIMIT 条、传输≤$TRANSFER_LIMIT 条，重启后百分比重置。")
        appendLine("口径：docs/指标口径-v2.5.md（p50/p95 = 最近秩法，非插值；v2.6 修订见该文件 §6）")
        // 字段范围只有一处真源：文件开头的「导出内容声明」（FR-08d）。这里再写一遍，
        // 两处迟早会对不上。
        appendLine("字段范围：见本文件开头的「导出内容声明」")
        appendLine()
        appendConnSection()
        appendLine()
        appendTransferSection()
        appendLine()
        appendLvSection()
        appendLine()
        appendConnEventSection()
    }

    private fun StringBuilder.appendConnSection() {
        val samples = synchronized(connSamples) { connSamples.toList() }
        appendLine("【连接】样本 n=${samples.size}")
        if (samples.isEmpty()) {
            appendLine("  无样本")
            return
        }
        samples.groupBy { it.channel }.forEach { (channel, list) ->
            val total = list.map { it.totalMs }
            appendLine("  $channel：总耗时 p50=${ms(total, 0.50)}ms p95=${ms(total, 0.95)}ms（n=${list.size}）")
            // FR-18g：分阶段耗时只在**阶段序列线性**的样本上算。
            // 一条 attempt 里某个被测量阶段出现两次，说明它横跨了多个连接循环，
            // 相邻阶段差值就不再是该阶段的耗时（真机日志里 `TCP p95=178927ms`
            // 而同一次尝试的真实建链只有 576ms，就是这么污染的）。
            // 以前的做法是把污染数字直接印出来，读的人无从判断 —— 现在改成
            // 干净样本出数、脏样本单独报数，两个都不藏。
            val clean = list.filter { it.revisits == 0 }
            val stages = clean.flatMap { it.stageMs.keys }.distinct()
            for (stage in stages) {
                val values = clean.mapNotNull { it.stageMs[stage] }
                if (values.isNotEmpty()) {
                    appendLine("    - $stage p50=${ms(values, 0.50)}ms p95=${ms(values, 0.95)}ms（n=${values.size}）")
                }
            }
            if (clean.size < list.size) {
                appendLine(
                    "    ⚠ 另有 ${list.size - clean.size} 条样本的阶段被重访（一轮里跑了多个连接循环），" +
                        "已从上面的分阶段统计中剔除，只计入总耗时"
                )
            }
        }
        val probes = samples.map { it.probes.toLong() }
        appendLine(
            "  每次尝试对机身端口的 TCP 探测次数 p50=${ms(probes, 0.50)} " +
                "p95=${ms(probes, 0.95)}（机身只有一个 PTP/IP 客户端槽，探测一次占一次）"
        )
        // FR-18f：机型归因。此前 3 份用户报障日志一份都判断不出是什么手机。
        appendLine(
            "  设备分布：" + samples.groupingBy { it.device }.eachCount()
                .entries.sortedByDescending { it.value }
                .joinToString("  ") { "${it.key}×${it.value}" }
        )
        appendLine("  结果分布：${distribution(samples.map { it.outcome }, samples.size)}")
    }

    private fun StringBuilder.appendTransferSection() {
        val samples = synchronized(transferSamples) { transferSamples.toList() }
        appendLine("【传输】样本 n=${samples.size}（按单对象计）")
        if (samples.isEmpty()) {
            appendLine("  无样本")
            return
        }
        samples.groupBy { it.channel }.forEach { (channel, list) ->
            val ok = list.filter { it.outcome == "ok" }
            if (ok.isNotEmpty()) {
                val speeds = ok.map { mbps(it) }
                appendLine(
                    "  $channel：MB/s p50=${fmt(percentileD(speeds, 0.50))} p95=${fmt(percentileD(speeds, 0.95))}（n=${ok.size}）" +
                        "，平均单对象 ${fmt(ok.map { it.bytes }.average() / MB)}MB"
                )
            } else {
                appendLine("  $channel：无成功样本（n=${list.size}）")
            }
        }
        appendLine("  结果分布：${distribution(samples.map { it.outcome }, samples.size)}")
    }

    private fun StringBuilder.appendLvSection() {
        appendLine("【监看】目标间隔 ${LV_TARGET_INTERVAL_MS}ms（≈${1000 / LV_TARGET_INTERVAL_MS}fps）")
        if (lvRounds == 0L) {
            appendLine("  本次启动未开启监看")
            return
        }
        appendLine("  轮次=$lvRounds 交付=$lvFrames 超轮=$lvLateRounds 失败=$lvFailures")
        // 真机上出现过 frames==rounds 而超轮 21.7% 的情况：帧一张没丢，是每一轮取帧
        // 本身就超过了 66ms。所以这里叫"超轮率"，不叫掉帧率 —— 名字骗人比数字难看更糟。
        appendLine("  超轮率=${fmt(lvDropRate())}%（该轮取帧耗时 ≥${LV_TARGET_INTERVAL_MS}ms 的比例，帧没丢也算在内）")
    }

    /**
     * BK-05：5 类连接事件的分组计数 + 每类最近一条。
     * 不打印原始网卡地址/SSID：那些字段在 [sanitize] 里已经折算或丢弃。
     */
    private fun StringBuilder.appendConnEventSection() {
        val samples = synchronized(connEvents) { connEvents.toList() }
        appendLine("【连接事件】共 n=${samples.size}（BK-05：net_req / sta_ifaces / wlan_drop / link_state / ptp_tx）")
        if (samples.isEmpty()) {
            appendLine("  无样本（未处于 STA 链路，或对应诊断闸门未开）")
            return
        }
        samples.groupBy { it.kind }.forEach { (kind, list) ->
            val detail = list.last().detail.entries.joinToString(" ") { "${it.key}=${it.value}" }
            appendLine("  $kind×${list.size}：$detail")
        }
    }

    /**
     * 脱敏白名单：导出只可能出现这些键。
     * - `sta_ifaces` 的 `ifaces` 是逗号分隔的地址串，只折算成条数；
     * - `wlan_drop` 的 fields 由 WifiDropReasonWatcher 生成，非数值串只落键名与长度；
     * - `ptp_tx` 不带 txId（纯噪音），只留 opcode 与响应码。
     */
    private fun sanitize(kind: String, detail: Map<String, String>): Map<String, String> = when (kind) {
        "net_req" -> detail.filterKeys { it in NET_REQ_KEYS }
        "sta_ifaces" -> buildMap {
            detail["gen"]?.let { put("gen", it) }
            detail["s"]?.let { put("s", it) }
            put("ifaces", detail["ifaces"]?.split(',')?.count { it.isNotBlank() }?.toString() ?: "0")
        }
        "wlan_drop" -> mapOf("fields" to (detail["fields"]?.take(120) ?: "none"))
        "link_state" -> detail.filterKeys { it in LINK_STATE_KEYS }
        "ptp_tx" -> detail.filterKeys { it in PTP_TX_KEYS }
        else -> emptyMap()
    }

    private fun distribution(labels: List<String>, total: Int): String =
        labels.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
            .joinToString("  ") { "${it.key}=${it.value}(${fmt(it.value * 100.0 / total)}%)" }

    private fun mbps(sample: TransferSample): Double =
        if (sample.elapsedMs > 0) sample.bytes / MB / (sample.elapsedMs / 1000.0) else 0.0

    /** 最近秩法：秩 = ceil(p·n)，第 1 个样本即 p50（口径见 docs/指标口径-v2.5.md §1）。 */
    private fun ms(values: List<Long>, p: Double): String =
        percentileD(values.map { it.toDouble() }, p)?.toLong()?.toString() ?: "—"

    private fun percentileD(values: List<Double>, p: Double): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val rank = Math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    private fun fmt(v: Double?): String =
        v?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
}
