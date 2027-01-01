package com.nikonlink.app.camera.gallery.export

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.BitmapFactory
import com.nikonlink.app.camera.gallery.PreviewShareExporter.ExportOptions

/**
 * 相框模板渲染（PRD v4.1 FR-61）。
 *
 * - 使用 Canvas 合成留白、文字区、品牌标识和自定义水印；
 * - 槽位文字走 [ExportFrame.ExifSummary] 的两行（title/spec），再由调用方追加自定义文本；
 * - 返回新 Bitmap，不回收源图。
 */
object TemplateRenderer {

    /** 渲染上下文：EXIF 槽位 + 自定义行（可为空）+ 可选自定义水印。 */
    data class Context(
        val exif: ExportFrame.ExifSummary,
        val customLine: String? = null,
        val watermark: WatermarkSpec? = null,
        /** 模板之外再叠加的自定义水印（FR-61） */
        val extraWatermark: WatermarkSpec? = null,
        val logo: BrandArtwork? = null
    )

    /** 设置预览、出片预览、保存与分享在最后一步统一合成。 */
    fun compose(src: Bitmap, resources: Resources, options: ExportOptions, exif: ExportFrame.ExifSummary): Bitmap {
        val template = options.template
        val mark = options.watermark?.takeIf { it.hasContent && it.opacity > 0f }
        val geometry = template?.let { TemplateLayoutMath.geometry(it, src.width, src.height) }
        val style = if (template == null) options.style else ExportStyle.NONE
        val frame = FrameLayoutMath.spec(style, src.width, src.height)
        val hasFooter = frame.hasFrame || (template != null && template.captionBand > 0f &&
            template.renderMode != FrameTemplate.RenderMode.MOVIE_SUBTITLE)
        val dark = !hasFooter || template?.dark == true || style == ExportStyle.PARAM_BAR
        val logo = BrandLogos.resolve(options.brandLogoId, exif, dark)?.let { BrandArtwork(resources, it) }
        val footerLogo = logo.takeIf { hasFooter }
        val out = when {
            template != null -> apply(src, template, Context(exif, options.customLine, logo = footerLogo))
            frame.hasFrame -> ExportFrame.apply(src, style, exif, footerLogo)
            mark != null || logo != null -> src.copy(Bitmap.Config.ARGB_8888, true)
            else -> return src
        }
        val left = geometry?.imageLeft ?: frame.left
        val top = geometry?.imageTop ?: frame.top
        val canvas = Canvas(out)
        if (!hasFooter && logo != null) {
            val photo = RectF(left.toFloat(), top.toFloat(), (left + src.width).toFloat(), (top + src.height).toFloat())
            logo.drawOnPhoto(canvas, photo, mark)
        }
        if (mark != null) {
            WatermarkRenderer.applyToCanvas(canvas, mark, left, top, src.width, src.height)
        }
        return out
    }

    fun apply(src: Bitmap, template: FrameTemplate, ctx: Context): Bitmap {
        val g = TemplateLayoutMath.geometry(template, src.width, src.height)
        val out = Bitmap.createBitmap(g.outWidth, g.outHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val matColor = template.matColor ?: if (template.dark) Color.rgb(18, 18, 18) else Color.WHITE
        canvas.drawColor(matColor)

        drawModeBackground(canvas, src, g, template)

        // 源图（可选圆角：由外层圆角 clip 实现；无圆角时直接画）
        if (g.cornerPx > 0.5f) {
            val save = canvas.save()
            val clip = android.graphics.Path().apply {
                addRoundRect(
                    RectF(
                        g.imageLeft.toFloat(), g.imageTop.toFloat(),
                        (g.imageLeft + g.imageWidth).toFloat(), (g.imageTop + g.imageHeight).toFloat()
                    ), g.cornerPx, g.cornerPx, android.graphics.Path.Direction.CW
                )
            }
            canvas.clipPath(clip)
            canvas.drawBitmap(src, g.imageLeft.toFloat(), g.imageTop.toFloat(), null)
            canvas.restoreToCount(save)
        } else {
            canvas.drawBitmap(src, g.imageLeft.toFloat(), g.imageTop.toFloat(), null)
        }

        drawModeImageOverlay(canvas, g, template)

        // 描边：沿内图边缘画细线
        if (g.hairlinePx > 0) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = g.hairlinePx.toFloat()
                color = if (template.dark) Color.argb(120, 255, 255, 255) else Color.argb(60, 0, 0, 0)
            }
            val inset = g.hairlinePx / 2f
            canvas.drawRect(
                g.imageLeft + inset, g.imageTop + inset,
                g.imageLeft + g.imageWidth - inset, g.imageTop + g.imageHeight - inset, p
            )
        }

        // 文字区背景
        if (g.bandHeight > 0) {
            val bandColor = template.bandColor ?: if (template.dark) Color.rgb(28, 28, 28) else Color.WHITE
            canvas.drawRect(
                0f, g.bandTop.toFloat(), g.outWidth.toFloat(), (g.bandTop + g.bandHeight).toFloat(),
                Paint().apply { color = bandColor }
            )
            if (template.divider) {
                val dp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = if (template.dark) Color.argb(90, 255, 255, 255) else Color.argb(60, 0, 0, 0)
                    strokeWidth = (g.hairlinePx.coerceAtLeast(1)).toFloat()
                }
                canvas.drawLine(
                    g.imageLeft.toFloat(), g.dividerY.toFloat(),
                    (g.outWidth - g.imageLeft).toFloat(), g.dividerY.toFloat(), dp
                )
            }
            when {
                ctx.logo != null -> ctx.logo.drawFooter(canvas, g.bandTop, g.bandHeight, template.dark, ctx.exif, ctx.customLine)
                template.renderMode == FrameTemplate.RenderMode.MOVIE_SUBTITLE -> Unit
                else -> drawCaptions(canvas, g, template, ctx)
            }
        }

        drawModeCaptionOverlay(canvas, g, template, ctx)

        // 自定义水印（模板外再叠；与模板自带文字区分开）
        ctx.extraWatermark?.let { wm ->
            WatermarkRenderer.applyToCanvas(canvas, wm, g.imageLeft, g.imageTop, g.imageWidth, g.imageHeight)
        }
        return out
    }

    /**
     * 复刻协议样本中的版式族背景，但只使用 N-Link 自己的几何和颜色参数。
     * 背景模糊采用低分辨率副本铺底，避免在大图导出时额外分配整幅高斯模糊位图。
     */
    private fun drawModeBackground(canvas: Canvas, src: Bitmap, g: TemplateGeometry, t: FrameTemplate) {
        when (t.renderMode) {
            FrameTemplate.RenderMode.BLURRED_BACKDROP -> {
                val longest = 48
                val scale = longest.toFloat() / maxOf(src.width, src.height).coerceAtLeast(1)
                val w = (src.width * scale).toInt().coerceAtLeast(1)
                val h = (src.height * scale).toInt().coerceAtLeast(1)
                val tiny = Bitmap.createScaledBitmap(src, w, h, true)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { alpha = 205 }
                canvas.drawBitmap(tiny, null, RectF(0f, 0f, g.outWidth.toFloat(), g.outHeight.toFloat()), paint)
                if (tiny !== src) tiny.recycle()
                val veil = Paint().apply { color = if (t.dark) 0x99101010.toInt() else 0x66FFFFFF }
                canvas.drawRect(0f, 0f, g.outWidth.toFloat(), g.outHeight.toFloat(), veil)
            }
            FrameTemplate.RenderMode.GRADIENT_MAT -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(
                        0f, 0f, g.outWidth.toFloat(), g.outHeight.toFloat(),
                        t.accentColor, t.secondaryColor, Shader.TileMode.CLAMP
                    )
                }
                canvas.drawRect(0f, 0f, g.outWidth.toFloat(), g.outHeight.toFloat(), paint)
                canvas.drawRect(
                    0f, 0f, g.outWidth.toFloat(), g.outHeight.toFloat(),
                    Paint().apply { color = 0x45101010 }
                )
            }
            FrameTemplate.RenderMode.GLASS_MAT -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(
                        0f, 0f, g.outWidth.toFloat(), g.outHeight.toFloat(),
                        0xFFF7F4ED.toInt(), 0xFFD8D2C8.toInt(), Shader.TileMode.CLAMP
                    )
                }
                canvas.drawRect(0f, 0f, g.outWidth.toFloat(), g.outHeight.toFloat(), paint)
            }
            else -> Unit
        }
    }

    private fun drawModeImageOverlay(canvas: Canvas, g: TemplateGeometry, t: FrameTemplate) {
        when (t.renderMode) {
            FrameTemplate.RenderMode.TICKET_CARD -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = maxOf(2f, g.hairlinePx.toFloat())
                    color = t.accentColor
                    pathEffect = android.graphics.DashPathEffect(floatArrayOf(12f, 8f), 0f)
                }
                canvas.drawRoundRect(
                    RectF(
                        g.imageLeft.toFloat(), g.imageTop.toFloat(),
                        (g.imageLeft + g.imageWidth).toFloat(),
                        (g.imageTop + g.imageHeight).toFloat()
                    ), g.cornerPx.coerceAtLeast(10f), g.cornerPx.coerceAtLeast(10f), p
                )
            }
            FrameTemplate.RenderMode.CORNER_METADATA -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = maxOf(3f, g.imageWidth * 0.003f)
                    color = t.accentColor
                }
                val x = g.imageLeft + g.imageWidth * 0.045f
                val y = g.imageTop + g.imageHeight * 0.055f
                val len = g.imageWidth * 0.075f
                canvas.drawLine(x, y, x + len, y, p)
                canvas.drawLine(x, y, x, y + len, p)
            }
            else -> Unit
        }
    }

    private fun drawModeCaptionOverlay(
        canvas: Canvas,
        g: TemplateGeometry,
        t: FrameTemplate,
        ctx: Context
    ) {
        val title = ctx.exif.titleLine
        when (t.renderMode) {
            FrameTemplate.RenderMode.DUAL_WATERMARK -> {
                if (t.id != "watermark_side") return
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    textSize = g.imageLeft * .48f
                    color = 0xD9FFFFFF.toInt()
                    textAlign = Paint.Align.CENTER
                }
                val leftX = g.imageLeft * 0.52f
                val rightX = g.outWidth - g.imageLeft * 0.52f
                val centerY = g.imageTop + g.imageHeight / 2f
                val side = clipLine(title, p, g.imageHeight * .9f)
                canvas.save()
                canvas.rotate(-90f, leftX, centerY)
                canvas.drawText(side, leftX, centerY + p.textSize * .34f, p)
                canvas.restore()
                canvas.save()
                canvas.rotate(90f, rightX, centerY)
                canvas.drawText(side, rightX, centerY + p.textSize * .34f, p)
                canvas.restore()
            }
            FrameTemplate.RenderMode.LEICA_MARK -> {
                if (ctx.logo != null) return
                val size = (g.textSizePx * 0.95f).coerceAtLeast(18f)
                val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = t.accentColor }
                val x = g.imageLeft.toFloat()
                val y = g.bandTop + g.bandHeight * 0.33f
                canvas.drawRect(x, y - size * .72f, x + size * .72f, y, mark)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    textSize = size * .55f
                    color = Color.WHITE
                    textAlign = Paint.Align.LEFT
                }
                canvas.drawText("N-LINK", x + size, y - size * .12f, p)
            }
            FrameTemplate.RenderMode.CORNER_METADATA -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
                    textSize = (minOf(g.imageWidth, g.imageHeight) * 0.024f).coerceIn(18f, 44f)
                    color = 0xE6FFFFFF.toInt()
                }
                val x = g.imageLeft + g.imageWidth * 0.045f
                val y = g.imageTop + g.imageHeight * 0.055f + p.textSize * 1.65f
                canvas.drawText(clipLine(title, p, g.imageWidth * .55f), x, y, p)
                val spec = ctx.exif.specLine
                if (spec.isNotBlank()) canvas.drawText(clipLine(spec, p, g.imageWidth * .55f), x, y + p.textSize * 1.25f, p)
            }
            FrameTemplate.RenderMode.MOVIE_SUBTITLE -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
                    textSize = (g.textSizePx * .72f).coerceIn(20f, 48f)
                    color = 0xFFF4E8D0.toInt()
                    textAlign = Paint.Align.CENTER
                }
                canvas.drawText(clipLine(title, p, g.outWidth * .78f), g.outWidth / 2f, g.bandTop + g.bandHeight * .47f, p)
                val line = ctx.customLine?.takeIf { it.isNotBlank() } ?: ctx.exif.specLine
                if (line.isNotBlank()) {
                    p.textSize *= .72f
                    p.color = 0xB8F4E8D0.toInt()
                    canvas.drawText(clipLine(line, p, g.outWidth * .78f), g.outWidth / 2f, g.bandTop + g.bandHeight * .74f, p)
                }
            }
            FrameTemplate.RenderMode.TICKET_CARD -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = t.accentColor
                    strokeWidth = maxOf(2f, g.hairlinePx.toFloat())
                }
                canvas.drawLine(g.imageLeft.toFloat(), g.bandTop + 2f, (g.outWidth - g.imageLeft).toFloat(), g.bandTop + 2f, p)
            }
            else -> Unit
        }
    }

    private fun drawCaptions(canvas: Canvas, g: TemplateGeometry, t: FrameTemplate, ctx: Context) {
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            textSize = g.textSizePx
            color = if (t.dark) Color.rgb(242, 242, 242) else Color.rgb(42, 42, 42)
            textAlign = when (t.align) {
                FrameTemplate.TextAlign.LEFT -> Paint.Align.LEFT
                FrameTemplate.TextAlign.CENTER -> Paint.Align.CENTER
                FrameTemplate.TextAlign.RIGHT -> Paint.Align.RIGHT
            }
        }
        val specPaint = Paint(titlePaint).apply {
            textSize = g.textSizePx * 0.82f
            color = if (t.dark) Color.rgb(168, 168, 168) else Color.rgb(102, 102, 102)
        }
        val lines = buildList {
            add(ctx.exif.titleLine)
            ctx.exif.specLine.takeIf { it.isNotBlank() }?.let { add(it) }
            // FR-61：页脚行（日期 / 胶片编号）。放在自定义行之前 ——
            // 自定义行是用户自己写的，离眼睛最近的一行应当是"用户的话"。
            ctx.exif.footLine.takeIf { it.isNotBlank() }?.let { add(it) }
            ctx.customLine?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        if (lines.isEmpty()) return
        val lineH = minOf(g.textSizePx * 1.30f, g.bandHeight * .92f / lines.size)
        titlePaint.textSize = minOf(titlePaint.textSize, lineH * .79f)
        specPaint.textSize = titlePaint.textSize * .82f
        val total = lineH * lines.size
        val firstBaseline = g.bandTop + (g.bandHeight - total) / 2f + lineH * .76f
        val pad = g.imageLeft.coerceAtLeast(12).toFloat()
        val markWidth = if (t.renderMode == FrameTemplate.RenderMode.LEICA_MARK) maxOf(g.textSizePx, 18f) * 3.5f else 0f
        val x = when (t.align) {
            FrameTemplate.TextAlign.LEFT -> pad + markWidth
            FrameTemplate.TextAlign.RIGHT -> (g.outWidth - g.imageLeft).toFloat()
            FrameTemplate.TextAlign.CENTER -> g.outWidth / 2f
        }
        lines.forEachIndexed { i, line ->
            val paint = if (i == 0) titlePaint else specPaint
            val clamped = clipLine(line, paint, (g.outWidth - 2 * pad - markWidth).coerceAtLeast(1f))
            canvas.drawText(clamped, x, firstBaseline + lineH * i, paint)
        }
    }

    private fun clipLine(line: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(line) <= maxWidth) return line
        var end = line.length
        while (end > 1 && paint.measureText(line.substring(0, end) + "…") > maxWidth) end--
        return line.substring(0, end).trimEnd() + "…"
    }
}

/**
 * 自定义水印（FR-61）：文字或 PNG，九宫格定位、透明度、旋转、可选阴影。
 * 只画到已有 Canvas，不扩画布、不改 EXIF。
 */
object WatermarkRenderer {

    fun applyToCanvas(
        canvas: Canvas,
        spec: WatermarkSpec,
        areaLeft: Int,
        areaTop: Int,
        areaWidth: Int,
        areaHeight: Int
    ) {
        val short = minOf(areaWidth, areaHeight).coerceAtLeast(1)
        val sizePx = (short * spec.sizeRatio).coerceAtLeast(8f)
        val margin = (short * 0.03f).coerceAtLeast(8f)

        val bmp = spec.imagePath?.let { path ->
            BitmapFactory.decodeFile(path) ?: throw java.io.FileNotFoundException("水印图已失效")
        }
        val textPaint: Paint? = if (bmp == null && !spec.text.isNullOrBlank()) {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textSize = sizePx
                color = spec.color
                alpha = (spec.opacity.coerceIn(0f, 1f) * 255).toInt()
            }
        } else null

        val dims = widthHeight(bmp, textPaint, spec, sizePx)
        if (dims == null) {
            bmp?.recycle()
            return
        }
        val (w, h) = dims
        val (x, y) = anchorPoint(spec.anchor, areaLeft, areaTop, areaWidth, areaHeight, w, h, margin)
        val save = canvas.save()
        if (spec.rotationDeg != 0f) {
            canvas.rotate(spec.rotationDeg, x + w / 2f, y + h / 2f)
        }
        if (bmp != null) {
            val p = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                alpha = (spec.opacity.coerceIn(0f, 1f) * 255).toInt()
            }
            val target = RectF(x, y, x + w, y + h)
            canvas.drawBitmap(bmp, null, target, p)
            bmp.recycle()
        } else if (textPaint != null) {
            if (spec.shadow) {
                val sh = Paint(textPaint).apply {
                    color = Color.BLACK
                    alpha = ((spec.opacity.coerceIn(0f, 1f)) * 0.55f * 255).toInt()
                }
                canvas.drawText(spec.text ?: "", x + 1.5f, y + sizePx + 1.5f, sh)
            }
            canvas.drawText(spec.text ?: "", x, y + sizePx, textPaint)
        }
        canvas.restoreToCount(save)
    }

    private fun widthHeight(bmp: Bitmap?, textPaint: Paint?, spec: WatermarkSpec, sizePx: Float): Pair<Float, Float>? = when {
        bmp != null -> {
            val scale = sizePx / maxOf(bmp.width, bmp.height)
            bmp.width * scale to bmp.height * scale
        }
        textPaint != null -> textPaint.measureText(spec.text ?: "") to textPaint.textSize
        else -> null
    }

    /** 九宫格锚点：返回左上角坐标。 */
    fun anchorPoint(
        anchor: WatermarkSpec.Anchor,
        areaLeft: Int, areaTop: Int, areaWidth: Int, areaHeight: Int,
        w: Float, h: Float, margin: Float
    ): Pair<Float, Float> {
        val l = areaLeft + margin
        val r = areaLeft + areaWidth - w - margin
        val cx = areaLeft + (areaWidth - w) / 2f
        val t = areaTop + margin
        val b = areaTop + areaHeight - h - margin
        val cy = areaTop + (areaHeight - h) / 2f
        return when (anchor) {
            WatermarkSpec.Anchor.TOP_LEFT -> l to t
            WatermarkSpec.Anchor.TOP_CENTER -> cx to t
            WatermarkSpec.Anchor.TOP_RIGHT -> r to t
            WatermarkSpec.Anchor.MIDDLE_LEFT -> l to cy
            WatermarkSpec.Anchor.MIDDLE_CENTER -> cx to cy
            WatermarkSpec.Anchor.MIDDLE_RIGHT -> r to cy
            WatermarkSpec.Anchor.BOTTOM_LEFT -> l to b
            WatermarkSpec.Anchor.BOTTOM_CENTER -> cx to b
            WatermarkSpec.Anchor.BOTTOM_RIGHT -> r to b
        }
    }
}
