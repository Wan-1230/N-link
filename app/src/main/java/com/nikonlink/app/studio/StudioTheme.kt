package com.nikonlink.app.studio

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nikonlink.app.ui.mochi.NLinkMochiTheme
import ui.feice.mochi.effect.elastic.mochiPressDeform
import ui.feice.mochi.shape.MochiRoundedRectangle
import ui.feice.mochi.theme.MochiTheme

internal val StudioGold = Color(0xFFF4B400)
internal val CameraBlack = Color(0xFF101114)

private val CarbonDay = lightColorScheme(
    primary = Color(0xFFD99400),
    onPrimary = Color(0xFF171308),
    primaryContainer = Color(0xFFFFE9A6),
    onPrimaryContainer = Color(0xFF4F3800),
    secondary = Color(0xFF1B1D24),
    secondaryContainer = Color(0xFFE7E9EF),
    onSecondaryContainer = Color(0xFF1E222B),
    tertiary = Color(0xFF0F766E),
    tertiaryContainer = Color(0xFFCCFBF1),
    onTertiaryContainer = Color(0xFF0D3A34),
    background = Color(0xFFF3F4F6),
    onBackground = Color(0xFF14161A),
    surface = Color.White,
    surfaceTint = StudioGold,
    onSurface = Color(0xFF14161A),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7F8FA),
    surfaceContainer = Color(0xFFEAECF0),
    surfaceContainerHigh = Color(0xFFE1E4EA),
    surfaceContainerHighest = Color(0xFFD7DBE3),
    surfaceVariant = Color(0xFFE7E9EF),
    onSurfaceVariant = Color(0xFF5D6370),
    outline = Color(0xFF8C92A0),
    outlineVariant = Color(0xFFE2E5EB),
    inverseSurface = Color(0xFF181B22),
    inverseOnSurface = Color.White,
    inversePrimary = Color(0xFFFFD85A),
    error = Color(0xFFDC2626),
)

private val CarbonNight = darkColorScheme(
    primary = StudioGold,
    onPrimary = Color(0xFF1A1404),
    primaryContainer = Color(0xFF4A3706),
    onPrimaryContainer = Color(0xFFFFE7A3),
    secondary = Color(0xFFE5C158),
    secondaryContainer = Color(0xFF282315),
    onSecondaryContainer = Color(0xFFF3E2B3),
    tertiary = Color(0xFF34D399),
    tertiaryContainer = Color(0xFF133A2E),
    onTertiaryContainer = Color(0xFFC7F5E3),
    background = Color(0xFF0F1115),
    onBackground = Color(0xFFF4F5F7),
    surface = Color(0xFF171A21),
    surfaceTint = StudioGold,
    onSurface = Color(0xFFF4F5F7),
    surfaceContainerLowest = Color(0xFF0A0B0E),
    surfaceContainerLow = Color(0xFF14171D),
    surfaceContainer = Color(0xFF1D212A),
    surfaceContainerHigh = Color(0xFF252A36),
    surfaceContainerHighest = Color(0xFF2E3443),
    surfaceVariant = Color(0xFF232732),
    onSurfaceVariant = Color(0xFF9EA4B2),
    outline = Color(0xFF7B8291),
    outlineVariant = Color(0xFF2B303D),
    inverseSurface = Color(0xFFE8ECF4),
    inverseOnSurface = Color(0xFF14171F),
    inversePrimary = Color(0xFF715600),
    error = Color(0xFFEF4444),
)

private val Type = Typography().let {
    it.copy(
        headlineLarge = it.headlineLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp),
        headlineMedium = it.headlineMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
        headlineSmall = it.headlineSmall.copy(fontWeight = FontWeight.Bold),
        titleLarge = it.titleLarge.copy(fontWeight = FontWeight.Bold, fontSize = 20.sp),
        titleMedium = it.titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleSmall = it.titleSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        bodyLarge = it.bodyLarge.copy(letterSpacing = 0.sp),
        bodyMedium = it.bodyMedium.copy(letterSpacing = 0.sp),
        bodySmall = it.bodySmall.copy(letterSpacing = 0.sp, lineHeight = 18.sp),
        labelLarge = it.labelLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        labelMedium = it.labelMedium.copy(fontWeight = FontWeight.Medium),
        labelSmall = it.labelSmall.copy(fontWeight = FontWeight.Medium),
    )
}

@Composable
internal fun StudioTheme(
    dark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    NLinkMochiTheme(forceDark = dark) {
        val mc = MochiTheme.colorScheme
        val base = if (mc.isDark) CarbonNight else CarbonDay
        // 将用户选定的多配色方案（尼康经典 / 光学松绿 / 胶片绯红 / 钛金暮蓝 / 壁纸 Monet）与纯黑暗房同步映射到 Material3
        val dynamicScheme = base.copy(
            primary = mc.primary,
            onPrimary = mc.onPrimary,
            primaryContainer = mc.primaryContainer,
            onPrimaryContainer = mc.onPrimaryContainer,
            secondary = mc.secondary,
            secondaryContainer = mc.secondaryContainer,
            onSecondaryContainer = mc.onSecondaryContainer,
            background = mc.background,
            onBackground = mc.onBackground,
            surface = if (mc.isDark) mc.surfaceContainerLow else mc.surfaceBright,
            surfaceTint = mc.primary,
            onSurface = mc.onSurface,
            surfaceContainerLowest = mc.surfaceContainerLowest,
            surfaceContainerLow = mc.surfaceContainerLow,
            surfaceContainer = mc.surfaceContainer,
            surfaceContainerHigh = mc.surfaceContainerHigh,
            surfaceContainerHighest = mc.surfaceContainerHighest,
            surfaceVariant = mc.surfaceVariant,
            onSurfaceVariant = mc.onSurfaceVariant,
            outline = mc.outline,
            outlineVariant = mc.outlineVariant,
            error = mc.error,
        )
        MaterialTheme(
            colorScheme = dynamicScheme,
            typography = Type,
            shapes = Shapes(
                extraSmall = MochiRoundedRectangle(8.dp),
                small = MochiRoundedRectangle(12.dp),
                medium = MochiRoundedRectangle(16.dp),
                large = MochiRoundedRectangle(22.dp),
                extraLarge = MochiRoundedRectangle(28.dp),
            ),
        ) {
            // 提供 Material3 LocalContentColor，确保未使用 Surface 包裹的暗色页（如 MochiTabScaffold 内部）文字与图标保持高对比前景色
            androidx.compose.runtime.CompositionLocalProvider(
                LocalContentColor provides dynamicScheme.onBackground,
                content = content,
            )
        }
    }
}

@Composable
fun StudioHeader(
    title: String,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            subtitle?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        actions()
    }
}

@Composable
internal fun BackHeader(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        StudioIcon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", onBack)
        Text(title, Modifier.semantics { heading() }.padding(start = 6.dp), style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
fun StudioIcon(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean = true) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(24.dp))
    }
}

@Composable
fun StudioGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val isDark = MochiTheme.colorScheme.isDark
    val shape = MochiRoundedRectangle(22.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .then(
                if (isDark) Modifier.border(0.75.dp, Color.White.copy(alpha = 0.06f), shape)
                else Modifier
            ),
        content = content,
    )
}

@Composable
fun StudioRow(
    icon: ImageVector,
    title: String,
    detail: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .then(
                if (onClick != null) Modifier.mochiPressDeform().clickable(role = Role.Button, onClick = onClick)
                else Modifier
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = colors.onSurface)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) trailing()
        else if (onClick != null) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = colors.outline)
    }
}

@Composable
fun StudioEmpty(
    icon: ImageVector,
    title: String,
    message: String,
    action: String? = null,
    onClick: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    MotionReveal {
        Column(
            Modifier.widthIn(max = 380.dp).padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(76.dp).background(colors.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(34.dp), tint = colors.onPrimaryContainer)
            }
            Spacer(Modifier.height(18.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onBackground, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            Text(message, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
            if (action != null) {
                Spacer(Modifier.height(20.dp))
                Button(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) { Text(action) }
            }
        }
    }
}
