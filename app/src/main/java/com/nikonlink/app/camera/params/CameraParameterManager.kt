package com.nikonlink.app.camera.params

import android.content.Context
import com.camerakit.ptp.getDevicePropValue
import com.camerakit.ptp.setDevicePropValue
import com.nikonlink.app.capture.BulbPolicy
import com.nikonlink.app.device.ptp.PtpConstants
import com.nikonlink.app.device.ptp.PtpSessionManager
import com.nikonlink.app.device.usb.UsbPtpManager
import com.nikonlink.app.camera.gallery.CameraFile
import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.TransferManager
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.ui.glass.UiFlags
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.abs
import kotlin.math.roundToInt
import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 相机参数管理器
 *
 * PRD 2.4 相机参数管理:
 * - 曝光三要素：光圈/快门速度/ISO 实时读取与调整 (P0)
 * - 白平衡：预设选择 + 色温 K 值精确调整 (P0)
 * - 对焦模式：AF-S / AF-C / MF 切换 (P0)
 * - 拍摄模式：P / S / A / M / AUTO 切换 (P1)
 * - 测光模式：矩阵/中央重点/点测光/高光重点 (P1)
 * - 相机信息：电量、快门次数、存储卡容量、固件版本 (P1)
 *
 * PRD 2.4 参数调整 UI:
 * - 参数变更实时同步至相机（< 100ms 响应）
 * - 参数锁定/解锁机制，防止误触
 */
@Singleton
class CameraParameterManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val ptpSession: PtpSessionManager,
    private val usbPtpManager: UsbPtpManager,
    private val apConnection: com.nikonlink.app.device.ap.ApConnectionService,
    private val transferManager: TransferManager,
    private val digeekerClient: DigeekerShutterCountClient,
    private val settings: AppSettings
) {
    companion object {
        private const val TAG = "CameraParams"

        /**
         * 枚举表项数上限。PTP 的 count 是 u16，理论可到 65535，
         * 但拍摄模式枚举实际只有个位数；设上限是为了**拒绝明显不是枚举的数据**
         * （例如某些固件对枚举属性报了连续区间，解析错位后 count 会是个大数）。
         */
        private const val MAX_ENUM_COUNT = 64

        /**
         * FR-71（ADR-001 方案 B）：监看期间事件驱动重读的最小间隔。
         *
         * 取 1500ms 的依据：AP 监看一帧约 70~90ms，一轮 9 条命令的重读会让出
         * 3~5 个取帧位置（≈300ms）。限制到 1.5s 内最多一次，把最坏取帧空档从
         * 「事件连发时不可控」压成「每 1.5s 一次、可预测」；参数显示延迟最多 1.5s，
         * 监看场景（用户在构图，不在读参数）可接受。
         */
        const val LV_PARAM_REREAD_MIN_GAP_MS = 1500L
    }

    private var scope: CoroutineScope? = null
    private var pollingJob: Job? = null

    /** FR-71：监看是否在跑（由 `start()` 的调用方注入；null = 未注入，按"没在监看"处理） */
    @Volatile
    var liveViewActive: (() -> Boolean)? = null

    /** FR-71：上次事件驱动重读的时间戳（用于监看期间降频） */
    @Volatile
    private var lastEventRereadAt = 0L
    private val refreshInProgress = AtomicBoolean(false)
    private var shutterQueryJob: Job? = null
    private val shutterQueryInProgress = AtomicBoolean(false)

    /**
     * 最近一次读到的当前焦距（mm）。
     * 按 PRD Q3 决定：焦距只在打开光圈滚轮时读一次，不进 [readAllParameters] 轮询，
     * 因此这里缓存下来供 [apertureOptions] 与 [setAperture] 复用。
     */
    private var cachedFocalMm: Double? = null

    // ==================== 曝光三要素 ====================

    private val _aperture = MutableStateFlow(CameraParam("光圈", "--", emptyList()))
    val aperture: StateFlow<CameraParam> = _aperture.asStateFlow()

    private val _shutterSpeed = MutableStateFlow(CameraParam("快门速度", "--", emptyList()))
    val shutterSpeed: StateFlow<CameraParam> = _shutterSpeed.asStateFlow()

    private val _iso = MutableStateFlow(CameraParam("ISO", "--", emptyList()))
    val iso: StateFlow<CameraParam> = _iso.asStateFlow()

    private val _evCompensation = MutableStateFlow(CameraParam("曝光补偿", "--", emptyList()))
    val evCompensation: StateFlow<CameraParam> = _evCompensation.asStateFlow()

    // ==================== 白平衡 ====================

    private val _whiteBalance = MutableStateFlow(CameraParam("白平衡", "--", emptyList()))
    val whiteBalance: StateFlow<CameraParam> = _whiteBalance.asStateFlow()

    private val _colorTemperature = MutableStateFlow(5500)  // K值
    val colorTemperature: StateFlow<Int> = _colorTemperature.asStateFlow()

    // ==================== 对焦 ====================

    private val _focusMode = MutableStateFlow(CameraParam("对焦模式", "--", emptyList()))
    val focusMode: StateFlow<CameraParam> = _focusMode.asStateFlow()

    // ==================== 拍摄模式 ====================

    private val _exposureProgram = MutableStateFlow(CameraParam("拍摄模式", "--", emptyList()))
    val exposureProgram: StateFlow<CameraParam> = _exposureProgram.asStateFlow()

    // ==================== 测光模式 ====================

    private val _meteringMode = MutableStateFlow(CameraParam("测光模式", "--", emptyList()))
    val meteringMode: StateFlow<CameraParam> = _meteringMode.asStateFlow()

    // ==================== 相机信息 ====================

    private val _cameraInfo = MutableStateFlow(CameraInfo())
    val cameraInfo: StateFlow<CameraInfo> = _cameraInfo.asStateFlow()

    /** 参数是否锁定（防误触） */
    private val _paramsLocked = MutableStateFlow(false)
    val paramsLocked: StateFlow<Boolean> = _paramsLocked.asStateFlow()

    fun start(scope: CoroutineScope) {
        this.scope = scope
        // 相机主动推送属性变更事件时立即刷新参数，避免轮询延迟
        scope.launch {
            ptpSession.events.collect { event ->
                if (event.eventCode == PtpConstants.EVENT_DEVICE_PROP_CHANGED) {
                    refreshFromDeviceEvent()
                }
            }
        }
        scope.launch {
            usbPtpManager.events.collect { event ->
                if (event.eventCode == PtpConstants.EVENT_DEVICE_PROP_CHANGED) {
                    refreshFromDeviceEvent()
                }
            }
        }
        Timber.tag(TAG).i("CameraParameterManager started")
    }

    private fun refreshFromDeviceEvent() {
        // FR-71（ADR-001 方案 B）：监看期间把「事件驱动的全量重读」降频。
        //
        // 为什么盯这里而不是盯 2s 定时器：`startPolling` 在本仓库没有调用点，
        // 真正与取帧抢命令通道的是这条链路 —— 相机每推一个 `DEVICE_PROP_CHANGED`
        // 就跑一次 `readAllParameters()`，那是 9 条串行命令。用户转拨盘时相机连推
        // 七八个事件，于是取帧排队、`lvRound` 超时集中爆发（`ApLvDiag` 判 COMMAND_QUEUE
        // 的正是这一形态）。
        //
        // 收敛策略：监看期间同一轮事件只重读一次，且距上次重读不足
        // `LV_PARAM_REREAD_MIN_GAP_MS` 时直接丢弃 —— 监看时用户在看构图，
        // 参数显示晚 2 秒没有代价；但取帧晚 200ms 就是卡顿。
        // 判定本身抽在 `ParamRereadGate` 里，因为「丢多了参数不更新」同样是 bug。
        val running = liveViewActive?.invoke() == true
        val now = System.currentTimeMillis()
        if (!ParamRereadGate.allow(running, now, lastEventRereadAt)) {
            Timber.tag(TAG).d(
                "LV active: drop event-driven reread (gap=%dms)", now - lastEventRereadAt
            )
            return
        }
        if (running) lastEventRereadAt = now
        if (!refreshInProgress.compareAndSet(false, true)) return
        scope?.launch {
            try {
                readAllParameters()
            } finally {
                refreshInProgress.set(false)
            }
        }
    }

    fun stop() {
        stopPolling()
        stopModeWatch()
        scope = null
    }

    /** 全参数轮询任务（2s 全量，startPolling/stopPolling 控制） */
    private var pollJob: Job? = null

    /**
     * 模式快轮询（模块 2：机身拨盘切换模式 → 手机端 ≤500ms 同步）。
     *
     * 只读单一属性 0x500E（ExposureProgramMode），不复用 2s 全参数轮询——
     * 全量读 9 项在 500ms 周期下会挤占 PTP 命令通道。事件通道（0x4006
     * DevicePropChanged）作为主同步路径已在 [start] 中接入，本快轮询是其兜底：
     * 覆盖事件丢失、USB 事件轮询间隙等场景。
     * 由拍摄页 / 全屏监看页在可见期间启动，离开时 [stopModeWatch] 停止。
     */
    fun startModeWatch(intervalMs: Long = 500L) {
        if (modeWatchJob?.isActive == true) return
        modeWatchJob = scope?.launch {
            while (isActive) {
                if (ptpSession.isConnected() || usbPtpManager.isConnected() || apConnection.isConnected()) {
                    runCatching { readExposureProgram() }
                        .onFailure { Timber.tag(TAG).w(it, "Mode watch read failed") }
                }
                // AP 取景期间把档位轮询放慢（2026-10-19）：AP 的命令通道全局串行，
                // 每一次轮询都要排在当前这一帧后面、再把下一帧挤后一轮。
                // 真机日志实证这种争抢是量级可见的（11 次 AF 属性回读在 AP 上花了 3.7s，
                // 同一组在 STA 上 0.3s）。取景期间 500ms 档 → 1.5s 档，
                // 模式变化仍由 0x4006 事件通道兜底，用户拨盘不会失同步。
                val effective = if (apConnection.isConnected() && apConnection.streaming) {
                    maxOf(intervalMs, 1_500L)
                } else {
                    intervalMs
                }
                delay(effective)
            }
        }
    }

    fun stopModeWatch() {
        modeWatchJob?.cancel()
        modeWatchJob = null
    }

    private var modeWatchJob: Job? = null

    fun toggleLock() {
        _paramsLocked.value = !_paramsLocked.value
    }

    // ==================== 参数读取 ====================

    /**
     * 一次性读取所有参数
     */
    suspend fun readAllParameters() {
        if (!ptpSession.isConnected() && !usbPtpManager.isConnected() && !apConnection.isConnected()) {
            Timber.tag(TAG).w("PTP not connected")
            return
        }

        // v1.3.0 需求 4：每次重新读取（= 新会话）都复位「不支持远程切换模式」的判定，
        // 换机身/换拨盘档位后应重新给一次机会
        resetModeSwitchSupport()

        // FR-36：身份字段同样按「新会话」复位。旧版从不清 `modelName`，而
        // `readFirmwareAndModel` 又刻意「取到空就保留旧值」—— 于是换了机身、
        // 或新机身的 GetDeviceInfo 恰好不回 Model 时，设备页会把**上一台相机**的名字
        // 显示成当前相机的名字。清空后由下面的读取重填；读不到就留空，
        // 由 UI 的候选来源链回落到可信的下一个来源（而不是编一个或沿用旧的）。
        _cameraInfo.value = _cameraInfo.value.copy(
            modelName = "",
            firmwareVersion = "",
            serialNumber = ""
        )

        withContext(Dispatchers.IO) {
            try {
                readAperture()
                readShutterSpeed()
                readIso()
                readEvCompensation()
                readWhiteBalance()
                readFocusMode()
                readExposureProgram()
                readMeteringMode()
                readCameraInfo()
                Timber.tag(TAG).i("All parameters read")
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Read parameters failed")
            }
        }
    }

    /**
     * 设备信息：镜头焦段/光圈、存储卡容量。
     * 与曝光参数分开读取，避免频繁轮询时增加 PTP 通道压力。
     */
    private suspend fun readCameraInfo() {
        readStorageInfo()
        readLensInfo()
        readBatteryLevel()
        readFirmwareAndModel()
        ensureShutterCountQuery()
    }

    private suspend fun readStorageInfo() {
        var totalBytes = 0L
        var freeBytes = 0L
        var description = ""
        var cardCount = 0

        if (apConnection.isConnected()) {
            // AP 引擎的 listStorages() 只发 0x1004 取 ID，容量/空闲/卷标是写死的 0
            // （`ApEngineBridge.listStorages` 从未发过 0x1005），所以这里只借它拿 ID，
            // 卡信息改走 AP 会话既有的 rawTransact 自己读 —— 与 STA/USB 分支同一个
            // parseStorageInfo 口径。
            // 不这么改的后果：下面 `max <= 0` 会把每张卡都跳过 → cardCount 恒为 0 →
            // 函数在此提前 return → 设备页「存储卡」永远停在占位符，且不留任何失败痕迹。
            val bridge = apConnection.bridge() ?: return
            val storageIds = apConnection.session()?.listStorages()?.map { it.storageId }
                ?: return
            storageIds.forEach { storageId ->
                val raw = bridge
                    .rawTransact(PtpConstants.OP_GET_STORAGE_INFO, listOf(storageId))
                    .takeIf { it.isOk }?.dataIn?.takeIf { it.isNotEmpty() }
                val info = raw?.let(::parseStorageInfo) ?: return@forEach
                val max = info.maxCapacityBytes
                if (max <= 0 || max == 0xFFFFFFFFL) return@forEach
                totalBytes += max
                freeBytes += info.freeSpaceBytes.coerceIn(0, max)
                cardCount++
                if (info.storageDescription.isNotBlank()) description = info.storageDescription
            }
        } else {
            val storageIds = if (usbPtpManager.isConnected()) {
                usbPtpManager.getStorageIds()
            } else {
                ptpSession.getStorageIds()
            }
            if (storageIds.isEmpty()) return

            storageIds.forEach { storageId ->
                val raw = if (usbPtpManager.isConnected()) {
                    usbPtpManager.getStorageInfo(storageId)
                } else {
                    ptpSession.getStorageInfo(storageId)
                }
                val info = raw?.let(::parseStorageInfo) ?: return@forEach
                val max = info.maxCapacityBytes
                if (max <= 0 || max == 0xFFFFFFFFL) return@forEach
                totalBytes += max
                freeBytes += info.freeSpaceBytes.coerceIn(0, max)
                cardCount++
                if (info.storageDescription.isNotBlank()) description = info.storageDescription
            }
        }
        if (cardCount == 0) return

        val storageLabel = when {
            description.isNotBlank() && cardCount > 1 -> "$description ×$cardCount"
            description.isNotBlank() -> description
            cardCount > 1 -> "存储卡 ×$cardCount"
            else -> "存储卡"
        }
        _cameraInfo.value = _cameraInfo.value.copy(
            storageTotalMb = totalBytes / 1024 / 1024,
            storageFreeMb = freeBytes / 1024 / 1024,
            storageDescription = storageLabel
        )
    }

    /** 上一轮读到的 LensID：变化时先清掉旧镜头名/规格，避免换镜头后继续显示上一支 */
    private var lastLensId: Int? = null

    /** 当前镜头指纹（LensID + 规格）；变化时作废上一支镜头的 EXIF 名称 */
    @Volatile
    private var currentLensKey: String? = null

    /** 从最近照片 EXIF 解析出的镜头名，按 [exifLensKey] 绑定到具体镜头 */
    @Volatile
    private var exifLensName: String? = null

    @Volatile
    private var exifLensKey: String? = null

    @Volatile
    private var exifLensLastAttemptMs = 0L

    private var exifLensFetchJob: Job? = null

    /**
     * 镜头信息：除拼展示用的 [CameraInfo.lensName] 外，
     * 还要把焦段与两端最大光圈结构化保存，供 [apertureOptions] 生成与镜头联动的档位。
     *
     * 0xD0E3–0xD0E6 是尼康厂商私有属性，老机身 / CPU 镜头 / 转接镜头可能不支持，
     * 所有读取都走 [readPropOrNull]，取到 0（或异常）一律视为"未知"并走回退路径。
     */
    private suspend fun readLensInfo() {
        val lensId = readPropOrNull(PtpConstants.PROP_NIKON_LENS_ID)?.let(::readUInt)
        if (lensId != null && lensId != lastLensId) {
            lastLensId = lensId
            _cameraInfo.value = _cameraInfo.value.copy(
                lensName = "",
                lensFocalMinMm = 0.0,
                lensFocalMaxMm = 0.0,
                lensMaxApAtMinFocalX100 = 0,
                lensMaxApAtMaxFocalX100 = 0,
                lensApertureRangeKnown = false
            )
        }
        val focalMin = readPropOrNull(PtpConstants.PROP_NIKON_FOCAL_LENGTH_MIN)
            ?.let { readUInt(it) / 100.0 }
        val focalMax = readPropOrNull(PtpConstants.PROP_NIKON_FOCAL_LENGTH_MAX)
            ?.let { readUInt(it) / 100.0 }
        val apMin = readPropOrNull(PtpConstants.PROP_NIKON_MAX_AP_AT_MIN)?.let(::readUInt)
        val apMax = readPropOrNull(PtpConstants.PROP_NIKON_MAX_AP_AT_MAX)?.let(::readUInt)

        // 0 / 负数视为未知
        val focalMinMm = focalMin?.takeIf { it > 0.0 }
        val focalMaxMm = focalMax?.takeIf { it > 0.0 }
        val apMinX100 = apMin?.takeIf { it > 0 }
        val apMaxX100 = apMax?.takeIf { it > 0 }

        // 两端最大光圈都要读到才认为光圈范围已知；只有一侧时无法安全插值，仍走回退
        val apertureRangeKnown = apMinX100 != null && apMaxX100 != null

        val lensKey = buildLensKey(lensId, focalMinMm, focalMaxMm, apMinX100, apMaxX100)
        if (lensKey != currentLensKey) {
            currentLensKey = lensKey
            exifLensName = null
            exifLensKey = null
        }

        val catalogName = LensCatalog.displayName(focalMinMm, focalMaxMm, apMinX100, apMaxX100)
        // 规格表命中优先（品牌/型号确定）；目录外镜头用最近照片 EXIF 的 LensMake/LensModel；
        // 两者都没有时才退回「只显示焦段/光圈」。
        val exifName = exifLensName?.takeIf { exifLensKey == lensKey && it.isNotBlank() }
        val lensName = when {
            catalogName != null -> catalogName
            exifName != null -> exifName
            else -> buildLensName(lensId, focalMinMm, focalMaxMm, apMinX100, apMaxX100, catalogName)
        }
        if (catalogName == null && exifName == null) {
            scheduleExifLensFetch(lensKey)
        }
        if (lensName.isNotBlank() || apertureRangeKnown) {
            _cameraInfo.value = _cameraInfo.value.copy(
                lensName = lensName.ifBlank { _cameraInfo.value.lensName },
                lensFocalMinMm = focalMinMm ?: 0.0,
                lensFocalMaxMm = focalMaxMm ?: 0.0,
                lensMaxApAtMinFocalX100 = apMinX100 ?: 0,
                lensMaxApAtMaxFocalX100 = apMaxX100 ?: 0,
                lensApertureRangeKnown = apertureRangeKnown
            )
        }
        Timber.tag(TAG).d(
            "Lens: id=%s focal=%s..%s ap=%s..%s catalog=%s exif=%s",
            lensId, focalMinMm, focalMaxMm, apMinX100, apMaxX100, catalogName, exifName
        )
        if (apertureRangeKnown) {
            Timber.tag(TAG).d(
                "Lens aperture range: ${focalMinMm ?: 0.0}-${focalMaxMm ?: 0.0}mm " +
                    "f/${(apMinX100 ?: 0) / 100.0}-${(apMaxX100 ?: 0) / 100.0}"
            )
        }
    }

    /**
     * 读取设备属性并吞掉异常：厂商私有属性在部分机身上会直接返回错误响应。
     */
    private suspend fun readPropOrNull(propCode: Int): ByteArray? = runCatching {
        readDeviceProp(propCode)
    }.onFailure {
        Timber.tag(TAG).d(it, "Read prop 0x${Integer.toHexString(propCode)} failed")
    }.getOrNull()

    /**
     * 读取当前焦距（mm）。
     * 只在打开光圈滚轮时调用一次（PRD Q3），不进 [readAllParameters] 轮询。
     */
    suspend fun readCurrentFocalLengthMm(): Double? {
        if (!ptpSession.isConnected() && !usbPtpManager.isConnected() && !apConnection.isConnected()) return null
        val focalMm = runCatching {
            val data = readDeviceProp(PtpConstants.PROP_FOCAL_LENGTH)
            // 标准 PTP 0x5008：当前焦距 ×100，不支持时为 0
            val raw = data?.let(::readUInt) ?: 0
            if (raw > 0) raw / 100.0 else null
        }.onFailure {
            Timber.tag(TAG).w(it, "Read current focal length failed")
        }.getOrNull()
        cachedFocalMm = focalMm
        return focalMm
    }

    /** 光圈档位是否来自镜头信息（false 表示走通用档位回退） */
    val isLensApertureRangeKnown: Boolean
        get() = _cameraInfo.value.lensApertureRangeKnown

    /**
     * 当前镜头可用光圈档位（f 值 ×100），按 f 值升序（大光圈 → 小光圈）。
     *
     * - 镜头光圈范围未知 → 回退 [ApertureCatalog.FALLBACK]（f/1.4–f/22），行为与 v0.1.2 一致
     * - 变焦镜头 → 按当前焦距在广角端 / 长焦端最大光圈之间线性插值出最小可用 f 值
     * - 定焦镜头两端相等，插值自然退化为定值
     * - 最小光圈 PTP 无对应属性，按 f/22 兜底
     *
     * @param currentFocalMm 当前焦距（mm）；为 null 时复用 [readCurrentFocalLengthMm] 缓存的值。
     */
    fun apertureOptions(currentFocalMm: Double? = null): List<Int> {
        val info = _cameraInfo.value
        if (!info.lensApertureRangeKnown) return ApertureCatalog.FALLBACK

        // 最大光圈 = f 值下限；读不到焦距时 ApertureCatalog 内部会保守取 f 值较大的一侧
        val minFStop = ApertureCatalog.maxApertureAt(info, currentFocalMm ?: cachedFocalMm)
        val maxFStop = ApertureCatalog.DEFAULT_MIN_APERTURE_X100
        val options = ApertureCatalog.FALLBACK.filter { it in minFStop..maxFStop }
        if (options.isEmpty()) {
            // 镜头最大光圈比 f/22 还小（罕见）：至少退回镜头自身的最大光圈这一合法档
            Timber.tag(TAG).w("No common aperture >= f/${minFStop / 100.0}, use lens max aperture only")
            return listOf(minFStop)
        }
        return options
    }

    /** 快门显示格式化：raw 以 1/10000s 为单位，< 1s 显示 1/N，≥ 1s 显示 Ns */
    fun formatShutter(rawX10000: Int): String = ShutterCatalog.format(rawX10000)

    /** 光圈显示格式化：f 值 ×100 → "f/2.8" */
    fun formatAperture(fStopX100: Int): String = ApertureCatalog.format(fStopX100)

    /**
     * 电池电量：优先读标准 PTP 0x5001，读不到保持 -1，UI 隐藏该行。
     */
    private suspend fun readBatteryLevel() {
        val data = readDeviceProp(PtpConstants.PROP_BATTERY_LEVEL) ?: return
        if (data.isNotEmpty()) {
            val level = data[0].toInt() and 0xFF
            _cameraInfo.value = _cameraInfo.value.copy(batteryLevel = level)
        }
    }

    /**
     * 固件版本 / 型号：从 GetDeviceInfo 的 DeviceVersion 与 Model 解析。
     */
    private suspend fun readFirmwareAndModel() {
        if (apConnection.isConnected()) {
            // AP 直连会话：型号/固件版本直接取会话 DeviceInfo
            val info = apConnection.session()?.getDeviceInfo() ?: return
            if (info.model.isNotBlank() || info.deviceVersion.isNotBlank()) {
                _cameraInfo.value = _cameraInfo.value.copy(
                    modelName = info.model.ifBlank { _cameraInfo.value.modelName },
                    firmwareVersion = info.deviceVersion,
                    serialNumber = info.serialNumber.ifBlank { _cameraInfo.value.serialNumber }
                )
            }
            return
        }
        val data = if (usbPtpManager.isConnected()) {
            usbPtpManager.getDeviceInfo()
        } else {
            ptpSession.getDeviceInfo()
        } ?: return
        val info = parseDeviceInfo(data) ?: return
        if (info.modelName.isNotBlank() || info.firmwareVersion.isNotBlank()) {
            _cameraInfo.value = _cameraInfo.value.copy(
                modelName = info.modelName.ifBlank { _cameraInfo.value.modelName },
                firmwareVersion = info.firmwareVersion,
                serialNumber = info.serialNumber.ifBlank { _cameraInfo.value.serialNumber }
            )
        }
    }

    /**
     * 快门次数：尼康机身**不提供**任何快门计数的 PTP 属性（对照标准 PTP 规范：佳能 0xD1AC /
     * 奥林巴斯 0xD059 / 富士 0xD154 都有，尼康没有），唯一数据源是照片 EXIF 的
     * MakerNote `0x00A7`。所以链路固定为「挑一张样张 → 只读文件头 → 本机解析」，全程离线。
     */
    private fun ensureShutterCountQuery(force: Boolean = false) {
        if (!ptpSession.isConnected() && !usbPtpManager.isConnected() && !apConnection.isConnected()) return
        val state = _cameraInfo.value.shutterQueryState
        if (!force && state != ShutterCountState.NONE) return
        if (!shutterQueryInProgress.compareAndSet(false, true)) return

        _cameraInfo.value = _cameraInfo.value.copy(
            shutterQueryState = ShutterCountState.QUERYING,
            shutterFailReason = ShutterFailReason.NONE
        )
        val job = scope?.launch(Dispatchers.IO) {
            try {
                runShutterCountQuery()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Shutter count query failed")
                markShutterQueryFailed(ShutterFailReason.READ_FAILED)
            } finally {
                shutterQueryInProgress.set(false)
            }
        }
        if (job == null) {
            shutterQueryInProgress.set(false)
        } else {
            shutterQueryJob = job
        }
    }

    /**
     * 三阶段瀑布：① 逐样张只读文件头（便宜、离线、1MB 封顶）；② 一次都没读到才整文件下载
     * **一张**、仍只做本机解析；③ 仍解不出才走云端，且必须用户授权。
     *
     * ①读到了字却解不出时**跳过②**：1MB 已是真机 MakerNote 长度的十倍余量，整文件不会多解出什么，
     * 拿用户流量换一个大概率的失败不划算。相比旧的「首次局读失败就永久降级」，这里最多多花一次
     * 探测，但不会因一次抖动就把后续每个样本都推上 45MB 整文件下载。
     */
    private suspend fun runShutterCountQuery() {
        val samples = ShutterSamplePicker.candidates(transferManager.fetchPhotoList())
        if (samples.isEmpty()) {
            Timber.tag(TAG).w("Shutter count: no photo on card")
            markShutterQueryFailed(ShutterFailReason.NO_MEDIA)
            return
        }
        val first = samples.first()

        var headReadWorked = false
        // FR-10：闸门开时不"命中第一张就收"，而是把最新几张都解一遍再互验
        val crossCheck = UiFlags.shutterCrossCheckEnabled(context)
        val readings = mutableListOf<NikonShutterCountParser.Reading>()
        var lastReadingSample: CameraFile? = null
        for (sample in samples) {
            if (crossCheck && readings.size >= ShutterCrossCheck.MAX_SAMPLES) break
            val head = transferManager.readObjectHead(sample, EXIF_HEAD_BYTES) ?: continue
            headReadWorked = true
            val reading = NikonShutterCountParser.parse(head)
            if (reading == null) {
                retainHeadEvidence(head, sample)
                continue
            }
            if (!crossCheck) {
                publishShutterCount(reading, sample)
                return
            }
            readings += reading
            lastReadingSample = sample
        }
        if (readings.isNotEmpty()) {
            publishCrossCheckedShutterCount(readings, lastReadingSample ?: first)
            return
        }

        // 阶段二：一次都没局读到（机身不支持 0x101B / 通道抖动）才整文件下载一张，仍只做本机解析
        var sampleFile: File? = null
        if (!headReadWorked) {
            sampleFile = downloadSample(first) ?: run {
                markShutterQueryFailed(ShutterFailReason.READ_FAILED)
                return
            }
            val reading = NikonShutterCountParser.parseFile(sampleFile)
            if (reading != null) {
                publishShutterCount(reading, first)
                sampleFile.delete()
                return
            }
        }

        // 阶段三：相机原片带机身序列号、镜头信息与可能的 GPS，未授权一律不上传
        if (!settings.shutterCloudConsent) {
            sampleFile?.let { retainFileEvidence(it, first, "no-consent") }
            Timber.tag(TAG).i("Cloud fallback withheld: no user consent")
            markShutterQueryFailed(ShutterFailReason.CONSENT_REQUIRED)
            return
        }
        val forCloud = sampleFile ?: downloadSample(first)
        if (forCloud != null) {
            val reading = NikonShutterCountParser.parseFile(forCloud)
            if (reading != null) {
                publishShutterCount(reading, first)
                forCloud.delete()
                return
            }
            val count = digeekerClient.queryShutterCount(forCloud)
            if (count != null && count >= 0) {
                forCloud.delete()
                _cameraInfo.value = _cameraInfo.value.copy(
                    shutterCount = count,
                    shutterCountSource = ShutterCountSource.CLOUD,
                    shutterVerified = false,
                    shutterCountRange = null,
                    shutterMechanicalCount = -1,  // 云端只给一个数，别把上一轮的本机机械值混着显示
                    shutterQueryState = ShutterCountState.SUCCESS,
                    shutterFailReason = ShutterFailReason.NONE
                )
                Timber.tag(TAG).i("Shutter count resolved via digeeker: %d", count)
                return
            }
            retainFileEvidence(forCloud, first, "cloud-failed")
        }

        Timber.tag(TAG).w("Shutter count unresolved after %d samples", samples.size)
        markShutterQueryFailed(ShutterFailReason.PARSE_FAILED)
    }

    /**
     * v2.5 FR-08b：失败时**留住证据**。
     *
     * v2.4 §十 教用户「拉一份样张回来」，而当时的实现把样张在返回前全删了 —— 文案与代码互相矛盾，
     * 解析类 bug 因此永远拿不到可复现的字节。现在：失败出口留最新一份（含 1MB 头部切片），
     * 成功即清空，目录里始终最多 1 个文件；位置在 App 私有目录，对外不可读、清缓存即消失。
     */
    private fun retainFileEvidence(sample: File, from: CameraFile, stage: String) {
        val keep = evidenceFile(from, stage)
        runCatching {
            trimShutterEvidence(keep)
            if (sample != keep) sample.renameTo(keep)
        }.onFailure { Timber.tag(TAG).w(it, "Could not keep shutter sample") }
        logKeptEvidence(keep)
    }

    private fun retainHeadEvidence(head: ByteArray, from: CameraFile) {
        val keep = evidenceFile(from, "head")
        runCatching {
            trimShutterEvidence(keep)
            keep.writeBytes(head)
        }.onFailure { Timber.tag(TAG).w(it, "Could not keep shutter head slice") }
        logKeptEvidence(keep)
    }

    private fun evidenceFile(from: CameraFile, stage: String) =
        File(shutterCacheDir(), "failed_${stage}_${sanitizeForFileName(from.fileName)}")

    /** 留档最多一份：[keep] 为 null 表示全清（成功或换机时）。 */
    private fun trimShutterEvidence(keep: File? = null) {
        val keepPath = keep?.absolutePath
        shutterCacheDir().listFiles()?.forEach { if (it.absolutePath != keepPath) it.delete() }
    }

    private fun logKeptEvidence(kept: File) {
        if (kept.exists()) {
            Timber.tag(TAG).w(
                "Shutter sample kept for diagnosis: %s (%d bytes)",
                kept.absolutePath, kept.length()
            )
        }
    }

    /** 机身文件名可能带空格与奇怪字符，留档名只留 adb pull 友好的字符。 */
    private fun sanitizeForFileName(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(48)

    /** 整文件导出一张样张到 App 私有缓存（阶段二与云端兜底共用）；失败返回 null */
    private suspend fun downloadSample(sample: CameraFile): File? {
        val target = File(
            shutterCacheDir(),
            "sample_${sample.handle}.${sample.fileName.substringAfterLast('.', "dat")}"
        )
        return if (transferManager.downloadPhotoToCache(sample, target)) target else null
    }

    private fun shutterCacheDir(): File = File(context.cacheDir, "n-link_shutter").apply { mkdirs() }

    private fun publishShutterCount(r: NikonShutterCountParser.Reading, sample: CameraFile) {
        // 读对了就不留别人的原片在私存里：成功出口把上一轮的留档一并清掉
        trimShutterEvidence()
        _cameraInfo.value = _cameraInfo.value.copy(
            shutterCount = r.shutterCount,
            shutterCountSource = ShutterCountSource.LOCAL,
            shutterVerified = r.verified,
            shutterCountRange = null,
            shutterMechanicalCount = r.mechanicalCount,
            shutterQueryState = ShutterCountState.SUCCESS,
            shutterFailReason = ShutterFailReason.NONE
        )
        Timber.tag(TAG).i(
            "Shutter count %d from %s (layout=%s verified=%s mechanical=%d)",
            r.shutterCount, sample.fileName, r.layout, r.verified, r.mechanicalCount
        )
    }

    /** FR-10：几张样张都解出来了，再决定报单值还是报区间。 */
    private fun publishCrossCheckedShutterCount(
        readings: List<NikonShutterCountParser.Reading>,
        sample: CameraFile
    ) {
        val verdict = ShutterCrossCheck.decide(readings) ?: return
        val source = readings.maxByOrNull { it.shutterCount } ?: return
        trimShutterEvidence()
        _cameraInfo.value = _cameraInfo.value.copy(
            shutterCount = verdict.count,
            shutterCountSource = ShutterCountSource.LOCAL,
            shutterVerified = verdict.verified,
            shutterCountRange = verdict.range,
            shutterMechanicalCount = verdict.mechanical,
            shutterQueryState = ShutterCountState.SUCCESS,
            shutterFailReason = ShutterFailReason.NONE
        )
        Timber.tag(TAG).i(
            "Shutter count %d from %d samples (range=%s verified=%s mechanical=%d layout=%s file=%s)",
            verdict.count, verdict.sampleCount, verdict.range, verdict.verified,
            verdict.mechanical, source.layout, sample.fileName
        )
    }

    fun retryShutterCountQuery() {
        ensureShutterCountQuery(force = true)
    }

    /** 用户同意「把样张交给云端 EXIF 接口解析」后重跑一轮。授权是持久的，只问一次 */
    fun grantShutterCloudConsentAndRetry() {
        settings.shutterCloudConsent = true
        retryShutterCountQuery()
    }

    private fun markShutterQueryFailed(reason: ShutterFailReason) {
        _cameraInfo.value = _cameraInfo.value.copy(
            shutterQueryState = ShutterCountState.FAILED,
            shutterFailReason = reason
        )
    }

    private fun parseDeviceInfo(data: ByteArray): PtpDeviceInfo? {
        return try {
            val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            buffer.short
            buffer.int
            buffer.short
            readDeviceInfoString(buffer)
            buffer.short // functional mode
            skipU32Array(buffer) // operations supported
            skipU32Array(buffer) // events supported
            skipU32Array(buffer) // device properties supported
            skipU16Array(buffer) // capture formats
            skipU16Array(buffer) // image formats
            val manufacturer = readDeviceInfoString(buffer)
            val model = readDeviceInfoString(buffer)
            val version = readDeviceInfoString(buffer)
            val serial = readDeviceInfoString(buffer)
            PtpDeviceInfo(
                manufacturer = manufacturer,
                modelName = model,
                firmwareVersion = version,
                serialNumber = serial
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to parse device info")
            null
        }
    }

    private fun readDeviceInfoString(buffer: ByteBuffer): String {
        if (buffer.remaining() < 1) return ""
        val length = buffer.get().toInt() and 0xFF
        if (length == 0) return ""
        val chars = CharArray(length)
        for (i in 0 until length) {
            if (buffer.remaining() < 2) break
            val low = buffer.get().toInt() and 0xFF
            val high = buffer.get().toInt() and 0xFF
            chars[i] = ((high shl 8) or low).toChar()
        }
        return chars.joinToString("").trimEnd('\u0000')
    }

    private fun skipU32Array(buffer: ByteBuffer) {
        val count = buffer.int.coerceIn(0, 4096)
        repeat(count) {
            if (buffer.remaining() >= 4) buffer.int
        }
    }

    private fun skipU16Array(buffer: ByteBuffer) {
        val count = (buffer.short.toInt() and 0xFFFF).coerceAtMost(4096)
        repeat(count) {
            if (buffer.remaining() >= 2) buffer.short
        }
    }

    private fun readUInt(data: ByteArray): Int = when {
        data.size >= 4 -> ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).int
        data.size >= 2 -> ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        data.size >= 1 -> data[0].toInt() and 0xFF
        else -> 0
    }

    /**
     * 由规格（焦段 + 两端最大光圈）合成镜头展示名。
     *
     * 机身私有属性只给得出 LensID 与规格，给不出品牌字符串；LensID 没有公开映射，
     * 按 ID 猜品牌会把适马 / 腾龙显示成尼康原厂。因此品牌/型号只按**规格唯一匹配**
     * [LensCatalog]：命中就显示完整型号；无匹配或同规格多支镜头时只显示客观规格，
     * 绝不猜品牌。读不到任何规格才退化为「未知镜头」。
     */
    private fun buildLensName(
        lensId: Int?,
        focalMinMm: Double?,
        focalMaxMm: Double?,
        apMinX100: Int?,
        apMaxX100: Int?,
        catalogName: String?
    ): String {
        val focalRange = when {
            focalMinMm != null && focalMaxMm != null && focalMinMm != focalMaxMm ->
                "${formatFocal(focalMinMm)}-${formatFocal(focalMaxMm)}mm"
            focalMinMm != null -> "${formatFocal(focalMinMm)}mm"
            else -> ""
        }
        val aperture = when {
            apMinX100 != null && apMaxX100 != null && apMinX100 != apMaxX100 ->
                "f/${ApertureCatalog.formatNumber(apMinX100)}-${ApertureCatalog.formatNumber(apMaxX100)}"
            apMinX100 != null -> "f/${ApertureCatalog.formatNumber(apMinX100)}"
            else -> ""
        }
        val specs = listOf(focalRange, aperture).filter { it.isNotBlank() }.joinToString(" ")
        return when {
            catalogName != null -> catalogName
            specs.isNotBlank() -> specs
            lensId != null && lensId > 0 -> "未知镜头"
            else -> ""
        }
    }

    private fun buildLensKey(
        lensId: Int?,
        focalMinMm: Double?,
        focalMaxMm: Double?,
        apMinX100: Int?,
        apMaxX100: Int?
    ): String = buildString {
        append(lensId ?: -1)
        append(':').append(focalMinMm ?: 0.0)
        append(':').append(focalMaxMm ?: 0.0)
        append(':').append(apMinX100 ?: 0)
        append(':').append(apMaxX100 ?: 0)
    }

    /**
     * 目录外镜头：异步读最近照片 EXIF 补品牌/型号，不阻塞 readAll。
     *
     * 同一镜头 60 秒内最多尝试一次；卡片无照片/全是 NEF 时静默失败，
     * 保留「焦段 f/x」的规格回退。换镜头（lensKey 变化）会立即重新尝试。
     */
    private fun scheduleExifLensFetch(lensKey: String) {
        if (exifLensFetchJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (exifLensKey == lensKey && now - exifLensLastAttemptMs < 60_000L) return
        val scope = scope ?: return
        exifLensKey = lensKey
        exifLensLastAttemptMs = now
        exifLensFetchJob = scope.launch(Dispatchers.IO) {
            val exif = runCatching { transferManager.readLatestPhotoLensExif() }.getOrNull()
                ?: return@launch
            val name = LensCatalog.composeDisplayName(exif.make, exif.model) ?: return@launch
            if (currentLensKey != lensKey) return@launch
            exifLensName = name
            _cameraInfo.value = _cameraInfo.value.copy(lensName = name)
            Timber.tag(TAG).i("Lens name from latest photo EXIF: %s", name)
        }
    }

    private fun formatFocal(value: Double): String =
        String.format(Locale.US, "%.0f", value)

    private fun parseStorageInfo(data: ByteArray): PtpStorageInfo? {
        if (data.size < 26) return null
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val storageType = buffer.short.toInt() and 0xFFFF
        val filesystemType = buffer.short.toInt() and 0xFFFF
        val accessCapability = buffer.short.toInt() and 0xFFFF
        val maxCapacityBytes = buffer.long
        val freeSpaceBytes = buffer.long
        val freeSpaceImages = buffer.int

        var offset = 26
        val (description, nextOffset) = readPtpString(data, offset)
        offset = nextOffset
        val (volumeLabel, _) = readPtpString(data, offset)
        return PtpStorageInfo(
            storageType = storageType,
            filesystemType = filesystemType,
            accessCapability = accessCapability,
            maxCapacityBytes = maxCapacityBytes,
            freeSpaceBytes = freeSpaceBytes,
            freeSpaceImages = freeSpaceImages,
            storageDescription = description,
            volumeLabel = volumeLabel
        )
    }

    private fun readPtpString(data: ByteArray, start: Int): Pair<String, Int> {
        if (start >= data.size) return "" to start
        val length = data[start].toInt() and 0xFF
        if (length == 0) return "" to (start + 1)
        val bytesEnd = start + 1 + length * 2
        if (bytesEnd > data.size) return "" to data.size
        val chars = CharArray(length)
        for (i in 0 until length) {
            val low = data[start + 1 + i * 2].toInt() and 0xFF
            val high = data[start + 1 + i * 2 + 1].toInt() and 0xFF
            chars[i] = ((high shl 8) or low).toChar()
        }
        return chars.joinToString("").trimEnd('\u0000') to bytesEnd
    }

    /**
     * 开始周期性轮询参数（用于实时同步显示）
     */
    fun startPolling(intervalMs: Long = 2000L) {
        stopPolling()
        pollingJob = scope?.launch {
            while (isActive) {
                readAllParameters()
                delay(intervalMs)
            }
        }
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    /** 相机详情页「刷新」：只重读设备信息，不动曝光参数轮询。 */
    suspend fun refreshCameraInfoNow() = withContext(Dispatchers.IO) {
        readCameraInfo()
    }

    private suspend fun readAperture() {
        val data = readDeviceProp(PtpConstants.PROP_F_NUMBER) ?: return
        if (data.size >= 2) {
            val value = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            val fStop = value / 100.0
            _aperture.value = _aperture.value.copy(
                currentValue = "f/${String.format(Locale.US, "%.1f", fStop)}",
                rawValue = value
            )
        }
    }

    /**
     * 快门速度读取（多源归一化）。
     *
     * 不同机身对快门的暴露方式不一致：
     * - 标准 0x500D（ExposureTime，1/10000s）：部分机身只读、不刷新，个别机型量纲还不符合规范；
     * - 厂商 0xD100（ShutterSpeed，高 16 位分子/低 16 位分母的打包分数）：Z 系列遥控模式下
     *   的实际控制属性（双源交叉验证）。
     *
     * 优先取 0xD100 的合法值，读不到再回退 0x500D；拿到曝光秒数后 snap 到档位表
     * （显示名与滚轮定位统一用档位 raw，保证三处口径一致）。两者都非法时：
     * 0x500D = 0xFFFFFFFF（B 门）显示「B门」，其余保持上次值不误刷新。
     */
    private suspend fun readShutterSpeed() {
        val stdData = readPropOrNull(PtpConstants.PROP_EXPOSURE_TIME)
        val stdRaw = if (stdData != null && stdData.size >= 4) {
            ByteBuffer.wrap(stdData).order(ByteOrder.LITTLE_ENDIAN).int
        } else {
            null
        }
        val nikonData = readPropOrNull(PtpConstants.PROP_NIKON_SHUTTER_SPEED)
        val nikonRaw = if (nikonData != null && nikonData.size >= 4) {
            ByteBuffer.wrap(nikonData).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        } else {
            null
        }

        val nikonSeconds = nikonRaw?.let { ShutterCatalog.parseNikonShutterSpeed(it) }
        val stdSeconds = stdRaw?.takeIf { ShutterCatalog.isValidExposureTime(it) }?.let { it / 10000.0 }
        val seconds = nikonSeconds ?: stdSeconds

        when {
            seconds != null -> {
                val catalogRaw = ShutterCatalog.matchBySeconds(seconds)
                _shutterSpeed.value = _shutterSpeed.value.copy(
                    currentValue = formatShutter(catalogRaw),
                    rawValue = catalogRaw
                )
            }
            // B 门：0x500D 返回 0xFFFFFFFF（-1），档位表外的独立状态
            stdRaw != null && stdRaw < 0 -> {
                _shutterSpeed.value = _shutterSpeed.value.copy(
                    currentValue = "B门",
                    rawValue = 0
                )
            }
            else -> Timber.tag(TAG).d(
                "Shutter read invalid: std=0x${stdRaw?.toUInt()?.toString(16) ?: "null"}, " +
                    "nikon=0x${nikonRaw?.toString(16) ?: "null"}"
            )
        }
    }

    private suspend fun readIso() {
        val data = readDeviceProp(PtpConstants.PROP_EXPOSURE_INDEX) ?: return
        if (data.size >= 2) {
            val value = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            val display = when {
                value == 0xFFFF -> "Auto"
                value == 0xFFFE -> "Lo"
                else -> "ISO $value"
            }
            _iso.value = _iso.value.copy(
                currentValue = display,
                rawValue = value
            )
        }
    }

    private suspend fun readEvCompensation() {
        val data = readDeviceProp(PtpConstants.PROP_EXPOSURE_BIAS_COMPENSATION) ?: return
        if (data.size >= 2) {
            val value = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
            // Nikon 以 1/6 EV 为步进存储曝光补偿
            val display = String.format(Locale.US, "%+.1f", value / 6.0)
            _evCompensation.value = _evCompensation.value.copy(
                currentValue = display,
                rawValue = value
            )
        }
    }

    private suspend fun readWhiteBalance() {
        val data = readDeviceProp(PtpConstants.PROP_WHITE_BALANCE) ?: return
        if (data.size >= 2) {
            val value = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            // Nikon PTP 0x5005：标准值 2/4/5/6/7 + 厂商值 0x8010-0x8013、0x8016
            val display = when (value) {
                2 -> "自动"
                0x8016 -> "自然光自动适应"
                4 -> "晴天"
                0x8010 -> "阴天"
                0x8011 -> "背阴"
                6 -> "白炽灯"
                5 -> "荧光灯"
                7 -> "闪光灯"
                0x8012 -> "选择色温"
                0x8013 -> "手动预设"
                else -> "未知($value)"
            }
            _whiteBalance.value = _whiteBalance.value.copy(
                currentValue = display,
                rawValue = value
            )
        }
    }

    private suspend fun readFocusMode() {
        val data = readDeviceProp(PtpConstants.PROP_FOCUS_MODE) ?: return
        if (data.size >= 2) {
            val value = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            val display = when (value) {
                1 -> "MF (手动)"
                0x8010 -> "AF-S (单次)"
                0x8011 -> "AF-C (连续)"
                0x8012 -> "AF-A (自动切换)"
                0x8013 -> "AF-F (全时)"
                else -> "未知($value)"
            }
            _focusMode.value = _focusMode.value.copy(
                currentValue = display,
                rawValue = value
            )
        }
    }

    private suspend fun readExposureProgram() {
        val data = readDeviceProp(PtpConstants.PROP_EXPOSURE_PROGRAM_MODE) ?: return
        if (data.size >= 2) {
            val value = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            _exposureProgram.value = _exposureProgram.value.copy(
                currentValue = describeExposureProgram(value),
                rawValue = value
            )
        }
    }

    /** 0x500E 值 → 显示名（读路径与模式选择器共用，保证口径一致） */
    fun describeExposureProgram(value: Int): String = when (value) {
        1 -> "M (手动)"
        2 -> "P (程序)"
        3 -> "A (光圈优先)"
        4 -> "S (快门优先)"
        0x8010 -> "Auto"
        0x8011 -> "场景"
        0x8012 -> "U1 / 遥控"
        0x8013 -> "U2"
        0x8014 -> "U3"
        else -> "未知($value)"
    }

    private suspend fun readMeteringMode() {
        val data = readDeviceProp(PtpConstants.PROP_EXPOSURE_METERING_MODE) ?: return
        if (data.size >= 2) {
            val value = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            // Nikon PTP 0x500B：2=中央重点、3=矩阵、4=点测光、0x8010=高光重点
            val display = when (value) {
                2 -> "中央重点"
                3 -> "矩阵测光"
                4 -> "点测光"
                0x8010 -> "高光重点"
                else -> "未知($value)"
            }
            _meteringMode.value = _meteringMode.value.copy(
                currentValue = display,
                rawValue = value
            )
        }
    }

    // ==================== 参数设置 ====================

    /**
     * 设置光圈值
     * @param fStopX100 光圈值 x100 (如 f/2.8 = 280)
     *
     * 越界值会被 clamp 到镜头支持的最近合法档（并打日志）；
     * 写入成功后回读比对，相机拒绝生效时给出警示。
     */
    suspend fun setAperture(fStopX100: Int): Boolean {
        if (_paramsLocked.value) return false
        val options = apertureOptions()
        val clamped = ApertureCatalog.clampToNearest(fStopX100, options)
        if (clamped != fStopX100) {
            Timber.tag(TAG).w("Aperture clamped: f/${fStopX100 / 100.0} -> f/${clamped / 100.0}")
        }
        val data = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(clamped.toShort()).array()
        val success = writeDeviceProp(PtpConstants.PROP_F_NUMBER, data)
        if (success) {
            readAperture()
            val applied = _aperture.value.rawValue
            if (applied != clamped) {
                Timber.tag(TAG).w("Aperture write not applied, device reports $applied, expected $clamped")
            }
        }
        return success
    }

    /**
     * 设置快门速度
     * @param exposureTime 以 1/10000s 为单位 (如 1/250s = 40)
     *
     * 与光圈一致做上下限限位，避免按值设置（滚轮直接选值）时越界。
     *
     * 双源下发：标准 0x500D 之外，同时尝试厂商 0xD100（打包分数格式）——
     * Z 系列机身遥控下 0x500D 可能只读或被忽略，0xD100 才是实际生效通道；
     * 0xD100 写失败（机型不支持）不视为错误，以回读结果为准。
     */
    suspend fun setShutterSpeed(exposureTime: Int): Boolean {
        if (_paramsLocked.value) return false
        val values = ShutterCatalog.VALUES
        val clamped = exposureTime.coerceIn(values.first(), values.last())
        if (clamped != exposureTime) {
            Timber.tag(TAG).w("Shutter clamped: $exposureTime -> $clamped")
        }
        val data = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(clamped).array()
        val success = writeDeviceProp(PtpConstants.PROP_EXPOSURE_TIME, data)
        if (success) {
            ShutterCatalog.packedNikonShutterSpeed(clamped)?.let { packed ->
                val nikonData = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(packed.toInt()).array()
                writeDeviceProp(PtpConstants.PROP_NIKON_SHUTTER_SPEED, nikonData)
            }
        }
        if (success) readShutterSpeed()
        return success
    }

    /**
     * 切到 B 门档（0x500D = 0xFFFFFFFF，Bulb 模型）。
     *
     * 必须绕过 [setShutterSpeed] 的 0.5s–30s 档位钳位——那是长曝光失效的隐性阻断之一：
     * 即使 UI 提供了 B 门档，经过钳位后写下去的也永远是 30s。
     * 写入失败（0x500D 只读 / 拨盘不在 M·S 档）返回 false，由调用方给出可操作提示。
     */
    suspend fun setShutterBulb(): Boolean {
        if (_paramsLocked.value) return false
        val data = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(BulbPolicy.SHUTTER_BULB_RAW).array()
        val success = writeDeviceProp(PtpConstants.PROP_EXPOSURE_TIME, data)
        if (success) readShutterSpeed()
        return success
    }

    /**
     * 设置拍摄模式（0x500E ExposureProgramMode）。
     *
     * 模式值：1=M、2=P、3=A、4=S、0x8010=Auto。这是"远程模式"语义的写入——
     * 机身切到对应曝光模式；物理拨盘是更高优先级，断开重连后机身回到拨盘位置属于正常行为。
     *
     * v1.3.0 说明：写入结果只代表**相机是否接受这条指令**（0x2001 OK），不代表模式真的变了。
     * 部分机型会回 OK 却静默忽略（拨盘机型 / 固件限制），因此调用方必须再用
     * [confirmExposureProgram] 主动回读设备确认，不能只信这里的返回值。
     */
    suspend fun setExposureProgram(mode: Int): Boolean {
        if (_paramsLocked.value) return false
        val data = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(mode.toShort()).array()
        val success = writeDeviceProp(PtpConstants.PROP_EXPOSURE_PROGRAM_MODE, data)
        Timber.tag(TAG).i("setExposureProgram(0x500E)=$mode writeAccepted=$success")
        if (success) readExposureProgram()
        return success
    }

    /**
     * 主动回读设备上的 0x500E 当前值（v1.3.0 需求 4）。
     *
     * 与 [readExposureProgram] 的区别：**直接读设备并返回原始值**，不经过
     * `_exposureProgram` 状态流 —— 状态流里可能残留初始默认值/上一次的缓存，
     * 用它做"切换是否成功"的判定会出现"UI 说已切换、相机其实没动"的假成功。
     *
     * @return 相机上报的模式值；读不到（链路抖动/属性不可读）返回 null
     */
    suspend fun readExposureProgramRaw(): Int? {
        val data = readDeviceProp(PtpConstants.PROP_EXPOSURE_PROGRAM_MODE) ?: return null
        if (data.size < 2) return null
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
    }

    /**
     * 写入后确认模式是否真的切换成功：轮询回读 0x500E 至 [attempts] 次。
     *
     * @return 命中 target 时返回 target；否则返回最后一次读到的实际值（读不到则 null）
     */
    suspend fun confirmExposureProgram(
        target: Int,
        attempts: Int = 4,
        intervalMs: Long = 400L
    ): Int? {
        var last: Int? = null
        repeat(attempts.coerceAtLeast(1)) { i ->
            val value = readExposureProgramRaw()
            if (value != null) {
                last = value
                if (value == target) {
                    // 顺带把状态流刷新到真实值（不落本地假状态）
                    _exposureProgram.value = _exposureProgram.value.copy(
                        currentValue = describeExposureProgram(value),
                        rawValue = value
                    )
                    return value
                }
            }
            if (i < attempts - 1) kotlinx.coroutines.delay(intervalMs)
        }
        Timber.tag(TAG).w("ExposureProgram not switched: target=$target actual=$last")
        return last
    }

    /**
     * 会话级「本机不支持远程切换拍摄模式」标记（v1.3.0 需求 4）。
     *
     * 一旦现场验证过"写入返回 OK 但模式始终不变"，就不再反复尝试，
     * 后续点击直接给出明确结论，避免用户反复点击却毫无反馈。
     * 重连后调用 [resetModeSwitchSupport] 复位，给不同机身/不同拨盘档位留出重试机会。
     */
    private val _modeSwitchUnsupported = MutableStateFlow(false)
    val modeSwitchUnsupported: StateFlow<Boolean> = _modeSwitchUnsupported.asStateFlow()

    fun markModeSwitchUnsupported() {
        if (!_modeSwitchUnsupported.value) {
            Timber.tag(TAG).w("Marking remote exposure-program switch as unsupported (this session)")
            _modeSwitchUnsupported.value = true
        }
    }

    fun resetModeSwitchSupport() {
        _modeSwitchUnsupported.value = false
    }

    /**
     * 设置 ISO
     */
    suspend fun setIso(isoValue: Int): Boolean {
        if (_paramsLocked.value) return false
        val data = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(isoValue.toShort()).array()
        val success = writeDeviceProp(PtpConstants.PROP_EXPOSURE_INDEX, data)
        if (success) readIso()
        return success
    }

    /**
     * 设置白平衡模式
     */
    suspend fun setWhiteBalance(mode: Int): Boolean {
        if (_paramsLocked.value) return false
        val data = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(mode.toShort()).array()
        val success = writeDeviceProp(PtpConstants.PROP_WHITE_BALANCE, data)
        if (success) readWhiteBalance()
        return success
    }

    /**
     * 设置对焦模式
     * @param mode 0x8010=AF-S, 0x8011=AF-C, 1=MF
     */
    suspend fun setFocusMode(mode: Int): Boolean {
        if (_paramsLocked.value) return false
        val data = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(mode.toShort()).array()
        val success = writeDeviceProp(PtpConstants.PROP_FOCUS_MODE, data)
        if (success) readFocusMode()
        return success
    }

    /**
     * 设置测光模式
     */
    suspend fun setMeteringMode(mode: Int): Boolean {
        if (_paramsLocked.value) return false
        val data = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(mode.toShort()).array()
        val success = writeDeviceProp(PtpConstants.PROP_EXPOSURE_METERING_MODE, data)
        if (success) readMeteringMode()
        return success
    }

    // ==================== 常用预设值 ====================

    /** 常用快门档位 raw 值（1/10000s，升序 = 从快到慢），真源见 [ShutterCatalog.VALUES] */
    val commonShutterSpeeds: List<Int> get() = ShutterCatalog.VALUES

    /**
     * 可远程切换的拍摄模式（0x500E 值 → 短标签）—— **机身实际支持的兜底全集**。
     *
     * 真正的可选列表应来自机身 0x500E 描述符的枚举表（见 [readExposureProgramChoices]），
     * 这里只在「读不到描述符」时兜底。取值与 PTP 规范及参考实现一致：
     * 1=M / 2=P / 3=A / 4=S / 0x8010=Auto。
     * 机身不支持远程切换时 SetDevicePropValue 会返回错误，UI 以回读值提示实际模式。
     */
    val exposureProgramModes: List<Pair<Int, String>> = listOf(
        2 to "P (程序)", 4 to "S (快门优先)", 3 to "A (光圈优先)",
        1 to "M (手动)", 0x8010 to "Auto"
    )

    /**
     * 读取机身 0x500E 描述符里的**枚举表**，得到「这台相机真正允许切到哪些模式」。
     *
     * 为什么必须有这一步（参考 shixisheng6174-cmyk/NikonLink 的 `CameraProperty.choices()`）：
     * 硬编码全集会在两种机身上出错——
     *  ① 列表里出现机身不支持的值，用户点了才被拒（表现为"相机没反应"）；
     *  ② 机身支持全集之外的值（如部分机型的 M+1/场景模式子集），列表里根本没有。
     * 描述符读不到时返回 null，由调用方回退 [exposureProgramModes]，行为不劣于改动前。
     *
     * 数据来源：GetDevicePropDesc(0x1014) 的 data-in 字节，三条链路（AP / USB / STA-PTP）
     * 各自取字节后用同一套解析，保证同一台相机无论走哪条链路得到的列表一致。
     */
    suspend fun readExposureProgramChoices(): List<Pair<Int, String>>? {
        val desc = readDevicePropDesc(PtpConstants.PROP_EXPOSURE_PROGRAM_MODE) ?: return null
        val values = parseEnumValues(desc) ?: return null
        if (values.isEmpty()) return null
        val fallback = exposureProgramModes.associate { it.first to it.second }
        return values.distinct().map { raw ->
            // 标签优先用本地词表（中文可读），未知值用机身值兜底，不静默丢弃
            raw to (fallback[raw] ?: (raw.toString() + " (机身模式)"))
        }
    }

    /**
     * 解析 GetDevicePropDesc 的 data-in 字节，取出枚举形式的取值列表。
     *
     * PTP 设备属性描述符结构（PTP 1.1 §5.1.5）：
     * ```
     * 0      u16 devicePropCode
     * 2      u16 dataType
     * 4      u8  get/set 标志（bit0 = 可写）
     * 5      value factoryDefault   （宽度由 dataType 决定）
     * 5+w    value currentValue
     * 5+2w   u8  formFlag
     *            0 = 无取值范围；1 = min/max/step；2 = u16 count + count 个 value（枚举）
     * ```
     * 只有 formFlag=2 才是枚举，其余（连续区间）返回 null —— 拍摄模式在规范上就是枚举属性，
     * 若某固件报了区间形式，说明它对该属性的表达与预期不符，宁可回退兜底也不猜。
     */
    private fun parseEnumValues(desc: ByteArray): List<Int>? {
        if (desc.size < 7) return null
        val type = (desc[2].toInt() and 0xFF) or ((desc[3].toInt() and 0xFF) shl 8)
        val width = dataTypeWidth(type)
        if (width <= 0) return null
        var offset = 5
        fun skipValue(): Boolean {
            if (offset + width > desc.size) return false
            offset += width
            return true
        }
        if (!skipValue()) return null          // factoryDefault
        if (!skipValue()) return null          // currentValue
        if (offset >= desc.size) return null   // 缺少 formFlag
        val form = desc[offset++].toInt() and 0xFF
        if (form != 2) return null
        if (offset + 2 > desc.size) return null
        val count = (desc[offset].toInt() and 0xFF) or ((desc[offset + 1].toInt() and 0xFF) shl 8)
        offset += 2
        if (count <= 0 || count > MAX_ENUM_COUNT) return null
        val out = ArrayList<Int>(count)
        repeat(count) {
            if (offset + width > desc.size) return null
            var v = 0
            for (i in 0 until width) v = v or ((desc[offset + i].toInt() and 0xFF) shl (i * 8))
            offset += width
            out.add(v)
        }
        return out
    }

    /** PTP dataType → 字节宽度；未知类型返回 -1（交由调用方回退） */
    private fun dataTypeWidth(type: Int): Int = when (type) {
        0x0001, 0x0002, 0x0004, 0x0005 -> 2   // INT16/UINT16/INT32/UINT32 的低宽场景
        0x0003, 0x0006, 0x0007, 0x0008, 0x0009, 0x000A -> 4
        else -> -1
    }

    val commonIsoValues = listOf(100, 200, 400, 800, 1600, 3200, 6400, 12800, 25600, 51200)
    val whiteBalancePresets = listOf(
        2 to "自动", 0x8016 to "自然光自动适应", 4 to "晴天",
        0x8010 to "阴天", 0x8011 to "背阴", 6 to "白炽灯",
        5 to "荧光灯", 7 to "闪光灯", 0x8012 to "选择色温", 0x8013 to "手动预设"
    )

    private suspend fun readDeviceProp(propCode: Int): ByteArray? {
        // AP 直连会话在线时读 AP 通道（与相册/监看同一会话），否则走原有双通道
        if (apConnection.isConnected()) {
            return apConnection.bridge()?.getDevicePropValue(propCode)
        }
        return if (usbPtpManager.isConnected()) {
            usbPtpManager.getDevicePropValue(propCode)
        } else {
            ptpSession.getDevicePropValue(propCode)
        }
    }

    /**
     * 读设备属性**描述符**（GetDevicePropDesc 0x1014）的 data-in 字节。
     *
     * 与 [readDeviceProp]（0x1015 取当前值）是两个不同操作，这里只服务于「问机身支持哪些取值」
     * 这类需求（当前唯一调用方是拍摄模式枚举）。链路选择与 [readDeviceProp] 完全一致：
     * AP → USB → STA-PTP，保证同一台相机无论走哪条通道读到的描述符口径相同。
     */
    private suspend fun readDevicePropDesc(propCode: Int): ByteArray? {
        if (apConnection.isConnected()) {
            return apConnection.bridge()?.getDevicePropDescBytes(propCode)
        }
        if (usbPtpManager.isConnected()) {
            return usbPtpManager.sendCommandWithData(
                PtpConstants.OP_GET_DEVICE_PROP_DESC,
                listOf(propCode),
            )
        }
        // STA-PTP 通道：sendCommandWithData 返回 PtpDataResult 而非裸字节，此处取 data
        val result = ptpSession.sendCommandWithData(
            PtpConstants.OP_GET_DEVICE_PROP_DESC,
            listOf(propCode),
        )
        return (result as? com.nikonlink.app.device.ptp.PtpDataResult.Success)?.data
    }

    private suspend fun writeDeviceProp(propCode: Int, value: ByteArray): Boolean {
        if (apConnection.isConnected()) {
            return apConnection.bridge()?.setDevicePropValue(propCode, value) == true
        }
        return if (usbPtpManager.isConnected()) {
            usbPtpManager.setDevicePropValue(propCode, value)
        } else {
            ptpSession.setDevicePropValue(propCode, value)
        }
    }
}

/**
 * 相机参数数据模型
 */
data class CameraParam(
    val name: String,
    val currentValue: String,
    val availableValues: List<String>,
    val rawValue: Int = 0
)

/**
 * 快门档位唯一真源（PRD 3.4 S1）。
 *
 * 单位约定：`PROP_EXPOSURE_TIME` 以 **1/10000 秒** 为单位（`1/250s = 40`）。
 * 列表按 raw **升序** = 曝光时间由短到长 = **index 0 最快，lastIndex 最慢**。
 *
 * UI（拍摄页 / 全屏监看页）一律从这里取档位，禁止再各自硬编码一份。
 *
 * ## 档位名与 raw 不是简单倒数关系（重要）
 *
 * 机身档位表是**按 1/3 档递进后取整到"两位有效数字"的干净值**（`0.006s`、`0.016s`、
 * `0.032s`、`1.3s`、`3.2s` …），而不是标称值的精确倒数：
 *
 * | 机身标称 | 标称精确 raw | **机身实际 raw** | 旧版按倒数反算的显示 |
 * | --- | --- | --- | --- |
 * | 1/160 | 62.5 | **60** | ~~1/167~~ ❌ |
 * | 1/800 | 12.5 | **13** | ~~1/769~~ ❌ |
 * | 1/640 | 15.625 | **15** | ~~1/667~~ ❌ |
 * | 1/320 | 31.25 | **30** | ~~1/333~~ ❌ |
 * | 1/60 | 166.67 | **160** | ~~1/63~~ ❌ |
 * | 1/30 | 333.33 | **320** | ~~1/31~~ ❌ |
 *
 * 因此**显示名必须由档位表给出，不能用 `10000 / raw` 反算**（旧版正是这样才出现了
 * 机身根本不存在的 `1/167`）。表外 raw（机身回读的特殊值）仍走数值反算兜底。
 */
object ShutterCatalog {

    /** 一个档位：协议 raw 值 + 机身标称显示名 */
    data class Stop(val raw: Int, val label: String)

    /**
     * 不足 1 秒的档位：raw（1/10000s）→ **机身标称名**。
     *
     * raw 序列即机身真实档位（升序 = 快 → 慢），label 是机身上显示的名字；
     * 两者按位置一一对应，不要拿 label 去反推 raw。
     *
     * 高速段 `2..8`（1/4000 → 1/1250）为 v0.1.5 新增，上限由 1/1000 扩展到 1/4000，
     * 延续同一套"1/3 档取整"约定（1/4000 的精确值 2.5 无法用整数表示，取 2；
     * 1/3200 = 3.125 取 3，1/1600 = 6.25 取 6）。
     */
    private val FRACTION_STOPS: List<Stop> = listOf(
        // —— 高速段（1/4000 → 1/1250）——
        Stop(2, "1/4000"), Stop(3, "1/3200"), Stop(4, "1/2500"),
        Stop(5, "1/2000"), Stop(6, "1/1600"), Stop(8, "1/1250"),
        // —— 常用段（1/1000 → 1/2.5）——
        Stop(10, "1/1000"), Stop(13, "1/800"), Stop(15, "1/640"), Stop(20, "1/500"),
        Stop(25, "1/400"), Stop(30, "1/320"), Stop(40, "1/250"), Stop(50, "1/200"),
        Stop(60, "1/160"), Stop(80, "1/125"), Stop(100, "1/100"), Stop(125, "1/80"),
        Stop(160, "1/60"), Stop(200, "1/50"), Stop(250, "1/40"), Stop(320, "1/30"),
        Stop(400, "1/25"), Stop(500, "1/20"), Stop(640, "1/15"), Stop(800, "1/13"),
        Stop(1000, "1/10"), Stop(1250, "1/8"), Stop(1600, "1/6"), Stop(2000, "1/5"),
        Stop(2500, "1/4"), Stop(3200, "1/3"), Stop(4000, "1/2.5")
    )

    /** 长曝光段 raw（0.5s → 30s，1/3 档步进）：≥1s 的数值本身就是标称值，显示可直接算 */
    private val LONG_EXPOSURE_RAW: List<Int> = listOf(
        5000, 6250, 8000, 10000, 13000, 16000, 20000, 25000, 32000, 40000,
        50000, 64000, 80000, 100000, 130000, 160000, 200000, 250000, 300000
    )

    /**
     * 全部档位，升序 = 快 → 慢。
     *
     * `setShutterSpeed` 的上下限限位取本表首尾（**2 → 300000**，即 1/4000s → 30s），越界自动 clamp。
     * B 门（ShootingState.BULB）不在此表内，独立控制。
     */
    val STOPS: List<Stop> = FRACTION_STOPS +
        LONG_EXPOSURE_RAW.map { Stop(it, formatNumeric(it)) }

    /** 档位 raw 值（升序 = 从快到慢），供滚轮索引 / 限位 / 就近匹配使用 */
    val VALUES: List<Int> = STOPS.map { it.raw }

    private val LABEL_BY_RAW: Map<Int, String> = FRACTION_STOPS.associate { it.raw to it.label }

    /**
     * raw（1/10000s）→ 显示文本。
     *
     * 优先取档位表的**标称名**（保证与机身显示一致，不会出现 `1/167` 这类机身没有的档位名）；
     * 表外 raw（机身回读的特殊值、B 门等）按数值反算兜底，以 **1 秒** 为界：
     *
     * | raw | 曝光时间 | 显示 |
     * | --- | --- | --- |
     * | `40` | 1/250s | `1/250` |
     * | `4000` | 1/2.5s | `1/2.5` |
     * | `10000` | 1s | `1s` |
     * | `13000` | 1.3s | `1.3s` |
     * | `300000` | 30s | `30s` |
     *
     * 即：**不足 1 秒显示分数，1 秒及以上直接显示秒数**（整数秒不带小数位）。
     *
     * 分母的取值精度分两档：
     * - ≥10 时取整 —— 大分母下取整误差可忽略，且 `1/769.2` 这类读数没有意义
     * - <10 时保留一位小数 —— `0.4s` 的真值是 `1/2.5`，若四舍五入成 `1/3` 会偏差 20%，
     *   相机肩屏显示 1/3 而实际按 1/2.5 曝光，属于误导
     *
     * 数字格式化固定 [Locale.US]，避免中文本地化下出现全角符号。
     */
    fun format(rawX10000: Int): String {
        if (rawX10000 <= 0) return "--"
        LABEL_BY_RAW[rawX10000]?.let { return it }
        return formatNumeric(rawX10000)
    }

    /** 数值兜底：≥1s 显示秒数（如 `1.3s`），<1s 显示分数（如 `1/2`、`1/1.2`） */
    private fun formatNumeric(rawX10000: Int): String {
        val seconds = rawX10000 / 10000.0
        if (seconds >= 1.0) return formatSeconds(seconds)
        return "1/${formatDenominator(1.0 / seconds)}"
    }

    /** 秒数显示：整数秒不带小数位（`1s` / `30s`），其余保留一位（`1.3s`） */
    private fun formatSeconds(seconds: Double): String {
        return "${String.format(Locale.US, "%.1f", seconds).removeSuffix(".0")}s"
    }

    /** 分数分母：≥10 取整，<10 保留一位小数并去掉无意义的 `.0` */
    private fun formatDenominator(denominator: Double): String {
        if (denominator >= 10.0) return denominator.roundToInt().toString()
        return String.format(Locale.US, "%.1f", denominator).removeSuffix(".0")
    }

    /**
     * 解析用户输入的快门速度 → 秒。非法输入返回 `null`。
     *
     * 支持写法（与机身 / 主流 App 输入习惯一致）：
     * - `1/250`、`1 / 250`、`1／250`（全角斜杠）
     * - `250`、`4000` —— **纯整数且 > 30 视为分母**（本机最长曝光 30s，
     *   因此 >30 的整数不可能是秒数，只能是 `1/N`）
     * - `0.6`、`2.5`、`30` —— 带小数点或 ≤30 视为**秒**
     * - `1.3s`、`30s` —— 带 `s` 后缀视为秒
     *
     * @return 曝光时间（秒）；越界（快于 1/8000 或慢于 30s）时返回 `null`
     */
    fun parseSeconds(input: String?): Double? {
        val text = input?.trim()?.lowercase(Locale.US) ?: return null
        if (text.isEmpty()) return null
        val normalized = text.replace("／", "/").replace(" ", "")
        // 「s / 秒」后缀必须在分母判定之前识别，否则 `60s` 会被当成 1/60
        val hasSecondsSuffix = normalized.endsWith("s") || normalized.endsWith("秒")
        val raw = normalized.removeSuffix("s").removeSuffix("秒")
        val seconds = when {
            raw.contains("/") -> {
                val parts = raw.split("/")
                if (parts.size != 2) return null
                val num = parts[0].toDoubleOrNull() ?: return null
                val den = parts[1].toDoubleOrNull() ?: return null
                if (den <= 0.0 || num <= 0.0) return null
                num / den
            }
            else -> {
                val value = raw.toDoubleOrNull() ?: return null
                // 无秒后缀、纯整数且 > 30（超过本机最长曝光）→ 当作分母 1/N；否则当作秒
                if (!hasSecondsSuffix && value > MAX_EXPOSURE_SECONDS && value % 1.0 == 0.0) {
                    1.0 / value
                } else {
                    value
                }
            }
        }
        if (seconds <= 0.0 || seconds.isNaN() || seconds.isInfinite()) return null
        // 支持范围：1/8000s（0.000125s）→ 30s，超出即判非法
        if (seconds < MIN_EXPOSURE_SECONDS || seconds > MAX_EXPOSURE_SECONDS) return null
        return seconds
    }

    /**
     * 按曝光时间（秒）匹配**最接近**的档位 raw。
     *
     * 用对数距离而非线性差：1/3 档在短曝光端只差几毫秒、在长曝光端差几秒，
     * 线性差会让短端永远匹配到同一个档。对数距离等价于"差几档"。
     *
     * ⚠️ 高速档（1/4000 = 2.5、1/3200 = 3.125）无法用整数 raw 精确表示，纯按距离匹配会把
     * `1/4000` 判给 raw 3（1/3200）。因此调用方应**先用 [matchByLabel] 做标称名精确匹配**，
     * 匹配不到时再回退到本函数。
     */
    fun matchNearest(seconds: Double): Int {
        if (VALUES.isEmpty()) return 0
        val target = kotlin.math.ln(seconds)
        return VALUES.minByOrNull { kotlin.math.abs(kotlin.math.ln(it / 10000.0) - target) }
            ?: VALUES.first()
    }

    /** 每个档位的"标称真实秒数"：高速段由标称名还原（1/4000 → 0.00025s），长曝段 raw 即精确值 */
    private val TRUE_SECONDS_BY_STOP: List<Pair<Int, Double>> = STOPS.map { stop ->
        val labelSeconds = when {
            stop.label.startsWith("1/") ->
                stop.label.removePrefix("1/").toDoubleOrNull()?.let { 1.0 / it }
            stop.label.endsWith("s") -> stop.label.removeSuffix("s").toDoubleOrNull()
            else -> null
        }
        stop.raw to (labelSeconds ?: (stop.raw / 10000.0))
    }

    /**
     * 按曝光时间（秒）匹配最接近的**机身标称档**，返回该档 raw。
     *
     * 与 [matchNearest] 的区别：距离按**标称名还原的秒数**计算，而不是取整后的 raw。
     * 高速段 raw 是取整值（1/4000 → 2，真值 2.5），用 raw 匹配会把 1/4000 错配到 1/3200；
     * 机身回读值（0x500D / 0xD100）换算成秒后一律走本函数。
     */
    fun matchBySeconds(seconds: Double): Int {
        if (seconds <= 0.0) return VALUES.first()
        val target = kotlin.math.ln(seconds)
        return TRUE_SECONDS_BY_STOP.minByOrNull { (_, trueSeconds) ->
            kotlin.math.abs(kotlin.math.ln(trueSeconds) - target)
        }?.first ?: VALUES.first()
    }

    /**
     * 按**机身标称名**精确匹配档位 raw，匹配不到返回 `null`。
     *
     * 覆盖 `1/250`、`1/4000`、`1/160` 这类直接写档位名的输入——其中高速档的 raw
     * 是取整值（1/4000 → 2），只有按名字才能精确命中。
     * 大小写、空格、`f/` 式前缀与全角斜杠都做了宽容处理。
     */
    fun matchByLabel(input: String?): Int? {
        val text = input?.trim()?.lowercase(Locale.US)
            ?.replace("／", "/")
            ?.replace(" ", "")
            ?: return null
        if (text.isEmpty()) return null
        return STOPS.firstOrNull { it.label.lowercase(Locale.US) == text }?.raw
    }

    /**
     * 标准 0x500D raw（1/10000s）是否为有效曝光时间。
     * 0 / 负数（含 0xFFFFFFFF=-1 即 B 门、0xFFFFFFFE/FD 哨兵）与超出 60s 的异常值都视为无效，
     * 无效值不应参与显示与滚轮定位。
     */
    fun isValidExposureTime(rawX10000: Int): Boolean =
        rawX10000 in 1..MAX_RAW_X10000

    /**
     * Nikon 厂商属性 0xD100（ShutterSpeed）→ 曝光秒数。
     *
     * 值布局为**高 16 位 = 分子，低 16 位 = 分母**的打包分数
     * （1/125 → 0x0001_007D、30/1 → 0x001E_0001），与 0x500D 的定点数完全不同。
     * 非法（0、哨兵、超出支持范围）返回 null，调用方回退标准 0x500D 通道。
     */
    fun parseNikonShutterSpeed(raw: Long): Double? {
        if (raw <= 0L || raw == PtpConstants.NIKON_SHUTTER_SPEED_INVALID) return null
        val numerator = (raw shr 16) and 0xFFFFL
        val denominator = raw and 0xFFFFL
        if (numerator == 0L || denominator == 0L) return null
        val seconds = numerator.toDouble() / denominator.toDouble()
        // 允许 1/8000 ~ 64s 的宽容区间，档位snap时再按本表收敛
        return if (seconds in 1.0 / 8000.0..64.0) seconds else null
    }

    /**
     * 档位 raw → Nikon 0xD100 打包分数（高 16 位分子 / 低 16 位分母）。
     *
     * 由**机身标称名**还原精确分数（1/4000 → (1,4000)、1/2.5 → (2,5)、1.3s → (13,10)、
     * 30s → (30,1)），避开 1/4000=2.5 这类取整 raw 无法还原分数的问题。
     * 注意 "1/2.5" 这类非整数分母必须走分数化简（= 2/5），不能对分母四舍五入。
     * 标称名无法解析时返回 null（调用方跳过 0xD100 下发）。
     */
    fun packedNikonShutterSpeed(rawX10000: Int): Long? {
        val label = LABEL_BY_RAW[rawX10000] ?: formatNumeric(rawX10000)
        val seconds = when {
            label.endsWith("s") -> label.removeSuffix("s").toDoubleOrNull() ?: return null
            label.startsWith("1/") ->
                label.removePrefix("1/").toDoubleOrNull()?.let { 1.0 / it } ?: return null
            else -> return null
        }
        if (seconds <= 0.0) return null
        val (numerator, denominator) = fractionOf(seconds) ?: return null
        if (numerator <= 0L || numerator > 0xFFFFL || denominator <= 0L || denominator > 0xFFFFL) return null
        return (numerator shl 16) or denominator
    }

    /** 秒数 → 最简整数分数（分子, 分母），分母 ≤ 0xFFFF（0xD100 打包分母上限），无法表示返回 null */
    private fun fractionOf(seconds: Double): Pair<Long, Long>? {
        if (seconds <= 0.0) return null
        // 分母从小往大试，找相对误差最小的；档位秒数都是干净值，命中即精确为 0
        var best: Pair<Long, Long>? = null
        var bestError = Double.MAX_VALUE
        for (denominator in 1..0xFFFFL) {
            val numerator = Math.round(seconds * denominator)
            if (numerator <= 0L || numerator > 0xFFFFL) continue
            val error = kotlin.math.abs(numerator.toDouble() / denominator - seconds) / seconds
            if (error < bestError) {
                bestError = error
                best = numerator to denominator
            }
            if (error < 1e-9) break
        }
        return best?.takeIf { bestError < 0.001 }
    }

    /** 支持的最快 / 最慢曝光时间（秒），用于输入校验 */
    const val MIN_EXPOSURE_SECONDS = 1.0 / 8000.0
    const val MAX_EXPOSURE_SECONDS = 30.0

    /** 0x500D 有效 raw 上限（1/10000s × 600000 = 60s，留出超长曝光余量） */
    const val MAX_RAW_X10000 = 600000
}

/**
 * 光圈档位唯一真源（PRD 3.4 S1 / S6）。
 * f 值以 ×100 存储（f/2.8 = 280），列表按 f 值升序 = 从大光圈到小光圈。
 */
object ApertureCatalog {

    /** 镜头信息未知时的通用档位 f/1.4 – f/22，行为与 v0.1.2 一致 */
    val FALLBACK: List<Int> = listOf(140, 180, 200, 280, 350, 400, 560, 800, 1100, 1600, 2200)

    /** 最小光圈兜底值：PTP 无对应属性，按行业惯例取 f/22 */
    const val DEFAULT_MIN_APERTURE_X100 = 2200

    /** f 值 ×100 → "f/2.8"（≤0 视为未知） */
    fun format(fStopX100: Int): String {
        if (fStopX100 <= 0) return "--"
        return "f/${formatNumber(fStopX100)}"
    }

    /** f 值 ×100 → "2.8"（不带 f/ 前缀），整数档去掉小数位 */
    fun formatNumber(fStopX100: Int): String {
        val text = String.format(Locale.US, "%.1f", fStopX100 / 100.0)
        return text.removeSuffix(".0")
    }

    /**
     * 当前焦距下镜头可用的最大光圈（= f 值下限，×100）。
     *
     * - 变焦镜头：在广角端 / 长焦端最大光圈之间按焦距线性插值
     * - 定焦镜头：两端相等，插值退化为定值
     * - 焦距未知或焦段无效：保守取 **f 值较大的一侧**，避免给出镜头不支持的档位
     */
    fun maxApertureAt(info: CameraInfo, currentFocalMm: Double?): Int {
        val wide = info.lensMaxApAtMinFocalX100
        val tele = info.lensMaxApAtMaxFocalX100
        val focalMin = info.lensFocalMinMm
        val focalMax = info.lensFocalMaxMm
        if (currentFocalMm == null || focalMin <= 0.0 || focalMax <= focalMin) {
            return maxOf(wide, tele)
        }
        val ratio = ((currentFocalMm - focalMin) / (focalMax - focalMin)).coerceIn(0.0, 1.0)
        return (wide + (tele - wide) * ratio).roundToInt()
    }

    /** 越界时取最接近的合法档（用于写入前的 clamp） */
    fun clampToNearest(fStopX100: Int, options: List<Int>): Int {
        if (options.isEmpty()) return fStopX100
        return options.minByOrNull { abs(it - fStopX100) } ?: fStopX100
    }

    /**
     * 解析用户输入的光圈值 → f 值 ×100。非法输入返回 `null`。
     *
     * 支持：`f/2.8`、`F2.8`、`2.8`、`f8`、`8`。
     * 合法范围 f/1.0 – f/64（超出即判非法，避免把 `128` 这类笔误当 f/128 下发）。
     */
    fun parseFStop(input: String?): Int? {
        val text = input?.trim()?.lowercase(Locale.US) ?: return null
        if (text.isEmpty()) return null
        val raw = text
            .removePrefix("f/")
            .removePrefix("f")
            .replace("／", "/")
            .replace(" ", "")
            .removePrefix("/")
        val value = raw.toDoubleOrNull() ?: return null
        if (value < 1.0 || value > 64.0) return null
        return (value * 100).roundToInt()
    }
}

/**
 * ISO 档位工具。
 *
 * ISO 走标准 `PROP_EXPOSURE_INDEX`（UINT16），档位表沿用 [CameraParameterManager.commonIsoValues]
 * （整档列表），手动输入时按**对数距离**就近匹配 —— 与快门同理，ISO 是等比数列，
 * 用线性差会让高感端永远匹配到同一档（例如 6400 与 12800 的线性差远大于 100 与 200）。
 */
object IsoCatalog {

    /** 自动 ISO 在 PTP 中的哨兵值（与 [CameraParameterManager.readIso] 的显示映射一致） */
    const val AUTO_ISO_RAW = 0xFFFF

    /**
     * 解析用户输入的 ISO → raw 值。非法输入返回 `null`。
     *
     * 支持：`800`、`ISO 800`、`iso800`、`auto` / `自动`（→ [AUTO_ISO_RAW]）。
     * 合法范围 50 – 819200（超出即判非法）。
     */
    fun parse(input: String?): Int? {
        val text = input?.trim()?.lowercase(Locale.US) ?: return null
        if (text.isEmpty()) return null
        if (text == "auto" || text == "自动" || text == "isoauto") return AUTO_ISO_RAW
        val raw = text.removePrefix("iso").replace(" ", "")
        val value = raw.toIntOrNull() ?: return null
        if (value < 50 || value > 819200) return null
        return value
    }

    /** 在给定档位表中匹配最接近的 ISO（对数距离；[AUTO_ISO_RAW] 原样返回） */
    fun matchNearest(isoValue: Int, options: List<Int>): Int {
        if (isoValue == AUTO_ISO_RAW || options.isEmpty()) return isoValue
        val target = kotlin.math.ln(isoValue.toDouble())
        return options.minByOrNull { kotlin.math.abs(kotlin.math.ln(it.toDouble()) - target) }
            ?: isoValue
    }
}

/**
 * 滚轮当前值定位（PRD 3.4 S4）。
 *
 * 不再用显示字符串反查（v0.1.2 里"当前值"与"滚轮刻度"口径不一致，恒匹配失败导致跳回首项）。
 * 优先精确匹配 raw 值；匹配不到时按升序档位表取第一个不小于当前值的档。
 */
fun resolvePickerIndex(rawValues: List<Int>, currentRaw: Int): Int {
    if (rawValues.isEmpty()) return 0
    val exact = rawValues.indexOf(currentRaw)
    if (exact >= 0) return exact
    val next = rawValues.indexOfFirst { it >= currentRaw }
    return if (next >= 0) next else rawValues.lastIndex
}

/**
 * 相机信息
 * PRD 2.4: 电量、快门次数、存储卡容量、固件版本
 *
 * 镜头部分除展示用的 [lensName] 外，还保存结构化的焦段与两端最大光圈，
 * 供 [CameraParameterManager.apertureOptions] 生成与镜头联动的光圈档位。
 * 0 表示未知（尼康私有属性 0xD0E3–0xD0E6 在部分机身 / 转接镜头上读不到）。
 */
data class CameraInfo(
    val batteryLevel: Int = -1,
    val shutterCount: Int = -1,
    /** 读数来源；null = 尚未查询成功。文案由 UI 侧本地化 */
    val shutterCountSource: ShutterCountSource? = null,
    /** 读数是否通过 `0x00A5 + 0x00A6 == 0x00A7` 恒等式校验；false = 仅数值合理，UI 需标注 */
    val shutterVerified: Boolean = false,
    /** 查询失败的具体原因，供 UI 给出可行动的提示 */
    val shutterFailReason: ShutterFailReason = ShutterFailReason.NONE,
    /**
     * 多样本互验不一致时的读数区间（FR-10）；null = 各样张一致，[shutterCount] 就是单值。
     *
     * 不相等意味着至少有一张解错了 —— 快门计数不会倒退。此时 UI 报区间而不是挑一个数装精确。
     */
    val shutterCountRange: IntRange? = null,
    /**
     * 仅机械快门触发次数（MakerNote `0x0037`），-1 = 机身未写。
     * Z8/Z9 等机身的 [shutterCount] 含电子快门触发，与售后口径不一致，两个值不等时才需要展示。
     */
    val shutterMechanicalCount: Int = -1,
    val storageFreeMb: Long = -1,
    val storageTotalMb: Long = -1,
    val storageDescription: String = "",
    val lensName: String = "",
    val firmwareVersion: String = "",
    val modelName: String = "",
    /** 机身序列号；部分通道（AP 引擎）不提供，空串表示未读到，不代表没有 */
    val serialNumber: String = "",
    val shutterQueryState: ShutterCountState = ShutterCountState.NONE,
    /** 广角端焦距（mm），0 = 未知 */
    val lensFocalMinMm: Double = 0.0,
    /** 长焦端焦距（mm），0 = 未知 */
    val lensFocalMaxMm: Double = 0.0,
    /** 广角端最大光圈（f 值 ×100），0 = 未知 */
    val lensMaxApAtMinFocalX100: Int = 0,
    /** 长焦端最大光圈（f 值 ×100），0 = 未知 */
    val lensMaxApAtMaxFocalX100: Int = 0,
    /** 光圈范围是否已知；false 时 [CameraParameterManager.apertureOptions] 走通用档位回退 */
    val lensApertureRangeKnown: Boolean = false
)

/**
 * 快门次数查询状态：机身读不到时后台自动导出照片并查询。
 */
enum class ShutterCountState {
    NONE,
    QUERYING,
    SUCCESS,
    FAILED
}

/** 查询失败原因：区分「卡上没照片」与「链路读不到」与「读到了但解不出」，三者给用户的指引完全不同 */
enum class ShutterFailReason {
    NONE,
    NO_MEDIA,
    READ_FAILED,
    PARSE_FAILED,

    /** 本机解不出、但云端能试，而用户尚未授权上传原片（见 AppSettings.shutterCloudConsent） */
    CONSENT_REQUIRED
}

/** 读数来源：本机解析全程离线；云端解析会把原片交给第三方，UI 必须区分展示 */
enum class ShutterCountSource {
    LOCAL,
    CLOUD
}

/** 只读到文件头这么多字节就够：真机实测尼康 MakerNote 落在文件头 0.8~29KB 区间，1MB 富余充足 */
private const val EXIF_HEAD_BYTES = 1_048_576

/**
 * 快门次数样张挑选。
 *
 * 读数必须来自**最新**那张：`0x00A7` 是「拍摄该照片那一刻」的计数，挑到卡上留存的旧照片
 * （甚至是换机身前的照片）就会报出一个偏低的假数值。此前按「文件最小」挑样张，
 * 正好最容易挑到这种旧图。
 *
 * 同时间戳时 RAW 优先：NEF 的 MakerNote 不会被机身侧 JPEG 压缩环节裁剪。
 * 小 JPEG 里被裁掉的情况虽然少见，但 NEF 永远更稳。
 */
internal object ShutterSamplePicker {

    /** 最多尝试的样张数：再多也只是在链路已经出问题时继续拖时间 */
    private const val MAX_SAMPLES = 3

    fun candidates(files: List<CameraFile>): List<CameraFile> =
        files.asSequence()
            .filter { it.format == CameraFileFormat.JPEG || it.format == CameraFileFormat.RAW }
            .distinctBy { it.handle }
            .sortedWith(
                compareByDescending<CameraFile> { it.captureTimeMillis ?: Long.MIN_VALUE }
                    .thenByDescending { if (it.format == CameraFileFormat.RAW) 1 else 0 }
                    .thenByDescending { it.handle }
            )
            .take(MAX_SAMPLES)
            .toList()
}

private data class PtpDeviceInfo(
    val manufacturer: String,
    val modelName: String,
    val firmwareVersion: String,
    val serialNumber: String
)

/**
 * PTP StorageInfo（ISO 15740 标准结构）
 */
data class PtpStorageInfo(
    val storageType: Int,
    val filesystemType: Int,
    val accessCapability: Int,
    val maxCapacityBytes: Long,
    val freeSpaceBytes: Long,
    val freeSpaceImages: Int,
    val storageDescription: String,
    val volumeLabel: String
)
