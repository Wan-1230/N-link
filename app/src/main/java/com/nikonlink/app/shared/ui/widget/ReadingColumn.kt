package com.nikonlink.app.shared.ui.widget

import android.content.Context
import android.util.AttributeSet
import android.widget.LinearLayout
import com.nikonlink.app.R

/** 在滚动容器内保留手机的可用宽度，平板上限制行长，避免标签与数值相距过远。 */
class ReadingColumn(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limit = resources.getDimensionPixelSize(R.dimen.reading_column_width)
        val available = MeasureSpec.getSize(widthMeasureSpec)
        val capped = when (MeasureSpec.getMode(widthMeasureSpec)) {
            MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST)
            else -> MeasureSpec.makeMeasureSpec(available.coerceAtMost(limit), MeasureSpec.getMode(widthMeasureSpec))
        }
        super.onMeasure(capped, heightMeasureSpec)
    }
}
