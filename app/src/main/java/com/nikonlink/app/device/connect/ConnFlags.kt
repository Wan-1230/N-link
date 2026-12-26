package com.nikonlink.app.device.connect

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * v2.2 连接改造的运行时开关（回退闸门）。
 *
 * 每一项都可以单独关掉而不必回装旧包：设置页 →「连接实验开关」。
 * 关掉后走 v2.1.1 的原路径，用于「新逻辑在某些机型上反而更差」时快速定位。
 * 三级回退：① 这里的开关；② 逐项 git revert；③ dist/ 里的 v2.1.1-release.apk。
 */
@Singleton
class ConnFlags @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val PREFS_NAME = "nl_settings"

        /** AP：从已连网络的网关/DHCP 学出相机地址（替代硬编码 192.168.1.1 单点） */
        const val AP_GATEWAY = "conn22_ap_gateway"

        /** AP：不依赖 BLE 凭证也能连——手机已连相机热点时直接走网关学习 */
        const val AP_BLELESS = "conn22_ap_bleless"

        /** AP：requestNetwork 交给系统超时，并在释放后留最小间隔再重请求 */
        const val AP_SPECIFIER = "conn22_ap_specifier"

        /** 全局：一轮连接的重试预算（防 AOSP 把反复失败的热点列入禁用） */
        const val ATTEMPT_BUDGET = "conn22_attempt_budget"

        /** STA：网段盲扫只做 TCP 连接，握手留给最终候选 */
        const val STA_TCP_ONLY = "conn22_sta_tcp_only"

        /**
         * v2.5 FR-02：STA 侧网络动作一律带显式超时。
         *
         * 关掉 = 回到 v2.3.1 的行为：非配对模式下 event 通道 `soTimeout = 0`、
         * `requestNetwork` 不给系统超时。相机接了 TCP 却不回 InitEventAck 时，
         * 整条连接会永久挂在阻塞 read 上（阻塞读不是挂起点，generation 校验轮不到执行）。
         */
        const val STA_TIMEOUTS = "v25_sta_timeouts"

        /**
         * v2.5 FR-06：主机注册结果由**机身证据**决定，不是一次写入的布尔。
         *
         * 相机对握手回了 InitFail（= 明确不信任本机）时，把「已注册」从「声称」退回「未确认」，
         * 否则注册按钮从此永远亮着「已成功」，而用户下一次 STA 连接照样被拒。
         * 关掉 = 回到 v2.3.1 行为（ConfirmHost 回过一次 OK 就长期记为已注册）。
         */
        const val HOSTREG_VERIFY = "v25_hostreg_verify"

        /**
         * v2.5 FR-04：批量传输期间容忍 event 通道**静默**，不再拿读超时判死链路。
         *
         * 真机语义：相机在传大文件时会把固件注意力给命令通道，event 通道长时间一个字节
         * 不来是**正常**的（见 `PtpSessionManager` 心跳里 G7 那段注释）。旧实现在 event
         * 读取抛 `SocketTimeoutException` 时一律 `markLinkError("event_read_timeout")`，
         * 于是"下载一张 60MB 的 RAW"会自己把链路掐了——周期性掉线最像样的那条假设。
         *
         * **默认关**（核心区）。只放行"一个字节都没读到"的那种超时；
         * 包读到一半才超时属于流错位，开不开都要判死，这条不由本闸门决定。
         */
        const val EVENT_SILENCE_HOLD = "v25_event_silence_hold"

        // ── v2.6 连接链路可观测性与首连成功率（PRD v2.6 §五）─────────────────

        /**
         * FR-19：一次用户意图 = 一个 generation。
         *
         * v2.3.2 的幂等守卫只判 `connector.isActive`，而 `learnFirst` 分支要先跑
         * ~2.4s 的网关学习才碰到 connector，那段窗口里任何重入都放行；重入又用
         * `pairingJob = launch{...}` **覆盖而不取消**旧 job → 孤儿协程各自发起一代连接。
         * 真机日志：4.9s 内 22 条 `sta_try`，45 个连接样本里 36 个（80%）是 `superseded`。
         * 关掉 = 回到 v2.3.2 的守卫。
         */
        const val CONN_SERIALIZE = "v26_conn_serialize"

        /**
         * FR-20：绑网前必须确认这张网的链路地址覆盖相机 IP。
         *
         * v2.3.2 的三路选网在子网不匹配时都会"退而求其次"返回任意 WiFi，然后把
         * **整个进程**绑上去 —— 而 `in_subnet` 诊断只在拿不到 Network 的分支里打，
         * 绑错网时日志一片安静。真机日志：某台机器 6/6 次 `tcp_timeout`，
         * 一条 `sta_fallback` 都没有，socket 全部 1.3s 内秒失败。
         * 关掉 = 回到"任意 WiFi 也绑"。
         */
        const val BIND_SUBNET_CHECK = "v26_bind_subnet_check"

        /**
         * FR-21：一次连接对机身 15740 的探测次数收敛。
         *
         * 尼康机身同时只接受一个 PTP/IP 客户端，而我们一次"点连接"要发 20 次量级的
         * TCP 探测（网关 1 + 出厂兜底 4 + 每轮 preconnect 2 + 每轮失败后 1 + 真实 2，
         * ×3 轮）。代码自己的注释记着实测：探测留下的半开会话要 **~35s** 才被机身收掉，
         * 而 `PROBE_SETTLE_MS` 只有 400ms。真机日志：第一次探通，之后 4 分钟全 `probe=rejected`。
         * 关掉 = 回到 v2.3.2 的探测密度。
         */
        const val PROBE_BUDGET = "v26_probe_budget"

        /**
         * FR-22：`camera_unreachable` 提前收口要同时满足"已经等够了"。
         *
         * 真机日志：失败恒定 20.1~21.4s 收口（n=6），而同型链路成功要 26.4~181.3s（n=4）。
         * **成功所需时间 > 放弃预算** —— 这是"老版本能连、新版本连不上"最省假设的解释
         * （v1.3.1 既无 `UNREACHABLE_GIVE_UP` 也无 `RETRY_BUDGET`，跑满 10 次退避）。
         * 关掉 = 连续 3 次不可达立即收口，不看累计等待。
         */
        const val GIVEUP_FLOOR = "v26_giveup_floor"

        /**
         * FR-23：「类 WiFi 的本地接口」要排除蜂窝与 VPN。
         *
         * v2.3.2 的实现是 `localAddresses().isNotEmpty()`，于是 `ccmni4`（蜂窝）、
         * `vgate0`（VPN）都算数 → 手机 WiFi 没连上时也判为"有本地网络"→ 走默认路由
         * 把 socket 打进蜂窝黑洞。真机日志：15/15 次 `sta_fallback` 全部
         * `in_subnet=false`，`in_subnet=true` 出现 **0** 次。
         * 关掉 = 回到"任意非回环 IPv4 即算类 WiFi"（v2.0.1 修 RC-0 时的粗判据）。
         */
        const val IFACE_CLASSIFY = "v26_iface_classify"

        /**
         * FR-24：预检分「硬阻断」与「软告警」，软告警不受"已在相机热点上"豁免。
         *
         * v2.3.2 在 `isOnCameraAp()` 为真时**跳过全部预检**，包括 VPN 与「避开不良网络」
         * 两项 —— 而恰恰是在相机热点上，这两项才是致败因素（日志里那台机器就有 `vgate0`）。
         * 关掉 = 回到"热点上什么都不查"。
         */
        const val PREFLIGHT_SOFT = "v26_preflight_soft"

        /**
         * FR-26a：收到 `InitFail` 就把当前地址认定为真实相机 IP。
         *
         * 依据：`InitFail` 是**机身自己发出来的 PTP/IP 包**，能收到它就说明这个地址上
         * 确实有一台尼康相机在应答，只是不认本机这个客户端 —— 这比"TCP 端口开着"强得多。
         * 旧实现只在整条连接成功时才提升 `realCameraIp`，于是被拒的地址一律不记，
         * App 重启后回落到硬编码 192.168.1.1：真机日志 01:11:07→01:11:31 对
         * 192.168.1.1 / 192.168.0.1 / 192.168.3.1 / 10.0.0.1 各探一次全 TIMEOUT，
         * 再加一次 30s socket 超时，而相机其实一直在 10.184.219.14。
         *
         * 关掉 = 只有整条连接成功才记地址（v2.3.2 行为）。
         */
        const val IP_PROMOTE = "v26_ip_promote"

        /**
         * FR-26b：USB 机身**完全不应答**时跳过「残留会话恢复」。
         *
         * 恢复的前提是"机身在、只是上一次的会话没关干净"；不应答说明它压根没在处理 PTP，
         * 对它再发 CloseSession + DeviceReady 只是把两次读超时串起来。
         * 真机证据：25 次 `stale_session_recovery` 全部失败、0 次成功；
         * 历史上连成功的那几次 OpenSession 只用 5ms，失败的每次 16s 读超时，
         * 加上这一步把单次失败从 16s 拖到 31s（01:08:38→01:09:09 实测）。
         *
         * 关掉 = 无论有没有应答都做残留会话恢复（v1.3.0 行为）。
         */
        const val USB_SKIP_RECOVERY = "v26_usb_skip_recovery"

        /**
         * FR-27：USB 自动重连的退避要**跨轮次单调变长**。
         *
         * 关掉 = 每轮都从 1000ms 重新开始（v2.2~v2.3.2 的实际行为）。
         * 真机实测代价：273 秒内重连 45 次，每次都要 open 设备两遍并在机身 PTP
         * 会话还活着的时候 `releaseInterface` + `close()`。
         */
        const val USB_RECONNECT_RAMP = "v26_usb_reconnect_ramp"

        /**
         * FR-28①：`claimInterface()` 的**返回值**必须当判据用。
         *
         * 本机 android.jar（compileSdk 35）实证：`public boolean claimInterface(UsbInterface, boolean)`
         * —— 它返回布尔、**不抛异常**。旧写法 `runCatching { claimInterface(...) }.onFailure { … }`
         * 结构上只能接住异常，claim 返回 false 时 `onFailure` 永不触发，于是带着一个没claim成功的
         * 接口往下走、照样发 OpenSession。表现与用户报的一模一样：
         * `usb_open ok=true` 之后「机身一个字节都不回」。
         *
         * 关掉 = 回到"返回值丢掉"的旧写法（v1.3.1~v2.6.0 的实际行为）。
         */
        const val USB_CLAIM_CHECK = "v28_usb_claim_check"
        /**
         * FR-28②：命令阶段的 bulkTransfer 要按**写全长度**判成败，不是只判 `< 0`。
         *
         * `bulkTransfer` 返回实际传输字节数：返回 0（超时未写入）或短写时，旧判据 `< 0`
         * 一律放过，于是"根本没送到相机"被记成"送出去了但机身不回"，接下来必然是
         * 5000ms 读超时 —— 这正是日志里那 30 多次 `usb_open → usb_session` 间隔 5.0~5.2s 的成因。
         *
         * 关掉 = 只把负值当失败（v2.6.0 行为）。
         */
        const val USB_WRITE_STRICT = "v28_usb_write_strict"

        /**
         * FR-28③：OpenSession 允许一次重试，从而走到既有的 clearHalt 恢复路径。
         *
         * `transact` 只在第 2 次尝试前调 `clearHaltBothEndpoints()`（:737），而 OpenSession
         * 原来 `retryOnTimeout=false` → `maxAttempts=1` → 失败路径**一次都不清 stall、不排空**。
         * 上一轮残留在管道里的容器会被本轮第一读捞到 → txid mismatch → 又是 null，
         * 于是"机身不回"会被自己的失步永久锁住。
         * OpenSession 无副作用（且 `SESSION_ALREADY_OPEN` 已被当作成功），重试是安全的。
         *
         * 关掉 = OpenSession 只发一次（v2.6.0 行为）。
         */
        const val USB_OPENSESSION_RETRY = "v28_usb_opensession_retry"

        /**
         * FR-28④：拆 USB 链路之前，先给机身发一次 CloseSession(0x1003)。
         *
         * 各家现成实现中**都有** CloseSession（有的还额外提供了 `CloseSessionCommand`
         * 第三方那套 SDK 甚至有品牌专用的 `NikonCloseSessionAction` 与 `CloseSessionCommand`），
         * 而我们的正常拆链路路径（保活判死 → ERROR → 下一轮 `disconnect(silent=true)`）
         * 只做 `releaseInterface` + `connection.close()`，**一个字节都不告诉机身** ——
         * 于是机身认为会话还在自己手里，下一次 OpenSession 没人应答。
         *
         * 超时单独压到 1200ms 且结果不参与判定（这一步只是尽力而为）。
         * 关掉 = 拆链路不发 CloseSession（v2.6.0 行为）。
         */
        const val USB_CLOSE_SESSION_ON_TEARDOWN = "v28_usb_close_session"

        // ── v2.6.3 STA 注册链路加固（见 docs/STA注册失败-根因分析与优化方案.md §4）──
        //
        // 三条**默认关**：它们改的是"失败之后如何解释与如何少走弯路"，不解决注册本身
        // 成功与否。默认关 = 与 v2.6.2 逐位等价，真机验证过再逐个打开。

        /**
         * R1：按 InitFail **原因**决定怎么引导，而不是一律"需要注册"。
         *
         * 原实现把所有 InitFail 都当作"相机不认本机"→ 置 `staRegisterNeeded`。
         * 但 reason=1 是 `connection_in_use`（机身唯一的 PTP/IP 客户端槽还被上一代
         * 会话的尸体占着），正确动作是**等十几秒重试**，不是让用户去点注册 ——
         * 2026-09-30 那份日志里 15:50:24 的 `fail_reason=1` 正是这种，用户被引导去
         * 注册，而相机当时根本不在配置向导，注册必然被 0x201F 拒。
         *
         * 打开后：reason=1 → 只提示"相机正忙"；reason=2 → 才置需要注册；
         * reason=3 → 直接视为已注册。
         */
        const val HOSTREG_HINT_V2 = "v263_hostreg_hint_v2"

        /**
         * R2：注册前先用 `GetDeviceInfo` 的 `OperationsSupported` 检查相机**当前模式**
         * 支不支持主机注册（0x952B）。
         *
         * 机身 AP（连接至智能设备）与主机配置向导**都在 192.168.1.1
         * 提供 PTP/IP**，但只有向导接受 0x952B。原实现不看这个，直接盲发 → 拿到
         * 0x201F 之后只能给一句笼统的"请确认相机屏幕处于可接受连接的画面"。
         * 打开后：不支持就**不发**，直接给出"相机不在主机配置向导"的明确结论，
         * 并把 SupportedOperations 摘要写进 I/O 日志。
         */
        const val HOSTREG_PRECHECK = "v263_hostreg_precheck"

        /**
         * R4：STA 预连接探测会掉进**蜂窝黑洞**时直接判不可达，不再发 socket。
         *
         * 2026-09-30 日志：手机已离开相机热点（`ifaces=ap0+ccmni4`，无 192.168.1.x），
         * App 仍对 192.168.1.1 从 `/10.56.31.140`（ccmni4 蜂窝）发起连接，
         * 15:50:45 空转到 15:51:38（约 53s）才等到手机回连相机热点。
         * 蜂窝口上打私网地址是纯浪费 —— 它是黑洞，既不 RST 也不可达。
         *
         * **v2.6.6 FR-29⑤：判据换过，原来那版不能开。**
         * v2.6.3 用 `localInterfaces.subnetsContain(host)`，而 PRD §13.3 已用真机数据证明
         * 这个来源在本项目主力机（vivo V2509A）上是**假阴性**：`localAddresses()` 看不见
         * 实际承载相机流量的接口（只列出 `ap0` + `ccmni4`），同一次连接在 `in_subnet=false`
         * 的情况下于 12:39:56 成功。以它为据硬拦截 = 把能连上的场景判死（§13.3 撤销 S3 同理）。
         * 现改走 `ConnectivityManager`（FR-23 已确立为主判据；同一份日志里 `net_bind covers=true`
         * 判定正确）：只有"默认路由在蜂窝 **且** 没有任何 WiFi 覆盖相机地址"才算黑洞。
         * 见 `WifiNetworkMonitor.probeWouldUseCellular` / 纯函数 `cellularBlackhole`。
         */
        const val STA_SKIP_CELLULAR = "v263_sta_skip_cellular"

        /**
         * v2.6.4 **AP 空闲断链修复**（修复项，默认开）。
         *
         * 现象：AP 连上后静置 2~7 分钟，相机自己把 PTP/IP 会话关掉
         * （2026-10-01 日志：01:09:00 最后一次下载 → 01:15:27 `ping_write_failed`
         * + `event_read_error` → `network_lost`）。
         *
         * 原因：相机侧的会话空闲计时器看的是 **PTP 命令**活动，不是 PTP/IP 传输层的
         * Ping（type 13）。我们的保活为了"把命令通道完全留给业务"，只发 Ping，
         * 于是相机认为这个客户端一直在空转，到点就断。Ping 只能发现 TCP 半开，
         * 刷新不了相机的计时器 —— 两件事不能互相替代。
         *
         * 打开后：命令通道空闲超过 60s 且不在批量传输中，补一条最轻量的
         * `DeviceReady`，把相机的空闲计时器拨回去。**批量传输期间一律不发**
         * （那时命令通道本来就在忙，相机也不会判空闲）。
         * 关掉 = 回到 v2.6.3 的"只发 Ping"（会在数分钟后断链）。
         */
        const val SESSION_IDLE_REFRESH = "v264_session_idle_refresh"

        /**
         * FR-32：扫描强候选命中即早退（命中后 1.5s 宽限再收工）。
         *
         * 默认**关**：2026-10-02 坏包（FR-31 全量）真机回归后随 FR-31① 一起回退过一轮；
         * 重落地时先以闸门形式进包，真机证明「多相机列表不漏列」后再转默认开。
         * 注册发现路径（FR-30 自主注册）显式请求 earlyExit，同样受本闸控制。
         */
        const val STA_SCAN_EARLY_EXIT = "v32_scan_early_exit"

        /**
         * FR-32：注册收到 InitFail reason=1（槽位被占）后冷却 35s 才允许再次发现+注册。
         *
         * 机身收回半开会话要几十秒（FR-21 实测）；2026-10-02 真机连轰 4 次 reason=1
         * 期间相机向导进入失败态（用户目视「连接失败」并关热点）。冷却把"连点重复
         * 已知结论"换成一次明确等待。
         */
        const val STA_REG_REASON1_COOLDOWN = "v32_reg_reason1_cooldown"

        /**
         * FR-32：链路层/opcode 诊断（net_bind 带 ifaces、net_unbind、建链后 15s
         * `sta_ifaces` 采样、`ptp_tx` opcode+响应码）。**纯日志、零行为变化**：
         * 2026-10-02 的悬案「谁杀了 wlan0（我们的 bind / vivo / 相机 AP 周期）」
         * 与「相机断热点前我们最后发了哪条包」只有这组字段能回答。
         */
        const val STA_LINK_DIAG = "v32_link_diag"

        /**
         * FR-33 C1/C2：STA/AP 的网络请求去掉 `NET_CAPABILITY_INTERNET`（local-only），
         * 并把注册提前到快路径判定之前，让会话期间始终有一个 NetworkRequest 在册。
         *
         * 根因链（docs/非上网热点被系统回收-根因与修复方案-2026-10-02.md）：相机热点无互联网，
         * 验证失败后系统剥掉 INTERNET capability → 默认请求匹配不上 → 不构成持有 →
         * ConnectivityService 回收「非默认且无持有」的网络 → 链路被踢 → 相机显示「无法连接」
         * 并关热点。同类产品三家 dex 静态分析均为 `removeCapability(12)`（§8 方法级实锤）。
         * 关闸 = 回到旧请求构造与快路径零注册，逐位等价 v2.6.1。
         */
        const val STA_LOCAL_ONLY_REQUEST = "v33_local_only_request"

        // ── FR-39 同一路由器 STA（docs/STA同一路由器连接失败-根因分析与优化-2026-10-24.md）──
        // 三条全部默认开、**不进 LOCKED**：本轮是行为修正但依赖真机回归，
        // 逐条可关闸回退（关 = 与 v3.4.2 逐位等价），也可用总闸一键回退。

        /**
         * FR-39①：InitFail(reason=1) **持续被拒**时升级为「需主机注册」引导。
         *
         * 现状（v3.4.3 缺陷）：reason=1 被 [StaFailureClass] 一律归类为
         * BUSY_OTHER_CLIENT（"连接位被占用，请在其它设备断开"），且
         * [ConnectionManager] 的 HOSTREG_HINT_V2 分支只说"相机正忙，自动重试"。
         * 但对同类控制应用的协议分析确认 reason=1 的主语义是
         * **"相机拒绝客户端 GUID：不在配对模式 / 未授权主机"** —— 同一路由器
         * 场景相机走「连接至 PC」向导新建配置文件后，必须重新完成 0x952B/0x935A
         * 主机注册，否则每次 InitCommand 都被 reason=1 拒掉，且**等待不会自愈**。
         *
         * 分诊口径（不盲改 reason=1 语义，兼顾本仓真机日志里的槽位回收形态）：
         * 连续 ≥[WifiDirectConnector.INITFAIL1_STREAK] 次且距首次 ≥45s 仍 reason=1
         * —— 槽位半开回收按 FR-21 实测 ~35s 内完成，跨过该窗口仍在拒 = 授权问题。
         * 升级动作只改**引导**（提示注册 + 撤销注册声称 + 失败文案），不动重试节奏。
         * 关闸 = 旧文案逐位不变。
         */
        const val STA_INITFAIL1_HOSTREG = "v343_initfail1_hostreg"

        /**
         * FR-39②：主机注册声称**按网段**存储与校验，不再是一枚全局布尔。
         *
         * 现状：`sta_host_registered` 一次性置位后永不区分网络 —— 手机热点场景
         * 注册过一次，切到"同一 WiFi"（相机在路由器上新建了配置文件）后按钮
         * 仍显示"已注册"，用户得不到"换了网络要重新注册"的任何信号。
         * 打开后：注册成功时顺手记下相机 IP 的 /24 前缀；连接发起时若目标
         * 前缀与记录不符 → 重新亮起"需要注册"提示（不拦连接，只改引导）。
         * 脱敏边界：只存 IP 前缀（日志口径同 `ifaces=`，允许），不存 SSID/BSSID。
         * 关闸 = 全局布尔旧口径。
         */
        const val STA_HOSTREG_NET_SCOPED = "v343_hostreg_net_scoped"

        /**
         * FR-39③：网络申请形状按拓扑分流 —— 路由器 WiFi 用**普通** WIFI 请求。
         *
         * 现状：FR-33 的 local-only 请求（removeCapability(INTERNET)）在
         * **有互联网能力**的路由器 WiFi 上永远不匹配 —— 同一路由器拓扑下，
         * "会话持有"请求整个会话匹配不到任何网络：onAvailable/onLost 一次不来
         * （掉线检测对该拓扑全盲，只剩 socket 错误兜底），系统对这张网也
         * 不构成"有 App 在用"的持有（路由器无外网/未通过验证时可能被拆）。
         * 同类实现对无互联网的相机网络使用 removeCapability(12)；
         * 共享路由器拓扑则单独绑定"当前局域网 Wi-Fi"（按拓扑分类处理）。
         * 打开后：快路径能匹配到 WiFi 网络时改注册普通 TRANSPORT_WIFI 请求
         * （相机 AP / 热点拓扑维持 local-only 不变）。关闸 = 旧形状逐位不变。
         */
        const val STA_ROUTER_NET_HOLD = "v343_router_net_hold"

        // ── FR-34 AP 一键连接与失败归因第二轮（docs/AP连接失败与策略分析-2026-10-02.md）──

        /**
         * FR-34①：AP 模式点「连接相机」不再要求先扫描。
         *
         * 无候选时：已在相机热点 → 直接以兜底地址起轮次（learnFirst 会学网关）；
         * 不在 → 拉起系统 WLAN 面板（`Settings.Panel.ACTION_WIFI`，dex `1ca886`
         * 同款标准化入口，绕开 OEM 全设置页深链），回连命中相机热点后自动起轮次。
         * 关闸 = 回到「无候选弹手动 IP 框」。
         */
        const val AP_ONE_TAP = "v34_ap_one_tap"

        /**
         * FR-34②：已在相机热点上时网关学习走快路径。
         *
         * 「网关就是相机」是 AP 的定义，手机就在热点上时不需要第二次采样、
         * 也不需要 TCP 筛探（筛探还会占机身唯一的 PTP/IP 槽，FR-21 实测收回要 ~35s）。
         * DISCOVER 实测 2335ms → ~1200ms（对齐 固定 1200ms readiness）。
         * 关闸 = 双采样 + 筛探的 v2.6.1 行为。
         */
        const val AP_GW_FASTPATH = "v34_ap_gw_fastpath"

        /**
         * FR-34③：没有 Network 句柄（默认路由 lane）时套接字连接超时 30s → 8s。
         *
         * 真机日志（2026-10-02 R5）：wlan0 已掉，3 次 30s 级超时从蜂窝
         * /10.115.218.201 打出 ≈73s 纯空转；绑网 lane 保持 30s 不动
         * （FR-22 的教训：慢成功 26.4~181.3s 都发生在有句柄的路径上）。
         * 全程 6000ms（其日志「after 6000ms」）。
         */
        const val STA_LANE_TIMEOUT = "v34_lane_timeout"

        /**
         * FR-34④：连接轮次的持有请求改为「会话制」而非「4s 窗口制」。
         *
         * 真机日志：net_req 三次在回连发生**之前**过期（14:28:08 / 14:28:48 / 14:30:19），
         * 回连瞬间没有任何 NetworkRequest 在册 → 系统对这张非默认网想拆就拆。
         * 打开后：AP/STA 连接轮次的请求不带系统超时注册，超时出口不注销、
         * 下一次 acquire 直接复用在册回调；会话 teardown 统一释放。
         * 关闸 = v33 的窗口制（3~4s 到期即撤）。
         */
        const val STA_SESSION_HOLD = "v34_session_hold"

        /**
         * FR-34⑤：默认路由回落前，若本机已无任何类 WiFi 接口，先等回连而不是烧 socket。
         *
         * R5 的 73s 蜂窝空转 + R2 恢复轮的 30s 超时都是同一件事：wlan0 不在位时
         * 私网地址的 socket 必然沉进蜂窝黑洞，等 8s 让系统自动回连是更便宜的动作。
         * 关闸 = 直接走默认路由发 socket（v2.6.1 行为）。
         */
        const val STA_WLAN_WAIT = "v34_wlan_wait"

        /**
         * FR-34⑥：空闲刷新从 60s 收紧到 10s（沿用 v2.6.4 的 DeviceReady 通道）。
         *
         * 2026-10-02 R1：建立后命令通道零流量 14s 即 event_read_error —— 60s 档的
         * 空闲刷新对这个速度死亡的会话完全够不着。10s 档让"连上没干活"的会话
         * 在机身判空闲前至少拨表 1 次。批量传输期间照旧不发。
         * 关闸 = v2.6.4 的 60s 档。
         */
        const val STA_FAST_IDLE_REFRESH = "v34_fast_idle_refresh"

        /**
         * FR-34⑦（P1 诊断）：WLAN 掉线时把系统广播实际携带的原因字段落进日志。
         *
         * 悬案「谁砍的 wlan0」的判别器。AOSP API 30+ 在 `NETWORK_STATE_CHANGED_ACTION`
         * 上挂过 reason/disconnect-type 类 extras，但全部是 @SystemApi/@hide，
         * 普通 App 实际能收到哪些**无法离线核实**（android-35 jar 已逐一核对）——
         * 所以实现取"枚举键名含 reason/disconnect/error 的整数字段"的自证式采集，
         * 第一次真机掉线即可定谳该 ROM 下发了什么。纯日志、零行为变化。
         */
        const val WLAN_DROP_REASON = "v34_drop_reason"

        /**
         * FR-35①：面板/specifier 回连后的「手机已挂上热点」判定放宽，不再只认 SSID。
         *
         * FR-34① 的自动起轮要求 `isOnCameraAp()`（SSID 以 NIKON 开头），两处必然落空：
         * Android 13+ 未授予「附近的设备」→ SSID 读回 `<unknown ssid>`；机身热点名被用户
         * 改过 → 不匹配规则。结果是「拉起面板→用户点了热点→回 App 什么都不发生」，
         * 而且武装标记不消费、再点还是弹面板，用户只能退回扫描（核查 2026-10-03）。
         * 打开后只在**武装状态下**放宽为「有 WiFi 网络且其网关是私网 IPv4」——
         * 那一下用户点的就是他要连的热点；误判代价是多起一轮打向私网的 AP 连接，
         * 由漏斗结论收口，不会挂死。首次点按的分流仍用严格的 SSID 判定。
         * 关闸 = FR-34 的纯 SSID 判定。
         */
        const val AP_JOINED_LOOSE = "v35_ap_joined_loose"

        /**
         * FR-38：AP 轮次改用短时序档（2026-10-03 实测标定）——绑网 8s、每次尝试前
         * 路由复查、复查失败重绑 2.5s+450ms、双通道至多 2 次（间隔 7s）、TCP connect 6s、
         * 失败按探测档位分级出文案。只在 AP 链路（learnFirst 起轮）生效，STA 轮次不受影响。
         * 关闸 = 回到 STA 同款的 10 次退避长轮次。
         */
        const val AP_ZDROP_TIMING = "v38_ap_zdrop_timing"

        /**
         * 工作树 kit 移植（参考实现诊断实证）：会话建立序对齐参考实现——
         * OpenSession(随机会话号) 先于 GetDeviceInfo。随机会话号避免与相机残留会话冲突。
         * 开 = 参考实现序；关 = Fix P0-2 序（GetDeviceInfo 先行 + OpenSession 固定 1）。
         * 默认关：保持现行为逐位等价，真机二分对比后再决定是否转默认开。
         */
        const val AP_ZDROP_SESSION = "v39_ap_zdrop_session"

        /**
         * FR-35②：手上有 BLE 下发的 WiFi 凭证时，点「连接相机」直接免面板一键连。
         *
         * 复用 v2.2 就实现的 [android.net.wifi.WifiNetworkSpecifier] 通路
         * （`wifi-ap/WifiManager.kt` 的 `buildCameraApRequest`）：系统只弹一次
         * 「允许连接该网络」确认框，用户不必再进 WLAN 列表翻 NIKON_xxx。
         * 与面板路径的差别是它不依赖 SSID 可读、也不受热点改名影响（凭证自带名字与密码）。
         * 失败/超时/无凭证 → 回落 FR-34 的系统面板，不会白点。
         * 注：这条通路自带代价 —— 系统确认框必须由用户点一次「允许」，专属网络也随请求注销即断，
         * 免确认自动连网对普通应用并不可得。属于本项目自己的增量做法，因此单独设闸。
         * 关闸 = 一律走面板。
         */
        const val AP_CRED_SPECIFIER = "v35_ap_cred_specifier"

        /**
         * FR-37：让设备页选的 STA 架构（PTP/IP 直连 / FTP 推送收图）真的决定连接行为。
         *
         * 现状是 `AppSettings.staArchitecture` **全仓只有 UI 读**（切换页签显隐），
         * 连接层从来不看它：选了「FTP 推送」之后，重连触发、状态机闭环、配对恢复、
         * 健康探针仍然会自动发 PTP/IP InitCommand 敲机身 —— 而机身只有一个 PTP/IP 客户端槽，
         * 被敲门时正在 FTP 向导里等推送的相机会被打断（本仓 FR-21/FR-30 反复实测的单槽行为）。
         * 用户侧观感就是「切了模式没切，App 还是直接连相机」。
         *
         * 打开后：**自动**发起的 WiFi 连接（caller ≠ USER_TAP）在 FTP 架构下直接跳过并记
         * `arch_skip` 事件；用户明确点「连接」的仍放行 —— 监看与相册只有 PTP 能做，
         * 不能因为选了 FTP 架构就把它们关掉。
         * 关闸 = 架构选择继续只影响界面（v3.0.0 行为）。
         */
        const val STA_ARCH_GATE = "v37_sta_arch_gate"

        /**
         * 批次 C-N1（2026-10-12 vivo V2509A + Z 50Ⅱ AP 日志取证）：
         * **纯观测修复**，不改任何连接行为。
         *
         * 现场：每轮 AP 失败后 1~4 秒，失败路径自己发起的那次
         * `conn_attempt caller=reconnect_trigger` 会被兜底地址冷却拦掉
         * （`connect_ignored reason=fallback_cooldown waited_s=1/2/4/8` 四次全中）。
         * 但拦截发生在 `funnel.begin()` **之后**、且这个分支直接 `return`，
         * 于是那枚漏斗轮次永远没有 `fail()` —— 它一直挂到用户的下一次点击才被顶掉，
         * 落成一个没有任何内容的幽灵样本：
         * `conn_result stage=INTENT ms=59144 reason=superseded probes=0 revisits=0`
         * （另有 57770 / 5553 / 6652ms 三条）。
         * 代价是指标基线里 25 个样本有 4 个（16%）是这种空壳，
         * 「p50/p95 分阶段耗时」被它们拉偏，而排查时又要先分辨哪些轮次真的跑过。
         * 关闸 = 恢复「拦截不收口」，幽灵样本回归。
         */
        const val FUNNEL_CLOSE_ON_IGNORE = "v40_funnel_close_on_ignore"

        /**
         * 批次 C-N2（同源取证）：**「手机当时不在相机网上」不该算作「地址是猜的」**。
         *
         * [FALLBACK_COOLDOWN_MS]（180s）的设计前提是 v2.6.4 那条：STA 场景拿默认
         * 192.168.1.1 盲猜，每轮烧 157 秒撞蜂窝黑洞。可 AP 场景里 192.168.1.1
         * 不是猜的 —— 它就是相机自己任的网关（`ap_gateway host=192.168.1.1 stable=true
         * source=gateway-fast`），而失败原因是手机掉线（`no_wifi_network`）或 DHCP 还没
         * 拿到地址（`bind_failed`），这两类失败**一次都没碰到相机地址**，
         * 攒不出「这个地址是错的」任何证据。
         * 现状却照样记 `lastFallbackFailAt`，于是失败路径自己发出的那次自动重连
         * 被 180 秒冷却拦死，四次全拦 —— 日志里三轮 28~32 秒的失败之后
         * **没有任何自动重试发生**，用户手动点击（豁免冷却）每次都立刻成功
         * （gen=5 全程 1751ms）。这就是「连不上、要反复点好几次」的直接成因。
         * 关闸 = 恢复「凡兜底地址失败一律记冷却」。
         */
        const val TOPO_FAIL_NO_COOLDOWN = "v40_topo_fail_no_cooldown"

        /**
         * 批次 C-N3（同源取证）：AP 拓扑下允许自动重发现**接续同一个地址**。
         *
         * `maybeAutoRediscover` 只接受 `it.ipAddress != failedHost` 的候选，
         * 前提是「失败的那个地址是错的，换一条才对」—— 这在 STA 里成立，
         * 在 AP 里恰好相反：相机自任网关，扫描发现的相机就是同一个 192.168.1.1。
         * 日志实锤：`auto_rediscover phase=miss n=1` —— 发现了 1 台相机，
         * 地址正是失败地址，被这条过滤直接丢掉，自动重连等于没跑。
         * 打开后仍要求两条硬前提：失败地址是兜底地址，且手机此刻就在相机热点上
         * （[com.nikonlink.app.device.wifi_ap.ApGatewayResolver.isOnApNetwork]），
         * 所以 STA 链路逐位不变；而「扫描当场发现相机在这个地址」是正向证据，
         * 不是盲猜重试。每轮会话仍只自动重发现一次（`autoRediscoveryUsed`）。
         * 关闸 = 恢复「必须换地址」。
         */
        const val AP_REDISCOVER_SAME_HOST = "v40_ap_rediscover_same_host"

        /**
         * 批次 C-N4（同源取证）：`ENONET` + 本机已无类 WiFi 接口 = 确定性掉线，
         * 立即收口，不再烧第二轮的等网与回连等待。
         *
         * 三轮 AP 失败（gen=1/2/3）形态完全一致：绑网成功后 3~7 秒，
         * socket 直接抛 `SocketException: socket failed: ENONET (Machine is not on
         * the network)`，此刻 `ifaces=` 是**空的** —— 手机已经不在任何网络上，
         * 不是相机不响应。可这一轮的判据要走到 attempt=2 才被采用：
         * 7 秒退避 + 8 秒等网 + 8 秒回连等待 ≈ 23 秒空转，用户看到 28~32 秒
         * 才知道「手机掉线了」。
         * 打开后 attempt=1 拿到这个组合判据就收口（约 8 秒），
         * 省下的时间交给 C-N2/C-N3 的自动重连去接住。
         * 代价：若手机在 7 秒内自己漫游回去，这一轮会提前判死一次 ——
         * 但 C-N2/C-N3 生效后紧接着就会自动重来，用户不需要点。
         * 只作用于 AP 档（[AP_ZDROP_TIMING] 开着），STA 长轮次不受影响。
         * 关闸 = 恢复「跑满 AP 两次尝试」。
         */
        const val AP_ENONET_FAST_CLOSE = "v40_ap_enonet_fast_close"

        /**
         * 批次 C-N5（同源取证）：**修一处缺陷** —— 自动重发现此前一辈子只跑一次。
         *
         * `ConnectionManager.autoRediscoveryUsed` 的注释承诺「USER_TAP 重新武装」，但全仓找不到复位点：
         * 它只在 `maybeAutoRediscover()` 里被置 true，从未写回 false。
         * 日志实锤：整份 vivo 日志里 `auto_rediscover phase=armed` **只有 1 条**
         * （16:21:38，当天第一次失败），随后 16:23:07 / 16:24:35 / 16:24:46 三次失败
         * 一条都没再发出 —— 不是判据不认，是这枚标志永远卡在 true。
         * 打开后在用户主动点连接（USER_TAP）真正起轮之前复位，让每次手动点击
         * 都换来一次自动重发现的机会；预算仍是「一轮一次」，不会与恢复循环互相拉扯。
         * 关闸 = 恢复「首次失败之后自动重发现永久停用」的现状。
         */
        const val AP_REDISCOVER_REARM = "v40_ap_rediscover_rearm"

        // ── AP 监看流畅度三条（2026-10-19）──────────────────────────────────
        //
        // 现场：AP 直连时监看明显卡顿，同一台手机改走 STA 就流畅。两条链路的
        // **渲染链完全相同**（LiveViewManager → LvFrameDecoder → ImageView），
        // 唯一差别在传输层实现：STA 走 PtpSessionManager，AP 走移植来的
        // ApPtpClient。逐项比对后找到三处只在 AP 侧缺失的差异，各自一条闸门。

        /**
         * AP 会话与监看期间持有 WiFi 高性能锁（与 STA 的 `WifiNetworkMonitor` 同档）。
         *
         * STA 从 v1.1.0 起就靠 `WIFI_MODE_FULL_HIGH_PERF` 覆盖整个会话
         * （`WifiNetworkMonitor.acquireLocks/retainLocks`，注释里写明「三方 APK 全部持有」）；
         * AP 路径（`NetworkBinder` → `ApPtpClient`）**一把锁都没有**。
         * 后果是相机热点没有外网、系统判定该网络空闲，Wi-Fi 很快进入省电模式，
         * 单帧（数百 KB）传输被 PS-Poll 周期切成几百毫秒一段 —— 表现就是画面一顿一顿，
         * 而 STA（路由器有外网 + 已持高性能锁）不会。
         * 打开后：会话期持 `WIFI_MODE_FULL_HIGH_PERF`，监看期再叠一把
         * `WIFI_MODE_FULL_LOW_LATENCY`（API 29+ 专为实时场景提供）。
         * 关闸 = 回到不持锁（AP 仍会进省电）。
         */
        const val AP_LV_WIFI_LOCK = "v340_ap_lv_wifi_lock"

        /**
         * AP 的 PTP/IP 套接字按 STA 的实测参数建链（接收 4MB / 发送 1MB / keepAlive）。
         *
         * `PtpSessionManager` 在建链前设 `receiveBufferSize = 4MB`，注释写明
         * 「必须在连接前设置才对 TCP 窗口协商生效」，这是 STA 传图吞吐的关键一环；
         * AP 的 `ApPtpClient.connect` 只设了 `soTimeout` 与 `tcpNoDelay`，**缓冲区留默认**。
         * 相机热点是 2.4GHz、RTT 与抖动都大于路由器，窗口偏小时单帧要分很多轮往返，
         * 帧间隔被拉长。打开后在建链前设同样的三件套。
         * 关闸 = 回到默认缓冲区。
         */
        const val AP_LV_SOCKET_TUNING = "v340_ap_lv_socket_tuning"

        /**
         * AP 取帧不再二次搬运（零拷贝数据阶段 + 不裁剪 JPEG）。
         *
         * 旧路径每帧要走三遍内存：`ByteArrayOutputStream` 边写边翻倍扩容（累计约 2× 帧长）、
         * `ApPtpWire.jpeg()` 正反扫两遍找 SOI/EOI、再 `copyOfRange` 拷一份。
         * 15fps × 数百 KB 就是每秒几十 MB 的无谓拷贝与 GC 压力，弱机上是可见的顿感。
         * 打开后：按 StartData 声明的长度**一次分配**、直接读进最终数组；
         * 且不再裁剪 JPEG —— 下游 `LvFrame.findJpegStart` 本来就会跳过数据阶段前缀，
         * 与 STA 通道（`PtpSessionManager.getLiveViewImage` 直接返回数据阶段）口径一致。
         * 关闸 = 回到旧的三次拷贝路径。
         */
        const val AP_LV_ZEROCOPY = "v340_ap_lv_zerocopy"

        /**
         * AP 取帧改为**连续拉取**（帧间隔 66ms → 8ms）。
         *
         * 2026-10-19 真机日志（Z50II + vivo V2509A）里 AP 监看 80 轮 / 22.8s ≈ 3.5fps，
         * 但单轮取帧 ≥66ms 的只占 61% —— 39% 的轮次能在 66ms 内拿到帧。
         * 带宽不足会是「每轮都慢」，这种一半快一半慢是**手机 Wi-Fi 省电**的形态：
         * 每取一帧空等 66ms，空口一闲驱动就进省电，下一帧的请求要等 DTIM 才发出去。
         * 用户指定的参考实现取的正是连续拉取（`delay(frame == null ? 100 : 10)`）。
         * 打开后 AP 侧空档压到 8ms，链路持续有流量；相机回重复帧由 `isSameFrame` 挡掉。
         * 关闸 = 回到 66ms 档（STA/USB 一直是 66ms，不受本闸门影响）。
         */
        const val AP_LV_CONTINUOUS_PULL = "v340_ap_lv_continuous_pull"

        /**
         * AP 监看**不再硬写尼康监看图像档位 0xD1AC=3**，对齐参考实现。
         *
         * 依据（2026-10-19）：参考实现 `_ref/NikonLink`（github.com/shixisheng6174-cmyk/NikonLink，
         * 本地 HEAD fd9dffa）的 AP 监看链路 `PtpIpClient.startLiveView/liveViewFrame` +
         * `RemoteViewModel.startPreview` **从头到尾没有写过 0xD1AC**，而且它既没有 WifiLock、
         * 也没调 socket 缓冲、每帧还要多两遍全量拷贝 —— 也就是说它在 AP 下流畅，
         * 靠的不是我们这轮加的那几项，而是**它没往链路上多塞东西**。
         *
         * 我们这边 `0xD1AC = byteArrayOf(3)` 是无条件写的，注释自承「3 的语义从未真机标定」
         * （`LiveViewManager.probeApLvProfile` 就是为这个补的只读回读）。若 3 是**较大档位**，
         * 那就是每帧字节数被我们主动抬上去 —— 而 AP 只有 2.4GHz、STA 走路由器，
         * 同一档位下 AP 的代价大得多。这与「AP 卡、STA 不卡」的分布吻合，
         * 且是 `AP_LV_WIFI_LOCK / SOCKET_TUNING / ZEROCOPY / CONTINUOUS_PULL`
         * 四项都没碰到的那一项。
         *
         * 打开后：AP 通道跳过这次写入，STA/USB **逐字节不变**（它们一直流畅，没有理由改）。
         * 关闸 = 回到「开播前硬写 0xD1AC=3」。
         * 风险与出口：若某机身确实要靠这一写才出 JPEG，表现为监看黑屏 + 取帧失败计数上升，
         * 关掉本闸门即回到现状；日志里 `lv_profile_write` 会记下本次到底写没写。
         */
        const val AP_LV_PROFILE_ALIGN = "v341_ap_lv_profile_align"

        /**
         * FR-64b：允许把 `.NP3` 优化校准写入机身槽位（C1–C9）。
         *
         * **默认开**（2026-12-26 按操作者指令）。这是**写侧**操作：会通过
         * `0x90CD`/`0x940E` 往机身写对象，写入前后各读一次做校验，失败自动回滚。
         *
         * 关掉它 = 完全不发写侧操作码，只保留本地 `.NP3` 解析与应用（FR-64a）。
         * 出问题时的回退出口就是关这一项。
         */
        const val NP3_WRITE = "v41_np3_write"

        /**
         * 连接前的可达性探测只做 TCP 建链，不再发 PTP/IP InitCommand。
         *
         * 尼康机身同时只接受一个 PTP/IP 客户端：我们自己发出的探测握手会占住这个槽，
         * 并在探测结束后留下半开会话，把紧随其后的真实连接挡在门外。
         * 关掉它回到 v2.1.1 的「探测即握手」行为。
         */
        const val PROBE_TCP_ONLY = "conn22_probe_tcp_only"

        /** 传输：批量传输期间心跳不再判死链路 */
        const val TRANSFER_HEARTBEAT = "conn22_transfer_heartbeat"

        /**
         * 传输：原图下载进行中让缩略图请求排队让路。
         *
         * PTP 命令通道是全局串行的（`PtpSessionManager.commandMutex`），4MB 原图分块
         * 与网格缩略图请求互相插队，批量下载时单张吞吐被拖垮。
         */
        const val TRANSFER_THUMB_YIELD = "conn22_thumb_yield"

        /** 连接前先跑环境预检（权限 / 位置开关 / OTG / VPN），硬阻断不进入重试 */
        const val PREFLIGHT = "conn22_preflight"

        /**
         * 预检文案与系统入口改由 `assets/compat/rom_rules.json` 驱动（PRD §6.2）。
         * 关掉后回到 `RomDetector` 里的代码内枚举，只剩一条小米文案。
         */
        const val COMPAT_RULES = "conn22_compat_rules"

        /** USB：detach 先进宽限窗，不立刻判死 */
        const val USB_GRACE = "conn22_usb_grace"

        /** USB：OTG 关闭 / 无设备时给可操作的指引（小米系 OTG 10 分钟自动关） */
        const val USB_OTG_HINT = "conn22_usb_otg_hint"

        /**
         * 总闸（设置页「v2.2 连接改进」开关）。关掉后所有新逻辑回到 v2.1.1 行为，
         * 不必回装旧包；单项 key 仍可用 `adb shell run-as` 改 prefs 做二分定位。
         */
        const val MASTER = "conn22_enabled"

        /**
         * 视修复（2026-10-07 闸门评判）：已真机验证的修复闸门在此**锁定**。
         *
         * 判定口径：① 有真机日志实锤的失败链修复；② 关掉只会回到已知更差的行为；
         * ③ 现场二分价值已被更好的判据取代。命中的 key：
         * - `isEnabled()` 直接返回锁定值，**无视 prefs 旧值**——开发选项实验期
         *   留下的 false 残留（10-07 日志实锤：AP_ZDROP_TIMING 被拨关后整个测试
         *   包的 AP 短时序全程未生效）不再能压住修复；
         * - 不再出现在设置页「开发选项」开关列表里（SettingsFragment.labFlags
         *   同步裁剪）；
         * - 总闸 [MASTER] 仍是最高回退手段；单项回退 = git revert 对应提交。
         */
        private val LOCKED = mapOf(
            // ── v2.5/v2.6：真机验证过的失败链修复 ──
            STA_TIMEOUTS to true,          // FR-02 显式超时：防 event 通道无限挂死
            HOSTREG_VERIFY to true,        // FR-06 主机注册看机身证据
            CONN_SERIALIZE to true,        // FR-19 防重入风暴（4.9s/22 条 sta_try）
            BIND_SUBNET_CHECK to true,     // FR-20 绑错网防护（绑错=全进程路由事故）
            PROBE_BUDGET to true,          // FR-21 探测不占机身唯一客户端槽
            IFACE_CLASSIFY to true,        // FR-23 蜂窝/VPN 口不算类 WiFi
            PREFLIGHT_SOFT to true,        // FR-24 软告警（VPN/避开不良网络）
            IP_PROMOTE to true,            // FR-26a 被拒地址也记忆
            USB_SKIP_RECOVERY to true,     // FR-26b/27/28 USB 六条全验证
            USB_RECONNECT_RAMP to true,
            USB_CLAIM_CHECK to true,
            USB_WRITE_STRICT to true,
            USB_OPENSESSION_RETRY to true,
            USB_CLOSE_SESSION_ON_TEARDOWN to true,
            // ── v3.2/v3.3：扫描与热点回收 ──
            STA_SCAN_EARLY_EXIT to true,   // FR-32 扫描早退（8~18s → 1~3s 实测）
            STA_REG_REASON1_COOLDOWN to true, // FR-32 注册 reason=1 冷却
            STA_LINK_DIAG to true,         // FR-32 纯日志诊断（排查期资产）
            STA_LOCAL_ONLY_REQUEST to true, // FR-33 无互联网热点防回收（不修则必掉）
            // ── v3.4 一键连接七条 ──
            AP_ONE_TAP to true,
            AP_GW_FASTPATH to true,
            STA_LANE_TIMEOUT to true,      // 蜂窝黑洞 30s→8s
            STA_SESSION_HOLD to true,
            STA_WLAN_WAIT to true,
            STA_FAST_IDLE_REFRESH to true,
            WLAN_DROP_REASON to true,
            // ── 2026-10-07 评判后由「实验」转「锁定」的四条 ──
            // FR-35①/④：SSID 死角与免面板Specifier（10-05 日志 ssid_known=false 而
            // wlan0 已在相机网段——放宽判定正是修这个的）
            AP_JOINED_LOOSE to true,
            AP_CRED_SPECIFIER to true,
            // FR-37：FTP 架构下后台不再 PTP 敲门（用户报障「切了没切」的成因）
            STA_ARCH_GATE to true,
            // FR-38：AP 短时序档（用户本轮明确要求的优化，合并时被误拨回 false）
            AP_ZDROP_TIMING to true,
        )

        private val DEFAULTS = mapOf(
            AP_GATEWAY to true,
            AP_BLELESS to true,
            AP_SPECIFIER to true,
            ATTEMPT_BUDGET to true,
            STA_TCP_ONLY to true,
            STA_TIMEOUTS to true,
            HOSTREG_VERIFY to true,
            EVENT_SILENCE_HOLD to false,
            PROBE_TCP_ONLY to true,
            TRANSFER_HEARTBEAT to true,
            TRANSFER_THUMB_YIELD to true,
            PREFLIGHT to true,
            USB_GRACE to true,
            USB_OTG_HINT to true,
            CONN_SERIALIZE to true,
            BIND_SUBNET_CHECK to true,
            PROBE_BUDGET to true,
            GIVEUP_FLOOR to true,
            IFACE_CLASSIFY to true,
            PREFLIGHT_SOFT to true,
            IP_PROMOTE to true,
            USB_SKIP_RECOVERY to true,
            USB_RECONNECT_RAMP to true,
            USB_CLAIM_CHECK to true,
            USB_WRITE_STRICT to true,
            USB_OPENSESSION_RETRY to true,
            USB_CLOSE_SESSION_ON_TEARDOWN to true,
            // v2.6.3 STA 注册链路加固：三条默认关（与 v2.6.2 逐位等价，真机验证后再开）
            // v2.6.6 FR-29⑥：R1/R2 转默认开。理由不是"觉得该开了"，是三条：
            // ①「开发选项」面板是 debug-only（`SettingsFragment.setupLabFlags` 首行
            //    `if (!BuildConfig.DEBUG) return`）—— 默认关等于**正式包里永远不生效**，
            //    这两条的价值到 v2.6.5 为止一直是 0；
            // ② 两条都只影响"怎么解释失败"和"要不要盲发一次注册"，不改任何已跑通的建链路径：
            //    R1 是 InitFail 的 reason 分级（1=机身忙→等待重试，2=门控拒绝→才提示注册，
            //    3=已注册→直接置位），修的是"把 connection_in_use 误报成需要注册"；
            //    R2 是发 0x952B 前先看 GetDeviceInfo 的 OperationsSupported 里有没有它，
            //    没有就直接说"相机不在主机配置向导"，而**不是**等相机回 0x201F 再猜。
            //    这正是本轮真机故障（`prepare_fail code=0x201f` 10ms 秒拒）最对症的一条；
            // ③ R2 的解析失败语义是"不知道就不拦"（`lastSupportedOperations == null` 放行），
            //    所以解析不出来时行为与关闸门一致，不会误伤。
            HOSTREG_HINT_V2 to true,
            HOSTREG_PRECHECK to true,
            // R4 仍默认关：判据已在 FR-29⑤ 换成 ConnectivityManager，但**真机数据还没站它这边**。
            // PRD §13.3 那次成功连接发生时，默认路由确实在蜂窝（socket 从 /10.56.31.140 出），
            // 也没有任何 WiFi 覆盖 192.168.1.1 —— 按新判据同样会被拦，而它实际连上了。
            // 唯一能分清"新判据对不对"的办法是双记一轮：见 FR-29⑦ 的 `sta_probe_ctx`。
            STA_SKIP_CELLULAR to false,
            // AP 空闲断链修复：默认开（这是修复不是实验，但保留开关便于现场二分定位）
            SESSION_IDLE_REFRESH to true,
            // FR-32：扫描早退默认开（注册发现 8~18s → 1~3s 已验证；常规扫描有 1.5s 宽限，
            // 多相机漏列可重扫兜底；现场二分可关）。
            STA_SCAN_EARLY_EXIT to true,
            // FR-32：reason=1 冷却与链路诊断默认开（前者修已验证的连拒链，后者纯日志）
            STA_REG_REASON1_COOLDOWN to true,
            STA_LINK_DIAG to true,
            // FR-33：非上网热点被系统回收的修复，默认开（这是修复不是实验：
            // 群友无「WiFi 始终开启」开关的设备不修则必掉；关闸=旧行为，现场可二分）
            STA_LOCAL_ONLY_REQUEST to true,
            // ── FR-39 同一路由器 STA（2026-10-24）三条默认开 ──
            // ①只改失败引导（不动重试/建链）、②只改注册提示的亮灯条件（不拦连接）、
            // ③只改 requestNetwork 形状（手机热点/相机 AP 拓扑路径不变）——
            // 逐条可关闸回 v3.4.2 行为，现场二分与整体回退都留了路。
            STA_INITFAIL1_HOSTREG to true,
            STA_HOSTREG_NET_SCOPED to true,
            STA_ROUTER_NET_HOLD to true,
            // FR-34：七条全部默认开——①②是流程与耗时收敛（同构），③⑤修本轮
            // 日志实证的蜂窝空转（≈103s），④修「窗口过期错过回连」×3，⑥修 60s 档
            // 够不着的 14s 快速死亡，⑦纯日志。逐条可独立关闸做现场二分。
            AP_ONE_TAP to true,
            AP_GW_FASTPATH to true,
            STA_LANE_TIMEOUT to true,
            STA_SESSION_HOLD to true,
            STA_WLAN_WAIT to true,
            STA_FAST_IDLE_REFRESH to true,
            WLAN_DROP_REASON to true,
            // ── 批次 C（2026-10-12 vivo AP 日志）四条默认开 ──
            // 判定口径：四条**只作用在当场已注定失败的路径上**（幽灵轮次、掉线后的
            // 空转等待、被冷却拦死的自动重连），成功连接一行代码都不会多走 —— 所以
            // 默认开；逐条仍可在设置页「开发选项」拨回做现场二分。
            FUNNEL_CLOSE_ON_IGNORE to true,
            TOPO_FAIL_NO_COOLDOWN to true,
            AP_REDISCOVER_SAME_HOST to true,
            AP_REDISCOVER_REARM to true,
            AP_ENONET_FAST_CLOSE to true,
            // ── AP 监看流畅度三条（2026-10-19）默认开 ──
            // 三条都只作用于 AP 侧的监看数据面（WiFi 锁 / 套接字参数 / 取帧搬运），
            // 不碰握手、重试、GUID 与网络绑定 —— 连接链路逐位不变，可单独关闸二分。
            AP_LV_WIFI_LOCK to true,
            AP_LV_SOCKET_TUNING to true,
            AP_LV_ZEROCOPY to true,
            AP_LV_CONTINUOUS_PULL to true,
            // 第四项（2026-10-19 续）：前三项 + 连续拉取都没动到「每帧多少字节」，
            // 而参考实现在 AP 下流畅恰恰是因为它不写 0xD1AC。单独一条，可独立关闸。
            AP_LV_PROFILE_ALIGN to true,
            NP3_WRITE to true,
            // ── 以下四条默认关：AP / STA 连接方式回退到 v3.0.0 正式版行为 ──
            // 2026-10-07 用户决策：连接方式先退回 v3.0.0 观察，不带新逻辑上线，
            // 优化留待后续单独一轮。代码一行未动，只改默认值 —— 随时可拨回 true。
            //
            // ⚠ 同日的「闸门评判」已把这四条移进 [LOCKED]=true（prefs 残留会压掉修复），
            //   而 isEnabled() 先查 LOCKED —— 所以下面这四个 false **当前不生效**，
            //   实际行为是开。留着只为记录那次决策的原始口径，别再据它判断现状。
            //
            // FR-35①：面板/specifier 回连后的「手机已挂上热点」判定是否放宽为
            // 「有 WiFi 且网关是私网」。开=放宽（修 SSID 死角）；关=只认 NIKON SSID。
            AP_JOINED_LOOSE to false,
            // FR-35④：有 BLE 凭证时是否走免面板一键连。开=免面板；关=一律弹系统 WLAN 面板。
            AP_CRED_SPECIFIER to false,
            // FR-37：架构选择是否真的决定连接行为。开=FTP 架构下跳过后台自动 PTP 直连；
            // 关=架构只影响界面（v3.0.0 行为，即本次要回退到的口径）。
            STA_ARCH_GATE to false,
            // FR-38：AP 轮次是否用短时序档（绑网 8s / 复查重绑 / 至多 2 次 × 7s / connect 6s）。
            // 开=失败从 ~4 分钟长轮次收敛到 ~30s 出明确文案；关=回 10 次退避长轮次。
            AP_ZDROP_TIMING to false,
            // 工作树 kit 移植：会话序对齐参考实现（OpenSession 随机会话号 → GetDeviceInfo）。
            // 默认关=Fix P0-2 序不变；开=参考实现序。真机二分后再定默认值。
            AP_ZDROP_SESSION to false,
        )
    }

    private val prefs: SharedPreferences
        get() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun masterEnabled(): Boolean = prefs.getBoolean(MASTER, true)

    fun setMasterEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(MASTER, enabled).apply()
    }

    fun isEnabled(key: String): Boolean {
        // 锁定闸门：无视 prefs 旧值（含开发选项实验期残留），只受总闸约束
        LOCKED[key]?.let { return masterEnabled() && it }
        return masterEnabled() && prefs.getBoolean(key, DEFAULTS[key] ?: true)
    }

    fun setEnabled(key: String, enabled: Boolean) {
        prefs.edit().putBoolean(key, enabled).apply()
    }
}
