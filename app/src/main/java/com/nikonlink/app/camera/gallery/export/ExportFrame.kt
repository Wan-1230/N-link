package com.nikonlink.app.camera.gallery.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Typeface
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 参数条 / 白边合成（PRD FR-50/51）。品牌标识按用户选择单独渲染。
 *
 * - 字体用系统等宽（MONOSPACE），不打包字体文件，避开授权问题；
 * - 只读 EXIF 的机型/镜头/曝光参数，不读 GPS、不写回 EXIF；
 * - 返回新 Bitmap，不回收源图（调用方决定生命周期）。
 */
object ExportFrame {

    /** 先按 EXIF 转正和缩放，再绘制文字与标识，竖拍照片的页脚也保持水平。 */
    fun decode(source: ImageDecoder.Source, edge: Int): Bitmap =
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val size = info.size
            val scale = edge.toFloat() / maxOf(size.width, size.height)
            if (scale < 1f) decoder.setTargetSize(
                (size.width * scale).roundToInt().coerceAtLeast(1),
                (size.height * scale).roundToInt().coerceAtLeast(1)
            )
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }

    data class ExifSummary(
        val camera: String?,
        val lens: String?,
        val focal: String?,
        val aperture: String?,
        val shutter: String?,
        val iso: String?,
        /**
         * FR-61：拍摄日期（取自 `TAG_DATETIME_ORIGINAL`，缺则 `TAG_DATETIME`）。
         * 已按 `yyyy-MM-dd` 裁剪 —— 模板上放完整时分秒在手机屏上看不清，也没人需要。
         */
        val date: String? = null,
        /**
         * FR-61：胶片编号槽位。**不是 EXIF 里的字段**，而是「同一卷/同一批」的自定义标记
         * （用户在模板里填，如需）。默认 null，模板不画。
         */
        val filmNo: String? = null,
        val make: String? = null
    ) {
        val titleLine: String
            get() = listOfNotNull(clean(camera), clean(lens))
                .distinct()
                .joinToString("  ")
                .ifBlank { "N-Link" }

        val specLine: String
            get() = listOfNotNull(clean(focal), clean(aperture), clean(shutter), clean(iso)?.let { "ISO$it" })
                .joinToString("  ")

        /** FR-61：页脚行（日期 / 胶片编号）。两者都没有时返回空串，模板不画这一行。 */
        val footLine: String
            get() = ExifText.footLine(date, filmNo)
    }

    fun readExif(file: File): ExifSummary = runCatching {
        val e = ExifInterface(file.absolutePath)
        ExifSummary(
            make = clean(e.getAttribute(ExifInterface.TAG_MAKE)),
            camera = clean(e.getAttribute(ExifInterface.TAG_MODEL)),
            lens = clean(e.getAttribute(ExifInterface.TAG_LENS_MODEL)),
            focal = focalText(e.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)),
            aperture = apertureText(e.getAttribute(ExifInterface.TAG_F_NUMBER)),
            shutter = clean(e.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)),
            iso = clean(e.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)),
            // 优先原始拍摄时间：导出/转存后 DateTime 会被改写，只有 Original 保留现场
            date = ExifText.date(
                clean(e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                    ?: clean(e.getAttribute(ExifInterface.TAG_DATETIME))
            )
        )
    }.getOrElse {
        ExifSummary(null, null, null, null, null, null)
    }

    /** [style] 为 NONE 时直接返回源图，不复制、不绘制。 */
    fun apply(src: Bitmap, style: ExportStyle, exif: ExifSummary, logo: BrandArtwork? = null): Bitmap {
        if (style == ExportStyle.NONE) return src

        val spec = FrameLayoutMath.spec(style, src.width, src.height)
        val outW = src.width + spec.left + spec.right
        val outH = src.height + spec.top + spec.bottom
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val dark = style == ExportStyle.PARAM_BAR
        canvas.drawColor(if (dark) Color.rgb(16, 16, 16) else Color.WHITE)
        canvas.drawBitmap(src, spec.left.toFloat(), spec.top.toFloat(), null)
        if (logo != null) {
            logo.drawFooter(canvas, outH - spec.bottom, spec.bottom, dark, exif, null)
            return out
        }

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
        // FR-61：页脚行（日期/胶片编号）。旧版式只有两行，没有页脚时不改变排版。
        val second = exif.specLine
        val foot = exif.footLine
        val lineCount = 1 + (if (second.isBlank()) 0 else 1) + (if (foot.isBlank()) 0 else 1)
        val total = lineHeight * lineCount
        val firstBaseline = areaTop + (spec.bottom - total) / 2f + spec.textSizePx
        val x = when (style) {
            ExportStyle.PARAM_BAR -> spec.left + outW * 0.04f
            else -> outW / 2f
        }

        canvas.drawText(exif.titleLine, x, firstBaseline, title)
        var line = 1
        if (second.isNotBlank()) {
            canvas.drawText(second, x, firstBaseline + lineHeight * line, specPaint)
            line++
        }
        if (foot.isNotBlank()) {
            canvas.drawText(foot, x, firstBaseline + lineHeight * line, specPaint)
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
