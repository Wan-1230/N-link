package com.nikonlink.app.studio

import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.PreviewShareExporter
import com.nikonlink.app.camera.gallery.PreviewShareExporter.ExportOptions
import com.nikonlink.app.camera.gallery.export.BrandLogos
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import com.nikonlink.app.camera.gallery.export.ExportStyle
import com.nikonlink.app.camera.gallery.export.ExportTemplates
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.camera.gallery.export.LutStore
import com.nikonlink.app.camera.gallery.export.WatermarkSpec
import com.nikonlink.app.camera.share.ShareDraft.ShareItem
import com.nikonlink.app.shared.common.AppSettings
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

internal enum class PublishQuality(val label: String, val edge: Int = 0, val quality: Int = 0) {
    SMALL("轻巧", 1440, 85),
    STANDARD("标准", PreviewShareExporter.PREVIEW_LONG_EDGE, 90),
    HIGH("高清", 3200, 95),
    LOSSLESS("无损裁剪"),
    ORIGINAL("原文件")
}

internal val ShareItem.editable: Boolean
    get() = format == CameraFileFormat.JPEG

internal val ShareItem.canRemux: Boolean
    get() = format == CameraFileFormat.VIDEO &&
        (fileName.endsWith(".mp4", true) || fileName.endsWith(".mov", true))

internal val ShareItem.formatLabel: String
    get() = fileName.substringAfterLast('.', "").uppercase().takeIf { it.length in 1..8 }
        ?: when (format) {
            CameraFileFormat.JPEG -> "图片"
            CameraFileFormat.VIDEO -> "视频"
            CameraFileFormat.RAW -> "RAW"
            CameraFileFormat.OTHER -> "文件"
        }

/** 位置按剩余可移动距离归一化，横竖图混排时各自按实际像素计算比例。 */
internal data class PublishCrop(
    val aspect: CropMath.Aspect = CropMath.Aspect.FREE,
    val portrait: Boolean = false,
    val x: Float = .5f,
    val y: Float = .5f,
    val width: Float = 1f,
    val height: Float = 1f,
    val turns: Int = 0,
    val angle: Int = 0
) {
    val degrees get() = turns * 90f + angle

    fun selection(w: Int, h: Int): CropMath.Rect {
        val bounds = if (portrait) CropMath.applyAspect(CropMath.FULL, aspect, h, w)
            else CropMath.applyAspect(CropMath.FULL, aspect, w, h)
        val rw = (if (portrait) bounds.height else bounds.width) * width
        val rh = (if (portrait) bounds.width else bounds.height) *
            (if (aspect == CropMath.Aspect.FREE) height else width)
        val left = (1 - rw) * x
        val top = (1 - rh) * y
        return CropMath.sanitize(CropMath.Rect(left, top, left + rw, top + rh))
    }

    /** CropRenderer 先旋转再裁。把校正前的构图映射到旋转后外接矩形，避开四角空白。 */
    fun renderRect(srcW: Int, srcH: Int, editing: Boolean): CropMath.Rect {
        val w = if (turns % 2 == 0) srcW else srcH
        val h = if (turns % 2 == 0) srcH else srcW
        val area = if (editing) CropMath.FULL else selection(w, h)
        if (angle == 0) return area
        val rad = Math.toRadians(abs(angle).toDouble())
        val rw = w * cos(rad) + h * sin(rad)
        val rh = h * cos(rad) + w * sin(rad)
        val scale = min(w / rw, h / rh)
        val sx = (w * scale / rw).toFloat()
        val sy = (h * scale / rh).toFloat()
        return CropMath.Rect(
            .5f + (area.left - .5f) * sx, .5f + (area.top - .5f) * sy,
            .5f + (area.right - .5f) * sx, .5f + (area.bottom - .5f) * sy
        )
    }
}

internal data class PublishEdits(
    val quality: PublishQuality = PublishQuality.STANDARD,
    val keepGps: Boolean = false,
    val fastStart: Boolean = false,
    val crop: PublishCrop = PublishCrop(),
    val options: ExportOptions = ExportOptions(),
    val lutEntry: LutLibrary.Entry? = null,
    val curveName: String? = null,
    val mark: WatermarkSpec = WatermarkSpec()
) {
    val original get() = quality == PublishQuality.ORIGINAL
    val lossless get() = quality == PublishQuality.LOSSLESS

    fun renderOptions(): ExportOptions = options.copy(
        watermark = mark.takeIf { it.hasContent && it.opacity > 0f },
        customLine = options.customLine?.takeIf { (options.template?.captionBand ?: 0f) > 0f }
    )

    fun persist(settings: AppSettings) {
        settings.shareKeepGps = keepGps
        settings.exportStyle = options.style.name
        settings.exportTemplateId = options.template?.id.orEmpty()
        settings.exportBrandLogoId = options.brandLogoId
        settings.exportLutId = lutEntry?.id
        settings.exportLutName = lutEntry?.name
        settings.exportLutStrength = (options.lutStrength * 100f + .5f).toInt()
        settings.exportNp3Name = curveName
        settings.exportNp3Curve = options.np3Curve?.joinToString(",")
        settings.exportNp3Strength = (options.np3Strength * 100f + .5f).toInt()
        settings.exportFilterId = options.filter?.id
        settings.exportFilterStrength = options.filterStrength
        settings.exportGrain = options.grain
        settings.exportGrainCoarseness = options.grainCoarseness
        settings.exportGrainHighlightShare = options.grainHighlightShare
        settings.exportWatermarkText = mark.text.orEmpty()
        settings.exportWatermarkAnchor = mark.anchor.name
        settings.exportWatermarkOpacity = (mark.opacity * 100f + .5f).toInt()
        settings.exportCropAspect = crop.aspect.takeUnless { crop.portrait || it == CropMath.Aspect.FREE }?.name.orEmpty()
        settings.exportStraighten = crop.angle
    }

    companion object {
        fun restore(settings: AppSettings, store: LutStore, entries: List<LutLibrary.Entry>): PublishEdits {
            val lutEntry = entries.find { it.id == settings.exportLutId }
            val lut = lutEntry?.let(store::loadLut)
            val curve = settings.exportNp3Curve?.split(',')?.takeIf { it.size == 256 }
                ?.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }
                ?.takeIf { it.size == 256 }?.toIntArray()
            val template = ExportTemplates.byId(settings.exportTemplateId)
            val style = ExportStyle.entries.find { it.name == settings.exportStyle }
            return PublishEdits(
                keepGps = settings.shareKeepGps,
                crop = PublishCrop(
                    aspect = CropMath.Aspect.entries.find { it.name == settings.exportCropAspect }
                        ?: CropMath.Aspect.FREE,
                    angle = settings.exportStraighten.coerceIn(-45, 45)
                ),
                options = ExportOptions(
                    style = if (template == null) style ?: ExportStyle.NONE else ExportStyle.NONE,
                    template = template,
                    brandLogoId = BrandLogos.validId(settings.exportBrandLogoId),
                    lut = lut,
                    lutStrength = settings.exportLutStrength.coerceIn(0, 100) / 100f,
                    np3Curve = curve,
                    np3Strength = settings.exportNp3Strength.coerceIn(0, 100) / 100f,
                    filter = CuratedFilters.byId(settings.exportFilterId),
                    filterStrength = settings.exportFilterStrength.coerceIn(0, 100),
                    grain = settings.exportGrain.coerceIn(0, 100),
                    grainCoarseness = settings.exportGrainCoarseness.coerceIn(1, 4),
                    grainHighlightShare = settings.exportGrainHighlightShare.coerceIn(0, 100)
                ),
                lutEntry = lutEntry.takeIf { lut != null },
                curveName = settings.exportNp3Name.takeIf { curve != null },
                mark = WatermarkSpec(
                    text = settings.exportWatermarkText,
                    anchor = WatermarkSpec.Anchor.entries.find { it.name == settings.exportWatermarkAnchor }
                        ?: WatermarkSpec.Anchor.BOTTOM_RIGHT,
                    opacity = settings.exportWatermarkOpacity.coerceIn(0, 100) / 100f
                )
            )
        }
    }
}
