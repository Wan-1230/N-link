package com.nikonlink.app.studio

import androidx.annotation.Keep
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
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
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 为单张照片生成与易变对象句柄解耦的稳定身份键，用于双层编辑历史的持久化与恢复：
 * - 相机照片：按文件名 + 文件大小 + 拍摄时间 + 存储槽位绑定，换卡/换机身句柄复用不会串图；
 * - 本地照片：优先按持久化 URI 绑定；若由相机照片离线转本地打开，可通过 [ColorEditHistoryStore.recipeFor] 复用原配方。
 */
internal fun photoEditKey(item: ShareDraft.ShareItem): String {
    val cf = item.cameraFile
    return when {
        cf != null -> "camera:${cf.fileName}:${cf.size}:${cf.captureTimeMillis ?: 0L}:${cf.storageId}"
        !item.localUri.isNullOrBlank() -> "local:${item.localUri}"
        else -> "file:${item.fileName}:${item.size}"
    }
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

    /** 连续拖动滑杆时的时间窗口合并：替换栈顶而不是为每次微小偏移消耗撤销步数。 */
    fun replaceCurrent(next: PublishEdits): Boolean {
        if (next == snapshots[cursor]) return false
        while (snapshots.lastIndex > cursor) {
            snapshots.removeAt(snapshots.lastIndex)
        }
        if (cursor == 0) {
            snapshots.add(next)
            cursor = snapshots.lastIndex
        } else {
            snapshots[cursor] = next
        }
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
 * 所有字段均使用显式 [SerializedName] + [Keep]，避免 release R8 混淆破坏历史文件兼容。
 */
@Keep
internal data class SavedPhotoRecipe(
    @SerializedName("qualityName") val qualityName: String = PublishQuality.STANDARD.name,
    @SerializedName("keepGps") val keepGps: Boolean = false,
    @SerializedName("fastStart") val fastStart: Boolean = false,
    @SerializedName("cropAspect") val cropAspect: String = CropMath.Aspect.FREE.name,
    @SerializedName("cropPortrait") val cropPortrait: Boolean = false,
    @SerializedName("cropX") val cropX: Float = 0.5f,
    @SerializedName("cropY") val cropY: Float = 0.5f,
    @SerializedName("cropWidth") val cropWidth: Float = 1f,
    @SerializedName("cropHeight") val cropHeight: Float = 1f,
    @SerializedName("cropTurns") val cropTurns: Int = 0,
    @SerializedName("cropAngle") val cropAngle: Int = 0,
    @SerializedName("styleName") val styleName: String = ExportStyle.NONE.name,
    @SerializedName("templateId") val templateId: String = "",
    @SerializedName("brandLogoId") val brandLogoId: String? = null,
    @SerializedName("customLine") val customLine: String? = null,
    @SerializedName("lutId") val lutId: String? = null,
    @SerializedName("lutStrengthPct") val lutStrengthPct: Int = 100,
    @SerializedName("np3Name") val np3Name: String? = null,
    @SerializedName("np3CurveCsv") val np3CurveCsv: String? = null,
    @SerializedName("np3StrengthPct") val np3StrengthPct: Int = 100,
    @SerializedName("filterId") val filterId: String? = null,
    @SerializedName("filterStrength") val filterStrength: Int = 100,
    @SerializedName("grain") val grain: Int = 0,
    @SerializedName("grainCoarseness") val grainCoarseness: Int = 1,
    @SerializedName("grainHighlightShare") val grainHighlightShare: Int = 35,
    @SerializedName("markText") val markText: String? = null,
    @SerializedName("markImagePath") val markImagePath: String? = null,
    @SerializedName("markAnchor") val markAnchor: String = WatermarkSpec.Anchor.BOTTOM_RIGHT.name,
    @SerializedName("markOpacityPct") val markOpacityPct: Int = 85,
    @SerializedName("markSizeRatio") val markSizeRatio: Float = 0.035f,
    @SerializedName("markColor") val markColor: Int = 0xFFFFFFFF.toInt(),
    @SerializedName("markShadow") val markShadow: Boolean = true,
    @SerializedName("markRotationDeg") val markRotationDeg: Float = 0f,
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
        val resolvedMarkImage = markImagePath?.takeIf { it.isNotBlank() && File(it).isFile }
        val safeMarkColor = if (markColor == 0) 0xFFFFFFFF.toInt() else markColor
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
                imagePath = resolvedMarkImage,
                anchor = WatermarkSpec.Anchor.entries.find { it.name == markAnchor }
                    ?: WatermarkSpec.Anchor.BOTTOM_RIGHT,
                opacity = markOpacityPct.coerceIn(0, 100) / 100f,
                sizeRatio = markSizeRatio.coerceIn(0.01f, 0.5f),
                color = safeMarkColor,
                shadow = markShadow,
                rotationDeg = markRotationDeg.coerceIn(-180f, 180f),
            ),
        )
    }

    fun hasMissingLut(entries: List<LutLibrary.Entry>): Boolean =
        !lutId.isNullOrBlank() && entries.none { it.id == lutId }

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
            markColor = edits.mark.color,
            markShadow = edits.mark.shadow,
            markRotationDeg = edits.mark.rotationDeg,
        )
    }
}

/**
 * 第二层编辑历史（照片记录级）：记录「编辑过哪些照片」，支持下次切回直接续接或按列表回溯。
 */
@Keep
internal data class EditedPhotoHistoryEntry(
    @SerializedName("key") val key: String = "",
    @SerializedName("fileName") val fileName: String = "",
    @SerializedName("size") val size: Long = 0L,
    @SerializedName("formatName") val formatName: String = CameraFileFormat.JPEG.name,
    @SerializedName("isCamera") val isCamera: Boolean = false,
    @SerializedName("cameraHandle") val cameraHandle: Int? = null,
    @SerializedName("storageId") val storageId: Int? = null,
    @SerializedName("captureTimeMillis") val captureTimeMillis: Long? = null,
    @SerializedName("localUri") val localUri: String? = null,
    @SerializedName("summaryTags") val summaryTags: List<String> = emptyList(),
    @SerializedName("editCount") val editCount: Int = 1,
    @SerializedName("updatedAtMs") val updatedAtMs: Long = 0L,
) {
    fun format(): CameraFileFormat =
        CameraFileFormat.entries.find { it.name == formatName } ?: CameraFileFormat.JPEG

    /**
     * 将历史记录重新还原为可编辑的 [ShareDraft.ShareItem]：
     * - 相机照片必须严格校验文件名、文件大小、拍摄时间与存储槽位（绝不仅凭 handle 误绑到换卡/换机身的新照片）；
     * - 多张候选唯一匹配或与原 handle 一致时才恢复，歧义时返回 null 要求重选；
     * - 若曾有已校验的本地 URI 副本，离线时允许无缝续编。
     */
    fun toShareItem(cameraPhotos: List<CameraFile>): ShareDraft.ShareItem? {
        if (isCamera) {
            val verified = cameraPhotos.filter { cf ->
                cf.fileName == fileName &&
                    (size <= 0L || cf.size == size) &&
                    (captureTimeMillis == null || cf.captureTimeMillis == captureTimeMillis) &&
                    (storageId == null || storageId < 0 || cf.storageId == storageId)
            }
            val matched = when (verified.size) {
                1 -> verified.first()
                0 -> null
                else -> cameraHandle?.let { h -> verified.singleOrNull { it.handle == h } }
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

@Keep
private data class ColorEditHistoryRawPayload(
    @SerializedName("schemaVersion") val schemaVersion: Int? = 2,
    @SerializedName("lastActiveKey") val lastActiveKey: String? = null,
    @SerializedName("recentPhotos") val recentPhotos: List<EditedPhotoHistoryEntry?>? = null,
    @SerializedName("recipes") val recipes: Map<String, SavedPhotoRecipe?>? = null,
)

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

    /**
     * 按照片查询配方：优先精确匹配当前身份键；若相机照片被下载后离线作为本地项打开，
     * 则通过已记录的 localUri 或文件名+文件大小回溯原相机配方，避免跨渠道丢失历史。
     */
    fun recipeFor(item: ShareDraft.ShareItem): SavedPhotoRecipe? = synchronized(lock) {
        val directKey = photoEditKey(item)
        payload.recipes[directKey]?.let { return@synchronized it }
        val uri = item.localUri?.takeIf { it.isNotBlank() }
        if (uri != null) {
            payload.recipes["local:$uri"]?.let { return@synchronized it }
            payload.recentPhotos.firstOrNull { it.localUri == uri }?.let { entry ->
                payload.recipes[entry.key]?.let { return@synchronized it }
            }
        }
        if (item.size > 0L) {
            val matches = payload.recentPhotos.filter { it.fileName == item.fileName && it.size == item.size }
            if (matches.size == 1) {
                payload.recipes[matches.first().key]?.let { return@synchronized it }
            }
        }
        null
    }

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
        trimRecipes(updatedRecipes)

        val entry = buildEntry(key, item, recipe, editStepCount, nowMs)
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

    /**
     * 登记并设为当前活跃照片，但若磁盘已有该照片的旧配方且当前只是「打开/切换」而非主动修改，
     * 则保留原配方（避免因 LUT 暂时缺失而被静默覆盖）。
     */
    fun ensureActiveEntry(
        item: ShareDraft.ShareItem,
        edits: PublishEdits,
        editStepCount: Int,
        preserveExistingRecipe: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): List<EditedPhotoHistoryEntry> = synchronized(lock) {
        val key = photoEditKey(item)
        val existingRecipe = payload.recipes[key]
        val recipe = if (preserveExistingRecipe && existingRecipe != null) existingRecipe else SavedPhotoRecipe.from(edits)
        val updatedRecipes = LinkedHashMap<String, SavedPhotoRecipe>(payload.recipes)
        updatedRecipes.remove(key)
        updatedRecipes[key] = recipe
        trimRecipes(updatedRecipes)

        val existingEntry = payload.recentPhotos.firstOrNull { it.key == key }
        val entry = if (existingEntry != null && preserveExistingRecipe) {
            existingEntry.copy(
                cameraHandle = item.cameraFile?.handle ?: existingEntry.cameraHandle,
                localUri = item.localUri ?: existingEntry.localUri,
                updatedAtMs = nowMs,
            )
        } else {
            buildEntry(key, item, recipe, editStepCount, nowMs)
        }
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

    /** 批量同步参数到多张照片时，一次原子提交全部配方并保持 [activeKey] 不被最后一项改写。 */
    fun recordBatch(
        items: List<Triple<ShareDraft.ShareItem, PublishEdits, Int>>,
        activeKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ): List<EditedPhotoHistoryEntry> = synchronized(lock) {
        if (items.isEmpty()) return@synchronized payload.recentPhotos
        val updatedRecipes = LinkedHashMap<String, SavedPhotoRecipe>(payload.recipes)
        val newEntriesByKey = LinkedHashMap<String, EditedPhotoHistoryEntry>()
        items.forEach { (item, edits, steps) ->
            val key = photoEditKey(item)
            val recipe = SavedPhotoRecipe.from(edits)
            updatedRecipes.remove(key)
            updatedRecipes[key] = recipe
            newEntriesByKey[key] = buildEntry(key, item, recipe, steps, nowMs)
        }
        trimRecipes(updatedRecipes)

        val updatedRecent = buildList {
            newEntriesByKey[activeKey]?.let(::add)
            newEntriesByKey.forEach { (k, entry) ->
                if (k != activeKey && size < maxRecentPhotos) add(entry)
            }
            payload.recentPhotos.forEach { existing ->
                if (existing.key !in newEntriesByKey && size < maxRecentPhotos) add(existing)
            }
        }
        payload = ColorEditHistoryPayload(
            lastActiveKey = activeKey,
            recentPhotos = updatedRecent,
            recipes = updatedRecipes,
        )
        persistToDisk(payload)
        updatedRecent
    }

    fun markActive(key: String) {
        synchronized(lock) {
            if (payload.lastActiveKey == key) return
            payload = payload.copy(lastActiveKey = key)
            persistToDisk(payload)
        }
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

    private fun trimRecipes(recipes: LinkedHashMap<String, SavedPhotoRecipe>) {
        while (recipes.size > maxSavedRecipes) {
            val oldestKey = recipes.keys.firstOrNull() ?: break
            recipes.remove(oldestKey)
        }
    }

    private fun buildEntry(
        key: String,
        item: ShareDraft.ShareItem,
        recipe: SavedPhotoRecipe,
        editStepCount: Int,
        nowMs: Long,
    ): EditedPhotoHistoryEntry = EditedPhotoHistoryEntry(
        key = key,
        fileName = item.fileName,
        size = item.size,
        formatName = item.format.name,
        isCamera = item.cameraFile != null,
        cameraHandle = item.cameraFile?.handle,
        storageId = item.cameraFile?.storageId,
        captureTimeMillis = item.cameraFile?.captureTimeMillis,
        localUri = item.localUri,
        summaryTags = recipe.summarizeTags(),
        editCount = editStepCount.coerceAtLeast(1),
        updatedAtMs = nowMs,
    )

    private fun loadFromDisk(): ColorEditHistoryPayload {
        val primary = tryParse(file)
        if (primary != null) return primary
        val backup = File(file.parentFile, "${file.name}.bak")
        return tryParse(backup) ?: ColorEditHistoryPayload()
    }

    private fun tryParse(target: File): ColorEditHistoryPayload? {
        if (!target.isFile || target.length() == 0L) return null
        return runCatching {
            val raw = gson.fromJson(target.readText(Charsets.UTF_8), ColorEditHistoryRawPayload::class.java)
                ?: return null
            val cleanEntries = raw.recentPhotos.orEmpty()
                .filterNotNull()
                .filter { it.key.isNotBlank() && it.fileName.isNotBlank() }
                .take(maxRecentPhotos)
            val cleanRecipes = LinkedHashMap<String, SavedPhotoRecipe>()
            raw.recipes.orEmpty().forEach { (k, v) ->
                if (!k.isNullOrBlank() && v != null) {
                    cleanRecipes[k] = v
                }
            }
            ColorEditHistoryPayload(
                lastActiveKey = raw.lastActiveKey?.takeIf { it.isNotBlank() },
                recentPhotos = cleanEntries,
                recipes = cleanRecipes,
            )
        }.getOrNull()
    }

    private fun persistToDisk(data: ColorEditHistoryPayload): Boolean {
        val raw = ColorEditHistoryRawPayload(
            schemaVersion = 2,
            lastActiveKey = data.lastActiveKey,
            recentPhotos = data.recentPhotos,
            recipes = data.recipes,
        )
        val json = gson.toJson(raw)
        val parent = file.parentFile
        val tmp = File(parent, "${file.name}.tmp")
        val bak = File(parent, "${file.name}.bak")
        return runCatching {
            parent?.mkdirs()
            FileOutputStream(tmp).use { fos ->
                fos.write(json.toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (file.isFile) {
                runCatching {
                    Files.copy(file.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        }.onFailure {
            runCatching { tmp.delete() }
        }.getOrDefault(false)
    }
}
