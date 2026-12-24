# ADR-002：AP 链路网络绑定/保活/重连语义核对（FR-73）

- 状态：**已完成核对（只读）— 无代码改动**
- 日期：2026-12-25
- 关联：FR-69（分诊）、FR-70（档位）、FR-71（命令优先级 ADR-001）
- 结论一句话：**同类参考实现的每一项机制，N-Link 都已有等价物或明确的「有意不做」记录；没有发现需要补的缺口。**

---

## 1. 核对方法

只读审计，逐条对照外部参考实现（CameraSync 1.7.0 平台层）与 N-Link 现状，标注「文件:行」。
**本 ADR 不改任何一行代码**，结论用于决定 FR-73 是否可以关闭。

## 2. 逐条对照表

| # | 参考实现做法 | N-Link 现状（文件:行） | 结论 |
|---|---|---|---|
| 1 | `NetworkRequest` 请求 `TRANSPORT_WIFI` | `camerakit/net/NetworkBinder.kt:46-48` 用 `NetworkRequest.Builder().addTransportType(TRANSPORT_WIFI)` | **已有**，且注释记录了一个关键修正：**不能**加 `removeCapability(INTERNET)`（相机 AP 可能自报 internet=true，加了就匹配不到、漂到蜂窝） |
| 2 | `RouteInfo.matches` 用于「路由命中才绑定」 | `NetworkBinder.kt:55-57` 直接 `cm.bindProcessToNetwork(network)`（`onAvailable` 里）；**没有**比对 `RouteInfo` | **有意差异，且更稳**。见 §3.1 |
| 3 | `bindProcessToNetwork` 防拆网 | `NetworkBinder.kt:55-57`，失败时 `processBound=false` 并继续（不因绑定失败而断链） | **已有**，且 `release()` 先 `bindProcessToNetwork(null)` 再反注册（顺序与参考实现一致，`NetworkBinder.kt:161-166`） |
| 4 | `network.socketFactory` 建 socket | `NetworkBinder.kt:59` 返回 `network.socketFactory`；另有子网绑定兜底 `subnetBoundFactory()`（`:134-159`） | **已有且更强**：参考实现只有 `socketFactory`，N-Link 多了「按相机 IP 子网找同网段网卡并 bind」的兜底，针对双网手机默认路由黑洞 |
| 5 | `createWifiLock(3)` HIGH_PERF（API<29）/ `4` 低时延 | `device/ap/ApLinkLocks.kt:145-155`：API≥29 用 `WIFI_MODE_FULL_LOW_LATENCY`，否则退 `FULL_HIGH_PERF` | **已有**，且是**两级**：会话级 HIGH_PERF + 监看级 LOW_LATENCY（`:63-85`） |
| 6 | `setReferenceCounted(false)` + 幂等 | `ApLinkLocks.kt:104-108` `createWifiLock` → `setReferenceCounted(false)` → `acquire()`；`retain*/release*` 全部 `@Synchronized` 且先判空 | **已有** |
| 7 | 监视「WifiLock 被 ROM 拒绝」 | `ApLinkLocks.kt:139-147` `acquire()` 返回 null 时不抛异常；`logLinkSnapshot()` 把 `lock_session`/`lock_stream` 写进 `ap_wifi` 事件 | **已有**，且进了诊断摘要（`ApLvDiag` 的 `POWER_SAVE` 判据直接用这两个字段） |
| 8 | `newWakeLock(PARTIAL_WAKE_LOCK)` | `device/service/ConnectionService.kt:104-113` `PARTIAL_WAKE_LOCK`（tag `N-Link::ConnectionWakeLock`） | **已有** |
| 9 | PTP/IP 15s 固定心跳 | `device/ptp/PtpSessionManager.kt:1327+` 走 **event 通道 Ping(packetType=13)/Pong(14)**，**不发** `DeviceReady` 命令 | **有意不同**。见 §3.2 |
| 10 | 断线 `n()→f()→s()→d()` 重试一次 | `device/connect/ConnectionStateMachine.kt` + `ConnectionManager` 的重连策略（`ConnFlags` 系列闸门） | **已有**（不在此 ADR 展开，属冻结区既有实现） |
| 11 | `SharedPreferences("camera_wifi_keep_alive")` 进程重启恢复 | `OPT-07`：`ConnectionService` **只观测不恢复**（注释明确写"只观测不重连"） | **有意不做**。见 §3.3 |

## 3. 三处差异的论证

### 3.1 为什么不用 `RouteInfo.matches` 才绑定

参考实现用 `RouteInfo.matches` 是为了「确认这条路由真的指向相机子网再绑」。
N-Link 没这么做，原因是**绑定时机**不同：

- `NetworkBinder` 是在 `requestNetwork` 的 `onAvailable` 回调里立刻绑定。此时该 network 是
  系统刚刚"发现"的、唯一满足 `TRANSPORT_WIFI` 且**是新出现**的网络（`requestNetwork` 只回调满足条件的新网络，
  已存在的网络不会重复回调）。换言之，"命中"这个条件已经由系统筛选完成了。
- 加 `RouteInfo` 反而要多一次 `getLinkProperties(network).routes` 查询，且部分 ROM 在
  `onAvailable` 时刻 `LinkProperties` 尚未填充完整（返回空 routes），会误判"未命中"而放弃绑定 ——
  这正是参考实现在某些机型上绑不上的原因。
- 真正的风险（双网手机从错误网卡发包）N-Link 用 `subnetBoundFactory()` 兜底解决，而不是靠 routes 判定。

**结论：保持现状。** 若要加 `RouteInfo` 校验，必须放在「绑定失败」之后作为诊断信息，不能作为绑定前置条件。

### 3.2 为什么不用 15s 固定 `0x1004` 心跳

`OPT-14` 已判「不优化」，理由记录在代码注释（`PtpSessionManager.kt:1336-1344`）：

1. PTP/IP 的心跳本就有**协议层**做法：event 通道的 `Ping(13)` / `Pong(14)` 包，不占命令通道；
2. 发 `DeviceReady(0x1004)` 会占用唯一的事务序号，**批量传输期间插入会打断传输**（相机回 `0x2019` busy
   或直接重置事务）；
3. N-Link 的保活是**发一轮验一轮**：发 Ping 后等 `PONG_GRACE_MS`，看 event 通道有无任何入站活动
   （Pong 或相机主动 ProbeRequest 都算）。这解决了「TCP 半开连接 write 永远成功、链路已死却显示健康」的老问题 ——
   比固定心跳更准。

**结论：保持现状。** 这比参考实现的做法更适合"传输与取景并行"的场景。

### 3.3 为什么不在进程重启后恢复 AP 会话

`OPT-07` 的决定是「只观测不恢复」，原因：

1. 相机侧**同时只接受一个 PTP/IP 客户端**。进程被杀后相机并不知道，仍把槽位占着；
   新进程直接去连会撞 `0x2019` / 握手失败，而"重连"看起来像 bug；
2. 若相机已切到别的模式（关机、换模式、被别人连上），恢复尝试会白等 30s+，体验比直接进"未连接"更差；
3. 用户重启 App 的意图通常是"重新开始"，而不是"接上刚才那条"。

**结论：保持现状。** 若要改，需要先解决"相机侧槽位释放"问题（发 `CloseSession` 或等超时），属新需求。

## 4. FR-73 的处置

| 项 | 处置 |
|---|---|
| 补缺代码 | **无**（没有发现缺失） |
| 冻结区改动 | **无** |
| 新增诊断 | 已有（`ap_wifi` 事件的 `freq/mbps/rssi/lock_session/lock_stream` 五字段） |
| 文档 | 本 ADR 即为 FR-73 的产出物 |
| 建议 | FR-73 可从「待办」改为「已核对，无需实施」 |

## 5. 复核触发条件

以下任一发生时需重跑本核对：

- 目标 Android 版本 ≥ 16（`WifiLock`/`bindProcessToNetwork` 行为若有变更）；
- 出现"AP 连上但流量走蜂窝"的真机反馈（说明 `subnetBoundFactory` 兜底失效）；
- 引入新的网络栈（如改用 `ConnectivityManager.registerBestMatchingNetworkCallback`）。
