package com.nikonlink.app.camera.liveview

import com.nikonlink.app.shared.ui.ControlStates
import com.nikonlink.app.shared.ui.NlFeedback
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import com.nikonlink.app.shared.ui.glass.GlassTokens
import com.nikonlink.app.shared.ui.glass.NlGlass
import com.nikonlink.app.shared.ui.glass.UiFlags
import com.nikonlink.app.shared.ui.widget.ToolItemView
import com.nikonlink.app.shared.ui.widget.TickRulerView
import com.nikonlink.app.MainActivity
import com.nikonlink.app.R
import com.nikonlink.app.camera.gallery.export.LutStore
import com.nikonlink.app.camera.liveview.panels.LiveViewPanelsController
import com.nikonlink.app.databinding.FragmentLiveviewBinding
import com.nikonlink.app.capture.RemoteShootingViewModel
import com.nikonlink.app.camera.params.CameraParamsViewModel
import com.nikonlink.app.device.connect.ConnectionManager
import com.nikonlink.app.device.usb.UsbPtpManager
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.ui.ShutterFeedback
import com.nikonlink.app.shared.ui.pressEffect
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import kotlin.math.max
import timber.log.Timber
import com.nikonlink.app.shared.ui.Motion

/**
 * 全屏实时取景器（v2.7 重构 · 飓风相机参考范式）。
 *
 * 三层结构：取景层（预览/网格/水平仪/伪彩/对焦框）→ 信息层（顶栏 + 悬浮暗卡）
 * → 控制层（参数快览条 + 双页工具栏 + 快门行），参数选择走底部 sheet 刻度尺。
 * 能力清单与重构前逐条对齐：见交付核对表，Manager/PTP 层零改动。
 */
@AndroidEntryPoint
class LiveViewFragment : Fragment() {

    companion object {
        private const val EXTRA_AUTO_START = "auto_start"
        private const val FOCUS_INDICATOR_SIZE = 64f

        /** 悬浮卡距屏幕顶部的基准距离（顶栏高度 + 一点间隙），实际值再叠加挖孔安全区 */
        private const val CARD_STACK_TOP_DP = 60f

        /** 横屏无操作自动收起控件的延迟 */
        private const val AUTO_HIDE_DELAY_MS = 3500L

        fun newAutoStart(): LiveViewFragment {
            return LiveViewFragment().apply {
                arguments = Bundle().apply { putBoolean(EXTRA_AUTO_START, true) }
            }
        }
    }

    private var _binding: FragmentLiveviewBinding? = null
    private val binding get() = _binding!!

    private val viewModel: LiveViewViewModel by viewModels()
    private val paramsViewModel: CameraParamsViewModel by viewModels()
    private val shootingViewModel: RemoteShootingViewModel by viewModels()

    /**
     * 直方图开关状态。与遥控页共用同一持久化键（AppSettings.histogramEnabled），
     * 全屏与非全屏来回切换不会改变开关状态，两边入口互相同步。
     */
    @Inject lateinit var settings: AppSettings

    /** 相机连接判定（USB / WiFi PTP 任一通道连通即视为可远程控制） */
    @Inject lateinit var connectionManager: ConnectionManager
    @Inject lateinit var usbPtpManager: UsbPtpManager

    /** 模式切换进行中标记：防止重复下发，下发期间入口置灰 */
    private var modeSwitching = false

    /** 伪彩闸门（UiFlags.TONE_TOOLS）是否开着：回退开关，不是运行时偏好 */
    private var toneAvailable = false

    /**
     * FR-60：实时 LUT 生效中（与伪彩/波形/斑马/峰值互斥）。
     * 它们都叠加在监看画面上：LUT 改色后再叠伪彩/斑马，颜色含义会互相污染
     * （伪彩按亮度上色、斑马按 clipping 上色，但用户看到的是调色后的画面），
     * 所以按 PRD 要求「自动置灰并提示」，而不是让两者同时画。
     */
    private var lvLutMutex = false

    private val toneOn: Boolean get() = settings.pseudoColorEnabled && toneAvailable && !lvLutMutex
    private val waveformOn: Boolean get() = settings.waveformEnabled && toneAvailable && !lvLutMutex

    /**
     * C1 三个工具**不走** [toneAvailable]（UiFlags.TONE_TOOLS）闸门。
     * 那一条管的是影调类工具；斑马纹/安全区是曝光与构图类，绑过去会让
     * "只想看安全框"的用户被迫打开整套影调工具。
     */
    private val zebraOn: Boolean get() = settings.zebraEnabled && !lvLutMutex
    private val peakingOn: Boolean get() = settings.peakingEnabled && !lvLutMutex
    private val safeAreaOn: Boolean get() = settings.safeAreaEnabled

    /** 斑马纹与峰值共用一次降采样，所以合并成一个"要不要喂分析帧"的判断 */
    private val analysisOn: Boolean get() = zebraOn || peakingOn

    private var controlsVisible = true
    private var gridVisible = true
    private var levelVisible = false

    private lateinit var panels: LiveViewPanelsController
    private var zoomController: LiveViewZoomController? = null

    /** B1：帧解码器（解码跑在专属单线程，不占主线程） */
    private var frameDecoder: LvFrameDecoder? = null

    /** FR-72：解码计数窗口（每 50 帧回填一次上屏率） */
    private var decodeTick = 0

    /** FR-72 补齐：解码压力状态机（带迟滞，避免精度在阈值附近来回跳） */
    private val decodeGovernor = DecodePressure.Governor()

    /** FR-60 显示侧：实时 LUT 的复用缓冲（只在有表时才创建/使用） */
    private val lvLutStage = LvLutStage()

    /** FR-60 显示侧：烘焙好的查找表；null = 不叠 LUT（闸门关 / 未选 LUT） */
    private var lvLutTable: IntArray? = null

    /** FR-74：性能行的聚合值（四路 flow combine 需要一个 4 元组载体） */
    private data class PerformanceText(
        val fps: Int,
        val latency: Long,
        val size: Pair<Int, Int>,
        val tier: Int
    )

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentLiveviewBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // A5：登记为监看宿主。VM 在旋屏中保留，重复 attach 幂等，不会被判成「接管」。
        viewModel.attachAsHost(LiveViewHostRegistry.HOST_FULLSCREEN)
        // 顺序契约（v3.0 5.3 修正）：panels 必须先构造并 setup()，
        // 因为 setupControls() 会把 panels.toggle(...) 直接绑进工具栏点击回调（L198-202），
        // 且 onOpenStateChanged 要在首次状态回流前挂好，否则首帧面板互斥会漏一次。
        // 原注释写的是「applyGlassHud 会取 panels.panelRoots()」——玻璃 HUD 已于 07e2b9e 下线，
        // 全仓无此符号，注释失实，按真实契约重写。
        panels = LiveViewPanelsController(
            binding = binding,
            params = paramsViewModel,
            live = viewModel,
            scope = viewLifecycleOwner.lifecycleScope,
            context = requireContext(),
            zoomProvider = { zoomController },
        )
        panels.setup()
        // 面板与工具栏/参数条互斥：面板展开时让出位置，快门行不受影响
        panels.onOpenStateChanged = { open -> applyPanelMode(open) }
        setupControls()
        setupShutter()
        setupTouchAndScale()
        setupAccessibility()
        observeState()
        updateModeEntryState()
        applyWindowInsets()
        // 底簇是 bottom 锚定的 wrap_content，面板展开 / 参数换行都会把它整体上沿顶上去，
        // 状态卡的避让量随之失效 —— 长高一次就重算一次（横屏可用高只有 1080px，差 100 多 px
        // 就从"压在参数条上"变成"压在顶栏上"）。
        binding.bottomCluster.addOnLayoutChangeListener { _, _, top, _, _, _, oldTop, _, _ ->
            if (top != oldTop) {
                positionLvStateCard()
                updatePanelViewport()
            }
        }
        binding.root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                applyClusterMetrics()
                applyCompactWidthPolicy()
                updatePanelViewport()
                updateDecodeTargetSize()
            }
        }
        binding.liveviewTopScroll.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (bottom != oldBottom) {
                ViewCompat.requestApplyInsets(binding.root)
                positionLvStateCard()
                updatePanelViewport()
            }
        }
        applyClusterMetrics()
        applyCompactWidthPolicy()
        binding.viewGridOverlay.setImageSource(binding.ivLiveView)
        paramsViewModel.readAll()
        shootingViewModel.refreshStatus()
        if (arguments?.getBoolean(EXTRA_AUTO_START, false) == true) {
            viewModel.startLiveView()
        }
        // 模块 2：全屏监看页可见期间开启 0x500E 快轮询（机身拨盘切模式 ≤500ms 同步）
        paramsViewModel.startModeWatch()
    }

    override fun onResume() {
        super.onResume()
        paramsViewModel.startModeWatch()
        resetAutoHide()
    }

    override fun onPause() {
        // 离开前台停止快轮询，避免后台仍占用 PTP 命令通道
        paramsViewModel.stopModeWatch()
        _binding?.root?.removeCallbacks(autoHideControls)
        super.onPause()
    }

    // ---------------- 顶栏 / 工具栏 / 快门行 ----------------

    // 液态玻璃 HUD 已整体下线（v2.7.2）：取景画面上叠半透明模糊会跟伪彩 / 网格抢辨识度，
    // 高光折射在纯黑取景上发塑料感。现在全部用 XML drawable 的实体深灰面板
    // （bg_lv_chip / bg_lv_card / bg_lv_sheet），层次靠色阶与 1dp 描边，不再做运行时模糊。
    // XML 里背景已直接写死，这里不再需要任何运行时材质切换。

    private fun setupControls() {
        binding.btnClose.pressEffect()
        binding.btnClose.setOnClickListener { requireActivity().finish() }

        // AF 模式芯片：保留旧版「点击循环 AF-S/AF-C/MF」语义；面板内分段可直选
        binding.btnAfMode.pressEffect()
        binding.btnAfMode.setOnClickListener { paramsViewModel.cycleFocusMode() }

        // 模式标签可点：监看中远程切换拍摄模式（0x500E）
        binding.tvModeTag.pressEffect()
        binding.tvModeTag.setOnClickListener { onModeTagClicked() }

        // 监看会话胶囊 + 居中状态卡主按钮：旧 btnStartStop 的启停语义
        binding.tvLvState.pressEffect()
        binding.tvLvState.setOnClickListener { toggleLiveView() }
        binding.btnStateAction.pressEffect()
        binding.btnStateAction.setOnClickListener { toggleLiveView() }

        binding.btnAlbum.pressEffect()
        binding.btnAlbum.setOnClickListener {
            val intent = Intent(requireContext(), MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_ALBUM)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
            requireActivity().finish()
        }

        binding.btnRotate.pressEffect()
        binding.btnRotate.setOnClickListener {
            val isLandscape =
                resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requireActivity().requestedOrientation =
                if (isLandscape) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }

        // 工具栏第一页：五个面板入口
        listOf(
            binding.toolFocus, binding.toolExposure, binding.toolWb,
            binding.toolMetering, binding.toolMore
        ).forEach { it.pressEffect() }
        // origin 传被点的工具项：面板从触点扩散，五个并排图标才不会「看不出点了哪个」
        binding.toolFocus.setOnClickListener { panels.toggle(binding.panelFocus, it) }
        binding.toolExposure.setOnClickListener { panels.openExposure(it) }
        binding.toolWb.setOnClickListener { panels.toggle(binding.panelWb, it) }
        binding.toolMetering.setOnClickListener { panels.toggle(binding.panelMetering, it) }
        binding.toolMore.setOnClickListener { panels.toggle(binding.panelMore, it) }
        binding.toolExposure.setState(null, true)
        binding.toolWb.setState(null, true)
        binding.toolMetering.setState(null, true)
        binding.toolMore.setState(null, true)

        // 工具栏第二页：六个开关态条目
        listOf(
            binding.toolGrid, binding.toolLevel, binding.toolHistogram,
            binding.toolPseudo, binding.toolWaveform, binding.toolDisp
        ).forEach { it.pressEffect() }
        binding.toolGrid.setOnClickListener {
            gridVisible = !gridVisible
            binding.viewGridOverlay.setGridVisible(gridVisible)
            // 伪彩/斑马/峰值/安全框与网格线同在这一层：只看 gridVisible 会让"关掉网格"
            // 顺手把其余四个也带走，所以可见性一律交给 syncOverlayVisibility 统一算。
            syncOverlayVisibility()
            updateToolStates()
        }
        binding.toolLevel.setOnClickListener {
            levelVisible = !levelVisible
            binding.viewGridOverlay.setLevelVisible(levelVisible)
            updateToolStates()
        }
        binding.toolHistogram.setOnClickListener {
            val enabled = !settings.histogramEnabled
            settings.histogramEnabled = enabled
            applyHistogramToggle(enabled)
            NlFeedback.show(requireContext(), if (enabled) "已开启亮度直方图" else "已关闭亮度直方图")
        }
        // v2.5 FR-13 伪彩/波形：闸门关着时条目根本不出现（与旧顶栏按钮同契约）
        toneAvailable = UiFlags.toneToolsEnabled(requireContext())
        binding.toolPseudo.visibility = if (toneAvailable) View.VISIBLE else View.GONE
        binding.toolWaveform.visibility = if (toneAvailable) View.VISIBLE else View.GONE
        if (toneAvailable) {
            binding.toolPseudo.setOnClickListener {
                val enabled = !settings.pseudoColorEnabled
                settings.pseudoColorEnabled = enabled
                applyPseudoColorToggle(enabled)
                NlFeedback.show(
                    requireContext(),
                    if (enabled) getString(R.string.pseudo_color_note) else "已关闭伪彩"
                )
            }
            binding.toolWaveform.setOnClickListener {
                val enabled = !settings.waveformEnabled
                settings.waveformEnabled = enabled
                applyWaveformToggle(enabled)
                NlFeedback.show(
                    requireContext(),
                    if (enabled) getString(R.string.waveform_note) else "已关闭 RGB 波形"
                )
            }
        }
        // 顶栏「显示辅助」入口：六个显示类开关（网格/水平仪/直方图/伪彩/波形/DISP）收在这里。
        // 原先放在工具栏第二页，翻页时 5 项 / 6 项列宽会跳变，且翻页本身是额外的交互负担。
        binding.btnOverlays.pressEffect()
        binding.btnOverlays.setOnClickListener { panels.toggle(binding.panelOverlays, it) }

        binding.toolDisp.setOnClickListener { toggleControls() }

        // C1 三个监看工具。与伪彩/波形**不同**：它们不挂 UiFlags.TONE_TOOLS 闸门，
        // 因此不需要 toneAvailable 判断，条目恒可见（关掉闸门也照样能用）。
        listOf(binding.toolZebra, binding.toolPeaking, binding.toolSafeArea)
            .forEach { it.pressEffect() }
        binding.toolZebra.setOnClickListener {
            val enabled = !settings.zebraEnabled
            settings.zebraEnabled = enabled
            applyZebraToggle(enabled)
            NlFeedback.show(
                requireContext(),
                if (enabled) getString(R.string.zebra_note) else "已关闭斑马纹"
            )
        }
        binding.toolPeaking.setOnClickListener {
            val enabled = !settings.peakingEnabled
            settings.peakingEnabled = enabled
            applyPeakingToggle(enabled)
            NlFeedback.show(
                requireContext(),
                if (enabled) getString(R.string.peaking_note) else "已关闭峰值对焦"
            )
        }
        binding.toolSafeArea.setOnClickListener {
            val enabled = !settings.safeAreaEnabled
            settings.safeAreaEnabled = enabled
            applySafeAreaToggle(enabled)
            NlFeedback.show(
                requireContext(),
                if (enabled) getString(R.string.safe_area_note) else "已隐藏安全框"
            )
        }

        applyHistogramToggle(settings.histogramEnabled)
        applyPseudoColorToggle(settings.pseudoColorEnabled)
        applyWaveformToggle(settings.waveformEnabled)
        applyZebraToggle(settings.zebraEnabled)
        applyPeakingToggle(settings.peakingEnabled)
        applySafeAreaToggle(settings.safeAreaEnabled)
        updateToolStates()
    }

    // ── C1 三个监看工具的开关接线 ────────────────────────────────────
    // 三者都画在 viewGridOverlay 上（与伪彩同一层），所以可见性判断都要带上它们，
    // 否则"关掉网格线"会顺手把安全框也藏了。
    private fun applyZebraToggle(enabled: Boolean) {
        binding.viewGridOverlay.setZebraVisible(enabled)
        syncOverlayVisibility()
        updateToolStatesIfReady()
    }

    private fun applyPeakingToggle(enabled: Boolean) {
        binding.viewGridOverlay.setPeakingVisible(enabled)
        syncOverlayVisibility()
        updateToolStatesIfReady()
    }

    private fun applySafeAreaToggle(enabled: Boolean) {
        binding.viewGridOverlay.setSafeAreaVisible(enabled)
        syncOverlayVisibility()
        updateToolStatesIfReady()
    }

    /** 叠加层只在"还有东西要画"时才可见——空层盖在画面上会吃掉触摸事件 */
    private fun syncOverlayVisibility() {
        binding.viewGridOverlay.visibility =
            if (gridVisible || toneOn || analysisOn || safeAreaOn) View.VISIBLE else View.GONE
    }

    private fun toggleLiveView() {
        if (viewModel.liveViewState.value == LiveViewState.RUNNING) {
            viewModel.stopLiveView()
        } else {
            viewModel.startLiveView()
        }
    }

    /** 工具栏角标/置灰态统一刷新（ON 角标 = 功能开启，参考图 067 范式） */
    private fun updateToolStates() {
        binding.toolGrid.setState(if (gridVisible) "ON" else null, gridVisible, toggle = true)
        binding.toolLevel.setState(if (levelVisible) "ON" else null, levelVisible, toggle = true)
        binding.toolHistogram.setState(
            if (settings.histogramEnabled) "ON" else null, settings.histogramEnabled, toggle = true
        )
        binding.toolPseudo.setState(if (toneOn) "ON" else null, toneOn, toggle = true)
        binding.toolWaveform.setState(if (waveformOn) "ON" else null, waveformOn, toggle = true)
        // C1 三项：斑马纹/峰值/安全框。角标同样用 ON，与上面六个保持同一套读法
        binding.toolZebra.setState(if (zebraOn) "ON" else null, zebraOn, toggle = true)
        binding.toolPeaking.setState(if (peakingOn) "ON" else null, peakingOn, toggle = true)
        binding.toolSafeArea.setState(if (safeAreaOn) "ON" else null, safeAreaOn, toggle = true)
        binding.toolDisp.setState(null, controlsVisible)
    }

    private fun applyHistogramToggle(enabled: Boolean) {
        binding.cardHistogram.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled) binding.viewHistogram.clear()
        updateToolStatesIfReady()
    }

    private fun applyPseudoColorToggle(enabled: Boolean) {
        val on = enabled && toneAvailable
        binding.viewGridOverlay.setToneVisible(on)
        syncOverlayVisibility()
        updateToolStatesIfReady()
    }

    private fun applyWaveformToggle(enabled: Boolean) {
        val on = enabled && toneAvailable
        binding.cardWaveform.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) binding.viewWaveform.clear()
        updateToolStatesIfReady()
    }

    /** setupControls 早期调用时工具条目状态刷新（binding 已就绪即可） */
    private fun updateToolStatesIfReady() {
        if (_binding == null) return
        updateToolStates()
    }

    // ---------------- 面板 / 工具栏互斥 ----------------

    /**
     * 面板展开时参数条与工具栏一起让位，快门行留在最底部。
     *
     * 上一版把 panelHost 挂在根 FrameLayout 末尾且 gravity=bottom，z 序高于整个
     * bottomCluster，面板一开就把工具栏和快门按钮整片盖住。现在面板是控制簇内部的
     * 兄弟节点，做的是「占位替换」而不是「覆盖」，快门因此永远可点。
     */
    private fun applyPanelMode(panelOpen: Boolean) {
        val show = if (panelOpen) View.GONE else View.VISIBLE
        binding.liveviewControlRows.visibility = show
        binding.liveviewControlsScroll.visibility = show
        binding.paramsBar.visibility = show
        binding.toolbarArea.visibility = show
        binding.liveviewPanelScroll.visibility = if (panelOpen) View.VISIBLE else View.GONE
        binding.liveviewClosePanel.visibility = if (panelOpen) View.VISIBLE else View.GONE
        binding.liveviewPanelScroll.post {
            if (_binding != null) updatePanelViewport()
        }
        // 状态卡与参数面板同占画面中下部，同时可见必然叠住（截图实锤过），面板优先
        if (panelOpen) {
            binding.cardLvState.visibility = View.GONE
        } else {
            applyLvCard(viewModel.liveViewState.value)
        }
        resetAutoHide()
    }

    private fun updatePanelViewport() {
        if (_binding == null || binding.root.height == 0) return
        val width = binding.root.width - binding.bottomCluster.paddingLeft - binding.bottomCluster.paddingRight
        if (width <= 0) return
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val panelOpen = panels.isAnyOpen()
        val content = if (panelOpen) binding.panelHost else binding.liveviewControlRows
        val viewport = if (panelOpen) binding.liveviewPanelScroll else binding.liveviewControlsScroll
        content.measure(widthSpec, heightSpec)
        binding.shutterRow.measure(widthSpec, heightSpec)
        if (panelOpen) binding.liveviewClosePanel.measure(widthSpec, heightSpec)
        val closeHeight = if (panelOpen) binding.liveviewClosePanel.measuredHeight else 0
        val available = (binding.root.height - binding.liveviewTopScroll.height -
            binding.shutterRow.measuredHeight - closeHeight - binding.bottomCluster.paddingTop -
            binding.bottomCluster.paddingBottom - dp(48f).toInt()).coerceAtLeast(
            resources.getDimensionPixelSize(R.dimen.touch_target_min)
        )
        val height = minOf(content.measuredHeight, available)
        if (viewport.layoutParams.height != height) {
            viewport.layoutParams = viewport.layoutParams.apply {
                this.height = height
            }
        }
    }

    // ---------------- 横屏自动隐藏 ----------------

    /**
     * 横屏专属：监看运行中 3.5 秒无触摸就收起顶栏 + 底簇，画面回到全屏；
     * 碰一下取景画面立即唤回并重新计时。竖屏控件不挡画面主体，保持常显。
     * 与 DISP 手动纯净模式共用 controlsVisible 状态，逻辑互不打架。
     */
    private val autoHideControls = Runnable {
        if (_binding != null && shouldAutoHide()) toggleControls()
    }

    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun usesLargeText(): Boolean = GlassTokens.largeFont(requireContext())

    private fun shouldAutoHide(): Boolean {
        val accessibility = requireContext().getSystemService(AccessibilityManager::class.java)
        return isLandscape() && controlsVisible && !panels.isAnyOpen() &&
            !usesLargeText() && accessibility?.isEnabled != true &&
            viewModel.liveViewState.value == LiveViewState.RUNNING
    }

    private fun resetAutoHide() {
        if (_binding == null) return
        binding.root.removeCallbacks(autoHideControls)
        if (shouldAutoHide()) {
            binding.root.postDelayed(autoHideControls, AUTO_HIDE_DELAY_MS)
        }
    }

    // ---------------- 系统栏 / 挖孔 / 手势区避让 ----------------

    /**
     * 顶栏与右上角悬浮卡避开状态栏和挖孔，快门行避开手势导航条。
     *
     * 这一页是全屏沉浸（systemBars 已隐藏），但隐藏的是「栏」不是「区域」：
     * 手势导航条仍占着底部一条、挖孔仍切掉屏幕一角。不避让就会出现快门按钮被手势条
     * 压住、横屏时关闭按钮被挖孔吃掉这类只在特定机型复现的问题。
     */
    private fun applyWindowInsets() {
        val root = binding.root
        val safeGap = dp(8f).toInt()
        val hPad = resources.getDimensionPixelSize(R.dimen.lv_bar_h_padding)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            if (_binding == null) return@setOnApplyWindowInsetsListener insets
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val top = max(cutout.top, bars.top)
            val bottom = max(cutout.bottom, bars.bottom)
            // 横屏时挖孔在短边（左/右），只避让上下会切掉顶栏最外侧的按钮
            val start = max(cutout.left, bars.left)
            val end = max(cutout.right, bars.right)

            binding.topBar.setPadding(
                hPad,
                safeGap,
                hPad,
                binding.topBar.paddingBottom
            )
            binding.liveviewTopScroll.setPadding(start, top, end, 0)
            // 悬浮卡要再往下让开顶栏自身的高度，否则会压在模式芯片上
            binding.infoCards.setPadding(
                hPad,
                max(binding.liveviewTopScroll.height, top + dp(CARD_STACK_TOP_DP).toInt()),
                hPad + end,
                binding.infoCards.paddingBottom
            )
            val horizontalInsetsChanged = binding.bottomCluster.paddingLeft != start ||
                binding.bottomCluster.paddingRight != end
            binding.bottomCluster.setPadding(
                start,
                binding.bottomCluster.paddingTop,
                end,
                bottom + safeGap
            )
            if (horizontalInsetsChanged) {
                applyClusterMetrics()
                applyCompactWidthPolicy()
            }
            updatePanelViewport()
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    /** 帧率/延迟读数只在宽屏竖向且常规字号时常显，给核心操作保留空间。 */
    private fun applyCompactWidthPolicy() {
        val widthDp = if (binding.root.width > 0) {
            (binding.root.width - binding.bottomCluster.paddingLeft - binding.bottomCluster.paddingRight) /
                resources.displayMetrics.density
        } else {
            resources.configuration.screenWidthDp.toFloat()
        }
        // 横屏空间全留给画面，帧率读数一律不显示；竖屏再按宽度决定
        val show = !isLandscape() && widthDp >= 600 && !usesLargeText()
        binding.tvPerformance.visibility = if (show) View.VISIBLE else View.GONE
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (_binding == null) return
        // 页内「旋屏」按钮只改 requestedOrientation：LiveViewActivity 声明了 configChanges，
        // 视图不重建（重建要重走取流宿主的 attach/detach，最后一个宿主离开即停流 —— 黑屏风险，
        // 且停流/重连属于协议交互，本轮明确不动）。代价是资源已经换到横屏档，
        // 控件里却还是竖屏算好的像素，所以这里按新档把底簇尺寸重贴一遍。
        applyClusterMetrics()
        applyCompactWidthPolicy()
        updatePanelViewport()
        ViewCompat.requestApplyInsets(binding.root)
        resetAutoHide()
        positionLvStateCard()
    }

    /** 按窗口可用宽度、当前字号与横竖屏资源重贴控制簇尺寸。 */
    private fun applyClusterMetrics() {
        if (_binding == null) return

        fun d(id: Int) = resources.getDimensionPixelSize(id)

        val barPad = d(R.dimen.lv_param_pad_v)
        binding.paramsBar.setPadding(binding.paramsBar.paddingLeft, barPad, binding.paramsBar.paddingRight, barPad)
        val cellPad = d(R.dimen.lv_param_cell_pad_v)
        val cellMargin = d(R.dimen.lv_param_cell_margin)
        for (i in 0 until binding.paramsBar.childCount) {
            val cell = binding.paramsBar.getChildAt(i)
            (cell.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                it.setMargins(cellMargin, cellMargin, cellMargin, cellMargin)
                cell.layoutParams = it
            }
            cell.setPadding(cell.paddingLeft, cellPad, cell.paddingRight, cellPad)
        }

        val toolH = d(R.dimen.lv_tool_h)
        for (i in 0 until binding.toolbarArea.childCount) {
            val tool = binding.toolbarArea.getChildAt(i)
            (tool as? ToolItemView)?.applyMetrics()
            tool.minimumHeight = toolH
            tool.layoutParams = tool.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
        }
        listOf(
            binding.toolGrid, binding.toolLevel, binding.toolHistogram, binding.toolPseudo,
            binding.toolWaveform, binding.toolDisp, binding.toolZebra, binding.toolPeaking, binding.toolSafeArea
        ).forEach { it.applyMetrics() }

        val fontScale = resources.configuration.fontScale.coerceAtLeast(1f)
        val availableWidth = (binding.root.width - binding.bottomCluster.paddingLeft -
            binding.bottomCluster.paddingRight).takeIf { it > 0 }
            ?: dp(resources.configuration.screenWidthDp.toFloat()).toInt()
        val paramWidth = dp(88f * fontScale).toInt() * binding.paramsBar.childCount
        val toolWidth = dp(72f * fontScale).toInt() * binding.toolbarArea.childCount
        val combined = isLandscape() && availableWidth >= paramWidth + toolWidth
        binding.liveviewControlRows.orientation = if (combined) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        listOf(binding.liveviewParamsScroll to paramWidth, binding.liveviewToolsScroll to toolWidth)
            .forEach { (viewport, contentWidth) ->
                viewport.layoutParams = LinearLayout.LayoutParams(
                    if (combined) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    if (combined) contentWidth.toFloat() else 0f
                )
            }
        binding.paramsBar.layoutParams = binding.paramsBar.layoutParams.apply {
            width = if (combined) paramWidth else maxOf(availableWidth, paramWidth)
        }
        binding.toolbarArea.layoutParams = binding.toolbarArea.layoutParams.apply {
            width = if (combined) toolWidth else maxOf(availableWidth, toolWidth)
        }
        for (i in 0 until binding.toolbarArea.childCount) {
            binding.toolbarArea.getChildAt(i).layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        listOf(binding.tvModeTag, binding.btnAfMode, binding.tvLvState, binding.btnStateAction,
            binding.liveviewClosePanel, binding.tvShutterCur, binding.tvApertureCur,
            binding.tvIsoCur, binding.tvWbCur).forEach {
            it.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.liveview_control_text))
        }
        listOf(binding.tvShutterValue, binding.tvApertureValue, binding.tvIsoValue,
            binding.tvEvValue, binding.tvWbValue).forEach {
            it.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.liveview_value_text))
        }
        listOf(binding.viewHistogram, binding.viewWaveform).forEach { graph ->
            graph.layoutParams = graph.layoutParams.apply {
                width = d(R.dimen.liveview_graph_width)
                height = d(R.dimen.liveview_graph_height)
            }
        }

        binding.shutterRow.setPadding(
            binding.shutterRow.paddingLeft,
            d(R.dimen.lv_shutter_row_pad_top),
            binding.shutterRow.paddingRight,
            d(R.dimen.lv_shutter_row_pad_bottom)
        )
        val shutter = maxOf(d(R.dimen.lv_shutter), d(R.dimen.touch_target_primary), d(R.dimen.liveview_shutter_size))
        binding.btnShutter.layoutParams = binding.btnShutter.layoutParams.apply {
            width = shutter
            height = shutter
        }
        val inner = maxOf(d(R.dimen.lv_shutter_inner), d(R.dimen.liveview_shutter_inner_size))
        binding.shutterInner.layoutParams = binding.shutterInner.layoutParams.apply {
            width = inner
            height = inner
        }
        listOf(binding.segAf, binding.segMetering).forEach { segment ->
            for (i in 0 until segment.childCount) {
                val item = segment.getChildAt(i)
                item.minimumHeight = d(R.dimen.touch_target_min)
                item.isFocusable = true
                ViewCompat.setAccessibilityDelegate(item, object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = Button::class.java.name
                        info.isCheckable = true
                        info.isChecked = host.background != null
                    }
                })
            }
        }
    }

    // ---------------- 快门 ----------------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupShutter() {
        binding.btnShutter.setOnClickListener { v ->
            shootingViewModel.capture()
            ShutterFeedback.release(v) {
                if (_binding != null) flashScreen()
            }
        }
        binding.btnShutter.setOnTouchListener { v, event ->
            if (!v.isEnabled) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    ShutterFeedback.onPressDown(v)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    // capture() 必须**立即**下发，不能等回弹结束——那会给快门加 230ms 延迟，
                    // 对相机来说是不可接受的快门时滞。
                    // 分段反馈只推迟**白闪**：闪是「已经拍到了」的视觉确认，
                    // 放在回弹落定之后才构成第三个独立可感知的确认点。
                    // 顺序错了就退化成「按下→同时弹+闪」两段，分段的意义就没了。
                    if (event.x >= 0 && event.x < v.width && event.y >= 0 && event.y < v.height) {
                        v.performClick()
                    } else {
                        ShutterFeedback.reset(v)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    // 手势被父容器拦截：复位但**不**拍摄、不闪
                    ShutterFeedback.reset(v)
                    true
                }
                else -> false
            }
        }
    }

    private fun setupAccessibility() {
        val buttons = listOf(
            binding.btnClose, binding.btnAlbum, binding.btnRotate, binding.btnOverlays,
            binding.tvModeTag, binding.btnAfMode, binding.tvLvState, binding.btnStateAction,
            binding.btnShutter, binding.liveviewClosePanel, binding.rowLvToggle,
            binding.rowZoomIn, binding.rowZoomOut, binding.rowZoomReset
        )
        buttons.forEach { button ->
            button.isFocusable = true
            ViewCompat.setAccessibilityDelegate(button, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            })
        }
        listOf(binding.rowLvToggle, binding.rowZoomIn, binding.rowZoomOut, binding.rowZoomReset)
            .forEach { ViewCompat.setScreenReaderFocusable(it, true) }
        binding.liveviewClosePanel.setOnClickListener {
            panels.closeAll()
            binding.btnOverlays.requestFocus()
        }
        listOf(
            Triple(binding.cellShutter, binding.tvShutterValue, R.string.liveview_shutter_speed),
            Triple(binding.cellAperture, binding.tvApertureValue, R.string.liveview_aperture),
            Triple(binding.cellIso, binding.tvIsoValue, R.string.liveview_iso),
            Triple(binding.cellEv, binding.tvEvValue, R.string.liveview_ev),
            Triple(binding.cellWb, binding.tvWbValue, R.string.liveview_wb)
        ).forEach { (cell, value, label) ->
            for (i in 0 until cell.childCount) {
                cell.getChildAt(i).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            ViewCompat.setAccessibilityDelegate(cell, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                    info.contentDescription = getString(R.string.liveview_button_value, getString(label), value.text)
                }
            })
        }
        ViewCompat.setAccessibilityLiveRegion(binding.tvLvState, View.ACCESSIBILITY_LIVE_REGION_POLITE)
        ViewCompat.setAccessibilityPaneTitle(binding.liveviewPanelScroll, getString(R.string.liveview_panel_title))
        binding.ivLiveView.contentDescription = getString(R.string.liveview_preview_action)
        binding.ivLiveView.isFocusable = true
        binding.ivLiveView.setOnClickListener {
            if (panels.isAnyOpen()) panels.closeAll() else showControls()
        }
        ViewCompat.addAccessibilityAction(binding.ivLiveView, getString(R.string.liveview_show_controls)) { _, _ ->
            showControls()
            true
        }
        ViewCompat.addAccessibilityAction(binding.ivLiveView, getString(R.string.liveview_focus_center)) { _, _ ->
            val rect = FocusTapMapper.displayedImageRect(binding.ivLiveView)
            if (rect != null) handleFocusTap(rect.centerX(), rect.centerY())
            rect != null
        }
        setupRulerAccessibility(binding.rulerShutter, binding.tvShutterCur, R.string.liveview_shutter_speed) {
            paramsViewModel.commonShutterSpeeds.map { paramsViewModel.formatShutter(it) }
        }
        setupRulerAccessibility(binding.rulerAperture, binding.tvApertureCur, R.string.liveview_aperture) {
            paramsViewModel.apertureOptions.value.map { paramsViewModel.formatAperture(it) }
        }
        setupRulerAccessibility(binding.rulerIso, binding.tvIsoCur, R.string.liveview_iso) {
            paramsViewModel.commonIsoValues.map { it.toString() }
        }
        setupRulerAccessibility(binding.rulerWb, binding.tvWbCur, R.string.liveview_wb) {
            paramsViewModel.whiteBalancePresets.map { it.second }
        }
        binding.dialFocus.isFocusable = true
        ViewCompat.setAccessibilityDelegate(binding.dialFocus, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.contentDescription = getString(R.string.liveview_manual_focus)
                info.isEnabled = binding.dialFocus.driveEnabled
                if (info.isEnabled) {
                    info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD, getString(R.string.liveview_focus_near)
                    ))
                    info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD, getString(R.string.liveview_focus_far)
                    ))
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                val direction = when (action) {
                    AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD -> -1
                    AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD -> 1
                    else -> return super.performAccessibilityAction(host, action, args)
                }
                if (!binding.dialFocus.driveEnabled) return false
                val drive = binding.dialFocus.onDrive ?: return false
                drive(direction, 1)
                return true
            }
        })
    }

    private fun setupRulerAccessibility(
        ruler: TickRulerView, currentValue: TextView, label: Int, options: () -> List<String>
    ) {
        ruler.isFocusable = true
        currentValue.isFocusable = true
        currentValue.minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_target_min)
        currentValue.minimumWidth = resources.getDimensionPixelSize(R.dimen.touch_target_primary)
        currentValue.gravity = android.view.Gravity.CENTER
        currentValue.setPadding(dp(8f).toInt(), currentValue.paddingTop, dp(8f).toInt(), currentValue.paddingBottom)
        currentValue.setBackgroundResource(R.drawable.bg_lv_chip)
        val delegate = object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
                info.contentDescription = getString(R.string.liveview_button_value, getString(label), currentValue.text)
            }
        }
        ViewCompat.setAccessibilityDelegate(ruler, delegate)
        ViewCompat.setAccessibilityDelegate(currentValue, delegate)
        val selectValue = View.OnClickListener {
            val labels = options()
            if (labels.isNotEmpty()) {
                NlGlass.dialog(requireContext())
                    .setTitle(label)
                    .setSingleChoiceItems(labels.toTypedArray(), ruler.selectedIndex()) { dialog, index ->
                        if (options() == labels) {
                            ruler.onSelected?.invoke(index)
                        } else {
                            NlFeedback.show(requireContext(), getString(R.string.liveview_choices_changed))
                        }
                        dialog.dismiss()
                    }
                    .setNegativeButton(R.string.liveview_cancel, null)
                    .show()
            }
        }
        ruler.setOnClickListener(selectValue)
        currentValue.setOnClickListener(selectValue)
    }

    private fun flashScreen() {
        binding.viewFlash.visibility = View.VISIBLE
        binding.viewFlash.alpha = 0f
        binding.viewFlash.animate().alpha(0.65f).setDuration(Motion.INSTANT)
            .withEndAction {
                if (_binding != null) {
                    binding.viewFlash.animate().alpha(0f).setDuration(Motion.FAST)
                        .withEndAction {
                            if (_binding != null) binding.viewFlash.visibility = View.GONE
                        }.start()
                }
            }.start()
    }

    // ---------------- 触摸对焦与缩放（模块 1：imageMatrix 统一变换） ----------------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchAndScale() {
        zoomController = LiveViewZoomController(binding.ivLiveView) { x, y ->
            when {
                // DISP 纯净模式：单击先唤醒控件，不消耗本次点击做对焦
                !controlsVisible -> showControls()
                // 面板开着：第一次点击只收面板，避免误触对焦
                panels.isAnyOpen() -> panels.closeAll()
                else -> handleFocusTap(x, y)
            }
        }

        binding.ivLiveView.setOnTouchListener { _, event ->
            // 任何触摸都刷新横屏自动隐藏计时：正在操作画面 = 可能还要看控件
            resetAutoHide()
            zoomController?.onTouchEvent(event)
            true
        }
    }

    private fun handleFocusTap(tapX: Float, tapY: Float) {
        // 统一换算：fitCenter 黑边剔除 + 双指缩放还原（旧版放大后点击坐标与实际不符）
        val tap = FocusTapMapper.mapToNormalized(binding.ivLiveView, tapX, tapY) ?: return
        viewModel.touchFocus(tap.x, tap.y)
        showFocusIndicator(tapX, tapY)
    }

    /** 点击框的隐藏令牌：相机回显更新位置时，旧的 750ms 收尾不能把新框收掉 */
    private var focusIndicatorToken = 0

    private fun showFocusIndicator(x: Float, y: Float) {
        showFocusIndicatorAt(x, y, holdMs = 750L, animate = true)
    }

    /**
     * 相机回显的真实 AF 区域 → 屏幕位置。
     * 用 imageMatrix 的显示矩形反算（含双指缩放/平移），与点击归一化同一口径。
     */
    private fun showCameraAfIndicator(area: CameraAfArea) {
        if (_binding == null) return
        val rect = FocusTapMapper.displayedImageRect(binding.ivLiveView) ?: return
        val x = rect.left + area.centerX * rect.width()
        val y = rect.top + area.centerY * rect.height()
        showFocusIndicatorAt(x, y, holdMs = 1_200L, animate = false)
    }

    private fun showFocusIndicatorAt(x: Float, y: Float, holdMs: Long, animate: Boolean) {
        if (_binding == null) return
        val token = ++focusIndicatorToken
        val size = dp(FOCUS_INDICATOR_SIZE)
        binding.viewFocusIndicator.animate().cancel()
        binding.viewFocusIndicator.visibility = View.VISIBLE
        binding.viewFocusIndicator.translationX = x - size / 2f
        binding.viewFocusIndicator.translationY = y - size / 2f
        if (!animate) {
            binding.viewFocusIndicator.alpha = 1f
            binding.viewFocusIndicator.scaleX = 1f
            binding.viewFocusIndicator.scaleY = 1f
        } else {
            binding.viewFocusIndicator.alpha = 0f
            binding.viewFocusIndicator.scaleX = 0.6f
            binding.viewFocusIndicator.scaleY = 0.6f
            binding.viewFocusIndicator.animate()
                .alpha(1f)
                .scaleX(1.15f)
                .scaleY(1.15f)
                .setDuration(Motion.FAST)
                .withEndAction {
                    if (_binding != null) {
                        binding.viewFocusIndicator.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(Motion.INSTANT)
                            .start()
                    }
                }
                .start()
        }
        binding.viewFocusIndicator.postDelayed({
            if (_binding != null && token == focusIndicatorToken) hideFocusIndicator()
        }, holdMs)
    }

    private fun hideFocusIndicator() {
        if (_binding == null) return
        binding.viewFocusIndicator.animate().cancel()
        binding.viewFocusIndicator.animate().alpha(0f).setDuration(Motion.BASE)
            .withEndAction {
                if (_binding != null) binding.viewFocusIndicator.visibility = View.GONE
            }.start()
    }

    // ---------------- DISP 纯净模式 ----------------

    private fun toggleControls() {
        if (controlsVisible) {
            controlsVisible = false
            panels.closeAll()
            fadeOut(binding.liveviewTopScroll, binding.bottomCluster, binding.cardLvState)
            fadeOut(binding.cardHistogram, binding.cardWaveform)
            binding.viewGridOverlay.visibility = View.GONE
            hideFocusIndicator()
        } else {
            showControls()
        }
        updateToolStates()
    }

    private fun showControls() {
        controlsVisible = true
        fadeIn(binding.liveviewTopScroll, binding.bottomCluster)
        syncOverlayVisibility()
        applyHistogramToggle(settings.histogramEnabled)
        applyWaveformToggle(settings.waveformEnabled)
        applyLvCard(viewModel.liveViewState.value)
        resetAutoHide()
    }

    private fun fadeIn(vararg views: View) {
        views.forEach { view ->
            view.visibility = View.VISIBLE
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(Motion.FAST).start()
        }
    }

    private fun fadeOut(vararg views: View) {
        views.forEach { view ->
            view.animate().alpha(0f).setDuration(Motion.FAST)
                .withEndAction {
                    if (_binding != null) view.visibility = View.GONE
                }.start()
        }
    }

    // ---------------- 拍摄模式远程切换（0x500E） ----------------

    /**
     * 与遥控页共用同一套档位与回读流（单一数据源）：
     * 1) 列表预选当前模式；2) 下发中禁用重复点击；
     * 3) 下发后等 0x500E 快轮询（≤500ms）回读，3 秒内未切过去则明确提示失败，
     *    UI 仍以 exposureProgram 回读流为准（不落本地假状态）。
     */
    /**
     * 模式入口的点击分派。
     *
     * 切换中吞掉点击（重复提交在这里被挡住，不发任何请求）；
     * 上次失败且仍可切 → 直接重发同一条指令，不让用户重新找一遍列表；
     * 其余情况打开模式列表。
     */
    private fun onModeTagClicked() {
        if (modeSwitching) return
        val retry = lastFailedMode
        if (retry != null && viewModel.liveViewState.value == LiveViewState.RUNNING) {
            applyExposureProgram(retry.first, retry.second)
            return
        }
        showModePicker()
    }

    private fun showModePicker() {
        if (modeSwitching) return
        // 监看没在跑时，模式入口过去是被 updateModeEntryState 直接掐掉可点性的：按钮只变淡，
        // 点了没有任何反应也没有任何提示——2026-10-11 真机反馈的「点击拍摄模式按钮未弹出菜单」
        // 就是这个分支（日志：`lv_stop reason=max_errors errors=5 restarts=0` 之后按钮即死）。
        // 现在入口恒可点，按状态给出口头结论。这里刻意**不**自动起监看：起流会占用机身的
        // LiveView 状态与 PTP 通道，属于动已跑通的链路，恢复动作交给状态胶囊上既有的重试入口。
        val lvState = viewModel.liveViewState.value
        if (lvState != LiveViewState.RUNNING) {
            NlFeedback.show(
                requireContext(),
                when (lvState) {
                    LiveViewState.STARTING -> "监看正在启动，起来之后才能远程切换拍摄模式"
                    LiveViewState.ERROR -> "监看已异常停止，请先点状态胶囊「重试」恢复监看"
                    else -> "当前未开启监看，开启后才能远程切换拍摄模式"
                },
                long = true
            )
            return
        }
        // v1.3.0 需求 4：本机已被验证为「不支持远程切换」→ 直接给结论
        if (paramsViewModel.modeSwitchUnsupported.value) {
            NlFeedback.show(requireContext(), "该机型不支持从 App 切换拍摄模式（相机接受指令但不改变模式），请用机身拨盘", long = true)
            return
        }

        // 读机身 0x500E 描述符拿「这台相机真正支持哪些模式」——那是一次 PTP 往返。
        // 先上「读取中」弹层，避免点击到列表出现之间有一段空档（用户会以为没点上）。
        NlFeedback.show(requireContext(), "正在读取机身支持的拍摄模式…")
        viewLifecycleOwner.lifecycleScope.launch {
            val modes = loadModeChoices()
            if (_binding == null) return@launch
            if (modes.isEmpty()) {
                NlFeedback.show(requireContext(), "暂无可切换的拍摄模式", long = true)
                return@launch
            }
            val current = paramsViewModel.exposureProgram.value
            val labels = modes.map { it.second }.toTypedArray()
            val checkedIndex = modes.indexOfFirst { it.first == current.rawValue }

            val dialog = NlGlass.dialog(requireContext())
                // ⚠ 这里**不能**再用 setMessage + setSingleChoiceItems 组合：
                // AlertDialog 的 message 视图与列表视图会互相挤压，列表区被压成 0 高度，
                // 表现就是「弹窗打开了但中间一片空白、只剩取消键」（真机截图实证）。
                // 改为在标题里带当前值，列表独占剩余空间。
                .setTitle("拍摄模式（远程切换）· 当前 ${current.currentValue.ifBlank { "--" }}")
                .setSingleChoiceItems(labels, checkedIndex) { d, which ->
                    if (modeSwitching) return@setSingleChoiceItems
                    d.dismiss()
                    applyExposureProgram(modes[which].first, modes[which].second)
                }
                .setNegativeButton("取消", null)
                .create()
            dialog.show()
        }
    }

    /**
     * 取本次可选的拍摄模式：优先机身 0x500E 描述符的枚举表，读不到再回退兜底全集。
     *
     * 读描述符失败**不提示**——它是优化而非前提，静默回退后行为与改动前完全一致。
     */
    private suspend fun loadModeChoices(): List<Pair<Int, String>> {
        val fromDevice = paramsViewModel.readExposureProgramChoices()
        return fromDevice?.takeIf { it.isNotEmpty() } ?: paramsViewModel.exposureProgramModes
    }

    /** 下发拍摄模式并做回读校验：写入被拒 / 写入成功但模式未变 都显式反馈 */
    private fun applyExposureProgram(target: Int, label: String) {
        if (modeSwitching) return
        modeSwitching = true
        lastFailedMode = target to label
        updateModeEntryState()
        NlFeedback.show(requireContext(), "正在切换拍摄模式…", long = true)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val ok = paramsViewModel.setExposureProgramResult(target)
                if (!ok) {
                    if (_binding == null) return@launch
                    NlFeedback.show(requireContext(), "相机拒绝切换（参数可能已锁定或模式只读），请用机身拨盘调整", long = true)
                    return@launch
                }
                val actual = paramsViewModel.confirmExposureProgram(target)
                if (_binding == null) return@launch
                when {
                    actual == target -> {
                        lastFailedMode = null
                        NlFeedback.show(requireContext(), "已切换到 $label")
                    }

                    actual != null -> {
                        paramsViewModel.markModeSwitchUnsupported()
                        NlFeedback.show(requireContext(), "相机接受了指令但模式未改变（当前："
                                + paramsViewModel.describeExposureProgram(actual)
                                + "）。该机型不支持从 App 切换拍摄模式，请用机身拨盘调整", long = true)
                    }

                    else -> NlFeedback.show(requireContext(), "无法读取相机当前模式，请确认连接后重试", long = true)
                }
            } finally {
                modeSwitching = false
                updateModeEntryState()
            }
        }
    }

    /**
     * 监看未开始 / 切换中 / 模式列表为空 → 入口**只变淡，不掐掉可点性**。
     *
     * 旧写法把 `isClickable` 一起关了，用户看到的是"按钮点了没反应"——静默失败是最难被
     * 发现的一类失败（2026-10-11 真机反馈）。禁用态一律由 `showModePicker` 给出文字结论，
     * 视觉上的半透明仍然保留，作为"现在还不能切"的提示而不是"这个按钮坏了"。
     */
    /**
     * 上一次切换失败的目标模式（值 + 标签）。
     *
     * 存在的意义是给「重试」一个具体对象：失败后入口变成「重试 <模式>」，
     * 用户不必重新打开列表再找一遍。成功、或改选别的目标时清空。
     */
    private var lastFailedMode: Pair<Int, String>? = null

    /**
     * 模式入口的三态渲染：**可切换 / 切换中 / 可重试 / 仅展示**。
     *
     * - 切换中：「切换中…」且吞掉点击（防止重复下发同一条指令）
     * - 可重试：上一次失败的目标仍在，点击直接重发
     * - 仅展示：监看未运行 / 已被判定不支持 → 半透明，但**保持可点**，
     *   点了给一句为什么，而不是静默无反应（2026-10-11 真机反馈的核心教训）
     */
    private fun updateModeEntryState() {
        if (_binding == null) return
        val tag = binding.tvModeTag
        val current = paramsViewModel.exposureProgram.value.currentValue.ifBlank { "P" }
        val running = viewModel.liveViewState.value == LiveViewState.RUNNING
        val retry = lastFailedMode
        when {
            modeSwitching -> {
                tag.text = "切换中…"
                tag.alpha = 1f
                tag.isClickable = false
                tag.isEnabled = false
            }

            retry != null && running -> {
                tag.text = "重试 ${retry.second.substringBefore(" ")} ▾"
                tag.alpha = 1f
                tag.isClickable = true
                tag.isEnabled = true
            }

            running && !paramsViewModel.modeSwitchUnsupported.value -> {
                tag.text = "模式 $current ▾"
                tag.alpha = 1f
                tag.isClickable = true
                tag.isEnabled = true
            }

            else -> {
                tag.text = "模式 $current"
                tag.alpha = 0.5f
                tag.isClickable = true
                tag.isEnabled = true
            }
        }
    }

    // ---------------- 状态订阅 ----------------

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.liveViewState.collect { state ->
                val capsuleText: String
                val capsuleBg: Int
                when (state) {
                    LiveViewState.RUNNING -> {
                        capsuleText = "监看中"; capsuleBg = R.drawable.bg_lv_state_ok
                    }
                    LiveViewState.STARTING -> {
                        capsuleText = "启动中"; capsuleBg = R.drawable.bg_lv_state_bad
                    }
                    LiveViewState.ERROR -> {
                        capsuleText = "重试"; capsuleBg = R.drawable.bg_lv_state_bad
                    }
                    LiveViewState.STOPPED -> {
                        capsuleText = "未监看"; capsuleBg = R.drawable.bg_lv_state_bad
                    }
                }
                binding.tvLvState.text = capsuleText
                binding.tvLvState.setBackgroundResource(capsuleBg)
                binding.tvLvState.isEnabled = state != LiveViewState.STARTING
                binding.tvLvState.contentDescription = getString(when (state) {
                    LiveViewState.RUNNING -> R.string.liveview_stop
                    LiveViewState.STARTING -> R.string.liveview_starting
                    LiveViewState.ERROR -> R.string.liveview_retry
                    LiveViewState.STOPPED -> R.string.liveview_start
                })
                applyLvCard(state)
                panels.onLiveViewState(state)
                // 监看启停同步模式入口可用性（未监看时置灰）
                updateModeEntryState()
                resetAutoHide()
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.errorMessage.collect { message ->
                if (!message.isNullOrBlank()) {
                    NlFeedback.show(requireContext(), message)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.latestFrame.collect { frame ->
                // B1：这里只投递字节，解码与上屏都在解码器里做，主线程不再解 JPEG
                frameDecoder?.submit(frame.data)
            }
        }

        // 相机回显的真实 AF 区域：触摸对焦成功后把本地框从“点击处”移到相机实际位置
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.cameraAfArea.collect { area ->
                if (area != null) showCameraAfIndicator(area)
            }
        }

        // FR-65：按相机回显的 AF 区域矩形绘制（含宽/高/多点/跟踪/主体/旋转）。
        // 闸门关着时这一步不订阅，行为与 v3.5.0 完全一致。
        if (UiFlags.afEchoRectEnabled(requireContext())) {
            viewLifecycleOwner.lifecycleScope.launch {
                viewModel.cameraAfBoxes.collect { boxes ->
                    binding.viewGridOverlay.setAfBoxes(boxes)
                    if (boxes.isNotEmpty()) {
                        // 相机回显框出现后，点击框立刻退场，避免两个框叠在一起
                        hideFocusIndicator()
                    }
                }
            }
        }

        // B1：解码器回调已在主线程，直接上屏 + 喂工具视图（同一张 Bitmap，不二次解码）
        frameDecoder = LvFrameDecoder(viewLifecycleOwner.lifecycleScope) { bitmap ->
            val b = _binding ?: return@LvFrameDecoder
            // FR-60 显示侧：实时 LUT 与伪彩/波形/斑马/峰值互斥（`lvLutMutex`）。
            // 互斥由上面那几个 `*On` 属性统一收口，所以这里不用再判 LUT：
            // LUT 生效时 `toneOn/waveformOn/zebraOn/peakingOn` 都是 false。
            // 直方图仍读原始帧 —— 它只是亮度分布参考，不叠在画面上。
            if (settings.histogramEnabled) b.viewHistogram.setFrame(bitmap)
            if (toneOn) b.viewGridOverlay.setToneFrame(bitmap)
            if (waveformOn) b.viewWaveform.setFrame(bitmap)
            if (analysisOn) b.viewGridOverlay.setAnalysisFrame(bitmap)
            val shown = if (lvLutTable != null) lvLutStage.process(bitmap, lvLutTable) else bitmap
            b.ivLiveView.setImageBitmap(shown)
            // 模块 1：分辨率变化时重算 fitCenter 基准并保持缩放状态
            zoomController?.onFrameChanged()
            b.viewGridOverlay.invalidate()
            // FR-72：每 50 帧把解码上屏率回填给 Manager（分诊用来区分"取帧慢/解码慢"）
            decodeTick++
            if (decodeTick >= 50) {
                decodeTick = 0
                val counters = frameDecoder?.counters()
                val avgMs = frameDecoder?.takeDecodeWindow()
                if (counters != null) viewModel.reportDecodeRatio(counters.deliveredRatio)
                // FR-72 补齐：单帧解码耗时比上屏率更能定位"到底是谁慢"，
                // 两个数一起喂给压力判定，才敢决定要不要降解码精度。
                if (avgMs != null && counters != null) {
                    val window = DecodePressure.Window(
                        deliveredRatio = counters.deliveredRatio,
                        avgDecodeMs = avgMs
                    )
                    val wasDegraded = decodeGovernor.degraded
                    val nowDegraded = decodeGovernor.onWindow(window)
                    if (nowDegraded != wasDegraded) {
                        frameDecoder?.setDegraded(nowDegraded)
                        viewModel.reportDecodePressure(
                            degraded = nowDegraded,
                            avgDecodeMs = avgMs,
                            reason = decodeGovernor.lastReason
                        )
                    }
                    viewModel.reportDecodeMs(avgMs)
                }
            }
        }
        frameDecoder?.start()
        binding.ivLiveView.post { updateDecodeTargetSize() }
        // FR-60 显示侧：进入监看时按当前选择准备查找表（闸门关 / 未选 LUT 时立即返回）
        reloadLvLut()

        // 缩放变化时同步解码目标尺寸：放大到 5x 就该解更多像素，否则放大处是糊的
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.zoomLevel.collect { updateDecodeTargetSize() }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            combine(viewModel.fps, viewModel.latency, viewModel.frameSize, viewModel.lvTier) {
                    fps, latency, size, tier -> PerformanceText(fps, latency, size, tier)
                }
                .collect { p ->
                    // FR-74：分辨率来自帧头（jpegWidth×Height），档位来自 0xD1AC 回读。
                    // 两个都可能没有（STA/USB 不给档位、帧头未到），缺的就不显示 ——
                    // 显示成 0×0 / 0 档比不显示更容易让人误判。
                    binding.tvPerformance.text = buildString {
                        append("${p.fps} FPS · ${p.latency} ms")
                        if (p.size.first > 0) append(" · ${p.size.first}×${p.size.second}")
                        if (p.tier >= 0) append(" · 档位 ${p.tier}")
                    }
                }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            paramsViewModel.shutterSpeed.collect { param ->
                binding.tvShutterValue.text = param.currentValue.ifBlank { "--" }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            paramsViewModel.aperture.collect { param ->
                binding.tvApertureValue.text = param.currentValue.ifBlank { "--" }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            paramsViewModel.iso.collect { param ->
                binding.tvIsoValue.text = param.currentValue.ifBlank { "--" }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            paramsViewModel.evCompensation.collect { param ->
                binding.tvEvValue.text = param.currentValue.ifBlank { "--" }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            paramsViewModel.whiteBalance.collect { param ->
                binding.tvWbValue.text = param.currentValue.ifBlank { "--" }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            paramsViewModel.focusMode.collect { param ->
                val compact = compactFocus(param.currentValue)
                binding.btnAfMode.text = compact
                binding.btnAfMode.contentDescription = getString(
                    R.string.liveview_button_value, getString(R.string.liveview_focus_mode), param.currentValue
                )
                // 焦点工具角标：自动系 = A，手动 = M（参考图角标范式）
                binding.toolFocus.setState(if (compact == "MF") "M" else "A", true)
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            paramsViewModel.exposureProgram.collect { param ->
                // 从 v2.6.5 移植：单字母胶囊看上去只是个状态标签，没人会去点它，
                // 「拍摄模式（远程切换）」等于不存在。带「模式」二字 + 下拉箭头后可点性一眼可见
                // （与遥控页「联动画面 ▾」同一套读法）。
                updateModeEntryState()
            }
        }
    }

    /** 居中状态卡：未监看/启动中/异常时给主行动入口；RUNNING 或 DISP 隐藏时不出现 */
    private fun applyLvCard(state: LiveViewState) {
        if (_binding == null) return
        if (state == LiveViewState.RUNNING || !controlsVisible || panels.isAnyOpen()) {
            binding.cardLvState.visibility = View.GONE
            return
        }
        binding.cardLvState.animate().cancel()
        binding.cardLvState.visibility = View.VISIBLE
        // DISP 纯净模式走的是 fadeOut，alpha 被留在 0 后直接 GONE。这里必须显式恢复，
        // 否则「隐藏控件 → 再显示」之后状态卡是一块占着位置但全透明的空白
        binding.cardLvState.alpha = 1f
        when (state) {
            LiveViewState.STOPPED -> {
                binding.tvStateTitle.text = "未开始监看"
                binding.tvStateDesc.text = "开始后可用触摸对焦、缩放与参数回读"
                ControlStates.setEnabled(binding.btnStateAction, true)
                ControlStates.setLoading(binding.btnStateAction, false, "", "开始监看")
            }
            LiveViewState.STARTING -> {
                binding.tvStateTitle.text = "启动中…"
                binding.tvStateDesc.text = "正在与相机建立监看会话"
                // loading：预留终态宽度防「开始监看→启动中」换标签让邻居回流，同时 disabled 三通道
                ControlStates.setLoading(binding.btnStateAction, true, "启动中", "开始监看")
                ControlStates.setEnabled(binding.btnStateAction, false)
            }
            else -> {
                binding.tvStateTitle.text = "监看异常"
                binding.tvStateDesc.text = "会话中断，可重试"
                ControlStates.setEnabled(binding.btnStateAction, true)
                ControlStates.setLoading(binding.btnStateAction, false, "", "重试监看")
            }
        }
        // 状态卡落在「顶栏下沿 ~ 底簇上沿」这条空带的正中间。
        //
        // 旧写法是 `translationY = -bottomCluster.height / 2f`（只躲底簇）。横屏可用高只有
        // 1080px，底簇本身就有 587px，于是卡片被整块抬到 y=54 起，压进顶栏把「模式」芯片
        // 盖掉 —— 2026-10-17 模拟器 uiautomator 实锤：topBar=[0,0][2400,137]、
        // cardLvState=[837,54][1563,440]。躲开一边、撞上另一边，是因为补偿量只数了下面。
        positionLvStateCard()
    }

    /**
     * 把居中状态卡钉在顶栏与底簇之间那条空带的正中。
     *
     * 为什么不能只算一次：`applyLvCard` 触发时底簇往往还没长到最终高度
     * （10-17 实测 post 里读到 459px、布局完成后是 587px），按 459 算出的位置偏低，
     * 卡片下沿压住参数条。所以底簇每次长高都要重算一遍（见 setupLvChrome 里的监听）。
     *
     * 空带比卡片还窄时（极端小屏 / 面板展开），卡片仍取空带中心，上下各让出一半溢出量，
     * 不再固定往某一边叠。
     */
    private fun positionLvStateCard() {
        if (_binding == null) return
        val card = binding.cardLvState
        card.post {
            if (_binding == null || binding.root.height == 0) return@post
            val bandTop = binding.liveviewTopScroll.bottom
            val bandBottom = binding.root.height - binding.bottomCluster.height
            val margins = card.layoutParams as ViewGroup.MarginLayoutParams
            val contentWidth = (binding.root.width - margins.leftMargin - margins.rightMargin -
                card.paddingLeft - card.paddingRight).coerceAtLeast(1)
            card.getChildAt(0).measure(
                View.MeasureSpec.makeMeasureSpec(contentWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val naturalHeight = card.getChildAt(0).measuredHeight + card.paddingTop + card.paddingBottom
            val height = minOf(naturalHeight, (bandBottom - bandTop).coerceAtLeast(0))
            if (card.layoutParams.height != height) {
                card.layoutParams = card.layoutParams.apply { this.height = height }
            }
            // The scrollable card stays within the space between the two control groups.
            card.translationY = (bandTop + bandBottom - binding.root.height) / 2f
        }
    }

    private fun compactFocus(full: String): String = when {
        full.contains("AF-C") -> "AF-C"
        full.contains("AF-S") -> "AF-S"
        full.contains("MF") -> "MF"
        else -> full.ifBlank { "AF-S" }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    /**
     * B1：把 ImageView 的**实际显示尺寸 × 当前缩放**告诉解码器，据此算 `inSampleSize`。
     *
     * 视图还没测量完时（首次进页面）先挂到下一帧再取，避免拿到 0 而退化成全尺寸解码。
     */
    private fun updateDecodeTargetSize() {
        val view = _binding?.ivLiveView ?: return
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) {
            view.post { updateDecodeTargetSize() }
            return
        }
        val zoom = (zoomController?.currentZoom() ?: 1f).coerceAtLeast(1f)
        frameDecoder?.setTargetSize((w * zoom).toInt(), (h * zoom).toInt())
    }

    /**
     * FR-60 显示侧：加载当前选中的 LUT 并烘焙成监看查找表。
     *
     * 三个前置条件全部满足才烘焙，任一不满足就置 null（= 不叠 LUT，画面与 v3.5.0 一致）：
     * 1. 闸门 [UiFlags.LV_LUT] 开着；
     * 2. 用户在出片页选过 LUT（`settings.exportLutId` 非空）；
     * 3. 文件仍在且能解析（用户可能在外面删了 `luts/` 里的文件）。
     *
     * 烘焙是 IO + 4096 次三线性，放在 IO 线程；**每帧只查表**，不重复烘焙。
     * 失败一律静默降级 —— 取景是主功能，不能因为一个 LUT 文件坏掉就黑屏或报错。
     */
    private fun reloadLvLut() {
        lvLutTable = null
        if (!UiFlags.lvLutEnabled(requireContext())) {
            applyLvLutMutex(false)
            return
        }
        val id = settings.exportLutId?.takeIf { it.isNotBlank() } ?: run {
            applyLvLutMutex(false)
            return
        }
        val store = LutStore(File(requireContext().filesDir, "luts"))
        // FR-60：强度与导出同一口径（`exportLutStrength` 0..100 → 0..1）
        val strength = settings.exportLutStrength.coerceIn(0, 100) / 100f
        viewLifecycleOwner.lifecycleScope.launch {
            val table = withContext(Dispatchers.IO) {
                runCatching {
                    val entry = store.list().firstOrNull { it.id == id } ?: return@runCatching null
                    val lut = store.loadLut(entry) ?: return@runCatching null
                    LvLutPreview.bakeLerp({ r, g, b -> lut.mapRgb(r, g, b) }, strength)
                }.getOrNull()
            }
            if (!isAdded) return@launch
            lvLutTable = table
            // FR-60：与伪彩/斑马/峰值互斥。LUT 生效时这三类工具按「置灰」处理，
            // 并一次性提示原因（不是报错，是说明）。工具读的仍是相机原始帧，
            // 但画面被 LUT 改过之后，叠加层会让人分不清看到的是原图还是调色图。
            applyLvLutMutex(table != null)
            Timber.tag("LiveView").i("LV LUT %s", if (table == null) "off" else "on ($id, s=$strength)")
        }
    }

    /** FR-60：实时 LUT 生效时把伪彩/波形/斑马/峰值压到「置灰」态；关掉时恢复原开关状态。 */
    private fun applyLvLutMutex(active: Boolean) {
        if (lvLutMutex == active) return
        lvLutMutex = active
        val hadToolOn = settings.pseudoColorEnabled || settings.waveformEnabled ||
            settings.zebraEnabled || settings.peakingEnabled
        binding.viewGridOverlay.setToneVisible(toneOn)
        binding.viewGridOverlay.setZebraVisible(zebraOn)
        binding.viewGridOverlay.setPeakingVisible(peakingOn)
        syncOverlayVisibility()
        updateToolStates()
        if (active && hadToolOn) {
            NlFeedback.show(requireContext(), "实时 LUT 已开启：伪彩/波形/斑马/峰值已暂时让位（不能同用）")
        }
    }

    override fun onDestroyView() {
        frameDecoder?.stop()
        frameDecoder = null
        // FR-60 显示侧：释放复用缓冲（否则一张监看分辨率的位图会跟着 Fragment 泄漏到下次进入）
        lvLutStage.release()
        lvLutTable = null
        lvLutMutex = false
        _binding?.root?.removeCallbacks(autoHideControls)
        requireActivity().window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // A5/X1：**这里不再停流**。onDestroyView 在旋屏时同样会触发，而旋屏时
        // Fragment 的 ViewModel 是被保留的——正是「旋屏 → 停流 → 重建后重启」造成
        // 那 1-2s 黑屏（X1）。停流改由 ViewModel.onCleared 判定：只有页面真的走了
        // （VM 被回收）才 detach 宿主，且仅当最后一个宿主离开时才真正停流。
        super.onDestroyView()
        _binding = null
    }
}
