package com.nikonlink.app.camera.liveview

/**
 * 对焦点矩形绘制模型（PRD v4.1 FR-65）。
 *
 * 从 `LiveViewHeader.Info` 取「相机回显的 AF 区域矩形」（不是只取中心点）：
 * - 每个区域按 `normalizedRect()` 归一化（display → JPEG 居中 → whole 三兜底）；
 * - `rotation` 非 0 时按 90° 步进旋转归一化矩形（与监看帧方向一致）；
 * - 按 `role` + `selectedAfIndex` 决定主/次/跟踪/主体框样式；
 * - 纯 JVM 可测（不碰 Android），UI 只负责把归一化矩形乘到 ImageView 显示矩形上。
 */
object AfEcho {

    enum class Kind { PRIMARY, SECONDARY, TRACKING, SUBJECT }

    data class Box(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val kind: Kind,
        val index: Int,
        val selected: Boolean
    ) {
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
    }

    /** 一次回显最多画 [MAX_BOXES] 个框（次要框只画最近几个，避免糊满屏）。 */
    const val MAX_BOXES = 8

    /**
     * 把 [LiveViewHeader.Info] 展开成绘制框列表（归一化 0..1，相对监看 JPEG 内容）。
     *
     * 排序：主框（TRACKING/selected/PRIMARY）在前，次要框在后；最多 [MAX_BOXES] 个。
     * 无任何合法区域时返回空表（UI 不画假框）。
     */
    fun boxesOf(info: LiveViewHeader.Info): List<Box> {
        var count = 0
        val out = ArrayList<Box>()
        for (a in info.afAreas) {
            val r = info.normalizedRect(a) ?: continue
            val rotated = rotateRect(r, info.rotation)
            // FR-67：模式语义统一由 AfModeMap 决定（单点/主体/跟踪三态），
            // 角色判定（role）只用来区分主/次框，不重复解释 afMode。
            val mode = AfModeMap.frameMode(info.afMode)
            val kind = when {
                a.role == LiveViewHeader.AfRole.TRACKING -> Kind.TRACKING
                a.role == LiveViewHeader.AfRole.SUBJECT_DETECTION -> Kind.SUBJECT
                mode == AfModeMap.FrameMode.AUTO_TRACK && a.index == info.selectedAfIndex -> Kind.TRACKING
                a.role == LiveViewHeader.AfRole.PRIMARY_CONTROL -> Kind.PRIMARY
                else -> Kind.SECONDARY
            }
            out.add(
                Box(
                    left = rotated.left,
                    top = rotated.top,
                    right = rotated.right,
                    bottom = rotated.bottom,
                    kind = kind,
                    index = a.index,
                    selected = a.index == info.selectedAfIndex && a.role != LiveViewHeader.AfRole.SECONDARY_CONTROL
                )
            )
            count++
            if (count >= MAX_BOXES) break
        }
        // 主框优先：选中的/跟踪的/主体检测的排前面，次要框垫底
        return out.sortedWith(
            compareBy(
                { if (it.kind == Kind.SECONDARY) 1 else 0 },
                { if (it.selected) 0 else 1 },
                { it.index }
            )
        )
    }

    /**
     * 归一化矩形按 header 的 rotation 字节旋转。
     *
     * rotation 语义按监看头约定：0=不动，90/270 互换宽高；只处理 90 的整数倍；
     * 其它值（脏数据）按 0 处理，宁可不转也不乱转。
     */
    fun rotateRect(r: LiveViewHeader.NormalizedRect, rotation: Int): LiveViewHeader.NormalizedRect {
        return when (((rotation % 360) + 360) % 360) {
            90 -> LiveViewHeader.NormalizedRect(
                left = 1f - r.bottom, top = r.left, right = 1f - r.top, bottom = r.right
            )
            180 -> LiveViewHeader.NormalizedRect(
                left = 1f - r.right, top = 1f - r.bottom, right = 1f - r.left, bottom = 1f - r.top
            )
            270 -> LiveViewHeader.NormalizedRect(
                left = r.top, top = 1f - r.right, right = r.bottom, bottom = 1f - r.left
            )
            else -> r
        }
    }

    /** 归一化矩形 → 屏幕像素矩形（[left],[top],[right],[bottom] 为图像实际显示矩形）。 */
    fun toScreen(box: Box, left: Float, top: Float, right: Float, bottom: Float): FloatArray {
        val w = right - left
        val h = bottom - top
        return floatArrayOf(
            left + box.left * w,
            top + box.top * h,
            left + box.right * w,
            top + box.bottom * h
        )
    }

    /** 当前是否在「对焦中」（用于框的视觉状态：对焦中 / 合焦 / 失败）。 */
    fun focusStateOf(info: LiveViewHeader.Info): FocusUi = when {
        info.focusDrive != 0 -> FocusUi.DRIVING
        info.focusState == 2 -> FocusUi.FOCUSED
        info.focusState == 3 -> FocusUi.FAILED
        else -> FocusUi.IDLE
    }

    enum class FocusUi { IDLE, DRIVING, FOCUSED, FAILED }
}
