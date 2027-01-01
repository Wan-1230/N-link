package com.nikonlink.app.camera.liveview

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** 现有 LiveViewManager 的适配器，保证拍摄页继续复用原有命令和错误恢复逻辑。 */
@Singleton
class CameraLiveViewSource @Inject constructor(
    private val manager: LiveViewManager
) : MonitorSource {
    override val id: String = "camera-live-view"
    override val frames: Flow<MonitorFrame> = manager.latestFrame.map { frame ->
        MonitorFrame(frame.data, frame.timestamp, id, frame.latencyMs)
    }

    override suspend fun start(): Boolean = manager.startLiveView()

    override suspend fun stop() {
        manager.stopLiveView()
    }
}
