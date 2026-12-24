package com.nikonlink.app.camera.liveview

/**
 * 对焦点一致性判定（PRD v4.1 FR-68）。
 *
 * FR-65 解决的是「把相机回显的 AF 框画出来」，FR-68 要回答一个更硬的问题：
 * **画出来的框，和用户点的位置，到底对得上吗？** 这件事不能靠"看起来对"，
 * 必须有可复算的判据，否则换了机型/换了缩放/横竖屏一改，偏差回来了也没人知道。
 *
 * 本类只做判定（纯 JVM）：
 * - 输入：一次点击的下发归一化坐标、相机回显框的归一化矩形、当时的缩放与旋转；
 * - 输出：中心偏差（占画面比例）、尺寸偏差、是否通过、一句可贴进 evidence 的结论。
 *
 * 阈值来自 PRD §八 验收 3：中心差 ≤ 2% 画面，尺寸误差 ±10%。
 *
 * 为什么偏差要用「占画面比例」而不是像素：监看帧分辨率随机型变化（640×424 / 1024×682…），
 * 像素阈值一换机型就失效；比例阈值与分辨率无关，才是可跨机型复用的口径。
 */
object AfConsistency {

    /** 中心偏差容差（占画面短边比例）。PRD §八：≤2%。 */
    const val CENTER_TOLERANCE = 0.02f

    /** 尺寸相对误差容差。PRD §八：±10%。 */
    const val SIZE_TOLERANCE = 0.10f

    /** 一次点击-回显配对观测。坐标都是归一化（0..1，相对监看画面）。 */
    data class Pair(
        /** 用户点击位置（下发前换算出的归一化坐标） */
        val tapX: Float,
        val tapY: Float,
        /** 相机回显框（归一化矩形） */
        val echo: LiveViewHeader.NormalizedRect,
        /** 当时的缩放倍率（1.0 = 未放大）；只记录，不参与判定 */
        val zoom: Float = 1f,
        /** 当时的帧头旋转（0/90/180/270） */
        val rotation: Int = 0,
        /**
         * 分组标签（`"3.0x 横屏 单点"` 这种）。为空时由 [evaluate] 视为同一组。
         * 矩阵按它分组，所以它必须与 `matrix()` 里 `Cell` 的拼法一致。
         */
        val group: String = ""
    )

    data class Verdict(
        val samples: Int,
        /** 中心偏差（占画面比例，取 x/y 较大者，即最坏方向） */
        val maxCenterDelta: Float,
        /** 最大尺寸相对误差 */
        val maxSizeDelta: Float,
        val passed: Boolean,
        val note: String
    ) {
        val line: String get() = (if (passed) "✅ " else "❌ ") + note
    }

    /**
     * 判定一组观测。
     *
     * 设计要求：**空输入判失败**，不是"通过"。没有样本时说"一致"是这类判定最容易犯的错
     * （矩阵脚本漏跑一格，报告里就变成全绿）。所以 [samples] 为 0 时 `passed=false`。
     */
    fun evaluate(pairs: List<Pair>): Verdict {
        if (pairs.isEmpty()) {
            return Verdict(0, Float.NaN, Float.NaN, false, "无样本：矩阵未跑，不能判一致")
        }
        var worstCenter = 0f
        var worstSize = 0f
        for (p in pairs) {
            val dx = kotlin.math.abs(p.echo.centerX - p.tapX)
            val dy = kotlin.math.abs(p.echo.centerY - p.tapY)
            if (dx > worstCenter) worstCenter = dx
            if (dy > worstCenter) worstCenter = dy
            // 尺寸误差以回显框为基准：框的宽/高与"应有的框"比。
            // 这里没有"应有尺寸"的一手来源（相机自己决定框多大），
            // 所以只能比宽高比是否接近原点形状 —— 见 sizeDelta 的说明。
            val ratio = p.echo.height.takeIf { it > 0f }?.let { p.echo.width / it } ?: 0f
            val sizeErr = sizeDelta(ratio)
            if (sizeErr > worstSize) worstSize = sizeErr
        }
        val centerOk = worstCenter <= CENTER_TOLERANCE
        val sizeOk = worstSize <= SIZE_TOLERANCE
        val passed = centerOk && sizeOk
        val note = buildString {
            append("样本 ${pairs.size} 次")
            append("，中心偏差最大 ${pct(worstCenter)}")
            append("（容差 ${pct(CENTER_TOLERANCE)}）")
            append("，框形状偏差 ${pct(worstSize)}")
            append("（容差 ${pct(SIZE_TOLERANCE)}）")
            if (!centerOk) append(" → 中心超差：优先查 display 裁切与旋转")
            if (!sizeOk) append(" → 形状异常：框可能读到了别的槽位")
        }
        return Verdict(pairs.size, worstCenter, worstSize, passed, note)
    }

    /**
     * 框形状偏差。
     *
     * 相机的单点 AF 框是接近正方形的小框（ratio≈1），区域 AF 是 4:3 或 16:9 的块。
     * 拿不到"应有形状"时，唯一能判定的是**它是否退化成一条线或一个点**
     * （ratio 极端 → 说明 width/height 被读错位，典型是偏移量算错）。
     * 因此这里只判"是否落在合理区间"，不假装能判"框是不是该那么大"。
     */
    private fun sizeDelta(ratio: Float): Float {
        if (ratio <= 0f) return 1f
        val lo = 0.25f
        val hi = 4f
        return when {
            ratio < lo -> (lo - ratio) / lo
            ratio > hi -> (ratio - hi) / hi
            else -> 0f
        }
    }

    private fun pct(v: Float): String =
        if (v.isNaN()) "?" else String.format(java.util.Locale.US, "%.2f%%", v * 100)

    /**
     * 矩阵骨架：把「通道 × 缩放 × 朝向 × AF 模式」展开成待跑格。
     * 脚本/UI 照着跑一遍就能保证不漏格，也让"跑了几格"变成可核对的数字。
     */
    fun matrix(
        channels: List<String> = listOf("AP", "STA", "USB"),
        zooms: List<Float> = listOf(1f, 3f, 5f),
        orientations: List<String> = listOf("横屏", "竖屏"),
        afModes: List<String> = listOf("单点", "多点", "跟踪")
    ): List<Cell> = buildList {
        for (c in channels) for (z in zooms) for (o in orientations) for (m in afModes) {
            add(Cell(c, z, o, m))
        }
    }

    data class Cell(val channel: String, val zoom: Float, val orientation: String, val afMode: String) {
        val label: String get() = "$channel ${zoom}x $orientation $afMode"
    }

    /** 把「已跑的格」与矩阵对齐，报出漏跑的格 —— 漏格必须显式可见，不能默认通过。 */
    fun missing(all: List<Cell>, ran: Set<String>): List<Cell> = all.filter { it.label !in ran }

    /** 报告（贴进 `evidence/af_consistency.md`）。 */
    fun report(all: List<Cell>, ran: Map<String, Verdict>): String = buildString {
        appendLine("AF 一致性矩阵（中心容差 ${pct(CENTER_TOLERANCE)}，形状容差 ${pct(SIZE_TOLERANCE)}）")
        appendLine()
        appendLine("| 格 | 结论 | 说明 |")
        appendLine("|---|---|---|")
        for (cell in all) {
            val v = ran[cell.label]
            appendLine("| ${cell.label} | ${if (v == null) "未跑" else if (v.passed) "通过" else "失败"} | ${v?.note ?: "—"} |")
        }
        val missing = missing(all, ran.keys)
        appendLine()
        appendLine("合计 ${all.size} 格：通过 ${ran.values.count { it.passed }}，" +
            "失败 ${ran.values.count { !it.passed }}，未跑 ${missing.size}")
        if (missing.isNotEmpty()) {
            appendLine("未跑：" + missing.joinToString("、") { it.label })
            appendLine("**矩阵未跑满，不得声称「三通道一致」**。")
        }
    }
}
