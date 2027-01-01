package com.nikonlink.app.camera.liveview

import kotlinx.coroutines.flow.Flow

/** 监看输入源。相机 Live View、UVC 和 HDMI 采集设备共用这一层的帧契约。 */
interface MonitorSource {
    val id: String
    val frames: Flow<MonitorFrame>
    suspend fun start(): Boolean
    suspend fun stop()
}

data class MonitorFrame(
    val data: ByteArray,
    val timestamp: Long,
    val sourceId: String,
    val latencyMs: Long? = null
)
