package com.nikonlink.app.ui.mochi

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.nikonlink.app.shared.ui.glass.UiFlags
import ui.feice.mochi.anim.LocalMochiReduceMotion
import ui.feice.mochi.basic.MochiToastHost
import ui.feice.mochi.basic.MochiToastState
import ui.feice.mochi.basic.rememberMochiToastState
import ui.feice.mochi.effect.overscroll.ProvideMochiOverscroll
import ui.feice.mochi.icons.MochiLucide
import ui.feice.mochi.theme.ColorSchemeMode
import ui.feice.mochi.theme.MochiColorScheme
import ui.feice.mochi.theme.MochiGlass
import ui.feice.mochi.theme.MochiGlassStyle
import ui.feice.mochi.theme.MochiMaterials
import ui.feice.mochi.theme.MochiScrollEdge
import ui.feice.mochi.theme.MochiTheme
import ui.feice.mochi.theme.MochiTopBarStyle
import ui.feice.mochi.theme.PaletteStyle
import ui.feice.mochi.theme.ThemeController
import ui.feice.mochi.theme.animateMochiColorScheme
import ui.feice.mochi.theme.mochiGlassMaterials

val LocalNLinkToast = staticCompositionLocalOf<MochiToastState> {
    error("LocalNLinkToast not provided")
}

val LocalNLinkAppearance = staticCompositionLocalOf<NLinkAppearanceState> {
    error("LocalNLinkAppearance not provided")
}

/**
 * 主页相机状态卡外观样式：
 * - [MIXED]：默认混搭（紧凑精工肩屏小卡 + 柔化实拍底图 + 右侧 62dp 圆形连接圆盘 + 嵌入式 LCD 读数）；
 * - [GALLERY]：上游原版 1.66:1 实拍画廊大图卡；
 * - [INSTRUMENT]：纯阳极氧化炭黑精工硬件小卡（无底图、极简高对比）。
 */
enum class NLinkHeroCardStyle(val id: String, val label: String) {
    MIXED("mixed", "精工圆盘"),
    GALLERY("gallery", "实拍画廊"),
    INSTRUMENT("instrument", "极简仪表"),
    ;

    companion object {
        fun fromId(id: String?): NLinkHeroCardStyle =
            entries.firstOrNull { it.id == id } ?: MIXED
    }
}

/**
 * 精选光学配色方案：
 * 默认使用「尼康经典」（纯净中性瓷白画布 + 曜黑主控 + 尼康琥珀金高光，深色模式为阳极氧化暗房 + 琥珀金），
 * 同时支持一键切换光学松绿、胶片绯红、钛金暮蓝与系统壁纸动态取色（Monet）。
 */
enum class NLinkPalette(
    val id: String,
    val label: String,
    val swatch: Color,
    val style: PaletteStyle,
    val useMonet: Boolean = false,
) {
    NIKON_AMBER("nikon_amber", "尼康经典", Color(0xFFD99400), PaletteStyle.Neutral),
    OPTICAL_JADE("optical_jade", "光学松绿", Color(0xFF0F766E), PaletteStyle.TonalSpot),
    FILM_CRIMSON("film_crimson", "胶片绯红", Color(0xFFC82829), PaletteStyle.TonalSpot),
    TITANIUM_BLUE("titanium_blue", "钛金暮蓝", Color(0xFF2563EB), PaletteStyle.TonalSpot),
    WALLPAPER_MONET("monet", "壁纸取色", Color(0xFF64748B), PaletteStyle.TonalSpot, useMonet = true),
    ;

    companion object {
        fun fromId(id: String?): NLinkPalette = entries.firstOrNull { it.id == id } ?: NIKON_AMBER
    }
}

/**
 * 将 Mochi 动态色板精修为画廊级中性摄影器材色阶：
 * - 浅色模式保持纯净微冷瓷白底色（#F3F4F6）与纯白卡片（#FFFFFF），杜绝发黄/发灰泥浊感；
 * - 深色模式保持阳极氧化炭黑层次（#0F1115 / #171A21），并完全尊重纯黑暗房开关；
 * - 「尼康经典」在浅色采用曜黑主控 + 暖琥珀容器，深色转为高亮度尼康金，兼具高对比度与专业相机辨识度。
 */
private fun MochiColorScheme.refineForOpticalStudio(
    palette: NLinkPalette,
    pureBlackDark: Boolean,
): MochiColorScheme {
    if (palette.useMonet) {
        return withPureBlackDark(pureBlackDark)
    }
    val neutralized = if (!isDark) {
        copy(
            background = Color(0xFFF3F4F6),
            onBackground = Color(0xFF14161A),
            surface = Color(0xFFF3F4F6),
            onSurface = Color(0xFF14161A),
            surfaceVariant = Color(0xFFE7E9EF),
            onSurfaceVariant = Color(0xFF5D6370),
            surfaceBright = Color(0xFFFFFFFF),
            surfaceDim = Color(0xFFE5E7EC),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFF3F4F6),
            surfaceContainer = Color(0xFFEAECF0),
            surfaceContainerHigh = Color(0xFFE1E4EA),
            surfaceContainerHighest = Color(0xFFD7DBE3),
            outline = Color(0xFF8C92A0),
            outlineVariant = Color(0xFFE2E5EB),
        )
    } else {
        copy(
            background = Color(0xFF0F1115),
            onBackground = Color(0xFFF4F5F7),
            surface = Color(0xFF0F1115),
            onSurface = Color(0xFFF4F5F7),
            surfaceVariant = Color(0xFF232732),
            onSurfaceVariant = Color(0xFF9EA4B2),
            surfaceBright = Color(0xFF2B303C),
            surfaceDim = Color(0xFF0A0B0E),
            surfaceContainerLowest = Color(0xFF0A0B0E),
            surfaceContainerLow = Color(0xFF14171D),
            surfaceContainer = Color(0xFF1A1E26),
            surfaceContainerHigh = Color(0xFF222731),
            surfaceContainerHighest = Color(0xFF2B313E),
            outline = Color(0xFF6B7280),
            outlineVariant = Color(0xFF2A2F3A),
        )
    }

    val tuned = if (palette == NLinkPalette.NIKON_AMBER) {
        if (!isDark) {
            neutralized.copy(
                primary = Color(0xFF1B1D24),
                onPrimary = Color(0xFFFFFFFF),
                primaryContainer = Color(0xFFE9ECF2),
                onPrimaryContainer = Color(0xFF1B1D24),
                secondary = Color(0xFFC47F00),
                onSecondary = Color(0xFFFFFFFF),
                secondaryContainer = Color(0xFFFFF1C7),
                onSecondaryContainer = Color(0xFF6E4400),
                surfaceTint = Color(0xFF1B1D24),
            )
        } else {
            neutralized.copy(
                primary = Color(0xFFF4B400),
                onPrimary = Color(0xFF161308),
                primaryContainer = Color(0xFF33290E),
                onPrimaryContainer = Color(0xFFFDE68A),
                secondary = Color(0xFFE5C158),
                onSecondary = Color(0xFF1A1508),
                secondaryContainer = Color(0xFF282315),
                onSecondaryContainer = Color(0xFFF3E2B3),
                surfaceTint = Color(0xFFF4B400),
            )
        }
    } else {
        neutralized
    }

    return tuned.withPureBlackDark(pureBlackDark)
}

/**
 * 主题外观偏好（保存在 nl_settings，与 AppCompatDelegate 同步）。
 */
object NLinkThemePrefs {
    private const val PREFS_NAME = "nl_settings"
    const val KEY_THEME_MODE = "mochi_theme_mode"
    const val KEY_PALETTE = "mochi_palette_id"
    const val KEY_PURE_BLACK = "mochi_pure_black_dark"
    const val KEY_HERO_CARD_STYLE = "mochi_hero_card_style"

    const val MODE_SYSTEM = 0
    const val MODE_LIGHT = 1
    const val MODE_DARK = 2

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getHeroCardStyle(context: Context): NLinkHeroCardStyle =
        NLinkHeroCardStyle.fromId(prefs(context).getString(KEY_HERO_CARD_STYLE, NLinkHeroCardStyle.MIXED.id))

    fun setHeroCardStyle(context: Context, style: NLinkHeroCardStyle) {
        prefs(context).edit().putString(KEY_HERO_CARD_STYLE, style.id).apply()
        UiFlags.notifyChanged()
    }

    fun getThemeMode(context: Context): Int {
        val p = prefs(context)
        if (p.contains(KEY_THEME_MODE)) {
            return p.getInt(KEY_THEME_MODE, MODE_SYSTEM).coerceIn(MODE_SYSTEM, MODE_DARK)
        }
        return when (AppCompatDelegate.getDefaultNightMode()) {
            AppCompatDelegate.MODE_NIGHT_NO -> MODE_LIGHT
            AppCompatDelegate.MODE_NIGHT_YES -> MODE_DARK
            else -> MODE_SYSTEM
        }
    }

    fun setThemeMode(context: Context, mode: Int) {
        val clamped = mode.coerceIn(MODE_SYSTEM, MODE_DARK)
        prefs(context).edit().putInt(KEY_THEME_MODE, clamped).apply()
        val nightMode = when (clamped) {
            MODE_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            MODE_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
        UiFlags.notifyChanged()
    }

    fun getPalette(context: Context): NLinkPalette =
        NLinkPalette.fromId(prefs(context).getString(KEY_PALETTE, NLinkPalette.NIKON_AMBER.id))

    fun setPalette(context: Context, palette: NLinkPalette) {
        prefs(context).edit().putString(KEY_PALETTE, palette.id).apply()
        UiFlags.notifyChanged()
    }

    fun getPureBlackDark(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PURE_BLACK, false)

    fun setPureBlackDark(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PURE_BLACK, enabled).apply()
        UiFlags.notifyChanged()
    }

    fun labelOf(mode: Int): String = when (mode) {
        MODE_LIGHT -> "浅色"
        MODE_DARK -> "深色"
        else -> "跟随系统"
    }
}

@Stable
class NLinkAppearanceState(
    themeMode: Int,
    palette: NLinkPalette,
    pureBlackDark: Boolean,
    heroCardStyle: NLinkHeroCardStyle,
    glassEnabled: Boolean,
    reduceTransparency: Boolean,
    reduceMotion: Boolean,
) {
    var themeMode by mutableIntStateOf(themeMode)
    var palette by mutableStateOf(palette)
    var pureBlackDark by mutableStateOf(pureBlackDark)
    var heroCardStyle by mutableStateOf(heroCardStyle)
    var glassEnabled by mutableStateOf(glassEnabled)
    var reduceTransparency by mutableStateOf(reduceTransparency)
    var reduceMotion by mutableStateOf(reduceMotion)
}

@Composable
fun rememberNLinkAppearanceState(): NLinkAppearanceState {
    val context = LocalContext.current
    val state = remember(context) {
        NLinkAppearanceState(
            themeMode = NLinkThemePrefs.getThemeMode(context),
            palette = NLinkThemePrefs.getPalette(context),
            pureBlackDark = NLinkThemePrefs.getPureBlackDark(context),
            heroCardStyle = NLinkThemePrefs.getHeroCardStyle(context),
            glassEnabled = UiFlags.glassEnabled(context),
            reduceTransparency = UiFlags.reduceTransparency(context),
            reduceMotion = UiFlags.systemAnimationsOff(context),
        )
    }

    DisposableEffect(context, state) {
        val refresh = {
            state.themeMode = NLinkThemePrefs.getThemeMode(context)
            state.palette = NLinkThemePrefs.getPalette(context)
            state.pureBlackDark = NLinkThemePrefs.getPureBlackDark(context)
            state.heroCardStyle = NLinkThemePrefs.getHeroCardStyle(context)
            state.glassEnabled = UiFlags.glassEnabled(context)
            state.reduceTransparency = UiFlags.reduceTransparency(context)
            state.reduceMotion = UiFlags.systemAnimationsOff(context)
        }
        val owner = Any()
        UiFlags.observe(owner, refresh)
        val prefs = UiFlags.prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == NLinkThemePrefs.KEY_THEME_MODE ||
                key == NLinkThemePrefs.KEY_PALETTE ||
                key == NLinkThemePrefs.KEY_PURE_BLACK ||
                key == NLinkThemePrefs.KEY_HERO_CARD_STYLE ||
                key == UiFlags.CLASSIC ||
                key == UiFlags.REDUCE_TRANSPARENCY ||
                key == UiFlags.MOTION
            ) {
                refresh()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            UiFlags.unobserve(owner)
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
    return state
}

/**
 * N-Link 根部 Mochi 主题容器：
 * 结合尼康光学色彩体系（支持多色板与 OLED 纯黑暗房）、Mochi 液态玻璃与越界回弹物理。
 */
@Composable
fun NLinkMochiTheme(
    forceDark: Boolean = false,
    glassOverride: Boolean? = null,
    toastState: MochiToastState = rememberMochiToastState(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val appearance = rememberNLinkAppearanceState()

    LaunchedEffect(context) {
        MochiLucide.preload(context)
    }

    val palette = appearance.palette
    val colorMode = when {
        forceDark -> if (palette.useMonet) ColorSchemeMode.MonetDark else ColorSchemeMode.Dark
        palette.useMonet -> when (appearance.themeMode) {
            NLinkThemePrefs.MODE_LIGHT -> ColorSchemeMode.MonetLight
            NLinkThemePrefs.MODE_DARK -> ColorSchemeMode.MonetDark
            else -> ColorSchemeMode.MonetSystem
        }
        else -> when (appearance.themeMode) {
            NLinkThemePrefs.MODE_LIGHT -> ColorSchemeMode.Light
            NLinkThemePrefs.MODE_DARK -> ColorSchemeMode.Dark
            else -> ColorSchemeMode.System
        }
    }

    val controller = remember {
        ThemeController(
            colorSchemeMode = colorMode,
            keyColor = palette.swatch,
            paletteStyle = palette.style,
            pureBlackDark = appearance.pureBlackDark,
        )
    }
    controller.colorSchemeMode = colorMode
    controller.keyColor = palette.swatch
    controller.paletteStyle = palette.style
    controller.pureBlackDark = appearance.pureBlackDark

    val useGlass = glassOverride ?: (appearance.glassEnabled && !appearance.reduceTransparency)
    val materials = remember(useGlass) {
        if (useGlass) {
            mochiGlassMaterials(
                glass = MochiGlass(style = MochiGlassStyle.Regular),
                scrollEdge = MochiScrollEdge.of(MochiTopBarStyle.Frosted),
            )
        } else {
            MochiMaterials(
                scrollEdge = MochiScrollEdge.of(MochiTopBarStyle.SolidFade),
            )
        }
    }

    val resolvedScheme = animateMochiColorScheme(
        controller.currentColorScheme().refineForOpticalStudio(
            palette = palette,
            pureBlackDark = appearance.pureBlackDark,
        ),
    )

    CompositionLocalProvider(
        LocalNLinkToast provides toastState,
        LocalNLinkAppearance provides appearance,
        LocalMochiReduceMotion provides appearance.reduceMotion,
    ) {
        MochiTheme(
            colors = resolvedScheme,
            materials = materials,
        ) {
            ProvideMochiOverscroll {
                Box(modifier = Modifier.fillMaxSize()) {
                    content()
                    MochiToastHost(toastState)
                }
            }
        }
    }
}

/**
 * 为固定暗色阳极氧化表面（主页相机卡 / 拍摄暗房仪表盘）解析高对比度强调色：
 * 在浅色主题下，「尼康经典」的全局 primary 是深曜黑（#1B1D24），在深炭底上对比度不足，
 * 此处统一提升为高亮度尼康金；其余色板在浅色模式下也优先取亮色高光，保证图标与圆盘清晰可读。
 */
fun resolveDarkSurfaceAccent(palette: NLinkPalette, scheme: MochiColorScheme): Color = when {
    scheme.isDark -> scheme.primary
    palette == NLinkPalette.NIKON_AMBER -> InstrumentAccentGold
    palette == NLinkPalette.OPTICAL_JADE -> Color(0xFF2DD4BF)
    palette == NLinkPalette.FILM_CRIMSON -> Color(0xFFF87171)
    palette == NLinkPalette.TITANIUM_BLUE -> Color(0xFF60A5FA)
    else -> scheme.inversePrimary
}

fun resolveDarkSurfaceOnAccent(accent: Color): Color {
    val luminance = 0.2126f * accent.red + 0.7152f * accent.green + 0.0722f * accent.blue
    return if (luminance > 0.42f) Color(0xFF14120B) else Color.White
}

