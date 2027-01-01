package com.nikonlink.app.studio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nikonlink.app.camera.gallery.TransferManager
import com.nikonlink.app.camera.liveview.ApLvChannel
import com.nikonlink.app.camera.liveview.GridOverlay
import com.nikonlink.app.camera.liveview.LiveViewManager
import com.nikonlink.app.camera.liveview.LiveViewState
import com.nikonlink.app.camera.liveview.UsbLvChannel
import com.nikonlink.app.camera.liveview.WifiLvChannel
import com.nikonlink.app.camera.params.CameraParameterManager
import com.nikonlink.app.camera.params.PresetManager
import com.nikonlink.app.capture.IntervalConfig
import com.nikonlink.app.capture.RemoteShootingManager
import com.nikonlink.app.capture.RemoteShootingViewModel
import com.nikonlink.app.capture.ShootingState
import com.nikonlink.app.device.ap.ApConnectionService
import com.nikonlink.app.device.ptp.PtpSessionManager
import com.nikonlink.app.device.usb.UsbPtpManager
import com.nikonlink.app.shared.common.AppSettings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

internal enum class ShootLink(val label: String) {
    Offline("未连接"), Usb("USB"), AccessPoint("相机热点"), Wifi("无线局域网"), Conflict("多个连接");

    val ready get() = this != Offline && this != Conflict
}

internal enum class CaptureMode(val title: String) {
    Photo("照片"), Video("录像"), Timer("定时"), Interval("间隔"), Bulb("B 门")
}

internal data class CapturePlan(
    val delaySeconds: Int = 5,
    val intervalSeconds: Int = 5,
    val count: Int = 100,
    val bulbSeconds: Int,
    val timedBulb: Boolean = false,
)

/** 同一个 Activity 持有，切换取景布局或暂时离开时，机身的拍摄任务仍有唯一控制入口。 */
@HiltViewModel
internal class ShootSession @Inject constructor(
    private val streaming: LiveViewManager,
    private val shooting: RemoteShootingManager,
    private val properties: CameraParameterManager,
    private val transfers: TransferManager,
    val presets: PresetManager,
    val settings: AppSettings,
    private val usb: UsbPtpManager,
    private val ap: ApConnectionService,
    private val ptp: PtpSessionManager,
) : ViewModel() {
    private fun activeLink() = when {
        // 同时在线时快门优先走 USB，而参数优先走 AP，无法保证控制的是同一台。
        usb.isConnected() && ap.isConnected() -> ShootLink.Conflict
        usb.isConnected() -> ShootLink.Usb
        ap.isConnected() -> ShootLink.AccessPoint
        ptp.isConnected() -> ShootLink.Wifi
        else -> ShootLink.Offline
    }

    var link by mutableStateOf(activeLink())
        private set
    var mode by mutableStateOf(CaptureMode.Photo)
    var editingMode by mutableStateOf(CaptureMode.Photo)
    var plan by mutableStateOf(CapturePlan(bulbSeconds = settings.bulbDurationSeconds.coerceAtLeast(1)))
    var intervalActive by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf<String?>(null)
    var linked by mutableStateOf(settings.remoteDisplayMode == AppSettings.DISPLAY_MODE_LINKED)
        private set
    var monitor by mutableStateOf(ShootAids(settings))
    var followFocus by mutableStateOf(false)
    var focusSpeed by mutableStateOf(1)
    private var paused = false
    private var visible = false
    private var starting: Job? = null
    private var focusDrive: Job? = null
    private var photoHold by mutableStateOf<CompletableDeferred<Boolean>?>(null)
    val shutterHeld get() = photoHold != null

    init {
        viewModelScope.launch {
            combine(usb.usbState, ap.state, ptp.sessionState) { _, _, _ -> activeLink() }
                .collect { current ->
                    if (current != link) {
                        if (intervalActive) cancelInterval()
                        if (shooting.shootingState.value == ShootingState.TIMER_COUNTDOWN) {
                            shooting.cancelTimer()
                        }
                        endHold(takePhoto = false)
                        paused = false
                        followFocus = false
                        link = current
                    }
                }
        }
        // capture() 在间隔任务的每一帧都会写入 CAPTURING 再回 IDLE。
        viewModelScope.launch {
            shooting.intervalProgress.collect { progress ->
                if (intervalActive && progress.totalShots > 0 &&
                    progress.completedShots >= progress.totalShots
                ) {
                    intervalActive = false
                    if (progress.failedShots == 0) notice = "间隔拍摄完成，共 ${progress.totalShots} 张"
                }
            }
        }
    }

    fun enter() {
        visible = true
        linked = settings.remoteDisplayMode == AppSettings.DISPLAY_MODE_LINKED
        if (transfers.isBulkTransferRunning() && !streaming.isRunning()) {
            paused = true
            notice = "相册正在传输，可在传输完成后开启取景"
        }
        if (!paused && streaming.liveViewState.value != LiveViewState.RUNNING) startStream()
    }

    fun leave(rotating: Boolean) {
        endHold(takePhoto = false)
        if (rotating) return
        visible = false
        stopStream()
    }

    fun startStream() {
        if (!visible || !link.ready || link != activeLink()) return
        paused = false
        if (starting?.isActive == true || streaming.liveViewState.value == LiveViewState.STARTING) return
        val source = link
        starting = viewModelScope.launch {
            try {
                if (streaming.liveViewState.value == LiveViewState.ERROR) streaming.stopLiveView()
                streaming.startLiveView()
            } finally {
                // StartLiveView 正在等待机身验帧时也可能切走，等启动落定后再收回流。
                if (source != link || !visible || paused) {
                    stopStream()
                    if (visible && link.ready && !paused) {
                        starting = null
                        startStream()
                    }
                }
            }
        }
    }

    fun pauseStream() {
        paused = true
        stopStream()
    }

    private fun stopStream() {
        if (streaming.liveViewState.value == LiveViewState.STARTING) return
        if (streaming.liveViewState.value != LiveViewState.STOPPED) streaming.stopLiveView()
    }

    fun zoom(value: Float) = streaming.setZoom(value)

    fun selectGrid(value: GridOverlay) = streaming.setGridOverlay(value)

    fun halfPress() {
        if (!visible || busy || !link.ready || focusDrive?.isActive == true) return
        focusDrive = viewModelScope.launch {
            if (!shooting.halfPressFocus()) notice = "相机未响应，请检查对焦模式"
        }
    }

    // stopContinuousFocus() 会异步发送取消，不能等待。长按的 AF、快门和取消在同一协程依次执行。
    fun beginHold() {
        if (mode != CaptureMode.Photo || shutterHeld) return
        if (requiresBulb()) return
        val source = link
        val channel = when (source) {
            ShootLink.Usb -> UsbLvChannel(usb)
            ShootLink.AccessPoint -> ApLvChannel(ap)
            ShootLink.Wifi -> WifiLvChannel(ptp)
            else -> return
        }
        submit {
            val decision = CompletableDeferred<Boolean>()
            photoHold = decision
            try {
                while (!decision.isCompleted && visible && source == activeLink()) {
                    shooting.halfPressFocus()
                    // 同后端持续对焦周期，等待期间松手立即结束等待。
                    withTimeoutOrNull(1_200L) { decision.await() }
                }
                if (visible && source == activeLink() && decision.isCompleted && decision.await()) {
                    if (shooting.capture(autofocus = false)) null else "相机未完成拍摄，请检查机身状态"
                } else null
            } finally {
                photoHold = null
                if (channel.isConnected()) {
                    withContext(NonCancellable + Dispatchers.IO) { channel.afDriveCancel() }
                }
            }
        }
    }

    fun endHold(takePhoto: Boolean) {
        photoHold?.complete(takePhoto)
    }

    fun drive(direction: Int, speed: Int) {
        if (properties.paramsLocked.value) {
            notice = "参数已锁定，请先解锁"
            return
        }
        if (!visible || busy || !link.ready ||
            intervalActive || shooting.shootingState.value != ShootingState.IDLE || focusDrive?.isActive == true
        ) return
        focusDrive = viewModelScope.launch {
            if (!streaming.manualFocusDrive(direction, speed)) notice = "镜头未响应，请检查对焦开关和镜头支持"
        }
    }

    /** 只有接收指令后才保存画面模式。这也决定录像时后端是否允许机身暂停推帧。 */
    fun displayMode(useLinked: Boolean) = submit {
        if (shooting.setCameraDisplayMode(!useLinked)) {
            settings.remoteDisplayMode =
                if (useLinked) AppSettings.DISPLAY_MODE_LINKED else AppSettings.DISPLAY_MODE_REMOTE
            linked = useLinked
        }
        null
    }

    fun refresh() = submit {
        properties.readAllParameters()
        shooting.refreshCameraStatus()
        null
    }

    fun changeParameters(operation: suspend (CameraParameterManager) -> String) = submit {
        if (properties.paramsLocked.value) "参数已锁定，请先解锁"
        else withContext(Dispatchers.IO) { operation(properties) }
    }

    fun selectMode(value: CaptureMode, open: (ShootPanel) -> Unit) {
        editingMode = value
        if (mode == value || value == CaptureMode.Timer || value == CaptureMode.Bulb ||
            value == CaptureMode.Interval
        ) {
            open(ShootPanel.Capture)
        } else mode = value
    }

    fun shutter(remote: RemoteShootingViewModel) {
        if (intervalActive) {
            cancelInterval()
            return
        }
        when (shooting.shootingState.value) {
            ShootingState.TIMER_COUNTDOWN -> remote.cancelTimer()
            ShootingState.INTERVAL_SHOOTING -> cancelInterval()
            ShootingState.BULB_EXPOSING -> submit(stopping = true) {
                shooting.bulbStop()
                null
            }
            ShootingState.VIDEO_RECORDING -> submit(stopping = true) {
                shooting.stopVideoRecording()
                null
            }
            ShootingState.CAPTURING, ShootingState.VIDEO_PREPARING -> return
            ShootingState.IDLE -> {
                if (!visible || !link.ready || activeLink() != link || busy ||
                    streaming.liveViewState.value == LiveViewState.STARTING
                ) return
                if (requiresBulb()) return
                when (mode) {
                    CaptureMode.Photo -> submit {
                        if (shooting.capture()) null else "拍摄失败，请检查机身状态和存储卡"
                    }
                    CaptureMode.Video -> submit {
                        paused = false
                        shooting.startVideoRecording()
                        null
                    }
                    CaptureMode.Timer -> remote.startTimerCapture(plan.delaySeconds)
                    CaptureMode.Interval -> {
                        intervalActive = true
                        remote.startInterval(IntervalConfig(plan.intervalSeconds * 1000L, plan.count))
                    }
                    CaptureMode.Bulb -> submit {
                        if (plan.timedBulb) shooting.bulbStartTimed(plan.bulbSeconds)
                        else shooting.bulbStart()
                        null
                    }
                }
            }
        }
    }

    private fun cancelInterval() {
        shooting.cancelInterval()
        intervalActive = false
    }

    private fun requiresBulb(): Boolean {
        if (mode == CaptureMode.Bulb || mode == CaptureMode.Video) return false
        if (properties.shutterSpeed.value.currentValue != "B门") return false
        notice = "机身处于 B 门档，请选择 B 门或调整快门速度"
        return true
    }

    private fun submit(stopping: Boolean = false, operation: suspend () -> String?) {
        if (busy || !visible || !link.ready || link != activeLink()) return
        if (!stopping && (intervalActive || shooting.shootingState.value != ShootingState.IDLE)) return
        busy = true
        notice = null
        viewModelScope.launch {
            try {
                operation()?.let { notice = it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = "相机操作失败，请检查连接后重试"
            } finally {
                busy = false
                // 录像管理器会在切换应用模式后自行拉起取景。
                if (!visible || paused) stopStream()
            }
        }
    }

    override fun onCleared() {
        leave(rotating = false)
        super.onCleared()
    }
}
