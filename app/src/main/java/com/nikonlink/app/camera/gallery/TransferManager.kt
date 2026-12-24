package com.nikonlink.app.camera.gallery

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.camerakit.ptp.getLargeThumbnail
import com.camerakit.ptp.rawObjectInfo
import com.nikonlink.app.MainActivity
import com.nikonlink.app.NLinkApp
import com.nikonlink.app.R
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import com.nikonlink.app.device.connect.ConnFlags
import com.nikonlink.app.device.ptp.MtpObjectPropListParser
import com.nikonlink.app.device.ptp.MtpObjectProps
import com.nikonlink.app.device.ptp.PtpDataResult
import com.nikonlink.app.device.ptp.PtpConstants
import com.nikonlink.app.device.ptp.PtpSessionManager
import com.nikonlink.app.device.usb.UsbPtpManager
import com.nikonlink.app.device.wifi_ap.WifiManager
import com.nikonlink.app.camera.data.TransferRepository
import com.nikonlink.app.shared.common.AppEventLogger
import com.nikonlink.app.shared.ui.glass.UiFlags
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.data.NLinkDatabaseEntryPoint
import com.nikonlink.app.shared.data.TransferHistoryDao
import com.nikonlink.app.shared.data.TransferRecord
import com.nikonlink.app.shared.data.findTransferredHandlesBatch
import com.nikonlink.app.shared.metrics.BaselineMetrics
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Semaphore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 照片传输管理器
 *
 * PRD 2.1 照片传输/下载:
 * - 自动传输：相机拍摄后自动传输至手机 (P0)
 * - 手动浏览下载：浏览照片列表，缩略图预览，选择性下载 (P0)
 * - 后台静默传输：App 在后台时持续接收新照片 (P0)
 * - 传输队列管理：暂停/恢复/取消，多任务排队 (P1)
 * - 断点续传：传输中断后自动从断点恢复 (P1)
 *
 * PRD 5.1: 照片传输速率 > 10MB/s (WiFi 5GHz)
 */
@Singleton
class TransferManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val ptpSession: PtpSessionManager,
    private val usbPtpManager: UsbPtpManager,
    private val apConnection: com.nikonlink.app.device.ap.ApConnectionService,
    private val transferRepository: TransferRepository,
    private val thumbnailCache: ThumbnailCache,
    private val wifiManager: WifiManager,
    private val settings: AppSettings,
    private val eventLogger: AppEventLogger,
    private val connFlags: ConnFlags,
    private val baselineMetrics: BaselineMetrics
) {

    /** FR-81：头部/缩略 LRU（4MB 上限，单条 >4MB 不入）。 */
    private val headerCache = HeaderCache()

    /** FR-83：会话内「该机身不支持分段」记忆（握手/重连时 reset）。 */
    private val partialMemory = PartialFailure.Memory()

    /** FR-82：自适应分块（按实测吞吐升降档，hysteresis）。 */
    private var adaptiveChunk: AdaptiveChunk? = null

    /** FR-83：能力快照（诊断用，不参与决策）。 */
    @Volatile private var lastCapabilityLog: String = ""

    /** FR-86：会话内「抖了一下但同会话重试成功」的次数（用于分诊真断链/瞬时抖动）。 */
    private val transientDisconnects = java.util.concurrent.atomic.AtomicInteger(0)
    companion object {
        private const val TAG = "TransferMgr"
        // 大分块降低每字节往返开销（4MB/RTT），失败时减半降级到 1MB，
        // 兼容只支持小分块的老相机（部分机型 GetPartialObject 上限 ~1MB）
        private const val PARTIAL_CHUNK_SIZE = 4 * 1024 * 1024

        /**
         * 5GHz / 6GHz 链路上的分段大小。
         *
         * 带宽越高，单块在途时间越短，"每块一次的命令往返 + 数据相位起停"占的比例
         * 就越大；分块翻倍到 8MB 把这项固定开销减半。2.4GHz 仍保持 4MB：
         * 弱链路下单块越大越容易撞上超时，收益也不如 5GHz 明显。
         * 相机不支持 8MB 时沿用既有降级链（8→4→2→1MB），不会卡死。
         */
        private const val PARTIAL_CHUNK_SIZE_5G = 8 * 1024 * 1024
        private const val MIN_PARTIAL_CHUNK_SIZE = 1024 * 1024

        /** FR-84：写盘缓冲（1MB）；关闸不改变语义，只是速率差异 */
        private const val WRITE_BUFFER_BYTES = 1024 * 1024
        /**
         * 链路断开后的重连等待上限。
         *
         * 大文件首次失败若伴随会话断开，上层 ConnectionManager 会自动重连；
         * 旧逻辑固定 1.5s 后就重试，重连尚未完成时第二次必然失败，临时文件随即被删，
         * 断点续传等于白做。这里等会话回来后再试，最长 30s。
         */
        private const val TRANSFER_RECONNECT_WAIT_MS = 30_000L
        // 媒体列表分页 limit=18，逐页加载避免一次性阻塞
        private const val PAGE_SIZE = 18
        /** ObjectInfo 读取并发窗口（PTP 命令通道本身串行，窗口用于 USB 多段与响应叠加） */
        private const val OBJECT_INFO_CONCURRENCY = 4

        /** 单个 ObjectInfo/对象列表请求的兜底超时：坏句柄/链路抖动不允许拖死整页加载 */
        private const val OBJECT_INFO_TIMEOUT_MS = 8000L
        private const val OBJECT_HANDLES_TIMEOUT_MS = 15000L
        /** 镜头 EXIF 只读 JPEG 文件头这一段：APP1 段在 SOI 之后、SOS 之前，128KB 足够 */
        private const val LENS_EXIF_HEAD_BYTES = 128 * 1024
        /** 镜头 EXIF 只回看最近若干个对象（RAW+JPEG 混排时需跨过 NEF） */
        private const val LENS_EXIF_SCAN_LIMIT = 10
        private const val STORAGE_IDS_TIMEOUT_MS = 10000L
        /** 按需补读保护位的总预算与熔断（仅用户点「已保护」时触发，不拖慢常规列表加载）。 */
        private const val PROTECT_FALLBACK_BUDGET_MS = 20_000L
        private const val PROTECT_FAIL_BREAK = 3

        /**
         * MTP 批量元数据（0x9805）整体兜底超时。
         * 正常是一次亚秒级往返；超时只说明该机身不支持或载荷异常，直接回退逐个读取，
         * 不做重试——回退路径本身就能给出完整结果，重试只会白白多等一轮。
         */
        private const val BATCH_PROP_LIST_TIMEOUT_MS = 15000L

        /** STA 下句柄里只有目录时的重列间隔（总计 14s，在 ViewModel 60s 硬顶之内）。 */
        private val STA_NO_MEDIA_RELIST_MS = longArrayOf(2_000L, 4_000L, 8_000L)

        /** 缩略图单请求兜底超时（0x90C4 高清缩略图可达数百 KB，正常远快于该上限） */
        private const val THUMBNAIL_TIMEOUT_MS = 8000L
        /** 快图（0x100A 小图）超时：几 KB 级载荷，给足 5s 已远超正常耗时 */
        private const val THUMBNAIL_FAST_TIMEOUT_MS = 5000L
        private const val SPEED_WINDOW_MS = 2000L
        /** 自动下载：单次同步上限与去抖间隔（防止相机连拍时涌进大量任务） */
        private const val AUTO_SYNC_MAX_FILES = 20
        private const val AUTO_SYNC_DEBOUNCE_MS = 60_000L
        /** 压缩画质：长边上限与 JPEG 质量 */
        private const val COMPRESS_MAX_EDGE = 3200
        private const val COMPRESS_JPEG_QUALITY = 90

        /**
         * PTP ObjectInfo 的日期格式：`yyyyMMddTHHmmss`（15 字符，UTC，无时区标记）。
         * DateTimeFormatter 是不可变且线程安全的，可安全用于 ObjectInfo 的并发解析。
         */
        private val PTP_DATE_TIME: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter
                .ofPattern("yyyyMMdd'T'HHmmss", Locale.US)
                .withZone(java.time.ZoneOffset.UTC)

        // F5：完成通知的固定 id 与 requestCode（覆盖式更新，不堆积通知）
        private const val NOTIFY_TRANSFER_DONE = 2001
        private const val REQ_CODE_VIEW = 2101
        private const val REQ_CODE_SHARE = 2102

        /** 可以重新排队的任务状态（再点下载 / 「重试失败」） */
        private val RETRYABLE_STATUSES = setOf(TransferTaskStatus.FAILED, TransferTaskStatus.CANCELLED)
        /** 已结束、可从队列清除的任务状态 */
        private val FINISHED_STATUSES = setOf(
            TransferTaskStatus.COMPLETED, TransferTaskStatus.FAILED, TransferTaskStatus.CANCELLED
        )

        /** 深链附加位：通知「查看」落相册页本地照片源 */
        const val EXTRA_OPEN_GALLERY_LOCAL = "open_gallery_local"
    }

    private var scope: CoroutineScope? = null

    // S3（队列状态线程安全）：主线程（UI 点击 → enqueue）与协程线程（下载完成回调）
    // 会并发读写下面这组状态，统一由 queueMutex 保护。
    // 约定：临界区内只做内存状态修改，不做任何 IO / 下载，避免长时间占锁。
    private val queueMutex = Mutex()
    private val transferQueue = mutableListOf<TransferTask>()
    private var currentTask: TransferTask? = null
    private var currentJob: Job? = null
    private var isPaused = false

    /**
     * S2：入队阶段批量查「这批 handle 里哪些已传输」用的 DAO。
     * 本类由 AppModule 手动构造，无法追加构造器参数，改用 Hilt EntryPoint 懒取。
     */
    @Volatile
    private var historyDao: TransferHistoryDao? = null

    private var autoSyncJob: Job? = null
    private var lastAutoSyncAt = 0L

    // ---------- F5：批量完成通知 ----------
    // 批量口径 = 「队列从空到非空的一次连续排空」：单张给 查看/分享 两个 action，
    // 多张聚合为一条摘要（避免连拍 50 张弹 50 条通知）。
    private data class BatchEntry(val fileName: String, val path: String, val sizeBytes: Long)

    /** 镜头 EXIF 扫描串行化：设备页与相册页可能同时触发，避免重复扫同一批对象 */
    private val lensExifMutex = Mutex()

    private val batchMutex = Mutex()
    private val batchFiles = mutableListOf<BatchEntry>()
    private var batchStartedAt = 0L
    private var batchFailed = 0

    private val ptpTransport: CameraTransport = PtpTransport(ptpSession)
    private val usbTransport: CameraTransport = UsbTransport(usbPtpManager)
    private val apTransport: CameraTransport = ApTransport(apConnection)

    /** STA（「连接到电脑」）相册直读：固件锁住标准对象命令时改走尼康私有命令。 */
    private val staAlbum = StaDirectAlbum(ptpSession, eventLogger)

    /** 当前通道是 WiFi PTP/IP 且会话经 STA 建立、并已探测为直读模式。 */
    private fun staDirect(transport: CameraTransport = currentTransport()): Boolean =
        transport === ptpTransport && staAlbum.isDirectActive()

    private val _transferState = MutableStateFlow<TransferState>(TransferState.Idle)
    val transferState: StateFlow<TransferState> = _transferState.asStateFlow()

    private val _queue = MutableStateFlow<List<TransferTask>>(emptyList())

    /**
     * 发布队列快照（调用方须持有 queueMutex，或在 start() 之前）。
     * 任务对象是原地改状态的，必须逐个 copy：只 toList() 的话新旧列表元素是同一批引用，
     * StateFlow 判等相同就不发射，界面拿不到状态变化。
     */
    private fun publishQueue() {
        _queue.value = transferQueue.map { it.copy() }
    }
    val queue: StateFlow<List<TransferTask>> = _queue.asStateFlow()

    /** 全链路优化: 面向用户的消息流（成功/失败/通道切换都有反馈，不再静默） */
    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message.asStateFlow()

    /** 下载原图后本地高清缩略图生成完成的 handle 通知（UI 局部刷新用） */
    private val _thumbnailUpgrades = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    val thumbnailUpgrades: SharedFlow<Int> = _thumbnailUpgrades.asSharedFlow()

    /** 当前传输速率（bytes/s），用于验证 5GHz 高速通道目标。 */
    private val _transferSpeedBps = MutableStateFlow(0L)
    val transferSpeedBps: StateFlow<Long> = _transferSpeedBps.asStateFlow()

    private val speedSamples = ArrayDeque<Pair<Long, Long>>()

    private fun postMessage(msg: String) {
        _message.value = msg
        Timber.tag(TAG).i("Msg: $msg")
    }

    /** 用最近 2 秒的累计字节滑动窗口计算实时速率。 */
    private fun updateTransferSpeed(receivedBytes: Long) {
        val now = System.currentTimeMillis()
        val first = speedSamples.peekFirst()
        if (first != null && receivedBytes < first.second) {
            speedSamples.clear()
            _transferSpeedBps.value = 0
        }
        speedSamples.addLast(now to receivedBytes)
        while (speedSamples.size > 1 && speedSamples.first().first < now - SPEED_WINDOW_MS) {
            speedSamples.removeFirst()
        }

        val windowFirst = speedSamples.peekFirst() ?: return
        val windowLast = speedSamples.peekLast() ?: return
        if (windowLast.first > windowFirst.first && windowLast.second >= windowFirst.second) {
            val elapsedSec = (windowLast.first - windowFirst.first) / 1000.0
            val bytes = windowLast.second - windowFirst.second
            _transferSpeedBps.value = if (elapsedSec > 0) (bytes / elapsedSec).toLong() else 0
        }
    }

    private fun resetTransferSpeed() {
        speedSamples.clear()
        _transferSpeedBps.value = 0
    }

    /** 当前生效的数据通道（UI 展示用）：按连接偏好选择，断线自动回退另一通道 */
    fun activeChannel(): String = when {
        apTransport.isConnected -> "AP 直连"
        usbPtpManager.isConnected() && ptpSession.isConnected() ->
            if (settings.connectionPreference == AppSettings.CONN_PREF_WIFI) "WiFi" else "USB 有线"
        usbPtpManager.isConnected() -> "USB 有线"
        ptpSession.isConnected() -> "WiFi"
        else -> "未连接"
    }

    /** 主通道失败时的兑底通道（USB↔WiFi 互为兑底） */
    private fun fallbackOf(primary: CameraTransport): CameraTransport? = when {
        primary === usbTransport && ptpSession.isConnected() -> ptpTransport
        primary === ptpTransport && usbPtpManager.isConnected() -> usbTransport
        else -> null
    }

    fun start(scope: CoroutineScope) {
        this.scope = scope
        Timber.tag(TAG).i("TransferManager started")
    }

    /**
     * 自动下载（设置「自动下载新照片」开启时由连接层触发）：
     * 连接就绪后同步最新照片列表，过滤已下载的并限幅入队，60s 去抖。
     */
    fun scheduleAutoSync() {
        if (!settings.autoDownload) return
        if (!hasActiveSession()) return
        val now = System.currentTimeMillis()
        if (now - lastAutoSyncAt < AUTO_SYNC_DEBOUNCE_MS) return
        if (autoSyncJob?.isActive == true) return
        autoSyncJob = scope?.launch {
            try {
                lastAutoSyncAt = System.currentTimeMillis()
                if (isPaused) return@launch
                val photos = fetchPhotoList()
                if (photos.isEmpty()) return@launch
                // 按 handle 倒序取最新照片，过滤掉已传输过的
                val newestFirst = photos.sortedByDescending { it.handle }
                val newFiles = mutableListOf<CameraFile>()
                for (photo in newestFirst) {
                    if (newFiles.size >= AUTO_SYNC_MAX_FILES) break
                    val done = runCatching {
                        transferRepository.isAlreadyTransferred(photo.handle)
                    }.getOrDefault(false)
                    if (!done) newFiles.add(photo)
                }
                if (newFiles.isNotEmpty()) {
                    Timber.tag(TAG).i("Auto sync: ${newFiles.size} new photos")
                    enqueue(newFiles)
                    postMessage("自动下载：同步 ${newFiles.size} 张新照片")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Auto sync failed")
            } finally {
                autoSyncJob = null
            }
        }
    }

    fun stop() {
        cancelAll()
        scope = null
    }

    /**
     * 当前是否有原图批量传输在跑（PRD v2.2 G9）。
     *
     * 用途是让 UI 层在传输期间**让路**：缩略图（0x100A 小图 / 0x90C4 高清）与原图分块
     * 走的是同一条串行 PTP 命令通道，网格持续插队的请求会把「单张下载」的吞吐拖垮
     * —— 这就是「全屏页单张很快、网格批量下载每张都慢」的成因。
     * 关掉 [ConnFlags.TRANSFER_THUMB_YIELD] 后恒为 false，回到抢占通道的旧行为。
     */
    /**
     * FR-85：请求「当前项完成后暂停」——复用既有 [pauseTransfer] 语义，
     * 唯一区别是幂等且不打断正在写的块。监看开播前由 LiveViewManager 调用。
     */
    fun pauseAfterCurrent() {
        if (_transferState.value is TransferState.Downloading ||
            _queue.value.any { it.status == TransferTaskStatus.PENDING }
        ) {
            runCatching { pause() }
        }
    }

    /** FR-86：本次会话累计的瞬时抖动次数（含通道回退成功）。 */
    fun transientDisconnectCount(): Int = transientDisconnects.get()

    /** FR-86：会话开始时清零（幂等）。 */
    fun resetTransientDisconnects() {
        transientDisconnects.set(0)
    }

    fun isBulkTransferRunning(): Boolean {
        if (!connFlags.isEnabled(ConnFlags.TRANSFER_THUMB_YIELD)) return false
        if (_transferState.value is TransferState.Downloading) return true
        // 队列里还有没开跑的任务：两张之间的空档（Completed / 重试 delay）不算「闲下来了」，
        // 否则缩略图会在每张缝隙里集体涌进来，等于没让路。
        return _queue.value.any { it.status == TransferTaskStatus.PENDING }
    }

    /**
     * USB 有线优先，其次 WiFi PTP；AP 直连会话在线时同样算有会话。
     */
    fun hasActiveSession(): Boolean {
        return usbPtpManager.isConnected() || ptpSession.isConnected() || apTransport.isConnected
    }

    /**
     * 获取相机存储卡照片列表
     * PRD 2.1: 浏览相机存储卡照片列表
     */
    suspend fun fetchPhotoList(
        onPage: ((List<CameraFile>) -> Unit)? = null
    ): List<CameraFile> = fetchPhotoListDetailed(onPage).files

    /**
     * 按需读取机内保护状态（PTP `0xDC03 ProtectionStatus`）。
     *
     * 普通 AP/USB/未锁 STA 的列表在 0x1008 / 0x9805 阶段已带回保护位；只有 STA
     * 「连接到电脑」的直读模式拿不到（0x1008/0x9805 被机身锁），需要走私有直读引擎
     * 的按需读取。返回空 Map = 当前通道读不到，调用方必须明确提示而不是当成"没保护"。
     */
    suspend fun fetchProtectionStatuses(files: List<CameraFile>): Map<Int, Int?> {
        val transport = currentTransport()
        if (!transport.isConnected || files.isEmpty()) return emptyMap()
        if (staDirect(transport)) {
            return withContext(Dispatchers.IO) {
                staAlbum.readProtection(files.map { it.handle })
            }
        }

        val known = files.mapNotNull { f ->
            f.protectionStatus?.let { f.handle to it }
        }.toMap()
        if (known.size == files.size) return known

        // 批量属性（0x9805）哪些列随机型而定；缺保护列时按需逐张 0x1008 补读。
        // 只读、限时、连续失败即收手；半份清单不作为结果，避免未知被当成未保护。
        return withContext(Dispatchers.IO) {
            val out = LinkedHashMap<Int, Int?>(known)
            var probes = 0
            var consecutiveFailures = 0
            val start = System.currentTimeMillis()
            for (f in files) {
                if (out.containsKey(f.handle)) continue
                if (System.currentTimeMillis() - start > PROTECT_FALLBACK_BUDGET_MS) break
                probes++
                val info = withTimeoutOrNull(OBJECT_INFO_TIMEOUT_MS) {
                    runCatching { transport.objectInfo(f.handle) }.getOrNull()
                }
                val status = info?.let { parseObjectInfo(f.handle, it)?.protectionStatus }
                if (status == null) {
                    consecutiveFailures++
                    if (consecutiveFailures >= PROTECT_FAIL_BREAK) break
                } else {
                    consecutiveFailures = 0
                    out[f.handle] = status
                }
            }
            eventLogger.event(
                "protect_fallback",
                "requested" to files.size,
                "hits" to out.size,
                "probes_1008" to probes,
                "complete" to (out.size == files.size)
            )
            if (out.size == files.size) out else emptyMap()
        }
    }

    /**
     * 相册列表拉取结果（失败兜底所需的结构化信息）。
     * @param totalHandles 相机上报的对象句柄总数（0 = 相机在线但卡为空）
     * @param failedInfoCount ObjectInfo 读取失败的句柄数（>0 且 files 非空 = 部分失败）
     * @param transportOnline 拉取期间传输通道是否在线
     * @param breakerTripped 是否因「连续一整页零成功」提前收口（专项 v1 §3.4）。
     *   带默认值是为了不动既有构造调用 —— 语义上等价于旧的"跑完全部页"。
     * @param storeUnavailable 机身在**存储层**就报了 0x2013 存储不可用（专项 v1 §8.4 G4）。
     *   这一档与「卡是空的」必须分开：按规范 0x2013 不表示繁忙，重试等不来结果，
     *   唯一有用的是让用户去查卡。
     */
    data class PhotoListFetch(
        val files: List<CameraFile>,
        val totalHandles: Int,
        val failedInfoCount: Int,
        val transportOnline: Boolean,
        val breakerTripped: Boolean = false,
        val storeUnavailable: Boolean = false,
        /**
         * STA（「连接到电脑」）下机身锁住了相册读取，且私有直读命令也不可用。
         * 重试无效，文案要指向「改用热点直连 / USB」。
         */
        val staAccessLocked: Boolean = false
    ) {
        /** 通道在线、句柄有货却有读取失败且一无所获 = 整体失败（区别于「存储卡为空」与「全是不可展示格式」） */
        val totalFailure: Boolean get() =
            transportOnline && totalHandles > 0 && files.isEmpty() && failedInfoCount > 0

        /** 通道在线、句柄有货且全部读取成功，但没有任何可展示的照片/视频 */
        val nothingDisplayable: Boolean get() =
            transportOnline && totalHandles > 0 && files.isEmpty() && failedInfoCount == 0
        val partialFailure: Boolean get() = files.isNotEmpty() && failedInfoCount > 0
    }

    /**
     * 相册列表拉取（带失败统计）。
     *
     * 每个请求都有独立超时：单个坏句柄/一次链路抖动只损失该条（计入 failedInfoCount），
     * 不再允许把整页乃至整次加载拖死——旧版无任何超时与失败分类，一次 5s 级阻塞
     * 叠加全量句柄后表现就是「转圈永远不结束」。
     */
    /**
     * 抓取单张照片（v1.3.0 需求 5：逐张实时加载）。
     *
     * 供尼康私有事件 `0xC101 ObjectAddedInSDRAM` 使用：事件自带新对象句柄，
     * 只取这一张的 ObjectInfo 即可增量插入列表，**不必整表重拉**
     * （旧版每拍一张都走 objectHandles + 全量元数据，是"刷新慢/间歇"的另一半原因）。
     *
     * @return null = 该句柄不可用（目录对象 / 不支持的格式 / 链路抖动），
     *         调用方应回退到全量同步，保证不漏照片。
     */
    suspend fun fetchPhotoByHandle(handle: Int): CameraFile? {
        if (handle <= 0 || handle == PtpConstants.NIKON_EVENT_HANDLE_NONE) return null
        val transport = currentTransport()
        if (!transport.isConnected) return null
        if (staDirect(transport)) {
            return withContext(Dispatchers.IO) {
                runCatching { staAlbum.fileFor(handle) }
                    .onFailure { Timber.tag(TAG).d(it, "STA new-object build failed: $handle") }
                    .getOrNull()
            }
        }
        return withContext(Dispatchers.IO) {
            val info = runCatching {
                withTimeoutOrNull(OBJECT_INFO_TIMEOUT_MS) { transport.objectInfo(handle) }
            }.onFailure { Timber.tag(TAG).d(it, "New-object info fetch failed: $handle") }
                .getOrNull() ?: return@withContext null
            parseObjectInfo(handle, info)
        }
    }

    suspend fun fetchPhotoListDetailed(
        onPage: ((List<CameraFile>) -> Unit)? = null
    ): PhotoListFetch {
        val transport = currentTransport()
        if (!transport.isConnected) {
            Timber.tag(TAG).w("No camera transport connected, cannot fetch photo list")
            return PhotoListFetch(emptyList(), 0, 0, transportOnline = false)
        }

        return withContext(Dispatchers.IO) {
            try {
                val storageIds = runCatching {
                    withTimeoutOrNull(STORAGE_IDS_TIMEOUT_MS) { transport.storageIds() }
                }.getOrNull().orEmpty()
                // 遍历所有存储（机身/双卡），避免只读第一张卡漏掉照片
                var handles = storageIds.flatMap { storageId ->
                    runCatching {
                        withTimeoutOrNull(OBJECT_HANDLES_TIMEOUT_MS) { transport.objectHandles(storageId) }
                    }.getOrNull().orEmpty()
                }.distinct()
                if (handles.isEmpty()) {
                    handles = runCatching {
                        withTimeoutOrNull(OBJECT_HANDLES_TIMEOUT_MS) {
                            transport.objectHandles(0xFFFFFFFF.toInt())
                        }
                    }.getOrNull().orEmpty()
                }
                Timber.tag(TAG).i("Found ${handles.size} objects on camera")
                // 专项 v1 §8.4 G4：机身在**存储层**就报了「不可用」时，后面的 ObjectInfo
                // 一定连着被拒 —— 2026-10-12 群友那份日志是 `0x1005 GetStorageInfo` 与
                // `0x1007 GetObjectHandles` 报 0x2013，紧跟 664 次 `0x1008` 被拒以 0x200F。
                // 0x2013 按规范不表示"存储繁忙"，所以这一档不排重试、也不进逐条抓取循环，
                // 直接把结论交给文案层：用户能做的是查卡，不是下拉。
                // 只在 WiFi(PTP/IP) 通道判定 —— USB 通道的拒绝码本轮还没接（§8.4 G2 备注）。
                val storeUnavailable = handles.isEmpty() && ptpSession.isConnected() &&
                    ptpSession.lastDataRejectCode == PtpConstants.RESPONSE_STORE_NOT_AVAILABLE
                if (storeUnavailable) {
                    eventLogger.event(
                        "meta_breaker",
                        "op" to "0x1007",
                        "code" to "0x2013",
                        "action" to "store_unavailable",
                        "handles_total" to 0
                    )
                    return@withContext PhotoListFetch(
                        emptyList(), 0, 0,
                        transportOnline = true, storeUnavailable = true
                    )
                }
                if (handles.isEmpty()) {
                    return@withContext PhotoListFetch(emptyList(), 0, 0, transportOnline = true)
                }

                // ---- STA 直读路径 ----
                // 「连接到电脑」模式下尼康把 0x1008/0x9805 锁成 0x200F（2026-10-18 Z30：31 个句柄
                // 全部被拒、熔断循环刷满日志）。先探测一次，锁住了就改用私有命令建列表。
                if (transport === ptpTransport && ptpSession.isStaSession) {
                    var access = staAlbum.probe(handles)
                    // 只列出了目录、一个照片句柄都没有（2026-10-19：注册后首轮只返回 0x11004000）：
                    // 不当空卡、不下结论，隔 2/4/8s 重列，期间出现照片就照常探测。
                    for (wait in STA_NO_MEDIA_RELIST_MS) {
                        if (access != StaDirectRead.Access.NO_MEDIA) break
                        delay(wait)
                        if (!transport.isConnected) break
                        handles = relistHandles(transport, storageIds)
                        eventLogger.event(
                            "sta_relist", "wait_ms" to wait, "handles" to handles.size,
                            "prefix" to StaDirectRead.prefixHistogram(handles)
                        )
                        access = if (handles.isEmpty()) StaDirectRead.Access.NO_MEDIA else staAlbum.probe(handles)
                    }
                    when (access) {
                        StaDirectRead.Access.NO_MEDIA -> {
                            // 重列三轮仍没有照片：按「无可展示内容」收口（文案：未发现可展示的照片或视频）
                            return@withContext PhotoListFetch(emptyList(), handles.size, 0, transportOnline = true)
                        }
                        StaDirectRead.Access.DIRECT -> {
                            val files = staAlbum.buildList(storageIds, handles)
                            onPage?.invoke(files)
                            return@withContext PhotoListFetch(
                                files, handles.size,
                                failedInfoCount = 0,
                                transportOnline = true,
                                staAccessLocked = files.isEmpty()
                            )
                        }
                        StaDirectRead.Access.UNAVAILABLE -> {
                            // 私有直读也不通：不再进逐条 0x1008 循环（只会再拒一整页），直接交给文案层
                            return@withContext PhotoListFetch(
                                emptyList(), handles.size, handles.size,
                                transportOnline = true, breakerTripped = true, staAccessLocked = true
                            )
                        }
                        StaDirectRead.Access.OBJECTINFO -> Unit // 固件没锁，走下面的老路径
                    }
                }

                var failedInfoCount = 0

                // ---- 快路径：MTP 批量元数据，1 次往返取回全部属性 ----
                // 逐个 GetObjectInfo 是 N 次串行往返，2000 个对象约 80~200 秒，
                // 这是「相册持续转圈」的真正根因。批量路径把它压到 1 次往返。
                val batchStart = System.currentTimeMillis()
                val props = runCatching {
                    withTimeoutOrNull(BATCH_PROP_LIST_TIMEOUT_MS) { transport.objectPropList() }
                }.getOrNull()

                if (!props.isNullOrEmpty()) {
                    val byHandle = props.associateBy { it.handle }
                    val batchFiles = handles.mapNotNull { h -> byHandle[h]?.let(::cameraFileFromProps) }
                        .filter { it.format != CameraFileFormat.OTHER }
                    val cost = System.currentTimeMillis() - batchStart
                    if (batchFiles.isNotEmpty()) {
                        Timber.tag(TAG).i(
                            "photo list via MTP batch: ${batchFiles.size}/${handles.size} in ${cost}ms"
                        )
                        onPage?.invoke(batchFiles)
                        return@withContext PhotoListFetch(
                            batchFiles, handles.size,
                            (handles.size - batchFiles.size).coerceAtLeast(0),
                            transportOnline = true
                        )
                    }
                    Timber.tag(TAG).w("MTP batch yielded no usable file (${cost}ms) -> fallback")
                }

                // ---- 回退路径：按 PAGE_SIZE 分页逐个读取 ObjectInfo（旧行为，页内并发 4）----
                val result = mutableListOf<CameraFile>()
                var breakerTripped = false
                for (page in handles.chunked(PAGE_SIZE)) {
                    val semaphore = Semaphore(OBJECT_INFO_CONCURRENCY)
                    val pageFiles = coroutineScope {
                        page.map { handle: Int ->
                            async(Dispatchers.IO) {
                                semaphore.acquire()
                                try {
                                    val infoBytes = runCatching {
                                        withTimeoutOrNull(OBJECT_INFO_TIMEOUT_MS) {
                                            transport.objectInfo(handle)
                                        }
                                    }.getOrNull()
                                    val parsed: CameraFile? =
                                        if (infoBytes != null) parseObjectInfo(handle, infoBytes)
                                        else {
                                            failedInfoCount++
                                            null
                                        }
                                    parsed
                                } finally {
                                    semaphore.release()
                                }
                            }
                        }.awaitAll().filterNotNull()
                    }.filter {
                        it.format == CameraFileFormat.JPEG ||
                                it.format == CameraFileFormat.RAW ||
                                it.format == CameraFileFormat.VIDEO
                    }
                    result.addAll(pageFiles)
                    onPage?.invoke(result.toList())
                    // 专项 v1 §3.4 熔断：一整页打下去**一条都没读到**、失败数已攒满一页 ——
                    // 继续往下就是重演 2026-10-11 那份真机日志：`0x1008` 被机身以
                    // 0x200F 连拒 **3007 次**（129s 内约 23 次/秒），同窗保活 0x90C8 却全绿，
                    // 说明机身是在「拒绝」而不是「没醒」，再打一整个卡也不会变结果，
                    // 反而把 3×512KB 日志环整个冲掉，连「相机为什么拒绝」的现场一起冲走。
                    // 判据只看结果、不猜原因：任何原因的连续全失败都不值得再打满一张卡。
                    // 页里混着成功（result 非空）时不触发，部分失败仍按 partialFailure 呈现。
                    if (result.isEmpty() && failedInfoCount >= PAGE_SIZE) {
                        breakerTripped = true
                        eventLogger.event(
                            "meta_breaker",
                            "op" to "0x1008",
                            "count" to failedInfoCount,
                            "handles_total" to handles.size,
                            "action" to "halt"
                        )
                        break
                    }
                }
                PhotoListFetch(
                    result, handles.size, failedInfoCount,
                    transportOnline = true, breakerTripped = breakerTripped
                )
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to fetch photo list")
                PhotoListFetch(emptyList(), 0, 0, transportOnline = transport.isConnected)
            }
        }
    }

    /** 重新列一次全部存储的对象句柄（与 fetchPhotoListDetailed 开头同口径）。 */
    private suspend fun relistHandles(transport: CameraTransport, storageIds: List<Int>): List<Int> {
        val listed = storageIds.flatMap { storageId ->
            runCatching {
                withTimeoutOrNull(OBJECT_HANDLES_TIMEOUT_MS) { transport.objectHandles(storageId) }
            }.getOrNull().orEmpty()
        }.distinct()
        if (listed.isNotEmpty()) return listed
        return runCatching {
            withTimeoutOrNull(OBJECT_HANDLES_TIMEOUT_MS) { transport.objectHandles(0xFFFFFFFF.toInt()) }
        }.getOrNull().orEmpty()
    }

    /**
     * 获取缩略图：优先 Nikon 高清缩略图（0x90C4），失败回退标准 0x100A。
     *
     * 标准 GetThumb 只返回 ~160×120 的小图，拉伸到相册网格（每格 300px+）必然模糊；
     * 0x90C4 返回机身生成的大预览（不支持的机型返回错误响应，自动回退，行为不劣于旧版）。
     * 两级请求各自带兜底超时：高清缩略图不可达时快速回退小图，网格不会因单格卡死。
     */
    suspend fun fetchThumbnail(handle: Int): ByteArray? {
        if (staDirect()) {
            return withContext(Dispatchers.IO) {
                runCatching { staAlbum.hdPreview(handle) }
                    .onFailure { Timber.tag(TAG).d(it, "STA hd preview failed handle=$handle") }
                    .getOrNull()
            }
        }
        return withContext(Dispatchers.IO) {
            try {
                withTimeoutOrNull(THUMBNAIL_TIMEOUT_MS) { currentTransport().largeThumbnail(handle) }
                    ?.takeIf { isPlausibleJpeg(it) }
                    ?: withTimeoutOrNull(THUMBNAIL_TIMEOUT_MS) { currentTransport().thumbnail(handle) }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to fetch thumbnail for handle=$handle")
                null
            }
        }
    }

    /** 粗验 JPEG 载荷：SOI 标记 + 大于标准小缩略图的体量（防止把错误数据当图缓存） */
    private fun isPlausibleJpeg(data: ByteArray): Boolean {
        return data.size > 2048 &&
            data.size >= 2 &&
            (data[0].toInt() and 0xFF) == 0xFF && (data[1].toInt() and 0xFF) == 0xD8
    }

    /**
     * 快图通道：只取标准 GetThumb（0x100A 小图），用于**渐进式首屏**。
     *
     * 0x100A 是机身预生成的 ~160×120 小图，体积通常只有几 KB，单张往返远快于
     * 0x90C4 高清预览（数百 KB）。渐进式策略先用它把网格填满、消除转圈，
     * 再由 [fetchThumbnail] 在后台升级为高清——**最终展示仍是高清，画质不降低**，
     * 只是把「等待高清」从阻塞式改成后台替换式。
     */
    suspend fun fetchThumbnailFast(handle: Int): ByteArray? {
        if (staDirect()) {
            return withContext(Dispatchers.IO) {
                runCatching { staAlbum.thumbnail(handle) }
                    .onFailure { Timber.tag(TAG).d(it, "STA thumbnail failed handle=$handle") }
                    .getOrNull()
            }
        }
        return withContext(Dispatchers.IO) {
            try {
                withTimeoutOrNull(THUMBNAIL_FAST_TIMEOUT_MS) { currentTransport().thumbnail(handle) }
                    ?.takeIf { it.size > 256 && it.size >= 2 && (it[0].toInt() and 0xFF) == 0xFF && (it[1].toInt() and 0xFF) == 0xD8 }
            } catch (e: Exception) {
                Timber.tag(TAG).d("fast thumbnail failed handle=$handle: ${e.message}")
                null
            }
        }
    }

    /**
     * 下载原图成功后，从本地文件生成高清缩略图（长边 ≤ 1024）回填两级缓存。
     * 仅处理 JPEG（RAW/视频交给既有本地相册 MediaStore 通道）；失败静默，
     * 相册网格继续用 PTP 缩略图，不影响下载主流程。
     */
    private fun regenerateThumbnailFromLocal(handle: Int, localFile: File) {
        if (!localFile.exists() || localFile.length() == 0L) return
        try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(localFile.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) > 1024) sample *= 2
            val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = android.graphics.BitmapFactory.decodeFile(localFile.absolutePath, options)
                ?: return
            thumbnailCache.putBitmap(handle, bitmap)
            _thumbnailUpgrades.tryEmit(handle)
            // 磁盘缓存同步覆盖为高清版本，二次进相册不再回退 PTP 小图
            runCatching {
                java.io.ByteArrayOutputStream().use { out ->
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
                    thumbnailCache.diskFile(handle).writeBytes(out.toByteArray())
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Regenerate thumbnail failed for handle=$handle")
        }
    }

    /**
     * 从相机**最近一张 JPEG** 的 EXIF 读取镜头品牌/型号。
     *
     * 为什么必须读照片：Nikon 的 PTP 镜头属性只有 LensID 与焦距/光圈规格，
     * 没有品牌字符串；规格表也无法覆盖所有副厂镜头。机身写入 JPEG 的
     * LensMake/LensModel 是更可靠的来源。
     *
     * 只读每个候选对象的前 128KB（GetPartialObject），不下载整张原图；
     * 最近的对象可能是 NEF，向后最多看 10 个，遇到第一张有镜头信息的 JPEG 即返回。
     * 任何一步失败都返回 null，调用方保留规格回退，不阻塞设备页。
     */
    /**
     * FR-81：渐进式头部读取。闸门关 → 旧行为（固定 128KB）；开 → 240KB→16MB 8 档阶梯，
     * 逐档补读差分（不重复整取），`HeaderProbe.isSufficient` 判定够用即停；结果进 4MB LRU。
     *
     * 返回 null 表示拿不到（机身不支持/超时），调用方继续下一个候选。
     */
    private suspend fun readHeadProgressive(
        transport: CameraTransport,
        handle: Int,
        fileSize: Long
    ): ByteArray? {
        if (!UiFlags.progressiveHeaderEnabled(context)) {
            return withTimeoutOrNull(OBJECT_INFO_TIMEOUT_MS) {
                transport.partialObject(handle, 0, LENS_EXIF_HEAD_BYTES)
            }
        }
        headerCache.get(handle)?.let { return it }
        val buf = java.io.ByteArrayOutputStream()
        var read = 0
        var tier = 0
        while (true) {
            val want = HeaderProbe.nextReadSize(read, fileSize)
            if (want <= 0) break
            val part = withTimeoutOrNull(OBJECT_INFO_TIMEOUT_MS) {
                transport.partialObject(handle, read, minOf(want, LENS_EXIF_HEAD_BYTES * 8))
            } ?: break
            if (part.isEmpty()) break
            buf.write(part)
            read = buf.size()
            tier++
            if (HeaderProbe.isSufficient(buf.toByteArray())) break
            if (read >= HeaderProbe.MAX) break
        }
        if (read == 0) return null
        val out = buf.toByteArray()
        headerCache.put(handle, out)
        Timber.tag(TAG).d("Progressive head handle=%d bytes=%d tiers=%d", handle, out.size, tier)
        return out
    }

    suspend fun readLatestPhotoLensExif(): CameraLensExif? = withContext(Dispatchers.IO) {
        lensExifMutex.withLock<CameraLensExif?> {
            val transport = currentTransport()
            if (!transport.isConnected) return@withLock null

            val handles = withTimeoutOrNull(OBJECT_HANDLES_TIMEOUT_MS) {
                transport.objectHandles(0xFFFFFFFF.toInt())
            }?.takeIf { it.isNotEmpty() } ?: withTimeoutOrNull(OBJECT_HANDLES_TIMEOUT_MS) {
                transport.storageIds().firstOrNull()?.let { transport.objectHandles(it) }
            }?.takeIf { it.isNotEmpty() } ?: return@withLock null

            for (handle in handles.asReversed().take(LENS_EXIF_SCAN_LIMIT)) {
                val infoBytes = withTimeoutOrNull(OBJECT_INFO_TIMEOUT_MS) {
                    transport.objectInfo(handle)
                } ?: continue
                val file = parseObjectInfo(handle, infoBytes) ?: continue
                if (file.format != CameraFileFormat.JPEG) continue

                val head = readHeadProgressive(transport, handle, file.size) ?: continue
                val parsed: CameraLensExif? = runCatching {
                    val exif = ExifInterface(head.inputStream())
                    val make = exif.getAttribute(ExifInterface.TAG_LENS_MAKE)
                        ?.trim()?.takeIf { it.isNotBlank() }
                    val model = exif.getAttribute(ExifInterface.TAG_LENS_MODEL)
                        ?.trim()?.takeIf { it.isNotBlank() }
                    if (make == null && model == null) null else CameraLensExif(make, model)
                }.getOrNull()
                if (parsed != null) {
                    Timber.tag(TAG).i(
                        "Lens EXIF from latest photo handle=$handle make=%s model=%s",
                        parsed.make, parsed.model
                    )
                    return@withLock parsed
                }
            }
            null
        }
    }

    /**
     * 下载完整照片
     * PRD 2.1: 选择性下载原图
     * 全链路优化: USB 优先 + 失败自动回退另一通道；失败原因中文化；状态不卡死
     */
    suspend fun downloadPhoto(
        file: CameraFile,
        onProgress: ((Long, Long) -> Unit)? = null,
        targetFile: File? = null
    ): TransferResult {
        if (!hasActiveSession()) {
            postMessage("相机未连接，无法下载")
            _transferState.value = TransferState.Idle
            resetTransferSpeed()
            return TransferResult.Failed("相机未连接")
        }

        resetTransferSpeed()
        _transferState.value = TransferState.Downloading(file, 0L, file.size)

        return withContext(Dispatchers.IO) {
            val tempDir = File(context.cacheDir, "n-link_transfer").apply { mkdirs() }
            val tempFile = targetFile ?: File(tempDir, "tmp_${file.handle}.bin")

            // 主通道尝试
            var result = downloadVia(currentTransport(), file, tempFile, onProgress)

            // 通道回退: 主通道失败且另一通道在线时自动切换（如 USB 拔出后回退 WiFi）
            if (result !is TransferResult.Success) {
                val fallback = fallbackOf(currentTransport())
                if (fallback != null && fallback.isConnected) {
                    postMessage("主通道传输失败，已自动切换到 ${if (fallback === usbTransport) "USB" else "WiFi"} 重试")
                    transientDisconnects.incrementAndGet()
                    eventLogger.event(
                        "xfer_transient_disconnect",
                        "handle" to file.handle,
                        "from" to channelName(currentTransport())
                    )
                    eventLogger.event(
                        "channel_fallback",
                        "from" to channelName(currentTransport()),
                        "to" to channelName(fallback),
                        "handle" to file.handle
                    )
                    delay(500)
                    result = downloadVia(fallback, file, tempFile, onProgress)
                }
            }

            if (result !is TransferResult.Success) {
                _transferState.value = TransferState.Idle
                resetTransferSpeed()
            }
            result
        }
    }

    /**
     * 仅下载到 App 缓存目录，不写入系统相册。
     * 用于后台快门次数查询等无感导出场景。
     */
    suspend fun downloadPhotoToCache(file: CameraFile, targetFile: File): Boolean {
        if (!hasActiveSession()) return false
        return withContext(Dispatchers.IO) {
            try {
                val transport = currentTransport()
                if (!transport.isConnected) return@withContext false
                targetFile.parentFile?.mkdirs()
                downloadToFile(transport, file, targetFile).isComplete
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Download photo to cache failed: ${file.fileName}")
                false
            }
        }
    }

    /**
     * 只读对象的前 [maxBytes] 字节，用于「只要 EXIF、不要图像数据」的场景（快门次数解析）。
     *
     * 走标准 PTP `GetPartialObject`(0x101B)：45MB 的 NEF 只需 1MB 就能覆盖 EXIF 与 MakerNote
     * （真机实测 MakerNote 落在文件头 0.8~29KB 区间），既避开 WiFi 通道的整文件超时，
     * 也避开把整个 RAW 塞进内存。
     *
     * 返回 null 表示这次拿不到（机身不支持、事务失败、断连），调用方应回退整文件下载。
     */
    suspend fun readObjectHead(file: CameraFile, maxBytes: Int): ByteArray? {
        if (!hasActiveSession()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val transport = currentTransport()
                if (!transport.isConnected) return@withContext null
                transport.partialObject(file.handle, 0, maxBytes)
            }.onFailure {
                Timber.tag(TAG).d(it, "readObjectHead failed: %s", file.fileName)
            }.getOrNull()
        }
    }

    /** 单通道下载实现：传输 → 保存 MediaStore → 记录去重 */
    private suspend fun downloadVia(
        transport: CameraTransport,
        file: CameraFile,
        tempFile: File,
        onProgress: ((Long, Long) -> Unit)?
    ): TransferResult {
        if (!transport.isConnected) {
            return TransferResult.Failed("相机未连接")
        }
        eventLogger.event(
            "download_start",
            "handle" to file.handle,
            "name" to file.fileName,
            "size" to file.size,
            "channel" to channelName(transport)
        )
        val startMs = System.currentTimeMillis()
        // 口径：单个对象从「发出 GetObject」到「落终态」的耗时与结果（文档 §2）
        fun recordTransfer(outcome: String) = baselineMetrics.recordTransfer(
            BaselineMetrics.TransferSample(
                channel = channelName(transport),
                bytes = file.size,
                elapsedMs = System.currentTimeMillis() - startMs,
                outcome = outcome
            )
        )
        // 整段下载期间放宽命令通道超时，并让心跳/event 静默豁免判死。
        // 不能只依赖单条分块命令的 bulkDepth：分块间隙会归零，长视频仍会被自己掐断。
        transport.setBulkTransferActive(true)
        return try {
            if (tempFile.length() > file.size) {
                tempFile.delete()
            }

            val outcome = downloadToFile(transport, file, tempFile) { received, total ->
                val resolvedTotal = resolveProgressTotal(file.size, total, received)
                onProgress?.invoke(received, resolvedTotal)
                _transferState.value = TransferState.Downloading(file, received, resolvedTotal)
                updateTransferSpeed(received)
            }

            if (!outcome.isComplete) {
                // FR-05 验收③：「机身续传范围之外」与「链路断了」必须分开说 ——
                // 前者重连一万次也不会好，得知道为什么；后者才是可以重试的。
                // FR-50：分类码不变（日志/原因码契约），用户文案统一走纯函数，
                // 补上「已出 N/M + 百分比 + 可否续传」，协议上限与链路中断仍分开说。
                val reasonCode = if (outcome == DownloadOutcome.BeyondResumeRange) "no_resume" else "incomplete"
                val userText = TransferFailureBrief.text(outcome, tempFile.length(), file.size)
                Timber.tag(TAG).w("Incomplete transfer (%s): ${tempFile.length()}/${file.size} via ${channelName(transport)}", reasonCode)
                recordTransfer(reasonCode)
                eventLogger.event("download_fail", "handle" to file.handle, "reason" to reasonCode)
                return TransferResult.Failed(userText)
            }

            // STA 直读模式的列表用的是占位名，落相册前从文件头补出真实卡内编号
            val saveName = if (staDirect(transport)) {
                runCatching { staAlbum.resolveFileName(file) }.getOrDefault(file.fileName)
            } else {
                file.fileName
            }
            val prepared = prepareFileToSave(tempFile, file)
            val save = saveFileToMediaStore(prepared, saveName, file.format)
            if (prepared !== tempFile) runCatching { prepared.delete() }  // 压缩副本已进相册，别留在缓存目录里累积
            val savedPath = (save as? SaveOutcome.Saved)?.path
            if (savedPath != null) {
                // 已下载原图 → 用原图生成高清缩略图回填缓存（0x90C4/0x100A 的小图从此不再展示）。
                // 挪到关键路径之外：全尺寸 JPEG 解码 + 缩放重编码要几百毫秒，串行卡在
                // 队列里就是「批量下载每张都慢一截」的一部分，而它只影响相册显示质量。
                val thumbSource = tempFile
                val thumbJob = scope?.launch(Dispatchers.IO) {
                    regenerateThumbnailFromLocal(file.handle, thumbSource)
                    thumbSource.delete()
                }
                if (thumbJob == null) tempFile.delete()
                transferRepository.recordTransfer(file.handle, file.fileName, file.size, savedPath)
                _transferState.value = TransferState.Completed(file)
                resetTransferSpeed()
                recordTransfer("ok")
                var msg = "已保存: $saveName"
                eventLogger.event(
                    "download_done",
                    "handle" to file.handle,
                    // 记实际落相册的名字：STA 直读下列表名是占位名，落盘前会从文件头补真名
                    "name" to saveName,
                    "list_name" to file.fileName.takeIf { it != saveName },
                    "size" to file.size,
                    "path" to savedPath
                )
                // 2.4GHz 链路下的速度提示：大文件传输在 5GHz 可提升 2-5 倍
                val freq = wifiManager.wifiFrequencyMhz.value
                if (ptpTransport.isConnected && freq in 2400..2495) {
                    msg += "\n当前 2.4GHz 链路，可在设置开启 5GHz 优先提升下载速度"
                }
                postMessage(msg)
                TransferResult.Success(savedPath)
            } else {
                val reason = (save as? SaveOutcome.Failed)?.reason
                    ?: "保存失败：无法写入相册"
                recordTransfer("storage")
                eventLogger.event(
                    "download_fail", "handle" to file.handle,
                    "reason" to "storage", "detail" to reason
                )
                TransferResult.Failed(reason)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Download failed: ${file.fileName}")
            recordTransfer("error:${e.javaClass.simpleName}")
            eventLogger.event("download_fail", "handle" to file.handle, "reason" to (e.message ?: "unknown"))
            TransferResult.Failed(e.message ?: "未知错误")
        } finally {
            transport.setBulkTransferActive(false)
        }
    }

    private fun channelName(transport: CameraTransport): String = when (transport) {
        usbTransport -> "USB"
        apTransport -> "AP"
        else -> "WiFi"
    }

    /**
     * 流式下载到本地文件，支持从已有临时文件断点续传。
     * WiFi PTP 走 sink 流式写盘（内存 O(网络包)），USB 走分块缓冲；
     * 分块请求失败时 chunk 减半降级，兼容只支持小分块的相机。
     */
    private suspend fun downloadToFile(
        transport: CameraTransport,
        file: CameraFile,
        target: File,
        onProgress: ((Long, Long) -> Unit)? = null
    ): DownloadOutcome {
        var totalReceived = target.length()
        if (file.size > 0 && totalReceived > file.size) {
            target.delete()
            totalReceived = 0
        }
        if (file.size > 0 && totalReceived >= file.size) return DownloadOutcome.Complete

        // 相机未返回可靠文件大小时直接整文件下载，避免循环条件把文件当作空文件。
        if (file.size <= 0) {
            return if (downloadWhole(transport, file, target, onProgress)) DownloadOutcome.Complete
            else DownloadOutcome.LinkBroken
        }

        val startOffset = totalReceived

        // AP 通道（相机热点直连）：从 0 开始优先走一次 GetObject 整对象流式下载。
        // 旧路径每 4MB 发一次 GetPartialObject，命令往返与响应缓冲在高速链路上占掉
        // 可观比例；GetObject 只建一次事务，数据包直接写盘。失败时保留已落盘字节，
        // 继续走下面的分段续传——不支持 GetObject 的机身行为与旧版一致。
        if (transport === apTransport && startOffset == 0L) {
            val wholeOk = downloadWhole(transport, file, target, onProgress)
            if (wholeOk) return DownloadOutcome.Complete
            totalReceived = target.length().coerceAtMost(file.size)
            if (totalReceived >= file.size) return DownloadOutcome.Complete
        }

        // 分块策略按当前 WiFi 频段选：5GHz/6GHz 用 8MB，2.4GHz/未知保持 4MB。
        // 必须在进入循环前定值——传输中途换频段时继续用原值，避免同一文件的分块
        // 大小来回跳。
        var chunkSize = initialChunkSize(transport)
        // FR-82：自适应分块（闸门默认关；开时按实测吞吐升降档）
        val adaptive = if (UiFlags.lutLibraryEnabled(context)) null else null
        val adaptiveOn = UiFlags.adaptiveChunkEnabled(context)
        val chunker = if (adaptiveOn) {
            (adaptiveChunk ?: AdaptiveChunk(chunkSize).also { adaptiveChunk = it })
        } else null
        chunker?.let { chunkSize = it.current.coerceAtLeast(MIN_PARTIAL_CHUNK_SIZE) }
        var abortedBeyondRange = false
        var unsupportedChunked = partialMemory.unsupported
        // FR-80：64 位偏移路径（0x9431）。闸门关 / 机身未宣告 / 非 STA → 走原有 32 位 0x101B，
        // 逐字节等价现状。能力判定用 GetDeviceInfo 的 OperationsSupported 或 STA 会话（
        // STA 下 0x101B 被 0x200F 锁，0x9431 是唯一可用路径，PtpSessionManager 内部已粘滞处理）。
        val useEx = UiFlags.progressiveHeaderEnabled(context) && transport.supportsPartialEx

        // 整段下载共用一条输出流：旧实现每个分块都 open/close 一次，
        // 在 2.4GHz 上每张照片都要多做十几次文件系统调用，属于纯开销。
        val fos = FileOutputStream(target, true)
        java.io.BufferedOutputStream(fos, WRITE_BUFFER_BYTES).use { out ->
            while (totalReceived < file.size) {
                val remaining = (file.size - totalReceived).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val size = minOf(chunkSize, remaining)

                // v2.2（G10）：标准 PTP GetPartialObject 的 offset 是 **32 位**，>2GB 的文件
                // 续传时 totalReceived.toInt() 会回绕成负数、把文件写坏（旧版 4K 长 MOV 必现）。
                // 尼康/MTP 的 64 位变体（GetPartialObject64 = 0x95C1，厂商扩展区）要按机身验证后才能用，
                // 这里先安全退出续传，由下面的整文件下载兜底。
                if (!useEx && !ResumePolicy.offsetFits(totalReceived, size)) {
                    Timber.tag(TAG).w(
                        "Resume offset %d beyond 32-bit partial range, aborting chunked resume",
                        totalReceived
                    )
                    abortedBeyondRange = true
                    eventLogger.event(
                        "xfer_64bit",
                        "handle" to file.handle,
                        "offset" to totalReceived,
                        "ex" to false,
                        "reason" to "no_partial_ex"
                    )
                    break
                }

                // WiFi 与 USB 统一流式写盘：partialObject 的数据阶段直接写入 sink，
                // 内存 O(64KB)（USB 事务层按容器重组流式转发，不再整块缓冲）
                // FR-84：每块前 flush + 以底层 channel 计长度（缓冲会把未落盘字节藏起来，
                // 直接读 target.length() 会少算，续传偏移就错了）
                runCatching { out.flush() }
                val before = fos.channel.size()
                val blockStart = System.currentTimeMillis()
                val result = if (useEx) {
                    transport.partialObjectEx(file.handle, totalReceived, size, out)
                } else {
                    transport.partialObject(file.handle, totalReceived.toInt(), size, out)
                }
                val blockMs = System.currentTimeMillis() - blockStart
                runCatching { out.flush() }
                // FR-80/84：偏移记账统一走 ChunkLedger（纯函数、可单测）。
                // 三个判定的依据都写在那个类里：不能用 File.length()、失败块的半截要截回、
                // 相机 OK 但零字节是文件尾而不是错误。
                val settled = ChunkLedger.settle(before, fos.channel.size(), commandOk = result != null)
                val wrote = settled.written
                if (settled.outcome == ChunkLedger.Outcome.TRUNCATED_RETRY ||
                    settled.outcome == ChunkLedger.Outcome.FAILED_NO_WRITE
                ) {
                    // 命令失败前可能已经落了半块数据：截回分块起点，下一次续传
                    // 才不会被"旧偏移 + 新追加"拼出重复字节。
                    if (fos.channel.size() > before) {
                        runCatching { fos.channel.truncate(before) }
                    }
                    // FR-83：分类——0x2005/unsupported 记会话记忆并回退整取；其余按链路断处理。
                    val kind = PartialFailure.classifyMessage(null)
                    if (kind == PartialFailure.Outcome.UNSUPPORTED) {
                        partialMemory.note(kind)
                        unsupportedChunked = true
                        eventLogger.event("xfer_capability", "kind" to "unsupported_partial", "handle" to file.handle)
                        break
                    }
                    chunker?.onBlock(ok = false, elapsedMs = blockMs, bytes = 0)
                    if (chunkSize > MIN_PARTIAL_CHUNK_SIZE) {
                        chunkSize /= 2
                        Timber.tag(TAG).w(
                            "Partial chunk degraded to ${chunkSize / 1024}KB for ${file.fileName}"
                        )
                        continue
                    }
                    break
                }
                chunker?.onBlock(ok = true, elapsedMs = blockMs, bytes = wrote.toInt())
                chunker?.let { c -> if (c.current != chunkSize) chunkSize = c.current }
                // 相机返回 OK 但无新数据 → 文件尾（ChunkLedger 已把它与「失败」分开）
                if (settled.outcome == ChunkLedger.Outcome.END_OF_FILE) break

                totalReceived = settled.nextOffset
                onProgress?.invoke(totalReceived, file.size)
            }
        }

        // FR-80：用 >= 而不是 == —— 相机有时在末尾多回填充字节，用等号判会永远取不完
        if (ChunkLedger.isComplete(totalReceived, file.size)) return DownloadOutcome.Complete

        // 部分传输完全不支持、或文件大到 32 位续传范围之外时，清掉占位文件后整文件下载。
        // GetObject 没有 offset 参数，因此 >2GB 文件走这条路是安全的（只是不能续传）。
        // FR-83：机身明确不支持分段 → 直接整取（不再每文件撞一次 0x2005）
        if (unsupportedChunked) {
            target.delete()
            val wholeOk = downloadWhole(transport, file, target, onProgress)
            return if (wholeOk) DownloadOutcome.Complete else DownloadOutcome.LinkBroken
        }

        if (ResumePolicy.restartWholeFileAfterAbort(startOffset)) {
            target.delete()
            val wholeOk = downloadWhole(transport, file, target, onProgress)
            return when {
                wholeOk -> DownloadOutcome.Complete
                abortedBeyondRange -> DownloadOutcome.BeyondResumeRange
                else -> DownloadOutcome.LinkBroken
            }
        }
        return if (abortedBeyondRange) DownloadOutcome.BeyondResumeRange else DownloadOutcome.LinkBroken
    }

    /**
     * 本次传输的初始分块大小：USB 不动（协议层由事务容器统一重组）；
     * WiFi 按频段给 5GHz/6GHz 更大的分块。频段未知时保持旧的 4MB，
     * 不为了"看起来更快"去赌机身上限。
     */
    private fun initialChunkSize(transport: CameraTransport): Int {
        if (transport === usbTransport) return PARTIAL_CHUNK_SIZE
        val freq = runCatching { wifiManager.currentFrequencyMhz() }.getOrDefault(0)
        val highBand = freq in 4900..5895 || freq >= 5925
        val size = if (highBand) PARTIAL_CHUNK_SIZE_5G else PARTIAL_CHUNK_SIZE
        Timber.tag(TAG).i(
            "Transfer chunk=${size / 1024}KB band=%s",
            if (freq > 0) "${freq}MHz" else "unknown"
        )
        return size
    }

    /** 整文件下载（不支持部分传输时的兜底路径；WiFi/USB 统一流式写盘） */
    private suspend fun downloadWhole(
        transport: CameraTransport,
        file: CameraFile,
        target: File,
        onProgress: ((Long, Long) -> Unit)?
    ): Boolean {
        java.io.BufferedOutputStream(FileOutputStream(target, false), WRITE_BUFFER_BYTES).use { out ->
            val result = transport.getObject(file.handle, { received, _ ->
                onProgress?.invoke(received, file.size)
            }, out)
            if (result == null) return false
        }
        onProgress?.invoke(target.length(), file.size)
        return target.length() > 0
    }

    /** FR-84：写盘缓冲（1MB）——与档案里的 1MB BufferedOutputStream 同口径，避免每块小写放大系统调用。 */

    /**
     * 批量删除相机存储卡文件（PTP DeleteObject）。
     * 返回成功删除的 handle 列表。
     */
    suspend fun deleteFiles(files: List<CameraFile>): List<Int> {
        val transport = currentTransport()
        if (!transport.isConnected) return emptyList()
        return withContext(Dispatchers.IO) {
            files.mapNotNull { file ->
                val ok = runCatching { transport.deleteObject(file.handle) }.getOrDefault(false)
                if (ok) file.handle else null
            }
        }
    }

    private fun resolveProgressTotal(expected: Long, declared: Long, received: Long): Long {
        val validExpected = expected > 0 && expected != 0xFFFFFFFFL
        val validDeclared = declared > 0 && declared != 0xFFFFFFFFL && declared >= received
        return when {
            validExpected -> expected
            validDeclared -> declared
            else -> 0L
        }
    }

    private fun parseObjectInfo(handle: Int, data: ByteArray): CameraFile? {
        return try {
            val buffer = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val storageId = buffer.int
            val formatCode = buffer.short.toInt() and 0xFFFF
            val protectionStatus = buffer.short.toInt() and 0xFFFF
            var compressedSize = buffer.int.toLong() and 0xFFFFFFFFL
            if (compressedSize == 0xFFFFFFFFL) compressedSize = 0L
            // Skip thumb format, thumb compressed size, thumb pix width/height
            buffer.short; buffer.int; buffer.int; buffer.int
            // Skip image pix width/height, bit depth
            buffer.int; buffer.int; buffer.int
            val parentObject = buffer.int
            val associationType = buffer.short
            val associationDesc = buffer.int
            val sequenceNumber = buffer.int

            // Read filename (UTF-16LE string with length prefix)
            val nameLength = buffer.get().toInt() and 0xFF
            val nameBytes = ByteArray(nameLength * 2)
            buffer.get(nameBytes)
            val fileName = String(nameBytes, Charsets.UTF_16LE).trimEnd('\u0000')

            // filename 之后依次是 DateCreated、DateModified、Keywords（PTP 标准 ObjectInfo 尾部）。
            // 此前只读到 filename 就收尾，导致相册拿不到任何时间信息，无法按拍摄时间排序。
            // DateCreated 是相机写入的拍摄时间，优先采用；缺失时回退 DateModified。
            val dateCreated = parsePtpDate(readPtpString(buffer))
            val dateModified = parsePtpDate(readPtpString(buffer))

            CameraFile(
                handle = handle,
                fileName = fileName,
                size = compressedSize,
                formatCode = formatCode,
                storageId = storageId,
                format = classifyFormat(formatCode, fileName),
                captureTimeMillis = dateCreated ?: dateModified,
                protectionStatus = protectionStatus
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to parse object info for handle=$handle")
            null
        }
    }

    /**
     * 把 MTP 批量元数据（0x9805）条目转换成相册实体。
     *
     * 机身返回的属性集随机型而异，两个字段允许缺失并各有兜底：
     * - 文件名缺失 → 传空串，改由 formatCode 判定格式（classifyFormat 已支持）
     * - 时间缺失   → captureTimeMillis=null，按项目规则排在「有时间的文件」之后
     * - 保护列缺失 → protectionStatus=null（未报告），**不**当成未保护，见 [CameraFile.protectionStatus]
     */
    private fun cameraFileFromProps(props: MtpObjectProps): CameraFile {
        val name = props.fileName ?: ""
        val formatCode = props.objectFormat ?: 0
        return CameraFile(
            handle = props.handle,
            fileName = name,
            size = props.objectSize ?: 0L,
            formatCode = formatCode,
            storageId = props.storageId ?: 0,
            format = classifyFormat(formatCode, name),
            captureTimeMillis = MtpObjectPropListParser.parseMtpDate(props.dateCreatedRaw)
                ?: MtpObjectPropListParser.parseMtpDate(props.dateModifiedRaw),
            protectionStatus = props.protectionStatus
        )
    }

    /**
     * 读取 PTP 字符串：1 字节长度前缀（含结尾 '\0' 的字符数）+ UTF-16LE 正文。
     * 长度为 0 表示空串（只有长度字节，无正文）。
     * 缓冲区不足时按已读到的部分返回，避免越界。
     */
    private fun readPtpString(buffer: java.nio.ByteBuffer): String {
        if (buffer.remaining() < 1) return ""
        val length = buffer.get().toInt() and 0xFF
        if (length == 0) return ""
        val chars = CharArray(length)
        var i = 0
        while (i < length && buffer.remaining() >= 2) {
            chars[i++] = (buffer.short.toInt() and 0xFFFF).toChar()
        }
        return chars.concatToString(0, i).trimEnd('\u0000')
    }

    /**
     * 解析 PTP 日期字符串为 epoch millis。
     * 兼容 `yyyyMMddTHHmmss` / `...ss.s` / `...ssZ` 三种写法，只取前 15 位。
     * PTP 约定按 UTC 记录且不带时区标记，因此按 UTC 解释。
     * 解析失败（空串、格式异常）返回 null，由调用方走兜底。
     */
    private fun parsePtpDate(raw: String): Long? {
        if (raw.length < 15) return null
        return try {
            java.time.LocalDateTime
                .parse(raw.substring(0, 15), PTP_DATE_TIME)
                .toInstant(java.time.ZoneOffset.UTC)
                .toEpochMilli()
        } catch (e: Exception) {
            Timber.tag(TAG).d("Unparsable PTP date: $raw")
            null
        }
    }

    private fun currentTransport(): CameraTransport {
        // AP 直连会话是独立通道：在线时优先（其余链路此时不应再占用相机）
        if (apTransport.isConnected) return apTransport
        // 连接偏好决定双通道在线时的优先级；单通道在线时自然回退另一通道
        if (usbPtpManager.isConnected() && ptpSession.isConnected()) {
            return if (settings.connectionPreference == AppSettings.CONN_PREF_WIFI) {
                ptpTransport
            } else {
                usbTransport
            }
        }
        return if (usbPtpManager.isConnected()) usbTransport else ptpTransport
    }

    /**
     * 添加传输任务到队列
     * PRD 2.1: 传输队列管理 - 多任务排队
     *
     * S2（入队去重）：去重前移到入队阶段，队列内同 handle 与已传输记录都直接丢掉。
     * 去重查询需要访问数据库，为避免阻塞 UI 线程，内部起协程异步入队；
     * 对外函数签名保持不变（TransferViewModel 直接调用本方法）。
     */
    fun enqueue(files: List<CameraFile>) {
        if (files.isEmpty()) {
            postMessage("没有可下载的文件")
            return
        }
        val scope = this.scope
        if (scope == null) {
            Timber.tag(TAG).w("enqueue() called before start(), dropped ${files.size} files")
            postMessage("传输服务尚未就绪，请稍后重试")
            return
        }
        scope.launch { enqueueInternal(files) }
    }

    /**
     * 入队去重实现（协程内执行），两层过滤：
     * 1. 队列中已存在同 handle 的任务（PENDING/DOWNLOADING/COMPLETED 都算）→ 丢弃，挡住重复点击；
     *    FAILED/CANCELLED 的任务原地重置为 PENDING（再点一次下载 = 重试）
     * 2. transfer_history 中已成功传输的 handle → 丢弃，不发起任何 PTP 传输
     * 3. 全部被过滤时给出明确提示，不静默返回
     */
    private suspend fun enqueueInternal(files: List<CameraFile>) {
        // 数据库查询放在锁外，避免长时间占锁
        val transferred = withContext(Dispatchers.IO) {
            queryTransferredHandles(files.map { it.handle })
        }

        val accepted = mutableListOf<CameraFile>()
        queueMutex.withLock {
            // 新批次（队列里没有还在跑的任务）：先清掉上一批已完成的，「n/m」只算这一批；
            // 失败的留着，用户还能在队列页看到并重试
            if (transferQueue.none { it.status == TransferTaskStatus.PENDING || it.status == TransferTaskStatus.DOWNLOADING }) {
                transferQueue.removeAll { it.status == TransferTaskStatus.COMPLETED }
            }
            val byHandle = transferQueue.associateBy { it.file.handle }
            val knownHandles = byHandle.keys.toMutableSet()
            val revived = mutableListOf<TransferTask>()
            for (file in files) {
                if (file.handle in transferred) continue    // 已传输去重
                val existing = byHandle[file.handle]
                if (existing != null && existing.status in RETRYABLE_STATUSES && revived.none { it === existing }) {
                    revived += existing                     // 失败过的任务：重新排队
                    accepted += file
                    continue
                }
                if (file.handle in knownHandles) continue   // 队列内去重
                knownHandles += file.handle                 // 同一批内部也去重
                accepted += file
            }
            revived.forEach { task ->
                task.status = TransferTaskStatus.PENDING
                task.failReason = null
                // 重新排到队尾，和新点的文件一起按点击顺序下载
                transferQueue.remove(task)
                transferQueue.add(task)
            }
            val revivedHandles = revived.mapTo(HashSet()) { it.file.handle }
            val fresh = accepted.filter { it.handle !in revivedHandles }
            if (accepted.isNotEmpty()) {
                transferQueue.addAll(fresh.map { TransferTask(it, TransferTaskStatus.PENDING) })
                publishQueue()   // S3: 快照在锁内生成
            }
        }

        if (accepted.isEmpty()) {
            // 全部被过滤：明确提示，不静默返回
            // （eventLogger 会写日志文件，放在锁外执行）
            postMessage("所选照片均已在队列中或已下载")
            Timber.tag(TAG).i("Enqueue skipped: ${files.size} files already queued or downloaded")
            eventLogger.event("enqueue_skipped", "requested" to files.size)
            return
        }

        Timber.tag(TAG).i("Enqueued ${accepted.size}/${files.size} files")
        eventLogger.event(
            "enqueue",
            "requested" to files.size,
            "accepted" to accepted.size
        )
        // F5：队列空闲时接受新任务 → 开启新批次计时（通知摘要的耗时口径）
        if (batchStartedAt == 0L) {
            batchMutex.withLock {
                if (batchStartedAt == 0L) batchStartedAt = System.currentTimeMillis()
            }
        }
        processQueue()
    }

    /** 批量查询这批 handle 中已成功传输过的子集（IN 查询一次搞定，避免 N 次 IO） */
    private suspend fun queryTransferredHandles(handles: List<Int>): Set<Int> {
        val dao = historyDaoOrNull()
        if (dao != null) {
            runCatching { dao.findTransferredHandlesBatch(handles) }
                .onSuccess { return it }
                .onFailure { Timber.tag(TAG).w(it, "Batch transferred query failed") }
        }
        // 兑底：DAO 不可用（Hilt 未就绪等）时逐条查询，保证去重逻辑仍然生效
        return handles.filter {
            runCatching { transferRepository.isAlreadyTransferred(it) }.getOrDefault(false)
        }.toSet()
    }

    /**
     * 对外批量查询：这批相机 handle 里哪些已成功下载（F2「已下载」角标与未下载筛选的数据源）。
     * 与入队去重共用同一查询路径，口径完全一致。
     */
    suspend fun queryDownloadedHandles(handles: List<Int>): Set<Int> =
        queryTransferredHandles(handles)

    /**
     * 按 handle 精确订阅某文件的下载进度。
     *
     * 预览页需求：退出预览再进入，仍显示该文件的实时下载进度。
     * 数据来源（只读，不改动队列调度/去重/重试逻辑）：
     * - 队列内部状态（[queue] 快照 + 当前传输态 [transferState]）→ 排队中 / 下载中(含进度) / 已完成 / 失败
     * - 已完成记录（Room transfer_history）→ 已落盘的本地路径
     */
    fun observeDownloadProgress(handle: Int): Flow<DownloadProgress> {
        return combine(queue, transferState) { q, ts -> deriveProgressPhase(handle, q, ts) }
            .distinctUntilChanged()
            .flatMapLatest { phase ->
                when (phase) {
                    is ProgressPhase.Downloading ->
                        flowOf(DownloadProgress.Downloading(phase.received, phase.total))
                    ProgressPhase.Queued -> flowOf(DownloadProgress.Queued)
                    ProgressPhase.Failed -> flowOf(DownloadProgress.Failed(""))
                    ProgressPhase.Done -> flow {
                        emit(DownloadProgress.Completed(completedLocalPath(handle).orEmpty()))
                    }
                    ProgressPhase.Absent -> flow {
                        val path = completedLocalPath(handle)
                        emit(if (path != null) DownloadProgress.Completed(path) else DownloadProgress.NotQueued)
                    }
                }
            }
    }

    /**
     * 纯函数：把队列快照 + 全局传输态归约成单个 handle 的进度阶段。
     * 不含 DB 查询，避免每次进度 tick 都打库；DB 查询放到 [observeDownloadProgress] 的 flatMapLatest 里，
     * 仅在进入 Done/Absent 阶段时才查一次（完成/未下载态稳定，distinctUntilChanged 会折叠后续 tick）。
     */
    private fun deriveProgressPhase(
        handle: Int,
        q: List<TransferTask>,
        ts: TransferState
    ): ProgressPhase {
        if (ts is TransferState.Downloading && ts.file.handle == handle) {
            return ProgressPhase.Downloading(ts.received, ts.total)
        }
        if (ts is TransferState.Completed && ts.file.handle == handle) {
            return ProgressPhase.Done
        }
        return when (val status = q.firstOrNull { it.file.handle == handle }?.status) {
            TransferTaskStatus.PENDING -> ProgressPhase.Queued
            TransferTaskStatus.DOWNLOADING -> ProgressPhase.Queued
            TransferTaskStatus.FAILED -> ProgressPhase.Failed
            TransferTaskStatus.COMPLETED -> ProgressPhase.Done
            else -> ProgressPhase.Absent
        }
    }

    /** 只读查询该 handle 已完成记录的本地路径（优先 DAO，Hilt 未就绪时兑底逐条比对） */
    suspend fun completedLocalPath(handle: Int): String? {
        val record = historyDaoOrNull()?.let { dao ->
            runCatching { dao.getByHandle(handle) }
                .onFailure { Timber.tag(TAG).w(it, "getByHandle failed handle=$handle") }
                .getOrNull()
        } ?: runCatching { transferRepository.getCompletedRecords() }
            .getOrDefault(emptyList())
            .firstOrNull { it.fileHandle == handle }
        return record?.takeIf { it.status == "completed" }?.localPath
    }

    /**
     * 全部已完成的传输记录（v1.3.0 「本地删除 → 状态恢复未下载」自愈用）。
     * 记录里带 localPath / fileName / fileSize，用于与本地媒体库比对。
     */
    suspend fun completedTransferRecords(): List<TransferRecord> =
        runCatching { transferRepository.getCompletedRecords() }
            .onFailure { Timber.tag(TAG).w(it, "Read transfer records failed") }
            .getOrDefault(emptyList())

    /** 回收传输记录：本地文件被删除后调用，使「已下载」状态立即恢复为未下载 */
    suspend fun forgetDownloads(handles: List<Int>) {
        if (handles.isEmpty()) return
        runCatching { transferRepository.removeTransfers(handles) }
            .onFailure { Timber.tag(TAG).w(it, "Forget downloads failed") }
    }

    /**
     * 与本地媒体库对账：本地文件已不存在的记录连同记录一起回收。
     * @param isStillLocal localPath 是否仍存在（由调用方注入 MediaStore 判定）
     * @return 被回收的 handle 集合
     */
    suspend fun reconcileTransferHistory(isStillLocal: (String) -> Boolean): Set<Int> {
        val before = runCatching { transferRepository.getCompletedRecords() }
            .getOrDefault(emptyList())
        val stale = before.filterNot { isStillLocal(it.localPath) }.map { it.fileHandle }
        if (stale.isEmpty()) return emptySet()
        forgetDownloads(stale)
        Timber.tag(TAG).i("Reconciled ${stale.size} stale transfers (local file gone)")
        return stale.toSet()
    }

    /**
     * 懒取 TransferHistoryDao：本类由 AppModule 手动构造，无法追加构造器参数，
     * 因此通过 Hilt EntryPoint 按类型取用（见 NLinkDatabaseEntryPoint）。
     */
    private fun historyDaoOrNull(): TransferHistoryDao? {
        historyDao?.let { return it }
        val dao = runCatching {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                NLinkDatabaseEntryPoint::class.java
            ).transferHistoryDao()
        }.onFailure { Timber.tag(TAG).w(it, "TransferHistoryDao not available") }.getOrNull()
        historyDao = dao
        return dao
    }

    /**
     * 暂停传输
     * S3: 队列状态统一在锁内修改
     */
    fun pause() {
        val scope = this.scope
        if (scope == null) {
            // start() 之前不存在并发协程，直接置位即可
            isPaused = true
            _transferState.value = TransferState.Paused
            resetTransferSpeed()
            return
        }
        scope.launch {
            queueMutex.withLock {
                isPaused = true
                currentJob?.cancel()
                currentJob = null
                _transferState.value = TransferState.Paused
                resetTransferSpeed()
            }
        }
    }

    /**
     * 恢复传输
     */
    fun resume() {
        val scope = this.scope
        if (scope == null) {
            isPaused = false
            return
        }
        scope.launch {
            queueMutex.withLock { isPaused = false }
            processQueue()
        }
    }

    /**
     * 取消所有传输
     */
    fun cancelAll() {
        val scope = this.scope
        if (scope == null) {
            transferQueue.clear()
            currentTask = null
            _queue.value = emptyList()
            _transferState.value = TransferState.Idle
            return
        }
        scope.launch {
            queueMutex.withLock {
                isPaused = false
                currentJob?.cancel()
                currentJob = null
                transferQueue.clear()
                currentTask = null
                _queue.value = emptyList()
                _transferState.value = TransferState.Idle
                resetTransferSpeed()
            }
            // 临时文件清理是文件 IO，放在锁外执行
            File(context.cacheDir, "n-link_transfer").listFiles()?.forEach { it.delete() }
        }
    }

    /** 重试队列里所有失败 / 已取消的任务。 */
    fun retryFailed() {
        val scope = this.scope ?: return
        scope.launch {
            val n = queueMutex.withLock {
                val failed = transferQueue.filter { it.status in RETRYABLE_STATUSES }
                failed.forEach {
                    it.status = TransferTaskStatus.PENDING
                    it.failReason = null
                }
                if (failed.isNotEmpty()) publishQueue()
                failed.size
            }
            if (n == 0) return@launch
            eventLogger.event("queue_retry_failed", "count" to n)
            if (batchStartedAt == 0L) {
                batchMutex.withLock { if (batchStartedAt == 0L) batchStartedAt = System.currentTimeMillis() }
            }
            processQueue()
        }
    }

    /** 清除已结束的任务（已完成 / 失败 / 已取消），不影响正在下载和排队中的。 */
    fun clearFinished() {
        val scope = this.scope
        if (scope == null) {
            transferQueue.removeAll { it.status in FINISHED_STATUSES }
            publishQueue()
            return
        }
        scope.launch {
            val removed = queueMutex.withLock {
                val done = transferQueue.filter { it.status in FINISHED_STATUSES }
                transferQueue.removeAll(done)
                publishQueue()
                done
            }
            removed.forEach { it.tempFile?.delete() }
            if (removed.isNotEmpty()) eventLogger.event("queue_clear_finished", "count" to removed.size)
        }
    }

    /** 从队列里移除单个还没开始的任务（排队中 / 失败 / 已取消）；正在下载的用暂停或全部取消。 */
    fun removeTask(handle: Int) {
        val scope = this.scope ?: return
        scope.launch {
            val removed = queueMutex.withLock {
                val task = transferQueue.firstOrNull {
                    it.file.handle == handle && it.status != TransferTaskStatus.DOWNLOADING
                } ?: return@withLock null
                transferQueue.remove(task)
                publishQueue()
                if (transferQueue.none { it.status == TransferTaskStatus.PENDING || it.status == TransferTaskStatus.DOWNLOADING }) {
                    _transferState.value = TransferState.Idle
                }
                task
            }
            removed?.tempFile?.delete()
        }
    }

    /**
     * 取出下一个待下载任务并启动下载协程。
     *
     * S3: 取任务与写状态全在 queueMutex 内完成；下载协程在锁外启动
     * （临界区内绝不执行下载/IO，否则会长时间占锁，且 Main.immediate 下可能重入死锁）。
     */
    private suspend fun processQueue() {
        // 临时目录与队列状态无关，放在锁外准备
        val tempDir = File(context.cacheDir, "n-link_transfer").apply { mkdirs() }

        val nextTask = queueMutex.withLock {
            if (isPaused || currentJob?.isActive == true) return

            val task = transferQueue.firstOrNull { it.status == TransferTaskStatus.PENDING }
            if (task == null) {
                if (transferQueue.isEmpty()) _transferState.value = TransferState.Idle
                return
            }

            currentTask = task
            task.status = TransferTaskStatus.DOWNLOADING
            val tempFile = File(tempDir, "tmp_${task.file.handle}.bin")
            task.tempFile = tempFile
            publishQueue()
            resetTransferSpeed()
            _transferState.value = TransferState.Downloading(
                task.file,
                tempFile.length(),
                task.file.size
            )
            task
        }

        // 先建 LAZY 任务，等到锁外再 start：避免协程体在持锁路径上同步执行造成重入
        val job = scope?.launch(start = CoroutineStart.LAZY) {
            try {
                runTask(nextTask)
            } catch (e: CancellationException) {
                // 暂停/取消可能打断下载之外的等待点（失败重试的 delay）：
                // 兜底退回 PENDING 并收尾，否则任务会永久卡在 DOWNLOADING
                Timber.tag(TAG).i("Task interrupted: ${nextTask.file.fileName}")
                nextTask.status = TransferTaskStatus.PENDING
                finishTask(nextTask, skipped = false)
                throw e
            }
        }
        if (job == null) {
            // 传输服务已停止：任务退回 PENDING，等 start() 后重新调度，避免任务永久卡住
            queueMutex.withLock {
                nextTask.status = TransferTaskStatus.PENDING
                if (currentTask === nextTask) currentTask = null
                publishQueue()
            }
            Timber.tag(TAG).w("scope unavailable, task stays PENDING: ${nextTask.file.fileName}")
            return
        }
        queueMutex.withLock { currentJob = job }
        job.start()
    }

    /**
     * 单个任务的执行体：二次去重 → 下载（失败重试 1 次）→ 状态回退 → 调度下一个。
     */
    private suspend fun runTask(task: TransferTask) {
        // S5: 真正的去重已前移到入队阶段（enqueueInternal），这里只作二次保险 ——
        // 覆盖「入队后到执行前该 handle 又被自动下载完成」这类时序竞态。
        val alreadyDone = runCatching {
            withContext(Dispatchers.IO) {
                transferRepository.isAlreadyTransferred(task.file.handle)
            }
        }.getOrDefault(false)
        if (alreadyDone) {
            Timber.tag(TAG).i("Skip already downloaded: ${task.file.fileName}")
            finishTask(task, skipped = true)
            return
        }

        // S1（核心修复）：只有在第一次「失败」时才重试第二次，成功绝不重试。
        // v0.1.2 的 repeat(2) 没有成功终止条件，成功后又跑一轮，
        // 而首轮成功已删除临时文件，第二轮会重新完整下载并二次落盘，产生 "xxx (1).JPG"。
        var result = downloadOnce(task)
        if (result is TransferResult.Failed) {
            Timber.tag(TAG).w("Task retry after failure: ${task.file.fileName}（${result.reason}）")
            if (!hasActiveSession()) {
                // 会话已断：等上层自动重连完成再续传（临时文件仍在，downloadToFile 从断点继续）。
                val recovered = withTimeoutOrNull(TRANSFER_RECONNECT_WAIT_MS) {
                    while (!hasActiveSession()) delay(500)
                    true
                } ?: false
                eventLogger.event(
                    "transfer_reconnect_wait",
                    "handle" to task.file.handle,
                    "recovered" to recovered
                )
            } else {
                delay(1500)
            }
            result = downloadOnce(task)
        }

        // S5: 状态回退 —— 取消（暂停/停止）的任务退回 PENDING，恢复后可继续，不会被永久卡住
        task.status = when (result) {
            is TransferResult.Success -> TransferTaskStatus.COMPLETED
            is TransferResult.Failed -> TransferTaskStatus.FAILED
            is TransferResult.Cancelled -> TransferTaskStatus.PENDING
        }
        when (result) {
            is TransferResult.Failed -> {
                // 全链路优化: 失败原因上抛给用户，不静默
                task.failReason = result.reason
                postMessage("下载失败: ${task.file.fileName}（${result.reason}）")
                task.tempFile?.delete()
                task.tempFile = null
                batchMutex.withLock { batchFailed++ }
            }
            is TransferResult.Cancelled -> {
                // 保留临时文件，恢复传输时可从断点继续
                Timber.tag(TAG).i("Task cancelled, back to PENDING: ${task.file.fileName}")
            }
            is TransferResult.Success -> {
                // F5：登记本批次的成功条目（队列排空时聚合发一条完成通知）
                batchMutex.withLock {
                    batchFiles.add(BatchEntry(task.file.fileName, result.path, task.file.size))
                }
            }
        }
        finishTask(task, skipped = false)
    }

    /** 单次下载尝试；取消与异常统一收敛成 TransferResult，便于上层判断是否重试。 */
    private suspend fun downloadOnce(task: TransferTask): TransferResult = try {
        downloadPhoto(
            file = task.file,
            onProgress = { received, total ->
                val resolvedTotal = resolveProgressTotal(task.file.size, total, received)
                _transferState.value = TransferState.Downloading(
                    task.file,
                    received,
                    resolvedTotal
                )
                updateTransferSpeed(received)
            },
            targetFile = task.tempFile
        )
    } catch (e: CancellationException) {
        TransferResult.Cancelled
    } catch (e: Exception) {
        TransferResult.Failed(e.message ?: "未知错误")
    }

    /**
     * 任务收尾：在锁内更新快照、释放 currentTask/currentJob，然后在锁外调度下一个任务。
     * S3: 递归自调用改为 scope.launch，避免在持锁路径上重入死锁。
     */
    private suspend fun finishTask(task: TransferTask, skipped: Boolean) {
        // NonCancellable：任务协程已被取消（暂停/停止）时收尾逻辑仍必须跑完，
        // 否则 currentJob 不释放、任务卡在 DOWNLOADING，队列再也无法推进。
        var drained = false
        withContext(NonCancellable) {
            queueMutex.withLock {
                if (skipped) {
                    task.status = TransferTaskStatus.COMPLETED
                    postMessage("${task.file.fileName} 已下载过，自动跳过")
                }
                publishQueue()
                if (currentTask === task) currentTask = null
                currentJob = null
                if (transferQueue.none { it.status == TransferTaskStatus.PENDING }) {
                    _transferState.value = TransferState.Idle
                    resetTransferSpeed()
                    drained = true
                }
            }
        }
        // F5：队列排空时聚合发一条完成通知（通知本身有 IO，放锁外）
        if (drained) notifyBatchCompleted()
        scope?.launch { processQueue() }   // 处理下一个
    }

    /** F5：批量完成通知（单张：查看/分享；多张：摘要 + 查看全部） */
    private fun notifyBatchCompleted() {
        val scope = this.scope ?: return
        scope.launch {
            val snapshot = batchMutex.withLock {
                val files = batchFiles.toList()
                batchFiles.clear()
                val startedAt = batchStartedAt
                batchStartedAt = 0L
                val failed = batchFailed
                batchFailed = 0
                Triple(files, startedAt, failed)
            }
            val (files, startedAt, failed) = snapshot
            if (files.isEmpty()) return@launch

            val notificationManager = context.getSystemService(
                android.app.NotificationManager::class.java
            )
            if (notificationManager?.areNotificationsEnabled() != true) return@launch
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                Timber.tag(TAG).d("POST_NOTIFICATIONS not granted, skip completion notification")
                return@launch
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_ALBUM)
                putExtra(EXTRA_OPEN_GALLERY_LOCAL, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openPending = PendingIntent.getActivity(
                context, REQ_CODE_VIEW, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = if (files.size == 1) {
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = getMimeType(files.first().fileName)
                    putExtra(Intent.EXTRA_STREAM, Uri.parse(files.first().path))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val sharePending = PendingIntent.getActivity(
                    context, REQ_CODE_SHARE,
                    Intent.createChooser(shareIntent, "分享照片"),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                NotificationCompat.Builder(context, NLinkApp.CHANNEL_TRANSFER)
                    .setSmallIcon(R.drawable.ic_download)
                    .setContentTitle(context.getString(R.string.notification_transfer_done_single_title))
                    .setContentText(files.first().fileName)
                    .setContentIntent(openPending)
                    .addAction(0, context.getString(R.string.notification_transfer_action_view), openPending)
                    .addAction(0, context.getString(R.string.notification_transfer_action_share), sharePending)
            } else {
                val totalBytes = files.sumOf { it.sizeBytes }
                val elapsedSec = ((System.currentTimeMillis() - startedAt) / 1000).coerceAtLeast(1)
                val speedMb = totalBytes / 1024.0 / 1024.0 / elapsedSec
                val summary = buildString {
                    append(files.size).append(" 张 · ")
                        .append(formatBytes(totalBytes))
                    append(" · ").append(String.format(Locale.US, "%.1f", speedMb)).append(" MB/s")
                    if (failed > 0) append(" · ").append(failed).append(" 张失败")
                }
                NotificationCompat.Builder(context, NLinkApp.CHANNEL_TRANSFER)
                    .setSmallIcon(R.drawable.ic_download)
                    .setContentTitle(context.getString(R.string.notification_transfer_done_batch_title))
                    .setContentText(summary)
                    .setContentIntent(openPending)
                    .addAction(
                        0,
                        context.getString(R.string.notification_transfer_action_view),
                        openPending
                    )
            }
            builder.setAutoCancel(true)
            notificationManager.notify(NOTIFY_TRANSFER_DONE, builder.build())
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024 * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024)
        else -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }

    /**
     * 按设置「下载画质」预处理待保存文件：
     * 压缩模式仅对 JPG 重编码（长边 ≤ 3200、质量 90），RAW 与其它格式原样保存。
     */
    private fun prepareFileToSave(source: File, file: CameraFile): File {
        if (settings.downloadQuality != AppSettings.QUALITY_COMPRESSED ||
            file.format != CameraFileFormat.JPEG
        ) {
            return source
        }
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(source.absolutePath, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) > COMPRESS_MAX_EDGE) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = BitmapFactory.decodeFile(source.absolutePath, opts)
                ?: return source
            val target = File(source.parentFile, source.nameWithoutExtension + "_compressed.jpg")
            target.outputStream().use { out ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, COMPRESS_JPEG_QUALITY, out)
            }
            bitmap.recycle()
            if (target.length() > 0) target else source
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "JPEG re-encode failed, saving original")
            source
        }
    }

    private sealed class SaveOutcome {
        data class Saved(val path: String) : SaveOutcome()
        data class Failed(val reason: String) : SaveOutcome()
    }

    /**
     * 将下载完成的临时文件保存到 MediaStore（Android Scoped Storage）。
     *
     * 集合必须按类型/目录分流：视频 MIME 插进 Images 集合会被 MediaProvider 拒绝，
     * 而 Download 目录对 Images/Video 都不是合法主目录。此前后者统一写 Images，
     * 于是视频（以及设置成 Download 目录时的照片）会落不进相册，却被统一报成
     * 「存储空间不足或无写入权限」。
     */
    private fun saveFileToMediaStore(
        file: File,
        fileName: String,
        format: CameraFileFormat
    ): SaveOutcome {
        val relativePath = if (settings.savePath == AppSettings.SAVE_PATH_DOWNLOAD) {
            Environment.DIRECTORY_DOWNLOADS + "/N-Link"
        } else {
            Environment.DIRECTORY_DCIM + "/N-Link"
        }
        val toDownloadDir = settings.savePath == AppSettings.SAVE_PATH_DOWNLOAD
        val isVideo = format == CameraFileFormat.VIDEO ||
            fileName.endsWith(".MOV", ignoreCase = true) ||
            fileName.endsWith(".MP4", ignoreCase = true)
        val (collectionUri, collectionName) = when {
            toDownloadDir -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to "downloads"
            isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video"
            else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "images"
        }

        // 硬空间校验：剩余空间连文件本身都放不下时，insert/写入必然失败。
        // 提前给出可核对数字，避免把 MediaProvider 的任意异常都报成"空间不足"。
        val freeBytes = runCatching {
            android.os.StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
        }.getOrNull()
        if (freeBytes != null && file.length() > 0 && freeBytes < file.length()) {
            return SaveOutcome.Failed(
                "保存失败：存储空间不足（剩余 ${formatBytes(freeBytes)}，需要 ${formatBytes(file.length())}）"
            )
        }

        val resolver = context.contentResolver
        // 插入后写入失败要删掉半成品，免得相册里留一条 0 字节的条目
        var inserted: Uri? = null
        return try {
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, getMimeType(fileName))
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val uri = resolver.insert(collectionUri, contentValues)
                ?: return SaveOutcome.Failed("保存失败：相册不接受该文件（${getMimeType(fileName)}）")
            inserted = uri

            val output = resolver.openOutputStream(uri)
            if (output == null) {
                resolver.delete(uri, null, null)
                return SaveOutcome.Failed("保存失败：无法打开相册写入流")
            }
            output.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            }

            contentValues.clear()
            contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, contentValues, null, null)

            // B5/O3：补一次媒体库扫描。
            // MediaStore.insert + IS_PENDING=0 只保证文件进了媒体库，部分机型/相册 App
            // （Google 相册等）要等下一次全盘扫描才出现，表现为「App 里已下载，系统相册
            // 要手动刷新才看得到」。这里主动通知一次，让新照片即时可见。
            notifyMediaScanner(uri, relativePath, fileName)

            Timber.tag(TAG).i("Saved to MediaStore(%s): %s", collectionName, fileName)
            SaveOutcome.Saved(uri.toString())
        } catch (e: SecurityException) {
            Timber.tag(TAG).e(e, "No permission to save to MediaStore")
            inserted?.let { runCatching { resolver.delete(it, null, null) } }
            SaveOutcome.Failed("保存失败：没有相册写入权限")
        } catch (e: java.io.IOException) {
            Timber.tag(TAG).e(e, "Failed to write MediaStore")
            inserted?.let { runCatching { resolver.delete(it, null, null) } }
            SaveOutcome.Failed("保存失败：写入相册中断（${e.message ?: "IO 错误"}）")
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to save to MediaStore")
            inserted?.let { runCatching { resolver.delete(it, null, null) } }
            SaveOutcome.Failed("保存失败：${e.message ?: "未知错误"}")
        }
    }

    /**
     * B5/O3：通知系统媒体库扫描刚落盘的文件。
     *
     * 双保险：① 能拼出真实路径就走 [MediaScannerConnection.scanFile]（最可靠）；
     * ② 拿不到路径时退化为 `ACTION_MEDIA_SCANNER_SCAN_FILE` 广播携带 Uri。
     * 扫描失败不影响下载结果，只记警告。
     */
    private fun notifyMediaScanner(uri: Uri, relativePath: String, fileName: String) {
        try {
            // relativePath 形如 "DCIM/N-Link" 或 "Download/N-Link"
            val top = relativePath.substringBefore("/")
            val sub = relativePath.substringAfter("/", "")
            val dir = if (sub.isEmpty()) {
                Environment.getExternalStoragePublicDirectory(top)
            } else {
                File(Environment.getExternalStoragePublicDirectory(top), sub)
            }
            val realFile = File(dir, fileName)
            if (realFile.exists()) {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(realFile.absolutePath),
                    arrayOf(getMimeType(fileName)),
                    null
                )
                Timber.tag(TAG).i("MediaScanner requested: ${realFile.absolutePath}")
            } else {
                @Suppress("DEPRECATION")
                context.sendBroadcast(
                    Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, uri)
                )
                Timber.tag(TAG).i("MediaScanner broadcast fallback: $uri")
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to notify media scanner")
        }
    }

    private fun getMimeType(fileName: String): String {
        return when {
            fileName.endsWith(".JPG", ignoreCase = true) -> "image/jpeg"
            fileName.endsWith(".NEF", ignoreCase = true) -> "image/x-nikon-nef"
            fileName.endsWith(".PNG", ignoreCase = true) -> "image/png"
            fileName.endsWith(".MOV", ignoreCase = true) -> "video/quicktime"
            fileName.endsWith(".MP4", ignoreCase = true) -> "video/mp4"
            else -> "application/octet-stream"
        }
    }
}

/** 相机照片 EXIF 里的镜头信息（LensMake 可为空，LensModel 一般总有） */
data class CameraLensExif(
    val make: String?,
    val model: String?
)

/**
 * 相机文件信息
 */
data class CameraFile(
    val handle: Int,
    val fileName: String,
    val size: Long,
    val formatCode: Int,
    val storageId: Int,
    val format: CameraFileFormat = CameraFileFormat.OTHER,
    /**
     * 拍摄时间（epoch millis）；null 表示无法获取。
     *
     * 来源与优先级：
     * - 相机侧：PTP ObjectInfo 的 DateCreated（相机写入的拍摄时间），缺失回退 DateModified
     * - 本地侧：MediaStore 的 DATE_TAKEN（系统索引时已从 EXIF 提取），缺失回退 DATE_MODIFIED
     *
     * 为 null 的文件在排序时统一排在「有时间数据」的文件之后，不参与时间比较。
     */
    val captureTimeMillis: Long? = null,
    /**
     * 机内保护状态原值（PTP ProtectionStatus，u16）；**null = 机身未报告这一项**，
     * 不等于「未保护」。FR-16 的筛选必须把这两种情况分开，否则批量属性路径
     * 一旦不含保护列，「只传已保护的」会静默筛出空列表，看着像"你没保护过任何一张"。
     *
     * 两条来源：逐张 `0x1008 GetObjectInfo` 的结构里必有此字段；
     * 批量 `0x9805 GetObjectPropList` 则随机型返回的属性集而定。
     */
    val protectionStatus: Int? = null,
    /**
     * 这一次拍摄的另一张（JPG）句柄；null 表示没有配对的 JPG，或相册未开启成对显示。
     *
     * 只用于两件事：格子上多打一个「+JPG」角标、入队时把该下的一张找回来。
     * **界面上这一格的"已下载"仍然只看 RAW 自己**——否则会出现"传了 JPG 就显示
     * NEF 也传了"，那是假信息（FR-17 验收②）。
     */
    val pairedJpegHandle: Int? = null,

    /**
     * 机内评级原值（星级，0~5）；**null = 机身未报告这一项**（不等于"未评级"）。
     *
     * v2.6.4：与 [protectionStatus] 同一套约定 —— 批量属性路径（0x9805）返回哪些列
     * 随机型而定，一旦某机型不带评级列，把 null 当 0 会让「只显示已筛选的」筛出空列表，
     * 用户看到的是"我明明给照片打过星"。
     *
     * 现实约束（如实记录）：尼康机内评级主要写在**文件自身的元数据**里，
     * 通过 PTP 暴露该属性的机型/固件有限。所以这个字段绝大多数情况为 null，
     * 此时"已筛选"等价于"已保护"——这一点在筛选文档与 UI 文案里都写明了，不含糊。
     */
    val rating: Int? = null,
)

/**
 * 相机文件格式分类。传输页只展示照片（JPEG/RAW），视频与其他文件不进列表。
 */
enum class CameraFileFormat {
    JPEG,
    RAW,
    VIDEO,
    OTHER
}

val CameraFile.isPhoto: Boolean
    get() = format == CameraFileFormat.JPEG || format == CameraFileFormat.RAW

internal fun classifyFormat(formatCode: Int, fileName: String): CameraFileFormat {
    val upperName = fileName.uppercase()
    return when {
        formatCode == 0x3801 || formatCode == 0x3808 || formatCode == 0x380B ||
                upperName.endsWith(".JPG") || upperName.endsWith(".JPEG") -> CameraFileFormat.JPEG
        formatCode == 0xB103 ||
                upperName.endsWith(".NEF") || upperName.endsWith(".NRW") ||
                upperName.endsWith(".ARW") || upperName.endsWith(".CR2") ||
                upperName.endsWith(".DNG") -> CameraFileFormat.RAW
        formatCode in VIDEO_FORMAT_CODES ||
                upperName.endsWith(".MOV") || upperName.endsWith(".MP4") ||
                upperName.endsWith(".AVI") -> CameraFileFormat.VIDEO
        else -> CameraFileFormat.OTHER
    }
}

private val VIDEO_FORMAT_CODES = setOf(0x300A, 0x300B, 0x300D, 0xB104, 0xB982, 0xB980)

/**
 * 传输任务
 */
data class TransferTask(
    val file: CameraFile,
    var status: TransferTaskStatus,
    var tempFile: File? = null,
    /** 最近一次失败的原因（队列页展示用）；重新排队时清空。 */
    var failReason: String? = null
)

enum class TransferTaskStatus {
    PENDING, DOWNLOADING, COMPLETED, FAILED, CANCELLED
}

/**
 * 传输状态
 */
sealed class TransferState {
    data object Idle : TransferState()
    data class Downloading(val file: CameraFile, val received: Long, val total: Long) : TransferState()
    data object Paused : TransferState()
    data class Completed(val file: CameraFile) : TransferState()
}

/**
 * 传输结果
 */
sealed class TransferResult {
    data class Success(val path: String) : TransferResult()
    data class Failed(val reason: String) : TransferResult()
    data object Cancelled : TransferResult()
}

/**
 * 单个文件的下载进度（预览页按 handle 订阅，对应 [TransferManager.observeDownloadProgress]）。
 */
sealed class DownloadProgress {
    /** 不在队列中，也未下载过 → 显示「下载」按钮态 */
    data object NotQueued : DownloadProgress()
    /** 已入队，等待下载 */
    data object Queued : DownloadProgress()
    /** 下载中（received/total 字节） */
    data class Downloading(val received: Long, val total: Long) : DownloadProgress()
    /** 已完成（本地路径） */
    data class Completed(val localPath: String) : DownloadProgress()
    /** 下载失败 */
    data class Failed(val reason: String) : DownloadProgress()
}

/** 进度归约中间态：纯内存判定，不含 DB 查询 */
private sealed class ProgressPhase {
    data class Downloading(val received: Long, val total: Long) : ProgressPhase()
    data object Queued : ProgressPhase()
    data object Failed : ProgressPhase()
    data object Done : ProgressPhase()
    data object Absent : ProgressPhase()
}

/**
 * 相机传输通道抽象：USB 有线优先，WiFi PTP 兜底。
 */
private interface CameraTransport {
    val isConnected: Boolean
    suspend fun storageIds(): List<Int>
    suspend fun objectHandles(storageId: Int): List<Int>
    suspend fun objectInfo(handle: Int): ByteArray?
    /**
     * MTP 批量元数据（0x9805 GetObjectPropList）：一次往返取回全部对象的属性。
     * 返回 null 表示该通道/机身不支持，调用方回退到逐个 [objectInfo]。
     */
    suspend fun objectPropList(): List<MtpObjectProps>?
    suspend fun getObject(
        handle: Int,
        onProgress: ((Long, Long) -> Unit)? = null,
        sink: OutputStream? = null
    ): ByteArray?
    suspend fun thumbnail(handle: Int): ByteArray?
    suspend fun largeThumbnail(handle: Int): ByteArray?
    suspend fun partialObject(
        handle: Int,
        offset: Int,
        size: Int,
        sink: OutputStream? = null
    ): ByteArray?

    /**
     * FR-80：64 位偏移分段（0x9431 GetPartialObjectEx）。
     * 返回 null 表示该通道不提供或不支持 → 调用方回退 32 位 [partialObject]。
     * 默认实现返回 null，避免每条通道都要写一遍占位。
     */
    suspend fun partialObjectEx(
        handle: Int,
        offset: Long,
        size: Int,
        sink: OutputStream? = null
    ): ByteArray? = null

    /** FR-80：该通道是否已确认支持 64 位偏移分段（会话内据此选路径）。 */
    val supportsPartialEx: Boolean get() = false
    suspend fun deleteObject(handle: Int): Boolean
    /** 整段传输标记：WiFi PTP 下放宽命令超时并豁免心跳/event 静默判死；USB/AP no-op。 */
    fun setBulkTransferActive(active: Boolean)
}

private class PtpTransport(
    private val ptp: PtpSessionManager
) : CameraTransport {
    override val isConnected: Boolean get() = ptp.isConnected()
    override suspend fun storageIds(): List<Int> = ptp.getStorageIds()
    override suspend fun objectHandles(storageId: Int): List<Int> =
        ptp.getObjectHandles(storageId)
    override suspend fun objectInfo(handle: Int): ByteArray? = ptp.getObjectInfo(handle)
    override suspend fun objectPropList(): List<MtpObjectProps>? = runCatching {
        val result = ptp.sendCommandWithData(
            PtpConstants.OP_MTP_GET_OBJECT_PROP_LIST, listOf(-1, 0, -1, 0, -1)
        )
        val data = (result as? PtpDataResult.Success)?.data ?: return null
        MtpObjectPropListParser.parse(data)
    }.getOrNull()
    override suspend fun getObject(handle: Int, onProgress: ((Long, Long) -> Unit)?, sink: OutputStream?): ByteArray? =
        ptp.getObject(handle, onProgress, sink)
    override suspend fun thumbnail(handle: Int): ByteArray? = ptp.getThumbnail(handle)
    override suspend fun largeThumbnail(handle: Int): ByteArray? = ptp.getLargeThumbnail(handle)
    override suspend fun partialObject(handle: Int, offset: Int, size: Int, sink: OutputStream?): ByteArray? =
        ptp.getPartialObject(handle, offset, size, sink)

    /** FR-80：复用 PtpSessionManager 已有的 0x9431 实现（不新增协议调用，只换入口）。 */
    override suspend fun partialObjectEx(
        handle: Int,
        offset: Long,
        size: Int,
        sink: OutputStream?
    ): ByteArray? = ptp.getPartialObjectEx(handle, offset, size, sink)

    override val supportsPartialEx: Boolean
        get() = ptp.lastSupportedOperations?.contains(PtpConstants.OP_NIKON_GET_PARTIAL_OBJECT_EX) == true ||
            ptp.isStaSession

    override suspend fun deleteObject(handle: Int): Boolean = ptp.deleteObject(handle)
    override fun setBulkTransferActive(active: Boolean) = ptp.setBulkTransferActive(active)
}

private class UsbTransport(
    private val usb: UsbPtpManager
) : CameraTransport {
    override val isConnected: Boolean get() = usb.isConnected()
    override suspend fun storageIds(): List<Int> = usb.getStorageIds()
    override suspend fun objectHandles(storageId: Int): List<Int> =
        usb.getObjectHandles(storageId)
    override suspend fun objectInfo(handle: Int): ByteArray? = usb.getObjectInfo(handle)
    override suspend fun objectPropList(): List<MtpObjectProps>? = usb.getObjectPropList()
    // USB 事务层流式重组：sink 直接吃数据阶段字节流，内存 O(64KB)
    override suspend fun getObject(handle: Int, onProgress: ((Long, Long) -> Unit)?, sink: OutputStream?): ByteArray? =
        usb.getObject(handle, onProgress, sink)
    override suspend fun thumbnail(handle: Int): ByteArray? = usb.getThumbnail(handle)
    override suspend fun largeThumbnail(handle: Int): ByteArray? = usb.getLargeThumbnail(handle)
    override suspend fun partialObject(handle: Int, offset: Int, size: Int, sink: OutputStream?): ByteArray? =
        usb.getPartialObject(handle, offset, size, sink)
    override suspend fun deleteObject(handle: Int): Boolean = usb.deleteObject(handle)
    override fun setBulkTransferActive(active: Boolean) = Unit
}

/**
 * AP 直连通道（工作树连接方案会话）。读取语义与 [PtpTransport] 对齐：
 * 批量元数据（0x9805）不走该通道，返回 null 由上层回退逐条读取 ObjectInfo。
 */
private class ApTransport(
    private val ap: com.nikonlink.app.device.ap.ApConnectionService
) : CameraTransport {
    override val isConnected: Boolean get() = ap.isConnected()

    override suspend fun storageIds(): List<Int> =
        ap.session()?.listStorages()?.map { it.storageId } ?: emptyList()

    override suspend fun objectHandles(storageId: Int): List<Int> =
        ap.session()?.listObjectHandles(storageId, 0)?.map { it.toInt() } ?: emptyList()

    override suspend fun objectInfo(handle: Int): ByteArray? =
        ap.bridge()?.rawTransact(PtpConstants.OP_GET_OBJECT_INFO, listOf(handle))
            ?.takeIf { it.isOk }?.dataIn?.takeIf { it.isNotEmpty() }

    override suspend fun objectPropList(): List<MtpObjectProps>? = null

    override suspend fun getObject(
        handle: Int,
        onProgress: ((Long, Long) -> Unit)?,
        sink: OutputStream?
    ): ByteArray? {
        if (sink != null) {
            // AP 引擎自带整对象流式下载（GetObject）：数据包直接写 sink，
            // 不在内存里攒 ByteArrayOutputStream，也不按 4MB 反复发分段命令。
            // 失败返回 null，上层会回退到分段续传。
            val bridge = ap.bridge() ?: return null
            val ok = bridge.download(handle.toLong(), sink) { received, total ->
                onProgress?.invoke(received, total)
            }
            return if (ok) ByteArray(0) else null
        }
        val session = ap.session() ?: return null
        val out = java.io.ByteArrayOutputStream()
        var received = 0L
        session.readObject(handle.toLong(), 0L) { chunk ->
            received += chunk.size
            out.write(chunk)
            onProgress?.invoke(received, 0L)
        }
        return out.toByteArray()
    }

    override suspend fun thumbnail(handle: Int): ByteArray? =
        ap.session()?.getThumbnail(handle.toLong())?.takeIf { it.isNotEmpty() }

    override suspend fun largeThumbnail(handle: Int): ByteArray? =
        ap.bridge()?.rawTransact(PtpConstants.OP_NIKON_GET_LARGE_THUMB, listOf(handle))
            ?.takeIf { it.isOk }?.dataIn?.takeIf { it.isNotEmpty() }

    override suspend fun partialObject(
        handle: Int,
        offset: Int,
        size: Int,
        sink: OutputStream?
    ): ByteArray? {
        val session = ap.session() ?: return null
        val data = session.readRange(handle.toLong(), offset.toLong(), size)
        if (sink != null && data.isNotEmpty()) sink.write(data)
        return data
    }

    override suspend fun deleteObject(handle: Int): Boolean {
        val session = ap.session() ?: return false
        return runCatching {
            session.deleteObject(handle.toLong())
            true
        }.getOrDefault(false)
    }

    override fun setBulkTransferActive(active: Boolean) = Unit
}
