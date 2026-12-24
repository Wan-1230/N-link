package com.nikonlink.app.camera.gallery.export

import java.io.File
import java.util.Locale

/**
 * LUT 库落盘（PRD v4.1 FR-60）：`filesDir/luts/` 下 `<id>.cube` + `index.tsv`。
 *
 * 纯 `java.io.File` 实现，不依赖 Android Context —— 可直接在 JVM 单测里用临时目录验证。
 * 旧版单文件 `active.cube` 由 [migrateLegacy] 迁入库（保留 `exportLutName` 显示名）。
 */
class LutStore(val root: File) {

    private val indexFile: File get() = File(root, INDEX_FILE)

    companion object {
        const val INDEX_FILE = "index.tsv"
        const val MAX_BYTES = 5 * 1024 * 1024
        private const val LEGACY_ACTIVE = "active.cube"
        private const val LEGACY_BACKUP = "active.cube.legacy"

        fun idFile(root: File, id: String): File = File(root, "$id.cube")

        fun validate(text: String): CubeLut? {
            if (text.isEmpty() || text.length > MAX_BYTES) return null
            return CubeLut.parse(text)
        }
    }

    fun list(): List<LutLibrary.Entry> =
        if (indexFile.isFile) LutLibrary.parse(indexFile.readText()) else emptyList()

    /** 导入（或覆盖同内容条目）。返回条目；内容非法（非 .cube / 超过 5MB）返回 null。 */
    fun import(name: String, category: String, text: String): LutLibrary.Entry? {
        val parsed = validate(text) ?: return null
        root.mkdirs()
        val id = LutLibrary.contentId(text)
        val file = idFile(root, id)
        if (!file.isFile) file.writeText(text)
        val entry = LutLibrary.Entry(
            id = id,
            name = name.ifBlank { "未命名" },
            category = category.ifBlank { LutLibrary.CATEGORY_UNCATEGORIZED },
            size = parsed.size,
            bytes = text.toByteArray(Charsets.UTF_8).size
        )
        saveIndex(LutLibrary.upsert(list(), entry))
        return entry
    }

    fun read(entry: LutLibrary.Entry): String? =
        idFile(root, entry.id).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }

    fun loadLut(entry: LutLibrary.Entry): CubeLut? = read(entry)?.let { CubeLut.parse(it) }

    fun delete(id: String): Boolean {
        idFile(root, id).delete()
        saveIndex(LutLibrary.remove(list(), id))
        return true
    }

    fun rename(id: String, newName: String): Boolean {
        val cur = list()
        val idx = cur.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val next = cur.toMutableList()
        next[idx] = next[idx].copy(name = newName.ifBlank { next[idx].name })
        saveIndex(next.sortedWith(compareBy({ it.category }, { it.name })))
        return true
    }

    /** 清空库（删除索引与所有条目文件）。 */
    fun clear() {
        list().forEach { idFile(root, it.id).delete() }
        indexFile.delete()
    }

    /**
     * 旧版单文件 `active.cube` → 库。
     * 只在库里没有任何条目时迁移，且保留 `active.cube`（旧路径仍可读），避免回退时丢 LUT。
     */
    fun migrateLegacy(displayName: String?): LutLibrary.Entry? {
        val legacy = File(root, LEGACY_ACTIVE)
        if (!legacy.isFile) return null
        if (list().isNotEmpty()) return null
        val text = runCatching { legacy.readText() }.getOrNull() ?: return null
        val entry = import(displayName?.takeIf { it.isNotBlank() } ?: "已导入 LUT", LutLibrary.CATEGORY_UNCATEGORIZED, text)
        runCatching { legacy.renameTo(File(root, LEGACY_BACKUP)) }
        return entry
    }

    private fun saveIndex(entries: List<LutLibrary.Entry>) {
        root.mkdirs()
        indexFile.writeText(LutLibrary.serialize(entries))
    }

    /** 供 UI：按分类分组（未分类排最后）。 */
    fun grouped(): List<Pair<String, List<LutLibrary.Entry>>> = LutLibrary.byCategory(list())

    fun count(): Int = list().size

    fun totalBytes(): Int = list().sumOf { it.bytes }

    @Suppress("unused")
    private fun lower(s: String) = s.lowercase(Locale.ROOT)
}
