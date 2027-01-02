package com.nikonlink.app.studio

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nikonlink.app.R
import com.nikonlink.app.camera.gallery.TransferQueueSummary
import com.nikonlink.app.camera.gallery.TransferViewModel
import com.nikonlink.app.camera.liveview.LiveViewViewModel
import com.nikonlink.app.camera.params.CameraParamsViewModel
import com.nikonlink.app.camera.share.ShareDraft
import com.nikonlink.app.capture.RemoteShootingViewModel
import com.nikonlink.app.device.DashboardViewModel
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import ui.feice.mochi.basic.MochiTabItem
import ui.feice.mochi.icons.MochiIconStyle
import ui.feice.mochi.icons.MochiLucideIcon
import ui.feice.mochi.navigation.MochiTabScaffold
import ui.feice.mochi.navigation.rememberMochiTabScaffoldState

internal enum class Destination(
    val title: String,
    val icon: ImageVector? = null,
    val lineIcon: Int? = null,
    val filledIcon: Int? = null,
) {
    Device("信息", lineIcon = R.drawable.ic_nav_home, filledIcon = R.drawable.ic_nav_home_filled),
    Album("相册", lineIcon = R.drawable.ic_nav_album, filledIcon = R.drawable.ic_nav_album_filled),
    Shoot("拍摄", lineIcon = R.drawable.ic_nav_camera, filledIcon = R.drawable.ic_nav_camera_filled),
    Color("调色", Icons.Outlined.Palette),
    Settings("设置", lineIcon = R.drawable.ic_nav_settings, filledIcon = R.drawable.ic_nav_settings_filled),
    Queue("传输队列", Icons.Outlined.FileDownload),
    Detail("相机详情", Icons.Outlined.Info),
    Publish("出片", Icons.Outlined.IosShare),
}

/** 底部五项主导航：左「信息 · 相册」，正中「联机拍摄」，右「调色 · 设置」。 */
private val primaryTabs = listOf(
    Destination.Device,
    Destination.Album,
    Destination.Shoot,
    Destination.Color,
    Destination.Settings,
)

private enum class StudioOverlay {
    QUEUE,
    DETAIL,
}

class PublishDraftModel : ViewModel() {
    /**
     * 跨 Tab 持久化的当前调色/出片草稿：
     * 允许在编辑中途自由切换到「信息 / 相册 / 拍摄 / 设置」，回来无缝继续编辑，
     * 不再因路由离开而清空草稿。
     */
    var draft by mutableStateOf<ShareDraft?>(null)
}

@Composable
internal fun StudioApp(
    dashboard: DashboardViewModel,
    transfer: TransferViewModel,
    params: CameraParamsViewModel,
    remote: () -> RemoteShootingViewModel,
    live: () -> LiveViewViewModel,
    routeEvents: Flow<Destination>,
) {
    val owner = checkNotNull(LocalViewModelStoreOwner.current)
    val publish = viewModel<PublishDraftModel>()
    val tabState = rememberMochiTabScaffoldState(initialIndex = 0)
    var overlay by rememberSaveable { mutableStateOf<StudioOverlay?>(null) }
    var preview by rememberSaveable { mutableStateOf(false) }
    var monitor by rememberSaveable { mutableStateOf(false) }

    val activeTab = primaryTabs.getOrElse(tabState.selectedIndex) { Destination.Device }
    val immersive = when {
        overlay != null -> false
        activeTab == Destination.Shoot -> monitor
        activeTab == Destination.Album -> preview
        else -> false
    }
    val forceDark = activeTab == Destination.Shoot || immersive

    val switchTo: (Destination) -> Unit = { target ->
        when (target) {
            Destination.Queue -> overlay = StudioOverlay.QUEUE
            Destination.Detail -> overlay = StudioOverlay.DETAIL
            Destination.Publish -> {
                overlay = null
                tabState.select(primaryTabs.indexOf(Destination.Color))
            }
            else -> {
                overlay = null
                val idx = primaryTabs.indexOf(target)
                if (idx >= 0) tabState.select(idx)
            }
        }
    }
    val toDevice = { switchTo(Destination.Device) }
    val toQueue = { overlay = StudioOverlay.QUEUE }
    val closeOverlay: () -> Unit = { overlay = null }

    BackHandler(enabled = overlay != null) { closeOverlay() }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(routeEvents) {
        routeEvents.collect { switchTo(it) }
    }

    val queue by transfer.queue.collectAsStateWithLifecycle()
    val queueSummary = remember(queue) { TransferQueueSummary.of(queue) }
    val albumBadge = when {
        queueSummary.active > 0 -> "${queueSummary.active}"
        queueSummary.failed > 0 -> "!"
        else -> null
    }
    val colorBadge = if (publish.draft != null) "●" else null

    // Mochi 原生五栏液态玻璃底栏（支持随滚动自动缩进 + 平板自适应侧边栏）
    val tabItems = remember(albumBadge, colorBadge) {
        persistentListOf(
            MochiTabItem(
                label = "信息",
                selectedIcon = { tint -> MochiLucideIcon("camera", style = MochiIconStyle.Filled, tint = tint) },
                icon = { tint -> MochiLucideIcon("camera", tint = tint) },
            ),
            MochiTabItem(
                label = "相册",
                badge = albumBadge,
                selectedIcon = { tint -> MochiLucideIcon("images", style = MochiIconStyle.Filled, tint = tint) },
                icon = { tint -> MochiLucideIcon("images", tint = tint) },
            ),
            MochiTabItem(
                label = "拍摄",
                selectedIcon = { tint -> MochiLucideIcon("aperture", style = MochiIconStyle.Filled, tint = tint) },
                icon = { tint -> MochiLucideIcon("aperture", tint = tint) },
            ),
            MochiTabItem(
                label = "调色",
                badge = colorBadge,
                selectedIcon = { tint -> MochiLucideIcon("palette", style = MochiIconStyle.Filled, tint = tint) },
                icon = { tint -> MochiLucideIcon("palette", tint = tint) },
            ),
            MochiTabItem(
                label = "设置",
                selectedIcon = { tint -> MochiLucideIcon("settings", style = MochiIconStyle.Filled, tint = tint) },
                icon = { tint -> MochiLucideIcon("settings", tint = tint) },
            ),
        )
    }

    val systemDark = isSystemInDarkTheme()
    StudioTheme(dark = forceDark) {
        val actualDark = forceDark || ui.feice.mochi.theme.MochiTheme.colorScheme.isDark || systemDark
        val activity = LocalContext.current as Activity
        DisposableEffect(immersive, actualDark) {
            val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            bars.isAppearanceLightStatusBars = !actualDark
            bars.isAppearanceLightNavigationBars = !actualDark
            if (immersive) {
                bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                bars.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                bars.show(WindowInsetsCompat.Type.systemBars())
            }
            onDispose { if (immersive) bars.show(WindowInsetsCompat.Type.systemBars()) }
        }

        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                // 当全屏预览/全屏监看或二级页打开时让出屏幕，退出即无缝回到原 Tab 液态玻璃底栏
                if (immersive) {
                    when (activeTab) {
                        Destination.Album -> AlbumScreen(
                            transfer, dashboard.settings, toDevice, toQueue,
                            openShare = { draft ->
                                publish.draft = draft
                                preview = false
                                switchTo(Destination.Color)
                            },
                            fullscreen = true, setFullscreen = { preview = it },
                        )
                        Destination.Shoot -> ShootScreen(
                            live(), remote(), params, dashboard, toDevice, true, { monitor = it },
                        )
                        else -> Unit
                    }
                } else {
                    MochiTabScaffold(
                        items = tabItems,
                        state = tabState,
                        swipeBetweenTabs = false,
                        collapseOnScroll = true,
                        adaptiveNavigation = true,
                    ) { index ->
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background)
                                .windowInsetsPadding(WindowInsets.statusBars),
                        ) {
                            when (primaryTabs.getOrElse(index) { Destination.Device }) {
                                Destination.Device -> DeviceScreen(
                                    dashboard, transfer, params,
                                    openAlbum = { switchTo(Destination.Album) },
                                    openShoot = { switchTo(Destination.Shoot) },
                                    openQueue = toQueue,
                                    openDetail = { overlay = StudioOverlay.DETAIL },
                                )
                                Destination.Album -> AlbumScreen(
                                    transfer, dashboard.settings, toDevice, toQueue,
                                    openShare = { draft ->
                                        publish.draft = draft
                                        switchTo(Destination.Color)
                                    },
                                    fullscreen = preview, setFullscreen = { preview = it },
                                )
                                Destination.Shoot -> ShootScreen(
                                    live(), remote(), params, dashboard, toDevice, monitor, { monitor = it },
                                )
                                Destination.Color -> ColorStudioScreen(
                                    draftModel = publish,
                                    transfer = transfer,
                                    settings = dashboard.settings,
                                    openAlbum = { switchTo(Destination.Album) },
                                )
                                Destination.Settings -> PreferencesScreen(dashboard)
                                else -> Unit
                            }
                        }
                    }
                }

                // 传输队列 / 相机详情二级覆盖页
                AnimatedContent(
                    targetState = overlay,
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    label = "StudioOverlay",
                ) { activeOverlay ->
                    if (activeOverlay != null) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background)
                                .windowInsetsPadding(WindowInsets.safeDrawing),
                        ) {
                            when (activeOverlay) {
                                StudioOverlay.QUEUE -> QueueScreen(transfer, closeOverlay)
                                StudioOverlay.DETAIL -> CameraScreen(dashboard, transfer, params, closeOverlay)
                            }
                        }
                    }
                }
            }

            SnackbarHost(
                snackbar,
                Modifier
                    .align(androidx.compose.ui.Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 84.dp),
            )
        }
        TransferMessages(transfer, snackbar)
    }
}

@Composable
private fun TransferMessages(transfer: TransferViewModel, snackbar: SnackbarHostState) {
    LaunchedEffect(transfer) {
        merge(transfer.message, transfer.managerMessage)
            .filter { it.isNotBlank() && it != "未连接" && !it.startsWith("本地共 ") }
            .collectLatest { snackbar.showSnackbar(it, duration = SnackbarDuration.Short) }
    }
}
