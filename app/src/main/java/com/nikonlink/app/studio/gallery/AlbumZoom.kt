package com.nikonlink.app.studio

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import kotlin.math.abs

private fun Offset.constrained(size: IntSize, ratio: Float, scale: Float): Offset {
    if (scale <= 1 || ratio <= 0) return Offset.Zero
    val width = minOf(size.width.toFloat(), size.height * ratio)
    val height = width / ratio
    val xLimit = ((width * scale - size.width) / 2).coerceAtLeast(0f)
    val yLimit = ((height * scale - size.height) / 2).coerceAtLeast(0f)
    return Offset(x.coerceIn(-xLimit, xLimit), y.coerceIn(-yLimit, yLimit))
}

@Composable
internal fun Modifier.albumZoom(
    active: Boolean,
    ratio: Float,
    onTap: () -> Unit,
    onDismiss: () -> Unit
): Modifier {
    var size by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var interacting by remember { mutableStateOf(false) }
    val tap by rememberUpdatedState(onTap)
    val dismiss by rememberUpdatedState(onDismiss)
    val aspect by rememberUpdatedState(ratio)
    val dismissThreshold = with(LocalDensity.current) { 128.dp.toPx() }
    val renderedScale by animateFloatAsState(
        scale, if (interacting) snap() else spring(stiffness = Spring.StiffnessMediumLow),
        label = "预览缩放"
    )
    val renderedOffset by animateOffsetAsState(
        offset, if (interacting) snap() else spring(stiffness = Spring.StiffnessMediumLow),
        label = "预览位置"
    )

    LaunchedEffect(active, size, ratio) {
        if (!active) scale = 1f
        offset = offset.constrained(size, ratio, scale)
    }
    return onSizeChanged { size = it }
        .pointerInput(active) {
            if (!active) return@pointerInput
            detectTapGestures(
                onTap = { tap() },
                onDoubleTap = { position ->
                    scale = if (scale > 1f) 1f else 2.5f
                    val center = Offset(size.width / 2f, size.height / 2f)
                    offset = ((center - position) * (scale - 1f)).constrained(size, aspect, scale)
                }
            )
        }
        .pointerInput(active) {
            if (!active) return@pointerInput
            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false)
                val center = Offset(size.width / 2f, size.height / 2f)
                var transform = false
                var pulling = false
                var released = false
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressed = event.changes.count { it.pressed }
                        if (pressed == 0) {
                            released = true
                            if (interacting) event.changes.forEach { it.consume() }
                            break
                        }
                        if (event.changes.any { it.isConsumed }) break
                        if (pressed > 1) {
                            transform = true
                            pulling = false
                        }
                        if (!transform && !pulling) {
                            val delta = event.changes.first().position - first.position
                            if (delta.getDistance() < viewConfiguration.touchSlop) continue
                            when {
                                scale > 1f -> transform = true
                                delta.y > abs(delta.x) -> pulling = true
                                else -> break // 原始尺寸的横滑交给 HorizontalPager
                            }
                        }
                        interacting = true
                        if (pulling) {
                            offset = Offset(0f, (offset.y + event.calculatePan().y).coerceAtLeast(0f))
                        } else {
                            val zoom = event.calculateZoom()
                            val next = (scale * zoom).coerceIn(1f, 6f)
                            val focus = event.calculateCentroid(useCurrent = false)
                            if (focus != Offset.Unspecified) {
                                val pivot = focus - center
                                offset = (pivot + (offset - pivot) * (next / scale) + event.calculatePan())
                                    .constrained(size, aspect, next)
                            }
                            scale = next
                        }
                        event.changes.forEach { it.consume() }
                    }
                } finally {
                    interacting = false
                    if (pulling) {
                        if (released && offset.y > minOf(dismissThreshold, size.height * .23f)) dismiss()
                        offset = Offset.Zero
                    }
                }
            }
        }
        .graphicsLayer {
            scaleX = renderedScale
            scaleY = renderedScale
            translationX = renderedOffset.x
            translationY = renderedOffset.y
        }
}
