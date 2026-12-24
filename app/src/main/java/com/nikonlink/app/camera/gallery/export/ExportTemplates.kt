package com.nikonlink.app.camera.gallery.export

/**
 * 相框模板规格（PRD v4.1 FR-61）。
 *
 * 纯数据 + 纯几何（不碰 Bitmap / Android），可 JVM 单测。
 * 所有尺寸用「相对短边的比例」表达，保证横/竖/方三种构图观感一致；
 * 渲染时由 [FrameLayoutMath.templateSpec] 换算成输出像素。
 *
 * **全部模板为本项目自产**（名字/配色/几何均为自定），不内置任何第三方素材或商标。
 */
data class FrameTemplate(
    val id: String,
    val displayName: String,
    val family: String,
    /** 外留白（相对短边比例），四边同值 */
    val outerInset: Float,
    /** 顶部额外留白（相对短边比例） */
    val extraTop: Float = 0f,
    /** 底部文字区高度（相对短边比例）；0 = 不画文字区 */
    val captionBand: Float,
    /** 文字区是否使用深底（false = 浅底） */
    val dark: Boolean,
    /** 外框是否加描边（1px 级细线） */
    val hairline: Boolean = false,
    /** 文字对齐：LEFT / CENTER / RIGHT */
    val align: TextAlign = TextAlign.CENTER,
    /** 圆角比例（相对短边；0 = 直角） */
    val cornerRadius: Float = 0f,
    /** 是否在文字区上方画一条分隔细线 */
    val divider: Boolean = false,
    /** 文字区背景色（0 = 用默认 dark/light 配色） */
    val bandColor: Int? = null,
    /** 外底背景色（0 = 用默认） */
    val matColor: Int? = null
) {
    enum class TextAlign { LEFT, CENTER, RIGHT }
}

/** 自定义水印（FR-61）：文字或图片，九宫格定位 + 透明度。 */
data class WatermarkSpec(
    val text: String? = null,
    val imagePath: String? = null,
    val anchor: Anchor = Anchor.BOTTOM_RIGHT,
    /** 相对短边比例（文字字号 / 图片边长） */
    val sizeRatio: Float = 0.035f,
    val opacity: Float = 0.85f,
    val color: Int = 0xFFFFFFFF.toInt(),
    /** 是否在文字下垫半透明暗底（浅色画面上可读） */
    val shadow: Boolean = true,
    val rotationDeg: Float = 0f
) {
    enum class Anchor { TOP_LEFT, TOP_CENTER, TOP_RIGHT, MIDDLE_LEFT, MIDDLE_CENTER, MIDDLE_RIGHT, BOTTOM_LEFT, BOTTOM_CENTER, BOTTOM_RIGHT }

    val hasContent: Boolean get() = !text.isNullOrBlank() || !imagePath.isNullOrBlank()
}

/**
 * 自产模板库：≥10 套，覆盖 8 个族（与规划一致）。
 * 编号/几何自定，便于后续只改这里增加模板而不改渲染器。
 */
object ExportTemplates {

    private const val PAPER = 0xFFF4F1EA.toInt()      // 暖白卡纸
    private const val INK = 0xFFF2F2F2.toInt()
    private const val DARK = 0xFF141414.toInt()
    private const val CHARCOAL = 0xFF1E1E1E.toInt()
    private const val FILM = 0xFF101010.toInt()
    private const val SILVER = 0xFFD9D9D9.toInt()
    private const val CREAM = 0xFFEFEAE0.toInt()
    private const val GLASS = 0xFF203038.toInt()
    private const val OAK = 0xFF5A4632.toInt()

    val ALL: List<FrameTemplate> = listOf(
        // ── 留白类 ──
        FrameTemplate(
            id = "pure_white", displayName = "纯白留白", family = "留白",
            outerInset = 0.055f, captionBand = 0f, dark = false,
            matColor = 0xFFFFFFFF.toInt()
        ),
        FrameTemplate(
            id = "pure_black", displayName = "纯黑留白", family = "留白",
            outerInset = 0.055f, captionBand = 0f, dark = true,
            matColor = DARK
        ),
        // ── 画廊卡纸 ──
        FrameTemplate(
            id = "gallery_mat", displayName = "画廊卡纸", family = "画廊卡纸",
            outerInset = 0.07f, extraTop = 0.015f, captionBand = 0.085f, dark = false,
            align = FrameTemplate.TextAlign.CENTER, divider = true, matColor = PAPER
        ),
        // ── 参数海报 ──
        FrameTemplate(
            id = "param_poster", displayName = "参数海报", family = "参数海报",
            outerInset = 0.03f, captionBand = 0.115f, dark = true,
            align = FrameTemplate.TextAlign.LEFT, hairline = true, bandColor = CHARCOAL, matColor = DARK
        ),
        // ── 胶片边缘 ──
        FrameTemplate(
            id = "film_edge", displayName = "胶片边缘", family = "胶片边缘",
            outerInset = 0.03f, extraTop = 0.035f, captionBand = 0.05f, dark = true,
            align = FrameTemplate.TextAlign.RIGHT, matColor = FILM
        ),
        // ── 暗房冲印 ──
        FrameTemplate(
            id = "darkroom_proof", displayName = "暗房冲印", family = "暗房冲印",
            outerInset = 0.06f, captionBand = 0.06f, dark = false,
            align = FrameTemplate.TextAlign.LEFT, divider = true, matColor = CREAM
        ),
        // ── 拍立得 ──
        FrameTemplate(
            id = "instant_wide", displayName = "拍立得宽边", family = "拍立得",
            outerInset = 0.045f, captionBand = 0.165f, dark = false,
            align = FrameTemplate.TextAlign.CENTER, matColor = 0xFFFAFAF5.toInt()
        ),
        FrameTemplate(
            id = "instant_square", displayName = "拍立得方幅", family = "拍立得",
            outerInset = 0.075f, captionBand = 0.14f, dark = false,
            align = FrameTemplate.TextAlign.CENTER, cornerRadius = 0.02f, matColor = 0xFFFFFFFF.toInt()
        ),
        // ── 木框 ──
        FrameTemplate(
            id = "walnut_mount", displayName = "胡桃木框", family = "木框",
            outerInset = 0.06f, captionBand = 0.05f, dark = true,
            align = FrameTemplate.TextAlign.CENTER, bandColor = OAK, matColor = OAK
        ),
        // ── 玻璃铭牌 ──
        FrameTemplate(
            id = "glass_plaque", displayName = "玻璃铭牌", family = "玻璃铭牌",
            outerInset = 0.05f, captionBand = 0.07f, dark = true,
            align = FrameTemplate.TextAlign.CENTER, hairline = true, bandColor = GLASS, matColor = 0xFF0E1418.toInt()
        ),
        // ── 细描边（留白族补充） ──
        FrameTemplate(
            id = "hairline_frame", displayName = "细描边", family = "留白",
            outerInset = 0.04f, captionBand = 0f, dark = false,
            hairline = true, matColor = 0xFFFAFAFA.toInt()
        ),
        // ── 金属卡 ──
        FrameTemplate(
            id = "satin_metal", displayName = "缎面金属卡", family = "玻璃铭牌",
            outerInset = 0.045f, captionBand = 0.07f, dark = true,
            align = FrameTemplate.TextAlign.LEFT, divider = true, bandColor = 0xFF17191C.toInt(), matColor = SILVER
        )
    )

    fun byId(id: String): FrameTemplate? = ALL.firstOrNull { it.id == id }

    fun byFamily(): List<Pair<String, List<FrameTemplate>>> {
        val order = listOf("留白", "画廊卡纸", "参数海报", "胶片边缘", "暗房冲印", "拍立得", "木框", "玻璃铭牌")
        val grouped = ALL.groupBy { it.family }
        return order.mapNotNull { f -> grouped[f]?.let { f to it } }
    }

    val count: Int get() = ALL.size
}

/** 模板换算后的像素几何（输出坐标系）。 */
data class TemplateGeometry(
    val outWidth: Int,
    val outHeight: Int,
    val imageLeft: Int,
    val imageTop: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val bandTop: Int,
    val bandHeight: Int,
    val textSizePx: Float,
    val cornerPx: Float,
    val dividerY: Int,
    val hairlinePx: Int
)

object TemplateLayoutMath {

    private const val MIN_TEXT = 14f
    private const val MAX_TEXT = 44f

    /**
     * 源图 (w,h) + 模板 → 输出像素几何。
     * 外留白 / 文字区 / 圆角都按短边比例，再夹到可读区间；小图不产生 0 边距。
     */
    fun geometry(t: FrameTemplate, w: Int, h: Int): TemplateGeometry {
        val short = minOf(w, h).coerceAtLeast(1)
        val inset = (short * t.outerInset).toInt().coerceAtLeast(8)
        val extraTop = (short * t.extraTop).toInt()
        val band = if (t.captionBand <= 0f) 0 else (short * t.captionBand).toInt().coerceAtLeast(48)
        val outW = w + inset * 2
        val outH = h + inset * 2 + extraTop + band
        val imgTop = inset + extraTop
        val bandTop = imgTop + h
        val textSize = if (band > 0) (band * 0.22f).coerceIn(MIN_TEXT, MAX_TEXT) else 0f
        return TemplateGeometry(
            outWidth = outW,
            outHeight = outH,
            imageLeft = inset,
            imageTop = imgTop,
            imageWidth = w,
            imageHeight = h,
            bandTop = bandTop,
            bandHeight = band,
            textSizePx = textSize,
            cornerPx = short * t.cornerRadius,
            dividerY = bandTop,
            hairlinePx = if (t.hairline) maxOf(1, inset / 24) else 0
        )
    }

    /** 校验：任何模板 × 任意正尺寸都应给出合法几何（无负值、不越界）。 */
    fun isValid(g: TemplateGeometry): Boolean =
        g.outWidth > 0 && g.outHeight > 0 &&
            g.imageLeft >= 0 && g.imageTop >= 0 &&
            g.imageLeft + g.imageWidth <= g.outWidth &&
            g.imageTop + g.imageHeight <= g.outHeight &&
            g.bandHeight >= 0 &&
            g.bandTop + g.bandHeight <= g.outHeight
}
