package io.github.ninbyo02.lami.infrared

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** HK9488 handset order, with phone-sized touch targets and no simulated channel slider. */
internal fun panasonicLightingRemoteView(
    context: Context,
    layout: RemoteLayout,
    createKey: (RemoteLayoutKey) -> Button,
): LinearLayout {
    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun caption(value: String, size: Float) = TextView(context).apply {
        text = value; textSize = size; gravity = Gravity.CENTER
        setTextColor(Color.rgb(73, 72, 61))
    }
    val keys = layout.rows.flatMap { it.keys }.filterIsInstance<RemoteLayoutKey.Panasonic>()
        .associateBy { it.operation }
    fun control(operation: PanasonicLightingOperation) = createKey(checkNotNull(keys[operation]))
    val body = column().apply {
        tag = "panasonic-hk9488-layout"
        contentDescription = "Panasonic HK9488のリモコン配置"
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        setPadding(dp(20), dp(22), dp(20), dp(20))
        background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.rgb(244, 241, 222), Color.rgb(251, 249, 234), Color.rgb(238, 235, 215))).apply {
            cornerRadius = dp(26).toFloat()
            setStroke(dp(1), Color.rgb(206, 202, 180))
        }
    }
    val power = LinearLayout(context).apply {
        tag = "remote-row:lighting-power"; gravity = Gravity.CENTER_VERTICAL
        addView(control(PanasonicLightingOperation.PREFERRED_ON), LinearLayout.LayoutParams(dp(86), dp(86)))
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        addView(control(PanasonicLightingOperation.OFF), LinearLayout.LayoutParams(dp(68), dp(68)).apply {
            setMargins(dp(4), 0, dp(8), 0)
        })
    }
    body.addView(power, LinearLayout.LayoutParams(-1, -2))
    val brightness = LinearLayout(context).apply {
        tag = "remote-row:lighting-brightness"; gravity = Gravity.RIGHT
        val rocker = column().apply {
            tag = "lighting-brightness-rocker"
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.rgb(209, 207, 190)); cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.rgb(166, 165, 148))
            }
            addView(control(PanasonicLightingOperation.BRIGHTER), LinearLayout.LayoutParams(-1, dp(66)))
            addView(View(context).apply { setBackgroundColor(Color.rgb(190, 189, 172)) },
                LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(dp(8), 0, dp(8), 0) })
            addView(control(PanasonicLightingOperation.DIMMER), LinearLayout.LayoutParams(-1, dp(66)))
        }
        addView(rocker, LinearLayout.LayoutParams(dp(84), -2))
    }
    body.addView(brightness, LinearLayout.LayoutParams(-1, -2).apply {
        setMargins(0, dp(12), 0, dp(22))
    })
    val daily = LinearLayout(context).apply {
        tag = "remote-row:lighting-daily"; gravity = Gravity.CENTER_VERTICAL
        listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.NIGHT_LIGHT,
            PanasonicLightingOperation.SLEEP_30).forEach { operation ->
            addView(control(operation), LinearLayout.LayoutParams(0, dp(64), 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            })
        }
    }
    body.addView(daily, LinearLayout.LayoutParams(-1, -2))
    body.addView(View(context).apply { setBackgroundColor(Color.rgb(214, 210, 189)) },
        LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(0, dp(24), 0, dp(18)) })
    body.addView(caption("Panasonic", 20f).apply { setTypeface(typeface, Typeface.BOLD) })
    body.addView(caption("HK9488  ·  照明", 13f).apply { setPadding(0, dp(4), 0, 0) })
    return body
}
