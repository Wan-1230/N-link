package com.nikonlink.app.shared.ui.glass

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * FR-60~86：v4.1 全部闸门**默认开**、可独立关闭，且不影响既有闸门。
 *
 * 默认值在 2026-12-26 按操作者指令从「全关」改为「全开」。
 * 保留闸门的意义变成「出问题时可单项回退到 v3.5.0 路径」，
 * 所以这里改为验证：默认开 + 每项可独立关 + 互不连带。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UiFlagsV41Test {

    private lateinit var ctx: Context

    private val v41Gates = listOf(
        UiFlags.LUT_LIBRARY to UiFlags::lutLibraryEnabled,
        UiFlags.LV_LUT to UiFlags::lvLutEnabled,
        UiFlags.EXPORT_TEMPLATES to UiFlags::exportTemplatesEnabled,
        UiFlags.EXPORT_CUSTOM_WATERMARK to UiFlags::exportCustomWatermarkEnabled,
        UiFlags.CROP_EXPORT to UiFlags::cropExportEnabled,
        UiFlags.EXPORT_GRAIN to UiFlags::exportGrainEnabled,
        UiFlags.AF_ECHO_RECT to UiFlags::afEchoRectEnabled,
        UiFlags.BATCH_EXPORT to UiFlags::batchExportEnabled,
        UiFlags.PROGRESSIVE_HEADER to UiFlags::progressiveHeaderEnabled,
        UiFlags.ADAPTIVE_CHUNK to UiFlags::adaptiveChunkEnabled,
        UiFlags.AP_LV_PROFILE_TIER to UiFlags::apLvProfileTierEnabled,
        UiFlags.TRANSFER_LV_POLICY to UiFlags::transferLvPolicyEnabled
    )

    @Before
    fun setUp() {
        ctx = org.robolectric.RuntimeEnvironment.getApplication()
        UiFlags.prefs(ctx).edit().clear().commit()
    }

    @Test
    fun `全部 v4-1 闸门默认开`() {
        v41Gates.forEach { (key, read) ->
            assertTrue("$key 应默认开", read(ctx))
        }
    }

    @Test
    fun `每个闸门可独立关闭且互不影响`() {
        v41Gates.forEach { (key, read) ->
            UiFlags.set(ctx, key, false)
            assertFalse("$key 关", read(ctx))
            // 其它闸门仍应保持默认开（除非之前被关过）
            v41Gates.filter { it.first != key }.forEach { (other, otherRead) ->
                assertTrue("$key 关闭不应连带关闭 $other", otherRead(ctx))
            }
            UiFlags.set(ctx, key, true)
            assertTrue("$key 开", read(ctx))
        }
    }

    @Test
    fun `既有闸门不受 v4-1 影响`() {
        // v3.5.0 起默认开的这几项
        assertTrue(UiFlags.toneToolsEnabled(ctx))
        assertTrue(UiFlags.rawPairEnabled(ctx))
        assertTrue(UiFlags.protectSelectEnabled(ctx))
        // 关闭 v4.1 全部闸门后，既有闸门语义不变
        v41Gates.forEach { (key, _) -> UiFlags.set(ctx, key, false) }
        assertTrue(UiFlags.toneToolsEnabled(ctx))
        assertTrue(UiFlags.rawPairEnabled(ctx))
    }

    @Test
    fun `闸门 key 互不重复`() {
        val keys = v41Gates.map { it.first }
        assertTrue(keys.distinct().size == keys.size)
        v41Gates.forEach { (key, _) -> assertTrue(key.startsWith("v41_")) }
    }
}
