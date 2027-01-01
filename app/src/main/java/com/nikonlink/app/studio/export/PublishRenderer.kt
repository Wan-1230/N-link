package com.nikonlink.app.studio

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import androidx.exifinterface.media.ExifInterface
import com.nikonlink.app.camera.gallery.GpsMarker
import com.nikonlink.app.camera.gallery.PreviewShareExporter.ExportOptions
import com.nikonlink.app.camera.gallery.PreviewShareExporter.GpsPresence
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.gallery.export.CropRenderer
import com.nikonlink.app.camera.gallery.export.CuratedFilterRenderer
import com.nikonlink.app.camera.gallery.export.ExportFrame
import com.nikonlink.app.camera.gallery.export.ExportStyle
import com.nikonlink.app.camera.gallery.export.GrainRenderer
import com.nikonlink.app.camera.gallery.export.LosslessCrop
import com.nikonlink.app.camera.gallery.export.LosslessCropPlan
import com.nikonlink.app.camera.gallery.export.Np3Curve
import com.nikonlink.app.camera.gallery.export.TemplateRenderer
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal class PublishFailure(message: String) : Exception(message)

internal data class PublishPhoto(
    val bitmap: Bitmap,
    val exif: ExportFrame.ExifSummary,
    val gps: GpsPresence?,
    val thumbnail: Boolean = false
)

internal object PublishRenderer {
    fun decode(source: ImageDecoder.Source, edge: Int) = ExportFrame.decode(source, edge)

    fun gps(file: File): GpsPresence = runCatching {
        val exif = ExifInterface(file)
        GpsMarker.classify(
            exif.hasAttribute(ExifInterface.TAG_GPS_LATITUDE),
            exif.hasAttribute(ExifInterface.TAG_GPS_LONGITUDE),
            exif.latLong != null
        )
    }.getOrDefault(GpsPresence.UNREADABLE)

    /** 两条路径都以已按 EXIF 转正的图为输入。只回收本轮独占的中间图。 */
    fun render(photo: PublishPhoto, edits: PublishEdits, resources: Resources, cropping: Boolean = false): Bitmap {
        val src = photo.bitmap
        if (edits.original) return src
        val crop = edits.crop
        val rect = crop.renderRect(src.width, src.height, cropping)
        val opts = edits.renderOptions()
        var image = src
        fun replace(next: Bitmap) {
            if (image !== src && image !== next) image.recycle()
            image = next
        }

        if (rect != CropMath.FULL || crop.degrees != 0f) {
            replace(CropRenderer.apply(src, rect, crop.degrees).bitmap)
            // 服务在分配失败时会返回上一步位图，不能把未裁掉的区域带到成片里。
            val angle = Math.toRadians(crop.degrees.toDouble())
            val c = abs(cos(angle))
            val s = abs(sin(angle))
            val expected = CropMath.toPixels(
                rect, (src.width * c + src.height * s).roundToInt(),
                (src.width * s + src.height * c).roundToInt()
            )
            if (image === src && crop.degrees != 0f ||
                abs(image.width - expected[2]) > 1 || abs(image.height - expected[3]) > 1) {
                throw PublishFailure("裁剪或旋转失败，请减小输出尺寸")
            }
        }
        if (cropping || edits.lossless) return image
        if (opts.filter != null || opts.np3Curve != null || opts.lut != null || opts.grain > 0) {
            if (image === src || !image.isMutable) replace(image.copy(Bitmap.Config.ARGB_8888, true))
            applyColor(image, opts)
        }
        if (opts.template != null || opts.style != ExportStyle.NONE || opts.watermark != null || opts.brandLogoId.isNotEmpty()) {
            replace(TemplateRenderer.compose(image, resources, opts, photo.exif))
        }
        return image
    }

    // 每条 96 行，恰好兼容 1~4 像素颗粒。避免在大图上同时分配多份整幅像素数组。
    private fun applyColor(image: Bitmap, options: ExportOptions) {
        val width = image.width
        val height = image.height
        for (top in 0 until height step 96) {
            val rows = minOf(96, height - top)
            var pixels = IntArray(width * rows)
            image.getPixels(pixels, 0, width, 0, top, width, rows)
            options.filter?.let { pixels = CuratedFilterRenderer.applyToPixels(pixels, it, options.filterStrength) }
            options.np3Curve?.let { pixels = Np3Curve.applyToPixels(pixels, it, options.np3Strength) }
            options.lut?.let { pixels = it.applyPixels(pixels, options.lutStrength) }
            if (options.grain > 0) {
                pixels = GrainRenderer.applyToPixels(
                    pixels, width, rows, options.grain,
                    seed = width * 31 + height * 17 + top + 0x4E4C,
                    coarseness = options.grainCoarseness, highlightShare = options.grainHighlightShare
                )
            }
            image.setPixels(pixels, 0, width, 0, top, width, rows)
        }
    }

    fun write(source: File, target: File, edits: PublishEdits, resources: Resources): GpsPresence {
        val exif = runCatching { ExifInterface(source) }.getOrNull()
        val presence = gps(source)
        if (edits.lossless) {
            lossless(source, target, edits.crop, exif)
        } else {
            val bitmap = decode(ImageDecoder.createSource(source), edits.quality.edge)
            try {
                val photo = PublishPhoto(bitmap, ExportFrame.readExif(source), presence)
                val result = render(photo, edits, resources)
                try {
                    val success = target.outputStream().buffered().use {
                        result.compress(Bitmap.CompressFormat.JPEG, edits.quality.quality, it)
                    }
                    if (!success) throw PublishFailure("JPEG 编码失败")
                } finally {
                    if (result !== bitmap) result.recycle()
                }
            } finally {
                bitmap.recycle()
            }
        }

        if (exif != null) {
            val output = ExifInterface(target)
            for (tag in shootingTags) {
                exif.getAttribute(tag)?.let { output.setAttribute(tag, it) }
            }
            if (edits.keepGps) exif.latLong?.let { output.setLatLong(it[0], it[1]) }
            output.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            output.saveAttributes()
        }
        if (!edits.keepGps && gps(target) != GpsPresence.MISSING) {
            throw PublishFailure("未能确认已移除位置，已停止输出")
        }
        return presence
    }

    private val shootingTags = arrayOf(
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH
    )

    private fun lossless(source: File, target: File, crop: PublishCrop, exif: ExifInterface?) {
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, info)
        if (info.outMimeType != "image/jpeg" || exif == null || exif.isFlipped || crop.angle != 0) {
            throw PublishFailure("无损裁剪仅支持未镜像的 JPEG 和整 90° 旋转，可改选高清")
        }
        val rotation = (exif.rotationDegrees + crop.turns * 90) % 360
        val swap = rotation % 180 != 0
        val w = if (swap) info.outHeight else info.outWidth
        val h = if (swap) info.outWidth else info.outHeight
        val pixels = CropMath.toPixels(crop.selection(w, h), w, h)
        // 将选区向内收至完整的 JPEG 块，避免带回取景框以外的内容。
        val left = (pixels[0] + 15) / 16 * 16
        val top = (pixels[1] + 15) / 16 * 16
        val right = (pixels[0] + pixels[2]) / 16 * 16
        val bottom = (pixels[1] + pixels[3]) / 16 * 16
        if (right <= left || bottom <= top) throw PublishFailure("无损裁剪区域太小")
        val rect = CropMath.Rect(left.toFloat() / w, top.toFloat() / h, right.toFloat() / w, bottom.toFloat() / h)
        val plan = LosslessCropPlan.plan(rect, rotation.toFloat(), info.outWidth, info.outHeight)
            ?: throw PublishFailure("选区无法对齐 JPEG 块，请改选高清")
        val raw = File.createTempFile("crop_", ".jpg", target.parentFile)
        try {
            if (!LosslessCrop.crop(source, raw, plan.x, plan.y, plan.w, plan.h, plan.rotate)) {
                throw PublishFailure("无损裁剪失败，请改选高清")
            }
            stripMetadata(raw, target)
            BitmapFactory.decodeFile(target.path, info)
            if (info.outWidth != plan.w || info.outHeight != plan.h) {
                throw PublishFailure("裁剪后尺寸不符，请改选高清")
            }
        } finally {
            raw.delete()
        }
    }

    // 原生裁剪会复制 APP 段，内含原图缩略图、XMP 和 GPS。只对本地编码器输出做清理，
    // 保留 ICC/Adobe 色彩信息与压缩数据，再由上层按拍摄参数白名单写入 EXIF。
    private fun stripMetadata(raw: File, target: File) {
        DataInputStream(raw.inputStream().buffered()).use { input ->
            DataOutputStream(target.outputStream().buffered()).use { out ->
                require(input.readUnsignedShort() == 0xffd8)
                out.writeShort(0xffd8)
                while (true) {
                    val marker = input.readUnsignedShort()
                    require(marker in 0xffc0..0xfffe)
                    if (marker == 0xffda) {
                        out.writeShort(marker)
                        input.copyTo(out)
                        break
                    }
                    val length = input.readUnsignedShort()
                    require(length >= 2)
                    val data = ByteArray(length - 2)
                    input.readFully(data)
                    val icc = marker == 0xffe2 && data.size >= 12 &&
                        String(data, 0, 12, Charsets.US_ASCII) == "ICC_PROFILE\u0000"
                    val adobe = marker == 0xffee && data.size == 12 &&
                        String(data, 0, 5, Charsets.US_ASCII) == "Adobe"
                    if (marker == 0xfffe || marker in 0xffe0..0xffef && !icc && !adobe) continue
                    out.writeShort(marker)
                    out.writeShort(length)
                    out.write(data)
                }
            }
        }
    }
}
