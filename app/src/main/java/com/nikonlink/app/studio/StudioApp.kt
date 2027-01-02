package com.nikonlink.app.studio

import android.app.Activity
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.*
import com.nikonlink.app.camera.gallery.TransferViewModel
import com.nikonlink.app.camera.liveview.LiveViewViewModel
import com.nikonlink.app.camera.params.CameraParamsViewModel
import com.nikonlink.app.camera.share.ShareDraft
import com.nikonlink.app.capture.RemoteShootingViewModel
import com.nikonlink.app.device.DashboardViewModel
import com.nikonlink.app.R
import com.nikonlink.app.ui.mochi.InstrumentAccentGold
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import ui.feice.mochi.effect.elastic.mochiPressDeform
import ui.feice.mochi.shape.MochiCapsule
import ui.feice.mochi.theme.MochiTheme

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
private val tabs = listOf(
    Destination.Device,
    Destination.Album,
    Destination.Shoot,
    Destination.Color,
    Destination.Settings,
)

class PublishDraftModel : ViewModel() {
    /**
     * 跨 Tab 持久化的当前调色/出片草稿：
     * 允许在编辑中途自由切换到「信息 / 相册 / 拍摄 / 设置」，回来无缝继续编辑，
     * 不再因路由离开而清空草稿。
     */
    var draft by mutableStateOf<ShareDraft?>(null)
}

private fun NavHostController.switchTab(tab: Destination) {
    if (currentDestination?.route == tab.name) return
    if (currentDestination?.route !in tabs.map { it.name }) popBackStack()
    if (currentDestination?.route == tab.name) return
    navigate(tab.name) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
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
    val controller = rememberNavController()
    val entry by controller.currentBackStackEntryAsState()
    val route = entry?.destination?.route ?: Destination.Device.name
    val owner = checkNotNull(LocalViewModelStoreOwner.current)
    val publish = viewModel<PublishDraftModel>()
    var preview by rememberSaveable { mutableStateOf(false) }
    var monitor by rememberSaveable { mutableStateOf(false) }
    val immersive = when (route) {
        Destination.Shoot.name -> monitor
        Destination.Album.name -> preview
        else -> false
    }
    val showTabs = !immersive && tabs.any { it.name == route }
    val dark = isSystemInDarkTheme() || route == Destination.Shoot.name || immersive
    val toDevice = { controller.switchTab(Destination.Device) }
    val toQueue = { controller.navigate(Destination.Queue.name) { launchSingleTop = true } }
    val onBack: () -> Unit = { controller.popBackStack() }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(routeEvents) {
        routeEvents.collect { controller.switchTab(it) }
    }
    StudioTheme(dark) {
        val activity = LocalContext.current as Activity
        DisposableEffect(immersive, dark) {
            val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            bars.isAppearanceLightStatusBars = !dark
            bars.isAppearanceLightNavigationBars = !dark
            if (immersive) {
                bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                bars.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                bars.show(WindowInsetsCompat.Type.systemBars())
            }
            onDispose { if (immersive) bars.show(WindowInsetsCompat.Type.systemBars()) }
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                val wide = maxWidth >= 680.dp && maxHeight >= 340.dp
                val primary = tabs.firstOrNull { it.name == route }
                Row(Modifier.fillMaxSize()) {
                    if (wide && showTabs) {
                        StudioNavigation(primary, true, controller::switchTab)
                    }
                    Column(Modifier.weight(1f)) {
                        Column(Modifier.weight(1f)) {
                            Box(Modifier.weight(1f)) {
                            NavHost(
                                navController = controller,
                                startDestination = Destination.Device.name,
                                modifier = Modifier.fillMaxSize(),
                                enterTransition = {
                                    val index = tabs.indexOfFirst { it.name == targetState.destination.route }
                                    val from = tabs.indexOfFirst { it.name == initialState.destination.route }
                                    val shift = if (index < 0) 3 else if (index < from) -14 else 14
                                    fadeIn(tween(220)) + slideInHorizontally(tween(300, easing = FastOutSlowInEasing)) { it / shift }
                                },
                                exitTransition = { fadeOut(tween(140)) },
                                popEnterTransition = { fadeIn(tween(200)) + slideInHorizontally(tween(230)) { -it / 12 } },
                                popExitTransition = { fadeOut(tween(150)) + slideOutHorizontally(tween(240)) { it / 4 } },
                            ) {
                                Destination.entries.forEach { destination ->
                                    composable(destination.name) {
                                        // The activity supplies Hilt's factory and owns hardware sessions across routes.
                                        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                                            when (destination) {
                                                Destination.Device -> DeviceScreen(
                                                    dashboard, transfer, params,
                                                    openAlbum = { controller.switchTab(Destination.Album) },
                                                    openShoot = { controller.switchTab(Destination.Shoot) },
                                                    openQueue = toQueue,
                                                    openDetail = { controller.navigate(Destination.Detail.name) { launchSingleTop = true } },
                                                )
                                                Destination.Album -> AlbumScreen(
                                                    transfer, dashboard.settings, toDevice, toQueue,
                                                    openShare = { draft ->
                                                        publish.draft = draft
                                                        controller.switchTab(Destination.Color)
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
                                                    openAlbum = { controller.switchTab(Destination.Album) },
                                                )
                                                Destination.Settings -> PreferencesScreen(dashboard)
                                                Destination.Queue -> QueueScreen(transfer, onBack)
                                                Destination.Detail -> CameraScreen(dashboard, transfer, params, onBack)
                                                Destination.Publish -> ColorStudioScreen(
                                                    draftModel = publish,
                                                    transfer = transfer,
                                                    settings = dashboard.settings,
                                                    openAlbum = { controller.switchTab(Destination.Album) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            }
                            SnackbarHost(
                                snackbar,
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                        if (!wide && showTabs) StudioNavigation(primary, false, controller::switchTab)
                    }
                }
            }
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

@Composable
private fun StudioNavigation(current: Destination?, rail: Boolean, onSelect: (Destination) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val isDark = MochiTheme.colorScheme.isDark
    val haptic = LocalHapticFeedback.current
    val item: @Composable (Destination, Modifier) -> Unit = { tab, sizing ->
        val active = tab == current
        val isCenterShoot = tab == Destination.Shoot && !rail
        val interaction = remember { MutableInteractionSource() }
        val tint by animateColorAsState(
            targetValue = when {
                isCenterShoot && active -> Color(0xFF1A1404)
                isCenterShoot -> if (isDark) InstrumentAccentGold else Color(0xFF17181C)
                active -> if (isDark) InstrumentAccentGold else Color(0xFF14161A)
                else -> colors.onSurfaceVariant
            },
            animationSpec = tween(180),
            label = "Tab tint",
        )
        val lift by animateFloatAsState(
            targetValue = if (active) 1f else 0f,
            animationSpec = spring(dampingRatio = 0.74f, stiffness = Spring.StiffnessMedium),
            label = "Tab lift",
        )
        Column(
            sizing
                .heightIn(min = if (rail) 64.dp else 58.dp)
                .clip(MochiCapsule)
                .mochiPressDeform()
                .selectable(
                    selected = active,
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Tab,
                    onClick = {
                        if (!active) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelect(tab)
                        }
                    },
                )
                .padding(vertical = if (isCenterShoot) 4.dp else 6.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (isCenterShoot) {
                val centerBg by animateColorAsState(
                    targetValue = when {
                        active -> InstrumentAccentGold
                        isDark -> Color(0xFF282D3A)
                        else -> Color(0xFF17181C)
                    },
                    label = "centerShootBg",
                )
                val centerIconTint = when {
                    active -> Color(0xFF171308)
                    else -> InstrumentAccentGold
                }
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .graphicsLayer {
                            val s = 1f + lift * 0.06f
                            scaleX = s
                            scaleY = s
                        }
                        .clip(CircleShape)
                        .background(centerBg)
                        .border(
                            width = 1.5.dp,
                            color = if (active) Color.White.copy(alpha = 0.45f)
                            else InstrumentAccentGold.copy(alpha = 0.45f),
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (tab.lineIcon != null && tab.filledIcon != null) {
                        Icon(
                            painterResource(if (active) tab.filledIcon else tab.lineIcon),
                            tab.title,
                            Modifier.size(22.dp),
                            tint = centerIconTint,
                        )
                    }
                }
            } else {
                Box(Modifier.width(46.dp).height(28.dp), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.fillMaxSize().graphicsLayer {
                            scaleX = 0.45f + lift * 0.55f
                            alpha = lift.coerceIn(0f, 1f)
                        }.clip(MochiCapsule).background(
                            if (isDark) InstrumentAccentGold.copy(alpha = 0.16f)
                            else Color(0xFF14161A).copy(alpha = 0.08f)
                        ),
                    )
                    if (tab.lineIcon != null && tab.filledIcon != null) {
                        Icon(
                            painterResource(if (active) tab.filledIcon else tab.lineIcon),
                            tab.title,
                            Modifier.size(21.dp).graphicsLayer { scaleX = 1f + lift * 0.06f; scaleY = scaleX },
                            tint = tint,
                        )
                    } else if (tab.icon != null) {
                        Icon(
                            tab.icon,
                            tab.title,
                            Modifier.size(21.dp).graphicsLayer { scaleX = 1f + lift * 0.06f; scaleY = scaleX },
                            tint = tint,
                        )
                    }
                }
                Text(
                    tab.title,
                    color = tint,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
    }
    if (rail) {
        Column(
            Modifier
                .width(78.dp)
                .fillMaxHeight()
                .background(colors.surface)
                .selectableGroup()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 16.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            tabs.forEach { item(it, Modifier.fillMaxWidth()) }
        }
    } else {
        val dockBg = if (isDark) Color(0xFF191D26) else Color.White
        val dockBorder = if (isDark) Color.White.copy(alpha = 0.09f) else Color.Black.copy(alpha = 0.06f)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.background)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 520.dp)
                    .shadow(
                        elevation = if (isDark) 14.dp else 10.dp,
                        shape = MochiCapsule,
                        ambientColor = Color.Black.copy(alpha = if (isDark) 0.45f else 0.10f),
                        spotColor = Color.Black.copy(alpha = if (isDark) 0.55f else 0.14f),
                    )
                    .clip(MochiCapsule)
                    .background(dockBg)
                    .border(0.75.dp, dockBorder, MochiCapsule)
                    .selectableGroup()
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEach { item(it, Modifier.weight(1f)) }
            }
        }
    }
}
