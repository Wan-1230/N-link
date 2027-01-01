# N-Link 前端功能触达审查

审查基线为 `master` 合并后的 Compose Studio。审查重点是后端能力、用户可见入口和真实调用链是否一致。

## 已接通的主链路

| 功能 | 用户入口 | 后端链路 |
| --- | --- | --- |
| 设备连接 | 设备 → 相机热点 / USB 有线 / 同一网络 / 蓝牙 / FTP 收图 | DashboardViewModel → ConnectionManager、UsbPtpManager、BleManager、FtpPushServer |
| 相册与传输 | 相册 → 相机 / 本机 / 已标记 | TransferViewModel → TransferManager、MediaStore |
| 监看 | 拍摄 → 开始取景 | ShootSession → LiveViewManager → LiveViewViewModel.latestFrame |
| 画面模式 | 拍摄页顶部“联动画面 / 遥控画面” | ShootSession → RemoteShootingManager → PTP `0x90C2` |
| 拍摄 | 拍摄 → 照片 / 录像 / 定时 / 间隔 / B 门 | ShootSession → RemoteShootingManager |
| 监看辅助 | 拍摄 → 监看辅助 | ShootFrames → 直方图、波形、斑马纹、峰值对焦、伪彩和 LUT |
| 出片 | 相册选择照片 → 出片 | PublishViewModel → JPEG 裁剪、旋转、校正、LUT、颗粒、相框、水印、原子写入 |
| 视频导出 | 出片 → 画质 → 优化视频起播 | PublishViewModel → MP4/MOV 快速启动重封装 |
| NP3 | 设置 → 调色库 → 将 NP3 写入相机 | StudioCameraPreset → PtpPictureControlChannel → PictureControlWriter |
| 诊断 | 设置 → 诊断与日志 | PreferenceDiagnostics → 本地摘要、指标、监看记录和日志导出 |

## 本轮修正

- 窄屏拍摄页恢复“相机参数”入口，光圈、快门、ISO、白平衡、对焦和测光不会因为屏幕高度不足而消失。
- RAW 与 JPG 配对在相册筛选面板中改为明确的状态说明，提示从“设置 → 传输与保存”修改。
- 统一监看模式名称为“联动画面”和“遥控画面”。
- 视频出片只展示真实支持的原文件保存和 MP4/MOV 快速启动能力，隐藏 JPEG 专属编辑工具的误导性入口。
- NP3 写入入口明确提示使用 PTP/IP 直连。
- Wi-Fi 搜索失败时展示扫描耗时、计划主机、探测数量、PTP/TCP 结果和门控停止原因。

## 已确认的边界

- 当前真实监看来源是相机 Live View，覆盖 PTP/IP、USB 和相机热点链路。
- `MonitorSource` / `MonitorPipeline` 已作为基础设施存在，但当前没有 UVC 或 HDMI 采集源入口，不能把该抽象描述为已经支持外部视频源。
- NP3 写入界面存在，当前实现以 PTP/IP 会话为准。USB 和相机热点没有对应的 Picture Control 写入适配器，页面已明确连接条件。
- 视频当前支持快速启动重封装。视频 LUT、颗粒、相框、水印和裁剪没有实现，因此页面不再把这些能力展示为视频可用功能。
- 连续对焦后端 facade 仍保留，但当前 Compose 长按对焦走 `ShootSession` 的持续半按循环。两条实现都可用，后续可统一内部实现以减少维护分叉。

## 验证

- `compileDebugKotlin` 通过
- `testDebugUnitTest` 通过
- `lintDebug` 通过
- `assembleDebug` 通过
