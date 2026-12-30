package com.nikonlink.app

import com.nikonlink.app.shared.ui.NlFeedback
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.view.updatePaddingRelative
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.nikonlink.app.databinding.ActivityMainBinding
import com.nikonlink.app.device.DashboardFragment
import com.nikonlink.app.capture.RemoteFragment
import com.nikonlink.app.settings.SettingsFragment
import com.nikonlink.app.camera.gallery.TransferFragment
import com.nikonlink.app.device.service.ConnectionService
import com.nikonlink.app.shared.common.AppEventLogger
import com.nikonlink.app.shared.common.AppSettings
import com.nikonlink.app.shared.ui.NLinkActivity
import com.nikonlink.app.shared.ui.glass.GlassCoordinator
import com.nikonlink.app.shared.ui.glass.GlassInsetAware
import com.nikonlink.app.shared.ui.glass.GlassRegistry
import com.nikonlink.app.shared.ui.glass.GlassTokens
import com.nikonlink.app.shared.ui.glass.NlGlass
import com.nikonlink.app.shared.ui.glass.UiFlags
import com.nikonlink.app.shared.ui.glass.applyGlass
import com.nikonlink.app.shared.ui.pressEffect
import com.nikonlink.app.shared.update.UpdateChecker
import com.nikonlink.app.shared.update.UpdatePrompt
import com.nikonlink.app.shared.update.UpdateResult
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * 主 Activity — 黑白极简四 Tab 框架
 * Tab1 设备 / Tab2 相册 / Tab3 拍摄 / Tab4 设置
 * 转场规范：Tab 切换**同步换页、不做淡出**（`commitNow`）—— 旧页留在屏幕上的一小段
 * 会被读成"点了没反应"，见 §15.5h
 */
@AndroidEntryPoint
class MainActivity : NLinkActivity() {

    companion object {
        private const val TAG = "MainActivity"
        const val TAB_HOME = 0
        const val TAB_ALBUM = 1
        const val TAB_REMOTE = 2
        const val TAB_SETTINGS = 3
        const val EXTRA_OPEN_TAB = "open_tab"

        /** 双击退出的时间窗：2 秒内再次按返回键才退出，超时重新计时 */
        private const val BACK_EXIT_INTERVAL_MS = 2_000L

        /** v2.2 基线：dock 不悬浮时的高度，「经典外观」要逐值还原（AC-12） */
        private const val DOCK_BASELINE_HEIGHT_DP = 60

        /** 切页后补采 dock 纹理的时机。换页现在是同步的（`commitNow`），但目标页的
         * RecyclerView/网格要等下一次布局才有内容，所以过一帧再补采一次对齐。 */
        private const val DOCK_RECAPTURE_MS = 160L

        /** PRD §7.1 的 medium 断点：≥600dp 时 dock 收宽居中，不再拉成通栏 */
        private const val WIDTH_MEDIUM_DP = 600
        private const val WIDTH_NAV_RAIL_DP = 720
        private const val HEIGHT_NAV_RAIL_DP = 320
        private const val STATE_TAB = "selected_tab"
        private val TAB_TAGS = listOf("dashboard", "transfer", "remote", "settings")

        /** 启动自动检查更新：每进程只跑一次（旋转/重建 Activity 不重跑） */
        @Volatile
        private var autoCheckStarted = false
    }

    private lateinit var binding: ActivityMainBinding

    @Inject
    lateinit var updateChecker: UpdateChecker

    @Inject
    lateinit var eventLogger: AppEventLogger

    @Inject
    lateinit var settings: AppSettings

    /** 上一次按下返回键的时间戳；0 表示当前不在「待退出」窗口内 */
    private var lastBackPressedAt = 0L

    // ---- dock 悬浮几何（PRD §4 dock 项、§7.2 insets）----

    /** 状态栏 / 底部导航条的 insets，edge-to-edge 后必须自己算 */
    private var statusInset = 0
    private var navInset = 0
    private var useNavigationRail = false

    /** dock 盖在内容的哪一条上头 = 页面滚动容器要垫的底部内衬；经典外观下为 0 */
    private var dockFootprint = 0

    /**
     * 切页过渡结束后补采一次 dock 纹理。
     *
     * 只在 `switchToTab` 当时采一次不够：那一刻正处在 250ms 淡入淡出中间，画进纹理的是
     * "上一页在淡出 + 下一页在淡入"的叠加态，而动画结束后没有任何人再请求重采 →
     * dock 就一直挂着上一页的模糊（走查反馈第 2 条）。
     */
    private val recaptureDockBackdrop = Runnable { dockBackdrop?.invalidate() }

    private lateinit var tabFragments: List<Fragment>
    private var currentTab = TAB_HOME

    private lateinit var tabViews: List<View>
    private lateinit var tabIcons: List<ImageView>
    private lateinit var tabLabels: List<TextView>

    /** 线性图标（未选中） */
    @DrawableRes
    private val iconsLine = listOf(
        R.drawable.ic_nav_home, R.drawable.ic_nav_album,
        R.drawable.ic_nav_camera, R.drawable.ic_nav_settings
    )

    /** 实心图标（选中） */
    @DrawableRes
    private val iconsFilled = listOf(
        R.drawable.ic_nav_home_filled, R.drawable.ic_nav_album_filled,
        R.drawable.ic_nav_camera_filled, R.drawable.ic_nav_settings_filled
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.values.all { it }) {
            onPermissionsGranted()
        } else {
            Timber.tag(TAG).w("Some permissions denied")
            // 后台运行询问与蓝牙/通知权限彼此独立：用户拒了系统权限，
            // 首次启动的后台授权仍要问一次，否则这一项永远没有入口。
            maybePromptBackgroundRun()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 逐窗 edge-to-edge：让玻璃能铺到状态栏与手势条底下，也才有"内容从 dock 底下滚过"。
        // 其他 Activity（预览/监看/打赏）保持 themes.xml 的 opt-out，不在这次范围内。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        currentTab = savedInstanceState?.getInt(STATE_TAB, TAB_HOME)
            ?.takeIf { it in TAB_TAGS.indices } ?: TAB_HOME
        setupFragments()
        setupNavigation()
        // 系统「高对比度文字」开着时，玻璃自动等效于「降低透明度」（不透明底 + 无模糊）。
        // 见 UiFlags.reduceTransparency —— 走公开的 Settings.Secure，不做反射
        UiFlags.watchSystemHighContrast(this)
        applyDock()
        applyWindowInsets()
        UiFlags.observe(this) { applyDock() }
        setupBackExit()
        if (savedInstanceState == null) handleOpenTab(intent)
        checkPermissionsAndStart(requestMissing = savedInstanceState == null)
        maybeAutoCheckUpdate()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_TAB, currentTab)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        binding.root.removeCallbacks(recaptureDockBackdrop)
        UiFlags.unobserve(this)
        super.onDestroy()
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.updatePadding(left = bars.left, right = bars.right)
            statusInset = bars.top
            navInset = bars.bottom
            updateWindowSize()
            insets
        }
        binding.root.addOnLayoutChangeListener { _, left, top, right, bottom,
                                                oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                updateWindowSize()
            }
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun updateWindowSize() {
        val root = binding.root
        val width = root.width - root.paddingLeft - root.paddingRight
        val height = root.height - statusInset - navInset
        useNavigationRail = width >= WIDTH_NAV_RAIL_DP.dpToPx() && height >= HEIGHT_NAV_RAIL_DP.dpToPx()
        applyDock()
    }

    private fun applyDock() {
        val glass = UiFlags.glassEnabled(this) && !useNavigationRail && !UiFlags.seniorMode(this)
        dockGlassEnabled = glass
        if (!glass) dockCoordinator = null

        val bar = binding.bottomBar
        val largeFont = GlassTokens.largeFont(this)
        val navHeight = (if (largeFont) 72 else DOCK_BASELINE_HEIGHT_DP).dpToPx()
        val railWidth = resources.getDimensionPixelSize(R.dimen.nav_rail_width)
        val side = resources.getDimensionPixelSize(R.dimen.glass_dock_inset_h)
        val bottom = resources.getDimensionPixelSize(R.dimen.glass_dock_inset_bottom) + navInset
        val dockHeight = maxOf(navHeight, resources.getDimensionPixelSize(R.dimen.glass_dock_height))
        val contentWidth = binding.root.width - binding.root.paddingLeft - binding.root.paddingRight
        val floatingWidth = if (contentWidth >= WIDTH_MEDIUM_DP.dpToPx()) {
            minOf(contentWidth - 2 * side, resources.getDimensionPixelSize(R.dimen.glass_dock_max_width))
        } else {
            FrameLayout.LayoutParams.MATCH_PARENT
        }

        val orientation = if (useNavigationRail) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (bar.orientation != orientation) {
            bar.orientation = orientation
            tabViews.forEach { tab ->
                tab.updateLayoutParams<LinearLayout.LayoutParams> {
                    width = if (useNavigationRail) LinearLayout.LayoutParams.MATCH_PARENT else 0
                    height = if (useNavigationRail) navHeight else LinearLayout.LayoutParams.MATCH_PARENT
                    weight = if (useNavigationRail) 0f else 1f
                }
            }
        }
        bar.updateLayoutParams<FrameLayout.LayoutParams> {
            width = when {
                useNavigationRail -> railWidth
                glass -> floatingWidth
                else -> FrameLayout.LayoutParams.MATCH_PARENT
            }
            height = when {
                useNavigationRail -> FrameLayout.LayoutParams.MATCH_PARENT
                glass -> dockHeight
                else -> navHeight
            }
            gravity = if (useNavigationRail) Gravity.TOP or Gravity.START else Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            marginStart = if (glass) side else 0
            marginEnd = if (glass) side else 0
            topMargin = if (useNavigationRail) statusInset else 0
            bottomMargin = if (glass) bottom else navInset
        }

        binding.statusGlass.updateLayoutParams { height = statusInset }
        binding.contentColumn.updatePaddingRelative(
            start = if (useNavigationRail) railWidth else 0,
            bottom = when {
                glass -> 0
                useNavigationRail -> navInset
                else -> navHeight + navInset
            },
        )
        binding.navDivider.visibility = if (glass || useNavigationRail) View.GONE else View.VISIBLE
        if (glass) {
            bar.applyGlass(dockBackdrop) { GlassTokens.dock(it.context) }
        } else {
            GlassRegistry.unregister(bar)
            bar.setBackgroundColor(ContextCompat.getColor(this, R.color.nav_background))
            bar.elevation = 0f
        }
        dockFootprint = if (glass) dockHeight + bottom else 0
        contentInsetsChanged()
    }

    /** 页面滚动时要驱动它重采，否则玻璃底下是定格的 —— 见 [GlassCoordinator.onScroll]。
     *
     * 缓存句柄：滚动回调每帧都会取这个属性，不能每次 `UiFlags.glassEnabled` 读 prefs
     * 再 `attach`。开关变化由 [applyDock] 同步失效。 */
    private var dockCoordinator: GlassCoordinator? = null
    private var dockGlassEnabled = false

    val dockBackdrop: GlassCoordinator?
        get() {
            if (!dockGlassEnabled) return null
            return dockCoordinator
                ?: GlassCoordinator.attach(binding.fragmentContainer).also { dockCoordinator = it }
        }

    private fun contentInsetsChanged() {
        tabFragments.forEach { (it as? GlassInsetAware)?.onDockSpaceChanged(dockSpace()) }
    }

    /** dock 实际遮住内容的高度，页面给滚动容器加 paddingBottom 用 */
    fun dockSpace(): Int = dockFootprint

    private fun Int.dpToPx(): Int =
        (this * resources.displayMetrics.density).toInt()

    /**
     * 双击返回退出：首次按返回键提示「再按一次退出」，2 秒内再次按下才真正退出，
     * 超过间隔重新计时（下一次按键又被当作首次）。
     *
     * 用 [OnBackPressedDispatcher] 而不是重写已废弃的 [onBackPressed]，
     * 后续 Fragment 若注册自己的返回回调也不会互相覆盖。
     */
    private fun setupBackExit() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 先问当前页是否要消费返回（相册多选态要先退出多选）。
                // 不依赖各页 OnBackPressedCallback 的注册顺序——真机上返回键会被
                // 本回调抢走，表现为「多选时按返回有时直接触发再按一次退出」。
                if (handleTabBackPress()) return
                val now = System.currentTimeMillis()
                if (now - lastBackPressedAt > BACK_EXIT_INTERVAL_MS) {
                    lastBackPressedAt = now
                    NlFeedback.show(this@MainActivity, "再按一次退出")
                    return
                }
                lastBackPressedAt = 0L
                finish()
            }
        })
    }

    /** 当前可见 Tab 是否消费本次返回；目前只有相册多选态会消费。 */
    private fun handleTabBackPress(): Boolean {
        val visible = tabFragments[currentTab]
        return (visible as? TransferFragment)?.handleBackPress() == true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenTab(intent)
    }

    private fun handleOpenTab(intent: Intent?) {
        val tab = intent?.getIntExtra(EXTRA_OPEN_TAB, -1) ?: return
        if (tab in TAB_TAGS.indices) switchToTab(tab, immediate = false)
    }

    private fun setupFragments() {
        val manager = supportFragmentManager
        val factories: List<() -> Fragment> = listOf(::DashboardFragment, ::TransferFragment, ::RemoteFragment, ::SettingsFragment)
        val transaction = manager.beginTransaction()
        tabFragments = TAB_TAGS.mapIndexed { index, tag ->
            val fragment = manager.findFragmentByTag(tag) ?: factories[index]().also {
                transaction.add(R.id.fragmentContainer, it, tag)
            }
            if (index == currentTab) transaction.show(fragment) else transaction.hide(fragment)
            fragment
        }
        transaction.commit()
    }

    private fun setupNavigation() {
        tabViews = listOf(binding.tabDashboard, binding.tabTransfer, binding.tabRemote, binding.tabSettings)
        tabIcons = listOf(binding.iconDashboard, binding.iconTransfer, binding.iconRemote, binding.iconSettings)
        tabLabels = listOf(binding.labelDashboard, binding.labelTransfer, binding.labelRemote, binding.labelSettings)

        tabViews.forEachIndexed { index, view ->
            view.contentDescription = tabLabels[index].text
            view.isFocusable = true
            view.pressEffect()
            view.setOnClickListener { switchToTab(index) }
            ViewCompat.setAccessibilityDelegate(view, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            })
        }
        applyTabStyle(currentTab)
    }

    /** 供 Fragment 快捷入口跳转 Tab */
    fun switchToTab(index: Int, immediate: Boolean = true) {
        if (index !in tabFragments.indices || supportFragmentManager.isStateSaved) return
        if (index != currentTab) {
            switchFragment(tabFragments[index], immediate)
            currentTab = index
        }
        applyTabStyle(index)
        // 切页时 dock 底下的内容整体换掉，玻璃纹理要作废重采
        dockBackdrop?.invalidate()
        // 再补一次：上面那次采到的是淡入淡出的中间态，过渡结束后要对齐到新页面
        binding.root.removeCallbacks(recaptureDockBackdrop)
        binding.root.postDelayed(recaptureDockBackdrop, DOCK_RECAPTURE_MS)
    }

    /** 选中态：胶囊底 + 实心图标 + 加粗文字；未选中：线性图标 + 常规字重、无底 */
    private fun applyTabStyle(active: Int) {
        val activeColor = ContextCompat.getColor(this, R.color.nav_active_icon)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
        for (i in tabViews.indices) {
            val selected = i == active
            tabViews[i].isSelected = selected
            // 只靠"实心图标 + 加粗"区分选中，在悬浮玻璃上层级感不够（看起来像四个都能按
            // 但不知道当前在哪个）；补一枚胶囊底，位置一眼可读，按压时它跟着一起缩放
            tabViews[i].setBackgroundResource(
                if (selected) R.drawable.bg_nav_selected else 0,
            )
            tabIcons[i].setImageResource(if (selected) iconsFilled[i] else iconsLine[i])
            tabIcons[i].setColorFilter(if (selected) activeColor else inactiveColor)
            tabLabels[i].setTextColor(if (selected) activeColor else inactiveColor)
            tabLabels[i].typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun switchFragment(target: Fragment, synchronous: Boolean) {
        val activeFragment = tabFragments[currentTab]
        // Tab 切换立即换页：不再给旧页 250ms 淡出。旧页在屏幕上多留那一小段就是走查里
        // "点了没反应 / 切换有延迟"的直接来源；覆盖式内容区下淡入还会透出白底，更像闪。
        //
        // `synchronous` 只给用户点击的切换用（commitNow：这一帧就执行掉，不等下一帧）。
        // 冷启动深链走异步 commit —— 那时四个 Fragment 都还没测量，同步执行等于把它们的
        // 创建全塞进首帧，是白白多出来的启动开销。
        val tx = supportFragmentManager.beginTransaction()
            .hide(activeFragment)
            .show(target)
        if (synchronous) tx.commitNow() else tx.commit()
    }

    private fun checkPermissionsAndStart(requestMissing: Boolean) {
        val requiredPermissions = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED) {
                requiredPermissions.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
                requiredPermissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
                requiredPermissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                requiredPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (requiredPermissions.isNotEmpty()) {
            if (requestMissing) permissionLauncher.launch(requiredPermissions.toTypedArray())
        } else {
            onPermissionsGranted()
        }
    }

    private fun onPermissionsGranted() {
        maybePromptBackgroundRun()
        startConnectionService()
    }

    /**
     * 首次启动的后台运行授权询问。
     *
     * 旧版每次启动只要没豁免就拉起系统电池优化弹窗，用户拒绝后下次启动还会被拦；
     * 现在只在**第一次**启动问一次，拒绝后不再自动弹，入口让给设置页的开关。
     * 标记在弹窗前写入，Activity 重建/旋转不会重复弹。
     */
    private fun maybePromptBackgroundRun() {
        if (settings.backgroundRunPromptShown) return
        val powerManager = getSystemService(PowerManager::class.java)
        val alreadyAllowed = powerManager?.isIgnoringBatteryOptimizations(packageName) == true
        settings.backgroundRunPromptShown = true
        if (alreadyAllowed) return
        NlGlass.dialog(this)
            .setTitle("允许后台运行")
            .setMessage(
                "为了在息屏或切到其他应用时继续下载照片、保持相机连接，" +
                    "请允许 N-Link 在后台运行。\n\n" +
                    "选择「暂不」后不再自动提示；以后可在「设置 → 通用设置 → 后台运行」中开启。"
            )
            .setPositiveButton("允许") { _, _ -> requestBatteryOptimizationExemption() }
            .setNegativeButton("暂不", null)
            .show()
    }

    private fun requestBatteryOptimizationExemption() {
        val powerManager = getSystemService(PowerManager::class.java)
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) return
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (e: Exception) {
            Timber.tag(TAG).w("Cannot request battery optimization: ${e.message}")
        }
    }

    private fun startConnectionService() {
        ContextCompat.startForegroundService(this, Intent(this, ConnectionService::class.java))
        Timber.tag(TAG).i("ConnectionService started")
    }

    /**
     * 启动自动检查更新（PRD 夸克网盘更新通道 §4.5）。
     *
     * - 每进程一次：onCreate 触发，与主界面加载并行，不阻塞首帧
     * - 有新版本 → 等主界面 resumed 后弹更新弹窗（UpdatePrompt 内置防重入，
     *   与设置页手动检查互不叠加）；已是最新 → 静默；失败 → 只记日志不打扰
     */
    private fun maybeAutoCheckUpdate() {
        if (autoCheckStarted) return
        autoCheckStarted = true
        eventLogger.event("update_check", "action" to "auto_start")
        lifecycleScope.launch {
            val result = updateChecker.check(BuildConfig.VERSION_NAME)
            if (isFinishing || isDestroyed) return@launch
            when (result) {
                is UpdateResult.Available -> {
                    eventLogger.event(
                        "update_check",
                        "action" to "auto_available",
                        "tag" to result.versionLabel
                    )
                    // 检查完成时通常早已 resumed；withResumed 仅防御离线短路等极快返回
                    lifecycle.withResumed {
                        UpdatePrompt.showIfNotShowing(this@MainActivity, eventLogger, result)
                    }
                }

                UpdateResult.UpToDate -> eventLogger.event(
                    "update_check",
                    "action" to "auto_up_to_date",
                    "current" to BuildConfig.VERSION_NAME
                )

                is UpdateResult.Failed -> eventLogger.event(
                    "update_check",
                    "action" to "auto_failed",
                    "reason" to result.reason.name
                )
            }
        }
    }
}
