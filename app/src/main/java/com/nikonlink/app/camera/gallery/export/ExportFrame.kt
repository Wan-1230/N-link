package com.nikonlink.app.camera.gallery.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.Locale

/**
 * 自产版式合成（PRD FR-50/51）：只画参数条 / 白边，不内置任何第三方模板、字体或商标。
 *
 * - 字体用系统等宽（MONOSPACE），不打包字体文件，避开授权问题；
 * - 只读 EXIF 的机型/镜头/曝光参数，不读 GPS、不写回 EXIF；
 * - 返回新 Bitmap，不回收源图（调用方决定生命周期）。
 */
object ExportFrame {

    data class ExifSummary(
        val camera: String?,
        val lens: String?,
        val focal: String?,
        val aperture: String?,
        val shutter: String?,
        val iso: String?
    ) {
        val titleLine: String
            get() = listOfNotNull(clean(camera), clean(lens))
                .distinct()
                .joinToString("  ")
                .ifBlank { "N-Link" }

        val specLine: String
            get() = listOfNotNull(clean(focal), clean(aperture), clean(shutter), clean(iso)?.let { "ISO$it" })
                .joinToString("  ")
    }

    fun readExif(file: File): ExifSummary = runCatching {
        val e = ExifInterface(file.absolutePath)
        ExifSummary(
            camera = clean(e.getAttribute(ExifInterface.TAG_MODEL)),
            lens = clean(e.getAttribute(ExifInterface.TAG_LENS_MODEL)),
            focal = focalText(e.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)),
            aperture = apertureText(e.getAttribute(ExifInterface.TAG_F_NUMBER)),
            shutter = clean(e.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)),
            iso = clean(e.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY))
        )
    }.getOrElse {
        ExifSummary(null, null, null, null, null, null)
    }

    /** [style] 为 NONE 时直接返回源图，不复制、不绘制。 */
    fun apply(src: Bitmap, style: ExportStyle, exif: ExifSummary): Bitmap {
        if (style == ExportStyle.NONE) return src

        val spec = FrameLayoutMath.spec(style, src.width, src.height)
        val outW = src.width + spec.left + spec.right
        val outH = src.height + spec.top + spec.bottom
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val dark = style == ExportStyle.PARAM_BAR
        canvas.drawColor(if (dark) Color.rgb(16, 16, 16) else Color.WHITE)
        canvas.drawBitmap(src, spec.left.toFloat(), spec.top.toFloat(), null)

        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            textSize = spec.textSizePx
            color = if (dark) Color.rgb(242, 242, 242) else Color.rgb(42, 42, 42)
            textAlign = if (dark) Paint.Align.LEFT else Paint.Align.CENTER
        }
        val specPaint = Paint(title).apply {
            textSize = spec.textSizePx * 0.82f
            color = if (dark) Color.rgb(168, 168, 168) else Color.rgb(102, 102, 102)
        }

        val areaTop = outH - spec.bottom
        val lineHeight = spec.textSizePx * 1.30f
        val second = exif.specLine
        val total = if (second.isBlank()) lineHeight else lineHeight * 2
        val firstBaseline = areaTop + (spec.bottom - total) / 2f + spec.textSizePx
        val x = when (style) {
            ExportStyle.PARAM_BAR -> spec.left + outW * 0.04f
            else -> outW / 2f
        }

        canvas.drawText(exif.titleLine, x, firstBaseline, title)
        if (second.isNotBlank()) {
            canvas.drawText(second, x, firstBaseline + lineHeight, specPaint)
        }
        return out
    }

    private fun rational(raw: String?): Double? {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            if (s.contains('/')) {
                val parts = s.split('/')
                parts[0].trim().toDouble() / parts[1].trim().toDouble()
            } else {
                s.toDouble()
            }
        }.getOrNull()
    }

    private fun focalText(raw: String?): String? {
        val v = rational(raw) ?: return null
        return if (v % 1.0 < 0.05) {
            String.format(Locale.US, "%.0fmm", v)
        } else {
            String.format(Locale.US, "%.1fmm", v)
        }
    }

    private fun apertureText(raw: String?): String? {
        val v = rational(raw) ?: return null
        val s = String.format(Locale.US, "%.1f", v).removeSuffix(".0")
        return "f/$s"
    }
}

/** 文件级函数：嵌套的 [ExportFrame.ExifSummary] 也要用，放在 object 内它访问不到。 */
private fun clean(raw: String?): String? {
    val s = raw?.trim().orEmpty()
    return s.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
}
