package com.nikonlink.app.shared.metrics

/**
 * PRD v4.0 BK-05 / 指标口径 v2.6 §7：连接域事件的进程内旁路。
 *
 * 这 5 类事件产生在连接层（A 层禁区 / 冻结文件）里，按项目红线不能为了统计去改产生处。
 * 因此从「日志写入」这一侧旁路收一份，指标层只读：
 * - 未安装 sink 时，开销只有一次 Set 查询；
 * - 不增加一次磁盘写、不改任何连接行为、不影响日志环的滚动与去重。
 *
 * 与 [BaselineMetrics] 的关系是单向的：日志 → Tap → 指标。指标自己再写 `metric_event`
 * 时不会回流（`metric_event` 不在关注集合内），不存在递归。
 */
object ConnEventTap {

    /** 指标层接收端；只允许一个（与 BaselineMetrics 单例对应）。 */
    interface Sink {
        fun onConnEvent(kind: String, detail: Map<String, String>)
    }

    /** 关注的 5 类事件（BK-05）。其余事件连 Map 都不构造。 */
    private val WATCHED = setOf("net_req", "sta_ifaces", "wlan_drop", "link_state", "ptp_tx")

    @Volatile
    private var sink: Sink? = null

    fun install(next: Sink?) {
        sink = next
    }

    fun isWatched(kind: String): Boolean = kind in WATCHED

    /**
     * 由 `AppEventLogger.event()` 在写盘同一条路径调用。
     * 命名用 publish 而不是 record：它只转发，不落任何存储。
     */
    fun publish(kind: String, pairs: Array<out Pair<String, Any?>>) {
        if (kind !in WATCHED) return
        val target = sink ?: return
        val detail = LinkedHashMap<String, String>(pairs.size)
        pairs.forEach { (k, v) -> detail[k] = v?.toString() ?: "null" }
        target.onConnEvent(kind, detail)
    }
}
