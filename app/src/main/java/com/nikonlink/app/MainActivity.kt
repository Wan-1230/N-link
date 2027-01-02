package com.nikonlink.app

import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import ui.feice.mochi.utils.mochiEnableEdgeToEdge
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nikonlink.app.camera.gallery.TransferViewModel
import com.nikonlink.app.camera.liveview.LiveViewViewModel
import com.nikonlink.app.camera.params.CameraParamsViewModel
import com.nikonlink.app.capture.RemoteShootingViewModel
import com.nikonlink.app.device.DashboardViewModel
import com.nikonlink.app.device.service.ConnectionService
import com.nikonlink.app.camera.gallery.AlbumSource
import com.nikonlink.app.camera.gallery.TransferManager
import com.nikonlink.app.studio.Destination
import com.nikonlink.app.studio.StudioApp
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_OPEN_TAB = "open_tab"
        const val TAB_ALBUM = 1
    }

    private val dashboard by viewModels<DashboardViewModel>()
    private val transfer by viewModels<TransferViewModel>()
    private val params by viewModels<CameraParamsViewModel>()
    private val remote by viewModels<RemoteShootingViewModel>()
    private val live by viewModels<LiveViewViewModel>()
    private val routes = Channel<Destination>(Channel.CONFLATED)

    override fun onCreate(savedInstanceState: Bundle?) {
        mochiEnableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleEntry(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                transfer.cameraReady.collect(transfer::onCameraReadyChanged)
            }
        }
        val routeEvents = routes.receiveAsFlow()
        setContent {
            StudioApp(
                dashboard = dashboard,
                transfer = transfer,
                params = params,
                remote = { remote },
                live = { live },
                routeEvents = routeEvents,
            )
        }
    }

    override fun onStart() {
        super.onStart()
        // The service owns USB attach listeners, auto-reconnect and the transfer queue.
        startForegroundService(Intent(this, ConnectionService::class.java))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleEntry(intent)
    }

    private fun handleEntry(intent: Intent) {
        when {
            intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                routes.trySend(Destination.Device)
                // On a cold launch the service checks already-attached devices on start.
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) dashboard.connectUsb()
            }
            intent.getIntExtra(EXTRA_OPEN_TAB, -1) == TAB_ALBUM ||
                intent.getBooleanExtra(TransferManager.EXTRA_OPEN_GALLERY_LOCAL, false) -> {
                if (intent.getBooleanExtra(TransferManager.EXTRA_OPEN_GALLERY_LOCAL, false)) {
                    // 保留旧通知入口的语义：查看传输完成通知时直接进入本地相册。
                    transfer.setAlbum(AlbumSource.LOCAL)
                }
                routes.trySend(Destination.Album)
            }
        }
    }
}
