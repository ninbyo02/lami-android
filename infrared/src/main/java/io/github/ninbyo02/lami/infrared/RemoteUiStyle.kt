package io.github.ninbyo02.lami.infrared

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView

/** Material color roles captured from LAMI's active Compose theme, without a Compose dependency. */
data class RemoteUiPalette(
    val background: Int,
    val surface: Int,
    /** The filled Card container: MaterialTheme.colorScheme.surfaceContainerHighest. */
    val surfaceContainer: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val primary: Int,
    val onPrimary: Int,
    val primaryContainer: Int,
    val onPrimaryContainer: Int,
    val outline: Int,
    val outlineVariant: Int,
    val error: Int,
    val onError: Int,
    val errorContainer: Int,
    val onErrorContainer: Int,
    val isDark: Boolean,
)

/** Native counterparts to SettingsTopAppBar, Material medium cards and readable body text. */
class RemoteUiStyle(private val context: Context) {
    val colors: RemoteUiPalette = palette(context)

    fun topBar(title: String, action: View? = null, onBack: () -> Unit): View = LinearLayout(context).apply {
        tag = "remote-ui-top-bar"; orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(colors.surface)
        layoutParams = LinearLayout.LayoutParams(-1, dp(48))
        addView(ImageButton(context).apply {
            tag = "remote-ui-back"; contentDescription = "戻る"
            setImageDrawable(NavigationDrawable(colors.onSurface, back = true))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = ripple(Color.TRANSPARENT, null, 24)
            setOnClickListener { onBack() }
        }, LinearLayout.LayoutParams(dp(56), dp(48)))
        addView(text(title, 22).apply {
            tag = "remote-ui-title"; setSingleLine(true); ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, dp(12), 0)
        }, LinearLayout.LayoutParams(0, -1, 1f))
        action?.let {
            addView(it, LinearLayout.LayoutParams(-2, -1).apply { marginEnd = dp(8) })
        }
    }

    fun text(value: String, size: Int = 14, bold: Boolean = false): TextView = TextView(context).apply {
        text = value; textSize = size.toFloat(); setTextColor(colors.onSurface)
        typeface = Typeface.create(if (bold || size <= 14) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        gravity = Gravity.CENTER_VERTICAL
        if (size <= 16) setLineSpacing((sp(22) - paint.fontSpacing).coerceAtLeast(0f), 1f)
        setPadding(0, dp(5), 0, dp(5))
    }

    fun button(value: String, onClick: () -> Unit): Button = Button(context).apply {
        text = value; contentDescription = value; isAllCaps = false
        textSize = 14f; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        minHeight = dp(48); minimumHeight = dp(48); minWidth = 0; minimumWidth = 0
        gravity = Gravity.CENTER; setPadding(dp(16), dp(10), dp(16), dp(10))
        setOnClickListener { onClick() }
        secondary(this)
    }

    fun primary(button: Button): Button = decorate(button, colors.primary, colors.onPrimary, null)
    fun secondary(button: Button): Button = decorate(button, colors.surface, colors.primary, colors.outline)
    fun quiet(button: Button): Button = decorate(button, Color.TRANSPARENT, colors.primary, null)

    private fun decorate(button: Button, fill: Int, foreground: Int, stroke: Int?): Button = button.apply {
        backgroundTintList = null
        stateListAnimator = null; elevation = 0f
        background = ripple(fill, stroke, 24)
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(alpha(colors.onSurface, 0.38f), foreground)))
        minHeight = dp(48); minimumHeight = dp(48)
    }

    fun styleField(field: EditText): EditText = field.apply {
        setTextColor(colors.onSurface); setHintTextColor(alpha(colors.onSurfaceVariant, 0.75f))
        textSize = 16f; minHeight = dp(56); setPadding(dp(16), dp(12), dp(16), dp(12))
        backgroundTintList = null
        background = fieldBackground()
    }

    fun styleSpinner(spinner: Spinner): Spinner = spinner.apply {
        minimumHeight = dp(56); setPadding(dp(12), dp(4), dp(40), dp(4))
        backgroundTintList = null
        background = LayerDrawable(arrayOf(fieldBackground(), NavigationDrawable(colors.onSurfaceVariant, back = false))).apply {
            setLayerSize(1, dp(24), dp(24)); setLayerGravity(1, Gravity.END or Gravity.CENTER_VERTICAL)
            setLayerInsetEnd(1, dp(12))
        }
        setPopupBackgroundDrawable(ColorDrawable(colors.surface))
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            (selectedView as? TextView)?.let { selected ->
                selected.setTextColor(colors.onSurface)
                if (selected.textSize != sp(14)) selected.textSize = 14f
            }
        }
    }

    /** Returns the card panel so existing visibility and population logic remains unchanged. */
    fun card(parent: LinearLayout, title: String, block: (LinearLayout) -> Unit): LinearLayout {
        val panel = LinearLayout(context).apply {
            tag = "remote-ui-card"; orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = shape(colors.surfaceContainer, null, 12)
        }
        panel.addView(text(title, 16, true))
        block(panel)
        parent.addView(panel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        return panel
    }

    private fun fieldBackground(): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(colors.surface, colors.primary, 4, 2))
        addState(intArrayOf(), shape(colors.surface, colors.outline, 4))
    }

    private fun ripple(fill: Int, stroke: Int?, radius: Int): Drawable =
        // Select enabled state at the outer level, including when an attached button changes role.
        StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(alpha(colors.onSurface, 0.08f), null, radius))
            addState(intArrayOf(), RippleDrawable(ColorStateList.valueOf(alpha(colors.primary, 0.12f)),
                shape(fill, stroke, radius), shape(Color.WHITE, null, radius)))
        }

    private fun shape(fill: Int, stroke: Int?, radius: Int, width: Int = 1) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(width), it) }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()
    private fun sp(value: Int): Float = android.util.TypedValue.applyDimension(
        android.util.TypedValue.COMPLEX_UNIT_SP, value.toFloat(), context.resources.displayMetrics)

    private class NavigationDrawable(color: Int, private val back: Boolean) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        override fun draw(canvas: Canvas) {
            val width = bounds.width().toFloat(); val height = bounds.height().toFloat()
            paint.strokeWidth = minOf(width, height) / 12f
            val path = Path()
            if (back) {
                path.moveTo(width * 0.5f, height * 0.2f); path.lineTo(width * 0.2f, height * 0.5f)
                path.lineTo(width * 0.5f, height * 0.8f)
                path.moveTo(width * 0.2f, height * 0.5f); path.lineTo(width * 0.85f, height * 0.5f)
            } else {
                path.moveTo(width * 0.3f, height * 0.4f); path.lineTo(width * 0.5f, height * 0.6f)
                path.lineTo(width * 0.7f, height * 0.4f)
            }
            canvas.save(); canvas.translate(bounds.left.toFloat(), bounds.top.toFloat()); canvas.drawPath(path, paint); canvas.restore()
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Android") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = 24
        override fun getIntrinsicHeight(): Int = 24
    }

    companion object {
        private const val EXTRA_PALETTE = "io.github.ninbyo02.lami.infrared.UI_PALETTE_V1"

        /** Call before super.onCreate so framework dialogs, popups and controls use the same mode. */
        fun prepare(activity: Activity) {
            activity.setTheme(if (palette(activity).isDark) R.style.InfraredRemoteTheme_Dark else R.style.InfraredRemoteTheme_Light)
        }

        fun withPalette(intent: Intent, colors: RemoteUiPalette): Intent = intent.putExtra(EXTRA_PALETTE, intArrayOf(
            if (colors.isDark) 1 else 0, colors.background, colors.surface, colors.surfaceContainer, colors.onSurface,
            colors.onSurfaceVariant, colors.primary, colors.onPrimary, colors.primaryContainer, colors.onPrimaryContainer,
            colors.outline, colors.outlineVariant, colors.error, colors.onError, colors.errorContainer, colors.onErrorContainer,
        ))

        fun inherit(intent: Intent, context: Context): Intent = withPalette(intent, palette(context))

        @Suppress("DEPRECATION")
        fun applyWindow(activity: Activity) {
            val colors = palette(activity)
            activity.window.setBackgroundDrawable(ColorDrawable(colors.background))
            activity.window.statusBarColor = colors.background
            activity.window.navigationBarColor = colors.background
            val flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            activity.window.decorView.systemUiVisibility = if (colors.isDark)
                activity.window.decorView.systemUiVisibility and flags.inv()
            else activity.window.decorView.systemUiVisibility or flags
            if (Build.VERSION.SDK_INT >= 30) {
                val appearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                activity.window.insetsController?.setSystemBarsAppearance(if (colors.isDark) 0 else appearance, appearance)
            }
        }

        private fun palette(context: Context): RemoteUiPalette {
            var current: Context = context
            while (current is ContextWrapper && current !is Activity && current.baseContext !== current) current = current.baseContext
            val values = (current as? Activity)?.intent?.getIntArrayExtra(EXTRA_PALETTE)
            if (values?.size == 16 && values[0] in 0..1) return RemoteUiPalette(
                values[1], values[2], values[3], values[4], values[5], values[6], values[7], values[8], values[9],
                values[10], values[11], values[12], values[13], values[14], values[15], values[0] == 1)
            return if (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
                darkPalette else lightPalette
        }

        private fun alpha(color: Int, alpha: Float): Int = (color and 0x00FFFFFF) or ((Color.alpha(color) * alpha).toInt() shl 24)
        private val lightPalette = RemoteUiPalette(
            0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 0xFFE6E0E9.toInt(), 0xFF1F1F1F.toInt(), 0xFF49454F.toInt(),
            0xFF6650A4.toInt(), 0xFFFFFFFF.toInt(), 0xFFEADDFF.toInt(), 0xFF21005D.toInt(), 0xFF79747E.toInt(),
            0xFFCAC4D0.toInt(), 0xFFB3261E.toInt(), 0xFFFFFFFF.toInt(), 0xFFF9DEDC.toInt(), 0xFF410E0B.toInt(), false)
        private val darkPalette = RemoteUiPalette(
            0xFF141218.toInt(), 0xFF141218.toInt(), 0xFF36343B.toInt(), 0xFFE6E0E9.toInt(), 0xFFCAC4D0.toInt(),
            0xFFD0BCFF.toInt(), 0xFF381E72.toInt(), 0xFF4F378B.toInt(), 0xFFEADDFF.toInt(), 0xFF938F99.toInt(),
            0xFF49454F.toInt(), 0xFFF2B8B5.toInt(), 0xFF601410.toInt(), 0xFF8C1D18.toInt(), 0xFFF9DEDC.toInt(), true)
    }
}
