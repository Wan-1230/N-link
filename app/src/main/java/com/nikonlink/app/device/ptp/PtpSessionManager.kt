package com.nikonlink.app.device.ptp

import android.net.Network
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import com.nikonlink.app.device.model.CameraModelCatalog
import com.nikonlink.app.shared.common.AppEventLogger
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * PTP/IP 会话管理器
 *
 * PRD 4.1: 基于 ISO 15740 标准，实现命令请求（Command）、数据流（Data）、事件通知（Event）三通道
 * PRD 5.1: 照片传输速率 > 10MB/s (WiFi 5GHz)
 */
@Singleton
class PtpSessionManager @Inject constructor(
    private val identityStore: PtpClientIdentity,
    private val eventLogger: AppEventLogger,
    private val connFlags: com.nikonlink.app.device.connect.ConnFlags,
    private val funnel: com.nikonlink.app.device.connect.ConnFunnel
) {

    companion object {
        private const val TAG = "PtpSession"
        /**
         * TCP 连接超时（实机标定值 → 30_000ms）。
         * 原来 10s 在弱信号 / 相机刚上电时容易过早放弃——相机侧 WiFi 模块
         * 完成 DHCP 到 PTP 服务就绪本身就可能超过 10 秒。
         */
        private const val CONNECT_TIMEOUT_MS = 30000

        /**
         * FR-34③：没有 Network 句柄（默认路由 lane）时的连接超时。
         *
         * 30s 的原始依据（机身官方应用 对齐）是"相机 WiFi 模块从 DHCP 到 PTP 就绪
         * 可能超过 10s"，而那发生在**绑网 lane**；默认路由 lane 上的 30s 只可能是
         * 蜂窝黑洞 —— 真机 R5 三条 30s 级超时 ≈73s 全从 /10.115.218.201 打出，
         * 没有一条换来过任何响应。全程 6000ms（其日志「after 6000ms」）。
         * 取 8s：给热点拓扑（内核路由通、CM 无句柄，RC-6 的正路）留足余量，
         * 把蜂窝空转砍掉 73%。绑网 lane 保持 30s 不动（FR-22 的慢成功都在那边）。
         */
        private const val UNBOUND_LANE_CONNECT_TIMEOUT_MS = 8000

        /**
         * 连接重试次数（实机标定值 = 5）：
         * 相机 WiFi 关联成功后，15740 端口不是立刻 listen 的，此时 connect 会
         * 立即返回 ECONNREFUSED（**不是超时**）。官方靠重试扛过这个就绪窗口，
         * 我们原来一次失败就整条链路失败——这是 STA 首连成功率低的直接原因。
         */
        private const val CONNECT_RETRY_MAX = 5

        /** 重试间隔，官方为 300ms（ConnectWifiAction 静态字段 m=0x12c）。 */
        private const val CONNECT_RETRY_INTERVAL_MS = 300L
        // 非配对模式读超时降至 15s：断链/半开连接能更快被识别，交给上层快速恢复
        private const val READ_TIMEOUT_MS = 15000
        private const val PAIRING_TIMEOUT_MS = 60000L
        /**
         * 心跳间隔。原 15s 偏慢：相机侧空闲约 3.5 分钟会主动断链，
         * 而手机侧一旦出现半开连接（路由器删 NAT 会话 / 手机切网 / 息屏），
         * 15s 一轮 + 60s 判死意味着最长 75s 才恢复，监看早就黑屏了。
         * 现在 8s 一轮，配合 [MAX_MISSED_BEATS] 把判死窗口压到 30s 出头。
         */
        private const val KEEP_ALIVE_INTERVAL_MS = 8000L
        /**
         * 发出 Ping 后等待相机应答的宽限时间。
         * 注意判据是"event 通道有无入站活动"而不是"有没有收到 Pong"——
         * 部分机身只主动发 ProbeRequest 而不回 Pong，只看 Pong 会误杀。
         */
        private const val PONG_GRACE_MS = 2500L
        /** 连续多少个心跳周期内 event 通道毫无动静即判定链路死亡 */
        private const val MAX_MISSED_BEATS = 3
        /** event 通道最长静默时间（兜底，原为 60s） */
        private const val NO_ACTIVITY_TIMEOUT_MS = 30000L
        /**
         * 事件通道读超时。原来设成 0（无限阻塞）是断连恢复慢的直接原因：
         * 半开连接下 `read` 永不返回，事件协程既退出不了也感知不到对端消失，
         * 只能等心跳兜底。给它一个大于判死窗口的超时，让读线程自己也能醒来。
         */
        private const val EVENT_READ_TIMEOUT_MS = 45000
        private const val EVENT_PING_TIMEOUT_MS = 1500

        /** 命令通道常规读超时（会话建立后由 15s 降至 10s）。 */
        private const val COMMAND_SO_TIMEOUT_MS = 10000

        /**
         * 批量/大文件传输期间命令通道读超时。
         *
         * 4MB 分块在 2.4GHz 或弱信号下可能超过 10s，整份 GetObject 的首包等待更久；
         * 10s 档会在数据仍然正常流动时把命令读判失败，表现为大视频传到一半中断。
         * 传输结束还原 [COMMAND_SO_TIMEOUT_MS]，不影响空闲会话的断链检测速度。
         */
        private const val BULK_TRANSFER_SO_TIMEOUT_MS = 60000
    }

    private var commandSocket: Socket? = null
    private var eventSocket: Socket? = null
    private var commandOutput: java.io.OutputStream? = null
    private var commandInput: java.io.InputStream? = null
    private var eventOutput: java.io.OutputStream? = null
    private var eventInput: java.io.InputStream? = null
    /** 建链代际。新一轮连接开始或会话关闭时递增，旧轮次不得安装新 socket。 */
    private val connectionAttempt = AtomicInteger(0)
    private val socketStateLock = Any()
    private val connectingSockets = mutableMapOf<Int, MutableSet<Socket>>()

    private val transactionId = AtomicInteger(0)
    private val commandMutex = Mutex()
    private var sessionId: Int = 0
    private var scope: CoroutineScope? = null
    private var keepAliveJob: Job? = null
    private var eventListenerJob: Job? = null
    private val clientGuid = identityStore.clientGuid
    private val clientName = identityStore.clientName

    private val _sessionState = MutableStateFlow(PtpSessionState.DISCONNECTED)
    val sessionState: StateFlow<PtpSessionState> = _sessionState.asStateFlow()

    private val _events = MutableSharedFlow<PtpEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<PtpEvent> = _events.asSharedFlow()

    /**
     * 最近一次握手被相机拒绝（InitFail）的原因码；连接成功或尚无失败时为 null。
     * 用途：STA 模式下相机只接受「已注册主机」的握手，reason 非空即说明
     * 需要在 AP 模式下先做一次主机注册 —— UI 据此把注册按钮切成强调色。
     */
    private val _lastInitFailReason = MutableStateFlow<Int?>(null)
    val lastInitFailReason: StateFlow<Int?> = _lastInitFailReason.asStateFlow()

    /**
     * 最近一次 `GetDeviceInfo` 里相机声明的支持的 Operation 集合（v2.6.3 R2）。
     *
     * `null` = 没取到 / 解析失败。**约定：null 一律当"不知道"，调用方不得据此拦截** ——
     * 解析器有问题时宁可按旧路径盲发一次，也不能把本来能成的注册挡在门外。
     */
    @Volatile
    var lastSupportedOperations: Set<Int>? = null
        private set

    /**
     * 当前会话是否经 STA（相机连路由器/手机热点）建立。STA 下尼康固件对常规对象命令
     * 加访问锁（0x1008/0x100A/0x101B/0x9805 回 0x200F），相册据此改走私有直读命令。
     */
    @Volatile
    var isStaSession: Boolean = false
        private set

    /** 每次会话建立成功 +1；相册直读的探测结论按它失效（换会话 = 重新探测）。 */
    @Volatile
    var connectGeneration: Int = 0
        private set

    /**
     * STA 下分段读已切到 0x9431（标准 0x101B 被 0x200F 锁）。粘滞到会话结束，
     * 免得每个分块都先吃一次拒绝。
     */
    @Volatile
    private var partialExSticky = false

    /**
     * 最近一次 `GetDeviceInfo` 里机身自报的 `Model` 原文（FR-36，如 `NIKON Z 50II`）。
     *
     * 设备页的「相机全称」优先用它：这次 GetDeviceInfo 在 OpenSession 之前就要发了，
     * 比参数轮询（`CameraParameterManager.readFirmwareAndModel`）早一整轮，
     * 连上瞬间就有名字，不用等「不显示」的那几秒。
     * `null` = 没取到或解析失败 —— 调用方回落下一个来源，不猜。
     */
    @Volatile
    var lastDeviceModel: String? = null
        private set

    /** 本次连接是否卡在「相机不回 InitEventAck」上（FR-02：让上层能给出区分性的原因码）。 */
    @Volatile
    var lastEventAckTimedOut = false

    /**
     * 最近一次数据相位命令的机身拒绝码（成功时清零）。专项 v1 §8.4 G2。
     *
     * 为什么要它：`TransferManager` 的存储阶段把 `storageIds()` / `objectHandles()`
     * 的结果一律 `getOrNull().orEmpty()` 掉了，于是「卡不在位（0x2013 存储不可用）」
     * 「卡是空的」「读超时」三种成因在 UI 上长成同一句话。2026-10-12 群友那份日志里
     * 0x1005 与 0x1007 报的正是 0x2013，而微软的 MTP 错误代码表明确写着这个码
     * **不用于表示存储繁忙** —— 重试等不来结果，只有查卡有用。
     *
     * 语义是"最后一次"，页内并发（Semaphore 4）下以最后写入者为准：
     * 它是诊断线索，不参与任何判定分支的正确性，因此不加锁。
     * 只在 WiFi(PTP/IP) 通道写；USB 通道另有 UsbPtpManager，本轮未接。
     */
    @Volatile
    var lastDataRejectCode: Int = 0
        private set

    /**
     * 最近一次 connect() 失败时**正处在**的阶段（FR-31②）：
     * `socket` / `init` / `init_event` / `opensession`，连接成功置 null。
     *
     * 实现是"进度标记"：connect() 随阶段推进更新它，异常/失败返回时标记自然停在
     * 出事的那一段 —— 调用方无需解析异常文案就能区分「event 通道被冷启动 reset」
     * （相机 PTP/IP 事件服务还没就绪，秒级恢复，值得拉长退避再试）与其它失败。
     * 2026-10-02 AP 日志同源现象：INIT_EVENT Connection reset 后 delay=7000ms 重试即中。
     */
    @Volatile
    var lastFailPhase: String? = null
        private set

    fun start(scope: CoroutineScope) {
        this.scope = scope
    }

    fun stop() {
        keepAliveJob?.cancel()
        eventListenerJob?.cancel()
        closeSession()
        scope = null
    }

    /**
     * 根据网络类型创建 Socket。STA 模式下传入 WiFi Network，
     * 让 Socket 显式绑定到 WiFi 网络，避免进程默认路由被蜂窝网抢走。
     */
    private fun createSocket(network: Network?): Socket =
        if (network != null) network.socketFactory.createSocket() else Socket()

    /**
     * 建立 TCP 连接，失败按官方策略重试。
     *
     * 实机机身官方应用与实测得到的连接语义：
     * - 连接超时 30s（[CONNECT_TIMEOUT_MS]）
     * - 失败最多重试 5 次，每次间隔 300ms
     * - **[java.net.SocketTimeoutException] 不重试**：超时说明对端根本不可达
     *   （IP 不对 / 不在同一网段 / 被 AP 隔离），再试 5 次只是白等 2.5 分钟；
     *   而 ECONNREFUSED 这类 IOException 说明主机在、只是服务没起来，值得等。
     *
     * 每次重试都必须**重建 Socket**：`Socket` 是一次性的，connect 失败后
     * 对同一实例再 connect 会抛 "already connected"/"socket closed"。
     *
     * @param configure 在 connect 之前施加的 socket 选项。tcpNoDelay 与
     *   receiveBufferSize 必须在连接前设置才对 TCP 窗口协商生效。
     */
    /**
     * 建立一条 TCP socket，失败按官方策略重试。
     *
     * FR-18a：每一次失败现在都进**导出日志**（`socket_try` 行），不再只进 Timber。
     * 这是此前排查连接问题时最大的一块盲区：导出物里只有
     * `connect phase=socket` 和 `conn_stage TCP` 两个点，中间发生了什么一行都没有，
     * 于是"1.3 秒秒失败"到底是 ECONNREFUSED（相机在、端口没起）还是
     * EHOSTUNREACH（本机根本不通向那个网段）**答不出来** ——
     * 而这两者的处置完全相反：前者该等、该重试，后者重试一万次也不会好。
     * 用户机器上实测到的 84.75s / 97.74s 建链（自测机同一段是 0.012s）
     * 同样只能干看着，分不清是 5 次合法重试叠加还是单次 connect 超了 30s 没返回。
     *
     * 音量控制：只记**失败**与"重试后才成功"，第一次就成功的不打（`eventLogger`
     * 每次调用都是一次带全局锁的同步落盘，日志环只有 3×512KB）。
     *
     * @param label 区分 command / event 两条通道，便于看出是不是只有某一条被拒
     */
    private suspend fun connectSocketWithRetry(
        attemptId: Int,
        network: Network?,
        host: String,
        port: Int,
        label: String,
        /**
         * FR-38：AP 轮次的显式覆盖（6000ms 快失败档）。0 = 按 lane 判定取默认值。
         * 注意必须排在 `configure` 之前 —— Kotlin 尾随 lambda 绑定最后一个形参。
         */
        timeoutOverrideMs: Int = 0,
        configure: Socket.() -> Unit
    ): Socket {
        // FR-34③：默认路由 lane（network=null）用短超时，绑网 lane 保持 30s。
        val timeoutMs = when {
            timeoutOverrideMs > 0 -> timeoutOverrideMs
            network == null &&
                connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.STA_LANE_TIMEOUT) ->
                UNBOUND_LANE_CONNECT_TIMEOUT_MS
            else -> CONNECT_TIMEOUT_MS
        }
        var attempt = 0
        while (true) {
            val startedAt = System.currentTimeMillis()
            val socket = createSocket(network)
            var registered = false
            var connected = false
            try {
                if (!registerConnectingSocket(attemptId, socket)) {
                    throw StaleConnectAttemptException()
                }
                registered = true
                socket.configure()
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                if (!isCurrentConnectAttempt(attemptId)) {
                    throw StaleConnectAttemptException()
                }
                connected = true
                if (attempt > 0) {
                    Timber.tag(TAG).i("connect ok after $attempt retries -> $host:$port")
                    eventLogger.event(
                        "socket_try", "lane" to label, "ok" to true, "n" to attempt + 1,
                        "ms" to System.currentTimeMillis() - startedAt, "host" to host
                    )
                }
                return socket
            } catch (e: CancellationException) {
                throw e
            } catch (e: java.net.SocketTimeoutException) {
                if (!isCurrentConnectAttempt(attemptId)) throw StaleConnectAttemptException()
                runCatching { socket.close() }
                Timber.tag(TAG).w("connect timeout (no retry) -> $host:$port")
                eventLogger.event(
                    "socket_try", "lane" to label, "ok" to false, "n" to attempt + 1,
                    "err" to "TIMEOUT", "ms" to System.currentTimeMillis() - startedAt,
                    "msg" to e.message, "host" to host, "retry" to false
                )
                throw e
            } catch (e: java.io.IOException) {
                if (!isCurrentConnectAttempt(attemptId)) throw StaleConnectAttemptException()
                runCatching { socket.close() }
                attempt++
                val willRetry = attempt < CONNECT_RETRY_MAX
                if (!willRetry) {
                    Timber.tag(TAG).w("connect failed after $attempt attempts: ${e.message}")
                } else {
                    Timber.tag(TAG).i("retry connect [$attempt/$CONNECT_RETRY_MAX]: ${e.message}")
                }
                eventLogger.event(
                    "socket_try", "lane" to label, "ok" to false, "n" to attempt,
                    "err" to e.javaClass.simpleName, "ms" to System.currentTimeMillis() - startedAt,
                    "msg" to e.message, "host" to host, "retry" to willRetry
                )
                if (!willRetry) throw e
                delay(CONNECT_RETRY_INTERVAL_MS)
            } finally {
                if (registered) unregisterConnectingSocket(attemptId, socket)
                if (!connected) runCatching { socket.close() }
            }
        }
    }

    private fun isCurrentConnectAttempt(attemptId: Int): Boolean =
        connectionAttempt.get() == attemptId

    private fun registerConnectingSocket(attemptId: Int, socket: Socket): Boolean =
        synchronized(socketStateLock) {
            if (!isCurrentConnectAttempt(attemptId)) return@synchronized false
            connectingSockets.getOrPut(attemptId) { linkedSetOf() }.add(socket)
            true
        }

    private fun unregisterConnectingSocket(attemptId: Int, socket: Socket) {
        synchronized(socketStateLock) {
            connectingSockets[attemptId]?.let { sockets ->
                sockets.remove(socket)
                if (sockets.isEmpty()) connectingSockets.remove(attemptId)
            }
        }
    }

    private fun installCommandSocket(attemptId: Int, socket: Socket): Boolean =
        synchronized(socketStateLock) {
            if (!isCurrentConnectAttempt(attemptId)) return@synchronized false
            commandSocket = socket
            commandOutput = socket.getOutputStream()
            commandInput = socket.getInputStream()
            true
        }

    private fun installEventSocket(attemptId: Int, socket: Socket): Boolean =
        synchronized(socketStateLock) {
            if (!isCurrentConnectAttempt(attemptId)) return@synchronized false
            eventSocket = socket
            eventOutput = socket.getOutputStream()
            eventInput = socket.getInputStream()
            true
        }

    private class StaleConnectAttemptException : IOException("stale PTP connect attempt")

    /**
     * 建立 PTP/IP 连接（双 Socket：Command + Event）
     */
    suspend fun connect(
        host: String,
        port: Int,
        pairingMode: Boolean = false,
        network: Network? = null,
        /**
         * FR-38：AP 轮次传入 6000（快失败档的 connect 超时），
         * 0 = 维持默认 lane 判定（绑网 30s / 默认路由 8s）。
         * 注意排在 `onWifiConnected` 之前 —— Kotlin 尾随 lambda 绑定最后一个形参。
         */
        connectTimeoutMs: Int = 0,
        staMode: Boolean = false,
        localAddress: String? = null,
        onWifiConnected: (() -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (isConnected()) return@withContext true
        closeSession()
        val attemptId = connectionAttempt.incrementAndGet()
        try {
            isStaSession = staMode
            lastEventAckTimedOut = false
            lastFailPhase = "socket"
            _sessionState.value = PtpSessionState.CONNECTING
            Timber.tag(TAG).i("Connecting to $host:$port")

            val readTimeout = if (pairingMode) {
                PAIRING_TIMEOUT_MS.toInt()
            } else {
                READ_TIMEOUT_MS
            }

            // 建立 Command 通道
            Timber.tag(TAG).i("phase=connecting host=%s:%d", host, port)
            eventLogger.event("connect", "phase" to "socket", "host" to host, "port" to port, "pairing" to pairingMode)
            val command = connectSocketWithRetry(
                attemptId,
                network,
                host,
                port,
                label = "command",
                timeoutOverrideMs = connectTimeoutMs
            ) {
                if (staMode && localAddress != null) {
                    bind(InetSocketAddress(java.net.InetAddress.getByName(localAddress), 0))
                }
                tcpNoDelay = true
                keepAlive = true
                receiveBufferSize = 4 * 1024 * 1024  // 放大 TCP 接收窗口，提升大文件传输吞吐
                sendBufferSize = 1024 * 1024
            }.apply {
                soTimeout = readTimeout
            }
            if (!installCommandSocket(attemptId, command)) {
                command.close()
                throw StaleConnectAttemptException()
            }
            // FR-01：TCP 建链完成 —— 漏斗原来只记 INTENT 与 READY，
            // 于是导出的基线里"分阶段耗时"永远是空的，看不出慢在哪一段。
            funnel.stage(com.nikonlink.app.device.connect.ConnFunnel.Stage.TCP, detail = "$host:$port")
            // WiFi 到相机端口的 TCP 连接已建立，此时相机端会进入配对确认界面
            onWifiConnected?.invoke()
            if (!isCurrentConnectAttempt(attemptId)) throw StaleConnectAttemptException()
            // 发送初始化命令
            Timber.tag(TAG).i("phase=init sending InitCommand")
            lastFailPhase = "init"
            val initPacket = InitCommandPacket(
                clientGuid = clientGuid,
                clientName = clientName
            )
            sendPacket(initPacket)

            // 等待初始化响应
            val response = PtpPacket.fromStream(commandInput!!)
            if (response !is InitResponsePacket) {
                val failReason = (response as? InitFailPacket)?.reasonCode
                Timber.tag(TAG).e(
                    "phase=init FAILED unexpected response: %s, failReason=%s",
                    response,
                    failReason?.let { PtpConstants.describeInitFailReason(it) }
                )
                eventLogger.event(
                    "connect", "phase" to "init", "ok" to false, "resp" to response?.type,
                    "fail_reason" to failReason
                )
                // 相机主动拒绝握手（InitFail）→ 记录原因，供 UI 提示「需先做主机注册」
                _lastInitFailReason.value = failReason
                // 连接失败回到 DISCONNECTED 而非 ERROR：
                // ERROR 会被健康检查当成「链路死亡需重建」，触发不必要的重连风暴
                if (!isCurrentConnectAttempt(attemptId)) throw StaleConnectAttemptException()
                _sessionState.value = PtpSessionState.DISCONNECTED
                return@withContext false
            }

            Timber.tag(TAG).i("phase=init OK server=%s session=%s", response.serverName, response.sessionId)
            funnel.stage(com.nikonlink.app.device.connect.ConnFunnel.Stage.HANDSHAKE, detail = response.serverName)
            eventLogger.event("connect", "phase" to "init", "ok" to true, "session" to response.sessionId)
            // 握手成功 → 清除「被拒」标记（相机已接受本机）
            _lastInitFailReason.value = null
            lastFailPhase = "init_event"

            if (staMode) {
                // 附件基准实现的 STA 稳定窗口；不改 AP 专用引擎或旧调用默认值。
                delay(650L)
                transactionId.set(-1)
            }
            // 建立 Event 通道
            Timber.tag(TAG).i("phase=event connecting")
            val commandLocalAddress = synchronized(socketStateLock) {
                if (isCurrentConnectAttempt(attemptId)) commandSocket?.localAddress else null
            }
            val event = connectSocketWithRetry(
                attemptId,
                network,
                host,
                port,
                label = "event",
                timeoutOverrideMs = connectTimeoutMs
            ) {
                // 工作树 kit 移植（基准实现 forced 语义实证）：事件通道绑定到与命令通道
                // 相同的本地地址，防止双网手机上 event socket 漂到其它网络 —— 两条通道
                // 源地址不一致时，相机可能在 InitEvent 阶段直接复位连接。
                val bindEvent = {
                    commandLocalAddress
                        ?.takeIf { !it.isAnyLocalAddress }
                        ?.let { bind(java.net.InetSocketAddress(it, 0)) }
                }
                if (staMode) bindEvent() else runCatching { bindEvent() }
                // 官方对 data / event 两条通道都设 TCP_NODELAY。PTP/IP 是
                // 小包一问一答，Nagle 会把 event 包压在缓冲区里等待累积，
                // 白白叠加几十毫秒——原来这里漏了，只 command 通道设了。
                tcpNoDelay = true
                keepAlive = true
                receiveBufferSize = 4 * 1024 * 1024
            }.apply {
                // 配对模式下相机可能等待用户按 OK，超时后由上层重试。
                // v2.5 FR-02：非配对模式原来在这里给 0（无限阻塞）—— 相机接了 TCP 却不回
                // InitEventAck 时整条连接永久挂死，而阻塞 read 不是挂起点，
                // 调用方的 generation 校验根本没有轮到的机会。
                soTimeout = com.nikonlink.app.device.connect.StaTimeoutPolicy.eventSoTimeout(
                    pairingMode = pairingMode,
                    gateOn = connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.STA_TIMEOUTS),
                    readTimeoutMs = readTimeout
                )
            }
            if (!installEventSocket(attemptId, event)) {
                event.close()
                throw StaleConnectAttemptException()
            }

            // 发送事件通道初始化请求
            eventOutput!!.write(InitEventRequestPacket(response.sessionId).toBytes())
            eventOutput!!.flush()

            // 等待事件通道初始化确认
            val eventResponse = try {
                PtpPacket.fromStream(eventInput!!)
            } catch (e: SocketTimeoutException) {
                // 相机接了 TCP、却对 InitEventRequest 一言不发 —— 与「相机拒绝握手」是两回事，
                // 给上层一个能区分的原因码，否则用户只能看到笼统的「PTP 握手失败」。
                if (!isCurrentConnectAttempt(attemptId)) throw StaleConnectAttemptException()
                lastEventAckTimedOut = true
                Timber.tag(TAG).e(e, "phase=event timed out after %dms (no InitEventAck)", readTimeout)
                eventLogger.event("connect", "phase" to "event", "ok" to false, "code" to "event_ack_timeout")
                _sessionState.value = PtpSessionState.DISCONNECTED
                return@withContext false
            }
            if (eventResponse !is InitEventAckPacket) {
                Timber.tag(TAG).e("phase=event FAILED unexpected event init response: $eventResponse")
                eventLogger.event("connect", "phase" to "event", "ok" to false)
                // 同 init 阶段：连接失败回 DISCONNECTED，不进 ERROR
                if (!isCurrentConnectAttempt(attemptId)) throw StaleConnectAttemptException()
                _sessionState.value = PtpSessionState.DISCONNECTED
                return@withContext false
            }
            Timber.tag(TAG).i("phase=event OK (InitEventAck)")
            eventLogger.event("connect", "phase" to "event", "ok" to true)
            lastFailPhase = "opensession"

            // EventAck 后客户端主动发送 PING，收到 PONG 才继续。
            // 部分相机在缺少这一握手时会把连接判定为失败，并在数秒后断开。
            eventSocket?.soTimeout = EVENT_PING_TIMEOUT_MS
            runCatching {
                eventOutput?.write(PingPacket.toBytes())
                eventOutput?.flush()
                val pong = PtpPacket.fromStream(eventInput!!)
                if (pong is PongPacket) {
                    Timber.tag(TAG).i("Event ping answered with Pong")
                } else {
                    Timber.tag(TAG).w("Event ping did not get Pong (${pong?.type})")
                }
            }.onFailure {
                Timber.tag(TAG).w("Event ping timed out: ${it.message}")
            }

            // 会话建立序（工作树 kit 移植，闸 ConnFlags.AP_ZDROP_SESSION）：
            // 开 = 基准实现诊断实证序：OpenSession(随机会话号) → GetDeviceInfo。
            //   随机会话号避免与相机残留会话冲突（固定 1 时，上一条粗暴断开的会话
            //   可能仍占着 1 号，导致 OpenSession 被拒/复位）。
            // 关 = Fix P0-2 序（默认，逐位等价现状）：GetDeviceInfo → OpenSession(固定 1)，
            //   让相机屏幕提前显示连接状态；固定 1 是从 connectionNumber 回退后标定的口径。
            val baselineOrder = staMode || connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.AP_ZDROP_SESSION)
            val openSessionId = if (baselineOrder) (1..0x7FFFFFFF).random() else 1

            suspend fun openSessionOrFail(): Boolean {
                val openResult = sendCommand(PtpConstants.OP_OPEN_SESSION, listOf(openSessionId))
                if (!openResult.isOk) {
                    Timber.tag(TAG).e("Failed to open session: 0x${openResult.responseCode.toString(16)}")
                    eventLogger.event(
                        "connect", "phase" to "opensession", "ok" to false,
                        "code" to PtpConstants.describeResponseCode(openResult.responseCode)
                    )
                    // 同 init 阶段：连接失败回 DISCONNECTED，不进 ERROR
                    _sessionState.value = PtpSessionState.DISCONNECTED
                    return false
                }
                return true
            }
            if (baselineOrder) {
                Timber.tag(TAG).i("phase=opensession (基准实现-order, id=$openSessionId)")
                if (!openSessionOrFail()) return@withContext false
            }

            // Fix P0-2: OpenSession 前先 GetDeviceInfo，
            // 让相机识别客户端并在屏幕显示连接状态
            Timber.tag(TAG).i("phase=presession GetDeviceInfo")
            val deviceInfo = sendCommandWithData(PtpConstants.OP_GET_DEVICE_INFO)
            if (deviceInfo is PtpDataResult.Success) {
                Timber.tag(TAG).i("GetDeviceInfo OK (${deviceInfo.data.size} bytes) before OpenSession")
                // v2.6.3 R2：解析 OperationsSupported —— 注册前置检查要在发 0x952B 之前
                // 就知道相机当前模式支不支持它。解析失败保持 null（= 不知道，不拦）。
                val ops = PtpDeviceInfo.parseOperations(deviceInfo.data)
                lastSupportedOperations = ops
                // FR-36：同一次应答里顺手记下机身自报 Model（设备页的相机全称用它，
                // 不用等参数轮询那一整轮）。失败=null，UI 回落下一个来源。
                lastDeviceModel = PtpDeviceInfo.parseModel(deviceInfo.data)
                eventLogger.event(
                    "device_caps",
                    "ops" to (ops?.size ?: -1),
                    "host_reg_0x952b" to ops?.contains(PtpConstants.OP_NIKON_HOST_REGISTRATION_PREPARE),
                )
                // STA 相册直读要看的那几条私有命令是否在能力表里（只记是否声明，以真实响应为准）
                if (ops != null) {
                    eventLogger.event(
                        "device_caps_album",
                        "sta" to staMode,
                        "op_9434" to ops.contains(PtpConstants.OP_NIKON_GET_OBJECTS_METADATA),
                        "op_9421" to ops.contains(PtpConstants.OP_NIKON_GET_OBJECT_SIZE),
                        "op_9431" to ops.contains(PtpConstants.OP_NIKON_GET_PARTIAL_OBJECT_EX),
                        "op_9530" to ops.contains(PtpConstants.OP_NIKON_GET_PARTIAL_IMAGE),
                        "op_9805" to ops.contains(PtpConstants.OP_MTP_GET_OBJECT_PROP_LIST),
                        "op_9803" to ops.contains(PtpConstants.OP_MTP_GET_OBJECT_PROP_VALUE),
                        "op_90c4" to ops.contains(PtpConstants.OP_NIKON_GET_LARGE_THUMB),
                        "vendor_ops" to ops.filter { it >= 0x9000 }.sorted()
                            .joinToString(",") { it.toString(16) }
                    )
                }
                // 型号只进事件日志的**归一化结果**：原文可能是序列号形态的串，
                // 且导出日志会外发（DiagnosticsDisclosure 已声明「相机型号」这一项）。
                CameraModelCatalog.official(lastDeviceModel)?.let { name ->
                    eventLogger.event("device_model", "name" to name)
                }
                // 专项 v1 §4.2：同时记下**原文的诊断形态**（可打印 ASCII + U+XXXX 码点）。
                // 只记归一化结果吃过一次亏：2026-10-11 真机日志留下 `Nikon Z 502`，
                // 但 `Z 50Ⅱ` 与 `Z 50II` 都推不出这个串 —— 定性所需的原文
                // 在归一化那一步就被丢掉了，之后只能靠猜，而猜是禁止的。
                eventLogger.event(
                    "model_raw",
                    "source" to "ptpip",
                    "len" to (lastDeviceModel?.length ?: -1),
                    "chars" to CameraModelCatalog.describeRaw(lastDeviceModel)
                )
            } else {
                lastSupportedOperations = null
                lastDeviceModel = null
                Timber.tag(TAG).w("GetDeviceInfo before OpenSession not OK (non-fatal)")
            }

            if (!baselineOrder) {
                // Fix P0-2: OpenSession 参数固定为 1（标准会话 ID），而非 connectionNumber
                Timber.tag(TAG).i("phase=opensession")
                if (!openSessionOrFail()) return@withContext false
            }
            sessionId = response.sessionId
            lastFailPhase = null

            // OpenSession 后用 Nikon CheckEvent (0x90C7) 排空一次，
            // 清除相机缓存的旧事件，避免干扰后续异步事件监听。
            // 命名订正：这里调的是 CheckEvent（标准 PTP 里它只问「有没有事件」），
            // 不是带事务号回取事件体的 GetEventEx（内置滤镜规范 声称是 0x9714）——
            // 旧注释写成 GetEventEx 会让人以为我们已经取过事件体。要不要换码由
            // PRD v2.5 FR-15② 的真机探测决定，本行不改行为。
            runCatching {
                sendCommand(PtpConstants.OP_NIKON_CHECK_EVENT, listOf(0xFFFFFFFF.toInt(), 0, 0))
                Timber.tag(TAG).i("GetEventEx drain after OpenSession")
            }

            // 缩短断联检测时间：会话建立后命令通道超时降至 10s
            commandSocket?.soTimeout = COMMAND_SO_TIMEOUT_MS
            // 事件通道不再无限阻塞（0）；45s 无入站即由读超时唤醒并判死，
            // 与心跳的 30s 判死窗口形成双保险，避免半开连接下永久挂起
            eventSocket?.soTimeout = EVENT_READ_TIMEOUT_MS
            partialExSticky = false
            synchronized(socketStateLock) {
                if (!isCurrentConnectAttempt(attemptId)) throw StaleConnectAttemptException()
                connectGeneration++
                _sessionState.value = PtpSessionState.CONNECTED
            }
            startKeepAlive()
            startEventListener()

            Timber.tag(TAG).i("✓ PTP session established (session=$sessionId)")
            funnel.stage(com.nikonlink.app.device.connect.ConnFunnel.Stage.FIRST_COMMAND, detail = "session=$sessionId")
            eventLogger.event("connect", "phase" to "established", "session" to sessionId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: StaleConnectAttemptException) {
            Timber.tag(TAG).d("Ignoring stale PTP connect attempt $attemptId")
            false
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Connection failed")
            // 连接异常回 DISCONNECTED（ERROR 只留给 markLinkError 的运行期链路死亡）
            if (isCurrentConnectAttempt(attemptId)) {
                _sessionState.value = PtpSessionState.DISCONNECTED
                closeSession()
            }
            false
        } finally {
            if (isCurrentConnectAttempt(attemptId) && !isConnected()) closeSession()
        }
    }

    /**
     * 发送 PTP 命令并等待响应
     */
    suspend fun sendCommand(operationCode: Int, parameters: List<Int> = emptyList()): CommandResponsePacket {
        val txId = transactionId.incrementAndGet()
        val packet = CommandRequestPacket(txId, operationCode, parameters)

        return withContext(Dispatchers.IO) {
            commandMutex.withLock {
                // v2.6.4：记录"最后一次真实 PTP 命令"的时间。保活据此判断相机侧的会话
                // 空闲计时器还有多久到期（见 startKeepAlive 的空闲刷新分支）。
                lastCommandAt = System.currentTimeMillis()
                try {
                    // 回退说明: 上一版在此加了 sessionState != CONNECTED 拦截，
                    // 但 connect() 握手阶段状态还是 CONNECTING，导致 OpenSession 被拦截、无法连接。
                    // 现仅保留空流防护（防断联后 NPE），不再检查会话状态。
                    if (commandOutput == null || commandInput == null) {
                        Timber.tag(TAG).w("sendCommand skipped (stream closed): op=0x${operationCode.toString(16)}")
                        return@withLock CommandResponsePacket(txId, PtpConstants.RESPONSE_GENERAL_ERROR)
                    }
                    sendPacket(packet)
                    // 等待命令响应（可能先收到数据包）
                    var response: CommandResponsePacket? = null
                    while (response == null) {
                        when (val packet = PtpPacket.fromStream(commandInput!!) ?: break) {
                            is PingPacket -> sendPacket(PongPacket)
                            is CommandResponsePacket -> if (packet.transactionId == txId) {
                                response = packet
                            } else {
                                Timber.tag(TAG).w(
                                    "忽略旧响应：期望事务号=$txId，收到=${packet.transactionId}"
                                )
                            }
                            else -> Unit
                        }
                    }

                    val finalResp = response
                        ?: CommandResponsePacket(txId, PtpConstants.RESPONSE_GENERAL_ERROR)
                    // FR-32 R3：opcode 级收发诊断（不含 payload）。2026-10-02 的悬案
                    // 「相机断热点前我们最后发出去的是哪条包」只有这个字段能回答 ——
                    // 导出环此前只记 connect/hostreg 阶段，常规命令一律无痕。
                    if (connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.STA_LINK_DIAG)) {
                        eventLogger.event(
                            "ptp_tx", "op" to "0x${operationCode.toString(16)}",
                            "tx" to txId, "code" to "0x${finalResp.responseCode.toString(16)}"
                        )
                    }
                    finalResp
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Command failed: op=0x${operationCode.toString(16)}")
                    CommandResponsePacket(txId, PtpConstants.RESPONSE_GENERAL_ERROR)
                }
            }
        }
    }

    /**
     * STA 主机注册（式）：在 AP 模式已建立的会话内，把本机 GUID 注册为
     * 相机的信任主机。注册成功后，相机切 STA 模式才会放行 InitCommandRequest，
     * 否则会回 InitFail(0x0005)「相机拒绝该主机」。
     *
     * 实测时序：PrepareHost(0x952B, 无参) → 等待相机应用
     * host profile（固定 8.5s）→ ConfirmHost(0x935A, 参数 0x2001)。
     * 前置条件：相机停在「连接至 PC」首次配置向导（由 UI 引导用户操作）。
     *
     * @param onProgress 进度文案回调（预备/等待/确认）
     */
    suspend fun registerHost(
        onProgress: ((String) -> Unit)? = null
    ): HostRegistrationResult = withContext(Dispatchers.IO) {
        eventLogger.event("hostreg", "phase" to "start")
        onProgress?.invoke("正在预备注册…")

        // 1. PrepareHost（无参数）
        val prepare = sendCommand(PtpConstants.OP_NIKON_HOST_REGISTRATION_PREPARE)
        if (!prepare.isOk) {
            val code = "0x${prepare.responseCode.toString(16)}"
            Timber.tag(TAG).e("hostreg prepare failed: $code")
            eventLogger.event("hostreg", "phase" to "prepare_fail", "code" to code)
            // v2.6.3 R0：0x201F(TransactionCancelled) 单独给一句能照着做的诊断。
            // 根因分析实证：它表示相机**当前不在主机配置向导**（AP 模式与向导
            // 都在 192.168.1.1 提供 PTP/IP，但只有向导受理注册事务），
            // 而不是"我们发错了包"。原来的"请确认相机屏幕处于可接受连接的画面"太笼统。
            val detail = if (prepare.responseCode == PtpConstants.RESPONSE_TRANSACTION_CANCELLED) {
                "相机拒绝了注册事务（$code，事务被取消）：它现在不在主机配置向导。\n" +
                    "请在相机上重新进入「Wi-Fi连接（STA mode）」或「连接至 PC」的网络设定向导，" +
                    "停在「正在等待连接 / 等待计算机」的画面后再点注册。\n" +
                    "注意：普通的「连接至智能设备」WiFi 热点也能连上相机，但它不接受注册。"
            } else {
                "相机未接受预备注册（$code）。请确认相机停在主机配置向导的等待画面后重试"
            }
            return@withContext HostRegistrationResult.Failure(phase = "prepare", detail = detail)
        }
        Timber.tag(TAG).i("hostreg prepare ok")
        eventLogger.event("hostreg", "phase" to "prepare_ok")

        // 2. 等相机应用 host profile（实测固定约 8500ms）
        onProgress?.invoke("相机正在应用配置（约 9 秒）…")
        eventLogger.event("hostreg", "phase" to "settle", "ms" to PtpConstants.HOST_REGISTRATION_SETTLE_MS)
        delay(PtpConstants.HOST_REGISTRATION_SETTLE_MS)

        // 3. ConfirmHost（参数固定 0x2001 = OK）
        onProgress?.invoke("正在确认注册…")
        val confirm = sendCommand(
            PtpConstants.OP_NIKON_HOST_REGISTRATION_CONFIRM,
            listOf(PtpConstants.HOST_REGISTRATION_CONFIRM_OK)
        )
        if (!confirm.isOk) {
            val code = "0x${confirm.responseCode.toString(16)}"
            Timber.tag(TAG).e("hostreg confirm failed: $code")
            eventLogger.event("hostreg", "phase" to "confirm_fail", "code" to code)
            return@withContext HostRegistrationResult.Failure(
                phase = "confirm",
                detail = "确认注册失败（$code），请保持相机屏幕处于连接画面后重试"
            )
        }
        Timber.tag(TAG).i("hostreg confirm ok")
        eventLogger.event("hostreg", "phase" to "confirm_ok")
        HostRegistrationResult.Success
    }

    /**
     * 发送命令并接收数据（用于获取文件、缩略图等）
     * PRD 2.1: 照片传输速率 > 10MB/s
     *
     * @param sink 非空时数据包直接流式写入（大文件下载不落内存），
     *   结束时 flush 但不 close（流归调用方所有）。
     */
    suspend fun sendCommandWithData(
        operationCode: Int,
        parameters: List<Int> = emptyList(),
        onProgress: ((Long, Long) -> Unit)? = null,
        sink: OutputStream? = null
    ): PtpDataResult {
        val txId = transactionId.incrementAndGet()
        val packet = CommandRequestPacket(txId, operationCode, parameters)

        return withContext(Dispatchers.IO) {
            commandMutex.withLock {
                try {
                    sendPacket(packet)

                    val dataChunks = if (sink == null) mutableListOf<ByteArray>() else null
                    var declaredSize = 0L
                    var receivedSize = 0L
                    var response: CommandResponsePacket? = null

                    // 读取数据包直到收到本事务的响应
                    while (true) {
                        val pkt = PtpPacket.fromStream(commandInput!!) ?: break
                        when (pkt) {
                            is StartDataPacket -> {
                                declaredSize = pkt.totalSize.toLong()
                                onProgress?.invoke(0L, declaredSize)
                            }
                            is DataPacket -> {
                                if (sink != null) {
                                    sink.write(pkt.data)
                                } else {
                                    dataChunks?.add(pkt.data)
                                }
                                receivedSize += pkt.data.size
                                onProgress?.invoke(receivedSize, progressTotal(receivedSize, declaredSize))
                            }
                            is EndDataPacket -> {
                                if (sink != null) {
                                    sink.write(pkt.data)
                                } else {
                                    dataChunks?.add(pkt.data)
                                }
                                receivedSize += pkt.data.size
                                onProgress?.invoke(receivedSize, progressTotal(receivedSize, declaredSize))
                            }
                            is CommandResponsePacket -> {
                                if (pkt.transactionId == txId) {
                                    response = pkt
                                    break
                                }
                                Timber.tag(TAG).w(
                                    "Ignoring stale response: expected tx=$txId, got tx=${pkt.transactionId}"
                                )
                            }
                            else -> { /* skip unknown */ }
                        }
                    }

                    val finalResponse = response
                        ?: CommandResponsePacket(txId, PtpConstants.RESPONSE_GENERAL_ERROR)
                    if (finalResponse.isOk) {
                        lastDataRejectCode = 0
                        if (sink != null) {
                            sink.flush()
                            PtpDataResult.Success(ByteArray(0), finalResponse)
                        } else {
                            val combinedData = ByteArray(receivedSize.toInt())
                            var offset = 0
                            dataChunks.orEmpty().forEach { chunk ->
                                System.arraycopy(chunk, 0, combinedData, offset, chunk.size)
                                offset += chunk.size
                            }
                            PtpDataResult.Success(combinedData, finalResponse)
                        }
                    } else {
                        // 全链路优化: 数据命令被拒时必须记录响应码，
                        // 否则下载失败静默无日志可查
                        lastDataRejectCode = finalResponse.responseCode
                        Timber.tag(TAG).w(
                            "Data command rejected: op=0x${operationCode.toString(16)} " +
                                "code=0x${finalResponse.responseCode.toString(16)} recv=$receivedSize"
                        )
                        eventLogger.event(
                            "data_fail",
                            "op" to "0x${operationCode.toString(16)}",
                            "code" to PtpConstants.describeResponseCode(finalResponse.responseCode),
                            "recv" to receivedSize
                        )
                        PtpDataResult.Failure(finalResponse)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Data command failed: op=0x${operationCode.toString(16)}")
                    PtpDataResult.Failure(CommandResponsePacket(txId, PtpConstants.RESPONSE_GENERAL_ERROR))
                }
            }
        }
    }

    /**
     * 发送带数据阶段（数据出）的 PTP/IP 命令，如 0x9523 位置写入。
     *
     * 与 [sendCommandWithData] 的区别：那条是相机 → App（数据入），这里按
     * PTP/IP 规范先发 CommandRequest(dataPhase=2)，再发 StartData/Data/EndData，
     * 最后等待 CommandResponse。小载荷（41B）走 StartData + EndData 两包即可。
     */
    suspend fun sendCommandWithDataOut(
        operationCode: Int,
        parameters: List<Int> = emptyList(),
        data: ByteArray
    ): CommandResponsePacket {
        val txId = transactionId.incrementAndGet()
        val packet = CommandRequestPacket(txId, operationCode, parameters, dataPhase = true)

        return withContext(Dispatchers.IO) {
            commandMutex.withLock {
                lastCommandAt = System.currentTimeMillis()
                try {
                    if (commandOutput == null || commandInput == null) {
                        Timber.tag(TAG).w(
                            "sendCommandWithDataOut skipped (stream closed): op=0x${operationCode.toString(16)}"
                        )
                        return@withLock CommandResponsePacket(txId, PtpConstants.RESPONSE_GENERAL_ERROR)
                    }
                    sendPacket(packet)
                    sendPacket(StartDataPacket(txId, data.size))
                    if (data.isEmpty()) {
                        sendPacket(EndDataPacket(txId, ByteArray(0)))
                    } else {
                        // 单包上限取 64KB：位置包远小于它，这里只是让方法对未来更大的载荷也成立
                        val chunkSize = 64 * 1024
                        var offset = 0
                        while (offset + chunkSize < data.size) {
                            sendPacket(DataPacket(txId, data.copyOfRange(offset, offset + chunkSize)))
                            offset += chunkSize
                        }
                        sendPacket(EndDataPacket(txId, data.copyOfRange(offset, data.size)))
                    }

                    var response: CommandResponsePacket? = null
                    while (response == null) {
                        when (val pkt = PtpPacket.fromStream(commandInput!!) ?: break) {
                            is PingPacket -> sendPacket(PongPacket)
                            is CommandResponsePacket -> if (pkt.transactionId == txId) {
                                response = pkt
                            } else {
                                Timber.tag(TAG).w(
                                    "忽略旧响应：期望事务号=$txId，收到=${pkt.transactionId}"
                                )
                            }
                            else -> Unit
                        }
                    }
                    val finalResp = response
                        ?: CommandResponsePacket(txId, PtpConstants.RESPONSE_GENERAL_ERROR)
                    if (!finalResp.isOk) {
                        Timber.tag(TAG).w(
                            "Data-out command rejected: op=0x${operationCode.toString(16)} " +
                                "code=0x${finalResp.responseCode.toString(16)}"
                        )
                    }
                    finalResp
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Data-out command failed: op=0x${operationCode.toString(16)}")
                    CommandResponsePacket(txId, PtpConstants.RESPONSE_GENERAL_ERROR)
                }
            }
        }
    }

    private fun progressTotal(received: Long, declared: Long): Long {
        return if (declared > 0 && declared != 0xFFFFFFFFL && declared >= received) declared else 0L
    }

    /**
     * 获取设备信息
     */
    suspend fun getDeviceInfo(): ByteArray? {
        val result = sendCommandWithData(PtpConstants.OP_GET_DEVICE_INFO)
        return (result as? PtpDataResult.Success)?.data
    }

    /**
     * 获取存储 ID 列表
     */
    suspend fun getStorageIds(): List<Int> {
        val result = sendCommandWithData(PtpConstants.OP_GET_STORAGE_IDS)
        if (result is PtpDataResult.Success) {
            val buffer = java.nio.ByteBuffer.wrap(result.data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val count = buffer.int
            return (0 until count).map { buffer.int }
        }
        return emptyList()
    }

    /**
     * 获取单个存储卡的 PTP StorageInfo 原始数据。
     */
    suspend fun getStorageInfo(storageId: Int): ByteArray? {
        val result = sendCommandWithData(PtpConstants.OP_GET_STORAGE_INFO, listOf(storageId))
        return (result as? PtpDataResult.Success)?.data
    }

    /**
     * 获取对象句柄列表（照片列表）
     * PRD 2.1: 浏览相机存储卡照片列表
     */
    suspend fun getObjectHandles(storageId: Int, formatCode: Int = 0, associationHandle: Int = 0): List<Int> {
        val result = sendCommandWithData(
            PtpConstants.OP_GET_OBJECT_HANDLES,
            listOf(storageId, formatCode, associationHandle)
        )
        if (result is PtpDataResult.Success) {
            val buffer = java.nio.ByteBuffer.wrap(result.data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val count = buffer.int
            return (0 until count).map { buffer.int }
        }
        return emptyList()
    }

    /**
     * 获取对象信息（文件元数据）
     */
    suspend fun getObjectInfo(handle: Int): ByteArray? {
        val result = sendCommandWithData(PtpConstants.OP_GET_OBJECT_INFO, listOf(handle))
        return (result as? PtpDataResult.Success)?.data
    }

    /**
     * 获取缩略图
     * PRD 2.1: 支持缩略图预览
     */
    suspend fun getThumbnail(handle: Int): ByteArray? = withThumbLane {
        val result = sendCommandWithData(PtpConstants.OP_GET_THUMBNAIL, listOf(handle))
        (result as? PtpDataResult.Success)?.data
    }

    /**
     * 获取高清缩略图（Nikon 厂商扩展 0x90C4）。
     * 标准 0x100A 缩略图通常只有 160×120 上下，拉伸到相册网格必然模糊；
     * 0x90C4 返回机身生成的更大预览图。部分机型不支持该操作（返回错误响应），
     * 调用方必须能接受 null 并回退 [getThumbnail]。
     */
    suspend fun getLargeThumbnail(handle: Int): ByteArray? = withThumbLane {
        val result = sendCommandWithData(PtpConstants.OP_NIKON_GET_LARGE_THUMB, listOf(handle))
        (result as? PtpDataResult.Success)?.data
    }

    /**
     * 缩略图专用道（PRD v2.2 G9）。
     *
     * 命令通道全局串行且 [Mutex] 是先到先服务：相册网格能同时排 3 张小图 + 2 张高清
     * 缩略图，于是原图下载的下一次分块会排在**一整队**几百 KB 的缩略图后面 —— 批量
     * 下载时每张都被反复插队，表现就是「全屏单张下载很快、网格里批量下载明显变慢」。
     * 把缩略图收敛成「同时在途一张」后，下载分块最多被一张挡住，而不是被一队。
     */
    private suspend fun <T> withThumbLane(block: suspend () -> T): T =
        if (connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.TRANSFER_THUMB_YIELD)) {
            thumbLane.withLock { block() }
        } else {
            block()
        }

    private val thumbLane = Mutex()

    /**
     * 获取完整对象（照片下载）
     * PRD 2.1: 选择性下载原图
     * @param sink 非空时流式写入，避免大图全量驻留内存
     */
    suspend fun getObject(
        handle: Int,
        onProgress: ((Long, Long) -> Unit)? = null,
        sink: OutputStream? = null
    ): ByteArray? {
        bulkDepth.incrementAndGet()
        try {
            val result = sendCommandWithData(PtpConstants.OP_GET_OBJECT, listOf(handle), onProgress, sink)
            return (result as? PtpDataResult.Success)?.data
        } finally {
            bulkDepth.decrementAndGet()
        }
    }

    /**
     * 获取部分对象（断点续传）
     * PRD 2.1: 断点续传 - 传输中断后自动从断点恢复
     * @param sink 非空时流式写入
     */
    suspend fun getPartialObject(
        handle: Int,
        offset: Int,
        maxBytes: Int,
        sink: OutputStream? = null
    ): ByteArray? {
        bulkDepth.incrementAndGet()
        try {
            if (partialExSticky) return getPartialObjectEx(handle, offset.toLong() and 0xFFFFFFFFL, maxBytes, sink)
            val result = sendCommandWithData(
                PtpConstants.OP_GET_PARTIAL_OBJECT,
                listOf(handle, offset, maxBytes),
                sink = sink
            )
            if (result is PtpDataResult.Success) return result.data
            // STA（「连接到电脑」）下尼康把 0x101B 锁成 0x200F，而 0x9431 不受锁：
            // 切过去并粘滞到会话结束。sink 上一次失败不会写入任何字节（拒绝发生在数据相之前）。
            val code = (result as? PtpDataResult.Failure)?.response?.responseCode
            if (isStaSession && code == PtpConstants.RESPONSE_ACCESS_DENIED) {
                partialExSticky = true
                eventLogger.event("partial_ex_switch", "handle" to handle, "from" to "0x101b", "to" to "0x9431")
                return getPartialObjectEx(handle, offset.toLong() and 0xFFFFFFFFL, maxBytes, sink)
            }
            return null
        } finally {
            bulkDepth.decrementAndGet()
        }
    }

    /**
     * 尼康 64 位分段读（0x9431 GetPartialObjectEx）：参数 handle, offLo, offHi, lenLo, lenHi。
     * STA 下标准对象读被锁时的直读通道。
     */
    suspend fun getPartialObjectEx(
        handle: Int,
        offset: Long,
        maxBytes: Int,
        sink: OutputStream? = null
    ): ByteArray? {
        bulkDepth.incrementAndGet()
        try {
            val result = sendCommandWithData(
                PtpConstants.OP_NIKON_GET_PARTIAL_OBJECT_EX,
                listOf(handle, (offset and 0xFFFFFFFFL).toInt(), (offset ushr 32).toInt(), maxBytes, 0),
                sink = sink
            )
            return (result as? PtpDataResult.Success)?.data
        } finally {
            bulkDepth.decrementAndGet()
        }
    }

    /** 尼康 0x9421 GetObjectSize：数据相 u64。失败/非正值返回 null。 */
    suspend fun getObjectSize64(handle: Int): Long? {
        val data = (sendCommandWithData(PtpConstants.OP_NIKON_GET_OBJECT_SIZE, listOf(handle))
            as? PtpDataResult.Success)?.data ?: return null
        if (data.size < 8) return null
        val v = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).long
        return v.takeIf { it > 0 }
    }

    /** 当前在途的批量传输数（>0 时心跳不判死，见 PRD v2.2 §5.2/§5.3）。 */
    private val bulkDepth = AtomicInteger(0)

    /**
     * 整段传输（从一个文件开始到落盘/失败）的引用计数。
     *
     * [bulkDepth] 只覆盖「单条 PTP 命令的执行期」，分块之间会归零；event 读超时、
     * 心跳判死恰好可能落在分块间隙，于是长传输仍会被自己掐断。这个计数由传输层
     * 在整段下载外圈持有，和 [bulkDepth] 一起决定是否进入传输豁免。
     */
    private val transferBulkRefCount = AtomicInteger(0)

    /**
     * 标记整段批量/大文件传输开始/结束（引用计数，支持并发任务叠加）。
     * 传输期间放宽命令通道读超时，并让心跳与 event 静默豁免判死。
     */
    fun setBulkTransferActive(active: Boolean) {
        val depth = if (active) {
            transferBulkRefCount.incrementAndGet()
        } else {
            transferBulkRefCount.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
        runCatching {
            commandSocket?.soTimeout =
                if (depth > 0) BULK_TRANSFER_SO_TIMEOUT_MS else COMMAND_SO_TIMEOUT_MS
        }
    }

    fun isBulkTransferActive(): Boolean =
        bulkDepth.get() > 0 || transferBulkRefCount.get() > 0

    /**
     * 删除相机存储卡中的对象。
     */
    suspend fun deleteObject(handle: Int): Boolean {
        return sendCommand(PtpConstants.OP_DELETE_OBJECT, listOf(handle)).isOk
    }

    /**
     * 触发拍摄
     * PRD 2.2: 远程快门
     */
    suspend fun initiateCapture(): Boolean {
        // ISO 15740: InitiateCapture takes storage ID and object format (both 0 = default).
        val response = sendCommand(PtpConstants.OP_INITIATE_CAPTURE, listOf(0, 0))
        return response.isOk
    }

    /**
     * Nikon AF drive. 0x90C1 is a no-parameter toggle (Nikon PTP extension).
     */
    suspend fun afDrive(): Boolean {
        val response = sendCommand(PtpConstants.OP_NIKON_AF_DRIVE)
        return response.isOk
    }

    suspend fun afDriveCancel(): Boolean {
        val response = sendCommand(PtpConstants.OP_NIKON_AF_DRIVE_CANCEL)
        return response.isOk
    }

    suspend fun startMovieRecording(): Boolean {
        return sendCommand(PtpConstants.OP_NIKON_START_MOVIE_REC_IN_CARD).isOk
    }

    suspend fun stopMovieRecording(): Boolean {
        return sendCommand(PtpConstants.OP_NIKON_END_MOVIE_REC).isOk
    }

    /**
     * 录像命令带响应码版本：0x920A/0x920B 被相机拒绝时（未监看 / 未处于视频模式 /
     * 点测白平衡占用等）调用方需要原始响应码才能给出可操作的中文化提示。
     */
    suspend fun startMovieRecordingResult(): Pair<Boolean, Int> {
        val response = sendCommand(PtpConstants.OP_NIKON_START_MOVIE_REC_IN_CARD)
        return response.isOk to response.responseCode
    }

    suspend fun stopMovieRecordingResult(): Pair<Boolean, Int> {
        val response = sendCommand(PtpConstants.OP_NIKON_END_MOVIE_REC)
        return response.isOk to response.responseCode
    }

    /**
     * 获取设备属性值
     * PRD 2.4: 曝光三要素实时读取
     */
    suspend fun getDevicePropValue(propCode: Int): ByteArray? {
        val result = sendCommandWithData(PtpConstants.OP_GET_DEVICE_PROP_VALUE, listOf(propCode))
        return (result as? PtpDataResult.Success)?.data
    }

    /**
     * 设置设备属性值
     * PRD 2.4: 参数变更实时同步至相机（< 100ms 响应）
     */
    suspend fun setDevicePropValue(propCode: Int, value: ByteArray): Boolean {
        val txId = transactionId.incrementAndGet()
        // PTP/IP 发送数据：Cmd_Request(dataPhase=2) → StartData → Data → EndData → Cmd_Response
        val cmdPacket = CommandRequestPacket(
            txId,
            PtpConstants.OP_SET_DEVICE_PROP_VALUE,
            listOf(propCode),
            dataPhase = true
        )
        return withContext(Dispatchers.IO) {
            commandMutex.withLock {
                try {
                    sendPacket(cmdPacket)
                    sendPacket(StartDataPacket(txId, value.size))
                    sendPacket(EndDataPacket(txId, value))
                    // 等待响应
                    val response = PtpPacket.fromStream(commandInput!!)
                    (response as? CommandResponsePacket)?.isOk ?: false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Set prop failed: 0x${propCode.toString(16)}")
                    false
                }
            }
        }
    }

    /**
     * Nikon Live View 相关操作
     * PRD 2.3: 实时取景监看
     */
    suspend fun startLiveView(): Boolean {
        val response = sendCommand(PtpConstants.OP_NIKON_START_LIVE_VIEW)
        return response.isOk
    }

    suspend fun stopLiveView(): Boolean {
        val response = sendCommand(PtpConstants.OP_NIKON_END_LIVE_VIEW)
        return response.isOk
    }

    suspend fun getLiveViewImage(): ByteArray? {
        val result = sendCommandWithData(PtpConstants.OP_NIKON_GET_LIVE_VIEW_IMAGE)
        return (result as? PtpDataResult.Success)?.data
    }

    /**
     * 关闭会话并断开连接
     */
    fun closeSession() {
        keepAliveJob?.cancel()
        keepAliveJob = null
        eventListenerJob?.cancel()
        eventListenerJob = null
        closeSockets()
        sessionId = 0
        _sessionState.value = PtpSessionState.DISCONNECTED
        Timber.tag(TAG).i("Session closed")
    }

    private fun closeSockets() {
        val sockets = synchronized(socketStateLock) {
            // 先递增代际并摘出所有连接中的临时 socket，再摘出已安装 socket。
            // 这样 closeSession 与新一轮 connect 不会交错成“新 socket 刚安装就被旧轮次关闭”。
            connectionAttempt.incrementAndGet()
            val pending = connectingSockets.values.flatten()
            connectingSockets.clear()
            val active = listOfNotNull(commandSocket, eventSocket)
            commandSocket = null
            eventSocket = null
            commandOutput = null
            commandInput = null
            eventOutput = null
            eventInput = null
            (pending + active).toSet()
        }
        sockets.forEach { socket -> runCatching { socket.close() } }
    }

    fun isConnected(): Boolean = _sessionState.value == PtpSessionState.CONNECTED

    /**
     * 链路是否已被判定死亡（ERROR 态）。
     *
     * 上层（尤其是取帧/下载这类自带重试的循环）在每次失败后应先问一次：
     * 链路已死就立刻收手交给重连流程，不要再用 10s 级的命令超时去空转五轮，
     * 那 50 秒里用户看到的只有"卡住不动"。
     */
    fun isLinkDead(): Boolean = _sessionState.value == PtpSessionState.ERROR

    @Synchronized
    private fun sendPacket(packet: PtpPacket) {
        commandOutput?.write(packet.toBytes())
        commandOutput?.flush()
    }

        /** 事件通道最近活动时间（用于保活容错判定） */
    @Volatile
    private var lastEventActivityAt = 0L

    /**
     * 最后一次**真实 PTP 命令**的时间（v2.6.4）。
     *
     * 相机侧判定"这个客户端还在不在用"看的是 PTP 命令，不是 PTP/IP 传输层的 Ping。
     * 保活因此要分开看两个数：Ping 用来发现半开连接（TCP 已死），
     * [lastCommandAt] 用来判断相机的会话空闲计时器还剩多久。
     */
    @Volatile
    private var lastCommandAt = 0L

    /**
     * v2.6.4：命令通道空闲超过这个时长，就补一条轻量 PTP 命令刷新相机的空闲计时器。
     *
     * 取值理由：代码里已实测"相机侧空闲约 3.5 分钟会主动断链"，
     * 这里按 60s 补一次，留出 2 分钟以上的余量 —— 既不会频繁占用命令通道，
     * 也不会因为某一次重试失败就直接撞上相机的断链点。
     */
    private val IDLE_REFRESH_AFTER_MS get() = 60_000L

    /**
     * FR-34⑥：快速档的空闲刷新间隔。
     *
     * 2026-10-02 R1：建立后命令通道零流量 **14s** 即 event_read_error —— 60s 档的
     * 空闲刷新对这种速度的死亡完全够不着。10s 档让"连上没干活"的会话在机身
     * 判空闲前至少拨一次表；若 14s 死因不是空闲（是掉线），本条无效但 link_state
     * 诊断会把它钉死（见 [markLinkError]）。
     */
    private val IDLE_REFRESH_FAST_MS get() = 10_000L

    private fun startKeepAlive() {
        lastEventActivityAt = System.currentTimeMillis()
        // 建链瞬间算作"刚有过命令活动"：OpenSession / GetDeviceInfo 刚跑完，
        // 相机侧的空闲计时器是满的，不用立刻补 DeviceReady。
        lastCommandAt = System.currentTimeMillis()
        missedBeats = 0
        keepAliveJob = scope?.launch(Dispatchers.IO) {
            while (isActive) {
                delay(KEEP_ALIVE_INTERVAL_MS)
                // 保活心跳走 event 通道 Ping(packetType=13)，
                // 相机回 Pong(type=14) 由 event 监听器处理并刷新 lastEventActivityAt；
                // 全程不发 DeviceReady 命令，命令通道完全留给业务。
                //
                // 关键修复：旧实现只检查"write 有没有抛异常"。TCP 半开连接下
                // （对端掉电 / 路由器回收 NAT / 手机切网）write 只是写进内核缓冲区，
                // 永远成功 —— 于是链路已死却一直显示健康，直到 60s 静默才判死。
                // 现在改为"发一轮、验一轮"：发完 Ping 等一个宽限期，看 event 通道
                // 有没有任何入站活动（Pong 或相机主动 ProbeRequest 都算）。
                val activityBeforePing = lastEventActivityAt
                val pingOk = try {
                    eventOutput?.write(PingPacket.toBytes())
                    eventOutput?.flush()
                    true
                } catch (e: Exception) {
                    Timber.tag(TAG).w("keepAlive ping write failed: ${e.message}")
                    false
                }
                if (!pingOk) {
                    // 传输期间写 Ping 失败先不判死：命令通道的数据仍在流动时，
                    // 写失败可能只是 event 通道短暂拥塞；交给业务侧的 60s 命令超时兜底。
                    // 传输结束后下一轮心跳会重新判死，不会永久放过真断链。
                    if (connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.TRANSFER_HEARTBEAT) &&
                        isBulkTransferActive()
                    ) {
                        Timber.tag(TAG).w("keepAlive ping write failed during bulk transfer, deferring")
                        continue
                    }
                    markLinkError("ping_write_failed")
                    break
                }
                delay(PONG_GRACE_MS)

                if (lastEventActivityAt > activityBeforePing) {
                    // 相机回了 Pong 或主动发了探针：链路活
                    missedBeats = 0
                } else if (connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.TRANSFER_HEARTBEAT) &&
                    isBulkTransferActive()
                ) {
                    // v2.2（G7，v2.0.2 PRD §二-2）：批量传输在途时相机把带宽和固件注意力
                    // 都给了命令通道，event 通道长时间静默是**正常**的。旧实现在这里累计
                    // missedBeats 并在 ~30s 判死，于是大文件/视频下载被自己的心跳掐断。
                    // isBulkTransferActive 同时覆盖单条命令与整段下载，分块间隙不再漏判。
                    missedBeats = 0
                    Timber.tag(TAG).v("keepAlive: silence during bulk transfer, not counting")
                } else {
                    missedBeats++
                    Timber.tag(TAG).w(
                        "keepAlive: no event-channel response ($missedBeats/$MAX_MISSED_BEATS)"
                    )
                    if (missedBeats >= MAX_MISSED_BEATS) {
                        markLinkError("no_response_x$missedBeats")
                        break
                    }
                }
                // 兜底：event 通道超过 30s 毫无活动即判定链路已死，交给上层恢复流程
                if (System.currentTimeMillis() - lastEventActivityAt > NO_ACTIVITY_TIMEOUT_MS &&
                    !(connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.TRANSFER_HEARTBEAT) &&
                        isBulkTransferActive())
                ) {
                    Timber.tag(TAG).w(
                        "keepAlive: no event-channel activity for ${NO_ACTIVITY_TIMEOUT_MS}ms, link dead"
                    )
                    markLinkError("idle_timeout")
                    break
                }

                // v2.6.4：上面的 Ping 只解决"TCP 还活着吗"，解决不了"相机还认这个会话吗"。
                // 相机侧的会话空闲计时器只认 **PTP 命令**：它空闲约 3.5 分钟就主动断链，
                // 而我们的保活历来只发传输层 Ping（type 13）以便把命令通道留给业务 ——
                // 于是"连上了、什么都没干、过几分钟自己断了"（2026-10-01 日志实证）。
                //
                // 修法：命令通道空闲超过阈值且不在批量传输中，补一条最轻量的 DeviceReady，
                // 把相机的空闲计时器拨回去。批量传输期间命令通道本来就在忙，不需要、也不该插队。
                // FR-34⑥：阈值 60s → 10s（闸 STA_FAST_IDLE_REFRESH），对准 14s 型快速死亡。
                val refreshAfterMs =
                    if (connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.STA_FAST_IDLE_REFRESH))
                        IDLE_REFRESH_FAST_MS else IDLE_REFRESH_AFTER_MS
                if (connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.SESSION_IDLE_REFRESH) &&
                    !isBulkTransferActive() &&
                    System.currentTimeMillis() - lastCommandAt > refreshAfterMs
                ) {
                    runCatching { sendCommand(PtpConstants.OP_NIKON_DEVICE_READY) }
                        .onSuccess { Timber.tag(TAG).v("keepAlive: idle refresh sent") }
                        .onFailure {
                            Timber.tag(TAG).w("keepAlive idle refresh failed: ${it.message}")
                        }
                }
            }
        }
    }

    /** 连续无应答的心跳轮数 */
    @Volatile
    private var missedBeats = 0

    private fun markLinkError(reason: String) {
        Timber.tag(TAG).w("link error: $reason")
        eventLogger.event("link_error", "reason" to reason)
        // FR-34⑥（诊断）：判死瞬间把"两条通道各静默了多久、心跳丢了几拍、是否在批量传输"
        // 一起落盘。2026-10-02 的分叉「+14s 死亡是相机空闲关会话，还是 wlan0 掉线的下游」
        // 只有这组数能回答：空闲死亡应是 cmd_idle≈ev_silence≈14s 且 missed=0/1；
        // 掉线死亡应伴随同刻的 wlan_drop / net_cb lost 事件。
        if (connFlags.isEnabled(com.nikonlink.app.device.connect.ConnFlags.STA_LINK_DIAG)) {
            val now = System.currentTimeMillis()
            eventLogger.event(
                "link_state", "reason" to reason,
                "ev_silence_ms" to (now - lastEventActivityAt),
                "cmd_idle_ms" to (now - lastCommandAt),
                "missed" to missedBeats, "bulk" to bulkDepth.get()
            )
        }
        keepAliveJob?.cancel()
        eventListenerJob?.cancel()
        closeSockets()
        sessionId = 0
        _sessionState.value = PtpSessionState.ERROR
    }

    /**
     * event 通道读取循环。
     *
     * 用 [EventStreamPump] 而不是直接 `PtpPacket.fromStream`：后者把"对端关闭""长度荒谬"
     * "解不出来"都返回同一个 null，而 soTimeout 到期抛的异常又不区分"静默"与"包读到一半"。
     * 判据拆干净之后，闸门 `v25_event_silence_hold` 才敢只放行其中一种（见该常量注释）。
     *
     * 闸门关闭时逐支回到 v2.3.2 行为：静默超时判死，其余异常静默退出循环。
     */
    private fun startEventListener() {
        val input = eventInput
        if (input == null) {
            markLinkError("event_stream_missing")
            return
        }
        val silenceHold = connFlags.isEnabled(
            com.nikonlink.app.device.connect.ConnFlags.EVENT_SILENCE_HOLD
        )
        val pump = EventStreamPump(input)
        eventListenerJob = scope?.launch(Dispatchers.IO) {
            var unparsable = 0
            try {
                while (isActive) {
                    when (val outcome = pump.next()) {
                        is EventStreamPump.Outcome.Packet -> {
                            val packet = outcome.packet
                            lastEventActivityAt = System.currentTimeMillis()
                            when (packet) {
                                is EventResponsePacket -> {
                                    val event = PtpEvent(
                                        eventCode = packet.eventCode,
                                        transactionId = packet.transactionId,
                                        parameters = packet.parameters
                                    )
                                    _events.tryEmit(event)
                                    Timber.tag(TAG).d("Event received: code=0x${packet.eventCode.toString(16)}")
                                }
                                is PingPacket -> {
                                    // Nikon sends ProbeRequest on the event channel to keep the link
                                    // alive; it drops the session if the client does not answer.
                                    eventOutput?.write(PongPacket.toBytes())
                                    eventOutput?.flush()
                                    Timber.tag(TAG).v("Camera probe answered with Pong")
                                }
                                is PongPacket -> {
                                    Timber.tag(TAG).v("Pong received")
                                }
                                else -> Unit
                            }
                        }

                        is EventStreamPump.Outcome.Idle -> {
                            val bulk = connFlags.isEnabled(
                                com.nikonlink.app.device.connect.ConnFlags.TRANSFER_HEARTBEAT
                            ) && isBulkTransferActive()
                            if (bulk) {
                                // 传输期相机把注意力放在命令通道，event 45s 无入站是正常态。
                                // 这一支此前只看 EVENT_SILENCE_HOLD（默认关），于是大视频传到
                                // 一半仍会被 event 读超时判死；整段传输标记必须独立豁免。
                                Timber.tag(TAG).i(
                                    "event channel idle ${EVENT_READ_TIMEOUT_MS}ms, tolerated during transfer"
                                )
                                eventLogger.event("event_idle_hold", "bulk" to 1)
                            } else if (!silenceHold) {
                                // 旧行为：45s 无入站即判死。传大文件时相机本就静默，这一支正是
                                // "下载中自己掐自己"的来历 —— 所以才要闸门单独管它。
                                markLinkError("event_read_timeout")
                                break
                            } else {
                                // 静默不等于断链：真断链时命令通道会自己失败（数据读超时 / 写异常），
                                // 心跳的 no_response_xN 也仍在算，只是不再由 event 侧抢先判死。
                                Timber.tag(TAG).i(
                                    "event channel idle ${EVENT_READ_TIMEOUT_MS}ms, tolerated (bulk=${bulkDepth.get()})"
                                )
                                eventLogger.event("event_idle_hold", "bulk" to bulkDepth.get())
                            }
                        }

                        is EventStreamPump.Outcome.Partial -> {
                            // 包读到一半才超时：TCP 流已经错位，与闸门无关，只能重开连接。
                            // 旧实现同样判死，只是原因码笼统成 event_read_timeout。
                            markLinkError("event_partial_read")
                            break
                        }

                        is EventStreamPump.Outcome.IoError -> {
                            // 线真断了，不是话说不清 —— 与闸门无关，旧行为也是判死
                            Timber.tag(TAG).w("event channel IO error: ${outcome.detail}")
                            markLinkError("event_read_error")
                            break
                        }

                        is EventStreamPump.Outcome.Closed -> {
                            if (silenceHold) markLinkError("event_peer_closed")
                            break
                        }

                        is EventStreamPump.Outcome.BadFrame -> {
                            if (silenceHold) markLinkError("event_${outcome.reason}")
                            break
                        }

                        is EventStreamPump.Outcome.Unparsable -> {
                            if (!silenceHold) break
                            // 帧完整、只是这类包解不出来：流没坏，跳过它比杀连接贴近事实
                            unparsable++
                            Timber.tag(TAG).w(
                                "event packet type=0x${outcome.type.toString(16)} skipped ($unparsable total)"
                            )
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 正常取消（关会话/停止服务）：不算链路错误，直接静默退出
                Timber.tag(TAG).d("Event listener cancelled")
            } catch (e: Exception) {
                // 只剩回写 Pong 这类泵管不到的动作会走到这里，判死口径与 v2.3.2 一致
                if (isActive) {
                    Timber.tag(TAG).w("Event listener error (${e.message})")
                    markLinkError("event_read_error")
                }
            }
        }
    }
}

/**
 * PTP 会话状态
 */
enum class PtpSessionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

/**
 * PTP 事件
 */
data class PtpEvent(
    val eventCode: Int,
    val transactionId: Int,
    val parameters: List<Int>
)

/**
 * PTP 数据命令结果
 */
sealed class PtpDataResult {
    data class Success(val data: ByteArray, val response: CommandResponsePacket) : PtpDataResult()
    data class Failure(val response: CommandResponsePacket) : PtpDataResult()
}

/**
 * STA 主机注册结果（式 host registration）
 */
sealed class HostRegistrationResult {
    /** 注册成功：相机已记住本机 GUID，切 STA 模式后可正常连接 */
    data object Success : HostRegistrationResult()

    /** 注册失败：[phase] 为失败的阶段（prepare/confirm），[detail] 为用户可读的说明；
     *  [initFailReason] 仅握手被 InitFail 拒绝时非空（FR-32：reason=1 冷却判据）。 */
    data class Failure(val phase: String, val detail: String, val initFailReason: Int? = null) : HostRegistrationResult()
}
