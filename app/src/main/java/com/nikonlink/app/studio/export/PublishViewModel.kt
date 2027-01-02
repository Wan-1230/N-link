package com.nikonlink.app.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkManager
import com.nikonlink.app.camera.gallery.CameraFile
import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.PreviewShareExporter.GpsPresence
import com.nikonlink.app.camera.gallery.classifyFormat
import com.nikonlink.app.camera.gallery.export.ExportQueue
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.camera.gallery.export.LutStore
import com.nikonlink.app.camera.gallery.export.Np3
import com.nikonlink.app.camera.gallery.export.Np3Curve
import com.nikonlink.app.camera.share.LutFolderImport
import com.nikonlink.app.camera.share.ShareDraft
import com.nikonlink.app.shared.common.AppSettings
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

internal data class BatchShareSummary(
    val originalCount: Int = 0,
    val keepGpsEditedCount: Int = 0,
    val keepGpsAny: Boolean = false,
)

internal data class PublishSession(
    val draft: ShareDraft? = null,
    val edits: PublishEdits = PublishEdits(),
    val library: List<LutLibrary.Entry> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    val currentIndex: Int = 0,
    val activeTool: PublishTool? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val stepIndex: Int = 1,
    val stepCount: Int = 1,
    val shareSummary: BatchShareSummary = BatchShareSummary(),
)

internal data class PublishProgress(
    val batchId: String = "",
    val save: Boolean,
    val directory: String,
    val total: Int,
    val done: Int,
    val failed: Int,
    val active: String? = null,
    val paused: Boolean = false,
    val pausing: Boolean = false,
    val stopping: Boolean = false,
    val finished: Boolean = false,
    val failures: List<ExportQueue.Task> = emptyList(),
    val missing: Int = 0,
    val unreadable: Int = 0,
    val optimized: Int = 0,
    val videoTotal: Int = 0,
    val accessFailures: Set<Int> = emptySet(),
    val accessFailureItems: List<ShareDraft.ShareItem> = emptyList(),
    val keepGpsAny: Boolean = false,
    val launchShare: Boolean = false,
    val refreshAlbum: Boolean = false,
)

internal fun publishError(error: Throwable): String = when (error) {
    is CancellationException -> throw error
    is PublishFailure -> error.message.orEmpty()
    is SecurityException -> "读取权限已失效，请授权或重新选择文件"
    is FileNotFoundException -> "文件已移动、删除或不可访问"
    is ImageDecoder.DecodeException -> "无法解码图片，请尝试原文件"
    is OutOfMemoryError -> "可用内存不足，请降低画质后重试"
    is IOException -> "读写失败，请检查文件和剩余空间"
    else -> "处理失败，请检查文件格式后重试"
}

/** 从逐项冻结计划汇总原文件数量与保留 GPS 状态，确保批量分享确认弹窗与实际出片完全一致。 */
internal fun summarizeBatchShare(
    items: List<ShareDraft.ShareItem>,
    editsForItem: (ShareDraft.ShareItem) -> PublishEdits,
): BatchShareSummary {
    var originalCount = 0
    var keepGpsEditedCount = 0
    var keepGpsAny = false
    for (item in items) {
        val edits = if (item.editable) editsForItem(item) else PublishEdits(quality = PublishQuality.ORIGINAL)
        val isOriginal = !item.editable || edits.original
        if (isOriginal) {
            originalCount++
            keepGpsAny = true
        } else if (edits.keepGps) {
            keepGpsEditedCount++
            keepGpsAny = true
        }
    }
    return BatchShareSummary(
        originalCount = originalCount,
        keepGpsEditedCount = keepGpsEditedCount,
        keepGpsAny = keepGpsAny,
    )
}

@HiltViewModel
internal class PublishViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: AppSettings,
    private val files: PublishFiles,
    private val jobStore: ExportJobStore,
) : ViewModel() {
    private data class ActiveExportBatch(
        val id: String,
        val items: List<ShareDraft.ShareItem>,
        val itemEdits: List<PublishEdits>,
        val save: Boolean,
        val directory: String,
        val keepGpsAny: Boolean,
    )

    private data class HistoryWriteOp(
        val epoch: Long,
        val block: () -> List<EditedPhotoHistoryEntry>?,
    )

    private val store = LutStore(File(context.filesDir, "luts"))
    private val historyStore = ColorEditHistoryStore(File(context.filesDir, "color_edit_history.json"))
    private val timelines = mutableMapOf<String, PhotoUndoTimeline>()
    private val _session = MutableStateFlow(PublishSession())
    val session = _session.asStateFlow()
    private val _history = MutableStateFlow(historyStore.history())
    val history = _history.asStateFlow()
    private val _progress = MutableStateFlow<PublishProgress?>(null)
    val progress = _progress.asStateFlow()

    private val historyEpoch = AtomicLong(0L)
    private val historyChannel = Channel<HistoryWriteOp>(Channel.UNLIMITED)

    private var libraryJob: Job? = null
    private var batchJob: Job? = null
    private var requested: ShareDraft? = null
    private var openVersion: Long = 0L
    private var activeBatch: ActiveExportBatch? = null
    private var queue: ExportQueue? = null
    private val outputs = sortedMapOf<Int, PublishOutput>()
    private val accessFailures = mutableSetOf<Int>()

    private var lastEditMs: Long = 0L
    private var lastEditKey: String? = null
    private var lastEditTool: PublishTool? = null

    init {
        // 单一顺序写入管线：保证所有历史落盘与 _history 状态发布严格按用户操作顺序执行
        viewModelScope.launch(Dispatchers.IO) {
            for (op in historyChannel) {
                if (op.epoch < historyEpoch.get()) continue
                val updated = runCatching { op.block() }.getOrNull()
                if (updated != null && op.epoch == historyEpoch.get()) {
                    _history.value = updated
                }
            }
        }
        // 监听调色库（PreferenceLibrary）对 LUT 目录的变更，实时刷新编辑器 LUT 列表
        viewModelScope.launch {
            StudioLutCatalogBus.revision.drop(1).collect {
                val refreshed = withContext(Dispatchers.IO) { runCatching { store.list() }.getOrNull() }
                if (refreshed != null) {
                    _session.update { it.copy(library = refreshed) }
                }
            }
        }
    }

    fun hasUnfinishedExport(): Boolean {
        val p = _progress.value ?: return false
        return batchJob?.isActive == true || !p.finished
    }

    private fun enqueueHistoryWrite(block: () -> List<EditedPhotoHistoryEntry>?) {
        val epoch = historyEpoch.get()
        historyChannel.trySend(HistoryWriteOp(epoch, block))
    }

    private fun currentItem(state: PublishSession = _session.value): ShareDraft.ShareItem? {
        val draft = state.draft ?: return null
        if (draft.items.isEmpty()) return null
        return draft.items[state.currentIndex.coerceIn(draft.items.indices)]
    }

    private fun timelineFor(item: ShareDraft.ShareItem, fallback: PublishEdits): PhotoUndoTimeline {
        val key = photoEditKey(item)
        return timelines.getOrPut(key) { PhotoUndoTimeline(fallback) }
    }

    private fun effectiveEditsFor(item: ShareDraft.ShareItem, fallback: PublishEdits): PublishEdits {
        if (!item.editable) return PublishEdits(quality = PublishQuality.ORIGINAL)
        return timelines[photoEditKey(item)]?.current ?: fallback
    }

    private fun computeShareSummary(draft: ShareDraft?, fallback: PublishEdits): BatchShareSummary {
        if (draft == null || draft.items.isEmpty()) return BatchShareSummary()
        return summarizeBatchShare(draft.items) { item -> effectiveEditsFor(item, fallback) }
    }

    private fun recordPhotoHistoryAsync(item: ShareDraft.ShareItem, edits: PublishEdits, steps: Int) {
        enqueueHistoryWrite { historyStore.recordEdit(item, edits, steps) }
    }

    /**
     * 打开一份编辑草稿。若当前已有正在运行或已暂停的导出任务，拒绝强行换稿以免串单或丢恢复记录，
     * 返回 false 以便调用方维持当前会话。
     */
    fun open(draft: ShareDraft): Boolean {
        if (hasUnfinishedExport() && _session.value.draft != draft) {
            _session.update { it.copy(message = "当前有未完成的出片任务，请先等待完成或停止后再切换照片") }
            return false
        }
        if (requested == draft) {
            // 同一草稿已打开或正在加载，仅静默刷新 LUT 列表
            if (_session.value.draft == draft) {
                viewModelScope.launch {
                    val entries = withContext(Dispatchers.IO) { runCatching { store.list() }.getOrNull() }
                    if (entries != null && _session.value.draft == draft) {
                        _session.update { it.copy(library = entries) }
                    }
                }
            }
            return true
        }
        if (_progress.value?.finished == true) {
            discardResults()
        }
        libraryJob?.cancel()
        requested = draft
        val seq = ++openVersion
        val existingKeys = timelines.keys.toSet()

        libraryJob = viewModelScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) {
                    files.prepare()
                    val migrated = store.migrateLegacy(settings.exportLutName)
                    if (migrated != null && settings.exportLutId == null) settings.exportLutId = migrated.id
                    val entries = store.list()
                    val defaultEdits = if (draft.items.any { it.editable }) PublishEdits.restore(settings, store, entries)
                        else PublishEdits(quality = PublishQuality.ORIGINAL)
                    var missingLut = false
                    val resolvedMap = LinkedHashMap<String, PublishEdits>()
                    draft.items.forEach { item ->
                        val key = photoEditKey(item)
                        if (key !in existingKeys) {
                            val savedRecipe = historyStore.recipeFor(item)
                            if (savedRecipe?.hasMissingLut(entries) == true) missingLut = true
                            val initialForItem = savedRecipe?.toPublishEdits(store, entries)
                                ?: if (item.editable) defaultEdits else PublishEdits(quality = PublishQuality.ORIGINAL)
                            resolvedMap[key] = initialForItem
                        }
                    }
                    Triple(entries, defaultEdits, resolvedMap to missingLut)
                }
            } catch (e: Throwable) {
                if (seq != openVersion) return@launch
                val quality = if (draft.items.any { it.editable }) PublishQuality.STANDARD else PublishQuality.ORIGINAL
                val fallback = PublishEdits(quality)
                _session.value = PublishSession(
                    draft = draft,
                    edits = fallback,
                    message = publishError(e),
                    shareSummary = computeShareSummary(draft, fallback),
                )
                return@launch
            }

            if (seq != openVersion) return@launch
            val (entries, defaultEdits, mapAndMissing) = loaded
            val (resolvedMap, missingSavedLut) = mapAndMissing

            // 仅在主线程填充可变 timelines，彻底避免 IO 线程并发写 MutableMap
            resolvedMap.forEach { (key, initialEdits) ->
                if (key !in timelines) {
                    timelines[key] = PhotoUndoTimeline(initialEdits)
                }
            }

            val firstItem = draft.items.firstOrNull()
            val activeTimeline = firstItem?.let { timelineFor(it, defaultEdits) }
            val edits = activeTimeline?.current ?: defaultEdits
            if (firstItem != null) {
                // 保留磁盘已有配方（避免缺失 LUT 时被静默覆盖为空），仅更新活跃项与入口元数据
                val steps = activeTimeline?.stepCount ?: 1
                enqueueHistoryWrite {
                    historyStore.ensureActiveEntry(firstItem, edits, steps, preserveExistingRecipe = true)
                }
            }
            val missingGlobalLut = settings.exportLutId != null && edits.lutEntry == null && !edits.original &&
                historyStore.recipeFor(firstItem?.let(::photoEditKey).orEmpty()) == null
            val missingNote = if (missingSavedLut || missingGlobalLut) "原调色文件不可读，请重新选择" else null

            _session.value = PublishSession(
                draft = draft,
                edits = edits,
                library = entries,
                message = missingNote,
                currentIndex = 0,
                activeTool = null,
                canUndo = activeTimeline?.canUndo == true,
                canRedo = activeTimeline?.canRedo == true,
                stepIndex = activeTimeline?.stepIndex ?: 1,
                stepCount = activeTimeline?.stepCount ?: 1,
                shareSummary = computeShareSummary(draft, edits),
            )
        }
        return true
    }

    fun close() {
        val active = batchJob?.isActive == true
        libraryJob?.cancel()
        batchJob?.cancel()
        val batch = activeBatch
        if (active && batch != null) {
            if (batch.save) {
                ExportRecoveryWorker.schedule(WorkManager.getInstance(context), batch.id)
            } else {
                // 分享任务中断时不静默写入系统相册，清理未完成记录
                jobStore.remove(batch.id)
            }
            activeBatch = null
        } else {
            batch?.id?.let(jobStore::remove)
            activeBatch = null
        }
        requested = null
        openVersion++
        discardResults()
        _session.value = PublishSession()
    }

    fun selectPhoto(index: Int) {
        val state = _session.value
        val draft = state.draft ?: return
        if (draft.items.isEmpty()) return
        val nextIndex = index.coerceIn(draft.items.indices)
        val item = draft.items[nextIndex]
        val timeline = timelineFor(item, if (item.editable) state.edits else PublishEdits(quality = PublishQuality.ORIGINAL))
        val nextEdits = timeline.current
        val nextTool = if (!item.editable && state.activeTool != PublishTool.OUTPUT) null else state.activeTool
        lastEditKey = null
        _session.update {
            it.copy(
                currentIndex = nextIndex,
                edits = nextEdits,
                activeTool = nextTool,
                canUndo = timeline.canUndo,
                canRedo = timeline.canRedo,
                stepIndex = timeline.stepIndex,
                stepCount = timeline.stepCount,
                shareSummary = computeShareSummary(draft, nextEdits),
            )
        }
        val steps = timeline.stepCount
        enqueueHistoryWrite {
            historyStore.ensureActiveEntry(item, nextEdits, steps, preserveExistingRecipe = true)
        }
    }

    fun setTool(tool: PublishTool?) {
        if (tool == null) rememberEdits()
        lastEditTool = tool
        _session.update { it.copy(activeTool = tool) }
    }

    fun edit(edits: PublishEdits) {
        if (_progress.value != null || _session.value.busy) return
        val state = _session.value
        val item = currentItem(state)
        if (item == null) {
            _session.update { it.copy(edits = edits) }
            return
        }
        val key = photoEditKey(item)
        val timeline = timelineFor(item, state.edits)
        val now = System.currentTimeMillis()
        val sameBurst = key == lastEditKey &&
            state.activeTool == lastEditTool &&
            (now - lastEditMs) in 0L..380L &&
            timeline.canUndo
        val changed = if (sameBurst) timeline.replaceCurrent(edits) else timeline.push(edits)
        lastEditMs = now
        lastEditKey = key
        lastEditTool = state.activeTool
        if (!changed) return
        _session.update {
            it.copy(
                edits = edits,
                canUndo = timeline.canUndo,
                canRedo = timeline.canRedo,
                stepIndex = timeline.stepIndex,
                stepCount = timeline.stepCount,
                shareSummary = computeShareSummary(state.draft, edits),
            )
        }
        recordPhotoHistoryAsync(item, edits, timeline.stepCount)
    }

    fun undo() {
        if (_progress.value != null || _session.value.busy) return
        val state = _session.value
        val item = currentItem(state) ?: return
        val timeline = timelines[photoEditKey(item)] ?: return
        val previous = timeline.undo() ?: return
        lastEditKey = null
        _session.update {
            it.copy(
                edits = previous,
                canUndo = timeline.canUndo,
                canRedo = timeline.canRedo,
                stepIndex = timeline.stepIndex,
                stepCount = timeline.stepCount,
                shareSummary = computeShareSummary(state.draft, previous),
            )
        }
        recordPhotoHistoryAsync(item, previous, timeline.stepCount)
    }

    fun redo() {
        if (_progress.value != null || _session.value.busy) return
        val state = _session.value
        val item = currentItem(state) ?: return
        val timeline = timelines[photoEditKey(item)] ?: return
        val next = timeline.redo() ?: return
        lastEditKey = null
        _session.update {
            it.copy(
                edits = next,
                canUndo = timeline.canUndo,
                canRedo = timeline.canRedo,
                stepIndex = timeline.stepIndex,
                stepCount = timeline.stepCount,
                shareSummary = computeShareSummary(state.draft, next),
            )
        }
        recordPhotoHistoryAsync(item, next, timeline.stepCount)
    }

    /** 多图批量编辑时，一键把当前照片的参数同步应用到本批其余可编辑照片，单次原子落盘且保持当前活跃键不变。 */
    fun applyCurrentEditsToAll() {
        val state = _session.value
        val draft = state.draft ?: return
        if (draft.items.size <= 1 || state.busy || _progress.value != null) return
        val source = state.edits
        val activeItem = currentItem(state) ?: draft.items.first()
        val activeKey = photoEditKey(activeItem)
        val batchRecords = mutableListOf<Triple<ShareDraft.ShareItem, PublishEdits, Int>>()
        draft.items.forEach { item ->
            if (item.editable) {
                val tl = timelineFor(item, source)
                tl.push(source)
                batchRecords.add(Triple(item, source, tl.stepCount))
            }
        }
        if (batchRecords.isNotEmpty()) {
            enqueueHistoryWrite { historyStore.recordBatch(batchRecords, activeKey) }
            val activeTl = timelines[activeKey]
            _session.update {
                it.copy(
                    canUndo = activeTl?.canUndo == true,
                    canRedo = activeTl?.canRedo == true,
                    stepIndex = activeTl?.stepIndex ?: it.stepIndex,
                    stepCount = activeTl?.stepCount ?: it.stepCount,
                    shareSummary = computeShareSummary(draft, source),
                    message = "已将当前调色方案同步到本批 ${batchRecords.size} 张照片",
                )
            }
        }
    }

    /** 从第二层历史记录重新打开某张编辑过的照片（自动还原它的第一层专属参数）。 */
    fun openFromHistory(entry: EditedPhotoHistoryEntry, cameraPhotos: List<CameraFile>): ShareDraft? {
        val item = entry.toShareItem(cameraPhotos) ?: return null
        val origin = if (item.cameraFile != null) ShareDraft.Origin.CAMERA else ShareDraft.Origin.LOCAL
        val draft = ShareDraft(items = listOf(item), origin = origin)
        return if (open(draft)) draft else null
    }

    /** 当应用重启或首次点进「调色」Tab 时，若存在上次活跃编辑照片则自动续接。 */
    fun tryAutoResume(cameraPhotos: List<CameraFile>): ShareDraft? {
        val existing = _session.value.draft
        if (existing != null && existing.count > 0) return existing
        val last = historyStore.lastActiveEntry() ?: return null
        return openFromHistory(last, cameraPhotos)
    }

    /** 异步在 IO 线程解析本地文档 URI 的真实文件名、字节大小与格式后打开编辑草稿。 */
    fun openLocalUriAsync(uri: Uri, onReady: (ShareDraft) -> Unit) {
        viewModelScope.launch {
            val item = withContext(Dispatchers.IO) { resolveLocalShareItem(uri) }
            val draft = ShareDraft(items = listOf(item), origin = ShareDraft.Origin.LOCAL)
            if (open(draft)) {
                onReady(draft)
            }
        }
    }

    private fun resolveLocalShareItem(uri: Uri): ShareDraft.ShareItem {
        var displayName = ""
        var fileSize = 0L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx).replace(Regex("""[\p{Cntrl}]"""), " ")
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        fileSize = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                    }
                }
            }
        }
        val finalName = displayName.ifBlank {
            uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null }
                ?: "IMG_${System.currentTimeMillis()}.JPG"
        }
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val format = when {
            mime.startsWith("video/", ignoreCase = true) -> CameraFileFormat.VIDEO
            mime.equals("image/jpeg", ignoreCase = true) || mime.equals("image/jpg", ignoreCase = true) -> CameraFileFormat.JPEG
            else -> classifyFormat(0, finalName).let { classified ->
                if (classified == CameraFileFormat.OTHER && mime.startsWith("image/", ignoreCase = true)) {
                    CameraFileFormat.JPEG
                } else classified
            }
        }
        return ShareDraft.ShareItem(
            fileName = finalName,
            size = fileSize,
            format = format,
            cameraFile = null,
            localUri = uri.toString(),
        )
    }

    /** 仅删除第二层归档历史，绝不破坏当前活跃编辑批次的内存时间线与撤销栈。 */
    fun removeHistoryEntry(key: String) {
        enqueueHistoryWrite { historyStore.remove(key) }
    }

    /** 清空第二层归档历史并抬高版本屏障，丢弃此前排队的陈旧写入，不破坏当前活跃批次时间线。 */
    fun clearHistory() {
        val nextEpoch = historyEpoch.incrementAndGet()
        _history.value = emptyList()
        historyChannel.trySend(HistoryWriteOp(nextEpoch) { historyStore.clearAll() })
    }

    fun rememberEdits() {
        val state = _session.value
        val edits = state.edits
        if (!edits.original && !edits.lossless) edits.persist(settings)
        val item = currentItem(state) ?: return
        val key = photoEditKey(item)
        // 若用户刚清空过归档且没有继续改动，不因离页自动把已清空记录重新写回历史列表
        if (_history.value.none { it.key == key } && timelines[key]?.canUndo != true) return
        val steps = timelines[key]?.stepCount ?: 1
        recordPhotoHistoryAsync(item, edits, steps)
    }

    fun message(value: String?) = _session.update { it.copy(message = value) }

    suspend fun preview(item: ShareDraft.ShareItem, original: Boolean) =
        withContext(Dispatchers.IO) { files.preview(item, original) }

    private fun changeLibrary(
        notifyCatalog: Boolean = false,
        block: suspend (PublishSession) -> PublishSession,
    ) {
        if (_session.value.busy || _progress.value != null) return
        val state = _session.value.copy(message = null)
        val targetDraft = state.draft
        val targetItem = currentItem(state)
        val targetKey = targetItem?.let(::photoEditKey)
        _session.value = state.copy(busy = true)
        libraryJob = viewModelScope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    val result = block(state)
                    val entries = store.list()
                    if (notifyCatalog) StudioLutCatalogBus.notifyChanged()
                    result.copy(library = entries)
                }
                val latest = _session.value
                // 若异步执行期间用户已切换照片或草稿，仅更新库列表与目标照片时间线，不覆盖新照片参数
                val stillSameTarget = latest.draft == targetDraft &&
                    currentItem(latest)?.let(::photoEditKey) == targetKey
                if (targetItem != null && updated.edits != state.edits) {
                    val tl = timelineFor(targetItem, state.edits)
                    tl.push(updated.edits)
                    recordPhotoHistoryAsync(targetItem, updated.edits, tl.stepCount)
                    if (stillSameTarget) {
                        _session.value = updated.copy(
                            busy = false,
                            canUndo = tl.canUndo,
                            canRedo = tl.canRedo,
                            stepIndex = tl.stepIndex,
                            stepCount = tl.stepCount,
                            shareSummary = computeShareSummary(latest.draft, updated.edits),
                        )
                    } else {
                        _session.update {
                            it.copy(
                                busy = false,
                                library = updated.library,
                                message = updated.message,
                                shareSummary = computeShareSummary(it.draft, it.edits),
                            )
                        }
                    }
                } else {
                    _session.update {
                        it.copy(
                            busy = false,
                            library = updated.library,
                            message = updated.message,
                        )
                    }
                }
            } catch (e: Throwable) {
                val reason = publishError(e)
                val entries = withContext(Dispatchers.IO) { runCatching { store.list() }.getOrDefault(state.library) }
                _session.update { it.copy(busy = false, library = entries, message = reason) }
            }
        }
    }

    private fun fileName(uri: Uri): String {
        val key = OpenableColumns.DISPLAY_NAME
        return context.contentResolver.query(uri, arrayOf(key), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }?.replace(Regex("""[\p{Cntrl}]"""), " ") ?: uri.lastPathSegment.orEmpty()
    }

    private fun readLimited(uri: Uri, limit: Int): ByteArray {
        val input = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
        return input.use {
            val out = ByteArrayOutputStream()
            val bytes = ByteArray(16384)
            while (true) {
                val count = it.read(bytes)
                if (count < 0) break
                if (out.size() + count > limit) throw PublishFailure("所选文件超过 ${limit / 1024} KB")
                out.write(bytes, 0, count)
            }
            out.toByteArray()
        }
    }

    private fun select(state: PublishSession, entry: LutLibrary.Entry): PublishSession {
        val lut = store.loadLut(entry) ?: throw PublishFailure("调色文件已失效，请重新导入")
        val edits = state.edits
        return state.copy(edits = edits.copy(lutEntry = entry, options = edits.options.copy(lut = lut)))
    }

    fun selectLut(entry: LutLibrary.Entry) = changeLibrary { select(it, entry) }

    fun importLut(uri: Uri) = changeLibrary(notifyCatalog = true) { state ->
        val name = LutLibrary.nameOf(fileName(uri))
        val text = readLimited(uri, LutStore.MAX_BYTES).toString(Charsets.UTF_8).removePrefix("\uFEFF")
        val entry = store.import(name, LutLibrary.CATEGORY_UNCATEGORIZED, text)
            ?: throw PublishFailure("请选择有效的三维 .cube 文件")
        select(state, entry)
    }

    fun importFolder(uri: Uri) = changeLibrary(notifyCatalog = true) { state ->
        val result = LutFolderImport.importTree(context.contentResolver, uri, store)
        val note = if (result.scanned == 0) "所选目录及一级子目录中没有可读的 .cube 文件"
            else "已导入 ${result.imported.distinctBy { it.id }.size} 款，失败 ${result.failed} 个"
        state.copy(message = note)
    }

    fun manageLut(entry: LutLibrary.Entry, newName: String?) = changeLibrary(notifyCatalog = true) { state ->
        val edits = state.edits
        if (newName == null) {
            store.delete(entry.id)
            if (settings.exportLutId == entry.id) {
                settings.exportLutId = null
                settings.exportLutName = null
            }
            if (edits.lutEntry?.id == entry.id) {
                state.copy(edits = edits.copy(lutEntry = null, options = edits.options.copy(lut = null)))
            } else state
        } else {
            val name = newName.trim().replace(Regex("""[\p{Cntrl}]"""), " ")
            if (name.isBlank() || !store.rename(entry.id, name)) throw PublishFailure("请检查调色文件名")
            if (settings.exportLutId == entry.id) settings.exportLutName = name
            if (edits.lutEntry?.id == entry.id) state.copy(edits = edits.copy(lutEntry = entry.copy(name = name)))
            else state
        }
    }

    fun importCurve(uri: Uri) = changeLibrary { state ->
        val preset = Np3.parse(readLimited(uri, Np3.MAX_BYTES))?.takeIf { it.hasCurve }
            ?: throw PublishFailure("此文件没有可识别的 NP3 色调曲线")
        val name = preset.name.ifBlank { Np3.nameFromFile(fileName(uri)) }
        state.copy(
            edits = state.edits.copy(curveName = name, options = state.edits.options.copy(np3Curve = preset.curve)),
            message = if (Np3Curve.isIdentity(preset.curve)) "这条曲线接近原始影调" else null,
        )
    }

    fun importLogo(uri: Uri) = changeLibrary { state ->
        val bitmap = PublishRenderer.decode(ImageDecoder.createSource(context.contentResolver, uri), 768)
        // 水印图片持久化至 filesDir/watermarks，避免 cacheDir 48 小时清理后历史配方找不到素材
        val watermarkDir = File(context.filesDir, "watermarks").apply { mkdirs() }
        val file = File.createTempFile("mark_", ".png", watermarkDir)
        try {
            if (!file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }) {
                throw PublishFailure("水印图读取失败")
            }
        } catch (e: Throwable) {
            file.delete()
            throw e
        } finally {
            bitmap.recycle()
        }
        val mark = state.edits.mark.copy(imagePath = file.path, text = null, sizeRatio = .18f)
        state.copy(edits = state.edits.copy(mark = mark))
    }

    fun start(save: Boolean) {
        val state = _session.value
        val draft = state.draft ?: return
        if (draft.items.isEmpty() || state.busy || _progress.value != null) return
        rememberEdits()

        // 在任务创建瞬间冻结每张照片各自的来源与完整配方，前台、暂停恢复、重试与 Worker 严格共用同一份计划
        val frozenItems = draft.items.toList()
        val frozenEdits = frozenItems.map { item -> effectiveEditsFor(item, state.edits) }
        val summary = summarizeBatchShare(frozenItems) { item ->
            val idx = frozenItems.indexOf(item)
            frozenEdits.getOrElse(idx) { state.edits }
        }
        val id = jobStore.newId()
        val directory = settings.savePath
        activeBatch = ActiveExportBatch(
            id = id,
            items = frozenItems,
            itemEdits = frozenEdits,
            save = save,
            directory = directory,
            keepGpsAny = summary.keepGpsAny,
        )
        queue = ExportQueue(frozenItems.map { it.fileName })
        jobStore.create(id, save, directory, frozenItems, state.edits, frozenEdits)
        _progress.value = PublishProgress(
            batchId = id,
            save = save,
            directory = directory,
            total = frozenItems.size,
            done = 0,
            failed = 0,
            keepGpsAny = summary.keepGpsAny,
        )
        runQueue()
    }

    private fun runQueue() {
        val batch = activeBatch ?: return
        val tasks = queue ?: return
        val progress = _progress.value ?: return
        if (batchJob?.isActive == true) return
        tasks.reset()
        batchJob = viewModelScope.launch {
            val remaining = tasks.snapshot().filter { it.state == ExportQueue.State.QUEUED }
            for (task in remaining) {
                if (tasks.shouldStop()) break
                tasks.start(task.index)
                jobStore.update(batch.id, tasks.snapshot())
                _progress.value = progress.copy(
                    active = task.name,
                    done = tasks.doneCount(),
                    failed = tasks.failedCount(),
                    paused = false,
                    pausing = false,
                    finished = false,
                    failures = emptyList(),
                    launchShare = false,
                    refreshAlbum = false,
                )
                try {
                    val item = batch.items[task.index]
                    val itemEdits = batch.itemEdits[task.index]
                    val output = withContext(Dispatchers.IO) {
                        files.output(item, itemEdits, batch.save, batch.directory)
                    }
                    outputs[task.index] = output
                    tasks.finish(task.index, true)
                } catch (e: Throwable) {
                    val reason = publishError(e)
                    currentCoroutineContext().ensureActive()
                    if (e is SecurityException) accessFailures += task.index
                    tasks.finish(task.index, false, reason)
                }
                jobStore.update(batch.id, tasks.snapshot())
            }
            val paused = !tasks.cancelled && tasks.pauseAfterCurrent && tasks.activeCount() > 0
            val finished = !paused
            val failedItems = accessFailures.mapNotNull { batch.items.getOrNull(it) }
            _progress.value = progress.copy(
                done = tasks.doneCount(),
                failed = tasks.failedCount(),
                active = null,
                paused = paused,
                pausing = false,
                stopping = tasks.cancelled,
                finished = finished,
                failures = tasks.snapshot().filter { it.state == ExportQueue.State.FAILED },
                missing = outputs.values.count { it.gps == GpsPresence.MISSING },
                unreadable = outputs.values.count { it.gps == GpsPresence.UNREADABLE },
                optimized = outputs.values.count { it.remuxed == true },
                videoTotal = outputs.values.count { it.remuxed != null },
                accessFailures = accessFailures.toSet(),
                accessFailureItems = failedItems,
                launchShare = finished && !batch.save && tasks.doneCount() == batch.items.size && !tasks.cancelled,
                refreshAlbum = finished && batch.save && outputs.isNotEmpty(),
            )
            if (finished) {
                jobStore.remove(batch.id)
            }
        }
    }

    fun pause() {
        if (queue?.requestPause() == true) _progress.update { it?.copy(pausing = true) }
    }

    fun resume() = runQueue()

    fun stop() {
        queue?.cancel()
        activeBatch?.id?.let(jobStore::remove)
        _progress.update {
            it?.copy(
                stopping = true,
                paused = false,
                finished = it.paused,
                refreshAlbum = it.paused && it.save && it.done > 0,
            )
        }
    }

    fun retry() {
        if (_progress.value?.finished != true) return
        if (queue?.cancelled == true) {
            val tasks = queue ?: return
            tasks.snapshot().filter { it.state == ExportQueue.State.QUEUED }.forEach { tasks.skip(it.index) }
        }
        accessFailures.clear()
        if ((queue?.retryFailed() ?: 0) > 0) runQueue()
    }

    fun consumeRefresh() = _progress.update { it?.copy(refreshAlbum = false) }

    fun shareOutputs(): List<PublishOutput> {
        _progress.update { it?.copy(launchShare = false) }
        return outputs.values.toList()
    }

    fun discardResults() {
        outputs.clear()
        accessFailures.clear()
        queue = null
        activeBatch?.id?.let(jobStore::remove)
        activeBatch = null
        _progress.value = null
    }
}
