package com.nikonlink.app.camera.gallery.export

import java.util.Locale

/**
 * LUT 库的纯 JVM 索引模型（PRD v4.1 FR-60）。
 *
 * - 一级子目录 = 分类（无子目录 = 未分类）；
 * - 索引以 TSV 存盘（不依赖 org.json，纯 JVM 可单测）；
 * - 去重按内容 SHA-1（同内容不同文件名只保留一条）；
 * - 只做索引/去重/分类，不碰 Bitmap、不读 Android Context。
 */
object LutLibrary {

    const val CATEGORY_UNCATEGORIZED = "未分类"
    const val INDEX_VERSION = "v1"
    private const val SEP = "\t"

    data class Entry(
        val id: String,
        val name: String,
        val category: String,
        val size: Int,
        val bytes: Int
    ) {
        val label: String get() = name
    }

    /** 一级子目录 = 分类；`relPath` 用 `/` 分隔，无目录时归「未分类」。 */
    fun categoryOf(relPath: String): String {
        val clean = relPath.trim().trimStart('/')
        val slash = clean.indexOf('/')
        if (slash <= 0) return CATEGORY_UNCATEGORIZED
        val first = clean.substring(0, slash)
        return first.ifBlank { CATEGORY_UNCATEGORIZED }
    }

    /** 从相对路径取显示名（去掉目录与扩展名）。 */
    fun nameOf(relPath: String): String {
        val base = relPath.substringAfterLast('/').substringAfterLast('\\')
        return base.substringBeforeLast('.', base).ifBlank { base }.ifBlank { "未命名" }
    }

    /**
     * SHA-1 十六进制（仅用于内容寻址与去重，不是安全用途）。
     * 纯 JVM 实现，不依赖 android.util 或 MessageDigest（后者在 Robolectric 之外也够用，
     * 但这里避免任何平台差异）。
     */
    fun contentId(text: String): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val msg = java.security.MessageDigest.getInstance("SHA-1").digest(bytes)
        val sb = StringBuilder(msg.size * 2)
        for (b in msg) sb.append(String.format(Locale.US, "%02x", b))
        return sb.toString()
    }

    /** 把新条目并入已有索引：同内容（id）覆盖同 id 的旧条目，不新增重复项。 */
    fun upsert(existing: List<Entry>, incoming: Entry): List<Entry> {
        val out = existing.toMutableList()
        val idx = out.indexOfFirst { it.id == incoming.id }
        if (idx >= 0) out[idx] = incoming else out.add(incoming)
        return out.sortedWith(compareBy({ it.category }, { it.name }))
    }

    fun remove(existing: List<Entry>, id: String): List<Entry> =
        existing.filterNot { it.id == id }

    fun byCategory(entries: List<Entry>): List<Pair<String, List<Entry>>> {
        val groups = entries.groupBy { it.category }
        val order = groups.keys.sortedWith(compareBy({ it == CATEGORY_UNCATEGORIZED }, { it }))
        return order.map { it to groups.getValue(it).sortedBy { e -> e.name.lowercase(Locale.ROOT) } }
    }

    fun serialize(entries: List<Entry>): String {
        val sb = StringBuilder()
        sb.append(INDEX_VERSION).append('\n')
        for (e in entries) {
            sb.append(e.id).append(SEP)
                .append(e.name.replace(SEP, " ")).append(SEP)
                .append(e.category.replace(SEP, " ")).append(SEP)
                .append(e.size).append(SEP)
                .append(e.bytes).append('\n')
        }
        return sb.toString()
    }

    /** 损坏行（缺列/非数字）静默跳过；未知版本返回空表。 */
    fun parse(text: String): List<Entry> {
        val lines = text.lineSequence().filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty() || lines[0].trim() != INDEX_VERSION) return emptyList()
        val out = ArrayList<Entry>(lines.size - 1)
        for (i in 1 until lines.size) {
            val p = lines[i].split(SEP)
            if (p.size < 5) continue
            val size = p[3].toIntOrNull() ?: continue
            val bytes = p[4].toIntOrNull() ?: continue
            if (p[0].isBlank()) continue
            out.add(Entry(p[0], p[1].ifBlank { "未命名" }, p[2].ifBlank { CATEGORY_UNCATEGORIZED }, size, bytes))
        }
        return out
    }
}
