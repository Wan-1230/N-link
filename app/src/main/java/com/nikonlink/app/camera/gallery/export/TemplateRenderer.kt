package com.nikonlink.app.camera.gallery.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.BitmapFactory
import java.io.File
import java.util.Locale

/**
 * 相框模板渲染（PRD v4.1 FR-61）。
 *
 * - 纯 Canvas 合成，只画自产几何（留白/文字区/细线/圆角），不内置任何第三方素材；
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
        val extraWatermark: WatermarkSpec? = null
    )

    fun apply(src: Bitmap, template: FrameTemplate, ctx: Context): Bitmap {
        val g = TemplateLayoutMath.geometry(template, src.width, src.height)
        val out = Bitmap.createBitmap(g.outWidth, g.outHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val matColor = template.matColor ?: if (template.dark) Color.rgb(18, 18, 18) else Color.WHITE
        canvas.drawColor(matColor)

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
            drawCaptions(canvas, g, template, ctx)
        }

        // 自定义水印（模板外再叠；与模板自带文字区分开）
        ctx.extraWatermark?.let { wm ->
            WatermarkRenderer.applyToCanvas(canvas, wm, g.imageLeft, g.imageTop, g.imageWidth, g.imageHeight)
        }
        return out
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
        val lineH = g.textSizePx * 1.30f
        val total = lineH * lines.size
        val firstBaseline = g.bandTop + (g.bandHeight - total) / 2f + g.textSizePx
        val pad = g.imageLeft.coerceAtLeast(12).toFloat()
        val x = when (t.align) {
            FrameTemplate.TextAlign.LEFT -> g.imageLeft.toFloat()
            FrameTemplate.TextAlign.RIGHT -> (g.outWidth - g.imageLeft).toFloat()
            FrameTemplate.TextAlign.CENTER -> g.outWidth / 2f
        }
        lines.forEachIndexed { i, line ->
            val paint = if (i == 0) titlePaint else specPaint
            val clamped = clipLine(line, paint, (g.outWidth - 2 * pad).coerceAtLeast(1f))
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

        val bmp = spec.imagePath?.let { p ->
            File(p).takeIf { it.isFile }?.let { f ->
                runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
            }
        }
        val textPaint: Paint? = if (bmp == null && !spec.text.isNullOrBlank()) {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textSize = sizePx
                color = spec.color
                alpha = (spec.opacity.coerceIn(0f, 1f) * 255).toInt()
            }
        } else null

        val dims = widthHeight(bmp, textPaint, spec)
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

    private fun widthHeight(bmp: Bitmap?, textPaint: Paint?, spec: WatermarkSpec): Pair<Float, Float>? = when {
        bmp != null -> bmp.width.toFloat() to bmp.height.toFloat()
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
