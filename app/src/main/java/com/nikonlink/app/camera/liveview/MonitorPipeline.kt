package com.nikonlink.app.camera.liveview

import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** 输入源无关的轻量帧检查。直方图和曝光辅助仍由当前 LiveView 管线负责。 */
@Singleton
class MonitorPipeline @Inject constructor() {
    fun decodeDimensions(frames: Flow<MonitorFrame>): Flow<MonitorFrameInfo> =
        frames.map { frame ->
            val size = withContext(Dispatchers.Default) {
                BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { options ->
                    BitmapFactory.decodeByteArray(frame.data, 0, frame.data.size, options)
                }
            }
            MonitorFrameInfo(
                frame = frame,
                width = size.outWidth.coerceAtLeast(0),
                height = size.outHeight.coerceAtLeast(0)
            )
        }
}

data class MonitorFrameInfo(
    val frame: MonitorFrame,
    val width: Int,
    val height: Int
)
