package com.nikonlink.app.studio

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.AtomicFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nikonlink.app.camera.gallery.export.CubeLut
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.camera.gallery.export.LutStore
import com.nikonlink.app.camera.gallery.export.Np3
import com.nikonlink.app.shared.common.AppSettings
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

private val studioColorLock = Mutex()

/**
 * 调色库与调色工作台共享的 LUT 变更通知总线，保证在任一处导入、重命名或删除 LUT 后另一处立即同步。
 */
internal object StudioLutCatalogBus {
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()

    fun notifyChanged() {
        _revision.value = _revision.value + 1L
    }
}

private fun AppSettings.selectLut(entry: LutLibrary.Entry?) {
    exportLutId = entry?.id
    exportLutName = entry?.name
}

private fun LutStore.migrateSelection(settings: AppSettings) {
    if (settings.exportLutId != null || !File(root, "active.cube").isFile) return
    migrateLegacy(settings.exportLutName)?.let { settings.selectLut(it) }
}

internal suspend fun selectedStudioLut(context: Context, settings: AppSettings): CubeLut? = studioColorLock.withLock {
    val store = LutStore(File(context.filesDir, "luts"))
    store.migrateSelection(settings)
    val id = settings.exportLutId ?: return@withLock null
    val entry = store.list().firstOrNull { it.id == id } ?: return@withLock null
    store.loadLut(entry)
}

internal fun Context.studioNp3File() = AtomicFile(File(filesDir, "np3/active.np3"))

private fun String.singleLineLabel() = replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim()

@HiltViewModel
internal class StudioColorStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: AppSettings
) : ViewModel() {
    private val resolver = context.contentResolver
    private val store = LutStore(File(context.filesDir, "luts"))
    private val library = MutableStateFlow<List<LutLibrary.Entry>>(emptyList())
    val entries = library.asStateFlow()
    private val processing = MutableStateFlow(false)
    val busy = processing.asStateFlow()
    private var pendingOperations = 0

    private fun runOperation(operation: () -> String?) {
        pendingOperations++
        processing.value = true
        viewModelScope.launch {
            try {
                val message = studioColorLock.withLock {
                    withContext(Dispatchers.IO) {
                        store.migrateSelection(settings)
                        try {
                            operation()
                        } finally {
                            val next = store.list()
                            val selected = next.firstOrNull { it.id == settings.exportLutId }
                            if (selected != null && selected.name != settings.exportLutName) settings.selectLut(selected)
                            library.value = next
                            StudioLutCatalogBus.notifyChanged()
                        }
                    }
                }
                message?.let { context.prefNotice(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                context.prefNotice("文件访问已失效，请重新选择")
            } catch (_: Exception) {
                context.prefNotice("处理失败，请检查文件、权限和可用空间")
            } finally {
                pendingOperations--
                processing.value = pendingOperations > 0
            }
        }
    }

    fun refresh() {
        if (!processing.value) runOperation { null }
    }

    fun choose(entry: LutLibrary.Entry?) = runOperation {
        if (entry != null && store.loadLut(entry) == null) return@runOperation "调色文件损坏或缺失，请重新导入"
        settings.selectLut(entry)
        null
    }

    fun rename(entry: LutLibrary.Entry, label: String) = runOperation {
        if (store.rename(entry.id, label.singleLineLabel())) null else "此条目已移除"
    }

    fun delete(entry: LutLibrary.Entry) = runOperation {
        store.delete(entry.id)
        if (settings.exportLutId == entry.id) settings.selectLut(null)
        if (LutStore.idFile(store.root, entry.id).exists()) "条目已移除，缓存文件清理失败" else "已移除调色文件"
    }

    private fun displayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()?.singleLineLabel()

    // 提供方可能不返回长度。读取时也限制字节数，避免超大文件在格式校验前耗尽内存。
    private fun readLimited(uri: Uri, limit: Int): ByteArray? {
        val input = resolver.openInputStream(uri) ?: return null
        return input.use {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (output.size() + count > limit || count == 0) return null
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun importCube(uri: Uri, name: String, category: String): LutLibrary.Entry? {
        val bytes = readLimited(uri, LutStore.MAX_BYTES) ?: return null
        val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        return store.import(LutLibrary.nameOf(name.singleLineLabel()), category.singleLineLabel(), text)
    }

    fun importFiles(files: List<Uri>) = runOperation {
        var failed = 0
        val imported = mutableMapOf<String, LutLibrary.Entry>()
        for (uri in files) {
            val entry = runCatching {
                importCube(uri, displayName(uri) ?: "未命名.cube", LutLibrary.CATEGORY_UNCATEGORIZED)
            }.getOrNull()
            if (entry == null) failed++ else imported[entry.id] = entry
        }
        if (files.size == 1 && imported.size == 1) settings.selectLut(imported.values.first())
        importSummary(imported.size, failed)
    }

    fun importTree(tree: Uri) = runOperation {
        val imported = mutableSetOf<String>()
        var failed = 0
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        // 与 LutFolderImport 同样只遍历第一层分类，并复用单文件读取上限。
        fun scan(id: String, category: String?) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            val rows = resolver.query(children, projection, null, null, null) ?: error("无法读取目录")
            rows.use {
                while (it.moveToNext()) {
                    val child = it.getString(0) ?: continue
                    val name = it.getString(1) ?: continue
                    if (it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (category == null) runCatching { scan(child, name) }.onFailure { failed++ }
                    } else if (name.endsWith(".cube", ignoreCase = true)) {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, child)
                        val entry = runCatching { importCube(uri, name, category ?: LutLibrary.CATEGORY_UNCATEGORIZED) }.getOrNull()
                        if (entry == null) failed++ else imported.add(entry.id)
                    }
                }
            }
        }
        scan(DocumentsContract.getTreeDocumentId(tree), null)
        importSummary(imported.size, failed)
    }

    private fun importSummary(count: Int, failed: Int) = when {
        count == 0 && failed == 0 -> "此目录中未找到 .cube 文件"
        count == 0 -> "导入失败，请选择 5 MB 以内的 3D .cube 文件"
        failed > 0 -> "已导入或更新 $count 项，$failed 项读取失败"
        else -> "已导入或更新 $count 项"
    }

    fun importNp3(uri: Uri) = runOperation {
        val bytes = readLimited(uri, Np3.MAX_BYTES) ?: return@runOperation "请选择 256 KB 以内的 NP3 文件"
        val preset = Np3.parse(bytes) ?: return@runOperation "无法识别这个 NP3 文件"
        if (!preset.hasCurve) return@runOperation "文件中没有可用的 256 点色调曲线"
        val file = context.studioNp3File()
        file.baseFile.parentFile?.mkdirs()
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        settings.exportNp3Curve = preset.curve.joinToString(",")
        settings.exportNp3Name = preset.name.singleLineLabel().ifBlank {
            Np3.nameFromFile(displayName(uri).orEmpty())
        }
        "已导入并应用 NP3 色调曲线"
    }

    fun removeNp3() = runOperation {
        val file = context.studioNp3File()
        file.delete()
        if (file.baseFile.exists()) return@runOperation "清除失败，请重试"
        settings.exportNp3Name = null
        settings.exportNp3Curve = null
        null
    }
}
