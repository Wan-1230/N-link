package com.nikonlink.app.studio

import com.camerakit.api.CameraState
import com.nikonlink.app.device.model.ConnectionState
import com.nikonlink.app.device.usb.UsbConnectionState

internal enum class LinkMethod(val label: String) {
    Hotspot("相机热点"), Network("同一网络"), Cable("USB 有线"), Bluetooth("蓝牙配对"), Ftp("FTP 收图")
}

internal data class CameraLink(
    val label: String,
    val method: LinkMethod? = null,
    val online: Boolean = false,
    val busy: Boolean = false,
    val advice: String? = null,
)

/** A paired camera may still be waiting for a data channel. Only a PTP session enables the album. */
internal fun cameraLink(
    ready: Boolean,
    connection: ConnectionState,
    usb: UsbConnectionState,
    ap: CameraState,
    status: String,
    usbError: String?,
    hint: String?,
): CameraLink {
    if (ready) return when {
        usb == UsbConnectionState.CONNECTED -> CameraLink("USB 已连接", LinkMethod.Cable, online = true)
        ap is CameraState.Connected -> CameraLink("热点已连接", LinkMethod.Hotspot, online = true)
        else -> CameraLink("Wi-Fi 已连接", LinkMethod.Network, online = true)
    }
    return when {
        usb == UsbConnectionState.REQUESTING_PERMISSION -> CameraLink(
            "等待 USB 授权", LinkMethod.Cable, busy = true, advice = "请在系统弹窗中允许 N-Link 访问相机。",
        )
        usb == UsbConnectionState.CONNECTING -> CameraLink("正在连接 USB", LinkMethod.Cable, busy = true)
        ap is CameraState.AwaitingHostConfirm -> CameraLink(
            "等待机身确认", LinkMethod.Hotspot, busy = true,
            advice = ap.prepare?.takeIf(String::isNotBlank) ?: "请在相机上按 OK，确认注册这台手机。",
        )
        ap is CameraState.Connecting || ap is CameraState.Discovering -> CameraLink(
            "正在连接热点", LinkMethod.Hotspot, busy = true, advice = (ap as? CameraState.Connecting)?.phase,
        )
        ap is CameraState.Recovering -> CameraLink("正在恢复热点", LinkMethod.Hotspot, busy = true, advice = ap.reason)
        connection == ConnectionState.BLE_CONNECTED -> CameraLink(
            "蓝牙已配对", LinkMethod.Bluetooth, advice = hint ?: "传图和取景需要 Wi-Fi 或 USB 连接。",
        )
        connection == ConnectionState.WIFI_UPGRADING -> CameraLink(
            "正在建立 Wi-Fi 连接", LinkMethod.Network, busy = true, advice = hint ?: status,
        )
        connection == ConnectionState.CONNECTING -> CameraLink("正在连接", busy = true, advice = hint ?: status)
        connection == ConnectionState.ERROR_WAITING_RETRY -> CameraLink("正在恢复连接", busy = true, advice = hint ?: status)
        ap is CameraState.Failed -> CameraLink("热点连接失败", LinkMethod.Hotspot, advice = ap.error.message)
        usb == UsbConnectionState.ERROR || usb == UsbConnectionState.PERMISSION_DENIED || !usbError.isNullOrBlank() -> CameraLink(
            "USB 未就绪", LinkMethod.Cable, advice = usbError ?: "请检查数据线、相机 USB 模式和授权。",
        )
        else -> CameraLink("未连接", advice = hint ?: status.takeUnless { it.isBlank() || it == "未连接" })
    }
}
