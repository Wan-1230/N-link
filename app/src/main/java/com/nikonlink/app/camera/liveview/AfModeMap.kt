package com.nikonlink.app.camera.liveview

/**
 * AF 模式语义映射（PRD v4.1 FR-67）。
 *
 * 相机在两个地方给出「对焦区域模式」：
 * - 设备属性 `0x500A FocusMode`（遥控面板的"对焦模式"选项）；
 * - 监看帧头 `afMode`（byte 43，决定 AF 记录的分类：单点/主体/跟踪）。
 *
 * 两者**不是同一个枚举**，旧的实现把它们混用。本类把「帧头 afMode」翻成
 * 「能不能点选、点选后画什么框」，并列出各模式对应的多点数量上限 ——
 * 全部为**显示语义**，不参与协议判定（不改任何操作码）。
 *
 * 纯 JVM，可单测。
 */
object AfModeMap {

    /** 帧头 afMode（byte 43）→ 语义。 */
    enum class FrameMode(val raw: Int, val label: String, val tappable: Boolean, val multiArea: Boolean) {
        /** 0 = 常规 AF（单点/动态区）：可点，单框为主 */
        NORMAL(0, "单点 / 动态区", tappable = true, multiArea = false),

        /** 1 = 主体检测（人/动物）：可点，但框由相机决定 */
        SUBJECT(1, "主体检测（人/动物）", tappable = false, multiArea = true),

        /** 2 = 自动区域 / 3D 跟踪：可点启动跟踪 */
        AUTO_TRACK(2, "自动区域 / 跟踪", tappable = true, multiArea = true),

        /** 其它（脏数据/新固件）：保守处理，允许点但只画点击位置 */
        UNKNOWN(-1, "未知模式", tappable = true, multiArea = false);

        companion object {
            fun of(raw: Int): FrameMode = entries.firstOrNull { it.raw == raw } ?: UNKNOWN
        }
    }

    /**
     * 帧头模式 → 可点性。**注意**：UNKNOWN 一律允许点（宁可按旧行为，也不能把
     * 本来能用的机型挡在门外），与「属性码不知道就不拦」同一原则。
     */
    fun frameMode(afMode: Int): FrameMode = FrameMode.of(afMode)

    fun isTappable(afMode: Int): Boolean = frameMode(afMode).tappable

    fun label(afMode: Int): String = frameMode(afMode).label

    /**
     * 常见对焦模式名（属性 `0x500A` 的语义参考）。
     *
     * 这些名字**只用于 UI 显示**，与具体属性值绑定仍以真机回读为准；
     * 没有回读到名字时调用方显示 `--`，不猜。
     */
    val FOCUS_MODE_NAMES: List<String> = listOf(
        "AF-S 单次伺服", "AF-C 连续伺服", "AF-F 全时伺服", "MF 手动",
        "AF-A 自动", "AF-S 单点", "AF-C 动态区 9 点", "AF-C 动态区 21 点",
        "AF-C 动态区 25 点", "AF-C 动态区 51 点", "AF-C 动态区 72 点",
        "AF-C 动态区 153 点", "自动区域 AF", "自动区域 AF（人物）",
        "自动区域 AF（动物）", "3D 跟踪", "群组区域 AF", "精细点 AF", "宽区域 AF（L）",
        "宽区域 AF（M）", "宽区域 AF（S）"
    )

    /**
     * AF 模式 × 帧尺寸 的框位置一致性自检（FR-67 的验收口径）。
     * 返回误差（归一化，0..1）；> [TOLERANCE] 即视为不对应。
     */
    const val TOLERANCE = 0.02f

    fun withinTolerance(expected: Float, actual: Float): Boolean =
        kotlin.math.abs(expected - actual) <= TOLERANCE + 1e-6f
}
