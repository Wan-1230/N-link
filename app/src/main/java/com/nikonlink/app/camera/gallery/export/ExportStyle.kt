package com.nikonlink.app.camera.gallery.export

/**
 * 分享导出的版式（PRD FR-50/51/53）。
 *
 * 只做三种自产版式，不内置任何第三方模板/字体/素材：
 * - [NONE]：原样（只有 LUT 可能改变颜色）；
 * - [PARAM_BAR]：底部参数条（机型 / 镜头 / 焦距 / 光圈 / 快门 / ISO）；
 * - [WHITE_BORDER]：白边 + 底部参数，偏「画廊装裱」。
 */
enum class ExportStyle {
    NONE,
    PARAM_BAR,
    WHITE_BORDER
}

/** 版式的几何结果；单位都是输出像素。 */
data class FrameSpec(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val textSizePx: Float
) {
    val hasFrame: Boolean get() = left + top + right + bottom > 0
}

/**
 * 版式尺寸计算单独拎出来，纯 JVM 可测（不碰 Bitmap）。
 *
 * 目标是「不同分辨率下观感一致」：参数条按高度 10% 取，白边按短边 4.5% 取，
 * 再夹到可读区间；文字大小跟着条高走，不写死 sp。
 */
object FrameLayoutMath {

    fun spec(style: ExportStyle, width: Int, height: Int): FrameSpec = when (style) {
        ExportStyle.NONE -> FrameSpec(0, 0, 0, 0, 0f)

        ExportStyle.PARAM_BAR -> {
            val bar = (height * 0.10f).toInt().coerceIn(72, 280)
            FrameSpec(0, 0, 0, bar, (bar * 0.26f).coerceIn(16f, 44f))
        }

        ExportStyle.WHITE_BORDER -> {
            val border = (minOf(width, height) * 0.045f).toInt().coerceAtLeast(12)
            val bottom = (height * 0.10f).toInt().coerceAtLeast(border * 2)
            FrameSpec(border, border, border, bottom, (bottom * 0.22f).coerceIn(14f, 40f))
        }
    }
}
