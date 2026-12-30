package com.nikonlink.app.shared.ui

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatActivity
import com.nikonlink.app.shared.ui.glass.GlassTokens
import com.nikonlink.app.shared.ui.glass.UiFlags

/** 只覆盖当前界面的字号，让系统继续处理窗口大小、深浅色和更大的字体。 */
abstract class NLinkActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) {
        val base = if (UiFlags.seniorMode(newBase) && !GlassTokens.largeFont(newBase)) {
            val fontConfig = Configuration().apply { fontScale = GlassTokens.LARGE_FONT_SCALE }
            newBase.createConfigurationContext(fontConfig)
        } else {
            newBase
        }
        super.attachBaseContext(base)
    }
}
