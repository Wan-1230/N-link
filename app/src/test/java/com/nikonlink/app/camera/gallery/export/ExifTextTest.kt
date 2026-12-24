package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** FR-61：EXIF 槽位文本规范化（日期形态 / 空值清理 / 页脚拼装）。 */
class ExifTextTest {

    @Test
    fun `标准 EXIF 日期转短横并与时间分离`() {
        // 相机的标准形态：日期用冒号、时间用空格
        assertEquals("2026-12-25", ExifText.date("2026:12:25 14:03:11"))
    }

    @Test
    fun `ISO 8601 形态按 T 切分`() {
        assertEquals("2026-12-25", ExifText.date("2026-12-25T14:03:11"))
    }

    @Test
    fun `只有日期也能用`() {
        assertEquals("2026-12-25", ExifText.date("2026-12-25"))
        assertEquals("2026-12-25", ExifText.date("2026:12:25"))
    }

    @Test
    fun `脏数据与空值返回 null 而不是画占位`() {
        assertNull(ExifText.date(null))
        assertNull(ExifText.date(""))
        assertNull(ExifText.date("   "))
        assertNull(ExifText.date("null"))
        assertNull(ExifText.date("?"))
        // 太短的不当作日期（短于 yyyy-MM-dd）
        assertNull(ExifText.date("2026"))
    }

    @Test
    fun `前后空白被裁掉`() {
        assertEquals("2026-12-25", ExifText.date("  2026:12:25 14:03:11  "))
    }

    @Test
    fun `clean 把空串与字面 null 都视为没有`() {
        assertNull(ExifText.clean(null))
        assertNull(ExifText.clean(""))
        assertNull(ExifText.clean("   "))
        assertNull(ExifText.clean("NULL"))
        assertEquals("NIKON Z 8", ExifText.clean("  NIKON Z 8 "))
    }

    @Test
    fun `页脚两段都有时用双空格分隔`() {
        assertEquals("2026-12-25  Film-07", ExifText.footLine("2026-12-25", "Film-07"))
    }

    @Test
    fun `页脚只有一段时不出现多余分隔`() {
        assertEquals("2026-12-25", ExifText.footLine("2026-12-25", null))
        assertEquals("Film-07", ExifText.footLine(null, "Film-07"))
        assertEquals("Film-07", ExifText.footLine("  ", "Film-07"))
    }

    @Test
    fun `页脚两段都没有时返回空串而不是 null`() {
        // 空串让调用方只需一个 isBlank() 判断，不用同时处理 null 与空串
        assertEquals("", ExifText.footLine(null, null))
        assertEquals("", ExifText.footLine("", "null"))
    }
}
