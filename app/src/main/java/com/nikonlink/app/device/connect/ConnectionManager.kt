package com.nikonlink.app.device.connect

import android.bluetooth.BluetoothAdapter
import android.content.Context
import com.nikonlink.app.device.ble.BleConnectionState
import com.nikonlink.app.device.ble.BleManager
import com.nikonlink.app.device.ble.WifiCredential
import com.nikonlink.app.device.model.ConnectionMetrics
import com.nikonlink.app.device.model.CameraModelCatalog
import com.nikonlink.app.device.model.ChannelType
import com.nikonlink.app.device.model.ConnectionState
import com.nikonlink.app.device.model.ConnectionEvent
import com.nikonlink.app.device.ptp.PtpConstants
import com.nikonlink.app.device.ptp.PtpSessionManager
import com.nikonlink.app.device.ptp.PtpSessionState
import com.nikonlink.app.device.ptp.PtpIpProbe
import com.nikonlink.app.device.ptp.HostRegistrationResult
import com.nikonlink.app.device.usb.UsbConnectionState
import com.nikonlink.app.device.usb.UsbPtpManager
import com.nikonlink.app.device.wifi.WifiEndpoint
import com.nikonlink.app.device.wifi_ap.WifiManager
import com.nikonlink.app.device.wifi_sta.WifiCameraCandidate
import com.nikonlink.app.device.wifi_sta.WifiDirectConnector
import com.nikonlink.app.device.wifi_sta.WifiScanner
import com.nikonlink.app.device.wifi_sta.StaHostRegistrar
import com.nikonlink.app.device.wifi_sta.pickRegistrationCandidate
import com.nikonlink.app.device.data.DeviceRepository
import com.nikonlink.app.camera.gallery.TransferManager
import com.nikonlink.app.shared.common.AppEventLogger
import com.nikonlink.app.shared.device.RomDetector
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 连接管理器 - 协调 BLE、WiFi、PTP 三大子系统
 *
 * PRD 3.1 双通道架构:
 * BLE 通道永远在线（低功耗），WiFi 通道按需唤醒（高带宽）
 *
 * PRD 3.5 断联自动恢复:
 * - WiFi 断开，BLE 正常 → 通过 BLE 发送 WiFi 重连指令
 * - BLE 断开，WiFi 正常 → 后台自动重新扫描 BLE
 * - 双通道均断开 → 全量重连流程（指数退避）
 * - 相机关机 → 低功耗等待模式
 */
@Singleton
class ConnectionManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val bleManager: BleManager,
    private val wifiManager: WifiManager,
    private val wifiScanner: WifiScanner,
    private val ptpSession: PtpSessionManager,
    private val usbPtpManager: UsbPtpManager,
    private val stateMachine: ConnectionStateMachine,
    private val deviceRepository: DeviceRepository,
    private val transferManager: TransferManager,
    private val connector: WifiDirectConnector,
    private val eventLogger: AppEventLogger,
    private val apGatewayResolver: com.nikonlink.app.device.wifi_ap.ApGatewayResolver,
    private val connFlags: ConnFlags,
    private val funnel: ConnFunnel,
    private val preflight: PreflightGate,
    private val staHostRegistrar: StaHostRegistrar,
    /** FR-36①：AP 面板等待期也要盯掉线原因——这条窗口里 WifiDirectConnector 还没跑起来，它自己的注册覆盖不到。 */
    private val wifiDropWatcher: com.nikonlink.app.device.wifi_sta.WifiDropReasonWatcher,
    private val apConnection: com.nikonlink.app.device.ap.ApConnectionService,
    private val staRoutes: com.nikonlink.app.device.wifi_sta.StaSocketRouteResolver
) {
    companion object {
        private const val TAG = "ConnectionMgr"
        private const val WIFI_UPGRADE_DELAY_MS = 1000L
        private const val PREFS_NAME = "nl_settings"
        private const val PREFS_WIFI_5G_PREFER = "wifi_band_5g_prefer"
        /** FR-37：设备页 STA 架构选择的键（写侧是 `AppSettings.staArchitecture`，同一个 prefs 文件）。 */
        private const val PREFS_STA_ARCH = "sta_arch"

        /** STA 子模式（`same_wifi` / `phone_hotspot`），键与 `AppSettings.staSubMode` 同源 */
        private const val PREFS_STA_SUB_MODE = "sta_sub_mode"
        /** STA 主机注册标记：相机已记住本机 GUID（门控解除） */
        private const val PREFS_STA_HOST_REGISTERED = "sta_host_registered"

        /**
         * FR-39②：注册成功时相机所在的 /24 前缀（如 "192.168.1"）。
         * 只存前缀不存 SSID/BSSID —— 与 [emitEnvironment] 的脱敏边界一致
         * （日志允许记局域网 IP，不允许记 SSID 原文）。
         */
        private const val PREFS_STA_HOSTREG_SUBNET = "sta_hostreg_subnet"

        // P0：目标地址分级取值的来源标识（event 字段，便于日志区分真实地址与兜底）
        private const val SOURCE_BLE_CREDENTIAL = "ble_credential"
        private const val SOURCE_DISCOVERED = "discovered"
        private const val SOURCE_AP_GATEWAY = "ap_gateway"
        private const val SOURCE_DEFAULT_FALLBACK = "default_fallback"
        private const val DEFAULT_FALLBACK_HOST = "192.168.1.1"

        /**
         * v2.6.4：兜底地址（[DEFAULT_FALLBACK_HOST]）**自动重试**的冷却时长。
         *
         * 取值理由：日志里每轮盲猜要烧掉 157s，两轮之间相隔约 2.6 分钟 ——
         * 也就是说网络条件根本没变过，重试只是重复已知结论。取 180s 冷却，
         * 让自动恢复把时间留给"等网络事件"（手机重新接上相机热点）而不是反复撞墙。
         * 用户主动点击不受此限（见 [connectToWifiCamera] 的冷却分支）。
         */
        private const val FALLBACK_COOLDOWN_MS = 180_000L

        /**
         * FR-30：未连接态自主注册的发现预算。
         * 8s 够 mDNS 一轮应答 + 网段短超时补扫（发现代际实测 6s 收口）；
         * 注册是用户手动点的动作，超过这个数还不如让用户先看一眼相机屏幕。
         */
        private const val REG_DISCOVERY_TIMEOUT_MS = 8_000L

        /**
         * FR-32：注册收到 InitFail reason=1（槽位被占）后的冷却窗。
         * 数值出处：FR-21 实测机身收回半开会话要几十秒（对照同量级）；
         * 2026-10-02 真机连轰 4 次 reason=1 期间相机向导进入失败态（用户目视「连接失败」）。
         */
        private const val REG_REASON1_COOLDOWN_MS = 35_000L

        /** FR-33 C4：会话期重复掉线判定窗（3 分钟内 ≥2 次即出 ROM 指引） */
        private const val WIFI_DROP_GUIDANCE_WINDOW_MS = 180_000L
    }

    private var scope: CoroutineScope? = null
    private var pairedDeviceAddress: String? = null
    private var stateListener: ((ConnectionState, ConnectionState) -> Unit)? = null

    /** v1.3.2：事件级监听（失败原因可见化），与 stateListener 同生命周期 */
    private var eventListener: ((ConnectionEvent) -> Unit)? = null
    private var userDisconnectRequested = false

    /**
     * 用户点了「取消连接」：停止当前全部连接流程，并抑制后台自动重连，
     * 直到用户显式再次发起连接（[resumeConnect]）。
     * 与 [userDisconnectRequested] 的区别：后者只在一次状态派发周围短暂置位，
     * 本标记必须跨「网络恢复 / PTP 断开 / 健康检查」等自动触发点持续生效。
     */
    @Volatile
    private var connectCancelled = false
    private var connectedSince: Long? = null
    private var pairingJob: Job? = null
    private var recoveryJob: Job? = null
    /** STA 直连场景：WiFi 路由器断网标记（网络恢复后触发 PTP 重建） */
    private var staNetworkLost = false
    private val staRegistrationActive = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var staProfileReadyAt = 0L

    /**
     * P0：本轮/会话内确认过的真实相机 IP（BLE 凭证给出、历史连接过且当前可达、或真实地址建链成功）。
     * 一旦拿到过，后续重试优先用它，不再退回默认兜底地址——消除日志里"12:14 又打回 192.168.1.1"的回退。
     */
    private var realCameraIp: String? = null

    /** v2.6.4：兜底地址上一次连接失败的时间戳（0 = 从未失败），供自动重连做冷却 */
    private var lastFallbackFailAt = 0L

    /** FR-32：最近一次注册收到 InitFail reason=1 的时间戳（0 = 从未），供冷却窗判据 */
    @Volatile
    private var lastRegReason1At = 0L

    /** FR-33 C4：会话期 WiFi 掉线时间戳（判定「系统反复踢相机热点」） */
    private val sessionWifiDropAt = ArrayDeque<Long>()

    /** FR-33 C4：指引每次启动只上屏一次，不长期占状态行 */
    @Volatile
    private var wlanGuidanceShown = false

    private val _connectionMetrics = MutableStateFlow(ConnectionMetrics())
    val connectionMetrics: StateFlow<ConnectionMetrics> = _connectionMetrics.asStateFlow()

    private val _statusMessage = MutableStateFlow("未连接")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _connectionHint = MutableStateFlow<ConnectionHint?>(null)
    val connectionHint: StateFlow<ConnectionHint?> = _connectionHint.asStateFlow()

    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    /**
     * 相机是否已记住本机为「信任主机」（STA 门控已解除）。
     * 持久化：注册一次后长期有效，重装/清数据才失效。
     */
    private val _staHostRegistered = MutableStateFlow(
        prefs.getBoolean(PREFS_STA_HOST_REGISTERED, false)
    )
    val staHostRegistered: StateFlow<Boolean> = _staHostRegistered.asStateFlow()

    /**
     * 是否需要引导用户做 STA 主机注册 → UI 把注册按钮切成强调色。
     * 置 true 的两个来源：① 从未注册过；② 相机明确拒绝了本次握手（InitFail）。
     */
    private val _staRegisterNeeded = MutableStateFlow(
        !prefs.getBoolean(PREFS_STA_HOST_REGISTERED, false)
    )
    val staRegisterNeeded: StateFlow<Boolean> = _staRegisterNeeded.asStateFlow()

    /** 对外暴露的连接状态（来自状态机） */
    val connectionState: StateFlow<ConnectionState> = stateMachine.state

    fun start(scope: CoroutineScope) {
        this.scope = scope
        connectCancelled = false
        bleManager.start(scope)
        wifiManager.start(scope)
        ptpSession.start(scope)
        usbPtpManager.start(scope)
        transferManager.start(scope)
        // v2.2（G6）：重试预算 —— 超过上限就停手，避免把相机热点喂进系统黑名单
        stateMachine.budgetEnabled = connFlags.isEnabled(ConnFlags.ATTEMPT_BUDGET)
        stateMachine.onBudgetExhausted = { budget ->
            funnel.fail(
                ConnFunnel.Reason.BUDGET_EXHAUSTED,
                "budget=$budget channel=${funnel.currentChannel() ?: "unknown"}"
            )
        }
        stateMachine.start(scope)
        connector.start(scope)

        observeBleEvents()
        observeWifiEvents()
        observePtpEvents()
        observeUsbEvents()
        observeStateMachine()
        observeReconnectTrigger()
        observeStaRecovery()
        observeHostRegistrationHint()
        startMetricsUpdater()
        scope.launch { reconnectLastDeviceIfPaired() }

        Timber.tag(TAG).i("ConnectionManager started")
    }

    fun stop() {
        pairingJob?.cancel()
        pairingJob = null
        stateListener?.let { stateMachine.removeStateListener(it) }
        stateListener = null
        eventListener?.let { stateMachine.removeEventListener(it) }
        eventListener = null
        bleManager.stop()
        wifiManager.stop()
        ptpSession.stop()
        usbPtpManager.stop()
        transferManager.stop()
        stateMachine.stop()
        connector.stop()
        _connectionHint.value = null
        userDisconnectRequested = false
        connectCancelled = false
        connectedSince = null
        scope = null
        Timber.tag(TAG).i("ConnectionManager stopped")
    }

    /**
     * 用户触发连接（首次配对或手动重连）
     */
    fun connectToDevice(address: String) {
        resumeConnect()
        pairedDeviceAddress = address
        userDisconnectRequested = false
        stateMachine.dispatch(ConnectionEvent.StartConnect)
        if (BluetoothAdapter.checkBluetoothAddress(address)) {
            // 设备列表点击必须立即触发 GATT 建链。状态机观察者仍负责自动恢复，
            // 但不再把首次连接依赖在异步状态回调的时序上。
            if (bleManager.connectionState.value != BleConnectionState.CONNECTED) {
                bleManager.connect(address)
            }
        }
        scope?.launch(Dispatchers.IO) {
            try {
                deviceRepository.savePairedDevice(address, address, "")
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed to persist paired device")
            }
        }
    }

    /**
     * 用户主动断开：进入 DISCONNECTED，不触发自动重连。
     */
    fun disconnectDevice() {
        pairingJob?.cancel()
        pairingJob = null
        connector.cancelActive()
        _connectionHint.value = null
        userDisconnectRequested = true
        stopScan()
        wifiManager.disconnect()
        bleManager.disconnect()
        ptpSession.closeSession()
        stateMachine.dispatch(ConnectionEvent.CameraShutdown)
        userDisconnectRequested = false
        Timber.tag(TAG).i("Device disconnected by user")
    }

    /**
     * 用户重新发起连接：解除「取消连接」的自动重连抑制。
     * 只由显式用户动作调用（点连接 / 快速连接 / 手动 IP / AP / USB）。
     */
    fun resumeConnect() {
        if (connectCancelled) {
            connectCancelled = false
            Timber.tag(TAG).i("Auto-connect suppression cleared by user action")
        }
    }

    /**
     * 取消连接（与「断开连接」区分）：
     * - 断开连接：针对已建立的会话，断开后保持未连接；
     * - 取消连接：针对正在进行的扫描 / 配对 / 自动重试 / AP 连接 / 主机注册，
     *   立即停掉全部流程，并抑制网络恢复、PTP 断开、健康检查等后台触发点，
     *   直到用户重新点「连接相机」。
     *
     * 不关闭手机 WiFi：用户可能只是不想连相机，不想把家里路由器也断开。
     * 连接器 / AP 引擎 / BLE / PTP 会话各自清理网络持有与套接字。
     */
    fun cancelConnect() {
        connectCancelled = true
        pairingJob?.cancel()
        pairingJob = null
        recoveryJob?.cancel()
        recoveryJob = null
        connector.cancelActive()
        staNetworkLost = false
        _connectionHint.value = null
        stopScan()
        bleManager.disconnect()
        ptpSession.closeSession()
        _statusMessage.value = "已取消连接"
        // 状态机派发期间临时置位，避免状态监听里的自动重连在取消瞬间抢先触发
        userDisconnectRequested = true
        stateMachine.dispatch(ConnectionEvent.CameraShutdown)
        userDisconnectRequested = false
        // 取消反馈只停留 3 秒，之后回到中性「未连接」；用户若已重新连接则不覆盖
        scope?.launch {
            delay(3_000)
            if (connectCancelled && _statusMessage.value == "已取消连接") {
                _statusMessage.value = "未连接"
            }
        }
        eventLogger.event(
            "connect_cancel",
            "host" to (pairedDeviceAddress ?: "-")
        )
        Timber.tag(TAG).i("Connection cancelled by user; auto-connect suppressed")
    }

    /**
     * 通过 WiFi 直连相机（AP/STA 均适用）。
     * RC-1/2/7/8：连接全部收敛到 WifiDirectConnector 单一入口——
     * Mutex + activeJob 槽位消灭并发 pair_start 风暴，generation 令牌保证
     * 旧任务在每个挂起点失效，指数退避把重试窗口拉长到 ~90s。
     */
    fun connectToWifiCamera(
        ipAddress: String,
        port: Int = 15740,
        deviceName: String? = null,
        /**
         * FR-18c：这一轮是谁发起的。真机日志里出现过 4.9 秒内 22 条 `sta_try`
         * 的风暴，但静态读代码只能排除"UI 点击"和 15 分钟一轮的 HealthWorker，
         * 无法唯一锁定触发者 —— 因为 `conn_attempt` 这行不带来源。
         * 风暴的**放大机制**已经查清并修掉了（下面的 FR-19），
         * 剩下"谁在按按钮"这一半必须有数据才能定，所以先把它记下来。
         */
        caller: ConnFunnel.Caller = ConnFunnel.Caller.USER_TAP
    ) {
        if (caller == ConnFunnel.Caller.USER_TAP) resumeConnect()
        if (connectCancelled) {
            eventLogger.event(
                "connect_ignored", "host" to ipAddress, "caller" to caller.code,
                "reason" to "cancelled_by_user"
            )
            return
        }
        if (apConnection.engaged || staRegistrationActive.get() ||
            android.os.SystemClock.elapsedRealtime() < staProfileReadyAt
        ) {
            _connectionHint.value = ConnectionHint("请先完成当前连接或注册流程；AP 使用中请先显式断开 AP")
            return
        }
        // 旧 AP 连接链路已删除：AP 连接一律走工作树方案（com.camerakit.client）。
        // 旧链路不再服务相机热点网关（AP 目标），从源头杜绝争抢相机唯一的 PTP/IP 客户端槽。
        if (ipAddress == DEFAULT_FALLBACK_HOST) {
            eventLogger.event("connect_ignored", "host" to ipAddress, "reason" to "ap_owned_by_apikit")
            _connectionHint.value = ConnectionHint("AP 连接已由新链路接管，请使用 AP 页签的「连接相机」")
            return
        }
        val endpoint = WifiEndpoint.parse("wifi:$ipAddress:$port")
        if (endpoint == null) {
            eventLogger.event("sta_fail", "reason" to "invalid_endpoint", "host" to ipAddress)
            stateMachine.dispatch(
                ConnectionEvent.ErrorOccurred("IP 地址无效，请填写形如 192.168.1.1 的 IPv4 地址", recoverable = true)
            )
            return
        }

        // 修复（10-07 日志 09:06:07 实锤）：会话**已建立**时点击不再顶掉。
        // 旧守卫带 `!ptpSession.isConnected()` 逃逸——会话活着时 loopRunning 反而为 false，
        // 一次点击就把刚连上的会话拆掉重连；相机端留下半开会话（单客户端槽收回要 ~35s），
        // 下一代会话的事件通道随即被相机掐断（event_read_error，2~7s 内反复）。
        // 用户观感就是"连上了又掉、越点越连不上"，于是点得更勤 —— 死亡螺旋。
        // 现在语义对齐基准实现（单飞闸）：会话活着 = 拒绝并提示，重连走"断开"。
        val sameEndpoint = pairedDeviceAddress == endpoint.address
        val sessionLive = ptpSession.isConnected() && sameEndpoint
        if (sessionLive) {
            _connectionHint.value = ConnectionHint(
                "相机已连接。如需重新连接，请先在设备页断开",
                kind = ConnectionHintKind.PAIRING_COMPLETE
            )
            eventLogger.event(
                "connect_ignored", "host" to endpoint.host, "caller" to caller.code,
                "reason" to "session_live"
            )
            return
        }
        // 同一台相机的连接循环还在跑时，这次点击不再另起一轮。
        // 另起一轮的代价是真机日志里看到的：connector.connect() 会 cancel 掉仍在退避
        // 等待的旧循环、把指数退避从 1s 清零，而机身唯一的 PTP/IP 客户端槽需要十几秒
        // 才自己收干净 —— 越快点、越连不上（2026-09-19：30 秒内 4 轮互相 cancel）。
        // 旧循环本身每 1~15s 就在重试，用户在机身上按了 OK 也会立刻被它接住。
        val loopRunning = connector.isActive && sameEndpoint
        // FR-19：上面那道守卫只看 `connector.isActive`，而 learnFirst 分支要先跑
        // ~2.4s 的网关学习（READINESS 1200ms + RESAMPLE 700ms + 筛探）才碰得到
        // connector —— 那段窗口里 `connector.isActive` 恒为 false，任何重入都放行。
        // 放行之后 `pairingJob = scope?.launch{...}` 又是**覆盖而不取消**，
        // 于是每条重入都留下一枚孤儿协程，各自跑完 resolve() 后各自发起一代连接。
        // 真机日志：4.9 秒内 22 条 `sta_try`，45 个连接样本里 36 个（80%）记 `superseded`。
        // 同一个类里 `:834` 和 `:1058` 两处守卫**本来就判了** `pairingJob`，只有这里漏了。
        val learning = connFlags.isEnabled(ConnFlags.CONN_SERIALIZE) &&
            pairingJob?.isActive == true && pairedDeviceAddress == endpoint.address
        if (loopRunning || learning) {
            _connectionHint.value = ConnectionHint("相机正在重试连接中，请稍候…")
            Timber.tag(TAG).i("connect request ignored: ${endpoint.display}")
            eventLogger.event(
                "connect_ignored", "host" to endpoint.host, "caller" to caller.code,
                "reason" to if (loopRunning) "loop_running" else "learn_running"
            )
            return
        }

        // FR-37：设备页选了「FTP 推送收图」时，不让**自动**发起的连接去敲 PTP/IP 门。
        // 机身只有一个 PTP/IP 客户端槽（FR-21 实测收回要 ~35s），而相机在 FTP 向导里等推送时
        // 被 InitCommand 敲门就会中断推送——用户观感就是「切了 FTP 还是直接连相机」。
        // 两条边界：① 用户明确点「连接」（USER_TAP）照旧放行，监看与相册只有 PTP 能做；
        // ② 手机挂在相机自己的热点上（AP 场景）不拦，因为 FTP 架构是 STA 页签的选择，
        //    不该顺手管住 AP 链路。
        if (caller != ConnFunnel.Caller.USER_TAP &&
            connFlags.isEnabled(ConnFlags.STA_ARCH_GATE) &&
            isFtpPushArchitecture() && !apGatewayResolver.isOnCameraAp()
        ) {
            eventLogger.event(
                "arch_skip", "host" to endpoint.host, "caller" to caller.code,
                "arch" to "ftp_push"
            )
            _connectionHint.value = ConnectionHint(
                "当前是 FTP 推送架构：手机只接收相机推送，后台自动 PTP 直连已停用。" +
                    "要做监看/相册就在设备页点「连接相机」临时直连。"
            )
            return
        }

        // v2.2（G11/G12）：先预检再连接 —— 权限/位置开关/OTG 这类硬阻断不该靠重试去碰运气
        //
        // 批次 C-N5：用户主动点一次连接，就重新给自动重发现一次预算。
        // `autoRediscoveryUsed` 此前只有置 true、没有复位点，注释里承诺的「USER_TAP 重新武装」
        // 在代码里并不存在 —— 所以整份 vivo 日志的 4 轮失败只发出过 1 条
        // `auto_rediscover phase=armed`（当天第一次失败那轮），后面几轮的失败
        // 连「重发现」这一步都没走到。预算仍是一轮一次，且 USER_TAP 豁免兜底地址冷却，
        // 不会与恢复循环互相拉扯成重试风暴（FR-19 的那道闸照旧生效）。
        if (connFlags.isEnabled(ConnFlags.AP_REDISCOVER_REARM) &&
            caller == ConnFunnel.Caller.USER_TAP
        ) {
            autoRediscoveryUsed = false
        }
        val mode = if (endpoint.host == DEFAULT_FALLBACK_HOST) "AP-fallback" else "host"
        funnel.begin("WIFI", mode, caller.code)
        emitEnvironment(endpoint.host)
        // 已经连在相机热点上时跳过硬阻断：这条路径不需要扫描权限，WLAN 也必然是开的，
        // 拿权限项把用户当前能用的连接拦掉是倒退。
        if (connFlags.isEnabled(ConnFlags.PREFLIGHT)) {
            val onCameraAp = apGatewayResolver.isOnCameraAp()
            // 「连接手机热点」子模式：手机就是热点，WLAN 客户端开关与这条链路无关，
            // 预检不能再拿它拦连接（详见 PreflightGate.wifiSwitchOn 的注释）。
            // 除这一项之外的检查照旧：权限、位置开关、VPN、电池优化在热点拓扑下同样有效。
            val hotspotMode = isPhoneHotspotMode()
            // FR-24：预检分两类。**硬阻断**（WLAN 关着、没权限）沿用"已在相机热点上
            // 就不拦"的规则；**软告警**（VPN、避开不良网络、电池优化）一律照查照报 ——
            // 恰恰是在相机热点上，这两项才是致败因素：它们会把没有网络的相机热点
            // 踢掉、或把相机流量劫持进隧道。真机日志里那台连着 `vgate0` 反复失败的
            // 机器，VPN 告警就因为这道豁免从来没有出现过。
            // 软告警**不改变任何连接/重试/绑定行为**，只上日志与状态行。
            if (connFlags.isEnabled(ConnFlags.PREFLIGHT_SOFT)) {
                val warns = preflight.warnings(PreflightGate.CHANNEL_WIFI, hotspotMode)
                warns.forEach { warn ->
                    eventLogger.event(
                        "preflight_warn", "code" to warn.reason.code, "label" to warn.label
                    )
                }
                // 一次上屏而不是逐条覆盖 —— 循环里每条都写一遍 ` _statusMessage`
                // 只会剩下最后一条，前面几条等于白报。
                warns.lastOrNull()?.let { _statusMessage.value = it.surfaceText() }
            }
            if (!onCameraAp) {
                val blocker = preflight.firstBlocking(PreflightGate.CHANNEL_WIFI, hotspotMode)
                if (blocker != null) {
                    funnel.stage(ConnFunnel.Stage.PREFLIGHT, blocker.reason, blocker.label)
                    funnel.fail(blocker.reason, blocker.label)
                    stateMachine.dispatch(
                        ConnectionEvent.ErrorOccurred(
                            "${blocker.label}\n${blocker.reason.hint ?: "请检查系统设置后重试"}",
                            recoverable = true
                        )
                    )
                    return
                }
            }
        }

        // v2.6.4：**兜底地址的自动重试冷却**。
        // 真机证据（2026-09-30 日志）：22:51 / 22:53 / 22:56 / 00:07 / 00:50 各有一轮
        // `sta_fail reason=camera_unreachable host=192.168.1.1 fallback=true waited_ms≈157294`
        // —— 每 2.6 分钟就用 157 秒去撞那个"没连上相机时纯属盲猜"的默认地址，
        // 而相机其实一直在 10.184.219.14（手机热点上，`in_subnet=true` 那轮一次就成）。
        // 盲猜地址对**用户主动点击**永远放行（他要试就该让他试），
        // 只对自动恢复（restore_paired / 健康检查）做冷却，省下重复的 157 秒空转。
        if (endpoint.host == DEFAULT_FALLBACK_HOST &&
            caller != ConnFunnel.Caller.USER_TAP &&
            System.currentTimeMillis() - lastFallbackFailAt < FALLBACK_COOLDOWN_MS
        ) {
            val waited = (System.currentTimeMillis() - lastFallbackFailAt) / 1000
            eventLogger.event(
                "connect_ignored", "host" to endpoint.host, "caller" to caller.code,
                "reason" to "fallback_cooldown", "waited_s" to waited
            )
            // 批次 C-N1：上面那次 `funnel.begin()` 已经把轮次打开了，这里 return 之前
            // 必须收口，否则它一直挂到用户下一次点击才被顶掉，落成
            // `stage=INTENT reason=superseded probes=0 ms=59144` 的空壳样本。
            if (connFlags.isEnabled(ConnFlags.FUNNEL_CLOSE_ON_IGNORE)) {
                funnel.fail(ConnFunnel.Reason.COOLDOWN_SKIPPED, "waited_s=$waited")
            }
            return
        }

        // 旧 AP 连接链路（learnFirst 网关学习 + apTiming 短时序起轮）已删除：
        // AP 连接一律走工作树方案（com.camerakit.client）。此处只服务 STA。
        // FR-39②：换网校验 —— 注册声称附着"当时相机所在的 /24"。目标前缀对不上，
        // 说明相机很可能在新网络里重建过连接配置（主机授权随配置文件走，得重注册）。
        // 只重新点亮注册提示，不拦连接（让机身回包做最终裁决）。
        if (connFlags.isEnabled(ConnFlags.STA_HOSTREG_NET_SCOPED) && _staHostRegistered.value) {
            val recorded = prefs.getString(PREFS_STA_HOSTREG_SUBNET, null)
            val targetPrefix = subnetPrefixOf(endpoint.host)
            if (recorded != null && targetPrefix != null && recorded != targetPrefix) {
                _staRegisterNeeded.value = true
                eventLogger.event(
                    "sta_hostreg_net_changed", "host" to endpoint.host,
                    "recorded" to recorded, "target" to targetPrefix
                )
                Timber.tag(TAG).i(
                    "hostreg subnet changed: registered on $recorded, connecting to $targetPrefix — re-arm register hint"
                )
            }
        }
        if (connectCancelled) {
            eventLogger.event(
                "connect_ignored", "host" to endpoint.host, "caller" to caller.code,
                "reason" to "cancelled_before_pairing"
            )
            if (connFlags.isEnabled(ConnFlags.FUNNEL_CLOSE_ON_IGNORE)) {
                funnel.fail(ConnFunnel.Reason.COOLDOWN_SKIPPED, "cancelled_by_user")
            }
            return
        }
        beginWifiPairing(endpoint, deviceName, caller.code)
        stateMachine.dispatch(ConnectionEvent.StartConnect)
    }

    /**
     * FR-18e：把「手机当时到底在不在相机那张网上」写进日志。
     *
     * 三份用户报障日志里，我们连"用户当时连的是相机热点还是家里路由器"都判断不了，
     * 于是 D1（绑错网）与 D5（走蜂窝黑洞）这两条致败链只能推断、不能定谳。
     *
     * **脱敏边界**：只记 SSID 是不是 `NIKON*` 这个布尔，绝不记 SSID 原文 / BSSID /
     * MAC —— 与 `DiagnosticsDisclosure` 的「不包含 WiFi SSID / BSSID / 密码、蓝牙 MAC」一致。
     * 局域网 IP **是**会被记的（`ifaces=` / `host=`），那份声明里已如实写明，
     * 因为不记它就没法判断"手机到底在哪张网上"。
     */
    private fun emitEnvironment(host: String) {
        val ssid = apGatewayResolver.connectedSsid()
        eventLogger.event(
            "ap_ctx",
            "on_camera_ap" to apGatewayResolver.isOnCameraAp(),
            "ssid_is_nikon" to com.nikonlink.app.device.wifi_ap.ApGatewayResolver
                .looksLikeCameraAp(ssid),
            "ssid_known" to (ssid != null && ssid != "<unknown ssid>"),
            "host" to host
        )
    }

    /**
     * 真正发起一次 WiFi 相机配对/连接（RC-1/2/7/8 的并发治理都在 connector 内部）。
     * 调用方负责在合适时机派发 [ConnectionEvent.StartConnect]。
     */
    private fun beginWifiPairing(
        endpoint: WifiEndpoint,
        deviceName: String?,
        source: String,
        /**
         * FR-38：AP 链路（learnFirst 起轮）为 true —— 连接循环走短时序档
         * （绑网 8s / 逐次路由复查 / 重绑 2.5s+450ms / 2 次 × 7s / connect 6s）。
         * STA 与恢复轮次为 false，维持 10 次退避长轮次。
         */
        apTiming: Boolean = false
    ) {
        _connectionHint.value = null
        pairedDeviceAddress = endpoint.address
        userDisconnectRequested = false
        // FR-01：地址学到手 = "发现相机"结束。漏斗原来这一段不打卡，
        // 于是 TCP 的耗时把"扫描/学地址"和"建链"混在一起，看不出该优化哪个。
        funnel.stage(ConnFunnel.Stage.DISCOVER, detail = endpoint.display)

        // RC-1：必须先同步登记 activeJob，再派发 StartConnect，
        // 否则状态机触发的重连观察者会认为没有任务在跑而再次发起连接
        pairingJob = connector.connect(
            endpoint = endpoint,
            mode = WifiDirectConnector.Mode.PAIRING,
            source = source,
            apTiming = apTiming,
            onWaitingCameraOk = {
                if (_connectionHint.value == null) {
                    _connectionHint.value =
                        ConnectionHint("请在相机配对完成画面按 OK，然后等待即可")
                }
            },
            onRetry = { hint ->
                if (_connectionHint.value != null) {
                    // FR-22②：connector 给了具体等待文案时优先用它，
                    // 因为"约还需 40 秒"比"请稍候"更能拦住用户的重复点击。
                    _connectionHint.value = ConnectionHint(
                        hint ?: "请稍候，相机正在完成重新连接。请勿切换相机网络设置界面或启动其他连接。"
                    )
                }
            },
            onSuccess = {
                funnel.stage(ConnFunnel.Stage.READY, detail = endpoint.display)
                eventLogger.event("pair_ok", "host" to endpoint.host, "port" to endpoint.port)
                _connectionHint.value = ConnectionHint(
                    "配对完成。OK确定",
                    kind = ConnectionHintKind.PAIRING_COMPLETE
                )
                // 回调非挂起上下文，持久化是 fire-and-forget，放独立协程（与旧实现语义一致）
                scope?.launch(Dispatchers.IO) {
                    try {
                        // FR-36：这次调用的第三参是 `model`，旧代码传的是 `endpoint.host`
                        // （IP 地址）——配对记录里那一列从建立起就是错的，「最近连接」卡片
                        // 只能显示 `尼康相机`。现在把机身自报 Model 归一化成官方全称写进
                        // deviceName，型号原文写进 model；取不到时保留旧的行为（扫描名）。
                        val officialName = CameraModelCatalog.official(ptpSession.lastDeviceModel)
                        deviceRepository.savePairedDevice(
                            endpoint.address,
                            officialName ?: deviceName ?: "尼康相机",
                            ptpSession.lastDeviceModel.orEmpty()
                        )
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Failed to persist WiFi camera")
                    }
                }
            },
            onFail = { reason ->
                funnel.fail(mapConnectorReason(reason), reason)
                _connectionHint.value = null
                // v2.6.4：兜底地址（默认 192.168.1.1）失败的时间戳，供自动重连做冷却
                // （见 [connectToWifiCamera] 的 fallback 冷却分支）。
                //
                // 批次 C-N2：**拓扑类失败不记冷却**。2026-10-12 vivo + Z 50Ⅱ 的 AP 日志里
                // 三轮 28~32 秒失败全部收在 `no_wifi_network`，而每一轮之后 1~4 秒
                // 失败路径自己发起的自动重连都被这枚 180 秒冷却拦死
                // （`connect_ignored reason=fallback_cooldown waited_s=1/2/4/8` 四次全中）；
                // 同一时刻的 `ap_ctx` 却写着 `on_camera_ap=true ssid_is_nikon=true`
                // —— 手机明明已经挂在相机热点上。用户手动点击（豁免冷却）每次立刻成功
                // （gen=5 全程 1751ms）。冷却的前提是「这个地址是盲猜的」，
                // 而这类失败连一次相机地址都没碰到，攒不出那个证据。
                // `ap_route_lost` 属同类，但本轮日志里没有样本，先不并进集合，等数据。
                if (endpoint.host == DEFAULT_FALLBACK_HOST &&
                    !(connFlags.isEnabled(ConnFlags.TOPO_FAIL_NO_COOLDOWN) &&
                        reason in TOPOLOGY_FAILURE_REASONS)
                ) {
                    lastFallbackFailAt = System.currentTimeMillis()
                }
                eventLogger.event(
                    "pair_fail",
                    "host" to endpoint.host, "port" to endpoint.port, "reason" to reason
                )
                // 修复（10-07 日志实锤）：恢复失败后不再干等 —— 日志里 mDNS 明明发现了
                // 相机（hostreg discover_hit 10.105.80.14），但没有任何机制把"发现的地址"
                // 接到连接上，用户只能干看 173s 的蜂窝黑洞。现在失败即自动重发现一次，
                // 命中不同地址就自动接续（单飞闸会挡住与用户点击的竞争）。
                maybeAutoRediscover(endpoint.host, source, reason)
                // 状态行文案由事件监听统一写入（见 observeStateMachine 的 eventListener），
                // 这里不再重复设置，避免两处文案互相覆盖
            },
            // FR-39①：连接器分诊出「InitFail(1) 持续被拒 = 相机不认本机 GUID」时，
            // 点亮"需要主机注册"引导并撤销过期声称。不动连接循环本身。
            onHostRegNeeded = {
                if (connFlags.isEnabled(ConnFlags.STA_INITFAIL1_HOSTREG)) {
                    _staRegisterNeeded.value = true
                    _statusMessage.value =
                        "相机持续拒绝本机（主机未认可）。若相机是为当前 WiFi 新建的配置，" +
                            "请让相机停在连接向导等待画面后点「主机注册」"
                    eventLogger.event("sta_hostreg_hint_escalated", "host" to endpoint.host)
                }
            }
        )
    }

    /** 触发自动重发现的失败类型：地址/网络层面到不了相机（握手类失败不该换地址重试）。 */
    private val AUTO_REDISCOVER_REASONS = setOf(
        "camera_unreachable", "no_camera_subnet", "no_wifi_network", "ap_route_lost"
    )

    /**
     * 批次 C-N2：这些失败发生时**根本没碰到相机地址** —— 手机当时不在那张网上
     * （`no_wifi_network`），或刚加入热点、DHCP 还没拿到地址（`bind_failed`）。
     *
     * 它们不构成「192.168.1.1 这个地址是猜错的」证据，所以不该启动 180 秒的
     * 兜底地址冷却；否则用户重新挂上热点后的那一次自动重连会被白白拦掉
     * （2026-10-12 vivo 日志：四次 `connect_ignored reason=fallback_cooldown`，
     * 每次都发生在 `ap_ctx on_camera_ap=true` 之后的 1~8 秒内）。
     */
    private val TOPOLOGY_FAILURE_REASONS = setOf("no_wifi_network", "bind_failed")

    /**
     * 每轮会话只自动重发现一次；用户主动点连接时重新武装
     * （复位点在 [connectToWifiCamera] 的 USER_TAP 分支，批次 C-N5）。
     */
    private var autoRediscoveryUsed = false

    /**
     * 连接失败后的一次性自动重发现：扫描当前网络里的相机（mDNS + 网段 + ARP），
     * 命中**不同于失败地址**的相机就自动接续连接。
     *
     * 边界：
     * - 只对网络类失败触发（[AUTO_REDISCOVER_REASONS]），握手被拒换地址没有意义；
     * - 每轮会话一次（[autoRediscoveryUsed]），USER_TAP 重新武装 —— 防止与恢复循环互相拉扯；
     * - 命中后以 RECONNECT_TRIGGER 发起 —— 兜底地址的 3 分钟冷却与 FR-37 架构门照常生效，
     *   不会形成重试风暴。
     */
    private fun maybeAutoRediscover(failedHost: String, source: String, reason: String) {
        if (autoRediscoveryUsed || userDisconnectRequested || connectCancelled) return
        if (reason !in AUTO_REDISCOVER_REASONS) return
        autoRediscoveryUsed = true
        eventLogger.event(
            "auto_rediscover", "phase" to "armed",
            "failed_host" to failedHost, "reason" to reason, "source" to source
        )
        scope?.launch(Dispatchers.IO) {
            delay(2_000L)   // 让失败收口/状态行先落定，也别在相机收半开会话的窗口里敲门
            if (userDisconnectRequested || connector.isActive || ptpSession.isConnected()) {
                return@launch
            }
            val cands = runCatching {
                // FR-39④：按当前 STA 子模式选扫描拓扑。旧值硬编码 hotspotMode=true
                //（手机热点时代遗留）—— 同一路由器下 mDNS 套接字不绑 WiFi 网络，
                // 组播探测走默认路由，多播受限的路由器上白丢一路发现。
                // 网段扫描两条拓扑都能跑（内核网卡枚举兜底），此处只把 mDNS/NSD
                // 的出口修正为真实拓扑。
                scanWifiCameras(
                    timeoutMs = 10_000L,
                    hotspotMode = isPhoneHotspotMode(),
                    ptpConfirm = false,
                    earlyExit = true
                )
            }.getOrDefault(emptyList())
            // 批次 C-N3：AP 拓扑下相机自任网关，扫描发现的相机**就是**那个失败地址，
            // 而旧过滤只接受「不同于失败地址」的候选，于是把它当「没发现」丢掉 ——
            // 2026-10-12 vivo 日志 `auto_rediscover phase=miss n=1`：发现了 1 台，
            // 地址正是 192.168.1.1，自动重连等于没跑。
            // 放宽要同时满足三条：闸门开、失败的是兜底地址、手机此刻确实挂在热点上。
            // 「扫描当场发现相机在这个地址」是正向证据，不是盲猜重试；STA 链路逐位不变。
            val sameHostAllowed = connFlags.isEnabled(ConnFlags.AP_REDISCOVER_SAME_HOST) &&
                failedHost == DEFAULT_FALLBACK_HOST &&
                apGatewayResolver.isOnApNetwork()
            val target = cands.firstOrNull { it.ipAddress != failedHost }
                ?: cands.firstOrNull { sameHostAllowed && it.ipAddress == failedHost }
            if (target == null) {
                eventLogger.event(
                    "auto_rediscover", "phase" to "miss", "n" to cands.size,
                    "same_host_allowed" to sameHostAllowed
                )
                return@launch
            }
            if (userDisconnectRequested || connector.isActive || ptpSession.isConnected()) {
                return@launch
            }
            eventLogger.event(
                "auto_rediscover", "phase" to "hit",
                "host" to target.ipAddress, "port" to target.port,
                "same_host" to (target.ipAddress == failedHost)
            )
            withContext(Dispatchers.Main) {
                _connectionHint.value = ConnectionHint(
                    "已发现相机（${target.ipAddress}），正在自动连接…"
                )
                connectToWifiCamera(
                    target.ipAddress,
                    target.port,
                    caller = ConnFunnel.Caller.RECONNECT_TRIGGER
                )
            }
        }
    }

    /**
     * 用户取消相机端配对确认。
     */
    fun cancelPairing() {
        pairingJob?.cancel()
        pairingJob = null
        connector.cancelActive()
        _connectionHint.value = null
        userDisconnectRequested = true
        ptpSession.closeSession()
        stateMachine.dispatch(ConnectionEvent.CameraShutdown)
        userDisconnectRequested = false
        Timber.tag(TAG).i("Pairing cancelled by user")
    }

    /**
     * 用户确认配对完成提示。
     */
    fun confirmPairingComplete() {
        _connectionHint.value = null
    }

    /**
     * 扫描当前 WiFi 网络中的尼康相机（UDP 5353 + TCP 15740 探测）。
     *
     * @param ptpConfirm 透传 [WifiScanner.scan]：false 时全链路只 TCP 筛探（FR-31③），
     *   供"扫完立刻开注册链路"的场景使用，避免 InitCommand 占住相机唯一槽位。
     * @param earlyExit 透传 [WifiScanner.scan]：强候选命中即提前收工（FR-31④）。
     */
    suspend fun scanWifiCameras(
        timeoutMs: Long = 18_000L,
        hotspotMode: Boolean = false,
        ptpConfirm: Boolean = false,
        earlyExit: Boolean = false
    ): List<WifiCameraCandidate> {
        if (apConnection.engaged) return emptyList()
        // STA: 显式拿到 WiFi Network，让 scan() 内部的 mDNS/探测 Socket 绑定到 WiFi，
        // 避免手机蜂窝数据等其它网络抢走默认路由导致扫描失败。
        val network = if (hotspotMode) null else wifiManager.currentWifiNetwork()
        val candidates = wifiScanner.scan(timeoutMs, network, hotspotMode, ptpConfirm, earlyExit).toMutableList()
        // 扫描失败时直接复用历史 IP 发起 PTP/IP，避免每次都全段盲扫。
        // RC-3：地址统一走 WifiEndpoint 归一化（前导零校正、非法段拦截）
        val last = runCatching { deviceRepository.getLastAutoConnectDevice() }.getOrNull()
        val lastEndpoint = last?.let { WifiEndpoint.parse(it.address) }
        if (lastEndpoint != null &&
            candidates.none { it.ipAddress == lastEndpoint.host }
        ) {
            // 历史 IP 需要先确认可达，避免把已失效地址展示给用户。
            // FR-31③：ptpConfirm=false 时只做 TCP 确认 —— 历史 IP 若就是即将注册的相机，
            // 一次 InitCommand 探测就足以让紧随其后的注册握手被 reason=1 拒掉。
            val alive = if (ptpConfirm) {
                val route = staRoutes.resolve(lastEndpoint.host, network)
                PtpIpProbe.probeDetailed(lastEndpoint.host, lastEndpoint.port, 1000L,
                    route.network, route.localAddress) == PtpIpProbe.ProbeResult.OK
            } else {
                val route = staRoutes.resolve(lastEndpoint.host, network)
                PtpIpProbe.tcpConnectOnly(lastEndpoint.host, lastEndpoint.port, 1000L,
                    route.network, route.localAddress)
            }
            if (alive) {
                candidates.add(
                    WifiCameraCandidate(
                        lastEndpoint.host,
                        lastEndpoint.port,
                        last.deviceName.ifBlank { "尼康相机(历史)" },
                        "sta-history"
                    )
                )
            }
        }
        return candidates
    }

    /** B4：转发最近一次 WiFi 扫描统计（失败原因可见化的数据源） */
    val lastWifiScanStats: kotlinx.coroutines.flow.StateFlow<WifiScanner.ScanStats?>
        get() = wifiScanner.lastScanStats

    /**
     * 后台健康检查/启动时恢复最后配对的设备。
     */
    suspend fun reconnectLastDevice(): Boolean {
        if (connectCancelled) return false
        return try {
            val device = deviceRepository.getLastAutoConnectDevice()
            if (device != null) {
                val endpoint = WifiEndpoint.parse(device.address)
                if (endpoint != null) {
                    connectToWifiCamera(
                        ipAddress = endpoint.host,
                        port = endpoint.port,
                        deviceName = device.deviceName,
                        caller = ConnFunnel.Caller.HEALTH_WORKER
                    )
                } else {
                    connectToDevice(device.address)
                }
                true
            } else {
                startScan()
                false
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Reconnect to last device failed")
            false
        }
    }

    /**
     * 开始扫描设备
     */
    fun startScan() {
        bleManager.startScan()
    }

    fun stopScan() {
        bleManager.stopScan()
    }

    val discoveredDevices = bleManager.discoveredDevices

    /**
     * 监听 BLE 事件并驱动状态机
     */
    private fun observeBleEvents() {
        scope?.launch {
            bleManager.connectionState.collect { bleState ->
                when (bleState) {
                    com.nikonlink.app.device.ble.BleConnectionState.CONNECTED -> {
                        stateMachine.dispatch(ConnectionEvent.BleConnected)
                    }
                    com.nikonlink.app.device.ble.BleConnectionState.DISCONNECTED -> {
                        if (stateMachine.state.value != ConnectionState.DISCONNECTED && !userDisconnectRequested) {
                            stateMachine.dispatch(ConnectionEvent.BleDisconnected)
                        }
                    }
                    else -> {}
                }
            }
        }

        // BLE 连接失败（地址无效/GATT 错误）进入可恢复重试
        scope?.launch {
            bleManager.connectFailed.collect {
                if (connectCancelled) return@collect
                Timber.tag(TAG).w("BLE connect failed, scheduling retry")
                stateMachine.dispatch(ConnectionEvent.ErrorOccurred("BLE 连接失败", recoverable = true))
            }
        }

        // BLE 配对阶段提示（相机端按 OK 后才会进入持续连接）
        scope?.launch {
            bleManager.pairingMessage.collect { message ->
                _connectionHint.value = message?.let {
                    ConnectionHint(it, kind = ConnectionHintKind.WAITING_FOR_CAMERA)
                }
            }
        }

        // 旧 AP 连接链路已删除：不再监听 BLE WiFi 凭证自动升级（specifier 重入相机热点
        // 会抖动网络、且升级完成后旧链路会抢建 PTP 会话，把工作树 AP 会话踢掉）。

        // 监听新文件通知
        scope?.launch {
            bleManager.fileNotification.collect { notification ->
                Timber.tag(TAG).i("New file: ${notification.fileName} (${notification.fileSize} bytes)")
                // 旧 AP 连接链路已删除：新文件通知不再自动重入相机热点。
                // 设置「自动下载新照片」开启时，同步最新照片入队
                transferManager.scheduleAutoSync()
            }
        }
    }

    /**
     * FR-33 C4：会话期重复掉线 → 一次性 ROM 指引（纯展示，不改任何连接行为）。
     *
     * 系统对「非默认且无持有」的无互联网热点做回收是 AP 模式「相机显示无法连接并关热点」
     * 的根因（docs/非上网热点被系统回收-根因与修复方案-2026-10-02.md）。C1/C2 已从
     * 根上持有，但仍存在「连持有也照杀」的 OEM 助理策略 —— 3 分钟内掉 2 次不是巧合，
     * 把该 ROM 的开关指引送进状态行。每次启动只报一次。
     */
    private fun noteSessionWifiDrop() {
        val now = System.currentTimeMillis()
        val count: Int
        synchronized(sessionWifiDropAt) {
            sessionWifiDropAt.addLast(now)
            while (sessionWifiDropAt.isNotEmpty() &&
                now - sessionWifiDropAt.first() > WIFI_DROP_GUIDANCE_WINDOW_MS
            ) {
                sessionWifiDropAt.removeFirst()
            }
            if (sessionWifiDropAt.size < 2 || wlanGuidanceShown) return
            wlanGuidanceShown = true
            count = sessionWifiDropAt.size
        }
        eventLogger.event("wlan_guidance", "reason" to "repeat_drop", "n" to count)
        _statusMessage.value = (preflight.wlanGuidanceText()
            ?: "系统 3 分钟内两次断开相机热点：请在系统 WLAN 设置里关闭「智能切换/避开不良网络」类开关") +
            "；关闭后仍掉线请导出日志反馈（包内已带链路层诊断）"
    }

    /**
     * 通过 BLE 通知相机恢复 WiFi AP，同时用已缓存凭证在手机侧重连。
     */
    fun requestWifiReconnect() {
        if (connectCancelled) return
        scope?.launch {
            delay(WIFI_UPGRADE_DELAY_MS)
            if (bleManager.isConnected()) {
                bleManager.requestWifiReconnect()
            } else {
                Timber.tag(TAG).i("BLE not connected, trying cached WiFi directly")
            }
            if (!wifiManager.isConnected()) {
                wifiManager.reconnect()
            }
        }
    }

    /**
     * 等待 PTP 会话就绪，供传输页在 WiFi 通道建立后继续读取照片。
     */
    suspend fun awaitPtpSession(timeoutMs: Long = 20000L): Boolean {
        return withTimeoutOrNull(timeoutMs) {
            while (!ptpSession.isConnected()) {
                delay(250)
            }
            true
        } ?: false
    }

    /**
     * STA 主机注册（式）：发送 PrepareHost(0x952B) / ConfirmHost(0x935A)，
     * 把本机 GUID 注册为相机信任主机。
     * 注册成功后，相机切 STA 模式才会放行 InitCommandRequest（否则会 InitFail 拒绝）。
     *
     * 两条路径：
     * - **STA 已连接**：保留现有会话内注册路径；AP 使用期间禁止进入本入口；
     * - **未连接**（v2.6.6 FR-30）：相机已连上本机热点/同一路由器并停在向导时，
     *   先做一轮受限发现拿到 endpoint，再交 [StaHostRegistrar] 开临时通道完成注册 ——
     *   不再要求「先通过 AP 连上相机」。2026-10-01 诊断日志的 host-register 段
     *   证明注册本就是一条不依赖既有会话的独立链路。
     */
    suspend fun registerStaHost(
        onProgress: ((String) -> Unit)? = null
    ): HostRegistrationResult {
        if (apConnection.engaged) {
            return HostRegistrationResult.Failure("ap_active", detail = "AP 链路使用中，请先显式断开 AP，再进行 STA 注册")
        }
        if (!staRegistrationActive.compareAndSet(false, true)) {
            return HostRegistrationResult.Failure("busy", detail = "主机注册正在进行")
        }
        try {
            if (connector.isActive || pairingJob?.isActive == true || recoveryJob?.isActive == true) {
                return HostRegistrationResult.Failure("busy", detail = "STA 连接正在进行，请先断开后再注册")
            }
            val result = registerStaHostInternal(onProgress)
            if (result is HostRegistrationResult.Success) {
                staProfileReadyAt = android.os.SystemClock.elapsedRealtime() + 15_000L
            }
            return result
        } finally {
            staRegistrationActive.set(false)
        }
    }

    private suspend fun registerStaHostInternal(
        onProgress: ((String) -> Unit)?
    ): HostRegistrationResult {
        if (!ptpSession.isConnected()) {
            return registerStaHostStandalone(onProgress)
        }
        // v2.6.3 R2（ConnFlags.HOSTREG_PRECHECK）：发 0x952B 之前先看相机**当前模式**
        // 有没有把它列进 OperationsSupported。机身 AP 与主机配置向导都在
        // 192.168.1.1 提供 PTP/IP，但只有向导支持注册 —— 这是唯一能在**发命令之前**
        // 分辨两者的信号，省掉一次注定失败的往返和一句含糊的报错。
        // ops 为 null（没取到/解析失败）时不拦，按旧路径盲发。
        if (connFlags.isEnabled(ConnFlags.HOSTREG_PRECHECK)) {
            val ops = ptpSession.lastSupportedOperations
            if (ops != null && !ops.contains(PtpConstants.OP_NIKON_HOST_REGISTRATION_PREPARE)) {
                eventLogger.event("hostreg", "phase" to "precheck_blocked", "ops" to ops.size)
                return HostRegistrationResult.Failure(
                    phase = "precheck",
                    detail = "相机当前模式不支持主机注册（0x952B 不在它声明的能力列表里）。\n" +
                        "多数情况是相机没在 STA 主机配置向导里 —— 普通「连接至智能设备」的 " +
                        "WiFi 热点也能连上，但它不接受注册。\n" +
                        "请在相机上重新进入「Wi-Fi连接（STA mode）」或「连接至 PC」的网络设定向导，" +
                        "停在「正在等待连接 / 等待计算机」的画面后再点注册。"
                )
            }
        }

        val result = ptpSession.registerHost(onProgress)
        if (result is HostRegistrationResult.Success) {
            prefs.edit().putBoolean(PREFS_STA_HOST_REGISTERED, true).apply()
            _staHostRegistered.value = true
            _staRegisterNeeded.value = false
            // FR-39②：已连接态注册 —— 相机 IP 从最近一次的连接证据取。
            noteHostRegSubnet(realCameraIp ?: pairedDeviceAddress?.let { addr ->
                WifiEndpoint.parse(addr)?.host
            })
        }
        return result
    }

    /**
     * FR-30：未连接态自主注册。发现不到相机时给出两条可照做的路径，
     * 而不是旧版那句把 STA 现场判死的「请先通过 WiFi 连上相机（AP 模式）」。
     */
    private suspend fun registerStaHostStandalone(
        onProgress: ((String) -> Unit)?
    ): HostRegistrationResult {
        // FR-32：reason=1 冷却。机身收回半开会话要几十秒，冷却窗内重发只会
        // 重复已知结论，并把向导态往失败态上推（2026-10-02 真机连拒 4 次）。
        if (connFlags.isEnabled(ConnFlags.STA_REG_REASON1_COOLDOWN)) {
            val since = System.currentTimeMillis() - lastRegReason1At
            if (lastRegReason1At != 0L && since < REG_REASON1_COOLDOWN_MS) {
                val remain = ((REG_REASON1_COOLDOWN_MS - since) / 1000L).coerceAtLeast(1L)
                eventLogger.event(
                    "hostreg", "phase" to "cooldown", "transport" to "standalone", "remain_s" to remain
                )
                return HostRegistrationResult.Failure(
                    phase = "cooldown",
                    detail = "相机刚报过「槽位被占」（reason=1），机身收回旧会话还要几十秒。\n" +
                        "请约 $remain 秒后再点注册；连点只会重复被拒，还会把相机向导推入失败态。"
                )
            }
        }
        onProgress?.invoke("正在本地网络寻找相机…")
        eventLogger.event("hostreg", "phase" to "discover_start", "transport" to "standalone")
        // FR-31③④：注册发现**不发 InitCommand**（会占住相机唯一槽位，把紧随其后的
        // 注册握手挤成 reason=1；2026-10-02 真机连拒 4 次），且强候选命中即收，
        // 不再跑满扫描预算（旧实测 discover 段 8~18s，发现代际 1.4s）。
        val candidates = runCatching {
            scanWifiCameras(
                timeoutMs = REG_DISCOVERY_TIMEOUT_MS,
                hotspotMode = isPhoneHotspotMode(),
                ptpConfirm = false,
                earlyExit = true
            )
        }
            .onFailure {
                eventLogger.event(
                    "hostreg", "phase" to "discover_error",
                    "transport" to "standalone", "err" to it.javaClass.simpleName
                )
            }
            .getOrDefault(emptyList())
        val candidate = pickRegistrationCandidate(candidates)
        if (candidate == null) {
            eventLogger.event(
                "hostreg", "phase" to "discover_empty",
                "transport" to "standalone", "n" to candidates.size
            )
            return HostRegistrationResult.Failure(
                phase = "not_connected",
                detail = "相机未连接，本地网络里也没找到可注册的相机。\n" +
                    "请让相机连上本机热点（或与手机同一路由器），停在" +
                    "「连接至 PC / 连接至计算机」向导的等待画面，再点注册。\n" +
                    "如路由器开启了客户端隔离，请关闭隔离或改用本机热点。"
            )
        }
        eventLogger.event(
            "hostreg", "phase" to "discover_hit", "transport" to "standalone",
            "host" to candidate.ipAddress, "source" to candidate.source
        )
        val result = staHostRegistrar.register(WifiEndpoint(candidate.ipAddress, candidate.port), onProgress)
        if (result is HostRegistrationResult.Failure &&
            result.initFailReason == PtpConstants.INIT_FAIL_CONNECTION_IN_USE
        ) {
            lastRegReason1At = System.currentTimeMillis()
        }
        if (result is HostRegistrationResult.Success) {
            prefs.edit().putBoolean(PREFS_STA_HOST_REGISTERED, true).apply()
            _staHostRegistered.value = true
            _staRegisterNeeded.value = false
            // FR-39②：自主注册路径 —— 注册候选的 IP 就是相机当前所在网段。
            noteHostRegSubnet(candidate.ipAddress)
        }
        return result
    }

    /** FR-39②：注册证据落 /24 前缀；IP 拿不到就不写（回落全局布尔口径）。 */
    private fun noteHostRegSubnet(cameraIp: String?) {
        if (!connFlags.isEnabled(ConnFlags.STA_HOSTREG_NET_SCOPED)) return
        val prefix = cameraIp?.let { subnetPrefixOf(it) } ?: return
        prefs.edit().putString(PREFS_STA_HOSTREG_SUBNET, prefix).apply()
        eventLogger.event("sta_hostreg_subnet_noted", "subnet" to prefix)
    }

    /** IPv4 的 /24 前缀文本（"192.168.1.50" → "192.168.1"）；非合法 IPv4 返回 null。 */
    private fun subnetPrefixOf(host: String): String? {
        val parts = host.trim().split('.')
        if (parts.size != 4 || parts.any { it.toIntOrNull() !in 0..255 }) return null
        return parts.subList(0, 3).joinToString(".")
    }

    /**
     * 监听 WiFi 事件
     */
    private fun observeWifiEvents() {
        scope?.launch {
            wifiManager.wifiState.collect { wifiState ->
                when (wifiState) {
                    com.nikonlink.app.device.wifi_ap.WifiChannelState.CONNECTED -> {
                        // 旧 AP 连接链路已删除：不再自动建立旧 PTP 会话（与工作树 AP 会话
                        // 争抢相机唯一 PTP/IP 客户端槽）。AP 连接一律走 com.camerakit。
                        transferManager.scheduleAutoSync()
                    }
                    com.nikonlink.app.device.wifi_ap.WifiChannelState.DISCONNECTED -> {
                        if (stateMachine.state.value == ConnectionState.FULLY_CONNECTED ||
                            stateMachine.state.value == ConnectionState.WIFI_UPGRADING) {
                            noteSessionWifiDrop()
                            stateMachine.dispatch(ConnectionEvent.WifiDisconnected)
                            // 旧 AP 连接链路已删除：不再自动经 BLE 重入相机热点（网络抖动会掀掉
                            // 工作树 AP 会话）。
                        }
                    }
                    else -> {}
                }
            }
        }

        // WiFi 网络丢失时尝试重连
        scope?.launch {
            wifiManager.networkLost.collect {
                Timber.tag(TAG).w("WiFi network lost, attempting recovery")
                if (pairedDeviceAddress?.startsWith("wifi:") == true) {
                    staNetworkLost = true
                    eventLogger.event("wifi_sta", "state" to "network_lost")
                    Timber.tag(TAG).i("STA camera link: network lost, waiting for network restore")
                }
                // 旧 AP 连接链路已删除：网络丢失不再自动重入相机热点。
            }
        }
    }

    /**
     * 相机主动拒绝握手（InitFail）说明 STA 门控未解除 → 提示需要做主机注册。
     * 只在收到 InitFail 时触发，网络类失败（无 WiFi / 相机不可达）不误报。
     *
     * 根据拒绝阶段提供指引，但拒绝码不能证明主机注册已经生效。
     * reason=3 保留历史提示分支，不再由它写入持久化的已注册标记。
     * 闸门关掉 = 回到"一律需要注册"的旧行为。
     */
    private fun observeHostRegistrationHint() {
        scope?.launch {
            ptpSession.lastInitFailReason.collect { reason ->
                if (reason == null) return@collect
                eventLogger.event("sta_hostreg_hint", "reason" to reason)
                val graded = connFlags.isEnabled(ConnFlags.HOSTREG_HINT_V2)
                when {
                    graded && reason == PtpConstants.INIT_FAIL_HOST_ALREADY_CONNECTED -> {
                        _statusMessage.value =
                            "相机拒绝了握手（reason=3），请检查机身模式与配对状态；此响应不能确认注册成功"
                        eventLogger.event("sta_hostreg_grade", "grade" to "registration_unconfirmed")
                    }

                    graded && reason == PtpConstants.INIT_FAIL_CONNECTION_IN_USE -> {
                        // 单槽被占：不动注册标记，等机身把上一代收干净后自动重试
                        _statusMessage.value =
                            "相机正忙：上一次的连接还没被机身收干净，稍等十几秒会自动重试"
                        eventLogger.event("sta_hostreg_grade", "grade" to "busy_wait")
                    }

                    else -> {
                        // 含 graded=false 的全部情况：维持"需要注册"的旧行为
                        _staRegisterNeeded.value = true
                        if (graded) {
                            eventLogger.event("sta_hostreg_grade", "grade" to "needs_register")
                        }
                        revokeStaleHostClaim(reason)
                    }
                }
                promoteAddressOnInitFail()
            }
        }
    }

    /**
     * 收到 InitFail 就把当前地址记为「已确认的真实相机 IP」（v2.6）。
     *
     * 为什么被拒也算确认：`InitFail` 是**机身自己发的 PTP/IP 包**。能收到它，
     * 就说明这个地址上确实有一台尼康相机在应答 —— 这比"TCP 端口开着"强得多，
     * 只是它不认本机这个客户端而已。
     *
     * 旧实现只在整条连接成功时才提升 [realCameraIp]（`:1015`），于是被拒的地址
     * 一律不被记住，App 重启后 `resolvePtpTarget` 回落到硬编码的 192.168.1.1。
     * 真机日志实证这次回落的代价：01:11:07 起对 192.168.1.1 / 192.168.0.1 /
     * 192.168.3.1 / 10.0.0.1 各探一次全部 TIMEOUT（`ap_probe grade=TIMEOUT`，
     * 源地址是蜂窝的 /10.56.31.140），随后 `socket_try err=TIMEOUT ms=30027` ——
     * 而相机其实一直在 10.184.219.14（手机自己的热点上，`in_subnet=true`）。
     * 40 秒纯浪费，且用户看到的是"连不上"。
     */
    private fun promoteAddressOnInitFail() {
        if (!connFlags.isEnabled(ConnFlags.IP_PROMOTE)) return
        val endpoint = pairedDeviceAddress?.let { WifiEndpoint.parse(it) } ?: return
        if (endpoint.host == DEFAULT_FALLBACK_HOST) return
        if (realCameraIp == endpoint.host) return
        realCameraIp = endpoint.host
        eventLogger.event("camera_ip_promoted", "host" to endpoint.host, "evidence" to "init_fail")
        Timber.tag(TAG).i("InitFail 证明 ${endpoint.host} 上就是相机，记为真实地址")
    }

    /**
     * FR-06：机身刚刚明确拒绝过本机，「已注册」就必须从「声称」退回「未确认」。
     *
     * 旧实现只在 ConfirmHost 回过 OK 时写一次永久布尔，之后无论被拒多少次都继续显示
     * 「已完成主机注册」—— 于是注册按钮既骗人，也让"STA 首连成功率"这件事无法解释。
     * 闸门关掉即回到那次性的旧行为（逐位等价）。
     */
    private fun revokeStaleHostClaim(reason: Int) {
        if (!connFlags.isEnabled(ConnFlags.HOSTREG_VERIFY)) return
        if (!_staHostRegistered.value) return
        _staHostRegistered.value = false
        prefs.edit().putBoolean(PREFS_STA_HOST_REGISTERED, false).apply()
        eventLogger.event("sta_hostreg_revoked", "reason" to reason)
        Timber.tag(TAG).i("STA 主机注册标记已撤销：相机回 InitFail(0x%x)", reason)
    }

    /**
     * STA 直连场景的网络监护：路由器断网后置标记，网络恢复即重建 PTP 会话。
     * 补原实现缺口（旧逻辑只覆盖 BLE+相机AP 场景，纯 WiFi 直连断网后无法自愈）。
     */
    private fun observeStaRecovery() {
        scope?.launch {
            wifiManager.networkAvailable.collect { network ->
                if (staNetworkLost && !userDisconnectRequested && !connectCancelled &&
                    pairedDeviceAddress?.startsWith("wifi:") == true &&
                    !connector.isActive
                ) {
                    staNetworkLost = false
                    eventLogger.event("wifi_sta", "state" to "network_restored")
                    Timber.tag(TAG).i("STA WiFi network restored, rebuilding PTP session over $network")
                    recoverWifiSession(network)
                }
            }
        }
    }

    // 旧 AP 一键连接（免扫描 + 系统 WLAN 面板 + specifier + 武装回连）已整体移除：
    // AP 前端唯一连接方式 = 工作树连接方案（com.camerakit.client.ApCameraClient）。

    /** 手机当前是否挂在相机热点上（UI 分流用）。 */
    fun isOnCameraAp(): Boolean = apGatewayResolver.isOnCameraAp()

    /** 当前所连 SSID（无权限/未连接为 null）—— AP 页签 Wi-Fi 状态行用。 */
    fun connectedSsid(): String? = apGatewayResolver.connectedSsid()

    /**
     * FR-36：本次 PTP/IP 会话里机身自报的 `Model` 原文（未取到为 null）。
     * 设备页的相机全称拿它做第二顺位来源——比参数轮询早，连上瞬间就有。
     */
    fun sessionCameraModel(): String? = ptpSession.lastDeviceModel

    /**
     * FR-37：设备页当前的 STA 架构是不是「FTP 推送收图」。
     *
     * 键与 `AppSettings.staArchitecture` 同一个 prefs 文件（`nl_settings` / `sta_arch`）——
     * 这里直接读而不注入 AppSettings，是因为本类已经用同样方式读 `wifi_band_5g_prefer`，
     * 且 ConnectionManager 的构造参数有 12 个，为一个布尔不加依赖。
     */
    private fun isFtpPushArchitecture(): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(
                PREFS_STA_ARCH,
                com.nikonlink.app.shared.common.AppSettings.STA_ARCH_PTP
            ) == com.nikonlink.app.shared.common.AppSettings.STA_ARCH_FTP

    /**
     * 设备页当前的 STA 子模式是不是「连接手机热点」。
     *
     * 与 [isFtpPushArchitecture] 同一个理由：不为本布尔给构造器加依赖。
     * 键与 `AppSettings.staSubMode` 一致（`nl_settings` / `sta_sub_mode`）。
     *
     * 它决定两件事：扫描走热点拓扑（内核网卡枚举补网段，不依赖 ConnectivityManager），
     * 以及预检里「WLAN 客户端开关」这条该不该拦 —— 见 [PreflightGate.wifiSwitchOn]。
     */
    private fun isPhoneHotspotMode(): Boolean =
        prefs.getString(
            PREFS_STA_SUB_MODE,
            com.nikonlink.app.shared.common.AppSettings.STA_MODE_SAME_WIFI
        ) == com.nikonlink.app.shared.common.AppSettings.STA_MODE_PHONE_HOTSPOT

    /**
     * 监听状态机变化，更新 UI 状态
     */
    private fun observeStateMachine() {
        stateListener?.let { stateMachine.removeStateListener(it) }
        stateListener = { oldState, newState ->
            // 2026-10-12 状态文案清理：BLE_CONNECTED 只说明「BLE 通道在线」这一个子状态，
            // 而 AP/STA/USB 直连根本不经过 BLE —— 该态对非 BLE 链路实际含义是
            // 「WiFi 掉了、在等恢复」，再显示「BLE 已连接」是把用户往错的方向引
            // （用户原话：连接成功后状态栏显示 BLE 连接成功，但实际并不依赖 BLE）。
            // 一律按 BLE 实际连接态与设备类型给文案，不按状态名想当然。
            _statusMessage.value = when (newState) {
                ConnectionState.DISCONNECTED -> "未连接"
                ConnectionState.CONNECTING -> "正在连接..."
                ConnectionState.BLE_CONNECTED -> {
                    when {
                        bleManager.isConnected() -> "BLE 已连接"
                        pairedDeviceAddress?.startsWith("wifi:") == true -> "连接中断，正在恢复..."
                        else -> "连接中断，正在重连..."
                    }
                }
                ConnectionState.WIFI_UPGRADING -> "正在建立 WiFi 通道..."
                ConnectionState.FULLY_CONNECTED -> {
                    when {
                        pairedDeviceAddress?.startsWith("wifi:") == true -> "WiFi 已连接，相机确认成功"
                        bleManager.isConnected() -> "BLE + WiFi 已连接"
                        // USB 等不经过 BLE 的直连：不借 BLE 的名
                        else -> "已连接"
                    }
                }
                ConnectionState.ERROR_WAITING_RETRY -> "连接中断，正在重试..."
            }
            when (newState) {
                ConnectionState.DISCONNECTED -> connectedSince = null
                ConnectionState.BLE_CONNECTED,
                ConnectionState.FULLY_CONNECTED -> {
                    if (connectedSince == null) connectedSince = System.currentTimeMillis()
                }
                else -> {}
            }
        }
        stateMachine.addStateListener(stateListener!!)
        // v1.3.2（STA 反馈修复）：失败原因不再依赖状态变化。
        // 状态回调只在状态迁移时触发，而"WiFi 没连 / 相机不可达"这类失败往往在
        // 状态推进之前就发生 —— 旧版因此静默，UI 停在旧文案。事件级监听保证
        // 任何 ErrorOccurred 都会把原因写到状态行上。
        eventListener?.let { stateMachine.removeEventListener(it) }
        val listener: (ConnectionEvent) -> Unit = { event ->
            if (event is ConnectionEvent.ErrorOccurred) {
                // P2：小米/红米系 ROM 在连接失败时追加针对性引导。仅改提示文案，不改变任何
                // 连接 / 重试 / 绑定行为（RomDetector 只读 Build / 系统属性，且用 runCatching 包住）。
                _statusMessage.value = if (RomDetector.isXiaomi) {
                    "${event.message}\n${RomDetector.XIAOMI_HINT}"
                } else {
                    event.message
                }
                Timber.tag(TAG).w("Connection error surfaced to UI: ${_statusMessage.value}")
            }
        }
        eventListener = listener
        stateMachine.addEventListener(listener)
    }

    /**
     * PTP/IP 会话断开后自动恢复（WiFi 直连场景没有 BLE 兜底）。
     *
     * 2026-10-12 断连自动处理：WiFi 直连设备（pairedDeviceAddress 为 wifi:）会话丢失时，
     * 旧实现派发 [ConnectionEvent.WifiDisconnected] → 状态机落 BLE_CONNECTED：
     * ① 界面显示「BLE 已连接」的假连接（该链路根本不经过 BLE，见状态文案清理）；
     * ② BLE_CONNECTED 对 recoverable 错误不再迁移，恢复失败后状态永久卡死，
     *    用户只能手动点「断开连接」复位。
     * 改派 [ConnectionEvent.HeartbeatTimeout]（PTP 会话心跳丢失的准确语义，
     * 此前该事件无生产者）→ ERROR_WAITING_RETRY「连接中断，正在重试…」+
     * 指数退避自动重连（observeReconnectTrigger 对 wifi: 设备走 WiFi 重连分支），
     * 重试预算耗尽时 ErrorOccurred(不可恢复) 经状态机新分支落 DISCONNECTED
     * 「未连接」—— 全程自动，无需用户手动断开。
     */
    private fun observePtpEvents() {
        scope?.launch {
            ptpSession.sessionState.collect { state ->
                if ((state == PtpSessionState.ERROR || state == PtpSessionState.DISCONNECTED) &&
                    !userDisconnectRequested && !connectCancelled &&
                    !connector.isActive && pairingJob?.isActive != true &&
                    stateMachine.state.value != ConnectionState.DISCONNECTED &&
                    pairedDeviceAddress?.startsWith("wifi:") == true
                ) {
                    Timber.tag(TAG).w("PTP session lost, attempting recovery")
                    stateMachine.dispatch(ConnectionEvent.HeartbeatTimeout)
                    recoverWifiSession()
                }
            }
        }
    }

    /**
     * USB 有线通道独立于无线状态机运行；传输层始终优先使用 USB。
     */
    private fun observeUsbEvents() {
        scope?.launch {
            usbPtpManager.usbState.collect { state ->
                Timber.tag(TAG).d("USB state changed: $state")
                // v2.2（G12）：USB 也纳入同一条漏斗，别再各说各话
                if (state == UsbConnectionState.CONNECTING && !funnel.hasOngoing("USB")) {
                    // v2.6：USB 的 conn_attempt 此前一律 `caller=unknown`，
                    // 于是"用户插了一次线"和"UsbPtpManager 自己的退避循环重试了 8 轮"
                    // 在日志里长得一模一样 —— 而这两者的处置完全相反。
                    funnel.begin("USB", caller = ConnFunnel.Caller.USB_STATE.code)
                    funnel.stage(ConnFunnel.Stage.PREFLIGHT)
                } else if (state == UsbConnectionState.CONNECTED && funnel.hasOngoing("USB")) {
                    funnel.stage(ConnFunnel.Stage.READY)
                }
                if (state == UsbConnectionState.ERROR && funnel.hasOngoing("USB")) {
                    funnel.fail(
                        funnelReasonForUsbError(),
                        usbPtpManager.usbErrorMessage.value ?: "usb_error"
                    )
                }
            }
        }
    }

    /** 把 USB 的分类文案映射回统一原因码。 */
    private fun funnelReasonForUsbError(): ConnFunnel.Reason {
        // v2.6：优先用机器可读码。文案关键词匹配留作兜底 ——
        // 它对 `no_ptp_interface` / `claim_failed` 是对的（那两句提示里说的就是接口与占用），
        // 唯独 `session_open_failed` 会被误伤：那句提示是**给用户的建议**，
        // 里面写着"确认 USB 模式为 PTP/MTP"，于是命中 `contains("模式")`
        // 被判成 NO_USB_INTERFACE，而 `usb_open ok=true model=Z 50II` 已经证伪了它。
        when (usbPtpManager.usbFailCode.value) {
            "session_open_failed" -> return ConnFunnel.Reason.USB_PTP_NO_RESPONSE
            "no_ptp_interface" -> return ConnFunnel.Reason.NO_USB_INTERFACE
            "claim_failed" -> return ConnFunnel.Reason.CLAIM_FAILED
            "open_null" -> return ConnFunnel.Reason.NO_USB_INTERFACE
        }
        val msg = usbPtpManager.usbErrorMessage.value.orEmpty()
        return when {
            msg.contains("OTG") -> ConnFunnel.Reason.OTG_DISABLED
            msg.contains("权限") -> ConnFunnel.Reason.USB_PERMISSION_DENIED
            msg.contains("占用") || msg.contains("接口") -> ConnFunnel.Reason.CLAIM_FAILED
            msg.contains("模式") -> ConnFunnel.Reason.NO_USB_INTERFACE
            msg.contains("超时") -> ConnFunnel.Reason.SESSION_DROP
            else -> ConnFunnel.Reason.UNKNOWN
        }
    }

    /** 连接类失败码 → 统一原因码（不新增语义，只是收口）。 */
    private fun mapConnectorReason(reason: String): ConnFunnel.Reason = when {
        // FR-20④：BIND_FAILED 这个原因码自加入起就是**零调用点**的 dead branch ——
        // 「连了一张到不了相机的 WiFi」当时会被归进 NO_WIFI_NETWORK，
        // 于是把"换一张网"的场景指引到"去连 WiFi"那一句上。
        reason.contains("bind_failed") -> ConnFunnel.Reason.BIND_FAILED
        reason.contains("no_wifi_network") -> ConnFunnel.Reason.NO_WIFI_NETWORK
        // v2.6.6 FR-29①：改挂 CAMERA_UNREACHABLE。原来映射到 TCP_TIMEOUT，而那个码
        // 全仓零生产者 —— STA 最高频的失败因此在日志里长期写着"端口超时"，误导排查。
        reason.contains("camera_unreachable") -> ConnFunnel.Reason.CAMERA_UNREACHABLE
        // 修复：蜂窝黑洞快速收口（保存地址已不在本机任何网段）—— 本质是"不在相机网络"
        reason.contains("no_camera_subnet") -> ConnFunnel.Reason.NOT_ON_CAMERA_AP
        // FR-38：AP 路由复查+重绑仍不通 —— 本质仍是"到不了相机的网络"，归同一桶统计
        reason.contains("ap_route_lost") -> ConnFunnel.Reason.CAMERA_UNREACHABLE
        // v2.6.6 FR-29②：这两类是"我们这轮没跑完"，不是相机的问题，必须能与 UNKNOWN 分开统计。
        reason.contains("loop_error") -> ConnFunnel.Reason.LOOP_ERROR
        reason.contains("round_budget_exhausted") -> ConnFunnel.Reason.ROUND_BUDGET_EXHAUSTED
        reason.contains("event_ack_timeout") -> ConnFunnel.Reason.EVENT_ACK_TIMEOUT
        // 争抢型必须先判：它是"相机把连接位给了别人"，不是"握手失败"，指引完全不同
        reason.contains("ptp_busy_other_client") -> ConnFunnel.Reason.PTP_BUSY_OTHER_CLIENT
        // "denied" 要在下面的 ptp_handshake 之前判，否则被它的 contains 抢先吃掉
        reason.contains("ptp_handshake_denied") -> ConnFunnel.Reason.PTP_INIT_REJECTED
        reason.contains("ptp_handshake") -> ConnFunnel.Reason.PTP_HANDSHAKE_FAILED
        reason.contains("invalid_endpoint") -> ConnFunnel.Reason.NOT_ON_CAMERA_AP
        reason.contains("not_started") -> ConnFunnel.Reason.AP_NOT_FOUND
        else -> ConnFunnel.Reason.UNKNOWN
    }

    private fun recoverWifiSession(network: android.net.Network? = null) {
        if (connectCancelled) return
        if (apConnection.engaged || staRegistrationActive.get() ||
            android.os.SystemClock.elapsedRealtime() < staProfileReadyAt
        ) return
        val endpoint = pairedDeviceAddress?.let { WifiEndpoint.parse(it) } ?: return
        // 旧 AP 连接链路已删除：恢复路径绕过 connectToWifiCamera 直连 connector，
        // 若放行 AP 目标会在工作树 AP 会话刚建立时抢建第二条 PTP/IP 连接，
        // 把 kit 会话从相机唯一的客户端槽里踢掉（表现为「连上不到 1 秒即断」）。
        if (endpoint.host == DEFAULT_FALLBACK_HOST) {
            eventLogger.event("wifi_recover_start", "host" to endpoint.host, "skip" to "ap_owned_by_apikit")
            return
        }
        // RC-1：恢复走 connector 单一入口，避免与配对循环并发双写会话
        if (connector.isActive) return

        recoveryJob = scope?.launch(Dispatchers.IO) {
            eventLogger.event("wifi_recover_start", "host" to endpoint.host, "port" to endpoint.port)
            connector.connect(
                endpoint = endpoint,
                mode = WifiDirectConnector.Mode.RESUME,
                // v2.6：这条路径**不经漏斗**，所以它砍掉正在退避重试的配对循环时
                // 原本一行日志都不留 —— 真机日志里 4 个 generation 全在 attempt 2~4
                // 被 sta_cancel，而 conn_result 只写着 superseded，查不出是谁干的。
                source = "recovery"
            )
            recoveryJob = null
        }
    }

    /**
     * 状态机进入 CONNECTING 时真正发起 BLE 连接（自动重连闭环）。
     */
    private fun observeReconnectTrigger() {
        scope?.launch {
            stateMachine.state.collect { state ->
                if (state == ConnectionState.CONNECTING && !userDisconnectRequested && !connectCancelled) {
                    val address = pairedDeviceAddress
                    if (address != null && address.startsWith("wifi:")) {
                        // Fix STA: 状态机重试闭环补齐 WiFi 直连分支（旧逻辑只重连 BLE）
                        if (!connector.isActive && pairingJob?.isActive != true && !ptpSession.isConnected()) {
                            // 地址解析统一走 WifiEndpoint（RC-3 收敛：全项目唯一解析入口）
                            val endpoint = WifiEndpoint.parse(address)
                            if (endpoint != null) {
                                Timber.tag(TAG).i("Auto-reconnecting to WiFi camera ${endpoint.display}")
                                connectToWifiCamera(
                                    endpoint.host,
                                    endpoint.port,
                                    caller = ConnFunnel.Caller.RECONNECT_TRIGGER
                                )
                            }
                        }
                    } else if (address != null &&
                        bleManager.connectionState.value != BleConnectionState.CONNECTED &&
                        bleManager.connectionState.value != BleConnectionState.CONNECTING
                    ) {
                        Timber.tag(TAG).i("Auto-reconnecting to $address")
                        bleManager.connect(address)
                    }
                }
            }
        }
    }

    // 旧 AP 连接链路已删除：upgradeToWifi（BLE→相机热点 specifier 加入）随链路移除。

    /**
     * 建立 PTP/IP 会话
     */
    private suspend fun establishPtpSession() {
        if (ptpSession.isConnected()) {
            // isConnected() 只是内存标志，半开 TCP（相机已休眠/链路已死）时仍为 true——
            // 旧版直接凭脏标志 dispatch WifiConnected，状态栏「未连接却显示已连接」的根因。
            // 现在先探活（DeviceReady 轻量命令），探不通就拆掉脏会话走完整建链。
            val alive = runCatching {
                ptpSession.sendCommand(PtpConstants.OP_NIKON_DEVICE_READY).isOk
            }.getOrDefault(false)
            if (alive) {
                stateMachine.dispatch(ConnectionEvent.WifiConnected)
                return
            }
            Timber.tag(TAG).w("Stale PTP session detected (DeviceReady failed), rebuilding")
            runCatching { ptpSession.closeSession() }
        }
        // 等待 WiFi 网络稳定
        delay(500)
        wifiManager.bindToActiveWifi()

        // P0：目标地址分级取值，避免一直在默认地址（192.168.1.1）上空转。
        // 优先级：BLE 凭证 ipAddress → 本轮已发现真实相机 IP → 历史连接过且当前可达的 IP → 默认兜底
        val (host, port, source) = resolvePtpTarget()
        val isFallback = source == SOURCE_DEFAULT_FALLBACK
        Timber.tag(TAG).i("PTP target resolved host=$host port=$port source=$source")
        eventLogger.event(
            "ptp_target",
            "host" to host, "port" to port, "source" to source, "fallback" to isFallback
        )

        // 兜底地址（默认 192.168.1.1）：只试 1 轮（3 次）就收口，不让它跨 generation 空转，
        // 把时间让给真正的发现/扫描流程。一旦本轮发现过真实相机 IP，后续重试会优先用它（见 resolvePtpTarget）。
        // ⚠ 重要：AP 模式（手机连相机热点）下，192.168.1.1 就是相机的合法地址
        // （相机做热点时自任网关），不属于"盲猜兜底"。只有"未连上任何 WiFi"时该地址才是盲猜。
        // 若对 AP 模式也限制尝试次数，会在相机尚未就绪时过早放弃，反而更连不上。
        val apConnected = runCatching { wifiManager.isConnected() }.getOrDefault(false)
        if (isFallback && !apConnected) {
            repeat(3) { attempt ->
                val success = ptpSession.connect(host, port)
                if (success) {
                    Timber.tag(TAG).i("✓ PTP session ready (attempt ${attempt + 1})")
                    stateMachine.dispatch(ConnectionEvent.WifiConnected)
                    return
                }
                if (attempt < 2) delay(1500L * (attempt + 1))
            }
            Timber.tag(TAG).w("PTP fallback address exhausted, stopping retry to yield to discovery")
            stateMachine.dispatch(ConnectionEvent.WifiDisconnected)
            return
        }

        // Fix STA/AP: 相机可能尚未就绪，连试 3 次再判定失败
        repeat(3) { attempt ->
            val success = ptpSession.connect(host, port)
            if (success) {
                // 真实地址建链成功 → 记录为已发现 IP，后续重试优先使用
                realCameraIp = host
                Timber.tag(TAG).i("✓ PTP session ready (attempt ${attempt + 1})")
                stateMachine.dispatch(ConnectionEvent.WifiConnected)
                return
            }
            if (attempt < 2) delay(1500L * (attempt + 1))
        }
        Timber.tag(TAG).w("PTP session failed, will retry on next WiFi reconnect")
        stateMachine.dispatch(ConnectionEvent.WifiDisconnected)
    }

    /**
     * P0：分级解析 PTP/IP 目标地址。
     *
     * 这是「连接目标选择」，不触碰 bindProcessToNetwork / requestNetwork 等网络绑定逻辑。
     * 优先级：
     *  1. BLE 凭证里的相机 IP（AP 模式 BLE 通道交换得到，最权威）
     *  2. 本轮已发现/确认过的真实相机 IP（[realCameraIp]，不退回默认）
     *  3. 历史连接过的相机 IP（发现结果来源），需当前可达（PTP/IP Init 探测通过）才采用
     *  4. 默认兜底 192.168.1.1（调用方只试 1 轮并收口）
     */
    private suspend fun resolvePtpTarget(): Triple<String, Int, String> {
        val credential = bleManager.wifiCredential.replayCache.firstOrNull()
        val credIp = credential?.ipAddress?.takeIf { it.isNotBlank() && it != DEFAULT_FALLBACK_HOST }
        val credPort = credential?.port ?: 15740

        // 优先级 1：BLE 凭证里的相机 IP
        if (credIp != null) {
            realCameraIp = credIp
            return Triple(credIp, credPort, SOURCE_BLE_CREDENTIAL)
        }
        // 优先级 2：本轮已发现/确认过的真实相机 IP（一旦拿到过，后续重试优先用它）
        if (!realCameraIp.isNullOrBlank()) {
            return Triple(realCameraIp!!, credPort, SOURCE_DISCOVERED)
        }
        // 优先级 2.5（v2.2 T-A2）：AP 模式下网关就是相机 —— 不依赖 BLE 凭证，
        // 也不依赖出厂地址猜测。学不到时（非 AP 场景 / 网关是路由器）继续往下走。
        if (connFlags.isEnabled(ConnFlags.AP_GATEWAY)) {
            val apConnected = runCatching { wifiManager.isConnected() }.getOrDefault(false)
            if (apConnected || apGatewayResolver.isOnCameraAp()) {
                val learned = runCatching {
                    apGatewayResolver.resolve(
                        network = wifiManager.getActiveNetwork(),
                        wifiNetwork = wifiManager.currentWifiNetwork()
                    )
                }.getOrNull()
                if (learned != null) {
                    realCameraIp = learned.host
                    Timber.tag(TAG).i("PTP target from AP gateway=${learned.host} stable=${learned.stable}")
                    return Triple(learned.host, learned.port, SOURCE_AP_GATEWAY)
                }
            }
        }
        // 优先级 3：历史连接过的相机 IP（发现结果来源），当前可达才采用
        val last = runCatching { deviceRepository.getLastAutoConnectDevice() }.getOrNull()
        val lastEndpoint = last?.let { WifiEndpoint.parse(it.address) }
        if (lastEndpoint != null && lastEndpoint.host != DEFAULT_FALLBACK_HOST) {
            val network = runCatching { wifiManager.currentWifiNetwork() }.getOrNull()
            if (PtpIpProbe.probe(lastEndpoint, timeoutMs = 800L, network = network)) {
                realCameraIp = lastEndpoint.host
                return Triple(lastEndpoint.host, lastEndpoint.port, SOURCE_DISCOVERED)
            }
        }
        // 兜底：硬编码默认地址（调用方只试 1 轮并收口，不再跨 generation 空转）
        return Triple(DEFAULT_FALLBACK_HOST, 15740, SOURCE_DEFAULT_FALLBACK)
    }

    /**
     * 定期更新连接指标
     * PRD 3.4: 连接状态可视化
     */
    private fun startMetricsUpdater() {
        scope?.launch {
            while (isActive) {
                delay(2000)
                _connectionMetrics.value = ConnectionMetrics(
                    bleRssi = bleManager.rssi.value,
                    wifiRssi = wifiManager.wifiRssi.value,
                    wifiFrequencyMhz = wifiManager.wifiFrequencyMhz.value,
                    lastHeartbeatTime = bleManager.lastHeartbeatAt.value,
                    connectionDuration = connectedSince?.let { System.currentTimeMillis() - it } ?: 0L,
                    activeChannels = buildSet {
                        if (bleManager.isConnected()) add(ChannelType.BLE)
                        if (wifiManager.isConnected() || ptpSession.isConnected()) add(ChannelType.WIFI)
                        if (usbPtpManager.isConnected()) add(ChannelType.USB)
                    },
                    reconnectCount = stateMachine.retryCount.value
                )
            }
        }
    }

    private suspend fun reconnectLastDeviceIfPaired() {
        if (connectCancelled) return
        try {
            val device = deviceRepository.getLastAutoConnectDevice()
            if (device != null && pairedDeviceAddress == null) {
                Timber.tag(TAG).i("Restoring connection to ${device.deviceName} [${device.address}]")
                val endpoint = WifiEndpoint.parse(device.address)
                if (endpoint != null) {
                    connectToWifiCamera(
                        ipAddress = endpoint.host,
                        port = endpoint.port,
                        deviceName = device.deviceName,
                        caller = ConnFunnel.Caller.RESTORE_PAIRED
                    )
                } else {
                    connectToDevice(device.address)
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to restore last connection")
        }
    }

    /**
     * 获取 PTP 会话（供 feature 层使用）
     */
    fun getPtpSession(): PtpSessionManager = ptpSession

    fun isFullyConnected(): Boolean = stateMachine.state.value == ConnectionState.FULLY_CONNECTED
    fun isBleConnected(): Boolean = bleManager.isConnected()

    /**
     * 健康检查入口：WiFi 直连设备会话死亡时走 PTP 快速恢复，
     * 其余（BLE/未配对）走完整重连流程。
     */
    fun recoverLostLink() {
        if (connectCancelled) return
        val address = pairedDeviceAddress
        if (address != null && address.startsWith("wifi:") &&
            !connector.isActive && pairingJob?.isActive != true &&
            stateMachine.state.value != ConnectionState.DISCONNECTED
        ) {
            recoverWifiSession()
        } else {
            scope?.launch { reconnectLastDevice() }
        }
    }

    /**
     * 连接状态机与底层会话是否一致。
     * 用于健康检查，避免 UI 显示已连接但 PTP/IP 或 USB 会话实际已死亡。
     */
    fun isLinkHealthy(): Boolean {
        return when (stateMachine.state.value) {
            ConnectionState.FULLY_CONNECTED ->
                ptpSession.isConnected() || usbPtpManager.isConnected()
            ConnectionState.BLE_CONNECTED -> bleManager.isConnected()
            else -> true
        }
    }
}

/**
 * 连接向导提示类型
 */
enum class ConnectionHintKind {
    WAITING_FOR_CAMERA,
    PAIRING_COMPLETE
}

/**
 * 连接向导提示
 */
data class ConnectionHint(
    val message: String,
    val kind: ConnectionHintKind = ConnectionHintKind.WAITING_FOR_CAMERA
)
