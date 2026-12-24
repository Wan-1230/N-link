package com.nikonlink.app.camera.share

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.camera.gallery.export.LutStore

/**
 * FR-60：从 SAF 文件夹（OpenDocumentTree）导入 .cube 到 LUT 库。
 *
 * - 一级子目录 = 分类（更深层忽略，与规划一致「一级子目录=分类」）；
 * - 根下文件归「未分类」；
 * - 每个文件 ≤5MB、必须是合法 .cube（LutStore.validate），失败计数不中断；
 * - 用 DocumentsContract 直接遍历，不引 documentfile 依赖。
 */
object LutFolderImport {

    data class Result(val imported: List<LutLibrary.Entry>, val failed: Int, val scanned: Int)

    private const val MAX_DEPTH = 2

    fun importTree(resolver: ContentResolver, treeUri: Uri, store: LutStore): Result {
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return Result(emptyList(), 0, 0)
        val out = ArrayList<LutLibrary.Entry>()
        var failed = 0
        var scanned = 0

        fun walk(docId: String, category: String, depth: Int) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            val cursor = runCatching { resolver.query(childrenUri, cols, null, null, null) }.getOrNull() ?: return
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth + 1 < MAX_DEPTH + 1 && depth < 1) {
                            // 仅根下的一级目录算分类；更深层不进入
                            walk(id, name, depth + 1)
                        }
                        continue
                    }
                    if (!name.endsWith(".cube", ignoreCase = true)) continue
                    scanned++
                    val text = runCatching {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        resolver.openInputStream(docUri)?.use { input ->
                            input.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        }
                    }.getOrNull()
                    if (text == null) {
                        failed++
                        continue
                    }
                    val entry = store.import(LutLibrary.nameOf(name), category, text)
                    if (entry == null) failed++ else out.add(entry)
                }
            }
        }

        walk(rootId, LutLibrary.CATEGORY_UNCATEGORIZED, 0)
        return Result(out, failed, scanned)
    }
}
