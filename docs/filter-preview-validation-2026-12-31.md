# 风格滤镜预览与前端联动验证

## 已落地

- 设置 → 调色库 → 风格滤镜改为独立预览工作台。
- 选择任意内置风格后，4 张代表性样张即时刷新。
- 强度滑杆即时刷新全部样张。
- 预览使用 `CuratedFilterRenderer`，与出片渲染链共用同一实现。
- 预览支持关闭、取消和应用。
- 应用成功后写入 `AppSettings.exportFilterId` 与 `exportFilterStrength`。
- 应用后设置首页、出片页和照片全屏查看页显示同一滤镜状态。
- 返回设置首页再进入调色库时，已应用状态从 `AppSettings` 恢复。
- 出片页继续读取同一滤镜状态并参与 JPEG 副本渲染。
- 照片查看页保留原始照片预览，并显示当前出片滤镜状态，避免把原片查看和副本生成混为一个动作。

## 验证结果

- `compileDebugKotlin` 通过
- `testDebugUnitTest` 通过
- `lintDebug` 通过
- `assembleDebug` 通过
- `CuratedFilterTest` 已纳入单元测试
- `git diff --check` 通过

## 模拟器状态

本轮模拟器启动后持续处于 ADB `offline` 状态，无法安装 APK 和执行 UI Automator 点击流。已记录在 `D:\Codex\N-Link-1227\proof\filter-emulator3.err`。因此以下 UI 端到端步骤在本轮没有得到设备运行证据：

- 进入调色库预览工作台
- 切换样张并截图
- 调整强度并截图
- 点击应用和取消
- 跨设置首页、相册和出片页返回恢复

源码调用链和 JVM 单测已完成，真实模拟器 UI 回归需要在 ADB 恢复在线后重新执行。

## APK

最新 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

SHA-256：

`41BF4B978AA43023E1DFF9708F064DE10807DC9DA0FD8EC20C34A47F9D496AA2`
