package com.nikonlink.app.camera.gallery.export

import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import kotlin.math.min

/** 在出片线程按目标尺寸解码。只借用画布，不改原片或共用缩略图。 */
class BrandArtwork(private val resources: Resources, private val logo: BrandLogo) {

    fun drawFooter(
        canvas: Canvas, top: Int, height: Int, dark: Boolean,
        exif: ExportFrame.ExifSummary, customLine: String?
    ) {
        val width = canvas.width.toFloat()
        val pad = min(width * .06f, height * .45f)
        val middle = top + height * .5f
        val title = listOfNotNull(exif.camera ?: exif.make, exif.lens)
            .filter { it.isNotBlank() }.distinct().joinToString("  ")
        val details = listOf(exif.specLine, exif.footLine).filter { it.isNotBlank() }.joinToString("   ·   ")
        val lines = listOfNotNull(title, details, customLine).filter { it.isNotBlank() }
        val logoWidth = min(width * .25f, height * 2.35f)
        val center = if (lines.isEmpty()) width / 2f else pad + logoWidth / 2f
        val box = RectF(center - logoWidth / 2, top + height * .18f, center + logoWidth / 2, top + height * .82f)
        drawLogo(canvas, box, dark)
        if (lines.isEmpty()) return

        val divider = box.right + pad * .65f
        val tone = if (dark) Color.WHITE else Color.BLACK
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tone
            alpha = 55
            strokeWidth = (height * .009f).coerceAtLeast(1f)
        }
        canvas.drawLine(divider, top + height * .22f, divider, top + height * .78f, paint)
        val textLeft = divider + pad * .65f
        val available = width - textLeft - pad
        val rowHeight = height * .81f / lines.size
        val size = minOf(height * .30f, rowHeight * .66f, width * .032f)
        for ((index, line) in lines.withIndex()) {
            paint.typeface = if (index == 0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            paint.textSize = if (index == 0) size else size * .86f
            paint.alpha = if (index == 0) 245 else 185
            val y = middle + (index - (lines.size - 1) / 2f) * rowHeight
            val fitted = TextUtils.ellipsize(line, paint, available, TextUtils.TruncateAt.END)
            canvas.drawText(fitted.toString(), textLeft, y - (paint.ascent() + paint.descent()) / 2f, paint)
        }
    }

    fun drawOnPhoto(canvas: Canvas, photo: RectF, watermark: WatermarkSpec?) {
        val short = min(photo.width(), photo.height())
        // 给已有的底部签名 / 自定义图留出完整一行。
        val top = when (watermark?.anchor) {
            WatermarkSpec.Anchor.BOTTOM_LEFT, WatermarkSpec.Anchor.BOTTOM_CENTER,
            WatermarkSpec.Anchor.BOTTOM_RIGHT -> photo.top + short * .05f
            else -> photo.bottom - short * .115f
        }
        val box = RectF(photo.centerX() - short * .115f, top, photo.centerX() + short * .115f, top + short * .065f)
        drawLogo(canvas, box, dark = null)
    }

    private fun drawLogo(canvas: Canvas, box: RectF, dark: Boolean?) {
        // 随包 WebP 的长边约 1024 px。按 2 的幂采样，保留透明通道及原始宽高比。
        val target = maxOf(box.width(), box.height())
        val options = BitmapFactory.Options().apply {
            inScaled = false
            inSampleSize = 1
            while (inSampleSize < 32 && 1024f / (inSampleSize * 2) >= target) inSampleSize *= 2
        }
        val bitmap = checkNotNull(BitmapFactory.decodeResource(resources, logo.drawable, options)) {
            "无法读取 ${logo.label} 标志"
        }
        try {
            val scale = min(box.width() / bitmap.width, box.height() / bitmap.height)
            val w = bitmap.width * scale
            val h = bitmap.height * scale
            val dest = RectF(0f, 0f, w, h).apply {
                offset(box.centerX() - w / 2f, box.centerY() - h / 2f)
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            // 手动指定的黑白款保持原色，在同色底或复杂画面上加小块衬底。
            if (logo.white && dark != true || logo.black && dark != false) {
                val pad = box.height() * .13f
                val plate = RectF(dest).apply { inset(-pad * 1.6f, -pad) }
                paint.color = if (logo.white) 0xB018191C.toInt() else 0xDEFFFFFF.toInt()
                canvas.drawRoundRect(plate, pad, pad, paint)
                paint.alpha = 255
            }
            canvas.drawBitmap(bitmap, null, dest, paint)
        } finally {
            bitmap.recycle()
        }
    }
}
