package com.nikonlink.app.studio

import com.google.gson.Gson
import com.nikonlink.app.camera.gallery.CameraFile
import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.PreviewShareExporter.ExportOptions
import com.nikonlink.app.camera.gallery.export.BrandLogos
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import com.nikonlink.app.camera.gallery.export.ExportStyle
import com.nikonlink.app.camera.gallery.export.ExportTemplates
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.camera.gallery.export.LutStore
import com.nikonlink.app.camera.gallery.export.WatermarkSpec
import com.nikonlink.app.camera.share.ShareDraft
import java.io.File

/**
 * 为单张照片生成稳定身份键，用于双层编辑历史的持久化与恢复：
 * - 相机照片：按句柄与文件名绑定；
 * - 本地照片：优先按持久化 URI 绑定，确保跨 Tab / 重启应用后都能准确命中该照片。
 */
internal fun photoEditKey(item: ShareDraft.ShareItem): String = when {
    item.cameraFile != null -> "camera:${item.cameraFile.handle}:${item.fileName}"
    !item.localUri.isNullOrBlank() -> "local:${item.localUri}"
    else -> "file:${item.fileName}:${item.size}"
}

/**
 * 第一层编辑历史（单张照片级）：内存中维护该照片的撤销 / 重做时间线。
 */
internal class PhotoUndoTimeline(
    initial: PublishEdits,
    private val maxSteps: Int = 30,
) {
    private val snapshots = mutableListOf(initial)
    private var cursor = 0

    val current: PublishEdits get() = snapshots[cursor]
    val canUndo: Boolean get() = cursor > 0
    val canRedo: Boolean get() = cursor < snapshots.lastIndex
    val stepIndex: Int get() = cursor + 1
    val stepCount: Int get() = snapshots.size

    fun push(next: PublishEdits): Boolean {
        if (next == snapshots[cursor]) return false
        while (snapshots.lastIndex > cursor) {
            snapshots.removeAt(snapshots.lastIndex)
        }
        snapshots.add(next)
        if (snapshots.size > maxSteps) {
            snapshots.removeAt(0)
        }
        cursor = snapshots.lastIndex
        return true
    }

    fun undo(): PublishEdits? {
        if (!canUndo) return null
        cursor--
        return snapshots[cursor]
    }

    fun redo(): PublishEdits? {
        if (!canRedo) return null
        cursor++
        return snapshots[cursor]
    }
}

/**
 * 单张照片的可持久化完整调色/出片参数快照（Layer 1 落盘载体）。
 */
internal data class SavedPhotoRecipe(
    val qualityName: String = PublishQuality.STANDARD.name,
    val keepGps: Boolean = false,
    val fastStart: Boolean = false,
    val cropAspect: String = CropMath.Aspect.FREE.name,
    val cropPortrait: Boolean = false,
    val cropX: Float = 0.5f,
    val cropY: Float = 0.5f,
    val cropWidth: Float = 1f,
    val cropHeight: Float = 1f,
    val cropTurns: Int = 0,
    val cropAngle: Int = 0,
    val styleName: String = ExportStyle.NONE.name,
    val templateId: String = "",
    val brandLogoId: String? = null,
    val customLine: String? = null,
    val lutId: String? = null,
    val lutStrengthPct: Int = 100,
    val np3Name: String? = null,
    val np3CurveCsv: String? = null,
    val np3StrengthPct: Int = 100,
    val filterId: String? = null,
    val filterStrength: Int = 100,
    val grain: Int = 0,
    val grainCoarseness: Int = 1,
    val grainHighlightShare: Int = 35,
    val markText: String? = null,
    val markImagePath: String? = null,
    val markAnchor: String = WatermarkSpec.Anchor.BOTTOM_RIGHT.name,
    val markOpacityPct: Int = 70,
    val markSizeRatio: Float = 0.18f,
) {
    fun toPublishEdits(store: LutStore, entries: List<LutLibrary.Entry>): PublishEdits {
        val lutEntry = lutId?.let { id -> entries.find { it.id == id } }
        val lut = lutEntry?.let(store::loadLut)
        val curve = np3CurveCsv?.split(',')
            ?.takeIf { it.size == 256 }
            ?.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }
            ?.takeIf { it.size == 256 }
            ?.toIntArray()
        val template = ExportTemplates.byId(templateId)
        val style = ExportStyle.entries.find { it.name == styleName } ?: ExportStyle.NONE
        val quality = PublishQuality.entries.find { it.name == qualityName } ?: PublishQuality.STANDARD
        return PublishEdits(
            quality = quality,
            keepGps = keepGps,
            fastStart = fastStart,
            crop = PublishCrop(
                aspect = CropMath.Aspect.entries.find { it.name == cropAspect } ?: CropMath.Aspect.FREE,
                portrait = cropPortrait,
                x = cropX.coerceIn(0f, 1f),
                y = cropY.coerceIn(0f, 1f),
                width = cropWidth.coerceIn(0.1f, 1f),
                height = cropHeight.coerceIn(0.1f, 1f),
                turns = ((cropTurns % 4) + 4) % 4,
                angle = cropAngle.coerceIn(-45, 45),
            ),
            options = ExportOptions(
                style = if (template == null) style else ExportStyle.NONE,
                template = template,
                brandLogoId = BrandLogos.validId(brandLogoId.orEmpty()),
                customLine = customLine,
                lut = lut,
                lutStrength = lutStrengthPct.coerceIn(0, 100) / 100f,
                np3Curve = curve,
                np3Strength = np3StrengthPct.coerceIn(0, 100) / 100f,
                filter = CuratedFilters.byId(filterId),
                filterStrength = filterStrength.coerceIn(0, 100),
                grain = grain.coerceIn(0, 100),
                grainCoarseness = grainCoarseness.coerceIn(1, 4),
                grainHighlightShare = grainHighlightShare.coerceIn(0, 100),
            ),
            lutEntry = lutEntry.takeIf { lut != null },
            curveName = np3Name.takeIf { curve != null },
            mark = WatermarkSpec(
                text = markText,
                imagePath = markImagePath,
                anchor = WatermarkSpec.Anchor.entries.find { it.name == markAnchor }
                    ?: WatermarkSpec.Anchor.BOTTOM_RIGHT,
                opacity = markOpacityPct.coerceIn(0, 100) / 100f,
                sizeRatio = markSizeRatio.coerceIn(0.05f, 0.5f),
            ),
        )
    }

    fun summarizeTags(): List<String> = buildList {
        if (qualityName == PublishQuality.ORIGINAL.name) {
            add("原文件")
            return@buildList
        }
        if (qualityName == PublishQuality.LOSSLESS.name) add("无损裁剪")
        CuratedFilters.byId(filterId)?.let { add(it.name) }
        if (!lutId.isNullOrBlank()) add("LUT")
        if (!np3Name.isNullOrBlank() && !np3CurveCsv.isNullOrBlank()) add("NP3")
        if (templateId.isNotBlank() || styleName != ExportStyle.NONE.name) add("相框")
        val cropped = cropAspect != CropMath.Aspect.FREE.name ||
            cropWidth < 0.999f || cropHeight < 0.999f || cropTurns != 0 || cropAngle != 0
        if (cropped) add("裁剪")
        if (grain > 0) add("颗粒 $grain")
        if (!markText.isNullOrBlank() || !markImagePath.isNullOrBlank()) add("水印")
        if (isEmpty()) add("已打开")
    }

    companion object {
        fun from(edits: PublishEdits): SavedPhotoRecipe = SavedPhotoRecipe(
            qualityName = edits.quality.name,
            keepGps = edits.keepGps,
            fastStart = edits.fastStart,
            cropAspect = edits.crop.aspect.name,
            cropPortrait = edits.crop.portrait,
            cropX = edits.crop.x,
            cropY = edits.crop.y,
            cropWidth = edits.crop.width,
            cropHeight = edits.crop.height,
            cropTurns = edits.crop.turns,
            cropAngle = edits.crop.angle,
            styleName = edits.options.style.name,
            templateId = edits.options.template?.id.orEmpty(),
            brandLogoId = edits.options.brandLogoId,
            customLine = edits.options.customLine,
            lutId = edits.lutEntry?.id,
            lutStrengthPct = (edits.options.lutStrength * 100f + 0.5f).toInt().coerceIn(0, 100),
            np3Name = edits.curveName,
            np3CurveCsv = edits.options.np3Curve?.joinToString(","),
            np3StrengthPct = (edits.options.np3Strength * 100f + 0.5f).toInt().coerceIn(0, 100),
            filterId = edits.options.filter?.id,
            filterStrength = edits.options.filterStrength.coerceIn(0, 100),
            grain = edits.options.grain.coerceIn(0, 100),
            grainCoarseness = edits.options.grainCoarseness.coerceIn(1, 4),
            grainHighlightShare = edits.options.grainHighlightShare.coerceIn(0, 100),
            markText = edits.mark.text,
            markImagePath = edits.mark.imagePath,
            markAnchor = edits.mark.anchor.name,
            markOpacityPct = (edits.mark.opacity * 100f + 0.5f).toInt().coerceIn(0, 100),
            markSizeRatio = edits.mark.sizeRatio,
        )
    }
}

/**
 * 第二层编辑历史（照片记录级）：记录「编辑过哪些照片」，支持下次切回直接续接或按列表回溯。
 */
internal data class EditedPhotoHistoryEntry(
    val key: String,
    val fileName: String,
    val size: Long,
    val formatName: String,
    val isCamera: Boolean,
    val cameraHandle: Int? = null,
    val localUri: String? = null,
    val summaryTags: List<String> = emptyList(),
    val editCount: Int = 1,
    val updatedAtMs: Long = 0L,
) {
    fun format(): CameraFileFormat =
        CameraFileFormat.entries.find { it.name == formatName } ?: CameraFileFormat.JPEG

    /**
     * 将历史记录重新还原为可编辑的 [ShareDraft.ShareItem]：
     * - 本地照片直接按持久化 URI 恢复；
     * - 相机照片若当前已连机且同句柄仍在列表中，则直接恢复相机项；若曾有本地 URI 也允许离线续编。
     */
    fun toShareItem(cameraPhotos: List<CameraFile>): ShareDraft.ShareItem? {
        if (isCamera) {
            val matched = cameraHandle?.let { handle ->
                cameraPhotos.firstOrNull { it.handle == handle }
            }
            if (matched != null) {
                return ShareDraft.ShareItem(
                    fileName = matched.fileName,
                    size = matched.size,
                    format = matched.format,
                    cameraFile = matched,
                    localUri = localUri,
                )
            }
            if (!localUri.isNullOrBlank()) {
                return ShareDraft.ShareItem(
                    fileName = fileName,
                    size = size,
                    format = format(),
                    cameraFile = null,
                    localUri = localUri,
                )
            }
            return null
        }
        if (localUri.isNullOrBlank()) return null
        return ShareDraft.ShareItem(
            fileName = fileName,
            size = size,
            format = format(),
            cameraFile = null,
            localUri = localUri,
        )
    }
}

private data class ColorEditHistoryPayload(
    val lastActiveKey: String? = null,
    val recentPhotos: List<EditedPhotoHistoryEntry> = emptyList(),
    val recipes: Map<String, SavedPhotoRecipe> = emptyMap(),
)

/**
 * 双层编辑历史持久化存储：
 * - 第一层：按 [photoEditKey] 保留每张照片各自的完整编辑参数（[SavedPhotoRecipe]）；
 * - 第二层：按时间倒序保留编辑过的照片历史列表（[EditedPhotoHistoryEntry]）及上次活跃照片键，
 *   支持中途切去其他 Tab 或重启 App 后无缝续接之前的照片与编辑记录。
 */
internal class ColorEditHistoryStore(
    private val file: File,
    private val maxRecentPhotos: Int = 24,
    private val maxSavedRecipes: Int = 64,
) {
    private val gson = Gson()
    private val lock = Any()
    private var payload: ColorEditHistoryPayload = loadFromDisk()

    fun history(): List<EditedPhotoHistoryEntry> = synchronized(lock) { payload.recentPhotos }

    fun lastActiveKey(): String? = synchronized(lock) { payload.lastActiveKey }

    fun lastActiveEntry(): EditedPhotoHistoryEntry? = synchronized(lock) {
        val active = payload.lastActiveKey
        payload.recentPhotos.firstOrNull { it.key == active } ?: payload.recentPhotos.firstOrNull()
    }

    fun recipeFor(key: String): SavedPhotoRecipe? = synchronized(lock) { payload.recipes[key] }

    fun recordEdit(
        item: ShareDraft.ShareItem,
        edits: PublishEdits,
        editStepCount: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): List<EditedPhotoHistoryEntry> = synchronized(lock) {
        val key = photoEditKey(item)
        val recipe = SavedPhotoRecipe.from(edits)
        val updatedRecipes = LinkedHashMap<String, SavedPhotoRecipe>(payload.recipes)
        updatedRecipes.remove(key)
        updatedRecipes[key] = recipe
        while (updatedRecipes.size > maxSavedRecipes) {
            val oldestKey = updatedRecipes.keys.firstOrNull() ?: break
            updatedRecipes.remove(oldestKey)
        }

        val entry = EditedPhotoHistoryEntry(
            key = key,
            fileName = item.fileName,
            size = item.size,
            formatName = item.format.name,
            isCamera = item.cameraFile != null,
            cameraHandle = item.cameraFile?.handle,
            localUri = item.localUri,
            summaryTags = recipe.summarizeTags(),
            editCount = editStepCount.coerceAtLeast(1),
            updatedAtMs = nowMs,
        )
        val updatedRecent = buildList {
            add(entry)
            payload.recentPhotos.forEach { existing ->
                if (existing.key != key && size < maxRecentPhotos) add(existing)
            }
        }
        payload = ColorEditHistoryPayload(
            lastActiveKey = key,
            recentPhotos = updatedRecent,
            recipes = updatedRecipes,
        )
        persistToDisk(payload)
        updatedRecent
    }

    fun markActive(key: String) = synchronized(lock) {
        if (payload.lastActiveKey == key) return
        payload = payload.copy(lastActiveKey = key)
        persistToDisk(payload)
    }

    fun remove(key: String): List<EditedPhotoHistoryEntry> = synchronized(lock) {
        val remaining = payload.recentPhotos.filterNot { it.key == key }
        val recipes = payload.recipes.filterKeys { it != key }
        val nextActive = if (payload.lastActiveKey == key) remaining.firstOrNull()?.key else payload.lastActiveKey
        payload = ColorEditHistoryPayload(
            lastActiveKey = nextActive,
            recentPhotos = remaining,
            recipes = recipes,
        )
        persistToDisk(payload)
        remaining
    }

    fun clearAll(): List<EditedPhotoHistoryEntry> = synchronized(lock) {
        payload = ColorEditHistoryPayload()
        persistToDisk(payload)
        emptyList()
    }

    private fun loadFromDisk(): ColorEditHistoryPayload {
        if (!file.exists()) return ColorEditHistoryPayload()
        return runCatching {
            val parsed = gson.fromJson(file.readText(Charsets.UTF_8), ColorEditHistoryPayload::class.java)
            parsed ?: ColorEditHistoryPayload()
        }.getOrDefault(ColorEditHistoryPayload())
    }

    private fun persistToDisk(data: ColorEditHistoryPayload) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(gson.toJson(data), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(gson.toJson(data), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
