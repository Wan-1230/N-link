package com.nikonlink.app.camera.gallery.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * FR-62：无损裁剪可行性判定（纯几何）。
 *
 * 判据来自 transupp / jpegtran 语义：裁剪坐标相对**旋转后**图像，且必须 16 像素对齐。
 */
class LosslessCropPlanTest {

    @Test
    fun `16 对齐的矩形在 0 度下可无损`() {
        // 4000x3000 源图，裁 (160,160)-(1760,1360)
        val rect = CropMath.Rect(0.04f, 160f / 3000f, 0.44f, 1360f / 3000f)
        val plan = LosslessCropPlan.plan(rect, 0f, 4000, 3000)
        assertNotNull(plan)
        assertEquals(0, plan!!.rotate)
        assertEquals(0, plan.x % 16)
        assertEquals(0, plan.y % 16)
        assertEquals(0, plan.w % 16)
        assertEquals(0, plan.h % 16)
    }

    @Test
    fun `未对齐的矩形不可无损`() {
        val rect = CropMath.Rect(0f, 0f, 1000f / 4000f, 1000f / 3000f)
        assertNull(LosslessCropPlan.plan(rect, 0f, 4000, 3000))
    }

    @Test
    fun `非 90 倍数的角度不可无损`() {
        assertNull(LosslessCropPlan.plan(CropMath.FULL, 12f, 4000, 3000))
    }

    @Test
    fun `90 度转置后宽高交换 裁剪按旋转后的尺寸算`() {
        // 源 320x240，转 90° 后 240x320；裁 (0,0)-(240,320) 整幅
        val plan = LosslessCropPlan.plan(CropMath.FULL, 90f, 320, 240)
        assertNotNull(plan)
        assertEquals(90, plan!!.rotate)
        assertEquals(240, plan.w)
        assertEquals(320, plan.h)
    }

    @Test
    fun `270 度同样是转置`() {
        val plan = LosslessCropPlan.plan(CropMath.FULL, -90f, 320, 240)
        assertNotNull(plan)
        assertEquals(270, plan!!.rotate)
        assertEquals(240, plan.w)
        assertEquals(320, plan.h)
    }

    @Test
    fun `负角度被归一化`() {
        assertEquals(270, LosslessCropPlan.rightAngle(-90f))
        assertEquals(180, LosslessCropPlan.rightAngle(-180f))
        assertEquals(90, LosslessCropPlan.rightAngle(450f))
    }

    @Test
    fun `非法源尺寸返回 null`() {
        assertNull(LosslessCropPlan.plan(CropMath.FULL, 0f, 0, 0))
        assertNull(LosslessCropPlan.plan(CropMath.FULL, 0f, -1, 100))
    }

    @Test
    fun `空 rect 视为整幅`() {
        val plan = LosslessCropPlan.plan(null, 0f, 320, 240)
        assertNotNull(plan)
        assertEquals(0, plan!!.x)
        assertEquals(0, plan.y)
        assertEquals(320, plan.w)
        assertEquals(240, plan.h)
    }

    @Test
    fun `JVM 单测环境原生库不可用时不崩溃且返回 false`() {
        // JVM 上 System.loadLibrary 会失败 → available=false；crop 必须 gracefully 返回 false，
        // 调用方据此回退到重编码路径（不抛异常、不崩溃）。
        assertFalse(LosslessCrop.available)
        val tmpSrc = java.io.File.createTempFile("nl_src", ".jpg").apply { deleteOnExit() }
        val tmpDst = java.io.File.createTempFile("nl_dst", ".jpg").apply { deleteOnExit() }
        assertFalse(LosslessCrop.crop(tmpSrc, tmpDst, 0, 0, 16, 16, 0))
    }
}
