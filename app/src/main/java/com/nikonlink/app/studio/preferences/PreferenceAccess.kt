package com.nikonlink.app.studio

import android.Manifest.permission
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nikonlink.app.NLinkApp
import com.nikonlink.app.camera.location.CameraLocationStatus
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.privacy.KnownHandoffs
import java.text.DateFormat
import java.util.Date

internal fun Context.prefNotice(message: String) {
    Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
}

internal fun Context.prefLaunch(intent: Intent, fallback: Intent? = null): Boolean {
    for (target in listOfNotNull(intent, fallback)) {
        if (runCatching { startActivity(target) }.isSuccess) return true
    }
    prefNotice("系统未能打开此页面")
    return false
}

private fun Context.details() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))

private fun Context.granted(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

@Composable
internal fun rememberPrefResume(): Int {
    val owner = LocalLifecycleOwner.current
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) revision++
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return revision
}

@Composable
private fun PermissionLine(
    icon: ImageVector, title: String, purpose: String, permissions: List<String>,
    partial: String? = null, afterRequest: () -> Unit = {}
) {
    val context = LocalContext.current
    val revision = rememberPrefResume()
    var denied by rememberSaveable { mutableStateOf(false) }
    var result by remember { mutableIntStateOf(0) }
    val allowed = remember(revision, result, permissions) { permissions.all { context.granted(it) } }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        denied = permissions.any { !context.granted(it) }
        result++
        afterRequest()
    }
    val state = when {
        allowed -> "已允许"
        partial != null -> partial
        denied -> "未获授权，点按前往系统设置"
        else -> "未授权"
    }
    PrefLine(icon, title, "$state · $purpose") {
        if (allowed || denied) {
            context.prefLaunch(context.details())
        } else {
            runCatching { request.launch(permissions.toTypedArray()) }
                .onFailure { context.prefLaunch(context.details()) }
        }
    }
}

@Composable
internal fun PreferenceAccess(services: StudioPreferenceServices, settings: AppSettings) {
    val context = LocalContext.current
    val revision = rememberPrefResume()
    val sdk = Build.VERSION.SDK_INT
    val manager = context.getSystemService(NotificationManager::class.java)
    val locationOn = remember(revision) { context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true }
    val batteryExempt = remember(revision) {
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName)
    }
    val restricted = remember(revision) { context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted }
    var requestBattery by remember { mutableStateOf(false) }
    var notificationResult by remember { mutableIntStateOf(0) }
    var notificationDenied by rememberSaveable { mutableStateOf(false) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notificationDenied = !granted
        notificationResult++
    }
    val notificationStatus = remember(revision, notificationResult) {
        when {
            manager?.areNotificationsEnabled() != true -> "通知已关闭"
            manager.getNotificationChannel(NLinkApp.CHANNEL_CONNECTION)?.importance == NotificationManager.IMPORTANCE_NONE -> "连接通知已关闭"
            manager.getNotificationChannel(NLinkApp.CHANNEL_TRANSFER)?.importance == NotificationManager.IMPORTANCE_NONE -> "传输通知已关闭"
            else -> "已允许"
        }
    }
    PrefSection("相机与相册") {
        if (sdk >= 31) {
            PermissionLine(
                Icons.Outlined.Bluetooth, "蓝牙", "发现并连接附近的相机",
                listOf(permission.BLUETOOTH_SCAN, permission.BLUETOOTH_CONNECT)
            )
            PrefDivider()
        }
        if (sdk >= 33) {
            PermissionLine(Icons.Outlined.Wifi, "附近的无线设备", "连接相机热点", listOf(permission.NEARBY_WIFI_DEVICES))
            PrefDivider()
        }
        val locationNote = when {
            settings.cameraLocationEnabled -> "授权后，前台定位可继续写入相机"
            sdk < 31 -> "蓝牙扫描和无线发现需要精确位置"
            sdk <= 32 -> "无线发现需要精确位置"
            else -> "向相机同步手机位置时使用"
        }
        PermissionLine(
            Icons.Outlined.MyLocation, "位置权限", locationNote,
            listOf(permission.ACCESS_COARSE_LOCATION, permission.ACCESS_FINE_LOCATION),
            if (context.granted(permission.ACCESS_COARSE_LOCATION)) "仅大致位置" else null
        ) {
            if (settings.cameraLocationEnabled) services.location.onSettingChanged()
        }
        PrefDivider()
        PrefLine(Icons.Outlined.LocationOn, "系统定位服务", if (locationOn) "已开启" else "已关闭") {
            context.prefLaunch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS), context.details())
        }
        PrefDivider()
        val media = if (sdk >= 33) listOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO)
        else listOf(permission.READ_EXTERNAL_STORAGE)
        val limited = (sdk >= 34 && context.granted(permission.READ_MEDIA_VISUAL_USER_SELECTED)) ||
            media.any { context.granted(it) }
        PermissionLine(Icons.Outlined.PhotoLibrary, "照片与视频", "浏览本地相册", media, if (limited) "仅部分媒体" else null)
        PrefDivider()
        PrefLine(Icons.Outlined.Usb, "USB 访问", "插入相机后，在系统弹窗中为该设备授权")
    }
    PrefSection("后台运行") {
        PrefLine(Icons.Outlined.Notifications, "连接与传输通知", notificationStatus) {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            if (sdk >= 33 && !context.granted(permission.POST_NOTIFICATIONS) && !notificationDenied) {
                runCatching { notifications.launch(permission.POST_NOTIFICATIONS) }
                    .onFailure { context.prefLaunch(intent, context.details()) }
            } else context.prefLaunch(intent, context.details())
        }
        PrefDivider()
        val batteryLabel = when (batteryExempt) {
            true -> "已允许忽略电池优化"
            false -> "受电池优化管理，息屏时可能中断传输"
            null -> "前往系统查看"
        }
        PrefLine(Icons.Outlined.BatteryChargingFull, "电池优化", batteryLabel) {
            if (batteryExempt == false) requestBattery = true
            else context.prefLaunch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), context.details())
        }
        PrefDivider()
        val backgroundLabel = when (restricted) {
            true -> "系统已限制后台活动"
            false -> "系统允许后台活动"
            null -> "在系统中检查后台限制"
        }
        PrefLine(Icons.Outlined.Settings, "后台活动", backgroundLabel) {
            context.prefLaunch(services.rules.intent("battery") ?: context.details(), context.details())
        }
        services.rules.hint("autostart")?.let { hint ->
            PrefDivider()
            PrefLine(Icons.Outlined.PowerSettingsNew, "自启动", hint) {
                context.prefLaunch(services.rules.intent("autostart") ?: context.details(), context.details())
            }
        }
    }
    PrefSection {
        PrefLine(Icons.Outlined.OpenInNew, "应用系统设置", "管理已拒绝的权限与后台限制") { context.prefLaunch(context.details()) }
    }
    if (requestBattery) {
        PrefConfirm(
            "允许在后台保持连接？", "忽略电池优化可降低息屏时传输中断的概率，也会增加耗电。可随时在系统设置中调整。",
            "继续", { requestBattery = false }
        ) {
            val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", context.packageName, null))
            if (context.prefLaunch(request, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) {
                settings.backgroundRunPromptShown = true
            }
        }
    }
}

private fun CameraLocationStatus.description(): String = when (this) {
    CameraLocationStatus.Off -> "已关闭"
    CameraLocationStatus.PermissionMissing -> "需要位置权限"
    CameraLocationStatus.LocationServiceDisabled -> "系统定位服务已关闭"
    CameraLocationStatus.PausedInBackground -> "已在后台暂停"
    CameraLocationStatus.WaitingForCamera -> "等待相机连接"
    CameraLocationStatus.Locating -> "正在定位"
    CameraLocationStatus.Unsupported -> "当前相机不支持位置同步"
    is CameraLocationStatus.Synced -> "最近同步 " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(atMillis))
    is CameraLocationStatus.Failed -> "同步失败，错误码 $code"
}

@Composable
internal fun PreferencePrivacy(
    values: PreferenceSnapshot, settings: AppSettings, services: StudioPreferenceServices, permissions: () -> Unit
) {
    val context = LocalContext.current
    val revision = rememberPrefResume()
    val status by services.location.status.collectAsStateWithLifecycle()
    var changeLocation by remember { mutableStateOf<Boolean?>(null) }
    var cloudConsent by remember { mutableStateOf(false) }
    var keepGps by remember { mutableStateOf(false) }
    var clearCache by remember { mutableStateOf(false) }
    val canLocate = remember(revision) {
        (context.granted(permission.ACCESS_COARSE_LOCATION) || context.granted(permission.ACCESS_FINE_LOCATION)) &&
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
    }
    val handoff = KnownHandoffs.ShutterCloudAnalysis
    PrefSection("拍摄位置") {
        PrefSwitch(
            Icons.Outlined.LocationOn, "向相机同步位置", values.location,
            if (values.location) status.description() else "仅在应用前台运行时同步"
        ) { changeLocation = it }
        if (!canLocate) {
            PrefDivider()
            PrefLine(Icons.Outlined.MyLocation, "检查定位设置", "需要位置权限和系统定位服务", onClick = permissions)
        }
        PrefDivider()
        PrefSwitch(Icons.Outlined.Share, "预览副本保留位置", values.gps, "分享原图时会保留文件自带的位置信息") {
            if (it) keepGps = true else settings.shareKeepGps = false
        }
    }
    PrefSection("第三方数据授权") {
        PrefSwitch(Icons.Outlined.CloudUpload, "云端解析快门次数", values.cloud, handoff.recipient) {
            if (it) cloudConsent = true else settings.shutterCloudConsent = false
        }
        PrefDivider()
        PrefLine(Icons.Outlined.Description, "上传内容", handoff.payload + "。仅在本机解析失败时尝试，每次查询最多上传一份。")
    }
    PrefSection("本机存储") {
        PrefLine(Icons.Outlined.CleaningServices, "清理缩略图缓存", "下次浏览时按需重新加载") { clearCache = true }
    }
    changeLocation?.let { enable ->
        val needsPermission = enable && !canLocate
        PrefConfirm(
            when {
                needsPermission -> "需要手机定位"
                enable -> "允许向相机写入位置？"
                else -> "停止同步位置？"
            },
            when {
                needsPermission -> "请先允许位置权限并开启系统定位，再返回此处确认同步。"
                enable -> "当前及以后连接兼容相机时，应用会在前台持续发送手机位置。相机随后拍摄的照片可能包含拍摄地点。"
                else -> "将停止同步，并尝试向当前在线的相机发送清除位置指令。已拍照片仍保留原有信息。"
            },
            if (needsPermission) "管理权限" else if (enable) "允许写入" else "停止并清除",
            { changeLocation = null }
        ) {
            if (needsPermission) permissions() else {
                settings.cameraLocationEnabled = enable
                services.location.onSettingChanged()
            }
        }
    }
    if (keepGps) PrefConfirm(
        "保留拍摄地点？", "接收预览副本的人可能从照片信息中读取拍摄位置。", "保留", { keepGps = false }
    ) { settings.shareKeepGps = true }
    if (cloudConsent) PrefConfirm(
        "允许上传样张解析快门次数？",
        "本机解析失败时，后续查询可将" + handoff.payload + "，发送至 " + handoff.recipient + "。每次最多一份，可随时撤回授权。",
        "允许上传", { cloudConsent = false }
    ) { settings.shutterCloudConsent = true }
    if (clearCache) PrefConfirm(
        "清理缩略图？", "将删除本机缓存的缩略图，已下载的原始文件会保留。", "清理", { clearCache = false }, destructive = true
    ) { services.clearThumbnails() }
}
