package com.nikonlink.app.capture

import com.nikonlink.app.shared.ui.ControlStates
import com.nikonlink.app.shared.ui.NlFeedback
import android.content.Context
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.PointF
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.Button
import android.widget.PopupMenu
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.nikonlink.app.shared.ui.glass.DepthLift
import com.nikonlink.app.MainActivity
import com.nikonlink.app.shared.ui.glass.DockInset
import com.nikonlink.app.shared.ui.glass.GlassInsetAware
import com.nikonlink.app.shared.ui.glass.GlassMotion
import com.nikonlink.app.shared.ui.glass.GlassRegistry
import com.nikonlink.app.shared.ui.glass.GlassTokens
import com.nikonlink.app.shared.ui.glass.NlGlass
import com.nikonlink.app.shared.ui.glass.UiFlags
import com.nikonlink.app.shared.ui.glass.applyGlass
import com.nikonlink.app.R
import com.nikonlink.app.databinding.DialogParamPickerBinding
import com.nikonlink.app.databinding.FragmentRemoteBinding
import com.nikonlink.app.camera.liveview.CameraAfArea
import com.nikonlink.app.camera.liveview.FocusTapMapper
import com.nikonlink.app.camera.liveview.LiveViewHostRegistry
import com.nikonlink.app.camera.liveview.LvFrameDecoder
import com.nikonlink.app.camera.liveview.LiveViewState
import com.nikonlink.app.camera.liveview.LiveViewActivity
import com.nikonlink.app.camera.liveview.LiveViewViewModel
import com.nikonlink.app.camera.params.CameraParam
import com.nikonlink.app.camera.params.CameraParamsViewModel
import com.nikonlink.app.camera.params.ParamApplyResult
import com.nikonlink.app.camera.params.resolvePickerIndex
import com.nikonlink.app.device.connect.ConnectionManager
import com.nikonlink.app.device.usb.UsbPtpManager
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.ui.pressEffect
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.nikonlink.app.shared.ui.Motion

/**
 * Tab3 遥控拍摄（黑白极简）
 * 按内容可用宽高排列取景与操作面板，快门固定，辅助操作可滚动。
 * 视频模式：录制按钮 + 实心圆点时长标识（灰度）
 */
@AndroidEntryPoint
class RemoteFragment : Fragment(), GlassInsetAware {

    private var _binding: FragmentRemoteBinding? = null
    private val binding get() = _binding!!

    /** 导航让位计入根布局 padding，测量时使用扣除后的实际内容尺寸。 */
    private var dockInset: DockInset? = null

    private val viewModel: RemoteShootingViewModel by viewModels()
    private val paramsViewModel: CameraParamsViewModel by viewModels()
    private val liveViewViewModel: LiveViewViewModel by viewModels()

    /** 优化项 4：直方图开关状态持久化（顺手保持跨页面/重启一致） */
    @Inject lateinit var settings: AppSettings

    /** 相机连接判定（USB / AP 直连 / WiFi PTP 任一通道连通即视为可远程控制） */
    @Inject lateinit var connectionManager: ConnectionManager
    @Inject lateinit var usbPtpManager: UsbPtpManager
    @Inject lateinit var apConnection: com.nikonlink.app.device.ap.ApConnectionService

    private var videoMode = false
    private var recording = false
    private var recordTimerJob: Job? = null
    private var recordingStartedAt = 0L

    /**
     * B1：帧解码器。遥控页与全屏页是**同一条渲染链**（Manager 单例出帧 → 各自上屏），
     * 两边必须同改同验；这里用同一个 LvFrameDecoder，保证行为一致。
     */
    private var frameDecoder: LvFrameDecoder? = null

    private val paramCells = mutableMapOf<String, TextView>()

    /** 参数单元格容器（PRD D3：B 门曝光中统一禁用，点击与按压反馈一并关闭） */
    private val paramCellContainers = mutableListOf<LinearLayout>()

    /** 「模式」参数单元格引用（用于按连接状态置灰） */
    private var modeCell: LinearLayout? = null

    /** B 门曝光中标记（PRD D3，与 applyBulbLock 同步） */
    private var bulbBusy = false

    /** 模式切换进行中标记：防止重复下发，下发期间入口置灰 */
    private var modeSwitching = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentRemoteBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        videoMode = savedInstanceState?.getBoolean(STATE_VIDEO_MODE) ?: videoMode
        recordingStartedAt = savedInstanceState?.getLong(STATE_RECORDING_STARTED_AT) ?: recordingStartedAt
        if (viewModel.shootingState.value in listOf(
                ShootingState.VIDEO_PREPARING, ShootingState.VIDEO_RECORDING
            )) videoMode = true
        if (viewModel.shootingState.value != ShootingState.VIDEO_RECORDING) recordingStartedAt = 0L
        binding.viewGrid.visibility =
            if (savedInstanceState?.getBoolean(STATE_GRID_ENABLED) == true) View.VISIBLE else View.GONE
        paramCells.clear()
        paramCellContainers.clear()
        modeCell = null
        dockInset = DockInset(binding.root)
        applyDockSpace()
        styleModeSlot()
        renderModeToggle(animated = false)
        watchModePillGeometry()
        UiFlags.observe(this) {
            styleModeSlot()
            applyDockSpace()
        }
        setupLiveViewArea()
        setupParamRow()
        setupShutter()
        setupAccessibility()
        setVideoMode(videoMode, animated = false)
        observe()
        // 初始按当前连接状态置灰「模式」入口（未连接时不可点）
        updateModeCellState()
        // 轻量一次性读取，避免抢占 PTP 通道（P0-1 修复经验）
        viewModel.refreshStatus()
        paramsViewModel.readAll()
        // 模块 2：页面可见期间开启 0x500E 快轮询，机身拨盘切模式 ≤500ms 同步到 UI
        if (!isHidden) paramsViewModel.startModeWatch()
        setupDisplayModeChip()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_VIDEO_MODE, videoMode)
        outState.putLong(STATE_RECORDING_STARTED_AT, recordingStartedAt)
        outState.putBoolean(STATE_GRID_ENABLED, _binding?.viewGrid?.visibility == View.VISIBLE)
        super.onSaveInstanceState(outState)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        _binding?.root?.requestLayout()
    }

    private fun setupAccessibility() {
        val buttonDelegate = object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
        listOf(
            binding.btnModePhoto, binding.btnModeVideo, binding.chipDisplayMode,
            binding.btnFullscreenLv, binding.btnHistogram, binding.btnGrid,
            binding.btnRefreshParams, binding.btnTimer, binding.btnShutter,
            binding.btnModeAction, binding.btnModeActionArrow
        ).forEach { button ->
            button.isFocusable = true
            ViewCompat.setAccessibilityDelegate(button, buttonDelegate)
        }
        binding.btnTimer.contentDescription = getString(R.string.remote_capture_timer)
        binding.ivShutterIcon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * 画面模式下拉（v1.0.2 从长按菜单迁至顶部）。
     * 收起态只显示当前模式名；展开的菜单项带括号说明：
     * 联动画面（相机屏与手机同显）/ 遥控画面（相机屏熄·显示已连接字样）。
     */
    private fun setupDisplayModeChip() {
        renderDisplayModeChip()
        binding.chipDisplayMode.pressEffect()
        binding.chipDisplayMode.setOnClickListener { anchor ->
            val popup = PopupMenu(requireContext(), anchor)
            val options = listOf(
                "联动画面（相机屏与手机同显）" to false,
                "遥控画面（相机屏熄·显示已连接字样）" to true
            )
            options.forEachIndexed { index, (label, remote) ->
                popup.menu.add(0, index + 1, 0, label).isChecked =
                    (settings.remoteDisplayMode == AppSettings.DISPLAY_MODE_REMOTE) == remote
            }
            popup.menu.setGroupCheckable(0, true, true)
            popup.setOnMenuItemClickListener { item ->
                val remote = options.getOrNull(item.itemId - 1)?.second
                    ?: return@setOnMenuItemClickListener false
                val changed = (settings.remoteDisplayMode == AppSettings.DISPLAY_MODE_REMOTE) != remote
                settings.remoteDisplayMode =
                    if (remote) AppSettings.DISPLAY_MODE_REMOTE else AppSettings.DISPLAY_MODE_LINKED
                renderDisplayModeChip()
                if (changed) {
                    viewModel.setCameraDisplayMode(remote)
                    NlFeedback.show(requireContext(), if (remote) "正在进入遥控模式：相机屏将熄灭并显示「已连接到智能设备」"
                        else "正在恢复联动模式：相机屏将重新显示画面", long = true)
                }
                true
            }
            popup.show()
        }
    }

    /** 收起态标签：只显示模式名（不带括号说明） */
    private fun renderDisplayModeChip() {
        val remote = settings.remoteDisplayMode == AppSettings.DISPLAY_MODE_REMOTE
        val label = if (remote) "遥控画面" else "联动画面"
        binding.chipDisplayMode.text = "$label ▾"
        binding.chipDisplayMode.contentDescription = getString(R.string.remote_capture_display_mode, label)
    }

    /** 模块 2：Tab 隐藏/显示与模式快轮询联动（MainActivity 四 Fragment 常驻，hide/show 不走 onPause） */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            paramsViewModel.stopModeWatch()
            // 切离拍摄页停止 LiveView，释放 PTP 通道（防断联）——与旧 onHiddenChanged 行为一致
            if (liveViewViewModel.liveViewState.value == LiveViewState.RUNNING) {
                liveViewViewModel.stopLiveView()
            }
        } else {
            paramsViewModel.startModeWatch()
        }
    }

    private fun applyDockSpace() {
        if (_binding == null) return
        dockInset?.applyPadding((activity as? MainActivity)?.dockSpace() ?: 0)
        DepthLift.apply(binding.root, requireContext())
    }

    override fun onDockSpaceChanged(dockSpace: Int) = applyDockSpace()

    /**
     * B1：按取景窗实际显示尺寸设解码目标（遥控页是内嵌小窗，降采样收益比全屏页更大）。
     * 首次布局及后续尺寸变化统一更新，隐藏期间无需循环投递回调。
     */
    private fun updateDecodeTargetSize() {
        val view = _binding?.ivLiveView ?: return
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return
        frameDecoder?.setTargetSize(w, h)
    }

    override fun onDestroyView() {
        frameDecoder?.stop()
        frameDecoder = null
        UiFlags.unobserve(this)
        dockInset = null
        super.onDestroyView()
        paramsViewModel.stopModeWatch()
        // A5：不再在此停流——与全屏页同一口径，停流交给 ViewModel.onCleared 判定宿主任期。
        // 本页切离时的停流走 onHiddenChanged（释放 PTP 通道，防断联），那条路径保留。
        recordTimerJob?.cancel()
        recordTimerJob = null
        recording = false
        paramCells.clear()
        paramCellContainers.clear()
        modeCell = null
        modePillLayoutListener = null
        focusIndicatorToken++
        _binding = null
    }

    // ---------------- 监看区域 ----------------

    private fun setupLiveViewArea() {
        // A5：登记为监看宿主（与全屏页共用同一个 LiveViewManager 单例）。
        // 本页是 MainActivity 的常驻 Tab，VM 长期存活，因此宿主登记也长期有效——
        // 这正是「从全屏返回遥控页时画面还在」的前提。
        liveViewViewModel.attachAsHost(LiveViewHostRegistry.HOST_REMOTE)
        // 监看画面圆角裁剪
        binding.liveContainer.clipToOutline = true
        binding.liveContainer.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, dp(16f))
            }
        }

        binding.btnStartLv.pressEffect()
        binding.btnStartLv.setOnClickListener {
            liveViewViewModel.startLiveView()
        }

        binding.ivLiveView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateDecodeTargetSize()
            updatePreviewOverlays()
        }

        binding.btnFullscreenLv.pressEffect()
        binding.btnFullscreenLv.setOnClickListener {
            // 直接进入全屏，**不停当前监看**：遥控页与全屏页共用同一 LiveViewManager
            // 单例，startLiveView 已幂等（RUNNING 直接返回），帧循环无缝延续。
            // 旧流程先 stop 再让全屏页 start，两个协程的 EndLiveView/StartLiveView
            // 在 commandMutex 上的到达顺序不保证，End 晚到会把刚开的监看关掉，
            // 表现为「进全屏后画面异常」。
            LiveViewActivity.start(requireContext())
        }

        // 优化项 4：亮度直方图开关
        binding.btnHistogram.pressEffect()
        binding.btnHistogram.setOnClickListener {
            val enabled = !settings.histogramEnabled
            settings.histogramEnabled = enabled
            applyHistogramToggle(enabled)
            NlFeedback.show(requireContext(), if (enabled) "已开启亮度直方图" else "已关闭亮度直方图")
        }
        applyHistogramToggle(settings.histogramEnabled)

        // 三分构图网格：这层覆盖物一直画在取景区布局里（viewGrid），但没有任何入口，
        // 所以这里补一颗开关。只翻可见性，不落设置 —— 构图辅助属于当次取景的临时件。
        binding.btnGrid.pressEffect()
        binding.btnGrid.setOnClickListener {
            val on = binding.viewGrid.visibility != View.VISIBLE
            binding.viewGrid.visibility = if (on) View.VISIBLE else View.GONE
            binding.btnGrid.alpha = if (on) 1f else 0.55f
            ViewCompat.setStateDescription(binding.btnGrid, if (on) "已开启" else "已关闭")
            updatePreviewOverlays()
            NlFeedback.show(requireContext(), if (on) "已开启构图网格" else "已关闭构图网格")
        }
        binding.btnGrid.alpha = if (binding.viewGrid.visibility == View.VISIBLE) 1f else 0.55f
        ViewCompat.setStateDescription(binding.btnGrid,
            if (binding.viewGrid.visibility == View.VISIBLE) "已开启" else "已关闭")

        // 参数看着不动时的自救入口：重读一次机身参数，不必退出页面重进
        binding.btnRefreshParams.pressEffect()
        binding.btnRefreshParams.setOnClickListener {
            paramsViewModel.readAll()
            NlFeedback.show(requireContext(), "正在重新读取机身参数")
        }

        // 手势识别排除拖动和多指触摸。TalkBack / 键盘点击时对焦画面中央。
        var focusTap: PointF? = null
        binding.ivLiveView.contentDescription = getString(R.string.remote_capture_focus_hint)
        binding.ivLiveView.setOnClickListener {
            if (liveViewViewModel.liveViewState.value == LiveViewState.RUNNING) {
                val image = binding.ivLiveView
                val point = focusTap ?: PointF(image.width / 2f, image.height / 2f)
                val tap = FocusTapMapper.mapToNormalized(image, point.x, point.y)
                if (tap != null) {
                    liveViewViewModel.touchFocus(tap.x, tap.y)
                    showFocusIndicator(image.left + point.x, image.top + point.y)
                }
            }
        }
        val detector = GestureDetector(requireContext(), object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true
            override fun onSingleTapUp(event: MotionEvent): Boolean {
                focusTap = PointF(event.x, event.y)
                binding.ivLiveView.performClick()
                focusTap = null
                return true
            }
        })
        binding.ivLiveView.setOnTouchListener { _, event -> detector.onTouchEvent(event) }
    }

    /**
     * 优化项 4：应用直方图开关状态。
     * 关闭时一并清空已统计的柱体，否则重新打开会先闪一帧上一轮的残留图形。
     * 开关态用图标透明度表达（开启 100% / 关闭 55%），不引入强调色，保持黑白体系。
     *
     * 设计取舍（finesse 八状态）：这里的 alpha **不是** disabled，而是「开关双态」的对比表达——
     * 关闭态下按钮仍须可点以便重新开启。因此刻意不套 ControlStates.setEnabled（那会让关闭后点不开）。
     * 真正的 disabled 三通道见 ControlStates 与 updateModeCellState/applyBulbLock。
     */
    private fun applyHistogramToggle(enabled: Boolean) {
        binding.viewHistogram.visibility = if (enabled) View.VISIBLE else View.GONE
        binding.btnHistogram.alpha = if (enabled) 1f else 0.55f
        ViewCompat.setStateDescription(binding.btnHistogram, if (enabled) "已开启" else "已关闭")
        if (!enabled) binding.viewHistogram.clear()
        binding.root.requestLayout()
    }

    /** fitCenter 的黑边不参与网格和 AF 坐标，尺寸变化时重新投影覆盖层。 */
    private fun updatePreviewOverlays() {
        val b = _binding ?: return
        val rect = FocusTapMapper.displayedImageRect(b.ivLiveView) ?: return
        val lp = b.viewGrid.layoutParams as FrameLayout.LayoutParams
        val width = rect.width().toInt()
        val height = rect.height().toInt()
        val left = (b.ivLiveView.left + rect.left).toInt()
        val top = (b.ivLiveView.top + rect.top).toInt()
        if (lp.width != width || lp.height != height || lp.leftMargin != left || lp.topMargin != top) {
            lp.width = width
            lp.height = height
            lp.leftMargin = left
            lp.topMargin = top
            b.viewGrid.layoutParams = lp
        }
        liveViewViewModel.cameraAfArea.value?.let { showCameraAfIndicator(it) }
    }

    /** 点击框的隐藏令牌：相机回显更新位置时，旧框的 900ms 收尾不能把新框一起收掉 */
    private var focusIndicatorToken = 0

    /** 相机回显的真实 AF 区域：把取景框里的对焦标记移到相机实际位置 */
    private fun showCameraAfIndicator(area: CameraAfArea) {
        if (_binding == null) return
        val rect = FocusTapMapper.displayedImageRect(binding.ivLiveView) ?: return
        val x = binding.ivLiveView.left + rect.left + area.centerX * rect.width()
        val y = binding.ivLiveView.top + rect.top + area.centerY * rect.height()
        // 相机回显位置比点击位置权威：停留更久，且不重新播淡入
        showFocusIndicatorAt(x, y, holdMs = 1_200L, animate = false)
    }

    private fun showFocusIndicator(x: Float, y: Float) {
        showFocusIndicatorAt(x, y, holdMs = 900L, animate = true)
    }

    private fun showFocusIndicatorAt(x: Float, y: Float, holdMs: Long, animate: Boolean) {
        if (_binding == null) return
        val token = ++focusIndicatorToken
        val size = minOf(dp(56f), binding.ivLiveView.width.toFloat(), binding.ivLiveView.height.toFloat())
        if (size <= 0f) return
        val indicator = binding.viewFocusIndicator
        val params = indicator.layoutParams
        if (params.width != size.toInt() || params.height != size.toInt()) {
            params.width = size.toInt()
            params.height = size.toInt()
            indicator.layoutParams = params
        }
        indicator.animate().cancel()
        indicator.translationX = (x - size / 2).coerceIn(0f, (binding.liveContainer.width - size).coerceAtLeast(0f))
        indicator.translationY = (y - size / 2).coerceIn(0f, (binding.ivLiveView.height - size).coerceAtLeast(0f))
        indicator.visibility = View.VISIBLE
        if (animate) {
            indicator.alpha = 0f
            indicator.animate().alpha(1f).setDuration(Motion.FAST).start()
        } else {
            indicator.alpha = 1f
        }
        indicator.postDelayed({
            if (_binding != null && token == focusIndicatorToken) {
                indicator.animate().alpha(0f).setDuration(Motion.SLOW)
                    .withEndAction {
                        if (_binding != null && token == focusIndicatorToken) {
                            indicator.visibility = View.GONE
                        }
                    }
                    .start()
            }
        }, holdMs)
    }

    // ---------------- 参数行（滚轮选择器） ----------------

    private fun setupParamRow() {
        val params = listOf(
            "模式" to paramsViewModel.exposureProgram,
            "光圈" to paramsViewModel.aperture,
            "快门" to paramsViewModel.shutterSpeed,
            "ISO" to paramsViewModel.iso,
            "白平衡" to paramsViewModel.whiteBalance
        )
        params.forEachIndexed { index, (label, flow) ->
            val cell = buildParamCell(label)
            if (index > 0) {
                (cell.first.layoutParams as LinearLayout.LayoutParams).marginStart = dp(8f).toInt()
            }
            paramCells[label] = cell.second
            paramCellContainers.add(cell.first)
            if (label == "模式") modeCell = cell.first
            binding.paramRow.addView(cell.first)
            cell.first.setOnClickListener { onParamClick(label, flow.value) }

            // 订阅参数值刷新
            viewLifecycleOwner.lifecycleScope.launch {
                flow.collect { param ->
                    val value = param.currentValue.ifBlank { "--" }
                    cell.second.text = value
                    cell.first.contentDescription = "$label，$value"
                }
            }
        }
    }

    private fun buildParamCell(label: String): Pair<LinearLayout, TextView> {
        val ctx = requireContext()
        val valueView = TextView(ctx).apply {
            text = "--"
            setTextColor(resources.getColor(R.color.text_primary, null))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimensionPixelSize(R.dimen.font_body).toFloat())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        val labelView = TextView(ctx).apply {
            text = label
            setTextColor(resources.getColor(R.color.text_tertiary, null))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimensionPixelSize(R.dimen.font_foot).toFloat())
            gravity = Gravity.CENTER
        }
        val cell = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_info_grid_item)
            setPadding(dp(16f).toInt(), dp(6f).toInt(), dp(16f).toInt(), dp(6f).toInt())
            minimumWidth = resources.getDimensionPixelSize(R.dimen.touch_target_min)
            minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_target_primary)
            isFocusable = true
            labelView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            valueView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(labelView)
            addView(valueView)
        }
        ViewCompat.setAccessibilityDelegate(cell, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        })
        cell.pressEffect()
        return cell to valueView
    }

    private fun onParamClick(label: String, param: CameraParam) {
        when (label) {
            // 光圈档位与镜头联动，打开滚轮前先刷新一次（内部会读一次当前焦距）
            "光圈" -> openAperturePicker(param)
            "快门" -> {
                // B 门作为独立档追加在 30s 之后（「Bulb/Time」档位模型）；
                // raw 0xFFFFFFFF 会被常规档位钳位吞掉，确认时走 setShutterBulb 专用路径
                val bulbRaw = BulbPolicy.SHUTTER_BULB_RAW
                val rawValues = paramsViewModel.commonShutterSpeeds + bulbRaw
                showWheelPicker(
                    title = "快门速度",
                    param = param,
                    displayValues = rawValues.map { raw ->
                        if (raw == bulbRaw) "B门" else paramsViewModel.formatShutter(raw)
                    },
                    rawValues = rawValues,
                    // 档位表按曝光时间升序，向上滚 = 更快
                    hint = "↑ 更快 / ↓ 更慢（可手动输入，末档为 B门）",
                    manualHintRes = R.string.param_input_hint_shutter,
                    onManualInput = { text -> paramsViewModel.applyShutterInput(text) },
                    onConfirm = { idx ->
                        val raw = rawValues.getOrNull(idx) ?: return@showWheelPicker
                        if (raw == bulbRaw) {
                            viewLifecycleOwner.lifecycleScope.launch {
                                val ok = paramsViewModel.setShutterBulb()
                                if (_binding != null) {
                                    NlFeedback.show(requireContext(), if (ok) "已切到 B 门档，可在「更多动作」开始曝光"
                                        else "切换 B 门被拒：请将相机拨盘切到 M 档且快门可调", long = true)
                                }
                            }
                        } else {
                            paramsViewModel.setShutterByValue(raw)
                        }
                    }
                )
            }
            "ISO" -> {
                val rawValues = paramsViewModel.commonIsoValues
                showWheelPicker(
                    title = "ISO",
                    param = param,
                    displayValues = rawValues.map { it.toString() },
                    rawValues = rawValues,
                    hint = null,
                    manualHintRes = R.string.param_input_hint_iso,
                    onManualInput = { text -> paramsViewModel.applyIsoInput(text) },
                    onConfirm = { idx -> paramsViewModel.setIsoByValue(rawValues[idx]) }
                )
            }
            "白平衡" -> {
                val presets = paramsViewModel.whiteBalancePresets
                showWheelPicker(
                    "白平衡", param, presets.map { it.second }, presets.map { it.first },
                    onConfirm = { idx -> paramsViewModel.setWhiteBalance(presets[idx].first) }
                )
            }
            "模式" -> showModePicker()
        }
    }

    /**
     * 拍摄模式远程切换（0x500E，模块 2 + v1.3.0 需求 4 强化）。
     * 与全屏监看页共用同一套档位与回读流（单一数据源）：列表预选当前模式、
     * 下发中禁用重复点击并显示 loading、下发后**主动回读设备**确认模式是否真的改变，
     * 三种结果分别给出明确提示（成功 / 相机接受但未变 / 读取失败），
     * 绝不把 UI 显示成"已切换"而相机没动。
     */
    private fun showModePicker() {
        // 边界：未连接 / 切换进行中直接拦截（入口已置灰，这里再兜一层）
        if (!isCameraPtpConnected()) {
            NlFeedback.show(requireContext(), "相机未连接，无法切换拍摄模式")
            return
        }
        if (modeSwitching) return
        // v1.3.0 需求 4：本机已被现场验证为「不支持远程切换」→ 直接给结论，
        // 不再让用户反复点选却毫无反馈
        if (paramsViewModel.modeSwitchUnsupported.value) {
            NlFeedback.show(requireContext(), "该机型不支持从 App 切换拍摄模式（相机接受指令但不改变模式），请用机身拨盘", long = true)
            return
        }
        val modes = paramsViewModel.exposureProgramModes
        if (modes.isEmpty()) {
            NlFeedback.show(requireContext(), "暂无可切换的拍摄模式")
            return
        }
        val current = paramsViewModel.exposureProgram.value
        val checkedIndex = modes.indexOfFirst { it.first == current.rawValue }
        val labels = modes.map { it.second }.toTypedArray()
        NlGlass.dialog(requireContext())
            .setTitle("拍摄模式（远程切换）")
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                if (modeSwitching) return@setSingleChoiceItems
                dialog.dismiss()
                applyExposureProgram(modes[which].first, modes[which].second)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 下发拍摄模式并做回读校验（与全屏监看页逻辑一致）。
     * 写入被拒 → 提示参数锁定/只读；写入成功但 3 秒内 0x500E 没切过去 → 提示相机未响应，
     * 二者都显式反馈，不把 UI 显示成已切换（显示值由回读流驱动）。
     */
    private fun applyExposureProgram(target: Int, label: String) {
        modeSwitching = true
        updateModeCellState()
        NlFeedback.show(requireContext(), "正在切换拍摄模式…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val ok = paramsViewModel.setExposureProgramResult(target)
                if (!ok) {
                    if (_binding == null) return@launch
                    NlFeedback.show(requireContext(), "相机拒绝切换（参数可能已锁定或模式只读），请用机身拨盘调整", long = true)
                    return@launch
                }
                // v1.3.0 需求 4：不再用状态流判定，改为**主动回读设备**确认。
                // 旧实现只看 exposureProgram 流，若它停在缓存/初始值上，就会出现
                // 「提示已切换、相机其实没动」的假成功（用户反馈的"只有字样没效果"）。
                val actual = paramsViewModel.confirmExposureProgram(target)
                if (_binding == null) return@launch
                when {
                    actual == target ->
                        NlFeedback.show(requireContext(), "已切换到 $label")

                    actual != null -> {
                        // 相机接受了指令但模式没变 → 判定本机不支持，后续点击直接给结论
                        paramsViewModel.markModeSwitchUnsupported()
                        NlFeedback.show(requireContext(), "相机接受了指令但模式未改变（当前："
                                + paramsViewModel.describeExposureProgram(actual)
                                + "）。该机型不支持从 App 切换拍摄模式，请用机身拨盘调整", long = true)
                    }

                    else -> NlFeedback.show(requireContext(), "无法读取相机当前模式，请确认连接后重试", long = true)
                }
            } finally {
                modeSwitching = false
                updateModeCellState()
            }
        }
    }

    /** 相机命令通道是否可用（USB / AP 直连 / WiFi PTP 任一连通） */
    private fun isCameraPtpConnected(): Boolean =
        usbPtpManager.isConnected() ||
            connectionManager.getPtpSession().isConnected() ||
            apConnection.isConnected()

    /**
     * 根据连接状态 / B 门锁定 / 切换中标记 / 模式列表是否为空，更新「模式」入口可用性。
     * 未连接、B 门曝光中、切换进行中、列表为空 → 置灰且点击无效。
     */
    private fun updateModeCellState() {
        val cell = modeCell ?: return
        val enabled = isCameraPtpConnected() && !bulbBusy && !modeSwitching
            && paramsViewModel.exposureProgramModes.isNotEmpty()
        ControlStates.setEnabled(cell, enabled)
    }

    /**
     * 打开光圈滚轮：档位与镜头联动。
     * 打开时读一次当前焦距（PRD Q3，不进轮询），再从 paramsViewModel 暴露的档位流取结果。
     */
    private fun openAperturePicker(param: CameraParam) {
        viewLifecycleOwner.lifecycleScope.launch {
            paramsViewModel.refreshApertureOptions()
            if (_binding == null) return@launch
            val options = paramsViewModel.apertureOptions.value
            showWheelPicker(
                title = "光圈",
                param = param,
                displayValues = options.map { paramsViewModel.formatAperture(it) },
                rawValues = options,
                hint = if (paramsViewModel.apertureRangeFromLens) {
                    "↑ 光圈更大 / ↓ 光圈收小（可手动输入）"
                } else {
                    "未获取到镜头信息，使用通用档位（可手动输入）"
                },
                manualHintRes = R.string.param_input_hint_aperture,
                onManualInput = { text -> paramsViewModel.applyApertureInput(text) },
                onConfirm = { idx -> paramsViewModel.setApertureByValue(options[idx]) }
            )
        }
    }

    /**
     * 滚轮选择器底部面板（从下向上滑入，Material 默认行为）。
     *
     * @param manualHintRes 非 0 时显示手动输入行（快门 / 光圈 / ISO 支持，
     *                      白平衡等枚举型参数不传）
     * @param onManualInput 手动输入的应用回调：解析 → 就近匹配 → 下发 → 回告生效值
     */
    private fun showWheelPicker(
        title: String,
        param: CameraParam,
        displayValues: List<String>,
        rawValues: List<Int>,
        hint: String? = null,
        manualHintRes: Int = 0,
        onManualInput: (suspend (String) -> ParamApplyResult)? = null,
        onConfirm: (Int) -> Unit
    ) {
        if (displayValues.isEmpty() || displayValues.size != rawValues.size) return
        val dialog = NlGlass.sheet(requireContext())
        val pickerBinding = DialogParamPickerBinding.inflate(layoutInflater)
        // 拍摄页自己的滚轮弹层随大字和键盘滚动，保留原参数绑定与提交逻辑。
        val scroll = NestedScrollView(requireContext()).apply {
            isFillViewport = true
            addView(pickerBinding.root)
        }
        dialog.setContentView(scroll)
        listOf(pickerBinding.etManualInput, pickerBinding.btnManualApply, pickerBinding.btnPickerConfirm)
            .forEach { control ->
                control.minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_target_min)
                control.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
        pickerBinding.btnPickerConfirm.minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_target_primary)
        pickerBinding.numberPicker.contentDescription = title

        pickerBinding.tvPickerTitle.text = title
        pickerBinding.tvPickerCurrent.text = buildString {
            append("当前: ").append(param.currentValue.ifBlank { "--" })
            if (!hint.isNullOrBlank()) append('\n').append(hint)
        }

        val picker = pickerBinding.numberPicker
        picker.minValue = 0
        picker.maxValue = displayValues.size - 1
        picker.displayedValues = displayValues.toTypedArray()
        picker.wrapSelectorWheel = false
        // 用 raw 值定位，不再用显示字符串反查（v0.1.2 两处口径不一致导致恒定位到首项）
        picker.value = resolvePickerIndex(rawValues, param.rawValue)

        // —— 手动输入区 ——
        val applyInput = onManualInput
        if (applyInput != null && manualHintRes != 0) {
            pickerBinding.layoutManualInput.visibility = View.VISIBLE
            pickerBinding.tvManualHint.visibility = View.VISIBLE
            pickerBinding.tvManualHint.setText(manualHintRes)
            val submit = {
                val text = pickerBinding.etManualInput.text?.toString()?.trim().orEmpty()
                if (text.isEmpty()) {
                    pickerBinding.etManualInput.error = "请输入数值"
                } else {
                    viewLifecycleOwner.lifecycleScope.launch {
                        val result = applyInput(text)
                        if (_binding == null) return@launch
                        NlFeedback.show(requireContext(), result.message)
                        if (result.ok) {
                            // 成功后把滚轮定位到实际生效档位，避免面板与相机口径不一致
                            val idx = resolvePickerIndex(rawValues, currentParamRaw(param.name))
                            if (idx in 0..picker.maxValue) picker.value = idx
                            pickerBinding.etManualInput.text?.clear()
                            pickerBinding.etManualInput.clearFocus()
                            dialog.dismiss()
                        }
                    }
                }
            }
            pickerBinding.btnManualApply.setOnClickListener { submit() }
            pickerBinding.etManualInput.setOnEditorActionListener { _, actionId, _ ->
                // 键盘「完成」等同于点击应用
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                    submit(); true
                } else {
                    false
                }
            }
        }

        pickerBinding.btnPickerConfirm.setOnClickListener {
            onConfirm(picker.value)
            dialog.dismiss()
        }
        dialog.show()
    }

    /** 按参数名取当前 raw 值，用于手动输入成功后回正滚轮位置（label 与 setupParamRow 一致） */
    private fun currentParamRaw(name: String): Int = when (name) {
        "光圈" -> paramsViewModel.aperture.value.rawValue
        "快门" -> paramsViewModel.shutterSpeed.value.rawValue
        "ISO" -> paramsViewModel.iso.value.rawValue
        else -> 0
    }

    // ---------------- 快门户 ----------------

    private fun setupShutter() {
        // 照片 / 视频模式切换
        binding.btnModePhoto.pressEffect()
        binding.btnModePhoto.setOnClickListener { setVideoMode(false) }
        binding.btnModeVideo.pressEffect()
        binding.btnModeVideo.setOnClickListener { setVideoMode(true) }

        // 原生 click 路径覆盖触摸、TalkBack 与键盘，按压动画遵循系统动效设置。
        binding.btnShutter.pressEffect()
        binding.btnShutter.setOnClickListener { onShutterPressed() }

        // 定时拍摄
        binding.btnTimer.pressEffect()
        binding.btnTimer.setOnClickListener {
            val options = arrayOf("关闭定时", "2 秒", "5 秒", "10 秒")
            NlGlass.dialog(requireContext())
                .setTitle("定时拍摄")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> viewModel.cancelTimer()
                        1 -> viewModel.startTimerCapture(2)
                        2 -> viewModel.startTimerCapture(5)
                        3 -> viewModel.startTimerCapture(10)
                    }
                }
                .show()
        }

        // 模块 3 分体按钮：主体单击 = 执行当前动作；右侧箭头 = 弹下拉切换模式
        // （间隔拍摄 / B 门长曝光，勾选当前并记住选择）。
        // 旧「长按弹菜单 + 教程气泡」已删除；全屏监看页「⋮」菜单的 B 门入口
        // 已移除，统一收敛到本按钮。
        binding.btnModeAction.pressEffect()
        binding.btnModeAction.setOnClickListener { executeCurrentAction() }
        binding.btnModeActionArrow.pressEffect()
        binding.btnModeActionArrow.setOnClickListener { showActionModeMenu() }
        renderActionModeLabel()
    }

    /** 按当前选中的动作执行：间隔拍摄 → 既有对话框流程（保持不变）；B 门 → 开始/结束 */
    private fun executeCurrentAction() {
        when (settings.remoteActionMode) {
            AppSettings.ACTION_BULB -> executeBulbAction()
            else -> showIntervalDialog()
        }
    }

    /**
     * B 门动作：曝光中 → 结束（可提前取消定时）；未曝光 → 弹时长选择（定时模式为主）。
     */
    private fun executeBulbAction() {
        if (viewModel.shootingState.value == ShootingState.BULB_EXPOSING) {
            viewLifecycleOwner.lifecycleScope.launch { viewModel.bulbStop() }
            return
        }
        val presets = listOf("手动开始 / 结束" to 0) +
            listOf(15, 30, 60, 120, 300).map {
                "${if (it >= 60) "${it / 60} 分" else "$it 秒"}（自动收门）" to it
            } +
            listOf("切换为「间隔拍摄」" to -1)
        NlGlass.dialog(requireContext())
            .setTitle("B 门 / 长曝光（上次 ${settings.bulbDurationSeconds} 秒）")
            .setItems(presets.map { it.first }.toTypedArray()) { _, which ->
                val seconds = presets[which].second
                when {
                    seconds == -1 -> switchActionMode(AppSettings.ACTION_INTERVAL)
                    seconds <= 0 -> viewLifecycleOwner.lifecycleScope.launch { viewModel.bulbStart() }
                    else -> {
                        settings.bulbDurationSeconds = seconds
                        viewModel.bulbStartTimed(seconds)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 模式下拉菜单：点主体按钮右侧的箭头弹出，选中即切换模式
     * （按钮文案即时刷新，参数面板随下次执行进入对应流程），当前模式带勾选。
     */
    private fun showActionModeMenu() {
        val popup = PopupMenu(requireContext(), binding.btnModeActionArrow)
        val items = listOf(
            "间隔拍摄" to AppSettings.ACTION_INTERVAL,
            "B 门长曝光" to AppSettings.ACTION_BULB
        )
        items.forEachIndexed { index, (label, mode) ->
            popup.menu.add(0, index + 1, 0, label).isChecked = settings.remoteActionMode == mode
        }
        popup.menu.setGroupCheckable(0, true, true)
        popup.setOnMenuItemClickListener { item ->
            items.getOrNull(item.itemId - 1)?.second?.let { switchActionMode(it) }
            true
        }
        popup.show()
    }

    /** 按钮文案随当前动作切换（模块 3：图标/文案随之切换） */
    private fun renderActionModeLabel() {
        binding.btnModeAction.text = if (settings.remoteActionMode == AppSettings.ACTION_BULB) {
            "B门长曝光"
        } else {
            "间隔拍摄"
        }
        ViewCompat.setStateDescription(binding.btnModeActionArrow, binding.btnModeAction.text)
    }

    private fun showIntervalDialog() {
        val options = arrayOf(
            "间隔 3s × 30 张", "间隔 5s × 50 张", "间隔 10s × 100 张",
            "停止间隔拍摄",
            "切换为「B 门长曝光」"
        )
        NlGlass.dialog(requireContext())
            .setTitle("间隔拍摄")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> viewModel.startInterval(IntervalConfig(3000, 30))
                    1 -> viewModel.startInterval(IntervalConfig(5000, 50))
                    2 -> viewModel.startInterval(IntervalConfig(10000, 100))
                    3 -> viewModel.cancelInterval()
                    4 -> switchActionMode(AppSettings.ACTION_BULB)
                }
            }
            .show()
    }

    /** 切换「更多动作」当前动作并即时反馈（按钮弹出的模式下拉 = 显式切换入口） */
    private fun switchActionMode(mode: String) {
        if (mode == settings.remoteActionMode) return
        settings.remoteActionMode = mode
        renderActionModeLabel()
        NlFeedback.show(requireContext(), if (mode == AppSettings.ACTION_BULB) "已切换为「B 门长曝光」"
            else "已切换为「间隔拍摄」")
    }

    private fun onShutterPressed() {
        val state = viewModel.shootingState.value
        if (state == ShootingState.CAPTURING || state == ShootingState.VIDEO_PREPARING) return
        // PRD D3：B 门曝光中快门按钮语义 = 结束曝光（计时继续，其余参数控件已禁用）
        if (state == ShootingState.BULB_EXPOSING) {
            viewLifecycleOwner.lifecycleScope.launch { viewModel.bulbStop() }
            return
        }
        if (state == ShootingState.VIDEO_RECORDING) {
            viewModel.stopVideo()
            return
        }
        if (videoMode) {
            viewModel.startVideo()
            return
        }
        if (UiFlags.pressMotionEnabled(requireContext())) flashScreen()
        viewModel.capture()
    }

    /** 快门触发：画面轻微闪白模拟快门效果 */
    private fun flashScreen() {
        binding.viewFlash.visibility = View.VISIBLE
        binding.viewFlash.alpha = 0f
        binding.viewFlash.animate().alpha(0.75f).setDuration(Motion.INSTANT)
            .withEndAction {
                if (_binding != null) {
                    binding.viewFlash.animate().alpha(0f).setDuration(Motion.BASE)
                        .withEndAction { if (_binding != null) binding.viewFlash.visibility = View.GONE }
                        .start()
                }
            }.start()
    }

    /**
     * 照片/视频切换器的「槽」玻璃化（PRD §4 分段控件：槽=L2玻璃，滑块=实体）。
     * 两个按钮本体保持实体填充 / 透明，所以选中态依旧一眼可辨（§3.3）。
     * 注：这是把三处重复的分段控件收成一个组件（M2）之前的过渡做法。
     */
    private fun styleModeSlot() {
        val slot = binding.modeToggleSlot
        if (UiFlags.glassEnabled(requireContext())) {
            slot.applyGlass { GlassTokens.chip(it.context) }
        } else {
            GlassRegistry.unregister(slot)
            slot.elevation = 0f
            slot.setBackgroundResource(R.drawable.bg_chip)
        }
    }

    /**
     * 把滑块归到当前选中标签上：宽度取标签宽、位移取标签左边（两者同在一个
     * 带 padding 的 FrameLayout 里，起点一致，不用再补内缩）。
     *
     * 量不到宽度直接返回、不再 post 重试：MainActivity 四 Fragment 常驻、本页
     * 初始是 hidden，GONE 的视图不参与布局，post 出去的那几帧宽度仍然是 0，
     * 空转不说还会在视图销毁后打到已回收的 binding 上。落位改由
     * [watchModePillGeometry] 的布局回调驱动。
     */
    private fun layoutModeIndicator(animated: Boolean) {
        if (_binding == null) return
        val sel = if (videoMode) binding.btnModeVideo else binding.btnModePhoto
        val ind = binding.modeIndicator
        if (sel.width == 0) return
        val lp = ind.layoutParams
        if (lp.width != sel.width) {
            lp.width = sel.width
            ind.layoutParams = lp
        }
        GlassMotion.slidePill(ind, sel.x, animated)
    }

    /** 切换器的视觉状态：滑块落位 + 两个标签的字色（选中=黑底白字） */
    private fun renderModeToggle(animated: Boolean) {
        layoutModeIndicator(animated)
        binding.btnModePhoto.isSelected = !videoMode
        binding.btnModeVideo.isSelected = videoMode
        binding.btnModePhoto.setTextColor(
            resources.getColor(if (!videoMode) R.color.on_primary else R.color.text_primary, null)
        )
        binding.btnModeVideo.setTextColor(
            resources.getColor(if (videoMode) R.color.on_primary else R.color.text_primary, null)
        )
    }

    /**
     * 监听切换器槽位的布局，在首次量到标签宽度时把滑块落位。
     *
     * 标签是 wrap_content、滑块宽度只能运行时量，而量不出来就是「照片」白字压白底
     * （深色档下黑字压黑底），进页面时左上角那个选项看不见（2026-09-21 反馈）。
     * 放在布局回调里而不是 post：本页初始 hidden，只有真正 show() 的那一帧才量得到，
     * post 会晚一帧 → 选中胶囊缺席第一帧。回调里改 LayoutParams 会多跑一次布局
     * （AOSP 只打一条 info 日志），宽度写死在同一帧，观感上才是"进来就选好照片"。
     * 常驻不摘：字号档位变化、配置变更重布时按当前标签重新对齐。
     */
    private fun watchModePillGeometry() {
        modePillLayoutListener?.let { binding.modeToggleSlot.removeOnLayoutChangeListener(it) }
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            layoutModeIndicator(false)
        }
        modePillLayoutListener = listener
        binding.modeToggleSlot.addOnLayoutChangeListener(listener)
    }

    private var modePillLayoutListener: View.OnLayoutChangeListener? = null

    private fun setVideoMode(video: Boolean, animated: Boolean = true) {
        videoMode = video
        renderModeToggle(animated)
        binding.tvRemoteStatus.text = shootingStatus(viewModel.shootingState.value)
        if (video) {
            // 视频模式无对应“视频场景”PTP 能力，隐藏该按钮避免空操作；
            // 右侧下拉箭头与主体同属分体按钮，一并隐藏（2026-09-07 反馈）
            binding.btnModeAction.visibility = View.GONE
            binding.btnModeActionArrow.visibility = View.GONE
        } else {
            binding.btnModeAction.visibility = View.VISIBLE
            binding.btnModeActionArrow.visibility = View.VISIBLE
            renderActionModeLabel()
        }
        renderShutterState()
    }

    private fun shootingStatus(state: ShootingState): String = when (state) {
        ShootingState.IDLE -> if (videoMode) "视频就绪" else "拍摄就绪"
        ShootingState.CAPTURING -> "拍摄中"
        ShootingState.TIMER_COUNTDOWN -> "倒计时"
        ShootingState.INTERVAL_SHOOTING -> "间隔拍摄中"
        ShootingState.BULB_EXPOSING -> "B门曝光中"
        ShootingState.VIDEO_PREPARING -> "正在启动监看…"
        ShootingState.VIDEO_RECORDING -> "录制中"
    }

    private fun renderShutterState() {
        val state = viewModel.shootingState.value
        val label = when (state) {
            ShootingState.BULB_EXPOSING -> getString(R.string.remote_capture_end_bulb)
            ShootingState.VIDEO_RECORDING -> getString(R.string.remote_capture_stop_recording)
            ShootingState.VIDEO_PREPARING -> getString(R.string.remote_capture_preparing_recording)
            else -> getString(if (videoMode) R.string.remote_capture_start_recording else R.string.remote_capture_take_photo)
        }
        binding.btnShutter.contentDescription = label
        ViewCompat.setStateDescription(binding.btnShutter, shootingStatus(state))
        ControlStates.setEnabled(binding.btnShutter,
            state != ShootingState.CAPTURING && state != ShootingState.VIDEO_PREPARING)
        val modeEnabled = state == ShootingState.IDLE
        ControlStates.setEnabled(binding.btnModePhoto, modeEnabled)
        ControlStates.setEnabled(binding.btnModeVideo, modeEnabled)
        val icon = when (state) {
            ShootingState.VIDEO_RECORDING, ShootingState.BULB_EXPOSING -> R.drawable.ic_lv_stop
            else -> if (videoMode) R.drawable.ic_record_dot else R.drawable.ic_shutter_white
        }
        binding.ivShutterIcon.setImageResource(icon)
        binding.ivShutterIcon.setColorFilter(resources.getColor(R.color.on_primary, null))
    }

    // ---------------- 状态订阅 ----------------

    private fun observe() {
        // 监看帧渲染：跳过 Nikon 头部定位 SOI、解码、降采样，全部交给解码器。
        // 与全屏页同一条渲染链（B1 必须两页同改同验），这里只做投递。
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    liveViewViewModel.cameraAfArea.collect { area ->
                        if (!isHidden && area != null) showCameraAfIndicator(area)
                    }
                }
                launch {
                    liveViewViewModel.latestFrame.collect { frame ->
                        if (!isHidden) frameDecoder?.submit(frame.data)
                    }
                }
            }
        }

        frameDecoder = LvFrameDecoder(viewLifecycleOwner.lifecycleScope) { bitmap ->
            val b = _binding ?: return@LvFrameDecoder
            if (isHidden || !viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                return@LvFrameDecoder
            }
            val previous = (b.ivLiveView.drawable as? BitmapDrawable)?.bitmap
            val geometryChanged = previous == null ||
                previous.width != bitmap.width || previous.height != bitmap.height
            b.ivLiveView.setImageBitmap(bitmap)
            if (geometryChanged) {
                b.root.requestLayout()
                updatePreviewOverlays()
            }
            // 优化项 4：直方图与取景画面同一帧刷新，不存在时延差。
            // 开关关闭时整段跳过——降采样统计本身也不跑，零额外开销。
            if (settings.histogramEnabled) b.viewHistogram.setFrame(bitmap)
        }
        frameDecoder?.start()
        binding.ivLiveView.post { updateDecodeTargetSize() }

        viewLifecycleOwner.lifecycleScope.launch {
            liveViewViewModel.liveViewState.collect { state ->
                binding.btnStartLv.visibility =
                    if (state == LiveViewState.RUNNING) View.GONE else View.VISIBLE
                binding.btnStartLv.text =
                    when (state) {
                        LiveViewState.ERROR -> "重试监看"
                        LiveViewState.STARTING -> "正在启动…"
                        else -> "开始监看"
                    }
                ControlStates.setEnabled(binding.btnStartLv, state != LiveViewState.STARTING)
                binding.ivLiveView.isFocusable = state == LiveViewState.RUNNING
                binding.ivLiveView.isClickable = state == LiveViewState.RUNNING
                binding.tvLvConn.text = when (state) {
                    LiveViewState.RUNNING -> "监看中"
                    LiveViewState.STARTING -> "启动中"
                    LiveViewState.ERROR -> "监看异常"
                    else -> "未监看"
                }
                // 优化项 4/修复：监看启停/进出全屏不自动改变直方图状态——
                // 开关只由用户点击改变，停止期间保留最后一帧的分布，恢复监看后自然续上
            }
        }

        // Fix 真机反馈: 监看启动失败时必须把原因显示出来，而不是无反馈
        viewLifecycleOwner.lifecycleScope.launch {
            liveViewViewModel.errorMessage.collect { msg ->
                if (!msg.isNullOrBlank()) {
                    binding.tvRemoteStatus.text = msg
                }
            }
        }

        // 拍摄动作结果提示（录像失败原因等）：旧版静默失败表现为「按了没反应」。
        // 视T5：失败类消息走内联状态条（留在页面上、点一下收起），不再只靠
        // 转瞬即逝的 Toast；普通提示仍走 NlFeedback。
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.shootingMessage.collect { msg ->
                if (!msg.isNullOrBlank()) {
                    if (msg.contains("失败") || msg.contains("错误") || msg.contains("无法")) {
                        binding.stateRemote.apply {
                            bind(title = msg, icon = "!", actionText = "知道了") { hide() }
                            show()
                        }
                    } else {
                        NlFeedback.show(requireContext(), msg, long = true)
                    }
                    viewModel.consumeMessage()
                }
            }
        }

        // 顶部悬浮信息：电量 / 剩余可拍
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.batteryLevel.collect { lv ->
                val show = lv >= 0
                binding.ivLvBattery.visibility = if (show) View.VISIBLE else View.GONE
                binding.tvLvBattery.visibility = if (show) View.VISIBLE else View.GONE
                if (show) {
                    binding.tvLvBattery.text = "$lv%"
                    binding.tvLvBattery.contentDescription = "相机电量百分之$lv"
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.remainingShots.collect { n ->
                val show = n >= 0
                binding.ivLvShots.visibility = if (show) View.VISIBLE else View.GONE
                binding.tvLvShots.visibility = if (show) View.VISIBLE else View.GONE
                if (show) {
                    binding.tvLvShots.text = "$n 张"
                    binding.tvLvShots.contentDescription = "剩余可拍$n 张"
                }
            }
        }

        // 拍摄状态 / 计数
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.shootingState.collect { state ->
                binding.tvRemoteStatus.accessibilityLiveRegion =
                    if (state == ShootingState.BULB_EXPOSING || state == ShootingState.TIMER_COUNTDOWN) {
                        View.ACCESSIBILITY_LIVE_REGION_NONE
                    } else View.ACCESSIBILITY_LIVE_REGION_POLITE
                binding.tvRemoteStatus.text = shootingStatus(state)
                // PRD D3：B 门曝光中禁用参数控件与其它拍摄入口，快门按钮转为「结束曝光」
                val bulbBusy = state == ShootingState.BULB_EXPOSING
                applyBulbLock(bulbBusy)
                renderShutterState()
                val nowRecording = state == ShootingState.VIDEO_RECORDING
                if (nowRecording != recording) {
                    recording = nowRecording
                    if (nowRecording) startRecordTimer() else stopRecordTimer()
                }
            }
        }

        // B 门曝光计时（模块 3）：定时模式显示剩余时长（可提前收门），手动模式显示已用时长
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.bulbExposureTime.collect { ms ->
                if (viewModel.shootingState.value == ShootingState.BULB_EXPOSING) {
                    binding.tvRemoteStatus.text = when (val duration = viewModel.bulbDurationMs.value) {
                        null -> "B门曝光中 · 已用 ${formatClock(ms)}"
                        else -> "B门曝光中 · 剩余 ${formatClock((duration - ms).coerceAtLeast(0))}（可提前收门）"
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.shotCount.collect { n -> binding.tvShotCount.text = "已拍 $n 张" }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.timerCountdown.collect { sec ->
                if (sec > 0) binding.tvRemoteStatus.text = "倒计时 $sec s"
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.intervalProgress.collect { p ->
                if (p.totalShots > 0 && p.completedShots < p.totalShots) {
                    binding.tvRemoteStatus.text =
                        if (p.failedShots > 0) "间隔 ${p.completedShots}/${p.totalShots}（失败 ${p.failedShots}）"
                        else "间隔 ${p.completedShots}/${p.totalShots}"
                }
            }
        }

        // 连接状态联动「模式」入口可用性（USB / AP / WiFi PTP 任一通道变化都重新评估）
        viewLifecycleOwner.lifecycleScope.launch {
            connectionManager.connectionState.collect { updateModeCellState() }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            usbPtpManager.usbState.collect { updateModeCellState() }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            apConnection.state.collect { updateModeCellState() }
        }

    }

    /** PRD D3：B 门曝光中禁用参数滚轮入口与其它拍摄动作（半透明 + 点击无效） */
    private fun applyBulbLock(busy: Boolean) {
        bulbBusy = busy
        paramCellContainers.forEach { cell ->
            ControlStates.setEnabled(cell, !busy)
        }
        val state = viewModel.shootingState.value
        val videoBusy = state == ShootingState.VIDEO_PREPARING || state == ShootingState.VIDEO_RECORDING
        listOf(binding.btnTimer, binding.btnModeAction, binding.btnModeActionArrow, binding.chipDisplayMode)
            .forEach { view ->
                ControlStates.setEnabled(view, !busy && !videoBusy)
            }
        // B 门锁定变化影响「模式」入口可用性（连接/切换态不变，仅叠加 busy）
        updateModeCellState()
        if (!busy && _binding != null) {
            renderActionModeLabel()
        }
    }

    private fun startRecordTimer() {
        recordTimerJob?.cancel()
        binding.layoutRecordBadge.visibility = View.VISIBLE
        if (recordingStartedAt == 0L) recordingStartedAt = SystemClock.elapsedRealtime()
        recordTimerJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                val sec = ((SystemClock.elapsedRealtime() - recordingStartedAt) / 1000).toInt()
                binding.tvRecordTime.text =
                    String.format("%02d:%02d", sec / 60, sec % 60)
                delay(500)
            }
        }
    }

    private fun stopRecordTimer() {
        recordTimerJob?.cancel()
        recordTimerJob = null
        recordingStartedAt = 0L
        binding.layoutRecordBadge.visibility = View.GONE
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    /** mm:ss 时钟格式（B 门剩余/已用时长） */
    private fun formatClock(ms: Long): String {
        val sec = ms / 1000
        return String.format("%02d:%02d", sec / 60, sec % 60)
    }

    private companion object {
        const val STATE_VIDEO_MODE = "remote_video_mode"
        const val STATE_RECORDING_STARTED_AT = "remote_recording_started_at"
        const val STATE_GRID_ENABLED = "remote_grid_enabled"
    }
}

/** 仅供拍摄页使用。扣除导航 padding 后测量，分屏、侧栏和横竖屏共用同一布局。 */
class RemoteCaptureLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val height = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
        val density = resources.displayMetrics.density
        val gap = (8 * density).toInt()
        val largeText = GlassTokens.largeFont(context)
        val sideBySide = width >= (if (largeText) 640 else 600) * density ||
            (width >= 400 * density && width > height * 1.15f)
        orientation = if (sideBySide) HORIZONTAL else VERTICAL

        val live = findViewById<FrameLayout>(R.id.liveContainer)
        val panel = findViewById<LinearLayout>(R.id.controlsPanel)
        val image = findViewById<android.widget.ImageView>(R.id.ivLiveView)
        val histogram = findViewById<View>(R.id.viewHistogram)
        val reserve = if (histogram.visibility == VISIBLE) {
            resources.getDimensionPixelSize(R.dimen.remote_lv_hist_reserve)
        } else 0
        val imageParams = image.layoutParams as FrameLayout.LayoutParams
        if (imageParams.bottomMargin != reserve) {
            imageParams.bottomMargin = reserve
            image.layoutParams = imageParams
        }

        val panelWidth = if (sideBySide) {
            minOf(((if (largeText) 288 else 256) * density).toInt(), width / 2)
        } else width
        val liveWidth = if (sideBySide) (width - panelWidth - gap).coerceAtLeast(0) else width
        val picture = image.drawable
        val aspect = if (picture != null && picture.intrinsicWidth > 0 && picture.intrinsicHeight > 0) {
            picture.intrinsicWidth.toFloat() / picture.intrinsicHeight
        } else 1.5f
        // 紧凑高度先保留快门和至少一段可滚动控制，取景区承担缩小。
        val liveHeight = if (sideBySide) minOf(height, (liveWidth / aspect).toInt() + reserve) else {
            minOf(
                (width / aspect).toInt() + reserve,
                (height * 0.48f).toInt(),
                (height - (148 * density).toInt() - gap).coerceAtLeast(0)
            )
        }
        val liveParams = live.layoutParams as LayoutParams
        liveParams.width = liveWidth
        liveParams.height = liveHeight
        liveParams.weight = 0f
        liveParams.gravity = if (sideBySide) Gravity.CENTER_VERTICAL else Gravity.NO_GRAVITY
        val panelParams = panel.layoutParams as LayoutParams
        panelParams.width = panelWidth
        panelParams.height = if (sideBySide) height else (height - liveHeight - gap).coerceAtLeast(0)
        panelParams.weight = 0f
        panelParams.marginStart = if (sideBySide) gap else 0
        panelParams.topMargin = if (sideBySide) 0 else gap
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
