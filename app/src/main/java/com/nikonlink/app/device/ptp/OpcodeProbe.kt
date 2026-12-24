package com.nikonlink.app.device.ptp

/**
 * 新操作码探测清单（PRD v4.1 FR-75）。
 *
 * 这些码（`0x941C` / `0x9428` / `0x9424` / `0x9425` / `0x941E` / `0x9439`）
 * 来自对照实现的**静态常量表**，本仓库从未真机验证。本类只做两件事：
 *
 * 1. 记录清单与用途（供探测日志/报告统一口径）；
 * 2. 判定「`GetDeviceInfo` 是否宣告了它」——**宣告 ≠ 可用**，只作为是否值得发一次的判据。
 *
 * 不做任何发送：真正的探测分支必须由调用方在**独立闸门 + 默认关**下发起，
 * 且失败静默降级（见 PRD §一 1.2「允许列」）。纯 JVM，可单测。
 */
object OpcodeProbe {

    enum class Status {
        /** GetDeviceInfo 未宣告，不建议发 */
        NOT_ADVERTISED,
        /** 已宣告，可发一次只读探测 */
        ADVERTISED,
        /** 能力表拿不到（null），按旧行为盲发一次也不拦 */
        UNKNOWN
    }

    data class Entry(val code: Int, val name: String, val purpose: String)

    val ENTRIES: List<Entry> = listOf(
        Entry(0x941C, "GetEventEx", "带事务号取事件体（AF/状态变化）"),
        Entry(0x9428, "GetLiveViewImgEx", "新监看图获取"),
        Entry(0x9424, "StartTracking", "开始对焦跟踪"),
        Entry(0x9425, "EndTracking", "结束对焦跟踪"),
        Entry(0x941E, "PowerZoomByFocalLength", "电动变焦"),
        Entry(0x9439, "GetVendorCodes(Z8/Z9)", "Z8/Z9 厂商码")
    )

    fun status(code: Int, advertised: Set<Int>?): Status = when {
        advertised == null -> Status.UNKNOWN
        advertised.contains(code) -> Status.ADVERTISED
        else -> Status.NOT_ADVERTISED
    }

    /** 本次是否值得发一次探测：已宣告或能力表未知（后者与既有「不知道就不拦」一致）。 */
    fun shouldProbe(code: Int, advertised: Set<Int>?): Boolean =
        status(code, advertised) != Status.NOT_ADVERTISED

    /** 报告（贴进 evidence/opcode_probe.md）。 */
    fun report(advertised: Set<Int>?): String = buildString {
        appendLine("新操作码探测清单（声明与否以 GetDeviceInfo 为准；宣告 ≠ 可用）")
        appendLine("| 操作码 | 名称 | 用途 | GetDeviceInfo | 是否探测 |")
        appendLine("|---|---|---|---|---|")
        for (e in ENTRIES) {
            val st = status(e.code, advertised)
            appendLine(
                "| 0x%04X | %s | %s | %s | %s |".format(
                    e.code, e.name, e.purpose,
                    when (st) {
                        Status.ADVERTISED -> "已宣告"
                        Status.NOT_ADVERTISED -> "未宣告"
                        Status.UNKNOWN -> "未知"
                    },
                    if (shouldProbe(e.code, advertised)) "是" else "否"
                )
            )
        }
    }
}
