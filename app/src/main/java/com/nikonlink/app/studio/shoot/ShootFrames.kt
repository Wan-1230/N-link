package com.nikonlink.app.studio

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.camera.liveview.AfEcho
import com.nikonlink.app.camera.liveview.AfModeMap
import com.nikonlink.app.camera.liveview.DecodePressure
import com.nikonlink.app.camera.liveview.FrameSampler
import com.nikonlink.app.camera.liveview.LiveViewHeader
import com.nikonlink.app.camera.liveview.LiveViewViewModel
import com.nikonlink.app.camera.liveview.LvFrameDecoder
import com.nikonlink.app.camera.liveview.LvLutPreview
import com.nikonlink.app.camera.liveview.PeakingMask
import com.nikonlink.app.camera.liveview.PseudoColorLut
import com.nikonlink.app.camera.liveview.RgbWaveform
import com.nikonlink.app.camera.liveview.ZebraMask
import com.nikonlink.app.shared.common.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

internal data class ShootAids(
    val histogram: Boolean,
    val waveform: Boolean,
    val zebra: Boolean,
    val peaking: Boolean,
    val falseColor: Boolean,
    val safeArea: Boolean,
    val zebraIre: Int = ZebraMask.DEFAULT_IRE,
    val peakThreshold: Int = PeakingMask.DEFAULT_THRESHOLD,
    val lut: LutLibrary.Entry? = null,
    val strength: Int = 100,
    val table: IntArray? = null,
) {
    constructor(settings: AppSettings) : this(
        settings.histogramEnabled, settings.waveformEnabled, settings.zebraEnabled,
        settings.peakingEnabled, settings.pseudoColorEnabled, settings.safeAreaEnabled
    )
}

internal class ShootImage(
    val image: ImageBitmap,
    val histogram: IntArray?,
    val waveform: ImageBitmap?,
)

internal class ShootFeed {
    var frame by mutableStateOf<ShootImage?>(null)
    var rotation by mutableStateOf(0)
    var focusState by mutableStateOf(AfEcho.FocusUi.IDLE)
    var focusArea by mutableStateOf(AfModeMap.FrameMode.UNKNOWN)
    var degraded by mutableStateOf(false)
    var decodeFailure by mutableStateOf(false)
    private var target = IntSize.Zero
    private var decoder: LvFrameDecoder? = null

    fun resize(size: IntSize, zoom: Float) {
        target = IntSize((size.width * zoom).toInt(), (size.height * zoom).toInt())
        decoder?.setTargetSize(target.width, target.height)
    }

    suspend fun collect(live: LiveViewViewModel, session: ShootSession): Unit = coroutineScope {
        val governor = DecodePressure.Governor()
        val pending = Channel<Pair<Bitmap, ShootAids>>(Channel.CONFLATED)
        val worker = launch(Dispatchers.Default) {
            val processor = ShootProcessor()
            for ((source, aids) in pending) {
                val result = processor.render(source, aids)
                withContext(Dispatchers.Main.immediate) { frame = result }
            }
        }
        val engine = LvFrameDecoder(this) { bitmap ->
            pending.trySend(bitmap to session.monitor)
        }
        decoder = engine
        engine.setTargetSize(target.width, target.height)
        engine.start()
        var lastWindow = engine.counters()
        try {
            live.latestFrame.collect { incoming ->
                val header = LiveViewHeader.parse(incoming.data)
                rotation = when (header?.rotation) {
                    90, 180, 270 -> header.rotation
                    else -> 0
                }
                focusState = header?.let(AfEcho::focusStateOf) ?: AfEcho.FocusUi.IDLE
                focusArea = AfModeMap.frameMode(header?.afMode ?: -1)
                engine.submit(incoming.data)
                val now = engine.counters()
                val submitted = now.submitted - lastWindow.submitted
                if (submitted >= 50) {
                    val delivered = now.delivered - lastWindow.delivered
                    val ratio = (delivered.toDouble() / submitted).coerceIn(0.0, 1.0)
                    val ms = engine.takeDecodeWindow() ?: Double.NaN
                    decodeFailure = delivered == 0
                    live.reportDecodeRatio(ratio)
                    if (ms.isFinite()) live.reportDecodeMs(ms)
                    val reduce = governor.onWindow(DecodePressure.Window(ratio, ms))
                    if (reduce != degraded) {
                        degraded = reduce
                        engine.setDegraded(reduce)
                        live.reportDecodePressure(reduce, ms, governor.lastReason)
                    }
                    lastWindow = now
                }
            }
        } finally {
            engine.stop()
            decoder = null
            pending.cancel()
            worker.cancel()
            frame = null
            decodeFailure = false
            degraded = false
        }
    }
}

@Composable
internal fun rememberShootFeed(
    live: LiveViewViewModel,
    session: ShootSession,
    running: Boolean,
): ShootFeed {
    val owner = LocalLifecycleOwner.current
    val feed = remember(live, session.link, running) { ShootFeed() }
    LaunchedEffect(feed, owner) {
        if (running) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            feed.collect(live, session)
        }
    }
    return feed
}

/** 单消费者复用取样和遮罩缓冲区，交给渲染线程的位图此后只读。 */
private class ShootProcessor {
    private val sampler = FrameSampler(128)
    private val scope = RgbWaveform(96, 56)
    private val scopePixels = IntArray(scope.columns * scope.levelBins)
    private var original = IntArray(0)
    private var output = IntArray(0)
    private var mask = IntArray(0)
    private var peaks: PeakingMask? = null

    fun render(source: Bitmap, aids: ShootAids): ShootImage {
        var histogram: IntArray? = null
        var waveform: ImageBitmap? = null
        if (aids.histogram || aids.waveform) {
            sampler.sample(source)?.let { sample ->
                val width = sampler.sampledWidth
                val height = sampler.sampledHeight
                if (aids.histogram) {
                    val bins = IntArray(64)
                    for (i in 0 until width * height) bins[PseudoColorLut.lumaOf(sample[i]) shr 2]++
                    histogram = bins
                }
                if (aids.waveform) waveform = renderWaveform(sample, width, height)
            }
        }
        val image = if (aids.zebra || aids.peaking || aids.falseColor || aids.table != null) {
            applyMasks(source, aids)
        } else source
        return ShootImage(image.asImageBitmap(), histogram, waveform)
    }

    private fun applyMasks(source: Bitmap, aids: ShootAids): Bitmap {
        val width = source.width
        val height = source.height
        val count = width * height
        if (original.size != count) {
            original = IntArray(count)
            output = IntArray(count)
            mask = IntArray(count)
        }
        source.getPixels(original, 0, width, 0, 0, width, height)
        if (aids.falseColor) {
            val palette = PseudoColorLut.palette
            for (i in original.indices) output[i] = palette[PseudoColorLut.lumaOf(original[i])]
        } else {
            original.copyInto(output)
            aids.table?.let { LvLutPreview.applyPixels(output, it) }
        }
        // 两种遮罩都基于原始亮度计算，避免把斑马纹或调色产生的边缘当成合焦。
        if (aids.zebra) {
            original.copyInto(mask)
            ZebraMask.mark(mask, width, height, thresholdIre = aids.zebraIre)
            val threshold = ZebraMask.lumaOfIre(aids.zebraIre)
            for (i in mask.indices) {
                if (PseudoColorLut.lumaOf(original[i]) >= threshold) output[i] = mask[i]
            }
        }
        if (aids.peaking) {
            if (peaks?.width != width || peaks?.height != height) peaks = PeakingMask(width, height)
            original.copyInto(mask)
            peaks?.mark(mask, threshold = aids.peakThreshold, color = 0)
            for (i in mask.indices) if (mask[i] == 0) output[i] = PeakingMask.DEFAULT_COLOR
        }
        return Bitmap.createBitmap(output, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun renderWaveform(sample: IntArray, width: Int, height: Int): ImageBitmap {
        scope.clear()
        scope.accumulate(sample, width, height)
        val gain = 255f / sqrt(scope.peak.coerceAtLeast(1).toFloat())
        for (column in 0 until scope.columns) {
            for (level in 0 until scope.levelBins) {
                var rgb = 0
                for (channel in 0..2) {
                    val hits = scope.countOf(channel, column, level)
                    val value = (gain * sqrt(hits.toFloat())).toInt().coerceIn(0, 255)
                    rgb = (rgb shl 8) or value
                }
                scopePixels[(scope.levelBins - level - 1) * scope.columns + column] =
                    if (rgb == 0) 0 else 0xff000000.toInt() or rgb
            }
        }
        return Bitmap.createBitmap(
            scopePixels, scope.columns, scope.levelBins, Bitmap.Config.ARGB_8888
        ).asImageBitmap()
    }
}
