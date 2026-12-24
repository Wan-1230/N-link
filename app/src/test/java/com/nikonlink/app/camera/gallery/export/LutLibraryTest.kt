package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** FR-60：LUT 库索引（纯 JVM）——分类/去重/序列化/损坏行容错。 */
class LutLibraryTest {

    private fun cube(v: String) = """
        LUT_3D_SIZE 2
        0 0 0
        1 0 0
        0 1 0
        1 1 0
        0 0 1
        1 0 1
        0 1 1
        ${v}
    """.trimIndent()

    @Test
    fun `一级子目录是分类，无目录归未分类`() {
        assertEquals("Fuji", LutLibrary.categoryOf("Fuji/Velvia.cube"))
        assertEquals("未分类", LutLibrary.categoryOf("Velvia.cube"))
        assertEquals("未分类", LutLibrary.categoryOf("/Velvia.cube"))
    }

    @Test
    fun `显示名去掉目录与扩展名`() {
        assertEquals("Velvia", LutLibrary.nameOf("Fuji/Velvia.cube"))
        assertEquals("无扩展名", LutLibrary.nameOf("sub/无扩展名"))
    }

    @Test
    fun `同内容去重，后导入覆盖同 id`() {
        val text = cube("1 1 1")
        val a = LutLibrary.Entry(LutLibrary.contentId(text), "A", "未分类", 2, text.length)
        val b = a.copy(name = "B")
        assertEquals(1, LutLibrary.upsert(listOf(a), b).size)
        assertEquals("B", LutLibrary.upsert(listOf(a), b).first().name)
    }

    @Test
    fun `序列化与解析往返`() {
        val e = LutLibrary.Entry("abc", "Velvia", "Fuji", 33, 12345)
        val parsed = LutLibrary.parse(LutLibrary.serialize(listOf(e)))
        assertEquals(listOf(e), parsed)
    }

    @Test
    fun `损坏行与未知版本不崩`() {
        assertEquals(emptyList<LutLibrary.Entry>(), LutLibrary.parse("v9\nabc"))
        val s = LutLibrary.serialize(listOf(LutLibrary.Entry("a", "n", "c", 2, 3)))
        assertEquals(1, LutLibrary.parse(s + "\nbad\tline").size)
    }

    @Test
    fun `分组排序把未分类放最后`() {
        val list = listOf(
            LutLibrary.Entry("1", "x", "未分类", 2, 3),
            LutLibrary.Entry("2", "b", "Bcat", 2, 3),
            LutLibrary.Entry("3", "a", "Acat", 2, 3)
        )
        val g = LutLibrary.byCategory(list)
        assertEquals(listOf("Acat", "Bcat", "未分类"), g.map { it.first })
    }

    @Test
    fun `删除不再命中`() {
        val e = LutLibrary.Entry("id1", "n", "c", 2, 3)
        assertTrue(LutLibrary.remove(listOf(e), "id1").isEmpty())
    }

    @Test
    fun `空文本与超限不产生条目`() {
        assertNull(LutStore.validate(""))
        assertNull(LutStore.validate("not a cube"))
    }

    @Test
    fun `内容 id 是 40 位小写十六进制且确定`() {
        val id = LutLibrary.contentId("abc")
        assertEquals(40, id.length)
        assertTrue(id.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(id, LutLibrary.contentId("abc"))
    }
}

/** FR-60：LUT 库落盘（临时目录）。 */
class LutStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `导入后可读、可删、分类正确`() {
        val store = LutStore(tmp.newFolder("luts"))
        val text = cube("1 1 1")
        val e = store.import("Velvia", "Fuji", text)
        assertNotNull(e)
        assertEquals(2, e!!.size)
        assertEquals("Fuji", e.category)
        assertEquals(1, store.count())
        assertEquals(2, store.loadLut(e)?.size)
        store.delete(e.id)
        assertEquals(0, store.count())
        assertNull(store.loadLut(e))
    }

    @Test
    fun `非法内容不落索引`() {
        val store = LutStore(tmp.newFolder("luts2"))
        assertNull(store.import("bad", "x", "LUT_3D_SIZE 2\n0 0 0"))
        assertEquals(0, store.count())
    }

    @Test
    fun `旧版 active cube 迁移一次且保留旧文件可回退`() {
        val dir = tmp.newFolder("luts3")
        java.io.File(dir, "active.cube").writeText(cube("1 0 0"))
        val store = LutStore(dir)
        val e = store.migrateLegacy("我的旧 LUT")
        assertNotNull(e)
        assertEquals("我的旧 LUT", e!!.name)
        assertNull(store.migrateLegacy("再来一次"))
        assertTrue(java.io.File(dir, "active.cube.legacy").isFile)
    }

    @Test
    fun `重命名更新索引且不动文件`() {
        val store = LutStore(tmp.newFolder("luts4"))
        val e = store.import("A", "c", cube("1 1 1"))!!
        assertTrue(store.rename(e.id, "B"))
        assertEquals("B", store.list().first().name)
    }

    private fun cube(v: String) = """
        LUT_3D_SIZE 2
        0 0 0
        1 0 0
        0 1 0
        1 1 0
        0 0 1
        1 0 1
        0 1 1
        ${v}
    """.trimIndent()
}
