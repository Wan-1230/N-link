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
 * FR-60~86：v4.1 全部闸门默认关、可独立开关，且不影响既有闸门。
 * 这是「关闸 = 回到 v3.5.0 行为」的机器可验证口径。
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
    fun `全部 v4-1 闸门默认关`() {
        v41Gates.forEach { (key, read) ->
            assertFalse("$key 应默认关", read(ctx))
        }
    }

    @Test
    fun `每个闸门可独立开关且互不影响`() {
        v41Gates.forEach { (key, read) ->
            UiFlags.set(ctx, key, true)
            assertTrue("$key 开", read(ctx))
            // 其它闸门仍应保持关（除非之前被打开过）
            v41Gates.filter { it.first != key }.forEach { (other, otherRead) ->
                assertFalse("$key 打开不应连带打开 $other", otherRead(ctx))
            }
            UiFlags.set(ctx, key, false)
            assertFalse("$key 关", read(ctx))
        }
    }

    @Test
    fun `既有闸门不受 v4-1 影响`() {
        // v3.5.0 起默认开的这几项
        assertTrue(UiFlags.toneToolsEnabled(ctx))
        assertTrue(UiFlags.rawPairEnabled(ctx))
        assertTrue(UiFlags.protectSelectEnabled(ctx))
        // 打开 v4.1 全部闸门后，既有闸门语义不变
        v41Gates.forEach { (key, _) -> UiFlags.set(ctx, key, true) }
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
