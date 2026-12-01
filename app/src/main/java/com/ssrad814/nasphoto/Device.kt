package com.ssrad814.nasphoto

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.util.AttributeSet
import android.widget.FrameLayout

/** テレビ（リモコン操作）か、タブレット（タッチ操作）か */
object Device {
    @Volatile
    private var tv: Boolean? = null

    fun isTv(c: Context): Boolean {
        tv?.let { return it }
        val ui = c.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val pm = c.packageManager
        val result = ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            pm.hasSystemFeature("amazon.hardware.fire_tv") ||
            pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        tv = result
        return result
    }
}

/** 幅に合わせて 16:9 の高さになる枠（画面を回転しても崩れない） */
class AspectFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = w * 9 / 16
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }
}
