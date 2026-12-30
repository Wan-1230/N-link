package com.nikonlink.app.shared.ui.widget

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import com.nikonlink.app.R

/**
 * 工具栏条目（飓风相机参考图 060/067）：图标 + 状态角标 + 标签竖排。
 * 角标用于 A（自动）/ ON（开启）/ 当前模式缩写；关闭态整体置灰。
 */
class ToolItemView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val iconView = ImageView(context)
    private val badgeView = TextView(context)
    private val labelView = TextView(context)
    private var toggleState: Boolean? = null

    // 角标走中性白：强调色只留给「当前值/激活态」的读数控件（刻度尺/分段/跟焦轮），
    // 工具栏角标属于常驻装饰，上色会让底部整片发花
    private val labelOn = 0xE6FFFFFF.toInt()
    private val labelOff = 0xB3FFFFFF.toInt()

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        iconView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        badgeView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        labelView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        applyMetrics()

        val iconBox = FrameLayout(context)
        iconView.layoutParams = FrameLayout.LayoutParams(iconSide, iconSide).apply {
            gravity = Gravity.CENTER
        }
        badgeView.textSize = 9f
        badgeView.setTypeface(badgeView.typeface, android.graphics.Typeface.BOLD)
        badgeView.setTextColor(labelOn)
        badgeView.visibility = GONE
        badgeView.layoutParams = FrameLayout.LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.END }
        iconBox.addView(iconView)
        iconBox.addView(badgeView)
        addView(iconBox, LayoutParams(LayoutParams.WRAP_CONTENT, iconBoxH))

        labelView.textSize = 11f
        labelView.gravity = Gravity.CENTER
        labelView.setTextColor(labelOn)
        labelView.layoutParams = LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(2f) }
        addView(labelView)

        val ta = context.obtainStyledAttributes(attrs, R.styleable.ToolItemView)
        val icon = ta.getResourceId(R.styleable.ToolItemView_toolIcon, 0)
        if (icon != 0) iconView.setImageResource(icon)
        labelView.text = ta.getString(R.styleable.ToolItemView_toolLabel).orEmpty()
        contentDescription = labelView.text
        ta.recycle()
        iconView.setColorFilter(labelOn)
        applyMetrics()
    }

    /**
     * 按当前配置档重贴内部尺寸（`lv_tool_pad_* / lv_tool_icon_*`，横屏见 values-land）。
     *
     * 为什么要有这个方法：全屏监看页内旋屏不重建视图（`LiveViewActivity` 声明了
     * `configChanges`，而重建会牵动取流宿主的 attach/detach → 有黑屏风险），
     * 于是资源已经换成横屏档、控件里却还是竖屏算好的像素。init 只在构造时读一次，
     * 配置变化后必须自己再贴一遍，否则横屏的工具行还是 55dp 高。
     */
    fun applyMetrics() {
        minimumWidth = resources.getDimensionPixelSize(R.dimen.touch_target_min)
        minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_target_min)
        labelView.setTextSize(
            android.util.TypedValue.COMPLEX_UNIT_PX,
            resources.getDimension(R.dimen.liveview_tool_text)
        )
        badgeView.textSize = 9f
        setPadding(0, toolPadTop, 0, toolPadBottom)
        if (iconView.layoutParams != null) {
            iconView.layoutParams = FrameLayout.LayoutParams(iconSide, iconSide).apply {
                gravity = Gravity.CENTER
            }
        }
        getChildAt(0)?.let { box ->
            box.minimumWidth = iconSide
            box.layoutParams = box.layoutParams.apply {
                // Badge text follows fontScale and can be taller than the icon.
                height = maxOf(iconBoxH, badgeView.lineHeight)
            }
        }
        requestLayout()
    }

    private val toolPadTop get() = resources.getDimensionPixelSize(R.dimen.lv_tool_pad_top)
    private val toolPadBottom get() = resources.getDimensionPixelSize(R.dimen.lv_tool_pad_bottom)
    private val iconSide get() = resources.getDimensionPixelSize(R.dimen.lv_tool_icon_h)
    private val iconBoxH get() = resources.getDimensionPixelSize(R.dimen.lv_tool_icon_box_h)

    /**
     * @param badge 角标文本（A / ON / 模式缩写），null 或空串不显示
     * @param active 功能开启态：false 时图标与标签置灰
     */
    fun setState(badge: String?, active: Boolean, toggle: Boolean = false) {
        toggleState = active.takeIf { toggle }
        if (badge.isNullOrBlank()) {
            badgeView.visibility = GONE
        } else {
            badgeView.text = badge
            badgeView.visibility = VISIBLE
        }
        val tint = if (active) labelOn else labelOff
        labelView.setTextColor(if (active) labelOn else labelOff)
        iconView.setColorFilter(tint)
        iconView.alpha = if (active) 1f else 0.6f
        val state = when (badge) {
            "A" -> context.getString(R.string.liveview_mode_auto)
            "M" -> context.getString(R.string.liveview_mode_manual)
            "ON", null, "" -> if (toggle) {
                context.getString(if (active) R.string.liveview_enabled else R.string.liveview_disabled)
            } else null
            else -> badge
        }
        ViewCompat.setStateDescription(this, state)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Button::class.java.name
        info.isCheckable = toggleState != null
        info.isChecked = toggleState == true
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
}
