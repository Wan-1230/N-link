package com.nikonlink.app.device.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.nikonlink.app.MainActivity
import com.nikonlink.app.NLinkApp
import com.nikonlink.app.R
import com.nikonlink.app.device.model.ConnectionState
import com.nikonlink.app.device.connect.ConnectionManager
import com.camerakit.api.CameraState
import com.nikonlink.app.device.ap.ApConnectionService
import com.nikonlink.app.device.ftp.FtpPushServer
import com.nikonlink.app.device.usb.UsbConnectionState
import com.nikonlink.app.device.usb.UsbPtpManager
import com.nikonlink.app.shared.common.AppEventLogger
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * 连接前台服务 - N-Link 保活核心
 *
 * PRD 3.2 Android 保活策略:
 * - Foreground Service + 持久通知（显示连接状态）
 * - PARTIAL_WAKE_LOCK 保持 CPU 运行（BLE 心跳期间）
 * - 前台服务自动重启
 *
 * PRD 1.5: 后台存活率 > 99%
 */
@AndroidEntryPoint
class ConnectionService : LifecycleService() {

    companion object {
        private const val TAG = "ConnectionService"
        private const val NOTIFICATION_ID = 1001
        private const val WAKELOCK_TAG = "N-Link::ConnectionWakeLock"

        /** BK-27：只记录「服务被系统重启前是否处于活动会话」，不据此自动重连。 */
        private const val PREFS = "conn_service_state"
        private const val KEY_ACTIVE = "active"
        private const val KEY_STATE = "last_state"
    }

    @Inject
    lateinit var connectionManager: ConnectionManager

    @Inject lateinit var usb: UsbPtpManager
    @Inject lateinit var ap: ApConnectionService
    @Inject lateinit var ftp: FtpPushServer

    @Inject
    lateinit var eventLogger: AppEventLogger

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        Timber.tag(TAG).i("Service created")
        startForegroundWithNotification()
        startConnectionManager()
        observeConnectionState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent == null) {
            // BK-27：系统按 START_STICKY 重建服务时 intent 为 null。
            // 这里**只记录**上次是否处于活动会话，不自动发起重连：
            // 机身异常断链后有 20–40s 会话释放窗口，自动恢复会直接撞占用。
            val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
            eventLogger.event(
                "service_restart",
                "intent" to "null",
                "was_active" to sp.getBoolean(KEY_ACTIVE, false),
                "last" to (sp.getString(KEY_STATE, null) ?: "unknown")
            )
        }
        // START_STICKY: 服务被杀后自动重启
        // PRD 3.5: App 被杀 → 前台服务自动重启
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        Timber.tag(TAG).i("Service destroyed")
        connectionManager.stop()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Timber.tag(TAG).w("Task removed, service will restart (START_STICKY)")
    }

    /**
     * PRD 3.2: PARTIAL_WAKE_LOCK 保持 CPU 运行
     */
    private fun acquireWakeLock() {
        val powerManager = getSystemService(PowerManager::class.java)
        if (wakeLock?.isHeld == true) return
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            WAKELOCK_TAG
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
        Timber.tag(TAG).d("WakeLock acquired")
    }

    private fun releaseWakeLock() {
        if (wakeLock == null) return
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                Timber.tag(TAG).d("WakeLock released")
            }
        }
        wakeLock = null
    }

    /**
     * 启动前台通知
     *
     * 初始通知必须用**当前真实状态**渲染：旧版这里写死「N-Link 已连接」标题 +
     * 「未连接」正文，服务一启动就会闪现甚至滞留自相矛盾的状态（用户截图即此）。
     * 与 [observeConnectionState] 共用同一映射函数，任何时刻标题与正文都来自同一状态。
     */
    private fun startForegroundWithNotification() {
        val (title, text) = renderNotification(connectionManager.connectionState.value)
        startForeground(
            NOTIFICATION_ID,
            buildNotification(title, text),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        )
    }

    /**
     * 启动连接管理器
     */
    private fun startConnectionManager() {
        connectionManager.start(lifecycleScope)
        Timber.tag(TAG).i("ConnectionManager started in service")
    }

    /**
     * 监听连接状态变化，更新通知栏
     * PRD 3.4: 通知栏常驻 - 显示连接状态图标
     */
    private fun observeConnectionState() {
        lifecycleScope.launch {
            combine(connectionManager.connectionState, usb.usbState, ap.state, ftp.state) { state, cable, wifi, server ->
                val activeLink = when {
                    cable == UsbConnectionState.CONNECTED -> "USB 有线已连接"
                    wifi is CameraState.Connected -> "相机热点已连接"
                    server is FtpPushServer.State.Listening -> "正在等待相机推送文件"
                    else -> null
                }
                state to activeLink
            }.distinctUntilChanged().collectLatest { (state, link) ->
                val active = link != null || state != ConnectionState.DISCONNECTED
                if (active) acquireWakeLock() else releaseWakeLock()
                // BK-27：落一份最后状态，供服务被系统重建时判断「上次是否还在会话里」。
                // 只写 SharedPreferences（状态变化频率低），不触发任何连接动作。
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_ACTIVE, active)
                    .putString(KEY_STATE, state.name)
                    .apply()
                val (title, text) = if (link != null) "N-Link" to link else renderNotification(state)
                updateNotification(title, text)
            }
        }
    }

    /**
     * 连接状态 → 通知标题/正文的**唯一映射**。
     * startForeground 的初始通知与运行期刷新共用，杜绝「标题与正文各取一套」
     * 导致的矛盾展示（v1.0.2 反馈的根因正是两处各自写死字符串）。
     */
    private fun renderNotification(state: ConnectionState): Pair<String, String> = when (state) {
        ConnectionState.DISCONNECTED ->
            getString(R.string.notification_title_disconnected) to
                    getString(R.string.notification_connection_text_disconnected)
        ConnectionState.CONNECTING ->
            getString(R.string.notification_title_connecting) to "正在连接相机..."
        ConnectionState.BLE_CONNECTED ->
            getString(R.string.notification_connection_title) to
                    getString(R.string.notification_connection_text_ble)
        ConnectionState.WIFI_UPGRADING ->
            getString(R.string.notification_title_connecting) to "正在建立高速通道..."
        ConnectionState.FULLY_CONNECTED ->
            getString(R.string.notification_connection_title) to
                    getString(R.string.notification_connection_text_full)
        ConnectionState.ERROR_WAITING_RETRY ->
            getString(R.string.notification_title_recovering) to "连接中断，正在自动恢复..."
    }

    private fun updateNotification(title: String, text: String) {
        val notification = buildNotification(title, text)
        val notificationManager = getSystemService(android.app.NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(title: String, text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NLinkApp.CHANNEL_CONNECTION)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }
}
