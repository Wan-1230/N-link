package com.nikonlink.app.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nikonlink.app.camera.gallery.CameraFile
import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.PreviewShareExporter.GpsPresence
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.work.WorkManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Inject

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
)

internal data class PublishProgress(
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
    val launchShare: Boolean = false,
    val refreshAlbum: Boolean = false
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

@HiltViewModel
internal class PublishViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: AppSettings,
    private val files: PublishFiles,
    private val jobStore: ExportJobStore
) : ViewModel() {
    private val store = LutStore(File(context.filesDir, "luts"))
    private val historyStore = ColorEditHistoryStore(File(context.filesDir, "color_edit_history.json"))
    private val timelines = mutableMapOf<String, PhotoUndoTimeline>()
    private val _session = MutableStateFlow(PublishSession())
    val session = _session.asStateFlow()
    private val _history = MutableStateFlow(historyStore.history())
    val history = _history.asStateFlow()
    private val _progress = MutableStateFlow<PublishProgress?>(null)
    val progress = _progress.asStateFlow()
    private var libraryJob: Job? = null
    private var batchJob: Job? = null
    private var requested: ShareDraft? = null
    private var queue: ExportQueue? = null
    private var jobId: String? = null
    private val outputs = sortedMapOf<Int, PublishOutput>()
    private val accessFailures = mutableSetOf<Int>()

    private fun currentItem(state: PublishSession = _session.value): ShareDraft.ShareItem? {
        val draft = state.draft ?: return null
        if (draft.items.isEmpty()) return null
        return draft.items[state.currentIndex.coerceIn(draft.items.indices)]
    }

    private fun timelineFor(item: ShareDraft.ShareItem, fallback: PublishEdits): PhotoUndoTimeline {
        val key = photoEditKey(item)
        return timelines.getOrPut(key) { PhotoUndoTimeline(fallback) }
    }

    private fun recordPhotoHistoryAsync(item: ShareDraft.ShareItem, edits: PublishEdits, steps: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = historyStore.recordEdit(item, edits, steps)
            _history.value = updated
        }
    }

    fun open(draft: ShareDraft) {
        if (requested == draft && _session.value.draft == draft) return
        // 若正在进行另一份草稿，只清理未开始的导出结果，不丢弃持久化双层历史
        if (batchJob?.isActive != true) {
            libraryJob?.cancel()
            discardResults()
        }
        requested = draft
        libraryJob = viewModelScope.launch {
            val initial = try {
                withContext(Dispatchers.IO) {
                    files.prepare()
                    val migrated = store.migrateLegacy(settings.exportLutName)
                    if (migrated != null && settings.exportLutId == null) settings.exportLutId = migrated.id
                    val entries = store.list()
                    val firstItem = draft.items.firstOrNull()
                    val defaultEdits = if (draft.items.any { it.editable }) PublishEdits.restore(settings, store, entries)
                        else PublishEdits(quality = PublishQuality.ORIGINAL)

                    // 为草稿中每张照片加载其独立的第一层编辑历史（若无历史则继承默认参数）
                    draft.items.forEach { item ->
                        val key = photoEditKey(item)
                        if (key !in timelines) {
                            val saved = historyStore.recipeFor(key)?.toPublishEdits(store, entries)
                            val initialForItem = saved ?: if (item.editable) defaultEdits
                                else PublishEdits(quality = PublishQuality.ORIGINAL)
                            timelines[key] = PhotoUndoTimeline(initialForItem)
                        }
                    }

                    val activeTimeline = firstItem?.let { timelineFor(it, defaultEdits) }
                    val edits = activeTimeline?.current ?: defaultEdits
                    if (firstItem != null) {
                        val updated = historyStore.recordEdit(firstItem, edits, activeTimeline?.stepCount ?: 1)
                        _history.value = updated
                    }
                    val missing = settings.exportLutId != null && edits.lutEntry == null && !edits.original
                    PublishSession(
                        draft = draft,
                        edits = edits,
                        library = entries,
                        message = if (missing) "原调色文件不可读，请重新选择" else null,
                        currentIndex = 0,
                        activeTool = null,
                        canUndo = activeTimeline?.canUndo == true,
                        canRedo = activeTimeline?.canRedo == true,
                        stepIndex = activeTimeline?.stepIndex ?: 1,
                        stepCount = activeTimeline?.stepCount ?: 1,
                    )
                }
            } catch (e: Throwable) {
                val quality = if (draft.items.any { it.editable }) PublishQuality.STANDARD else PublishQuality.ORIGINAL
                PublishSession(draft, PublishEdits(quality), message = publishError(e))
            }
            _session.value = initial
        }
    }

    fun close() {
        val active = batchJob?.isActive == true
        libraryJob?.cancel()
        batchJob?.cancel()
        if (active) {
            val recoveryId = jobId
            recoveryId?.let { ExportRecoveryWorker.schedule(WorkManager.getInstance(context), it) }
            jobId = null
        } else {
            jobId?.let(jobStore::remove)
        }
        requested = null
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
        _session.update {
            it.copy(
                currentIndex = nextIndex,
                edits = nextEdits,
                activeTool = nextTool,
                canUndo = timeline.canUndo,
                canRedo = timeline.canRedo,
                stepIndex = timeline.stepIndex,
                stepCount = timeline.stepCount,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            historyStore.markActive(photoEditKey(item))
        }
    }

    fun setTool(tool: PublishTool?) {
        if (tool == null) rememberEdits()
        _session.update { it.copy(activeTool = tool) }
    }

    fun edit(edits: PublishEdits) {
        if (_progress.value != null || _session.value.busy) return
        val item = currentItem()
        if (item == null) {
            _session.update { it.copy(edits = edits) }
            return
        }
        val timeline = timelineFor(item, _session.value.edits)
        timeline.push(edits)
        _session.update {
            it.copy(
                edits = edits,
                canUndo = timeline.canUndo,
                canRedo = timeline.canRedo,
                stepIndex = timeline.stepIndex,
                stepCount = timeline.stepCount,
            )
        }
        recordPhotoHistoryAsync(item, edits, timeline.stepCount)
    }

    fun undo() {
        if (_progress.value != null || _session.value.busy) return
        val item = currentItem() ?: return
        val timeline = timelines[photoEditKey(item)] ?: return
        val previous = timeline.undo() ?: return
        _session.update {
            it.copy(
                edits = previous,
                canUndo = timeline.canUndo,
                canRedo = timeline.canRedo,
                stepIndex = timeline.stepIndex,
                stepCount = timeline.stepCount,
            )
        }
        recordPhotoHistoryAsync(item, previous, timeline.stepCount)
    }

    fun redo() {
        if (_progress.value != null || _session.value.busy) return
        val item = currentItem() ?: return
        val timeline = timelines[photoEditKey(item)] ?: return
        val next = timeline.redo() ?: return
        _session.update {
            it.copy(
                edits = next,
                canUndo = timeline.canUndo,
                canRedo = timeline.canRedo,
                stepIndex = timeline.stepIndex,
                stepCount = timeline.stepCount,
            )
        }
        recordPhotoHistoryAsync(item, next, timeline.stepCount)
    }

    /** 多图批量编辑时，一键把当前照片的参数同步应用到本批其余可编辑照片。 */
    fun applyCurrentEditsToAll() {
        val state = _session.value
        val draft = state.draft ?: return
        if (draft.items.size <= 1 || state.busy || _progress.value != null) return
        val source = state.edits
        var applied = 0
        draft.items.forEach { item ->
            if (item.editable) {
                val tl = timelineFor(item, source)
                tl.push(source)
                recordPhotoHistoryAsync(item, source, tl.stepCount)
                applied++
            }
        }
        if (applied > 0) {
            _session.update { it.copy(message = "已将当前调色方案同步到本批 $applied 张照片") }
        }
    }

    /** 从第二层历史记录重新打开某张编辑过的照片（自动还原它的第一层专属参数）。 */
    fun openFromHistory(entry: EditedPhotoHistoryEntry, cameraPhotos: List<CameraFile>): ShareDraft? {
        val item = entry.toShareItem(cameraPhotos) ?: return null
        val origin = if (item.cameraFile != null) ShareDraft.Origin.CAMERA else ShareDraft.Origin.LOCAL
        val draft = ShareDraft(items = listOf(item), origin = origin)
        open(draft)
        return draft
    }

    /** 当应用重启或首次点进「调色」Tab 时，若存在上次活跃编辑照片则自动续接。 */
    fun tryAutoResume(cameraPhotos: List<CameraFile>): ShareDraft? {
        val existing = _session.value.draft
        if (existing != null && existing.count > 0) return existing
        val last = historyStore.lastActiveEntry() ?: return null
        return openFromHistory(last, cameraPhotos)
    }

    /** 从系统照片选择器直接导入一张本地照片进入调色工作台。 */
    fun openLocalUri(uri: Uri): ShareDraft {
        val name = fileName(uri).ifBlank { "IMG_${System.currentTimeMillis()}.JPG" }
        val item = ShareDraft.ShareItem(
            fileName = name,
            size = 0L,
            format = CameraFileFormat.JPEG,
            cameraFile = null,
            localUri = uri.toString(),
        )
        val draft = ShareDraft(items = listOf(item), origin = ShareDraft.Origin.LOCAL)
        open(draft)
        return draft
    }

    fun removeHistoryEntry(key: String) {
        timelines.remove(key)
        viewModelScope.launch(Dispatchers.IO) {
            _history.value = historyStore.remove(key)
        }
    }

    fun clearHistory() {
        timelines.clear()
        viewModelScope.launch(Dispatchers.IO) {
            _history.value = historyStore.clearAll()
        }
    }

    fun rememberEdits() {
        val edits = _session.value.edits
        if (!edits.original && !edits.lossless) edits.persist(settings)
        val item = currentItem() ?: return
        val steps = timelines[photoEditKey(item)]?.stepCount ?: 1
        recordPhotoHistoryAsync(item, edits, steps)
    }

    fun message(value: String?) = _session.update { it.copy(message = value) }

    suspend fun preview(item: ShareDraft.ShareItem, original: Boolean) =
        withContext(Dispatchers.IO) { files.preview(item, original) }

    private fun changeLibrary(block: suspend (PublishSession) -> PublishSession) {
        if (_session.value.busy || _progress.value != null) return
        val state = _session.value.copy(message = null)
        _session.value = state.copy(busy = true)
        libraryJob = viewModelScope.launch {
            try {
                val updated = withContext(Dispatchers.IO) { block(state).copy(library = store.list()) }
                val item = currentItem(updated)
                val finalState = if (item != null && updated.edits != state.edits) {
                    val tl = timelineFor(item, state.edits)
                    tl.push(updated.edits)
                    recordPhotoHistoryAsync(item, updated.edits, tl.stepCount)
                    updated.copy(
                        canUndo = tl.canUndo,
                        canRedo = tl.canRedo,
                        stepIndex = tl.stepIndex,
                        stepCount = tl.stepCount,
                    )
                } else updated
                _session.value = finalState
            } catch (e: Throwable) {
                val reason = publishError(e)
                val entries = withContext(Dispatchers.IO) { runCatching { store.list() }.getOrDefault(state.library) }
                _session.value = state.copy(library = entries, message = reason)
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

    fun importLut(uri: Uri) = changeLibrary { state ->
        val name = LutLibrary.nameOf(fileName(uri))
        val text = readLimited(uri, LutStore.MAX_BYTES).toString(Charsets.UTF_8).removePrefix("\uFEFF")
        val entry = store.import(name, LutLibrary.CATEGORY_UNCATEGORIZED, text)
            ?: throw PublishFailure("请选择有效的三维 .cube 文件")
        select(state, entry)
    }

    fun importFolder(uri: Uri) = changeLibrary { state ->
        val result = LutFolderImport.importTree(context.contentResolver, uri, store)
        val note = if (result.scanned == 0) "所选目录及一级子目录中没有可读的 .cube 文件"
            else "已导入 ${result.imported.distinctBy { it.id }.size} 款，失败 ${result.failed} 个"
        state.copy(message = note)
    }

    fun manageLut(entry: LutLibrary.Entry, newName: String?) = changeLibrary { state ->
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
            message = if (Np3Curve.isIdentity(preset.curve)) "这条曲线接近原始影调" else null
        )
    }

    fun importLogo(uri: Uri) = changeLibrary { state ->
        val bitmap = PublishRenderer.decode(ImageDecoder.createSource(context.contentResolver, uri), 768)
        val file = File.createTempFile("mark_", ".png", File(context.cacheDir, "publish"))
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
        queue = ExportQueue(draft.items.map { it.fileName })
        jobId = jobStore.newId()
        jobStore.create(jobId!!, save, settings.savePath, draft.items, state.edits)
        _progress.value = PublishProgress(save, settings.savePath, draft.count, 0, 0)
        runQueue()
    }

    private fun runQueue() {
        val state = _session.value
        val draft = state.draft ?: return
        val tasks = queue ?: return
        val progress = _progress.value ?: return
        if (batchJob?.isActive == true) return
        tasks.reset()
        batchJob = viewModelScope.launch {
            val remaining = tasks.snapshot().filter { it.state == ExportQueue.State.QUEUED }
            for (task in remaining) {
                if (tasks.shouldStop()) break
                tasks.start(task.index)
                jobId?.let { jobStore.update(it, tasks.snapshot()) }
                _progress.value = progress.copy(
                    active = task.name, done = tasks.doneCount(), failed = tasks.failedCount(),
                    paused = false, pausing = false, finished = false, failures = emptyList(),
                    launchShare = false, refreshAlbum = false
                )
                try {
                    val item = draft.items[task.index]
                    val itemEdits = timelines[photoEditKey(item)]?.current ?: state.edits
                    val output = withContext(Dispatchers.IO) {
                        files.output(item, itemEdits, progress.save, progress.directory)
                    }
                    outputs[task.index] = output
                    tasks.finish(task.index, true)
                } catch (e: Throwable) {
                    val reason = publishError(e)
                    currentCoroutineContext().ensureActive()
                    if (e is SecurityException) accessFailures += task.index
                    tasks.finish(task.index, false, reason)
                }
                jobId?.let { jobStore.update(it, tasks.snapshot()) }
            }
            val paused = !tasks.cancelled && tasks.pauseAfterCurrent && tasks.activeCount() > 0
            val finished = !paused
            _progress.value = progress.copy(
                done = tasks.doneCount(), failed = tasks.failedCount(), active = null, paused = paused,
                pausing = false, stopping = tasks.cancelled, finished = finished,
                failures = tasks.snapshot().filter { it.state == ExportQueue.State.FAILED },
                missing = outputs.values.count { it.gps == GpsPresence.MISSING },
                unreadable = outputs.values.count { it.gps == GpsPresence.UNREADABLE },
                optimized = outputs.values.count { it.remuxed == true },
                videoTotal = outputs.values.count { it.remuxed != null },
                accessFailures = accessFailures.toSet(),
                launchShare = finished && !progress.save && tasks.doneCount() == draft.count && !tasks.cancelled,
                refreshAlbum = finished && progress.save && outputs.isNotEmpty()
            )
            if (finished) {
                jobId?.let(jobStore::remove)
                jobId = null
            }
        }
    }

    fun pause() {
        if (queue?.requestPause() == true) _progress.update { it?.copy(pausing = true) }
    }

    fun resume() = runQueue()

    fun stop() {
        queue?.cancel()
        jobId?.let(jobStore::remove)
        jobId = null
        _progress.update {
            it?.copy(stopping = true, paused = false, finished = it.paused,
                refreshAlbum = it.paused && it.save && it.done > 0)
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
        jobId?.let(jobStore::remove)
        jobId = null
        _progress.value = null
    }
}
