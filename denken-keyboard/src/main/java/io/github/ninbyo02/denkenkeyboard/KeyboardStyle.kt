package io.github.ninbyo02.denkenkeyboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.Button

internal object KeyboardStyle {
    val ink = Color.rgb(31, 47, 65)
    val muted = Color.rgb(91, 108, 126)
    val accent = Color.rgb(8, 127, 117)
    val background = Color.rgb(235, 240, 245)
    val page = Color.rgb(245, 247, 250)
    val symbol = Color.rgb(218, 239, 234)
    val variable = Color.rgb(231, 231, 247)
    val action = Color.rgb(215, 225, 236)

    fun dp(context: Context, value: Int) = (context.resources.displayMetrics.density * value).toInt()

    fun rounded(context: Context, color: Int, radius: Int = 12) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(context, radius).toFloat()
    }

    fun button(context: Context, label: String, fill: Int, size: Float = 18f): Button = Button(context).apply {
        text = label
        textSize = size
        setTextColor(ink)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isAllCaps = false
        isFocusable = false
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(context, 3), 0, dp(context, 3), 0)
        gravity = Gravity.CENTER
        includeFontPadding = false
        background = RippleDrawable(ColorStateList.valueOf(0x22087F75), rounded(context, fill), null)
        stateListAnimator = null
    }
}
