package com.nikonlink.app.studio

import androidx.compose.foundation.background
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
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nikonlink.app.R
import com.nikonlink.app.shared.common.AppSettings

internal val StudioGold = Color(0xFFFFC400)
internal val CameraBlack = Color(0xFF101114)

private val NotoSansSC = FontFamily(Font(R.font.noto_sans_sc, FontWeight.Normal, FontStyle.Normal))

private val CarbonDay = lightColorScheme(
    primary = StudioGold,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE9A6),
    onPrimaryContainer = Color(0xFF5E4500),
    secondary = Color(0xFF776000),
    secondaryContainer = Color(0xFFFFE9A6),
    onSecondaryContainer = Color(0xFF3D2F00),
    tertiary = Color(0xFF3E6B53),
    tertiaryContainer = Color(0xFFC7EBD2),
    onTertiaryContainer = Color(0xFF0D3A20),
    background = Color(0xFFF4F3EF),
    onBackground = Color(0xFF11141A),
    surface = Color.White,
    surfaceTint = StudioGold,
    onSurface = Color(0xFF11141A),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFFAF8F2),
    surfaceContainer = Color(0xFFEDEAE1),
    surfaceContainerHigh = Color(0xFFE5E1D7),
    surfaceContainerHighest = Color(0xFFDCD7CA),
    surfaceVariant = Color(0xFFEAE6DC),
    onSurfaceVariant = Color(0xFF68645A),
    outline = Color(0xFF8A8579),
    outlineVariant = Color(0xFFD9D4C8),
    inverseSurface = Color(0xFF1A1E26),
    inverseOnSurface = Color.White,
    inversePrimary = Color(0xFFFFD85A),
    error = Color(0xFFBC2F3D),
)

private val CarbonNight = darkColorScheme(
    primary = StudioGold,
    onPrimary = Color(0xFF3E2E00),
    primaryContainer = Color(0xFF604900),
    onPrimaryContainer = Color(0xFFFFE9A6),
    secondary = Color(0xFFFFD966),
    secondaryContainer = Color(0xFF3D3200),
    onSecondaryContainer = Color(0xFFFFE9A6),
    tertiary = Color(0xFF83D6A0),
    tertiaryContainer = Color(0xFF16452A),
    onTertiaryContainer = Color(0xFFC7EBD2),
    background = Color(0xFF0D0F13),
    onBackground = Color(0xFFF3F5FA),
    surface = Color(0xFF191D24),
    surfaceTint = StudioGold,
    onSurface = Color(0xFFF3F5FA),
    surfaceContainerLowest = Color(0xFF0B0D10),
    surfaceContainerLow = Color(0xFF15181D),
    surfaceContainer = Color(0xFF262722),
    surfaceContainerHigh = Color(0xFF30312A),
    surfaceContainerHighest = Color(0xFF3B3C32),
    surfaceVariant = Color(0xFF292A24),
    onSurfaceVariant = Color(0xFFBDB9A9),
    outline = Color(0xFF98927D),
    outlineVariant = Color(0xFF414137),
    inverseSurface = Color(0xFFE2E7F0),
    inverseOnSurface = Color(0xFF161B25),
    inversePrimary = Color(0xFF715600),
)


private val Type = Typography().let {
    it.copy(
        headlineLarge = it.headlineLarge.copy(fontFamily = NotoSansSC, fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp),
        headlineMedium = it.headlineMedium.copy(fontFamily = NotoSansSC, fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp),
        headlineSmall = it.headlineSmall.copy(fontFamily = NotoSansSC, fontWeight = FontWeight.Bold),
        titleLarge = it.titleLarge.copy(fontFamily = NotoSansSC, fontWeight = FontWeight.SemiBold, fontSize = 21.sp),
        titleMedium = it.titleMedium.copy(fontFamily = NotoSansSC, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleSmall = it.titleSmall.copy(fontFamily = NotoSansSC, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        bodyLarge = it.bodyLarge.copy(fontFamily = NotoSansSC, letterSpacing = 0.sp),
        bodyMedium = it.bodyMedium.copy(fontFamily = NotoSansSC, letterSpacing = 0.sp),
        bodySmall = it.bodySmall.copy(fontFamily = NotoSansSC, letterSpacing = 0.sp, lineHeight = 18.sp),
        labelLarge = it.labelLarge.copy(fontFamily = NotoSansSC, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        labelMedium = it.labelMedium.copy(fontFamily = NotoSansSC),
        labelSmall = it.labelSmall.copy(fontFamily = NotoSansSC),
    )
}

@Composable
internal fun StudioTheme(
    dark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (dark) CarbonNight else CarbonDay,
        typography = Type,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(6.dp),
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(14.dp),
            large = RoundedCornerShape(20.dp),
            extraLarge = RoundedCornerShape(28.dp),
        ),
        content = content,
    )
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
    Column(
        modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).background(MaterialTheme.colorScheme.surface),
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
        Modifier.fillMaxWidth().heightIn(min = 60.dp)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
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
