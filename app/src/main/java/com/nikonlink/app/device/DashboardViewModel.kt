package com.nikonlink.app.device

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nikonlink.app.device.model.CameraDevice
import com.nikonlink.app.device.model.CameraModel
import com.nikonlink.app.device.model.CameraModelCatalog
import com.nikonlink.app.device.model.ConnectionMetrics
import com.nikonlink.app.device.model.ConnectionState
import com.nikonlink.app.device.connect.ConnectionHint
import com.nikonlink.app.device.connect.ConnectionManager
import com.nikonlink.app.shared.data.PairedDevice
import com.nikonlink.app.device.data.DeviceRepository
import com.nikonlink.app.device.usb.UsbCameraInfo
import com.nikonlink.app.device.usb.UsbConnectionState
import com.nikonlink.app.device.usb.UsbPtpManager
import com.nikonlink.app.device.wifi.WifiEndpoint
import com.nikonlink.app.device.wifi_sta.WifiCameraCandidate
import com.nikonlink.app.device.wifi_sta.WifiScanner
import com.nikonlink.app.device.ptp.HostRegistrationResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject
import timber.log.Timber

/**
 * 连接状态仪表盘 ViewModel
 *
 * PRD 3.4 连接状态可视化:
 * - BLE 信号强度（RSSI）
 * - WiFi 信号强度
 * - 最后心跳时间
 * - 当前通道状态（仅BLE / BLE+WiFi）
 * - 连接持续时长
 */
@HiltViewModel
class DashboardViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val connectionManager: ConnectionManager,
    private val usbPtpManager: UsbPtpManager,
    private val deviceRepository: DeviceRepository,
    val settings: com.nikonlink.app.shared.common.AppSettings,
    private val ftpServer: com.nikonlink.app.device.ftp.FtpPushServer,
    private val apConnection: com.nikonlink.app.device.ap.ApConnectionService,
    private val ble: com.nikonlink.app.device.ble.BleManager,
) : ViewModel() {

    val connectionState: StateFlow<ConnectionState> = connectionManager.connectionState
    val bluetoothState = ble.connectionState
    val metrics: StateFlow<ConnectionMetrics> = connectionManager.connectionMetrics
    val statusMessage: StateFlow<String> = connectionManager.statusMessage
    val connectionHint: StateFlow<ConnectionHint?> = connectionManager.connectionHint

    /** USB 连接状态 */
    val usbState: StateFlow<UsbConnectionState> = usbPtpManager.usbState
    val usbDeviceInfo: StateFlow<UsbCameraInfo?> = usbPtpManager.deviceInfo

    /** 模块 6：USB 失败分类提示（物理未识别/无权限/接口占用/会话失败/链路超时） */
    val usbErrorMessage: StateFlow<String?> = usbPtpManager.usbErrorMessage

    /** 扫描到的设备列表（去重） */
    private val _deviceList = MutableStateFlow<List<CameraDevice>>(emptyList())
    val deviceList: StateFlow<List<CameraDevice>> = _deviceList.asStateFlow()

    private val _wifiDeviceList = MutableStateFlow<List<WifiCameraCandidate>>(emptyList())
    val wifiDeviceList: StateFlow<List<WifiCameraCandidate>> = _wifiDeviceList.asStateFlow()

    private val _isWifiScanning = MutableStateFlow(false)
    val isWifiScanning: StateFlow<Boolean> = _isWifiScanning.asStateFlow()

    /** 历史配对过的相机设备（STA 最近连接） */
    val recentDevices: StateFlow<List<PairedDevice>> = deviceRepository.getPairedDevices()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private var lastSelectedAddress: String? = null

    /** 正在跑的 WiFi 扫描 / AP 连接 / 主机注册任务：取消连接时统一停掉 */
    private var wifiScanJob: kotlinx.coroutines.Job? = null
    private var apConnectJob: kotlinx.coroutines.Job? = null
    private var hostRegJob: kotlinx.coroutines.Job? = null

    init {
        // USB PTP 由 ConnectionManager 统一管理；这里只消费状态。

        // 收集扫描到的设备，按地址去重
        viewModelScope.launch {
            connectionManager.discoveredDevices.collect { device ->
                val current = _deviceList.value.toMutableList()
                val existingIdx = current.indexOfFirst { it.address == device.address }
                if (existingIdx >= 0) {
                    current[existingIdx] = device  // 更新 RSSI
                } else {
                    current.add(device)
                }
                _deviceList.value = current
            }
        }
    }

    fun startScan() {
        _deviceList.value = emptyList()  // 清空旧列表
        connectionManager.startScan()
    }

    /** B4：最近一次 WiFi 扫描统计（候选为空时 UI 据此生成诊断文案） */
    private val _wifiScanStats = MutableStateFlow<WifiScanner.ScanStats?>(null)
    val wifiScanStats: StateFlow<WifiScanner.ScanStats?> = _wifiScanStats.asStateFlow()

    /** v1.3.2：扫描失败/被门控的原因（UI 直接展示，不再静默） */
    private val _wifiScanError = MutableStateFlow<String?>(null)
    val wifiScanError: StateFlow<String?> = _wifiScanError.asStateFlow()

    fun scanWifi() {
        if (wifiScanJob?.isActive == true) return
        wifiScanJob = viewModelScope.launch {
            _isWifiScanning.value = true
            _wifiDeviceList.value = emptyList()
            _wifiScanError.value = null
            _wifiScanStats.value = null
            val hotspotMode = settings.staSubMode == com.nikonlink.app.shared.common.AppSettings.STA_MODE_PHONE_HOTSPOT
            try {
                val candidates = connectionManager.scanWifiCameras(hotspotMode = hotspotMode)
                _wifiDeviceList.value = candidates
                _wifiScanStats.value = connectionManager.lastWifiScanStats.value
                // v1.3.2（STA 反馈修复）：扫描"没结果"必须说清楚是哪一步卡住。
                // 旧版在异常分支只清空列表，UI 只能笼统显示"未发现相机"——
                // 用户无法区分"没连 WiFi""WiFi 没拿到 IP""相机不在同一网段"。
                _wifiScanError.value = when {
                    candidates.isNotEmpty() -> null
                    else -> when (connectionManager.lastWifiScanStats.value?.gateReason) {
                        "no_wifi_network" -> "手机当前未连接 WiFi，无法搜索同一网络下的相机"
                        "wifi_no_ipv4" -> "WiFi 已连接但未取得 IP 地址（DHCP 未完成），请稍后重试"
                        else -> null
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _wifiDeviceList.value = emptyList()
                _wifiScanError.value = "WiFi 扫描失败：" + (e.message ?: e.javaClass.simpleName)
                Timber.tag("DashboardVM").w(e, "WiFi scan failed")
            } finally {
                _isWifiScanning.value = false
            }
        }
    }

    fun stopScan() {
        connectionManager.stopScan()
    }

    fun stopWifiScan() {
        wifiScanJob?.cancel()
        wifiScanJob = null
        _isWifiScanning.value = false
    }

    fun connectToDevice(address: String) {
        lastSelectedAddress = address
        connectionManager.connectToDevice(address)
    }

    fun connectToWifiCamera(candidate: WifiCameraCandidate) {
        connectionManager.connectToWifiCamera(
            ipAddress = candidate.ipAddress,
            port = candidate.port,
            deviceName = candidate.name
        )
    }

    // ── AP 连接：工作树连接方案整体替换（仅走 ApCameraClient，不回退旧 AP 实现）──

    private val apClient: com.camerakit.api.CameraConnection get() = apConnection.client

    /** AP 连接状态（工作树方案状态机）。 */
    val apState: StateFlow<com.camerakit.api.CameraState> get() = apClient.state

    /** AP 连接事件（保活/恢复/配对进度）。 */
    val apEvents: SharedFlow<com.camerakit.api.CameraEvent> get() = apClient.events

    /** 发起 AP 连接（相机热点网关，默认 192.168.1.1:15740）。
     *
     * 与 demo-debug 的 wifi-ap 按钮完全同款语义：IO 线程执行 connect + 连接后读取验证；
     * 并做重入防护 —— 会话存活/连接中时重复触发会先拆掉活会话（表现为
     * 「连接成功瞬间断开」），这里直接拒绝。
     */
    fun connectAp(host: String = "192.168.1.1", port: Int = 15740) {
        val st = apClient.state.value
        if (st is com.camerakit.api.CameraState.Connected || st is com.camerakit.api.CameraState.Connecting) {
            Timber.tag("ApKit").i("connectAp ignored: already ${st.javaClass.simpleName}")
            return
        }
        connectionManager.resumeConnect()
        apConnectJob?.cancel()
        apConnection.markEngaged()
        apConnectJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                apClient.connect(com.camerakit.api.ConnectionMethod.WifiAp(host, port))
                // demo-debug 同款：连接成功自动做一次读取验证（只读不改）
                apClient.session()?.let { s ->
                    val info = s.getDeviceInfo()
                    val storages = s.listStorages()
                    Timber.tag("ApKit").i("readCheck ok: ${info.model} storages=${storages.size}")
                }
            }.onFailure { apConnection.logFailure("connectAp", it) }
        }
    }

    /** 显式主机配对（PC 主机注册）。 */
    fun pairAp() {
        if (!apConnection.isConnected() || apConnectJob?.isActive == true) return
        apConnectJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                apClient.pair()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                apConnection.logFailure("pairAp", e)
                if (apState.value is com.camerakit.api.CameraState.Connecting) apConnection.disconnect()
            }
        }
    }

    /** 断开 AP 连接。 */
    fun disconnectAp() {
        apConnectJob?.cancel()
        apConnectJob = null
        apConnection.disconnect()
    }

    /** 当前 AP 会话（未连接为 null）。 */
    fun apSession(): com.camerakit.api.CameraSession? = apClient.session()

    /** AP 会话建立时机身自报的 Model 原文（设备页相机全称的候选来源之一）。 */
    fun apCameraModel(): String? =
        (apState.value as? com.camerakit.api.CameraState.Connected)?.deviceInfo?.model

    fun onCameraAp(): Boolean = connectionManager.isOnCameraAp()

    /** 当前所连 SSID（无权限/未连接为 null）—— AP 页签 Wi-Fi 状态行用。 */
    fun connectedSsid(): String? = connectionManager.connectedSsid()

    /** BLE 通道是否真实连着（设备页状态徽章/英雄图去 BLE 化判定用）。 */
    fun isBleConnected(): Boolean = connectionManager.isBleConnected()


    // ── FR-36：设备页「相机全称」的候选来源（归一化在 CameraModelCatalog，识别不出= null）──

    /** PTP/IP 会话建立时那次 `GetDeviceInfo` 记下的机身自报 Model 原文。 */
    fun sessionCameraModel(): String? = connectionManager.sessionCameraModel()

    /** BLE 广播名里认出的机型（广播形如 `Z6III_12345678`，序列号后缀会被剥掉）。 */
    fun discoveredCameraName(): String? = _deviceList.value
        .firstOrNull { it.model != CameraModel.UNKNOWN }
        ?.let { CameraModelCatalog.official(it.model) }

    /** 最近一次配对记录里存的机型（新记录存 Model 原文，历史记录那一列是 IP → 返回 null）。 */
    fun pairedCameraName(): String? = recentDevices.value.firstOrNull()
        ?.let { CameraModelCatalog.official(it.cameraModel) }

    /** 从最近连接列表快速重连 */
    fun connectToRecentDevice(device: PairedDevice) {
        val endpoint = WifiEndpoint.parse(device.address)
        if (endpoint != null) {
            connectionManager.connectToWifiCamera(
                ipAddress = endpoint.host,
                port = endpoint.port,
                deviceName = device.deviceName
            )
            return
        }
        connectToDevice(device.address)
    }

    fun cancelPairing() {
        connectionManager.cancelPairing()
    }

    /** STA 主机注册 UI 状态：Running=进行中（带进度文案）/ Success / Failure */
    private val _hostReg = MutableStateFlow<HostRegUiState?>(null)
    val hostReg: StateFlow<HostRegUiState?> = _hostReg.asStateFlow()

    /** 相机是否已记住本机为信任主机 */
    val staHostRegistered: StateFlow<Boolean> = connectionManager.staHostRegistered

    /** 是否需要引导注册（从未注册过 或 相机拒绝过握手）→ UI 用强调色显示注册按钮 */
    val staRegisterNeeded: StateFlow<Boolean> = connectionManager.staRegisterNeeded

    /**
     * STA 独立主机注册：相机与手机处于同一本地网络，并停在计算机配置向导。
     */
    fun registerStaHost() {
        if (_hostReg.value is HostRegUiState.Running) return
        hostRegJob = viewModelScope.launch {
            _hostReg.value = HostRegUiState.Running("正在预备注册…")
            val result = connectionManager.registerStaHost { progress ->
                _hostReg.value = HostRegUiState.Running(progress)
            }
            _hostReg.value = when (result) {
                is HostRegistrationResult.Success ->
                    HostRegUiState.Success(
                        "相机已接受注册。请在相机上完成确认，等待约 15 秒应用配置，" +
                            "保持连接本机热点或与手机同一路由器，再用 STA 连接"
                    )
                is HostRegistrationResult.Failure ->
                    HostRegUiState.Failure(result.detail)
            }
        }
    }

    fun clearHostReg() {
        if (_hostReg.value !is HostRegUiState.Running) _hostReg.value = null
    }

    // ─────────── STA 架构 B：FTP 推送收图（PRD §4.5）───────────
    //
    // 这一组状态与上面 PTP 直连那一组**完全平行、互不引用**：
    // 架构切换时 UI 只换显隐，不会把一方的进度/错误带进另一方
    // （要求 4 的状态隔离）。服务器本身持有独立 scope，不挂在 viewModelScope 上，
    // 所以切页/后台不会中断正在进行的推送。

    /** FTP 服务器状态：Stopped / Listening(host, port, user, pass) / Failed(message) */
    val ftpState: StateFlow<com.nikonlink.app.device.ftp.FtpPushServer.State> = ftpServer.state

    /** 已接收文件（倒序，最多 20 条） */
    val ftpReceived: StateFlow<List<com.nikonlink.app.device.ftp.FtpPushServer.Received>> =
        ftpServer.received

    /** 当前连着的 FTP 客户端数（相机连接时为 1） */
    val ftpClients: StateFlow<Int> = ftpServer.clients

    /** 相机侧要填的登录凭据（密码持久化，避免每次开机去相机里重填） */
    val ftpPassword: String get() = ftpServer.password

    /** 手机当前的局域网地址候选（未启动服务器时给用户看"该填哪个"） */
    fun ftpCandidateAddresses(): List<String> = ftpServer.candidateAddresses()

    fun startFtpServer() = ftpServer.start()

    fun stopFtpServer() = ftpServer.stop()

    fun clearFtpHistory() = ftpServer.clearHistory()

    fun formatFtpBytes(bytes: Long): String = ftpServer.formatBytes(bytes)

    fun formatFtpTime(at: Long): String = ftpServer.formatTime(at)

    fun confirmPairingComplete() {
        connectionManager.confirmPairingComplete()
    }

    fun connectToLastDevice() {
        val addr = lastSelectedAddress ?: _deviceList.value.firstOrNull()?.address
        if (addr != null) {
            connectToDevice(addr)
        }
    }

    fun disconnect() {
        connectionManager.disconnectDevice()
    }

    /**
     * 取消当前所有连接流程：扫描 / STA 配对与自动重试 / AP 连接 / 主机注册。
     * 与 [disconnect] 区分：disconnect 针对已连接会话；cancel 针对「还没连上、
     * 正在反复重试」的过程，并抑制后台自动重连直到用户重新点连接。
     */
    fun cancelConnect() {
        wifiScanJob?.cancel()
        wifiScanJob = null
        _isWifiScanning.value = false
        apConnectJob?.cancel()
        val cancelledApJob = apConnectJob
        apConnectJob = null
        hostRegJob?.cancel()
        hostRegJob = null
        _hostReg.value = null
        apConnection.disconnect()
        usbPtpManager.disconnect()
        connectionManager.cancelConnect()
        // AP 引擎的 connect() 可能正卡在阻塞 socket 上，取消后仍会把状态写成 Failed；
        // 等它退出（最多 3 秒）再清一次，保证界面最终停在「未连接」而不是「连接失败」。
        viewModelScope.launch {
            kotlinx.coroutines.withTimeoutOrNull(3_000) { cancelledApJob?.join() }
            if (apConnectJob == null) apConnection.disconnect()
        }
        Timber.tag("DashboardVM").i("Connection flows cancelled by user")
    }

    /** USB 有线连接：检测已插入的相机 */
    fun connectUsb() {
        // 用户主动点了 USB 连接 → 允许在「总线上没有相机」时把原因写进状态
        connectionManager.resumeConnect()
        usbPtpManager.checkExistingDevice(notifyWhenAbsent = true)
    }

    /** 断开 USB */
    fun disconnectUsb() {
        usbPtpManager.disconnect()
    }
}

/** STA 主机注册 UI 状态 */
sealed class HostRegUiState {
    data class Running(val progress: String) : HostRegUiState()
    data class Success(val message: String) : HostRegUiState()
    data class Failure(val message: String) : HostRegUiState()
}
