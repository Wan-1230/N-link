package com.nikonlink.app.camera.liveview

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MonitorPipelineTest {
    @Test
    fun decodeDimensionsKeepsSourceMetadata() = runBlocking {
        val bitmap = Bitmap.createBitmap(17, 11, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawColor(Color.YELLOW)
        val bytes = java.io.ByteArrayOutputStream().also {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)
        }.toByteArray()
        bitmap.recycle()

        val frame = MonitorFrame(bytes, 123L, "test", 7L)
        val decoded = MonitorPipeline().decodeDimensions(flowOf(frame)).first()

        assertEquals(frame, decoded.frame)
        assertEquals(17, decoded.width)
        assertEquals(11, decoded.height)
    }
}
