package com.nikonlink.app.camera.gallery

import com.nikonlink.app.camera.share.ShareActivity
import com.nikonlink.app.camera.share.ShareDraft
import com.nikonlink.app.camera.share.ShareDraftStore
import com.nikonlink.app.shared.ui.Motion
import com.nikonlink.app.shared.ui.NlFeedback
import com.nikonlink.app.shared.ui.pressEffect
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.updateLayoutParams
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.nikonlink.app.shared.ui.glass.DepthLift
import com.nikonlink.app.shared.ui.glass.DockInset
import com.nikonlink.app.shared.ui.glass.GlassCoordinator
import com.nikonlink.app.shared.ui.glass.GlassInsetAware
import com.nikonlink.app.shared.ui.glass.GlassMotion
import com.nikonlink.app.shared.ui.glass.GlassRegistry
import com.nikonlink.app.shared.ui.glass.GlassTokens
import com.nikonlink.app.shared.ui.glass.GlassTopBar
import com.nikonlink.app.shared.ui.glass.NlGlass
import com.nikonlink.app.shared.ui.glass.UiFlags
import com.nikonlink.app.shared.ui.glass.applyGlass
import com.nikonlink.app.shared.ui.glass.renderChipBackground
import com.nikonlink.app.MainActivity
import com.nikonlink.app.R
import com.nikonlink.app.databinding.FragmentTransferBinding
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

/**
 * Tab2 相机相册（黑白极简）
 * 分类标签 + 自适应网格实时预览 + 长按多选 + 底部悬浮操作栏 + 全屏预览
 */
@AndroidEntryPoint
class TransferFragment : Fragment(), GlassInsetAware {

    private var _binding: FragmentTransferBinding? = null
    private val binding get() = _binding!!

    /**
     * dock 悬浮时叠加的底部内衬：列表用 padding（配 clipToPadding=false，
     * 照片能滚到玻璃底下 → 看得到真透景），贴底的分段标签行用 margin 抬起来。
     */
    private var dockInsetGrid: DockInset? = null
    private var dockInsetFooter: DockInset? = null
    private val viewModel: TransferViewModel by viewModels()

    @Inject
    lateinit var thumbnailCache: ThumbnailCache

    @Inject
    lateinit var shareDraftStore: ShareDraftStore

    private lateinit var adapter: PhotoGridAdapter
    private val chipViews = mutableMapOf<PhotoFilter, TextView>()
    private var chipNotDownloaded: TextView? = null
    private var multiSelectMode = false

    /** 进入「已标记」前的常规相册；返回键离开标记栏时回到原处，而不是一律回相机相册 */
    private var albumBeforeMarked = AlbumSource.CAMERA

    /**
     * 返回键先由 MainActivity 的返回链路询问本页（见 MainActivity.handleTabBackPress）。
     *
     * 为什么不各自注册 OnBackPressedCallback：真机复现证明返回键会被排在后面的
     * 「再按一次退出」回调抢走——回调顺序取决于注册时机，而本页是常驻 Tab，
     * 时机在不同启动路径下并不稳定。改成主页面显式询问当前页，天然与顺序无关。
     *
     * @return true 表示已消费（退出了多选/离开已标记栏），false 交回主页面继续处理
     */
    fun handleBackPress(): Boolean {
        if (!multiSelectMode || isHidden) return false
        if (viewModel.activeAlbum.value == AlbumSource.MARKED) {
            // 「已标记」本身就是常驻多选工作台：返回的语义是先离开这个视图，
            // 回到进入前的相册；source collector 会同步退出多选。
            viewModel.setAlbum(albumBeforeMarked)
        }
        setMultiSelectMode(false)
        return true
    }

    /** 队列全部完成后延时收起入口的任务 */
    private var queuePillHideJob: Job? = null

    /** 模块 4.4：长按滑动多选控制器（未激活时事件完全透传） */
    private var dragSelect: DragSelectController? = null

    /** 悬浮操作坞的背景纹理源（= 照片网格）。fling 期间要暂停采集，见 setupGrid 的滚动监听 */
    private var glassBackdrop: GlassCoordinator? = null

    /** 顶栏玻璃随滚动浮现 */
    private var topBarFx: GlassTopBar? = null

    /** 模块 4.3：用户主动刷新后，数据合并完成时强制回列表顶部 */
    private var pendingScrollToTop = false

    // ---- 滚动期渲染让路 ----
    // 快速上下滑时唯一必须每帧做的是 RecyclerView 自己的滚动；缩略图到达、DiffUtil、
    // 玻璃采集都属于"可以晚 100ms 再做"的活。这里把三类工作统一收纳到滚动停止后再做。

    /** 当前网格滚动状态。ON_IDLE 之外一律不重绑、不提交、不采集 */
    private var gridScrollState = RecyclerView.SCROLL_STATE_IDLE
    private val isGridScrolling: Boolean
        get() = gridScrollState != RecyclerView.SCROLL_STATE_IDLE

    /** 滚动期间到达的缩略图 handle，停止后按单项 payload 刷新 */
    private val pendingThumbHandles = LinkedHashSet<Int>()
    private var thumbFlushPosted = false

    /** 滚动期间被推迟的列表提交（标记/已下载等后台状态变化） */
    private var pendingDeferredSubmit = false

    /** 视S2：骨架屏 alpha 脉冲（加载期循环，收尾时取消） */
    private var skeletonPulse: android.animation.ObjectAnimator? = null

    /** 视S2：骨架屏呼吸动画——0.45↔1.0 alpha，Motion.SLOW 一拍，与玻璃曲线同族 */
    private fun startSkeletonPulse() {
        if (!UiFlags.motionEnabled(requireContext())) return
        if (skeletonPulse?.isRunning == true) return
        val view = binding.skeletonGrid
        skeletonPulse = android.animation.ObjectAnimator
            .ofFloat(view, View.ALPHA, 0.45f, 1f).apply {
                duration = Motion.SLOW
                repeatMode = android.animation.ObjectAnimator.REVERSE
                repeatCount = android.animation.ObjectAnimator.INFINITE
                interpolator = android.view.animation.PathInterpolator(0.2f, 0.9f, 0.2f, 1f)
                start()
            }
    }

    private fun stopSkeletonPulse() {
        skeletonPulse?.cancel()
        skeletonPulse = null
        if (_binding != null) binding.skeletonGrid.alpha = 1f
    }

    /**
     * 需求 3：关闭「不重复下载已下载照片」后要回到原来的位置。
     * 记的是**照片 handle**（不是 adapter 位置）—— 恢复后列表长度变了，位置会失效，
     * 而 handle 稳定；找不到时退化为回顶部。
     */
    private var pendingRestoreAnchorHandle: Int? = null

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            viewModel.setAlbum(AlbumSource.LOCAL)
        } else {
            viewModel.showMessage("未授予照片访问权限，无法显示本地照片")
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentTransferBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // 多选悬浮操作坞 + 分段标签行：真玻璃，backdrop = 身后的照片网格。
        // 这是本 App 里"背后有可透之物"最典型的一处（PRD §5.1），
        // 所以它拿实时模糊；设备页那种纯白底上的卡片刻意不给。
        // 纹理源用 MainActivity 的内容列而不是本网格：dock 就在标签行正下方，
        // 两面玻璃各采一张会糊出两个瞬间，接缝一眼就看出来了。
        glassBackdrop = (activity as? MainActivity)?.dockBackdrop
        dockInsetGrid = DockInset(binding.gridPhotos)
        dockInsetFooter = DockInset(binding.albumFooter)
        // 相册操作区按实际宽高重排，标签尺寸随字体增长。
        setupAdaptiveChrome()
        restyleGlass()
        UiFlags.observe(this) { restyleGlass() }
        super.onViewCreated(view, savedInstanceState)
        setupGrid()
        setupChips()
        setupAlbumTabs()
        setupPullRefresh()
        setupActions()
        savedInstanceState?.getString(STATE_ALBUM_BEFORE_MARKED)?.let { name ->
            albumBeforeMarked = AlbumSource.entries.firstOrNull { it.name == name } ?: AlbumSource.CAMERA
        }
        if (multiSelectMode || savedInstanceState?.getBoolean(STATE_MULTI_SELECT) == true) {
            setMultiSelectMode(true)
        }
        observe()
        observeDownloadStats()
        consumeDeepLink()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_MULTI_SELECT, multiSelectMode)
        outState.putString(STATE_ALBUM_BEFORE_MARKED, albumBeforeMarked.name)
        super.onSaveInstanceState(outState)
    }

    /**
     * F5 深链：传输完成通知的「查看」跳到相册页本地照片源。
     * extra 由 MainActivity 的 open_tab 路由带入，消费后立即移除，
     * 避免之后重建 Fragment（切 Tab 回来/旋转）时重复触发。
     */
    private fun consumeDeepLink() {
        val activity = activity ?: return
        val intent = activity.intent ?: return
        if (!intent.getBooleanExtra(TransferManager.EXTRA_OPEN_GALLERY_LOCAL, false)) return
        intent.removeExtra(TransferManager.EXTRA_OPEN_GALLERY_LOCAL)
        if (hasMediaPermission()) {
            viewModel.setAlbum(AlbumSource.LOCAL)
        } else {
            requestMediaPermission()
        }
    }

    private val largeAlbumText: Boolean
        get() = GlassTokens.largeFont(requireContext())

    private val compactHeight: Boolean
        get() = binding.albumFooter.orientation == LinearLayout.HORIZONTAL

    private val albumTouchTarget: Int
        get() = resources.getDimensionPixelSize(
            if (largeAlbumText) R.dimen.touch_target_primary else R.dimen.touch_target_min
        )

    private fun setupAdaptiveChrome() {
        val target = albumTouchTarget
        listOf(binding.btnRefresh, binding.btnSkipDownloaded).forEach {
            it.layoutParams = it.layoutParams.apply {
                width = target
                height = target
            }
            it.isFocusable = true
        }
        listOf(
            binding.btnSort, binding.btnMultiSelect, binding.btnQueue,
            binding.btnMark, binding.btnSelectAll, binding.btnShare,
            binding.btnDelete, binding.btnDownload
        ).forEach {
            it.minHeight = target
            it.minWidth = target
            it.gravity = Gravity.CENTER
            it.setPaddingRelative(it.paddingStart, dp(8), it.paddingEnd, dp(8))
            it.isFocusable = true
            ViewCompat.setAccessibilityDelegate(it, object : androidx.core.view.AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            })
        }
        binding.topBar.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) updateTopBarLayout()
        }
        setupCompactAlbum()
        binding.albumTabsScroll.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) updateAlbumTabWidths()
        }
        binding.albumTabs.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) {
                renderAlbumTabs(viewModel.activeAlbum.value)
            }
        }
        binding.albumFooter.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) applyDockSpace()
        }
    }

    /** 矮窗口只保留上下两行。复用原来的筛选、队列和进度控件，切换布局时保留所有操作状态。 */
    private fun setupCompactAlbum() {
        val extras = listOf(binding.btnQueue, binding.chipRow, binding.tvDownloadStats)
        val originalParams = extras.associateWith { it.layoutParams }
        binding.root.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            if (_binding == null) return@addOnLayoutChangeListener
            val height = bottom - top - ((activity as? MainActivity)?.dockSpace() ?: 0)
            val compact = height < dp(if (largeAlbumText) 500 else 440)
            if (height <= 0 || compact == compactHeight) return@addOnLayoutChangeListener

            binding.albumFooter.orientation = if (compact) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            listOf(binding.bottomBar, binding.albumTabRow).forEach { section ->
                section.updateLayoutParams<LinearLayout.LayoutParams> {
                    width = if (compact) 0 else ViewGroup.LayoutParams.MATCH_PARENT
                    weight = if (compact) 1f else 0f
                    bottomMargin = if (!compact && section == binding.bottomBar) dp(12) else 0
                }
            }
            binding.chipScroll.visibility = if (compact) View.GONE else View.VISIBLE
            extras.forEach { (it.parent as ViewGroup).removeView(it) }
            if (compact) {
                extras.forEach { control ->
                    val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
                    binding.albumTopActions.addView(control, LinearLayout.LayoutParams(wrap, wrap).apply {
                        marginStart = dp(12)
                    })
                }
            } else {
                binding.albumFooter.addView(binding.btnQueue, 0, originalParams.getValue(binding.btnQueue))
                binding.chipScroll.addView(binding.chipRow, originalParams.getValue(binding.chipRow))
                binding.root.addView(binding.tvDownloadStats, originalParams.getValue(binding.tvDownloadStats))
            }
            binding.swipeRefresh.updateLayoutParams<ConstraintLayout.LayoutParams> {
                topToBottom = if (compact) R.id.topDivider else R.id.tvDownloadStats
            }
            updateTopBarLayout()
            applyDockSpace()
        }
    }

    private fun updateTopBarLayout() {
        if (_binding == null) return
        val bar = binding.topBar
        val available = bar.width - bar.paddingLeft - bar.paddingRight
        if (available <= 0) return
        binding.albumTopActions.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val titleWidth = binding.tvTitle.paint.measureText(binding.tvTitle.text.toString()).toInt() + dp(16)
        val oneRow = compactHeight || titleWidth + binding.albumTopActions.measuredWidth <= available
        val orientation = if (oneRow) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val titleParams = binding.tvTitle.layoutParams as LinearLayout.LayoutParams
        val actionParams = binding.albumTopActionsScroll.layoutParams as LinearLayout.LayoutParams
        val titleWidthTarget = when {
            !oneRow -> ViewGroup.LayoutParams.MATCH_PARENT
            compactHeight -> minOf(titleWidth, available / 3)
            else -> 0
        }
        val titleWeight = if (oneRow && !compactHeight) 1f else 0f
        val actionWidth = when {
            !oneRow -> ViewGroup.LayoutParams.MATCH_PARENT
            compactHeight -> 0
            else -> ViewGroup.LayoutParams.WRAP_CONTENT
        }
        if (bar.orientation == orientation && titleParams.width == titleWidthTarget &&
            titleParams.weight == titleWeight && actionParams.width == actionWidth) return
        bar.orientation = orientation
        binding.tvTitle.maxLines = if (oneRow) 1 else 2
        titleParams.width = titleWidthTarget
        titleParams.weight = titleWeight
        actionParams.width = actionWidth
        actionParams.weight = if (oneRow && compactHeight) 1f else 0f
        binding.tvTitle.layoutParams = titleParams
        binding.albumTopActionsScroll.layoutParams = actionParams
    }

    private fun updateAlbumTabWidths() {
        if (_binding == null) return
        val tabs = listOf(binding.tabCameraPhotos, binding.tabMarkedPhotos, binding.tabLocalPhotos)
        val available = binding.albumTabsScroll.width - binding.albumTabPill.paddingLeft -
            binding.albumTabPill.paddingRight
        if (available <= 0) return
        val labelWidth = tabs.maxOf {
            kotlin.math.ceil(it.paint.measureText(it.text.toString()).toDouble()).toInt() +
                it.paddingLeft + it.paddingRight
        }
        val width = maxOf(available / tabs.size, labelWidth, albumTouchTarget)
        tabs.forEach { tab ->
            tab.minHeight = albumTouchTarget
            tab.isFocusable = true
            if (tab.layoutParams.width != width) {
                tab.layoutParams = tab.layoutParams.apply { this.width = width }
            }
        }
        binding.albumTabs.post {
            if (_binding != null) renderAlbumTabs(viewModel.activeAlbum.value)
        }
    }

    private fun updateGridColumns() {
        if (_binding == null) return
        val grid = binding.gridPhotos
        val layoutManager = grid.layoutManager as? GridLayoutManager ?: return
        val available = grid.width - grid.paddingLeft - grid.paddingRight
        if (available <= 0) return
        val minCell = resources.getDimensionPixelSize(
            if (largeAlbumText) R.dimen.album_cell_large else R.dimen.album_cell_min
        )
        val textGrowth = (resources.configuration.fontScale / GlassTokens.LARGE_FONT_SCALE).coerceAtLeast(1f)
        val columns = (available / (minCell * textGrowth).toInt()).coerceAtLeast(1)
        val cellEdge = (available / columns - dp(4)).coerceAtLeast(1)
        for (rowIndex in 0 until binding.skeletonGrid.childCount) {
            val row = binding.skeletonGrid.getChildAt(rowIndex) as LinearLayout
            if (row.childCount != columns) {
                row.removeAllViews()
                repeat(columns) {
                    row.addView(View(requireContext()).apply { setBackgroundResource(R.drawable.bg_skeleton) })
                }
            }
            for (column in 0 until row.childCount) {
                row.getChildAt(column).layoutParams = LinearLayout.LayoutParams(0, cellEdge, 1f).apply {
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
            }
        }
        if (layoutManager.spanCount == columns) return
        dragSelect?.cancel()
        val first = layoutManager.findFirstVisibleItemPosition()
        val offset = layoutManager.findViewByPosition(first)?.top?.minus(grid.paddingTop) ?: 0
        layoutManager.spanCount = columns
        layoutManager.initialPrefetchItemCount = columns * PREFETCH_ROWS
        grid.invalidateItemDecorations()
        if (first != RecyclerView.NO_POSITION) layoutManager.scrollToPositionWithOffset(first, offset)
        grid.post { if (_binding != null) requestVisibleThumbnails() }
    }

    private fun setupGrid() {
        adapter = PhotoGridAdapter(
            cache = thumbnailCache,
            onItemClick = { file, position ->
                if (multiSelectMode) {
                    viewModel.toggleSelection(file.handle)
                } else if (viewModel.activeAlbum.value == AlbumSource.LOCAL) {
                    openLocalFile(file)
                } else {
                    // 进入全屏预览页（右推入转场，由主题 windowAnimationStyle 提供）。
                    // 传**整组列表 + 起始位置**，预览页才能左右滑动切换上一张/下一张。
                    // 注意不能用回调里的 position——它是含日期分组标题行的 adapter 位置，
                    // 与 uiPhotos 的索引不是一回事；按 handle 反查才是可靠位置。
                    val list = viewModel.uiPhotos.value
                    val startPos = list.indexOfFirst { it.handle == file.handle }.coerceAtLeast(0)
                    PreviewActivity.start(requireContext(), list, startPos, viewModel::pairedFileOf)
                }
            },
            onItemLongClick = { file, position ->
                // 模块 4.4：长按进入多选并选中起点，随后不抬手滑动即进入拖动多选
                if (!multiSelectMode) setMultiSelectMode(true)
                viewModel.setSelectionRange(listOf(file.handle), true)
                dragSelect?.onDragStart(position)
            },
            onRequestThumb = { file -> viewModel.requestThumbnail(file.handle) },
            // 日期分组标题行的「全选 / 取消全选」：
            // 非多选态先进入多选模式（让底栏与对勾一并出现），再整组切换选中
            onToggleGroupSelection = { handles ->
                if (!multiSelectMode) setMultiSelectMode(true)
                viewModel.toggleGroupSelection(handles)
            }
        )
        adapter.stateRestorationPolicy = RecyclerView.Adapter.StateRestorationPolicy.PREVENT_WHEN_EMPTY
        binding.gridPhotos.layoutManager = GridLayoutManager(requireContext(), 3).apply {
            // 日期标题行占满整行，照片格子各占 1 列
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (adapter.isHeaderAt(position)) spanCount else 1
            }
            initialPrefetchItemCount = 9
        }
        binding.gridPhotos.adapter = adapter
        binding.gridPhotos.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) updateGridColumns()
        }
        binding.gridPhotos.post { if (_binding != null) updateGridColumns() }
        // 外层尺寸不随内容变化（match_parent），固定尺寸可省掉每次 notify 后的 requestLayout。
        binding.gridPhotos.setHasFixedSize(true)
        // 屏幕外多留几屏已绑定 ViewHolder：来回快滑时命中缓存，少了重新 bind 的文本/监听/图片set。
        binding.gridPhotos.setItemViewCacheSize(12)
        adapter.configureRecycledViewPool(binding.gridPhotos.recycledViewPool)
        // 快速滑动保护：滚动期间关掉格子动画、暂停缩略图请求、暂停玻璃背景采集；
        // 停止后统一补请求、补刷新、补采集。见 PhotoGridAdapter.fastScrolling 说明。
        binding.gridPhotos.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                topBarFx?.onScroll(rv.computeVerticalScrollOffset())
                // 只累计纹理采样窗口的位移（一次加法），不触发任何采集/模糊/布局
                glassBackdrop?.onScroll(dy)
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                gridScrollState = newState
                val fast = newState != RecyclerView.SCROLL_STATE_IDLE
                adapter.setFastScrolling(fast)
                // 高清升级通道同步挂起/放行：滑动中不发起 0x90C4（数百 KB/张），
                // 停止后队列统一放行（见 TransferViewModel.upgradeThumbnailToHd）
                viewModel.setFastScrolling(fast)
                // 滚动态冻结玻璃采集：整树软件绘制 + 三趟模糊不再挤进滚动帧
                glassBackdrop?.setScrolling(fast)
                // 数量可观的 indeterminate ProgressBar 在快速滑动时没有阅读价值，
                // 却会各自 60fps 重绘；先藏起来，停稳后由可见范围刷新按需恢复
                if (fast) hideVisibleThumbSpinners()
                if (!fast) onGridSettled()
            }
        })
        // 局部刷新（勾选/缩略图）用 payload 自己更新视图，不需要 RecyclerView 再做
        // 一次 change 动画；保留 add/remove 动画用于筛选与排序。
        (binding.gridPhotos.itemAnimator as? SimpleItemAnimator)?.apply {
            supportsChangeAnimations = false
            changeDuration = 0L
        }
        // 模块 4.4：滑动多选事件接管（未激活时完全透传，不影响滚动/点击）
        dragSelect = DragSelectController(
            recyclerView = binding.gridPhotos,
            itemAt = { position -> adapter.itemAt(position) },
            onRange = { handles, select -> viewModel.setSelectionRange(handles, select) }
        )
        binding.gridPhotos.addOnItemTouchListener(dragSelect!!)
    }

    /**
     * 滚动停止后为当前可见范围补发缩略图请求。
     *
     * 快速滑动期间适配器暂停了 `onRequestThumb`（避免给 PTP 通道灌入大量
     * 马上就滚出视野的请求），停下时这里把视口内仍未加载的格子补齐；
     * 上下各多取两行做预热，减少再次滑动时出现的白块。
     *
     * 尾部预取：距列表尾部不足一个预取窗口时，把预热窗口之后的下一屏
     * （当前列数 × [PREFETCH_ROWS] 行）一并提前拉好，翻到底前格子已是现成位图。
     * 只向下预取：相册默认按拍摄时间倒序（新照片在前），向下翻是主导浏览方向。
     *
     * 整个范围（含预取段）同步交给 VM（[TransferViewModel.notifyVisibleThumbWindow]）：
     * 仍排在并发队列里、却已滚出窗口的旧请求会在拿到名额时让位，实现「可见项优先」。
     * 预取段必须也在窗口内，否则刚发出的预取请求自己就会被让位检查拦下。
     */
    private fun requestVisibleThumbnails() {
        if (_binding == null) return
        val lm = binding.gridPhotos.layoutManager as? GridLayoutManager ?: return
        val preload = lm.spanCount * PRELOAD_ROWS
        val prefetch = lm.spanCount * PREFETCH_ROWS
        val first = (lm.findFirstVisibleItemPosition() - preload).coerceAtLeast(0)
        val last = (lm.findLastVisibleItemPosition() + preload)
            .coerceAtMost(adapter.itemCount - 1)
        if (last < first) return
        val count = adapter.itemCount
        // 接近尾部（余量不足一屏）时把请求与窗口都延到预取段；中途停留维持原窗口，
        // 不为看不见的照片烧串行 PTP 带宽
        val end = if (last + prefetch >= count - 1) {
            (last + prefetch).coerceAtMost(count - 1)
        } else {
            last
        }
        val window = ArrayList<Int>(end - first + 1)
        for (pos in first..end) {
            val file = adapter.itemAt(pos) ?: continue
            window += file.handle
            if (!thumbnailCache.hasInMemory(file.handle)) {
                viewModel.requestThumbnail(file.handle)
            }
        }
        if (window.isNotEmpty()) viewModel.notifyVisibleThumbWindow(window)
    }

    /**
     * 滚动停止后的统一收口。顺序很重要：
     * ① 先补可能被推迟的列表提交（位置表会重建）；
     * ② 再按新位置补发缩略图请求；
     * ③ 最后按项刷新已到达的缩略图与可见范围的占位态。
     *
     * 这些工作以前分散在五个 Flow 收集器里随时触发，缩略图一张一张到达就会反复
     * 重绑整个可见范围、频繁跑 DiffUtil；现在滚动期间全部挂起，只在停稳后做一次。
     */
    private fun onGridSettled() {
        if (_binding == null) return
        if (pendingDeferredSubmit) {
            pendingDeferredSubmit = false
            syncAdapterNow()
        }
        requestVisibleThumbnails()
        flushPendingThumbUpdates()
        // 只把"滚动中藏起来的占位"就地恢复，不做可见范围 notify：
        // 停止滚动时再让 RecyclerView 重绑一屏，正是最容易在收尾帧掉帧的时机。
        restoreVisibleThumbSpinners()
    }

    /** 滚动中把屏幕上正在转的圈停掉：它们没有阅读价值，却各自 60fps 重绘 */
    private fun hideVisibleThumbSpinners() {
        val rv = binding.gridPhotos
        for (i in 0 until rv.childCount) {
            rv.getChildAt(i).findViewById<View>(R.id.progressThumb)?.visibility = View.GONE
        }
    }

    /** 停稳后只给真正缺图的格子恢复转圈，其余格子一个属性都不动 */
    private fun restoreVisibleThumbSpinners() {
        val rv = binding.gridPhotos
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            val thumb = child.findViewById<android.widget.ImageView>(R.id.ivThumb) ?: continue
            val progress = child.findViewById<View>(R.id.progressThumb) ?: continue
            val missing = thumb.drawable == null
            val want = if (missing) View.VISIBLE else View.GONE
            if (progress.visibility != want) progress.visibility = want
        }
    }

    /** 缩略图到达：滚动中先记账，停稳后按单项 payload 刷新，绝不整段重绑 */
    private fun enqueueThumbUpdate(handle: Int) {
        pendingThumbHandles.add(handle)
        if (isGridScrolling || thumbFlushPosted) return
        thumbFlushPosted = true
        binding.gridPhotos.postOnAnimation {
            thumbFlushPosted = false
            if (_binding == null || isGridScrolling) return@postOnAnimation
            flushPendingThumbUpdates()
        }
    }

    private fun flushPendingThumbUpdates() {
        if (pendingThumbHandles.isEmpty()) return
        pendingThumbHandles.forEach { handle -> adapter.notifyThumbChanged(handle) }
        pendingThumbHandles.clear()
    }

    /** 所有列表状态变化统一走这里；[deferWhileScrolling] 的后台状态在滚动中只置位 */
    private fun syncAdapter(deferWhileScrolling: Boolean) {
        if (deferWhileScrolling && isGridScrolling) {
            pendingDeferredSubmit = true
            return
        }
        pendingDeferredSubmit = false
        syncAdapterNow()
    }

    private fun syncAdapterNow() {
        adapter.submit(
            viewModel.uiPhotos.value,
            viewModel.selectedHandles.value,
            viewModel.thumbnails.value,
            viewModel.markedHandles.value,
            viewModel.downloadedHandles.value,
            groupByDate = shouldGroupByDate()
        )
    }

    /**
     * 是否按日期分组展示。
     *
     * 仅「拍摄时间」排序下生效：时间排序天然按日成块，插标题行不会打乱顺序；
     * 「文件类型」排序下同一天的照片被拆散在 JPG / RAW 各段里，硬分组会出现
     * 重复的日期标题，故保持平铺。「已标记」栏按标记时间排列（与拍摄日期无关），
     * 同样不分组。
     */
    private fun shouldGroupByDate(): Boolean =
        viewModel.activeAlbum.value != AlbumSource.MARKED &&
            viewModel.sort.value.dimension == AlbumSortDimension.CAPTURE_TIME

    private fun openLocalFile(file: CameraFile) {
        val uri = viewModel.localContentUri(file.handle)
        val mime = when (file.format) {
            CameraFileFormat.VIDEO -> "video/*"
            CameraFileFormat.RAW -> "image/x-nikon-nef"
            else -> "image/*"
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching {
            startActivity(Intent.createChooser(intent, "查看本地文件"))
        }.onFailure {
            viewModel.showMessage("没有可打开该文件的应用")
        }
    }

    /** 分类标签：黑底白字胶囊（选中） / 灰底黑字（未选中） */
    private fun setupChips() {
        PhotoFilter.values().forEach { filter ->
            // FR-16：「已保护」是闸门后的新增项。闸门关着时连标签都不生成，
            // 标签行与 v2.3.2 逐位一致；开着时也要等机身报了保护状态才露出来（见 renderProtectChip）。
            if ((filter == PhotoFilter.PROTECTED || filter == PhotoFilter.PROTECTED_ONLY) &&
                !UiFlags.protectSelectEnabled(requireContext())
            ) {
                return@forEach
            }
            val chip = TextView(requireContext()).apply {
                text = filter.label
                setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimensionPixelSize(R.dimen.font_caption).toFloat())
                maxLines = 1
                minHeight = albumTouchTarget
                minWidth = albumTouchTarget
                gravity = Gravity.CENTER
                isFocusable = true
                setPadding(dp(16), dp(7), dp(16), dp(7))
                val lp = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = dp(8)
                layoutParams = lp
                setOnClickListener { viewModel.setPhotoFilter(filter) }
                pressEffect()
            }
            chipViews[filter] = chip
            binding.chipRow.addView(chip)
        }

        // F2：「未下载」开关 chip，与类型筛选可叠加；仅相机相册显示
        val notDownloadedChip = TextView(requireContext()).apply {
            text = "未下载"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimensionPixelSize(R.dimen.font_caption).toFloat())
            maxLines = 1
            minHeight = albumTouchTarget
            minWidth = albumTouchTarget
            gravity = Gravity.CENTER
            isFocusable = true
            setPadding(dp(16), dp(7), dp(16), dp(7))
            val lp = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.marginStart = dp(4)
            layoutParams = lp
            setOnClickListener {
                viewModel.setOnlyNotDownloaded(!viewModel.onlyNotDownloaded.value)
            }
            pressEffect()
        }
        chipNotDownloaded = notDownloadedChip
        binding.chipRow.addView(notDownloadedChip)
    }

    private fun renderChips(current: PhotoFilter) {
        chipViews.forEach { (filter, chip) ->
            val selected = filter == current
            chip.isSelected = selected
            chip.renderChipBackground(selected)
            chip.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (selected) R.color.on_primary else R.color.text_primary
                )
            )
        }
        renderNotDownloadedChip(viewModel.onlyNotDownloaded.value)
    }

    /**
     * FR-16：渲染「已保护」标签。闸门关闭时它根本没被创建（`chipViews` 里没有这一项），
     * 直接返回即可；机身没报保护状态时隐藏，并且把已经选中它的筛选退回「全部」，
     * 不允许出现"列表被筛空了但标签找不到"这种回不去的状态。
     */
    private fun renderProtectChip(chipState: ProtectChip, onCameraAlbum: Boolean) {
        val chip = chipViews[PhotoFilter.PROTECTED] ?: return
        chip.text = chipState.label
        chip.visibility = if (onCameraAlbum && chipState.shown) View.VISIBLE else View.GONE
        if (!chipState.shown && viewModel.photoFilter.value == PhotoFilter.PROTECTED) {
            viewModel.setPhotoFilter(PhotoFilter.ALL)
        }
    }

    /**
     * 「已保护」专用入口：只随相机相册出现。
     *
     * 与「已筛选」不同，这个入口不依赖列表阶段是否已带回保护列——STA 直读下
     * 列表里没有 0xDC03，但用户仍然应该能看到入口；首次点选时由 ViewModel
     * 按需补读，读不到再明确提示并退回「全部」。
     */
    private fun renderProtectedOnlyChip(chipState: ProtectChip, onCameraAlbum: Boolean) {
        val chip = chipViews[PhotoFilter.PROTECTED_ONLY] ?: return
        chip.text = chipState.label
        chip.visibility = if (onCameraAlbum) View.VISIBLE else View.GONE
        if (!onCameraAlbum && viewModel.photoFilter.value == PhotoFilter.PROTECTED_ONLY) {
            viewModel.setPhotoFilter(PhotoFilter.ALL)
        }
    }

    /** F2：「未下载」chip 选中态渲染；仅相机源可见 */
    private fun renderNotDownloadedChip(enabled: Boolean) {
        val chip = chipNotDownloaded ?: return
        chip.visibility =
            if (viewModel.activeAlbum.value == AlbumSource.CAMERA) View.VISIBLE else View.GONE
        chip.isSelected = enabled
        chip.renderChipBackground(enabled)
        chip.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (enabled) R.color.on_primary else R.color.text_primary
            )
        )
        renderSkipDownloadedChip()
    }

    /**
     * 模块 4.2 + 2026-09-08（需求 2）：「不重复下载已下载照片」按钮选中态渲染。
     *
     * 可见性：已标记源（原逻辑）+ **相机照片源**（新增）。本地源仍隐藏——本地页
     * 本身就是已下载集合，没有「跳过已下载」的语义。
     *
     * 选中态按源取自不同开关：已标记 → [TransferViewModel.skipDownloadedInMarks]（默认开），
     * 相机 → [TransferViewModel.onlyNotDownloaded]（默认关，沿用相机页原有逻辑）。
     */
    private fun renderSkipDownloadedChip() {
        val btn = binding.btnSkipDownloaded
        val source = viewModel.activeAlbum.value
        btn.visibility =
            if (source == AlbumSource.MARKED || source == AlbumSource.CAMERA) {
                View.VISIBLE
            } else {
                View.GONE
            }
        val enabled = if (source == AlbumSource.CAMERA) {
            viewModel.onlyNotDownloaded.value
        } else {
            viewModel.skipDownloadedInMarks.value
        }
        binding.topBar.post { if (_binding != null) updateTopBarLayout() }
        btn.isSelected = enabled
        ViewCompat.setStateDescription(btn, getString(
            if (enabled) R.string.album_filter_on else R.string.album_filter_off
        ))
        if (enabled) {
            // 开启过滤：黑底白字图标，一眼看出开关已拨到「跳过」
            btn.background = ContextCompat.getDrawable(requireContext(), R.drawable.bg_chip_selected)
            btn.imageTintList = ContextCompat.getColorStateList(requireContext(), R.color.on_primary)
        } else {
            // 关闭：透明背景 + 黑色图标（与 btnRefresh 一致，保留按压涟漪）
            btn.background = skipBtnBorderlessBg
            btn.imageTintList = ContextCompat.getColorStateList(requireContext(), R.color.text_primary)
        }
    }

    /** 「跳过已下载」关闭态背景：复用系统 borderless 按压涟漪，与 btnRefresh 一致 */
    private val skipBtnBorderlessBg: android.graphics.drawable.Drawable? by lazy {
        val tv = android.util.TypedValue()
        requireContext().theme.resolveAttribute(
            android.R.attr.selectableItemBackgroundBorderless, tv, true
        )
        ContextCompat.getDrawable(requireContext(), tv.resourceId)
    }

    private fun setupAlbumTabs() {
        binding.tabCameraPhotos.pressEffect()
        binding.tabCameraPhotos.setOnClickListener {
            viewModel.setAlbum(AlbumSource.CAMERA)
        }
        // F1「已标记」独立分区：进入即默认多选态（全选 → 批量下载的工作台）
        binding.tabMarkedPhotos.pressEffect()
        binding.tabMarkedPhotos.setOnClickListener {
            viewModel.setAlbum(AlbumSource.MARKED)
        }
        binding.tabLocalPhotos.pressEffect()
        binding.tabLocalPhotos.setOnClickListener {
            if (hasMediaPermission()) {
                viewModel.setAlbum(AlbumSource.LOCAL)
            } else {
                requestMediaPermission()
            }
        }
    }

    /**
     * 空态文案：严格区分「断连」与「真·空」（PRODUCT.md:120-122 军规——断连≠为空）。
     * 断连写「原因+怎么办」，真空写「为什么空+下一步」，两者不混在一句里、不写 `--`、不编假数据。
     * 三源连接依赖：CAMERA 靠连接取相册、MARKED 靠连接补缩略图、LOCAL 纯本地无连接依赖。
     */
    private fun emptyMessage(): String {
        val connected = viewModel.cameraReady.value
        return when (viewModel.activeAlbum.value) {
            AlbumSource.CAMERA ->
                if (connected) "相机相册里没有照片"
                else "连接相机后查看相册"
            AlbumSource.MARKED ->
                when {
                    viewModel.markedRecords.value.isEmpty() ->
                        "暂无标记照片：在相机相册长按多选后点「标记」"
                    connected -> "标记的照片都已下载到手机"
                    else -> "相机未连接，标记的照片无法加载"
                }
            AlbumSource.LOCAL -> "尚未下载照片到手机"
        }
    }

    private fun renderAlbumTabs(source: AlbumSource) {
        val tabs = mapOf(
            AlbumSource.CAMERA to binding.tabCameraPhotos,
            AlbumSource.MARKED to binding.tabMarkedPhotos,
            AlbumSource.LOCAL to binding.tabLocalPhotos
        )
        tabs.forEach { (tabSource, tab) ->
            val selected = tabSource == source
            tab.isSelected = selected
            tab.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (selected) R.color.on_primary else R.color.text_primary
                )
            )
            tab.typeface =
                if (selected) android.graphics.Typeface.DEFAULT_BOLD
                else android.graphics.Typeface.DEFAULT
        }
        binding.albumTabs.post {
            if (_binding == null) return@post
            val selected = tabs.getValue(viewModel.activeAlbum.value)
            if (selected.width <= 0) return@post
            if (binding.tabIndicator.layoutParams.width != selected.width ||
                binding.tabIndicator.layoutParams.height != selected.height) {
                binding.tabIndicator.layoutParams = binding.tabIndicator.layoutParams.apply {
                    width = selected.width
                    height = selected.height
                }
            }
            GlassMotion.slidePill(
                binding.tabIndicator,
                selected.left.toFloat(),
                animated = tabIndicatorInitialized,
            )
            val scroll = binding.albumTabsScroll
            val x = (selected.left + selected.width / 2 - scroll.width / 2).coerceAtLeast(0)
            if (tabIndicatorInitialized && UiFlags.motionEnabled(scroll.context)) {
                scroll.smoothScrollTo(x, 0)
            } else {
                scroll.scrollTo(x, 0)
            }
            tabIndicatorInitialized = true
        }
    }

    private var tabIndicatorInitialized = false

    /** Tab show/hide 不走 onResume：显示时补一次 Tab 指示器渲染（首帧只有 1 个 Tab 的修复） */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            renderAlbumTabs(viewModel.activeAlbum.value)
        }
        // 离开本页时复位滚动/采集状态：fling 中途切走会把"滚动中"的冻结态带到别的页面
        if (hidden) {
            glassBackdrop?.setScrolling(false)
            gridScrollState = RecyclerView.SCROLL_STATE_IDLE
            adapter.setFastScrolling(false)
            viewModel.setFastScrolling(false)
            // 被滚动让路挂起的后台提交/缩略图刷新要在页还活着时收口，
            // 否则切走再切回来会停在一个"标记/已下载角标没更新、格子没出图"的中间态
            if (_binding != null) {
                flushPendingThumbUpdates()
                if (pendingDeferredSubmit) {
                    pendingDeferredSubmit = false
                    syncAdapterNow()
                }
            }
        }
    }

    private fun setupPullRefresh() {
        binding.swipeRefresh.setColorSchemeColors(
            ContextCompat.getColor(requireContext(), R.color.text_primary)
        )
        // SwipeRefreshLayout 的直接子 View 是 FrameLayout，需要让网格自己决定能否向上滚动
        binding.swipeRefresh.setOnChildScrollUpCallback { _, _ ->
            binding.gridPhotos.canScrollVertically(-1)
        }
        binding.swipeRefresh.setOnRefreshListener {
            // 模块 4.3：用户主动刷新 → 数据合并完成后强制回列表顶部
            pendingScrollToTop = true
            viewModel.refreshActiveAlbum()
        }
    }

    private fun hasMediaPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.READ_MEDIA_IMAGES) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.READ_MEDIA_VIDEO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestMediaPermission() {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        mediaPermissionLauncher.launch(permissions)
    }

    private fun setupActions() {
        binding.btnRefresh.pressEffect()
        binding.btnRefresh.setOnClickListener {
            if (viewModel.activeAlbum.value == AlbumSource.LOCAL && !hasMediaPermission()) {
                requestMediaPermission()
            } else {
                // 模块 4.3：手动刷新同样在数据合并完成后回顶部
                pendingScrollToTop = true
                viewModel.refreshActiveAlbum()
            }
        }

        // 模块 4.2（已标记源）+ 2026-09-08 需求 2/3（相机源）：同一按钮、按源切不同开关。
        // 相机源：关闭（即将重新显示被隐藏的照片）前先记锚点，列表重发后回到原位置。
        binding.btnSkipDownloaded.pressEffect()
        binding.btnSkipDownloaded.setOnClickListener {
            if (viewModel.activeAlbum.value == AlbumSource.CAMERA) {
                val willShow = viewModel.onlyNotDownloaded.value
                if (willShow) captureScrollAnchor()
                viewModel.setOnlyNotDownloaded(!willShow)
            } else {
                viewModel.setSkipDownloadedInMarks(!viewModel.skipDownloadedInMarks.value)
            }
        }

        // 排序入口：弹出下拉菜单，含「拍摄时间 / 文件类型」×「升序 / 降序」四项。
        // 只改展示顺序，不重新拉取列表；相机相册与本地相册都可用（本地时间取 MediaStore 的 DATE_TAKEN）。
        binding.btnSort.pressEffect()
        binding.btnSort.setOnClickListener { showSortMenu() }

        binding.btnMultiSelect.pressEffect()
        binding.btnMultiSelect.setOnClickListener {
            // 有选中时先清空，空选中时退出多选，按钮文案与当前动作同步。
            if (!multiSelectMode) {
                setMultiSelectMode(true)
            } else if (viewModel.selectedHandles.value.isNotEmpty()) {
                viewModel.clearSelection()
            } else {
                setMultiSelectMode(false)
            }
        }

        binding.btnSelectAll.pressEffect()
        binding.btnSelectAll.setOnClickListener {
            when (viewModel.activeAlbum.value) {
                AlbumSource.MARKED -> viewModel.selectAllMarked()
                else -> viewModel.selectAllFiltered()
            }
        }

        // F1：标记/取消标记切换（选中集全部已标 → 取消；否则 → 打标）
        binding.btnMark.pressEffect()
        binding.btnMark.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                viewModel.toggleMarkSelection()
                renderActionButtons()
            }
        }

        binding.btnDownload.pressEffect()
        binding.btnDownload.setOnClickListener {
            if (viewModel.selectedHandles.value.isEmpty()) {
                viewModel.showMessage("请先选择要下载的照片")
                return@setOnClickListener
            }
            // F1 大额保护：全选超过阈值先二次确认
            if (viewModel.activeAlbum.value == AlbumSource.MARKED &&
                viewModel.selectedHandles.value.size > LARGE_SELECTION_WARNING
            ) {
                NlGlass.dialog(requireContext())
                    .setTitle("批量下载")
                    .setMessage(
                        "已选 ${viewModel.selectedHandles.value.size} 张，" +
                            "批量下载原图会占用较多电量与时间，继续吗？"
                    )
                    .setPositiveButton("继续") { _, _ ->
                        if (viewModel.downloadMarkedSelected() > 0) finishMultiSelectAfterAction()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            } else {
                if (viewModel.downloadSelected()) finishMultiSelectAfterAction()
            }
        }

        binding.btnDelete.pressEffect()
        binding.btnDelete.setOnClickListener {
            val count = viewModel.selectedHandles.value.size
            val isLocal = viewModel.activeAlbum.value == AlbumSource.LOCAL
            NlGlass.dialog(requireContext())
                .setTitle("删除")
                .setMessage(
                    if (isLocal) "确定要删除手机中的 $count 个本地文件吗？此操作不可恢复。"
                    else "确定要从相机存储卡删除 $count 个文件吗？此操作不可恢复。"
                )
                .setPositiveButton(if (isLocal) "删除本地" else "删除") { _, _ ->
                    if (viewModel.deleteSelected()) finishMultiSelectAfterAction()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        binding.btnShare.pressEffect()
        binding.btnShare.setOnClickListener {
            if (shareSelected()) finishMultiSelectAfterAction()
        }
    }

    /**
     * 排序下拉菜单（与 LiveViewFragment 的「更多」菜单同一实现：PopupMenu + menu.add）。
     * 当前规则以勾选态标记，选中即 [TransferViewModel.setSort] 并持久化。
     */
    private fun showSortMenu() {
        val current = viewModel.sort.value
        val popup = PopupMenu(requireContext(), binding.btnSort)
        AlbumSort.OPTIONS.forEachIndexed { index, option ->
            popup.menu.add(0, index + 1, 0, option.menuLabel)
        }
        popup.menu.setGroupCheckable(0, true, true)
        popup.menu.findItem(AlbumSort.OPTIONS.indexOf(current) + 1)?.isChecked = true
        popup.setOnMenuItemClickListener { item ->
            val option = AlbumSort.OPTIONS.getOrNull(item.itemId - 1) ?: return@setOnMenuItemClickListener false
            if (option == current) return@setOnMenuItemClickListener true
            // 切换排序后始终回列表顶部（而非记录锚点）：排序维度变化时分组结构会重排，
            // 若沿用锚点会把同项推到很靠后、表现为「翻到尾页」。复用 pendingScrollToTop
            // 机制，在最终列表 submit 之后 post{scrollToPosition(0)}，避免「跳底再弹回」。
            pendingScrollToTop = true
            viewModel.setSort(option)
            true
        }
        popup.show()
    }

    /**
     * 进入独立分享页。
     *
     * 相机源把 CameraFile 交给 ShareActivity：已下载的走本地副本，未下载的在分享页内
     * 按需下载——分享不再要求"必须在相册页、必须还连着相机、必须等副本导完"。
     */
    private fun shareSelected(): Boolean {
        val isLocal = viewModel.activeAlbum.value == AlbumSource.LOCAL
        val draft = if (isLocal) {
            val items = viewModel.selectedLocalShareItems().map { (uri, name) ->
                ShareDraft.ShareItem(
                    fileName = name,
                    size = 0L,
                    format = localFormat(name),
                    localUri = uri.toString()
                )
            }
            if (items.isEmpty()) {
                viewModel.showMessage("请先选择要分享的本地文件")
                return false
            }
            ShareDraft(items, ShareDraft.Origin.LOCAL)
        } else {
            val files = viewModel.selectedCameraFilesForShare()
            if (files.isEmpty()) {
                viewModel.showMessage("请先选择要分享的照片")
                return false
            }
            ShareDraft(
                files.map {
                    ShareDraft.ShareItem(
                        fileName = it.fileName,
                        size = it.size,
                        format = it.format,
                        cameraFile = it
                    )
                },
                ShareDraft.Origin.CAMERA
            )
        }
        ShareActivity.start(requireContext(), shareDraftStore.put(draft))
        return true
    }

    private fun localFormat(name: String): CameraFileFormat = when {
        name.endsWith(".jpg", true) || name.endsWith(".jpeg", true) -> CameraFileFormat.JPEG
        name.endsWith(".nef", true) || name.endsWith(".nrw", true) -> CameraFileFormat.RAW
        name.endsWith(".mov", true) || name.endsWith(".mp4", true) -> CameraFileFormat.VIDEO
        else -> CameraFileFormat.OTHER
    }

    /**
     * 下载 / 删除 / 分享真正发起之后退出多选：操作已交给队列或系统面板，
     * 留在多选态只会让人忘了自己还在选（选中集已被各操作在发起时拷走，清掉不影响执行）。
     * 「已标记」栏本身就是常驻多选的工作台，只清选中、不退出。
     */
    private fun finishMultiSelectAfterAction() {
        if (_binding == null) return
        if (viewModel.activeAlbum.value == AlbumSource.MARKED) {
            viewModel.clearSelection()
        } else if (multiSelectMode) {
            setMultiSelectMode(false)
        }
    }

    /** 多选态标题改成「已选 N 项」，退出后恢复页面标题 */
    private fun renderSelectionTitle() {
        if (_binding == null) return
        binding.tvTitle.text = if (multiSelectMode) {
            "已选 ${viewModel.selectedHandles.value.size} 项"
        } else {
            getString(R.string.tv_title_text_3)
        }
        binding.btnMultiSelect.text = when {
            !multiSelectMode -> getString(R.string.btn_multi_select_text)
            viewModel.selectedHandles.value.isNotEmpty() -> getString(R.string.album_selection_clear)
            else -> "取消"
        }
        updateTopBarLayout()
    }

    private fun setMultiSelectMode(enabled: Boolean) {
        multiSelectMode = enabled
        adapter.multiSelectMode = enabled
        renderSelectionTitle()
        binding.bottomBar.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled) {
            viewModel.clearSelection()
        } else {
            renderActionButtons()
        }
        adapter.notifyDataSetChanged()
        binding.gridPhotos.post { if (_binding != null) applyDockSpace() }
    }

    private fun renderActionButtons() {
        when (viewModel.activeAlbum.value) {
            AlbumSource.LOCAL -> {
                binding.btnDownload.visibility = View.GONE
                // 相机端照片未下载前无法直接分享，仅本地相册展示分享入口
                binding.btnShare.visibility = View.VISIBLE
                binding.btnDelete.text = "删除本地"
                binding.btnMark.visibility = View.GONE
            }

            AlbumSource.MARKED -> {
                // F1：标记栏工作台 —— 下载 + 删除 + 分享 + 标记切换（跳过已下载已迁至 chip 行）
                binding.btnDownload.visibility = View.VISIBLE
                binding.btnShare.visibility = View.VISIBLE
                binding.btnDelete.text = "删除"
                binding.btnMark.visibility = View.VISIBLE
                renderMarkButton()
            }

            AlbumSource.CAMERA -> {
                binding.btnDownload.visibility = View.VISIBLE
                // F4：相机源分享 = 批量生成预览副本
                binding.btnShare.visibility = View.VISIBLE
                binding.btnDelete.text = "删除"
                binding.btnMark.visibility = View.VISIBLE
                renderMarkButton()
            }
        }
    }

    /** F1：底栏「标记」按钮的文案随选中集状态切换（全部已标 → 「取消标记」） */
    private fun renderMarkButton() {
        val selected = viewModel.selectedHandles.value
        val allMarked = selected.isNotEmpty() && selected.all { it in viewModel.markedHandles.value }
        binding.btnMark.text = if (allMarked) "取消标记" else "标记"
    }

    private fun observe() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.photoFilter.collect { renderChips(it) }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.onlyNotDownloaded.collect { renderNotDownloadedChip(it) }
        }

        // FR-16：「已筛选」标签——机身真的报了保护/评级状态、且停在相机相册时才出现
        viewLifecycleOwner.lifecycleScope.launch {
            combine(viewModel.protectChip, viewModel.activeAlbum) { chip, source -> chip to source }
                .collect { (chip, source) -> renderProtectChip(chip, source == AlbumSource.CAMERA) }
        }

        // 「已保护」专用入口：始终挂在相机相册，未读到保护位时由首次点选触发补读
        viewLifecycleOwner.lifecycleScope.launch {
            combine(viewModel.protectedOnlyChip, viewModel.activeAlbum) { chip, source -> chip to source }
                .collect { (chip, source) -> renderProtectedOnlyChip(chip, source == AlbumSource.CAMERA) }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            var previousSource = viewModel.activeAlbum.value
            viewModel.activeAlbum.collect { source ->
                renderAlbumTabs(source)
                // F1：「已标记」进入即默认多选态（全选 → 批量下载的工作台）；
                // 离开标记栏回到常规浏览则退出多选，保持既有交互心智
                when (source) {
                    AlbumSource.MARKED -> if (!multiSelectMode) setMultiSelectMode(true)
                    else -> {
                        albumBeforeMarked = source
                        if (multiSelectMode && source != previousSource) setMultiSelectMode(false)
                    }
                }
                previousSource = source
                if (multiSelectMode) renderActionButtons()
                // 排序入口仅常规两源可用：「已标记」固定按标记时间倒序（PRD F1）
                binding.btnSort.visibility =
                    if (source == AlbumSource.MARKED) View.GONE else View.VISIBLE
                renderNotDownloadedChip(viewModel.onlyNotDownloaded.value)
                renderDownloadStats()
                binding.tvMessage.text = emptyMessage()
            }
        }

        // F1：「已标记」栏数量角标（Tab 文案跟随）
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.markedRecords.collect { records ->
                binding.tabMarkedPhotos.text =
                    if (records.isEmpty()) "已标记" else "已标记 ${records.size}"
                updateAlbumTabWidths()
            }
        }

        // 排序按钮文案跟随当前排序（各选项字数一致，切换时不会挤动相邻控件）
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.sort.collect { sort ->
                binding.btnSort.text = sort.shortLabel
                binding.btnSort.contentDescription = getString(
                    R.string.album_sort_description, sort.dimension.label, sort.direction.label
                )
            }
        }

        // 网格数据（模块 4.1）：全部收集器只订阅 uiPhotos 单一数据源。
        // 切 Tab 时 _activeAlbum 变化必然触发 uiPhotos 重发，选中态/列表/加载态原子切换，
        // 不再存在「目标 flow 无新值导致界面停留」的竞态；快速连点天然由最后的 emit 收敛。
        viewLifecycleOwner.lifecycleScope.launch {
            launch {
                viewModel.uiPhotos.collect { list ->
                    dragSelect?.cancel()
                    // 需求 3：分页加载期间"最上方的照片固定在顶部"。
                    // 只在提交前就停在顶部、且没有在滚动时补一次 scrollToPosition(0)：
                    // 新页面里的更新照片插到前面后，视口仍钉在第 0 位，顶部始终是
                    // 当前已加载的最新一张；用户往下翻过则完全不打扰。
                    val pinTopWhileLoading =
                        viewModel.isLoading.value && !isGridScrolling && isGridAtTop()
                    // 切源/刷新/排序是用户主动动作，必须立即生效，不参与滚动让路
                    syncAdapter(deferWhileScrolling = false)
                    // 模块 4.3：滚动复位必须在「最终（排序后）列表」submit 之后再执行，
                    // 否则会被后续提交再次移动视口（跳底→弹回的两段运动）
                    // 需求 3：关闭隐藏开关后回到关闭前的第一个可见项（找不到则回顶部）
                    pendingRestoreAnchorHandle?.let { anchor ->
                        pendingRestoreAnchorHandle = null
                        binding.gridPhotos.post {
                            if (_binding == null) return@post
                            // indexOfHandle 返回含日期标题行的 adapter 位置
                            val index = adapter.indexOfHandle(anchor)
                            val lm = binding.gridPhotos.layoutManager as? GridLayoutManager
                            if (index >= 0 && lm != null) {
                                lm.scrollToPositionWithOffset(index, 0)
                            } else {
                                binding.gridPhotos.scrollToPosition(0)
                            }
                        }
                    }
                    // 下拉/手动刷新的回顶必须等加载收尾：分页途中就滚顶，
                    // 会让人看到"先跳到半截列表顶部、完成后又被最终列表顶一下"。
                    if (pendingScrollToTop && !viewModel.isLoading.value) {
                        pendingScrollToTop = false
                        binding.gridPhotos.post {
                            if (_binding != null) binding.gridPhotos.scrollToPosition(0)
                        }
                    } else if (pinTopWhileLoading) {
                        binding.gridPhotos.post {
                            if (_binding != null) binding.gridPhotos.scrollToPosition(0)
                        }
                    }
                    binding.layoutEmpty.visibility =
                        if (list.isEmpty()) View.VISIBLE else View.GONE
                    // 视S2：空态图标容器与空态文案同显同隐
                    binding.ivEmptyIcon.visibility =
                        if (list.isEmpty()) View.VISIBLE else View.GONE
                    if (list.isEmpty()) {
                        // O4：筛选态空结果兜底——「未下载」筛选开着且列表为空，
                        // 但原始列表有货 = 全部下载完了。自动关筛选并提示，
                        // 避免「全下完之后反而看不到任何照片」。
                        if (viewModel.activeAlbum.value == AlbumSource.CAMERA &&
                            viewModel.onlyNotDownloaded.value &&
                            viewModel.photoList.value.isNotEmpty()
                        ) {
                            viewModel.setOnlyNotDownloaded(false)
                            NlFeedback.show(requireContext(), "已全部下载，已显示全部照片")
                            return@collect
                        }
                        binding.tvMessage.text = emptyMessage()
                    }
                }
            }
            launch {
                // 勾选是交互反馈，滚动中（含拖动多选自动滚动）也不能延后
                viewModel.selectedHandles.collect {
                    syncAdapter(deferWhileScrolling = false)
                    renderSelectionTitle()
                    if (multiSelectMode) renderMarkButton()
                }
            }
            launch {
                // 缩略图逐张到达：只记 handle，停稳后按单项 payload 刷新。
                // 旧实现每来一张就 notifyItemRangeChanged(整个可见范围) 并在一段静默后
                // 再跑一次全量 DiffUtil —— 快速滑动时 PTP 队列里的图接连落地，
                // 每次都会让屏幕上十几二十个格子重新绑定，主线程被反复占满。
                viewModel.thumbArrivals.collect { handle -> enqueueThumbUpdate(handle) }
            }
            launch {
                // 打标/下载完成是后台状态，滚动中先挂起，停稳后一次提交收口
                viewModel.markedHandles.collect {
                    syncAdapter(deferWhileScrolling = true)
                }
            }
            launch {
                viewModel.downloadedHandles.collect {
                    syncAdapter(deferWhileScrolling = true)
                }
            }
            launch {
                viewModel.skipDownloadedInMarks.collect { renderSkipDownloadedChip() }
            }
        }

        // F1 AC-5：标记栏批量下载完成 → 弹「清除这些标记」确认
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.clearMarksPrompt.collect { count ->
                if (count <= 0) return@collect
                NlGlass.dialog(requireContext())
                    .setTitle("批量下载完成")
                    .setMessage("已下载 $count 张标记照片，是否清除这些标记？")
                    .setPositiveButton("清除") { _, _ -> viewModel.clearDownloadedMarks() }
                    .setNegativeButton("保留", null)
                    .show()
            }
        }

        // F4：分享已迁到独立 ShareActivity，导出进度/结果不再经本页中转

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.isLoading.collect { loading ->
                // 视S2：加载态升级为骨架屏（灰块 + alpha 脉冲），转圈退役。
                // 只在「列表还是空的」首轮加载时显示——下拉刷新已有内容时不遮内容。
                // progressLoading 保留但常隐：转圈兜底职责移交骨架，留作回退开关。
                binding.progressLoading.visibility = View.GONE
                val showSkeleton = loading && viewModel.photoList.value.isEmpty()
                binding.skeletonGrid.visibility =
                    if (showSkeleton) View.VISIBLE else View.GONE
                if (showSkeleton) startSkeletonPulse() else stopSkeletonPulse()
                // 骨架与空态是同一 FrameLayout（fragment_transfer.xml:160）里的居中兄弟，
                // 首轮加载时两者条件同时成立 → 空态图标与文案会叠在灰块上（2026-10-11 真机反馈，
                // 回归来自 a6f812d 只加了骨架显隐、没管空态）。这里成对切换：
                // 骨架占位期间收掉空态，骨架退场后按「当前显示列表是否为空」恢复。
                // 判据取 viewModel.uiPhotos，与下面 uiPhotos 收集器（:880）同源，
                // 避免两处各按各的列表算出不同结论。
                val emptyVisible = !showSkeleton && viewModel.uiPhotos.value.isEmpty()
                binding.layoutEmpty.visibility =
                    if (emptyVisible) View.VISIBLE else View.GONE
                binding.ivEmptyIcon.visibility =
                    if (emptyVisible) View.VISIBLE else View.GONE
                // 仅收起下拉刷新圈；滚动复位优先在 uiPhotos 最终提交之后执行（见上方 collector）。
                // 这里补一个兜底：刷新前后列表内容完全一样时 StateFlow 会按相等值折叠，
                // uiPhotos 不再发射，pendingScrollToTop 会一直挂着 —— 用户点了刷新却
                // 停在原位置，下一次任意列表变化还会突然被拉到顶部。
                if (!loading) {
                    binding.swipeRefresh.isRefreshing = false
                    if (pendingScrollToTop) {
                        pendingScrollToTop = false
                        binding.gridPhotos.post {
                            if (_binding != null) binding.gridPhotos.scrollToPosition(0)
                        }
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.message.collect { msg ->
                if (msg.isNotBlank()) binding.tvMessage.text = msg
            }
        }

        // 全链路优化: 下载成功/失败/通道切换均给出反馈，不再静默。
        // 同文案去重交给 NlFeedback（1.6s 窗口），这里不再自己记上一条
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.managerMessage.collect { msg ->
                if (msg.isNotBlank()) NlFeedback.show(requireContext(), msg)
            }
        }

        // 通道状态变化时刷新空态文案，明确告知当前走 USB 还是 WiFi
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.usbState.collect {
                if (viewModel.activeAlbum.value == AlbumSource.CAMERA &&
                    viewModel.photoList.value.isEmpty()
                ) {
                    binding.tvMessage.text = "连接相机后查看相册 · 当前通道: ${viewModel.activeChannel()}"
                }
            }
        }

        // 连接成功后自动加载相册。
        // 首次拉取时相机可能还没连上。由 ViewModel 判断连接上升沿，重建视图时避免重复加载。
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.cameraReady.collect { ready ->
                viewModel.onCameraReadyChanged(ready)
            }
        }

        // 下载队列入口：「下载中 n/m」，点开是队列面板
        binding.btnQueue.pressEffect()
        binding.btnQueue.setOnClickListener {
            TransferQueueSheet(requireContext(), viewLifecycleOwner, viewModel).show()
        }
        viewLifecycleOwner.lifecycleScope.launch {
            combine(viewModel.queue, viewModel.transferState) { _, _ -> Unit }
                .collect { renderQueuePill() }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.transferState.collect { state ->
                when (state) {
                    is TransferState.Downloading ->
                        binding.tvMessage.text =
                            "下载中 ${state.file.fileName}${formatSpeed(viewModel.transferSpeedBps.value)}"
                    is TransferState.Paused -> binding.tvMessage.text = "传输已暂停"
                    is TransferState.Completed -> binding.tvMessage.text = "已完成: ${state.file.fileName}"
                    is TransferState.Idle -> Unit
                }
            }
        }
    }

    /**
     * 队列入口：有任务时显示「下载中 n/m」；失败项一直留着（点开可重试）；
     * 全部成功后显示「已完成」[QUEUE_DONE_LINGER_MS] 再收起，不常驻占位。
     */
    private fun renderQueuePill() {
        if (_binding == null) return
        val summary = TransferQueueSummary.of(viewModel.queue.value)
        val text = summary.pillText(paused = viewModel.transferState.value is TransferState.Paused)
        queuePillHideJob?.cancel()
        queuePillHideJob = null
        binding.btnQueue.text = text
        binding.btnQueue.visibility = if (text != null) View.VISIBLE else View.GONE
        binding.gridPhotos.post { if (_binding != null) applyDockSpace() }
        if (summary.allDone) {
            queuePillHideJob = viewLifecycleOwner.lifecycleScope.launch {
                delay(QUEUE_DONE_LINGER_MS)
                if (_binding != null) {
                    binding.btnQueue.visibility = View.GONE
                    applyDockSpace()
                }
            }
        }
    }

    /** 列表是否停在顶部（加载期顶部钉住的判据） */
    private fun isGridAtTop(): Boolean {
        if (_binding == null) return false
        return !binding.gridPhotos.canScrollVertically(-1)
    }

    /** 需求 3：记下当前第一个可见照片的 handle，供关闭隐藏开关后恢复位置 */
    private fun captureScrollAnchor() {
        val layoutManager = binding.gridPhotos.layoutManager as? GridLayoutManager ?: return
        val start = layoutManager.findFirstVisibleItemPosition()
        if (start == RecyclerView.NO_POSITION) return
        // adapter 位置含日期标题行，标题不是照片（itemAt 返回 null），向后找到第一个照片格
        for (i in start until adapter.itemCount) {
            val file = adapter.itemAt(i) ?: continue
            pendingRestoreAnchorHandle = file.handle
            return
        }
    }

    /**
     * O2：剩余下载进度 —— 「已下载 M/N · 剩余 K 张」。
     * 只在**相机照片源**显示（本地页本就是已下载集合，无剩余概念）；下载中追加整体百分比。
     */
    private fun renderDownloadStats() {
        if (_binding == null) return
        val stats = viewModel.downloadStats.value
        val camera = viewModel.activeAlbum.value == AlbumSource.CAMERA
        val visible = camera && stats.total > 0
        binding.tvDownloadStats.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        // 被「不重复下载已下载照片」隐藏的张数 = 剩余 K，两个功能互相印证
        binding.tvDownloadStats.text = if (viewModel.transferState.value is TransferState.Downloading) {
            "已下载 ${stats.downloaded}/${stats.total} · 剩余 ${stats.remaining} 张 · ${stats.percent}%"
        } else {
            "已下载 ${stats.downloaded}/${stats.total} · 剩余 ${stats.remaining} 张"
        }
    }

    /** 收集剩余下载进度：数值变化与切源都要刷新 */
    private fun observeDownloadStats() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.downloadStats.collect { renderDownloadStats() }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.transferState.collect { renderDownloadStats() }
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
        ).toInt()

    private fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0) return ""
        val mbPerSec = bytesPerSec / 1024.0 / 1024.0
        return " · ${String.format(Locale.US, "%.1f", mbPerSec)} MB/s"
    }

    /**
     * 玻璃开关变了就原地重涂：chips、悬浮操作坞、底部内衬。
     * 不走 activity.recreate() —— 那会闪一帧白底 windowBackground。
     */
    private fun restyleGlass() {
        if (_binding == null) return
        // 玻璃总闸可能在本页存活期间被切换：坐标器要跟着换，
        // 否则关掉玻璃后滚动仍会驱动旧坐标器做整树采集
        glassBackdrop = (activity as? MainActivity)?.dockBackdrop
        renderChips(viewModel.photoFilter.value)
        binding.bottomBar.applyGlass(glassBackdrop) { GlassTokens.floatingBar(it.context) }
        styleAlbumTabRow()
        styleTopBar()
        applyDockSpace()
    }

    /**
     * 顶栏：干净统一底色（几何来自 `NlTopBar/NlTopDivider` style，玻璃底片已整条撤掉），
     * 这里只挂标题让位。
     */
    private fun styleTopBar() {
        topBarFx = GlassTopBar(binding.topBar, binding.tvTitle)
        topBarFx?.onScroll(binding.gridPhotos.computeVerticalScrollOffset())
    }

    /**
     * 分段胶囊改成与导航 dock 同一套悬浮语言（走查第 2 条）。
     *
     * 旧做法是整行铺一层通栏 flat 玻璃、里面再压一枚 `bg_chip`（#F0F0F0 实心）——
     * 那层实心底把玻璃彻底盖死，看上去就是 dock 上方一条白 bar。现在实心底只留给
     * 经典外观，玻璃态下**胶囊自己就是玻璃面**：真模糊 + 边缘折射 + 半透 tint，
     * 左右内缩与 dock 对齐（同一列上、下两枚悬浮件），滚动时照片从它底下穿过。
     */
    private fun styleAlbumTabRow() {
        val row = binding.albumTabRow
        val pill = binding.albumTabPill
        val glass = UiFlags.glassEnabled(requireContext())
        val side = if (glass) {
            resources.getDimensionPixelSize(R.dimen.glass_dock_inset_h)
        } else {
            dp(20)
        }
        row.setPaddingRelative(side, row.paddingTop, side, row.paddingBottom)
        val coord = glassBackdrop
        if (!glass || coord == null) {
            GlassRegistry.unregister(pill)
            pill.elevation = 0f
            pill.setBackgroundResource(R.drawable.bg_chip)
            return
        }
        pill.applyGlass(coord) { GlassTokens.tabPill(it.context) }
    }

    private fun applyDockSpace() {
        if (_binding == null) return
        val space = (activity as? MainActivity)?.dockSpace() ?: 0
        val bleed = space > 0 && !compactHeight
        bleedGridUnderChrome(bleed)
        dockInsetGrid?.applyPadding(if (bleed) space + binding.albumFooter.height else 0)
        dockInsetFooter?.applyMargin(space)
        DepthLift.apply(binding.root, requireContext())
    }

    private fun bleedGridUnderChrome(bleed: Boolean) {
        val lp = binding.swipeRefresh.layoutParams as ConstraintLayout.LayoutParams
        val bottomToBottom =
            if (bleed) ConstraintLayout.LayoutParams.PARENT_ID else ConstraintLayout.LayoutParams.UNSET
        val bottomToTop = if (bleed) ConstraintLayout.LayoutParams.UNSET else R.id.albumFooter
        if (lp.bottomToBottom == bottomToBottom && lp.bottomToTop == bottomToTop) return
        lp.bottomToBottom = bottomToBottom
        lp.bottomToTop = bottomToTop
        binding.swipeRefresh.layoutParams = lp
    }

    override fun onDockSpaceChanged(dockSpace: Int) {
        if (_binding == null) return
        if (glassBackdrop !== (activity as? MainActivity)?.dockBackdrop) restyleGlass()
        else applyDockSpace()
    }

    override fun onDestroyView() {
        dragSelect?.cancel()
        dragSelect = null
        gridScrollState = RecyclerView.SCROLL_STATE_IDLE
        pendingDeferredSubmit = false
        pendingThumbHandles.clear()
        thumbFlushPosted = false
        viewModel.setFastScrolling(false)
        glassBackdrop?.setScrolling(false)
        tabIndicatorInitialized = false
        chipViews.clear()
        chipNotDownloaded = null
        UiFlags.unobserve(this)
        dockInsetGrid = null
        dockInsetFooter = null
        glassBackdrop = null
        topBarFx = null
        stopSkeletonPulse()   // 视S2：脉冲动画持有 view 引用，必须先于 binding 置空取消
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val STATE_MULTI_SELECT = "album_multi_select"
        private const val STATE_ALBUM_BEFORE_MARKED = "album_before_marked"

        /** 队列全部成功后「已完成 n/n」的停留时长 */
        private const val QUEUE_DONE_LINGER_MS = 3000L

        /** F1 大额保护阈值：全选超过该张数时批量下载前二次确认（PRD F1 AC-10） */
        private const val LARGE_SELECTION_WARNING = 200

        /** 滚动停止后向前/向后额外预热的行数 */
        private const val PRELOAD_ROWS = 2

        /** 尾部预取行数 */
        private const val PREFETCH_ROWS = 3
    }
}
