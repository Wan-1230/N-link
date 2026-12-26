package com.nikonlink.app.camera.gallery

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.gallery.export.CropRenderer
import com.nikonlink.app.camera.gallery.export.CubeLut
import com.nikonlink.app.camera.gallery.export.ExportFrame
import com.nikonlink.app.camera.gallery.export.ExportStyle
import com.nikonlink.app.camera.gallery.export.ExportTemplates
import com.nikonlink.app.camera.gallery.export.FrameTemplate
import com.nikonlink.app.camera.gallery.export.GrainRenderer
import com.nikonlink.app.camera.gallery.export.LosslessCrop
import com.nikonlink.app.camera.gallery.export.LosslessCropPlan
import com.nikonlink.app.camera.gallery.export.Mp4Remux
import com.nikonlink.app.camera.gallery.export.Np3Curve
import com.nikonlink.app.camera.gallery.export.TemplateRenderer
import com.nikonlink.app.camera.gallery.export.WatermarkSpec
import com.nikonlink.app.shared.common.AppSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 分享导出器（PRD v0.2.0 主题 F / F4「分享预览副本」）
 *
 * 职责：把相机卡内 / 已归档的照片整理成可分享的 URI：
 * - 预览副本：下载原图到 cache → 重编码为长边 ≤ 2048 的 JPEG → 复制拍摄参数 EXIF
 *   （默认剥离 GPS，见 [AppSettings.shareKeepGps]）→ FileProvider URI。
 *   副本只落 cache 目录，不写 MediaStore、不覆盖原图、不进传输历史。
 * - 原图：已归档的直接用 MediaStore URI；未归档的下载到 cache 后走 FileProvider。
 */
@Singleton
class PreviewShareExporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val transferManager: TransferManager,
    private val settings: AppSettings
) {

    companion object {
        private const val TAG = "ShareExporter"

        /** 预览副本长边上限（微信发图不被二压的常用尺寸） */
        const val PREVIEW_LONG_EDGE = 2048
        private const val PREVIEW_JPEG_QUALITY = 90
        private const val SHARE_SUB_DIR = "share"

        /**
         * 复制到副本的拍摄参数 EXIF 白名单（重新编码后位图不携带 EXIF，需显式回写）。
         * GPS 系列标签一律不在名单内：默认剥离位置信息的实现就是「不复制它们」；
         * 用户开启「分享保留 GPS」时补写坐标两项。
         */
        private val EXIF_COPY_TAGS = arrayOf(
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_LENS_MODEL,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_IMAGE_WIDTH,
            ExifInterface.TAG_IMAGE_LENGTH,
            ExifInterface.TAG_ORIENTATION
        )

        /**
         * FR-62：无损分支下，默认要删掉的 GPS 字段（无损拷贝会把源图 EXIF 连同 GPS 一起带过来，
         * 而分享副本的默认策略是剥离位置信息 —— 必须显式清除才与重编码分支同一口径）。
         */
        private val GPS_TAGS = arrayOf(
            ExifInterface.TAG_GPS_VERSION_ID,
            ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LATITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE,
            ExifInterface.TAG_GPS_TIMESTAMP,
            ExifInterface.TAG_GPS_SATELLITES,
            ExifInterface.TAG_GPS_STATUS,
            ExifInterface.TAG_GPS_MEASURE_MODE,
            ExifInterface.TAG_GPS_DOP,
            ExifInterface.TAG_GPS_SPEED_REF,
            ExifInterface.TAG_GPS_SPEED,
            ExifInterface.TAG_GPS_TRACK_REF,
            ExifInterface.TAG_GPS_TRACK,
            ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
            ExifInterface.TAG_GPS_IMG_DIRECTION,
            ExifInterface.TAG_GPS_MAP_DATUM,
            ExifInterface.TAG_GPS_DEST_LATITUDE_REF,
            ExifInterface.TAG_GPS_DEST_LATITUDE,
            ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
            ExifInterface.TAG_GPS_DEST_LONGITUDE,
            ExifInterface.TAG_GPS_DEST_BEARING_REF,
            ExifInterface.TAG_GPS_DEST_BEARING,
            ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
            ExifInterface.TAG_GPS_DEST_DISTANCE,
            ExifInterface.TAG_GPS_PROCESSING_METHOD,
            ExifInterface.TAG_GPS_AREA_INFORMATION,
            ExifInterface.TAG_GPS_DATESTAMP,
            ExifInterface.TAG_GPS_DIFFERENTIAL,
            ExifInterface.TAG_GPS_H_POSITIONING_ERROR
        )
    }

    /**
     * 出片选项（PRD v4.0 FR-50/51 / v4.1 FR-60~63/76）：全部新增项默认空/0，
     * 只填 [style]/[lut] 时与 v3.5.0 行为一致；全空时 [isPlain] 为真 → 走原有路径逐字节一致。
     * 流水线顺序：LUT（含强度）→ 颗粒 → 模板（模板自带文字 + 自定义水印）→ 旧版式（仅未选模板时）。
     */
    data class ExportOptions(
        val style: ExportStyle = ExportStyle.NONE,
        val lut: CubeLut? = null,
        /** FR-60：LUT 强度 0..1（0 = 旁路；默认 1 = 全量） */
        val lutStrength: Float = 1f,
        /** FR-61：自产相框模板（非空时优先于 [style]，且忽略 NONE） */
        val template: FrameTemplate? = null,
        /** FR-61：自定义水印（文字/图片/九宫格/透明度） */
        val watermark: WatermarkSpec? = null,
        /** FR-61：模板文字区追加的自定义行（如日期/签名） */
        val customLine: String? = null,
        /** FR-63：颗粒强度 0..100（0 = 关） */
        val grain: Int = 0,
        /** FR-63：颗粒粗度 1..4（1 = 逐像素，4 = 4×4 一块；默认 1 与旧行为一致） */
        val grainCoarseness: Int = 1,
        /** FR-63：亮部颗粒权重 0..100（默认 35：暗部重、亮部轻） */
        val grainHighlightShare: Int = GrainRenderer.DEFAULT_HIGHLIGHT_SHARE,
        /** FR-62：裁剪矩形（归一化，null = 不裁） */
        val crop: CropMath.Rect? = null,
        /** FR-62：直线校正角度（度；0 = 不校正） */
        val straighten: Float = 0f,
        /** FR-62：裁剪比例（null = 不裁）；由导出侧按源图实际尺寸换算成矩形 */
        val cropAspect: CropMath.Aspect? = null,
        /** FR-64a：NP3 优化校准曲线（256 点；null = 不用） */
        val np3Curve: IntArray? = null,
        /** FR-64a：NP3 曲线强度 0..1（与 LUT 共用强度口径） */
        val np3Strength: Float = 1f
    ) {
        val isPlain: Boolean get() =
            style == ExportStyle.NONE && lut == null &&
                template == null && watermark == null && customLine.isNullOrBlank() &&
                grain <= 0 && crop == null && straighten == 0f && cropAspect == null &&
                np3Curve == null
    }

    /** 源图位置信息三态（PRD FR-08b）：已有 / 缺失 / 读不出。 */
    enum class GpsPresence { EXISTING, MISSING, UNREADABLE }

    /** 单张预览副本：文件 + 源图位置状态（用于分享页汇总提示）。 */
    data class PreviewCopy(val file: File, val gps: GpsPresence)

    /** 批量导出结果：uris 可直接进分享面板；skipped/failed 供 UI 汇总提示 */
    data class ExportResult(
        val uris: List<Uri>,
        val skipped: List<String>,
        val failed: List<String>,
        /** 源图没有 GPS 的文件（不阻断导出，只在分享页提示） */
        val gpsMissing: List<String> = emptyList(),
        /** 有 GPS 标签但解析不出的文件（EXIF 异常，同样只提示） */
        val gpsUnreadable: List<String> = emptyList()
    ) {
        val isSuccess: Boolean get() = uris.isNotEmpty()
    }

    /** 该文件能否生成预览副本：JPEG 可重编码；RAW 依赖预览通道（本版未实现）→ 置灰说明 */
    fun supportsPreviewCopy(file: CameraFile): Boolean = file.format == CameraFileFormat.JPEG

    /**
     * 批量导出预览副本。逐张串行（内存可控），进度回调 (已完成, 总数)。
     * RAW/视频调用方应先行过滤（[supportsPreviewCopy]），漏进来的记入 skipped。
     */
    suspend fun export(
        files: List<CameraFile>,
        options: ExportOptions = ExportOptions(),
        onProgress: (Int, Int) -> Unit
    ): ExportResult {
        val uris = mutableListOf<Uri>()
        val skipped = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val gpsMissing = mutableListOf<String>()
        val gpsUnreadable = mutableListOf<String>()
        val shareDir = File(context.cacheDir, SHARE_SUB_DIR).apply { mkdirs() }

        withContext(Dispatchers.IO) {
            files.forEachIndexed { index, file ->
                runCatching {
                    if (!supportsPreviewCopy(file)) {
                        skipped.add(file.fileName)
                        return@runCatching
                    }
                    val source = downloadToCache(file, shareDir)
                        ?: throw IllegalStateException("下载原图到缓存失败")
                    val copy = buildPreviewCopy(source, file.fileName, shareDir, options)
                        ?: throw IllegalStateException("副本生成失败")
                    uris.add(fileProviderUri(copy.file))
                    when (copy.gps) {
                        GpsPresence.MISSING -> gpsMissing.add(file.fileName)
                        GpsPresence.UNREADABLE -> gpsUnreadable.add(file.fileName)
                        GpsPresence.EXISTING -> Unit
                    }
                    source.takeIf { it !== copy.file }?.delete()
                }.onFailure { e ->
                    Timber.tag(TAG).w(e, "Preview copy failed: ${file.fileName}")
                    failed.add(file.fileName)
                }
                onProgress(index + 1, files.size)
            }
        }
        return ExportResult(uris, skipped, failed, gpsMissing, gpsUnreadable)
    }

    /**
     * 从本地 URI 批量生成预览副本（独立分享页用）。
     *
     * 与 [export] 的区别只在来源：这里已经是 content:// / file://（本地照片或已下载的相机原图），
     * 不需要再走相机下载。重新编码与 EXIF 策略完全一致，避免两条分享路径产出不同画质/隐私口径。
     */
    suspend fun exportPreviewFromUris(
        items: List<Pair<Uri, String>>,
        options: ExportOptions = ExportOptions(),
        onProgress: (Int, Int) -> Unit
    ): ExportResult {
        val uris = mutableListOf<Uri>()
        val skipped = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val gpsMissing = mutableListOf<String>()
        val gpsUnreadable = mutableListOf<String>()
        val shareDir = File(context.cacheDir, SHARE_SUB_DIR).apply { mkdirs() }

        withContext(Dispatchers.IO) {
            items.forEachIndexed { index, (uri, displayName) ->
                runCatching {
                    val safeName = displayName.substringAfterLast('/').ifBlank { "image.jpg" }
                    val source = File(shareDir, "src_${System.nanoTime()}_$safeName")
                    val input = if (uri.scheme == "file") {
                        uri.path?.let { File(it).inputStream() }
                    } else {
                        context.contentResolver.openInputStream(uri)
                    }
                    val copied = input?.use { stream ->
                        source.outputStream().use { output -> stream.copyTo(output) }
                    } != null
                    if (!copied || source.length() == 0L) {
                        source.delete()
                        throw IllegalStateException("读取本地图片失败")
                    }
                    val copy = buildPreviewCopy(source, safeName, shareDir, options)
                        ?: throw IllegalStateException("副本生成失败")
                    source.delete()
                    uris.add(fileProviderUri(copy.file))
                    when (copy.gps) {
                        GpsPresence.MISSING -> gpsMissing.add(displayName)
                        GpsPresence.UNREADABLE -> gpsUnreadable.add(displayName)
                        GpsPresence.EXISTING -> Unit
                    }
                }.onFailure { e ->
                    Timber.tag(TAG).w(e, "Preview copy from URI failed: $displayName")
                    failed.add(displayName)
                }
                onProgress(index + 1, items.size)
            }
        }
        return ExportResult(uris, skipped, failed, gpsMissing, gpsUnreadable)
    }

    /**
     * 导出原图分享 URI：已归档的用 MediaStore content URI；未归档的下载到 cache 走 FileProvider。
     * 返回 null 表示不可分享（相机未连接 / 下载失败）。
     */
    suspend fun exportOriginalUri(file: CameraFile, archivedPath: String?): Uri? {
        archivedPath?.let { return normalizeLocalUri(it) }
        val shareDir = File(context.cacheDir, SHARE_SUB_DIR).apply { mkdirs() }
        return withContext(Dispatchers.IO) {
            val source = downloadToCache(file, shareDir) ?: return@withContext null
            fileProviderUri(source)
        }
    }

    /**
     * 把传输历史里的 localPath 变成可跨应用授权的 URI。
     * 历史数据正常是 content://；旧记录/手工路径可能是裸路径或 file://，
     * 后者不能直接进 Intent（Android 7+ 会抛 FileUriExposedException），
     * 所以复制进 cache/share 再用 FileProvider 借出。
     */
    private suspend fun normalizeLocalUri(path: String): Uri = withContext(Dispatchers.IO) {
        when {
            path.startsWith("content://") -> Uri.parse(path)
            else -> {
                val file = when {
                    path.startsWith("file://") -> File(Uri.parse(path).path ?: return@withContext Uri.parse(path))
                    else -> File(path)
                }
                if (!file.isFile) return@withContext Uri.parse(path)
                val shareDir = File(context.cacheDir, SHARE_SUB_DIR).apply { mkdirs() }
                val copy = File(shareDir, "orig_${System.nanoTime()}_${file.name}")
                runCatching { file.inputStream().use { i -> copy.outputStream().use { o -> i.copyTo(o) } } }
                    .getOrElse { return@withContext Uri.parse(path) }
                fileProviderUri(copy)
            }
        }
    }

    /** 下载原图到 cache（不写 MediaStore、不进传输历史） */
    private suspend fun downloadToCache(file: CameraFile, shareDir: File): File? {
        val target = File(shareDir, "raw_${file.handle}_${file.fileName}")
        if (target.isFile && target.length() >= file.size && file.size > 0) return target
        val ok = transferManager.downloadPhotoToCache(file, target)
        return if (ok) target else {
            target.delete()
            null
        }
    }

    /**
     * 重编码预览副本：解码 → 采样缩放 → 长边 ≤ 2048 → JPEG 90 → 回写参数 EXIF（默认无 GPS）。
     */
    private fun buildPreviewCopy(
        source: File,
        displayName: String,
        shareDir: File,
        options: ExportOptions
    ): PreviewCopy? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val baseName = displayName.substringAfterLast('/').substringBeforeLast('.')
            .ifBlank { "image" }
        var output = File(shareDir, "${baseName}_preview.jpg")
        if (output.exists()) {
            // 同名不同目录的本地照片会撞名；不区分就会让两个 URI 指向同一张图
            output = File(shareDir, "${baseName}_${System.nanoTime()}_preview.jpg")
        }

        // FR-62：纯几何（裁剪 / 90° 整数倍校正）且 16 像素对齐 + 全部选项只是几何时，
        // 优先走 DCT 系数域的无损路径（libjpeg-turbo transupp，jpegtran 语义）：
        // 不解码、不重编码，量化表 / Huffman 表 / EXIF / ICC / XMP 原样保留。
        // 这条路径不缩放到 2048 —— 缩放必然重编码，「无损」就没了。
        // 任何一步失败（原生不可用、未对齐、非 90° 倍数、plan 为 null）都落回下面既有的重编码路径。
        tryLosslessGeometry(source, output, options, bounds.outWidth, bounds.outHeight)?.let {
            return it
        }

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= PREVIEW_LONG_EDGE) {
            sample *= 2
        }
        val bitmap = BitmapFactory.decodeFile(
            source.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null

        val scaled = downscale(bitmap)
        if (scaled !== bitmap) bitmap.recycle()

        // 出片：LUT → 版式。任一步失败都回退到上一步的位图，不让整次导出失败。
        val styled = applyStyle(scaled, options, source)
        if (styled !== scaled) scaled.recycle()

        val keptGps = settings.shareKeepGps
        val ok = output.outputStream().use { out ->
            styled.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, out)
        } && output.length() > 0
        styled.recycle()
        val gps = if (ok) copyExif(source, output, keptGps) else GpsPresence.UNREADABLE
        if (!ok) output.delete()
        return if (ok) PreviewCopy(output, gps) else null
    }

    /** 只有「几何」选项（裁剪 / 直线校正）才可能无损；任何色彩 / 版式 / 颗粒 / NP3 都必须重编码。 */
    private fun geometryOnly(options: ExportOptions): Boolean =
        options.style == ExportStyle.NONE && options.lut == null &&
            options.template == null && options.watermark == null &&
            options.customLine.isNullOrBlank() && options.grain <= 0 &&
            options.np3Curve == null

    /**
     * FR-62 无损分支：对源 JPEG 做 DCT 域裁剪（+ 可选 90° 倍数转置），输出直接就是 `output`。
     * 返回 null = 不可走无损（调用方继续走重编码路径）。
     */
    private fun tryLosslessGeometry(
        source: File,
        output: File,
        options: ExportOptions,
        srcW: Int,
        srcH: Int
    ): PreviewCopy? {
        if (!LosslessCrop.available || !geometryOnly(options)) return null
        val rect = options.crop
            ?: options.cropAspect?.let { CropMath.applyAspect(CropMath.FULL, it, srcW, srcH) }
        if (rect == null && options.straighten == 0f) return null
        val plan = LosslessCropPlan.plan(rect, options.straighten, srcW, srcH) ?: return null
        if (!LosslessCrop.crop(source, output, plan.x, plan.y, plan.w, plan.h, plan.rotate)) {
            output.delete()
            return null
        }
        val gps = finalizeLosslessExif(source, output, settings.shareKeepGps, plan.w, plan.h)
        Timber.tag(TAG).i(
            "Lossless crop: %dx%d -> %dx%d rotate=%d",
            srcW, srcH, plan.w, plan.h, plan.rotate
        )
        return PreviewCopy(output, gps)
    }

    /**
     * 无损分支的 EXIF 收尾：附加段已随 DCT 系数整段拷贝（含 GPS）。
     * 这里只做两件必须的事：
     * 1. 尺寸重算（EXIF ImageWidth / ImageLength / PixelXDimension / PixelYDimension 改新尺寸）；
     * 2. 遵守「分享副本默认剥离 GPS」——未开启 shareKeepGps 时删掉 GPS 字段。
     *
     * 用 ExifInterface 的 saveAttributes 写回；它按 marker 原样拷贝图像数据，只重写 EXIF APP1 段，
     * 不重编码 JPEG（已实测 DQT/DHT 不变）。
     */
    private fun finalizeLosslessExif(
        source: File,
        target: File,
        keepGps: Boolean,
        newW: Int,
        newH: Int
    ): GpsPresence {
        return runCatching {
            val src = source.inputStream().use { ExifInterface(it) }
            val hasLat = src.getAttribute(ExifInterface.TAG_GPS_LATITUDE) != null
            val hasLon = src.getAttribute(ExifInterface.TAG_GPS_LONGITUDE) != null
            val latLong = src.latLong
            val presence = GpsMarker.classify(hasLat, hasLon, latLong != null)

            val dst = ExifInterface(target.absolutePath)
            dst.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, newW.toString())
            dst.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, newH.toString())
            dst.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, newW.toString())
            dst.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, newH.toString())
            if (!keepGps) {
                GPS_TAGS.forEach { dst.setAttribute(it, null) }
            }
            dst.saveAttributes()
            presence
        }.onFailure { e ->
            Timber.tag(TAG).w(e, "Lossless EXIF finalize failed for ${source.name}")
        }.getOrDefault(GpsPresence.UNREADABLE)
    }

    /**
     * 应用出片选项：LUT（含强度）→ 颗粒 → 模板/自定义水印 → 旧版式。
     * 每一步都 runCatching —— 用户导入的 .cube 可能损坏、EXIF 可能读不出、
     * 水印图可能被删，这些都不该让「分享」整单失败（回退到上一步）。
     */
    private fun applyStyle(src: Bitmap, options: ExportOptions, sourceFile: File): Bitmap {
        if (options.isPlain) return src
        var current = src

        // FR-62：先裁剪/校正（几何变换在色彩处理之前，避免对已裁掉的像素做无用着色）。
        // 比例在这里按**源图真实尺寸**换算——选项里只带"比例意图"，避免上层需要先知道尺寸。
        val rect = options.crop ?: options.cropAspect?.let {
            CropMath.applyAspect(CropMath.FULL, it, current.width, current.height)
        }
        if (rect != null || options.straighten != 0f) {
            val cropped = runCatching {
                CropRenderer.apply(current, rect ?: CropMath.FULL, options.straighten).bitmap
            }.getOrNull()
            if (cropped != null && cropped !== current) {
                current.recycle()
                current = cropped
            }
        }

        // FR-64a：NP3 曲线（只改影调，不改色彩矩阵）；放在 LUT 之后、颗粒之前
        options.np3Curve?.takeIf { it.size == 256 }?.let { curve ->
            val mapped = runCatching { Np3Curve.apply(current, curve, options.np3Strength) }.getOrNull()
            if (mapped != null && mapped !== current) {
                current.recycle()
                current = mapped
            }
        }

        options.lut?.let { lut ->
            val filtered = runCatching { lut.apply(current, options.lutStrength) }.getOrNull()
            if (filtered != null && filtered !== current) {
                current.recycle()
                current = filtered
            }
        }

        if (options.grain > 0) {
            val grained = runCatching {
                GrainRenderer.apply(
                    current, options.grain,
                    coarseness = options.grainCoarseness,
                    highlightShare = options.grainHighlightShare
                )
            }.getOrNull()
            if (grained != null && grained !== current) {
                current.recycle()
                current = grained
            }
        }

        val tpl = options.template
        if (tpl != null) {
            val framed = runCatching {
                TemplateRenderer.apply(
                    current, tpl,
                    TemplateRenderer.Context(
                        exif = ExportFrame.readExif(sourceFile),
                        customLine = options.customLine,
                        extraWatermark = options.watermark
                    )
                )
            }.getOrNull()
            if (framed != null && framed !== current) {
                current.recycle()
                current = framed
            }
        } else {
            if (options.style != ExportStyle.NONE) {
                val framed = runCatching {
                    ExportFrame.apply(current, options.style, ExportFrame.readExif(sourceFile))
                }.getOrNull()
                if (framed != null && framed !== current) {
                    current.recycle()
                    current = framed
                }
            }
            // 无模板但有自定义水印：叠到已有位图上（新图，不回收源）
            options.watermark?.takeIf { it.hasContent }?.let { wm ->
                val marked = runCatching {
                    val out = current.copy(Bitmap.Config.ARGB_8888, true)
                    val c = android.graphics.Canvas(out)
                    com.nikonlink.app.camera.gallery.export.WatermarkRenderer.applyToCanvas(
                        c, wm, 0, 0, out.width, out.height
                    )
                    out
                }.getOrNull()
                if (marked != null) {
                    current.recycle()
                    current = marked
                }
            }
        }
        return current
    }

    private fun downscale(bitmap: Bitmap): Bitmap {
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge <= PREVIEW_LONG_EDGE) return bitmap
        val scale = PREVIEW_LONG_EDGE.toFloat() / longEdge
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    /**
     * 拍摄参数 EXIF 回写到副本文件（文件路径构造才支持 saveAttributes）；
     * GPS 仅在用户显式开启「分享保留 GPS」时保留，默认剥离。
     */
    private fun copyExif(source: File, target: File, keepGps: Boolean): GpsPresence {
        return runCatching {
            val src = source.inputStream().use { ExifInterface(it) }
            val dst = ExifInterface(target.absolutePath)
            EXIF_COPY_TAGS.forEach { tag ->
                src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
            }
            val hasLat = src.getAttribute(ExifInterface.TAG_GPS_LATITUDE) != null
            val hasLon = src.getAttribute(ExifInterface.TAG_GPS_LONGITUDE) != null
            val latLong = src.latLong
            // 先读源图状态，再决定是否写入：关闭「分享保留 GPS」不影响三态统计
            val presence = GpsMarker.classify(hasLat, hasLon, latLong != null)
            if (keepGps) {
                latLong?.let { (lat, lon) -> dst.setLatLong(lat, lon) }
            }
            dst.saveAttributes()
            presence
        }.onFailure { e ->
            Timber.tag(TAG).w(e, "EXIF copy failed for ${source.name}")
        }.getOrDefault(GpsPresence.UNREADABLE)
    }

    private fun fileProviderUri(file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    /**
     * FR-77：把一个视频文件重封装为「moov 前置」的版本，返回可直接分享的 URI。
     *
     * 用途：相机/手机录的 MOV/MP4 常把 `moov` 放在文件尾（边写边录的必然结果），
     * 微信、部分播放器、网页播放器都要求 moov 在前才能边下边播。重封装不转码，
     * 只把 moov 搬前面并重算 chunk 偏移 —— 画质零损失、元数据全保留。
     *
     * @return 成功返回新文件 URI；不可重封装（非 MP4 / 分片 / 已 faststart）返回 null，
     *         调用方据此回退到原文件（**不是失败**，只是没必要重封装）
     */
    suspend fun remuxVideoForShare(uri: Uri, displayName: String): Uri? = withContext(Dispatchers.IO) {
        val shareDir = File(context.cacheDir, SHARE_SUB_DIR).apply { mkdirs() }
        val src = File(shareDir, "vsrc_${System.nanoTime()}_${displayName.substringAfterLast('/')}")
        val input = if (uri.scheme == "file") {
            uri.path?.let { File(it).inputStream() }
        } else {
            context.contentResolver.openInputStream(uri)
        }
        val copied = runCatching {
            input?.use { stream -> src.outputStream().use { out -> stream.copyTo(out) } }
        }.getOrNull() != null
        if (!copied || src.length() == 0L) {
            src.delete()
            return@withContext null
        }
        val base = displayName.substringAfterLast('/').substringBeforeLast('.')
            .ifBlank { "video" }
        val dst = File(shareDir, "${base}_fs_${System.nanoTime()}.mp4")
        val out = runCatching {
            val r = Mp4Remux.remux(src, dst, fastStart = true)
            if (r.fastStartApplied) fileProviderUri(dst) else null
        }.onFailure { e ->
            // 不可重封装是正常情况（已 faststart / 非 mp4），只记日志不打扰用户
            Timber.tag(TAG).i("Remux skipped: ${e.message}")
        }.getOrNull()
        src.delete()
        if (out == null) dst.delete()
        out
    }
}
