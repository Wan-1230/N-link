package com.nikonlink.app.ui.mochi

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import ui.feice.mochi.basic.MochiAlign
import ui.feice.mochi.basic.MochiBarIconButton
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiButtonColors
import ui.feice.mochi.basic.MochiButtonDefaults
import ui.feice.mochi.basic.MochiButtonStyle
import ui.feice.mochi.basic.MochiDialog
import ui.feice.mochi.basic.MochiDialogAction
import ui.feice.mochi.basic.MochiDialogActionRole
import ui.feice.mochi.basic.MochiDropdown
import ui.feice.mochi.basic.MochiDropdownDefaults
import ui.feice.mochi.basic.MochiItem
import ui.feice.mochi.basic.MochiOpenMode
import ui.feice.mochi.basic.MochiProgressBar
import ui.feice.mochi.basic.MochiSheet
import ui.feice.mochi.basic.MochiSheetContent
import ui.feice.mochi.basic.MochiSheetHeader
import ui.feice.mochi.basic.MochiSheetState
import ui.feice.mochi.basic.MochiWavyProgressRing
import ui.feice.mochi.basic.Text
import ui.feice.mochi.effect.content.MochiBlurText
import ui.feice.mochi.effect.elastic.mochiPressDeform
import ui.feice.mochi.icons.MochiLucideIcon
import ui.feice.mochi.list.MochiListCard
import ui.feice.mochi.list.MochiListRow
import ui.feice.mochi.shape.MochiCapsule
import ui.feice.mochi.shape.MochiRoundedRectangle
import ui.feice.mochi.theme.MochiDefaults
import ui.feice.mochi.theme.MochiTheme
import ui.feice.mochi.theme.emphasized

/** 阳极氧化相机机身炭黑色阶（用于设备英雄卡与肩屏读数舱，形成标志性的光学硬件质感） */
val InstrumentSurfaceDark = Color(0xFF17181C)
val InstrumentSurfaceElevated = Color(0xFF22242B)
val InstrumentOnSurface = Color(0xFFF6F5F0)
val InstrumentMuted = Color(0xFF9EA2AE)
val InstrumentAccentGold = Color(0xFFF4B400)
val InstrumentConnectedGreen = Color(0xFF34D399)
val InstrumentRecordRed = Color(0xFFE53935)

/**
 * 破坏性操作按钮配色（适配 mochi-compose 0.7.0）。
 */
@Composable
fun nLinkDestructiveButtonColors(
    style: MochiButtonStyle = MochiButtonStyle.Filled,
): MochiButtonColors {
    val base = MochiButtonDefaults.colors(style)
    val cs = MochiTheme.colorScheme
    return when (style) {
        MochiButtonStyle.Filled, MochiButtonStyle.ProminentGlass -> base.copy(
            container = cs.error,
            content = cs.onError,
        )
        MochiButtonStyle.Tonal, MochiButtonStyle.Glass -> base.copy(
            container = cs.errorContainer,
            content = cs.onErrorContainer,
        )
        else -> base.copy(content = cs.error)
    }
}

/**
 * 状态胶囊（连接状态 / 通道状态），使用纯色阶与语义色点，不加装饰描边。
 */
@Composable
fun NLinkStatusBadge(
    text: String,
    dotColor: Color,
    modifier: Modifier = Modifier,
    darkSurface: Boolean = false,
) {
    val bg = if (darkSurface) Color.White.copy(alpha = 0.10f) else MochiDefaults.groupedContainer()
    val fg = if (darkSurface) InstrumentOnSurface else MochiTheme.colorScheme.onSurface
    Row(
        modifier = modifier
            .heightIn(min = 26.dp)
            .clip(MochiCapsule)
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = text,
            style = MochiTheme.textStyles.labelSmall.emphasized(),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 尼康 Z 机身英雄卡（Dashboard 视觉主角）：
 * 阳极氧化深炭底 + 精工肩屏 LCD 读数带 + 右侧 64dp 圆形主连接枢纽。
 */
@Composable
fun NikonCameraHeroCard(
    cameraName: String,
    channelTag: String,
    statusText: String,
    connected: Boolean,
    busy: Boolean,
    error: Boolean,
    batteryText: String,
    shutterText: String,
    storageText: String,
    showPrimaryHub: Boolean,
    onPrimaryHubClick: () -> Unit,
    modifier: Modifier = Modifier,
    accentOverride: Color? = null,
    headerTrailingExtra: (@Composable () -> Unit)? = null,
) {
    val accent = accentOverride ?: resolveDarkSurfaceAccent(LocalNLinkAppearance.current.palette, MochiTheme.colorScheme)
    val statusDot = when {
        connected -> InstrumentConnectedGreen
        busy -> accent
        error -> InstrumentRecordRed
        else -> InstrumentMuted.copy(alpha = 0.6f)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(MochiRoundedRectangle(28.dp))
            .background(InstrumentSurfaceDark)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // 顶行：通道徽标 + 在线状态点（绝不与正文重复）
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.22f)),
                    contentAlignment = Alignment.Center,
                ) {
                    MochiLucideIcon("aperture", tint = accent, size = 14.dp)
                }
                Text(
                    text = channelTag,
                    style = MochiTheme.textStyles.labelSmall.emphasized(),
                    color = InstrumentMuted,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                headerTrailingExtra?.invoke()
                NLinkStatusBadge(
                    text = when {
                        connected -> "已连接"
                        busy -> "连接中"
                        error -> "连接异常"
                        else -> "待机"
                    },
                    dotColor = statusDot,
                    darkSurface = true,
                )
            }
        }

        // 中央主角行：相机大型号 + 一句话实时状态 + 右侧圆形主操作枢纽
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MochiBlurText(
                    text = cameraName,
                    style = MochiTheme.textStyles.headlineMedium.emphasized(),
                    color = InstrumentOnSurface,
                )
                MochiBlurText(
                    text = statusText,
                    style = MochiTheme.textStyles.footnote,
                    color = InstrumentMuted,
                )
            }

            AnimatedVisibility(
                visible = showPrimaryHub,
                enter = fadeIn() + scaleIn(initialScale = 0.8f) + expandHorizontally(expandFrom = Alignment.End),
                exit = fadeOut() + scaleOut(targetScale = 0.8f) + shrinkHorizontally(shrinkTowards = Alignment.End),
            ) {
                val hubInteraction = remember { MutableInteractionSource() }
                val hubBg by animateColorAsState(
                    targetValue = when {
                        connected -> InstrumentConnectedGreen.copy(alpha = 0.18f)
                        busy -> InstrumentSurfaceElevated
                        else -> accent
                    },
                    label = "hubBg",
                )
                val hubContent = when {
                    connected -> InstrumentConnectedGreen
                    busy -> InstrumentRecordRed
                    else -> resolveDarkSurfaceOnAccent(accent)
                }
                Box(
                    modifier = Modifier
                        .size(62.dp)
                        .clip(CircleShape)
                        .background(hubBg)
                        .mochiPressDeform()
                        .clickable(
                            interactionSource = hubInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = onPrimaryHubClick,
                        )
                        .semantics {
                            contentDescription = when {
                                connected -> "断开连接"
                                busy -> "取消连接"
                                else -> "连接相机"
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy) {
                        MochiWavyProgressRing(
                            progress = null,
                            size = 54.dp,
                            strokeWidth = 3.dp,
                            color = accent,
                        ) {
                            MochiLucideIcon("x", tint = hubContent, size = 20.dp)
                        }
                    } else {
                        MochiLucideIcon(
                            name = if (connected) "power" else "link",
                            tint = hubContent,
                            size = 24.dp,
                        )
                    }
                }
            }
        }

        // 底部嵌入式肩屏 LCD 三联读数条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MochiRoundedRectangle(18.dp))
                .background(InstrumentSurfaceElevated)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LcdMiniStat(label = "电量", value = batteryText, modifier = Modifier.weight(1f))
            LcdMiniStat(label = "快门", value = shutterText, modifier = Modifier.weight(1f))
            LcdMiniStat(label = "余量", value = storageText, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun LcdMiniStat(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = MochiTheme.textStyles.labelSmall,
            color = InstrumentMuted,
            maxLines = 1,
        )
        Text(
            text = value,
            style = MochiTheme.textStyles.subhead.emphasized().copy(fontFeatureSettings = "tnum"),
            color = InstrumentOnSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 双环物理相机快门按钮（拍照 / 录像 / B门通用）：
 * 外圈精密定位环 + 内芯弹性按压形变；录像/B门激活态平滑收为圆角方块。
 */
@Composable
fun DualRingShutterButton(
    videoMode: Boolean,
    recordingOrBulbActive: Boolean,
    onClick: () -> Unit,
    contentDescriptionText: String,
    modifier: Modifier = Modifier,
    size: Dp = 76.dp,
    darkBackdrop: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val useLightRing = darkBackdrop || MochiTheme.colorScheme.isDark
    val ringColor = if (useLightRing) {
        Color.White.copy(alpha = 0.88f)
    } else {
        Color(0xFF181A20).copy(alpha = 0.28f)
    }
    val innerColor by animateColorAsState(
        targetValue = when {
            recordingOrBulbActive || videoMode -> InstrumentRecordRed
            useLightRing -> Color.White
            else -> Color(0xFF181A20)
        },
        label = "shutterInnerColor",
    )
    val innerSize by animateDpAsState(
        targetValue = if (recordingOrBulbActive) size * 0.38f else size * 0.74f,
        label = "shutterInnerSize",
    )
    val innerCorner by animateDpAsState(
        targetValue = if (recordingOrBulbActive) 9.dp else size * 0.37f,
        label = "shutterInnerCorner",
    )

    Box(
        modifier = modifier
            .size(size)
            .mochiPressDeform()
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = contentDescriptionText },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = 3.dp.toPx()
            drawCircle(
                color = ringColor,
                radius = (this.size.minDimension - strokePx) / 2f,
                style = Stroke(width = strokePx),
            )
        }
        Box(
            modifier = Modifier
                .size(innerSize)
                .clip(MochiRoundedRectangle(innerCorner))
                .background(innerColor),
        )
    }
}

/**
 * 光学取景器四角定位角标与微弱中心准星。
 */
@Composable
fun ViewfinderCornerReticle(
    modifier: Modifier = Modifier,
    color: Color = Color.White.copy(alpha = 0.36f),
) {
    Canvas(modifier = modifier) {
        val inset = 14.dp.toPx()
        val arm = 16.dp.toPx()
        val sw = 1.5.dp.toPx()
        val w = size.width
        val h = size.height

        // 左上
        drawLine(color, Offset(inset, inset), Offset(inset + arm, inset), sw, StrokeCap.Round)
        drawLine(color, Offset(inset, inset), Offset(inset, inset + arm), sw, StrokeCap.Round)
        // 右上
        drawLine(color, Offset(w - inset - arm, inset), Offset(w - inset, inset), sw, StrokeCap.Round)
        drawLine(color, Offset(w - inset, inset), Offset(w - inset, inset + arm), sw, StrokeCap.Round)
        // 左下
        drawLine(color, Offset(inset, h - inset - arm), Offset(inset, h - inset), sw, StrokeCap.Round)
        drawLine(color, Offset(inset, h - inset), Offset(inset + arm, h - inset), sw, StrokeCap.Round)
        // 右下
        drawLine(color, Offset(w - inset - arm, h - inset), Offset(w - inset, h - inset), sw, StrokeCap.Round)
        drawLine(color, Offset(w - inset, h - inset - arm), Offset(w - inset, h - inset), sw, StrokeCap.Round)

        // 微弱中心十字准星
        val cross = 7.dp.toPx()
        val cx = w / 2f
        val cy = h / 2f
        val subtle = color.copy(alpha = 0.22f)
        drawLine(subtle, Offset(cx - cross, cy), Offset(cx + cross, cy), 1.dp.toPx(), StrokeCap.Round)
        drawLine(subtle, Offset(cx, cy - cross), Offset(cx, cy + cross), 1.dp.toPx(), StrokeCap.Round)
    }
}

/**
 * 设备页等高精工指标卡（配合外层 Row 的 IntrinsicSize.Min，确保左右两卡严格等高）。
 */
@Composable
fun NLinkTelemetryTile(
    label: String,
    value: String,
    iconName: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    progress: Float? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val shape = MochiRoundedRectangle(22.dp)
    val interaction = remember { MutableInteractionSource() }
    val baseModifier = modifier
        .fillMaxHeight()
        .clip(shape)
        .background(MochiDefaults.groupedContainer())
        .then(
            if (onClick != null) {
                Modifier
                    .then(if (enabled) Modifier.mochiPressDeform() else Modifier)
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        enabled = enabled,
                        onClick = onClick,
                    )
            } else {
                Modifier
            },
        )
        .padding(16.dp)

    Column(
        modifier = baseModifier,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MochiTheme.textStyles.footnote,
                color = MochiTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val badgeBg = if (MochiTheme.colorScheme.isDark) {
                InstrumentAccentGold.copy(alpha = 0.16f)
            } else {
                Color(0xFFFFF3CC)
            }
            val badgeFg = if (MochiTheme.colorScheme.isDark) {
                InstrumentAccentGold
            } else {
                Color(0xFF9A6400)
            }
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(badgeBg),
                contentAlignment = Alignment.Center,
            ) {
                MochiLucideIcon(
                    name = iconName,
                    tint = badgeFg,
                    size = 15.dp,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = value,
                style = MochiTheme.textStyles.titleLarge.emphasized().copy(fontFeatureSettings = "tnum"),
                color = MochiTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (progress != null) {
                MochiProgressBar(
                    progress = progress.coerceIn(0f, 1f),
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Text(
                text = subtitle ?: " ",
                style = MochiTheme.textStyles.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MochiTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 主题色板圆点选择行（设置页外观定制）。
 */
@Composable
fun NLinkPalettePickerRow(
    selected: NLinkPalette,
    onSelect: (NLinkPalette) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NLinkPalette.entries.forEach { pal ->
            val isSelected = pal == selected
            val interaction = remember { MutableInteractionSource() }
            Column(
                modifier = Modifier
                    .mochiPressDeform()
                    .clickable(interactionSource = interaction, indication = null) { onSelect(pal) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(pal.swatch),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isSelected) {
                        MochiLucideIcon("check", tint = Color.White, size = 16.dp)
                    } else if (pal.useMonet) {
                        MochiLucideIcon("palette", tint = Color.White, size = 15.dp)
                    }
                }
                Text(
                    text = pal.label,
                    style = if (isSelected) MochiTheme.textStyles.labelSmall.emphasized()
                    else MochiTheme.textStyles.labelSmall,
                    color = if (isSelected) MochiTheme.colorScheme.primary
                    else MochiTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * 简约分段切换栏：
 * 去除多余的外框描边与厚重投影，采用单层柔和胶囊轨 + 轻量高亮滑块 + 弹簧位移，保持克制与通透。
 */
@Composable
fun NLinkSegmentBar(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    items: ImmutableList<String>,
    modifier: Modifier = Modifier,
    icons: ImmutableList<String>? = null,
    enabled: Boolean = true,
    height: Dp = 42.dp,
    darkSurface: Boolean = false,
) {
    if (items.isEmpty()) return
    val isDark = darkSurface || MochiTheme.colorScheme.isDark
    val safeIndex = selectedIndex.coerceIn(0, items.lastIndex)

    val trackShape = MochiCapsule
    val thumbShape = MochiCapsule
    val trackBg = if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.055f)
    val thumbBg = if (isDark) Color.White.copy(alpha = 0.13f) else Color.White
    val activeText = if (isDark) Color(0xFFF8FAFC) else Color(0xFF14161A)
    val inactiveText = if (isDark) Color(0xFF8D95A5) else Color(0xFF5D6370)
    val activeIconTint = if (isDark) MochiTheme.colorScheme.primary else Color(0xFF14161A)

    BoxWithConstraints(
        modifier = modifier
            .height(height)
            .clip(trackShape)
            .background(trackBg)
            .padding(3.dp),
    ) {
        val segWidth = maxWidth / items.size
        val thumbOffset by animateDpAsState(
            targetValue = segWidth * safeIndex,
            animationSpec = spring(
                dampingRatio = 0.84f,
                stiffness = Spring.StiffnessMedium,
            ),
            label = "segmentThumbOffset",
        )

        // 轻量弹簧滑块（无双层描边与厚重阴影）
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .width(segWidth)
                .fillMaxHeight()
                .then(
                    if (!isDark) {
                        Modifier.shadow(
                            elevation = 1.dp,
                            shape = thumbShape,
                            ambientColor = Color.Black.copy(alpha = 0.04f),
                            spotColor = Color.Black.copy(alpha = 0.08f),
                        )
                    } else {
                        Modifier
                    },
                )
                .clip(thumbShape)
                .background(thumbBg),
        )

        // 前景文字与图标层
        Row(modifier = Modifier.fillMaxSize()) {
            items.forEachIndexed { idx, label ->
                val selected = idx == safeIndex
                val interaction = remember { MutableInteractionSource() }
                val fg by animateColorAsState(
                    targetValue = if (selected) activeText else inactiveText,
                    label = "segFg_$idx",
                )
                val iconTint by animateColorAsState(
                    targetValue = if (selected) activeIconTint else inactiveText,
                    label = "segIcon_$idx",
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(thumbShape)
                        .then(if (enabled) Modifier.mochiPressDeform() else Modifier)
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            enabled = enabled,
                            role = Role.Tab,
                            onClick = { onSelect(idx) },
                        )
                        .padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val iconName = icons?.getOrNull(idx)
                    if (iconName != null) {
                        MochiLucideIcon(
                            name = iconName,
                            tint = iconTint.copy(alpha = if (enabled) 1f else 0.45f),
                            size = 15.dp,
                        )
                        Spacer(Modifier.width(5.dp))
                    }
                    Text(
                        text = label,
                        style = if (selected) MochiTheme.textStyles.footnote.emphasized()
                        else MochiTheme.textStyles.footnote,
                        color = fg.copy(alpha = if (enabled) 1f else 0.45f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * 底部选单选项条目，配合 [NLinkOptionSheet] 替代悬空割裂的浮窗下拉菜单。
 */
data class NLinkSheetOption(
    val title: String,
    val subtitle: String? = null,
    val icon: String? = null,
)

/**
 * 统一底部选择面板（MochiSheet）：
 * 贴底舒展、层级清晰、支持附带一行说明，彻底解决设置页与筛选下拉菜单悬空割裂的问题。
 */
@Composable
fun NLinkOptionSheet(
    state: MochiSheetState,
    title: String,
    options: ImmutableList<NLinkSheetOption>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    subtitle: String? = null,
) {
    MochiSheet(state = state) {
        MochiSheetHeader(
            title = title,
            navigationIcon = {
                MochiBarIconButton(onClick = { state.hide() }) {
                    MochiLucideIcon("x", contentDescription = "关闭")
                }
            },
        )
        MochiSheetContent {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MochiTheme.textStyles.footnote,
                        color = MochiTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                MochiListCard(showDividers = true) {
                    options.forEachIndexed { idx, opt ->
                        val isSelected = idx == selectedIndex
                        MochiListRow(
                            title = opt.title,
                            subtitle = opt.subtitle,
                            checked = isSelected,
                            leading = opt.icon?.let { iconName ->
                                {
                                    MochiLucideIcon(
                                        name = iconName,
                                        tint = if (isSelected) MochiTheme.colorScheme.primary
                                        else MochiTheme.colorScheme.onSurfaceVariant,
                                        size = 18.dp,
                                    )
                                }
                            },
                            onClick = {
                                onSelect(idx)
                                state.hide()
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 基于原生 [MochiDropdown] 的紧凑弹性变形下拉胶囊（用于相册筛选栏：媒体 / 格式 / 下载 / 保护）：
 * - 完整保留 Mochi 标志性的弹簧果冻变形动画（[MochiOpenMode.Cover] + `liquidCover = true`，由按钮本体原位无缝长成菜单，零悬空割裂）；
 * - 支持按下不松手直接滑选与 iOS 触感反馈。
 */
@Composable
fun NLinkFilterPill(
    label: String,
    active: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    options: ImmutableList<NLinkSheetOption>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: String? = null,
    alignEnd: Boolean = false,
) {
    val isDark = MochiTheme.colorScheme.isDark
    val primary = MochiTheme.colorScheme.primary
    // 保留 MochiDropdown 原生液态玻璃底色（不覆盖为实色不透明块），激活态叠加轻量主题色染光与高对比前景
    val defaults = MochiDropdownDefaults.dropdownColors()
    val buttonTint by animateColorAsState(
        targetValue = if (active) primary.copy(alpha = if (isDark) 0.24f else 0.18f) else defaults.buttonColor,
        label = "filterPillGlassBg",
    )
    val fg by animateColorAsState(
        targetValue = if (active) primary else MochiTheme.colorScheme.onSurface,
        label = "filterPillFg",
    )
    val selectedBg = primary.copy(alpha = if (isDark) 0.18f else 0.12f)
    val selectedFg = primary

    val mochiItems = remember(options, selectedIndex) {
        options.mapIndexed { idx, opt ->
            MochiItem(
                label = opt.title,
                checked = idx == selectedIndex,
                icon = opt.icon?.let { iconName ->
                    { tint -> MochiLucideIcon(iconName, tint = tint, size = 16.dp) }
                },
            )
        }.toImmutableList()
    }

    MochiDropdown(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        items = mochiItems,
        onItemClick = onSelect,
        selectedIndex = selectedIndex,
        colors = defaults.copy(
            buttonColor = buttonTint,
            buttonContentColor = fg,
            selectedColor = selectedBg,
            selectedContentColor = selectedFg,
        ),
        behavior = MochiDropdownDefaults.behavior(
            openMode = MochiOpenMode.Cover,
            align = if (alignEnd) MochiAlign.End else MochiAlign.Start,
            liquidCover = true,
        ),
        menuWidth = 196.dp,
        buttonMinHeight = 34.dp,
        buttonPadding = PaddingValues(start = 12.dp, end = 10.dp),
        modifier = modifier,
    ) {
        if (leadingIcon != null) {
            MochiLucideIcon(leadingIcon, tint = fg, size = 13.dp)
            Spacer(Modifier.width(4.dp))
        }
        Text(
            text = label,
            style = if (active) MochiTheme.textStyles.footnote.emphasized()
            else MochiTheme.textStyles.footnote,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(3.dp))
        MochiLucideIcon(
            name = "chevron-down",
            tint = fg.copy(alpha = 0.72f),
            size = 12.dp,
        )
    }
}

/**
 * 设置页行内原生弹性变形下拉选择器：
 * 直接调用 [MochiDropdown]（[MochiOpenMode.Cover] + `liquidCover = true`），
 * 既完整保留 Mochi 原生弹性果冻展开动画，又由右侧值胶囊原位直接变形长成菜单——彻底告别 `Detach` 分离悬空的割裂感。
 */
@Composable
fun NLinkInlineDropdownRow(
    title: String,
    value: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    options: ImmutableList<NLinkSheetOption>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    subtitle: String? = null,
) {
    val isDark = MochiTheme.colorScheme.isDark
    val primary = MochiTheme.colorScheme.primary
    val defaults = MochiDropdownDefaults.dropdownColors()
    val pillFg = MochiTheme.colorScheme.onSurface
    val selectedBg = primary.copy(alpha = if (isDark) 0.18f else 0.12f)
    val selectedFg = primary

    val mochiItems = remember(options, selectedIndex) {
        options.mapIndexed { idx, opt ->
            MochiItem(
                label = opt.title,
                checked = selectedIndex >= 0 && idx == selectedIndex,
                icon = opt.icon?.let { iconName ->
                    { tint -> MochiLucideIcon(iconName, tint = tint, size = 16.dp) }
                },
            )
        }.toImmutableList()
    }

    MochiListRow(
        title = title,
        subtitle = subtitle,
        onClick = { onExpandedChange(true) },
        trailing = {
            MochiDropdown(
                expanded = expanded,
                onExpandedChange = onExpandedChange,
                items = mochiItems,
                onItemClick = onSelect,
                selectedIndex = selectedIndex,
                colors = defaults.copy(
                    buttonContentColor = pillFg,
                    selectedColor = selectedBg,
                    selectedContentColor = selectedFg,
                ),
                behavior = MochiDropdownDefaults.behavior(
                    openMode = MochiOpenMode.Cover,
                    align = MochiAlign.End,
                    liquidCover = true,
                ),
                menuWidth = 204.dp,
                buttonMinHeight = 32.dp,
                buttonPadding = PaddingValues(start = 12.dp, end = 9.dp),
            ) {
                Text(
                    text = value,
                    style = MochiTheme.textStyles.footnote.emphasized(),
                    color = pillFg,
                    maxLines = 1,
                )
                Spacer(Modifier.width(3.dp))
                MochiLucideIcon(
                    name = "chevron-down",
                    tint = MochiTheme.colorScheme.onSurfaceVariant,
                    size = 12.dp,
                )
            }
        },
    )
}

/**
 * 单选弹窗：使用 MochiDialog + MochiListCard，保持 Mochi 动效与圆角体系。
 */
@Composable
fun NLinkSingleChoiceDialog(
    visible: Boolean,
    title: String,
    options: ImmutableList<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
    message: String? = null,
) {
    MochiDialog(
        visible = visible,
        onDismissRequest = onDismiss,
        title = title,
        message = message,
        dismissOnOutsideTap = true,
        actions = persistentListOf(
            MochiDialogAction("取消", MochiDialogActionRole.Cancel),
        ),
        content = {
            MochiListCard(showDividers = true) {
                options.forEachIndexed { index, option ->
                    MochiListRow(
                        title = option,
                        checked = index == selectedIndex,
                        onClick = {
                            onSelect(index)
                            onDismiss()
                        },
                    )
                }
            }
        },
    )
}

/**
 * 可复制/可选中长文本展示弹窗（连接诊断、关于应用、教程、常见问题）。
 */
@Composable
fun NLinkSelectableTextDialog(
    visible: Boolean,
    title: String,
    text: String,
    onDismiss: () -> Unit,
    primaryLabel: String? = null,
    onPrimaryClick: (() -> Unit)? = null,
    closeLabel: String = "关闭",
) {
    val actions = remember(primaryLabel, onPrimaryClick, closeLabel) {
        buildList {
            add(MochiDialogAction(closeLabel, MochiDialogActionRole.Cancel))
            if (primaryLabel != null && onPrimaryClick != null) {
                add(MochiDialogAction(primaryLabel, MochiDialogActionRole.Primary, onClick = onPrimaryClick))
            }
        }.toImmutableList()
    }
    MochiDialog(
        visible = visible,
        onDismissRequest = onDismiss,
        title = title,
        dismissOnOutsideTap = true,
        actions = actions,
        content = {
            SelectionContainer {
                Text(
                    text = text,
                    style = MochiTheme.textStyles.footnote,
                    color = MochiTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

/**
 * 统一专业相机横向磁吸刻度拨盘（拍摄页与全屏监看页共用）：
 * - 总高仅 ~76dp，嵌入曝光舱正上方，完全不遮挡取景画面；
 * - 横向磁吸卡位（SnapFlingBehavior）+ 触感棘轮反馈 + 直点任意可见档位 + 左右 ± 单档精调键；
 * - 可选右侧操作按钮（如「手输」自定义值）与说明副标题（如无镜头元数据提示）。
 */
@Composable
fun NLinkHorizontalDetentDial(
    title: String,
    items: ImmutableList<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    itemWidth: Dp = 62.dp,
    subtitle: String? = null,
    trailingActionLabel: String? = null,
    onTrailingAction: (() -> Unit)? = null,
) {
    if (items.isEmpty()) return
    val safeSelected = selectedIndex.coerceIn(0, items.lastIndex)
    val currentItems by rememberUpdatedState(items)
    val currentSelected by rememberUpdatedState(safeSelected)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = safeSelected)
    val snapFling = rememberSnapFlingBehavior(lazyListState = listState)
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    var activeIdx by remember { mutableIntStateOf(safeSelected) }
    var isProgrammaticScroll by remember { mutableStateOf(false) }

    LaunchedEffect(safeSelected) {
        if (safeSelected != activeIdx && !listState.isScrollInProgress) {
            activeIdx = safeSelected
            isProgrammaticScroll = true
            try {
                listState.scrollToItem(safeSelected)
            } finally {
                isProgrammaticScroll = false
            }
        }
    }

    val centeredIndex by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val visible = info.visibleItemsInfo
            if (visible.isEmpty()) return@derivedStateOf activeIdx
            val center = (info.viewportStartOffset + info.viewportEndOffset) / 2
            visible.minByOrNull { abs((it.offset + it.size / 2) - center) }?.index ?: activeIdx
        }
    }

    LaunchedEffect(listState) {
        var userDragged = false
        snapshotFlow { centeredIndex to listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { (idx, scrolling) ->
                if (isProgrammaticScroll) return@collect
                if (scrolling) {
                    userDragged = true
                }
                val validIdx = idx in currentItems.indices
                if (validIdx && idx != activeIdx) {
                    activeIdx = idx
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                if (!scrolling && userDragged) {
                    userDragged = false
                    if (validIdx && idx != currentSelected) {
                        currentOnSelect(idx)
                    }
                }
            }
    }

    fun stepTo(target: Int) {
        val clamped = target.coerceIn(0, currentItems.lastIndex)
        if (clamped == activeIdx && clamped == currentSelected) return
        activeIdx = clamped
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        currentOnSelect(clamped)
        scope.launch {
            isProgrammaticScroll = true
            try {
                listState.animateScrollToItem(clamped)
            } finally {
                isProgrammaticScroll = false
            }
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = title,
                    style = MochiTheme.textStyles.labelSmall.emphasized(),
                    color = InstrumentMuted,
                    maxLines = 1,
                )
                Text(
                    text = items.getOrElse(activeIdx) { "—" },
                    style = MochiTheme.textStyles.subhead.emphasized().copy(fontFeatureSettings = "tnum"),
                    color = InstrumentAccentGold,
                    maxLines = 1,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MochiTheme.textStyles.labelSmall,
                        color = InstrumentMuted.copy(alpha = 0.72f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (trailingActionLabel != null && onTrailingAction != null) {
                    val actInteraction = remember { MutableInteractionSource() }
                    Row(
                        modifier = Modifier
                            .clip(MochiCapsule)
                            .background(Color.White.copy(alpha = 0.10f))
                            .mochiPressDeform()
                            .clickable(
                                interactionSource = actInteraction,
                                indication = null,
                                role = Role.Button,
                                onClick = onTrailingAction,
                            )
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        MochiLucideIcon("pencil", tint = Color.White.copy(alpha = 0.85f), size = 12.dp)
                        Text(
                            text = trailingActionLabel,
                            style = MochiTheme.textStyles.labelSmall.emphasized(),
                            color = Color.White.copy(alpha = 0.90f),
                            maxLines = 1,
                        )
                    }
                }
                val closeInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.10f))
                        .mochiPressDeform()
                        .clickable(
                            interactionSource = closeInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = onClose,
                        )
                        .semantics { contentDescription = "收起刻度拨盘" },
                    contentAlignment = Alignment.Center,
                ) {
                    MochiLucideIcon("x", tint = Color.White.copy(alpha = 0.85f), size = 14.dp)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            NLinkDialStepButton(
                icon = "minus",
                desc = "减一档",
                enabled = activeIdx > 0,
                onClick = { stepTo(activeIdx - 1) },
            )

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
                    .clip(MochiRoundedRectangle(12.dp))
                    .background(Color.Black.copy(alpha = 0.34f)),
            ) {
                val sidePadding = ((maxWidth - itemWidth) / 2).coerceAtLeast(0.dp)

                LazyRow(
                    state = listState,
                    flingBehavior = snapFling,
                    contentPadding = PaddingValues(horizontal = sidePadding),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    itemsIndexed(items) { idx, label ->
                        val isCenter = idx == activeIdx
                        val tapInteraction = remember { MutableInteractionSource() }
                        Column(
                            modifier = Modifier
                                .width(itemWidth)
                                .fillMaxHeight()
                                .clickable(interactionSource = tapInteraction, indication = null) {
                                    stepTo(idx)
                                },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = label,
                                style = if (isCenter) {
                                    MochiTheme.textStyles.footnote.emphasized().copy(fontFeatureSettings = "tnum")
                                } else {
                                    MochiTheme.textStyles.labelSmall.copy(fontFeatureSettings = "tnum")
                                },
                                color = if (isCenter) InstrumentAccentGold else Color.White.copy(alpha = 0.56f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(4.dp))
                            Box(
                                modifier = Modifier
                                    .width(if (isCenter) 2.5.dp else 1.dp)
                                    .height(if (isCenter) 10.dp else 6.dp)
                                    .clip(MochiCapsule)
                                    .background(
                                        if (isCenter) InstrumentAccentGold
                                        else Color.White.copy(alpha = 0.28f),
                                    ),
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .width(2.dp)
                        .height(6.dp)
                        .clip(MochiCapsule)
                        .background(InstrumentAccentGold),
                )
            }

            NLinkDialStepButton(
                icon = "plus",
                desc = "加一档",
                enabled = activeIdx < items.lastIndex,
                onClick = { stepTo(activeIdx + 1) },
            )
        }
    }
}

@Composable
private fun NLinkDialStepButton(
    icon: String,
    desc: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(34.dp)
            .alpha(if (enabled) 1f else 0.35f)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.09f))
            .then(if (enabled) Modifier.mochiPressDeform() else Modifier)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = desc },
        contentAlignment = Alignment.Center,
    ) {
        MochiLucideIcon(icon, tint = Color.White, size = 15.dp)
    }
}
