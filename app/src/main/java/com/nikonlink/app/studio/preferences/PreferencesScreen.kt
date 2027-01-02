package com.nikonlink.app.studio

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nikonlink.app.camera.gallery.AlbumSort
import com.nikonlink.app.camera.gallery.TransferViewModel
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import com.nikonlink.app.camera.gallery.export.ExportTemplates
import com.nikonlink.app.device.DashboardViewModel
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.ui.glass.UiFlags
import com.nikonlink.app.ui.mochi.LocalNLinkAppearance
import com.nikonlink.app.ui.mochi.NLinkHeroCardStyle
import com.nikonlink.app.ui.mochi.NLinkPalettePickerRow
import com.nikonlink.app.ui.mochi.NLinkSegmentBar
import com.nikonlink.app.ui.mochi.NLinkThemePrefs
import kotlinx.collections.immutable.persistentListOf
import ui.feice.mochi.navigation.MochiTabScaffoldDefaults

private enum class PreferencePage(val title: String) {
    HOME("设置"), APPEARANCE("外观与主题"), ACCESS("权限与后台"), CONNECTION("设备连接"), TRANSFER("传输与保存"),
    MONITOR("拍摄与监看"), EXPORT("出片偏好"), LUT("调色库"), PRIVACY("隐私与数据"),
    DIAGNOSTICS("诊断与日志"), ABOUT("更新与支持")
}

// AppSettings 的其他写入方也使用同一个偏好文件。用不可变快照让跨页面修改在当前页即时可见。
internal class PreferenceSnapshot(source: AppSettings) {
    val quality = source.downloadQuality
    val destination = source.savePath
    val channel = source.connectionPreference
    val fiveGHz = source.preferWifi5GHz
    val network = source.staSubMode
    val protocol = source.staArchitecture
    val sync = source.autoDownload
    val marked = source.markAutoDownload
    val pair = source.rawPairDownloadMode
    val sort = AlbumSort.fromPersistence(source.albumSortDimension, source.albumSortDirection)
    val display = source.remoteDisplayMode
    val action = source.remoteActionMode
    val bulbSeconds = source.bulbDurationSeconds
    val histogram = source.histogramEnabled
    val pseudoColor = source.pseudoColorEnabled
    val waveform = source.waveformEnabled
    val zebra = source.zebraEnabled
    val peaking = source.peakingEnabled
    val safeArea = source.safeAreaEnabled
    val gps = source.shareKeepGps
    val location = source.cameraLocationEnabled
    val cloud = source.shutterCloudConsent
    val style = source.exportStyle
    val template = source.exportTemplateId
    val brandLogoId = source.exportBrandLogoId
    val watermark = source.exportWatermarkText
    val anchor = source.exportWatermarkAnchor
    val opacity = source.exportWatermarkOpacity
    val crop = source.exportCropAspect
    val angle = source.exportStraighten
    val grain = source.exportGrain
    val coarse = source.exportGrainCoarseness
    val highlights = source.exportGrainHighlightShare
    val lutId = source.exportLutId
    val lutName = source.exportLutName
    val lutStrength = source.exportLutStrength
    val np3Name = source.exportNp3Name
    val np3Strength = source.exportNp3Strength
    val filterId = source.exportFilterId
    val filterStrength = source.exportFilterStrength
}

@Composable
internal fun rememberPreferenceSnapshot(source: AppSettings): PreferenceSnapshot {
    val context = LocalContext.current.applicationContext
    var snapshot by remember(source) { mutableStateOf(PreferenceSnapshot(source)) }
    DisposableEffect(context, source) {
        val prefs = context.getSharedPreferences("nl_settings", Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            snapshot = PreferenceSnapshot(source)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        snapshot = PreferenceSnapshot(source)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return snapshot
}

@Composable
fun PreferencesScreen(dashboard: DashboardViewModel) {
    val settings = dashboard.settings
    val values = rememberPreferenceSnapshot(settings)
    val services: StudioPreferenceServices = viewModel()
    var page by rememberSaveable { mutableStateOf(PreferencePage.HOME) }
    var lutParent by rememberSaveable { mutableStateOf(PreferencePage.HOME) }
    val pages = rememberSaveableStateHolder()
    val back = { page = if (page == PreferencePage.LUT) lutParent else PreferencePage.HOME }
    BackHandler(enabled = page != PreferencePage.HOME, onBack = back)

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.TopCenter) {
        Crossfade(page, Modifier.widthIn(max = 680.dp).fillMaxSize(), label = "设置页面") { target ->
            pages.SaveableStateProvider(target.name) {
                Column(Modifier.fillMaxSize()) {
                    if (target == PreferencePage.HOME) {
                        StudioHeader(target.title)
                    } else {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(start = 8.dp, end = 20.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StudioIcon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", back)
                            Text(target.title, style = MaterialTheme.typography.titleLarge)
                        }
                    }
                    if (target == PreferencePage.LUT) {
                        PreferenceLibrary(values, settings)
                    } else {
                        val bottomClearance = MochiTabScaffoldDefaults.contentBottomPadding()
                        Column(
                            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                                .padding(horizontal = 20.dp).padding(bottom = bottomClearance + 24.dp)
                        ) {
                            when (target) {
                                PreferencePage.HOME -> PreferenceIndex(values, services) {
                                    lutParent = PreferencePage.HOME
                                    page = it
                                }
                                PreferencePage.APPEARANCE -> AppearancePreferences()
                                PreferencePage.ACCESS -> PreferenceAccess(services, settings)
                                PreferencePage.CONNECTION -> ConnectionPreferences(values, settings)
                                PreferencePage.TRANSFER -> TransferPreferences(values, settings)
                                PreferencePage.MONITOR -> MonitorPreferences(values, settings)
                                PreferencePage.EXPORT -> ExportPreferences(values, settings) {
                                    lutParent = PreferencePage.EXPORT
                                    page = PreferencePage.LUT
                                }
                                PreferencePage.PRIVACY -> PreferencePrivacy(values, settings, services) {
                                    page = PreferencePage.ACCESS
                                }
                                PreferencePage.DIAGNOSTICS -> PreferenceDiagnostics(services, values)
                                PreferencePage.ABOUT -> PreferenceAbout(services)
                                PreferencePage.LUT -> Unit
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PreferenceIndex(values: PreferenceSnapshot, services: StudioPreferenceServices, open: (PreferencePage) -> Unit) {
    val appearance = LocalNLinkAppearance.current
    val transferSummary = when {
        values.sync -> "自动下载已开"
        values.marked -> "标记后下载"
        else -> "手动下载"
    }
    val frame = ExportTemplates.byId(values.template)?.displayName ?: when (values.style) {
        "PARAM_BAR" -> "参数栏"
        "WHITE_BORDER" -> "白边"
        else -> "无相框"
    }
    PrefSection {
        PrefLine(
            Icons.Outlined.ColorLens,
            "外观与主题",
            "${NLinkThemePrefs.labelOf(appearance.themeMode)} · ${appearance.palette.label} · ${appearance.heroCardStyle.label}",
        ) { open(PreferencePage.APPEARANCE) }
    }
    PrefSection {
        PrefLine(Icons.Outlined.Link, "设备连接", values.channel + " · " + networkName(values.network)) {
            open(PreferencePage.CONNECTION)
        }
        PrefDivider()
        PrefLine(Icons.Outlined.FileDownload, "传输与保存", listOf(values.destination, values.quality, transferSummary).joinToString(" · ")) {
            open(PreferencePage.TRANSFER)
        }
        PrefDivider()
        PrefLine(Icons.Outlined.CenterFocusStrong, "拍摄与监看", "画面模式、曝光与构图辅助") { open(PreferencePage.MONITOR) }
    }
    PrefSection {
        PrefLine(Icons.Outlined.Tune, "出片偏好", "$frame · 品牌 Logo、裁剪、水印与颗粒") { open(PreferencePage.EXPORT) }
        PrefDivider()
        val filter = CuratedFilters.byId(values.filterId)?.name
        val colors = listOfNotNull(filter, values.lutName, values.np3Name).joinToString(" · ")
        PrefLine(Icons.Outlined.Palette, "调色库", colors.ifBlank { "内置滤镜、LUT 与尼康 NP3 曲线" }) { open(PreferencePage.LUT) }
    }
    PrefSection {
        PrefLine(Icons.Outlined.AdminPanelSettings, "权限与后台") { open(PreferencePage.ACCESS) }
        PrefDivider()
        PrefLine(Icons.Outlined.PrivacyTip, "隐私与数据") { open(PreferencePage.PRIVACY) }
        PrefDivider()
        PrefLine(Icons.Outlined.MonitorHeart, "诊断与日志") { open(PreferencePage.DIAGNOSTICS) }
        PrefDivider()
        PrefLine(Icons.Outlined.Info, "更新与支持", "N-Link  " + services.version) { open(PreferencePage.ABOUT) }
    }
}


@Composable
private fun AppearancePreferences() {
    val context = LocalContext.current
    val appearance = LocalNLinkAppearance.current

    PrefSection("深浅模式") {
        Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
            NLinkSegmentBar(
                selectedIndex = appearance.themeMode.coerceIn(0, 2),
                onSelect = { NLinkThemePrefs.setThemeMode(context, it) },
                items = persistentListOf("跟随系统", "浅色", "深色"),
                icons = persistentListOf("smartphone", "sun", "moon"),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    PrefSection("光学配色方案") {
        NLinkPalettePickerRow(
            selected = appearance.palette,
            onSelect = { NLinkThemePrefs.setPalette(context, it) },
        )
    }

    PrefSection("主页相机状态卡") {
        Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
            NLinkSegmentBar(
                selectedIndex = appearance.heroCardStyle.ordinal,
                onSelect = { idx ->
                    NLinkThemePrefs.setHeroCardStyle(context, NLinkHeroCardStyle.entries[idx])
                },
                items = persistentListOf(
                    NLinkHeroCardStyle.MIXED.label,
                    NLinkHeroCardStyle.GALLERY.label,
                    NLinkHeroCardStyle.INSTRUMENT.label,
                ),
                icons = persistentListOf("disc", "image", "gauge"),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    PrefSection("质感与暗房") {
        val glassDetail = if (appearance.reduceTransparency) {
            "系统已开启「降低透明度」，当前自动退化为纯色材质"
        } else {
            "底栏、相册选片工具栏与悬浮胶囊启用折射毛玻璃"
        }
        PrefSwitch(
            Icons.Outlined.BlurOn,
            "液态玻璃质感",
            appearance.glassEnabled && !appearance.reduceTransparency,
            glassDetail,
        ) { enabled ->
            UiFlags.prefs(context).edit().putBoolean(UiFlags.CLASSIC, !enabled).apply()
            UiFlags.notifyChanged()
        }
        PrefDivider()
        PrefSwitch(
            Icons.Outlined.DarkMode,
            "OLED 纯黑暗房",
            appearance.pureBlackDark,
            "深色模式下背景切换为纯黑 #000000，降低夜间外拍眩光",
        ) { NLinkThemePrefs.setPureBlackDark(context, it) }
    }
}

private fun networkName(value: String) =
    if (value == AppSettings.STA_MODE_PHONE_HOTSPOT) "手机热点" else "同一无线网络"

@Composable
private fun ConnectionPreferences(values: PreferenceSnapshot, settings: AppSettings) {
    PrefSection("传输通道") {
        PrefChoice(
            Icons.Outlined.Usb, "双通道优先级", values.channel,
            listOf(AppSettings.CONN_PREF_USB to "USB 优先", AppSettings.CONN_PREF_WIFI to "无线优先"),
            "USB 和局域网同时在线时使用"
        ) { settings.connectionPreference = it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            PrefDivider()
            PrefSwitch(Icons.Outlined.Wifi, "优先使用 5 GHz", values.fiveGHz, "连接相机热点时尝试，失败后自动回退") {
                settings.preferWifi5GHz = it
            }
        }
    }
    PrefSection("下次使用局域网连接") {
        PrefChoice(
            Icons.Outlined.Router, "网络环境", values.network,
            listOf(
                AppSettings.STA_MODE_SAME_WIFI to "相机与手机连接同一无线网络",
                AppSettings.STA_MODE_PHONE_HOTSPOT to "相机连接手机热点"
            )
        ) { settings.staSubMode = it }
        PrefDivider()
        PrefChoice(
            Icons.Outlined.SwapHoriz, "连接方式", values.protocol,
            listOf(
                AppSettings.STA_ARCH_PTP to "PTP/IP 直连 · 浏览与遥控",
                AppSettings.STA_ARCH_FTP to "FTP 收图 · 相机主动推送"
            )
        ) { settings.staArchitecture = it }
    }
}

@Composable
private fun TransferPreferences(values: PreferenceSnapshot, settings: AppSettings) {
    val context = LocalContext.current
    val transfer: TransferViewModel = viewModel()
    val rawPairEnabled: Boolean = remember(context) { com.nikonlink.app.shared.ui.glass.UiFlags.rawPairEnabled(context) }
    PrefSection("文件") {
        PrefChoice(
            Icons.Outlined.FolderOpen, "保存位置", values.destination,
            listOf(
                AppSettings.SAVE_PATH_DCIM to "系统相册 · DCIM/N-Link",
                AppSettings.SAVE_PATH_DOWNLOAD to "下载目录 · Download/N-Link"
            )
        ) { settings.savePath = it }
        PrefDivider()
        PrefChoice(
            Icons.Outlined.HighQuality, "下载画质", values.quality,
            listOf(AppSettings.QUALITY_ORIGINAL to "原图", AppSettings.QUALITY_COMPRESSED to "压缩 JPEG · RAW 保持原图")
        ) { settings.downloadQuality = it }
        if (rawPairEnabled) {
            PrefDivider()
            PrefChoice(
                Icons.Outlined.PhotoLibrary, "RAW + JPEG 配对文件", values.pair,
                listOf(
                    AppSettings.RAW_PAIR_MODE_BOTH to "同时下载",
                    AppSettings.RAW_PAIR_MODE_RAW to "只下载 RAW",
                    AppSettings.RAW_PAIR_MODE_JPEG to "只下载 JPEG"
                )
            ) { settings.rawPairDownloadMode = it }
        }
        PrefDivider()
        PrefChoice(
            Icons.Outlined.Sort, "默认相册排序", values.sort.menuLabel,
            AlbumSort.OPTIONS.map { it.menuLabel to (it.dimension.label + " · " + it.direction.label) },
            "下次初始化相册时生效"
        ) { label ->
            val sort = AlbumSort.OPTIONS.first { it.menuLabel == label }
            settings.albumSortDimension = sort.dimension.name
            settings.albumSortDirection = sort.direction.name
            transfer.setSort(sort)
        }
    }
    PrefSection("自动下载") {
        PrefSwitch(Icons.Outlined.Sync, "连接后同步新照片", values.sync, "连接就绪时，将最近未下载的照片加入队列，每次最多 20 张") {
            settings.autoDownload = it
        }
        PrefDivider()
        PrefSwitch(Icons.Outlined.BookmarkBorder, "标记后自动下载", values.marked, "相机在线时，标记的照片会加入传输队列") {
            settings.markAutoDownload = it
        }
    }
}

@Composable
private fun MonitorPreferences(values: PreferenceSnapshot, settings: AppSettings) {
    PrefSection("遥控拍摄") {
        PrefChoice(
            Icons.Outlined.Cast, "画面模式", values.display,
            listOf(AppSettings.DISPLAY_MODE_LINKED to "联动画面 · 相机与手机同时显示", AppSettings.DISPLAY_MODE_REMOTE to "遥控画面 · 手机监看，相机屏幕关闭")
        ) { settings.remoteDisplayMode = it }
        PrefDivider()
        PrefChoice(
            Icons.Outlined.Timer, "默认拍摄动作", values.action,
            listOf(AppSettings.ACTION_INTERVAL to "间隔拍摄", AppSettings.ACTION_BULB to "B 门长曝光")
        ) { settings.remoteActionMode = it }
        if (values.action == AppSettings.ACTION_BULB) {
            PrefDivider()
            val durations = (listOf(15, 30, 60, 120, 180, 300) + values.bulbSeconds).filter { it > 0 }.distinct().sorted()
            PrefChoice(Icons.Outlined.ShutterSpeed, "B 门定时", values.bulbSeconds.toString(), durations.map { it.toString() to "$it 秒" }) {
                settings.bulbDurationSeconds = it.toInt()
            }
        }
    }
    PrefSection("监看辅助") {
        PrefSwitch(Icons.Outlined.BarChart, "亮度直方图", values.histogram) { settings.histogramEnabled = it }
        PrefDivider()
        PrefSwitch(Icons.Outlined.Gradient, "伪彩色", values.pseudoColor, "用颜色标识亮度区间") { settings.pseudoColorEnabled = it }
        PrefDivider()
        PrefSwitch(Icons.Outlined.MultilineChart, "RGB 波形", values.waveform) { settings.waveformEnabled = it }
        PrefDivider()
        PrefSwitch(Icons.Outlined.Texture, "斑马纹", values.zebra, "标出高亮区域") { settings.zebraEnabled = it }
        PrefDivider()
        PrefSwitch(Icons.Outlined.FilterCenterFocus, "峰值对焦", values.peaking, "突出清晰的边缘") { settings.peakingEnabled = it }
        PrefDivider()
        PrefSwitch(Icons.Outlined.CropFree, "安全区", values.safeArea, "动作区 93% · 字幕区 90%") { settings.safeAreaEnabled = it }
    }
}
