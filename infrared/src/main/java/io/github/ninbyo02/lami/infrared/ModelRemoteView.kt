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

/** Native, accessible controls in handset order. A photograph is never used as a hit-test map. */
internal fun modelRemoteView(
    context: Context,
    layout: RemoteLayout,
    createKey: (RemoteLayoutKey) -> Button,
): LinearLayout {
    if (layout.model == RemoteModel.PANASONIC_HK9488) {
        return panasonicLightingRemoteView(context, layout, createKey)
    }
    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun caption(value: String) = TextView(context).apply {
        text = value
        gravity = Gravity.CENTER
        textSize = 12f
        setTextColor(Color.rgb(203, 209, 213))
        setPadding(0, dp(4), 0, dp(4))
    }
    val body = column().apply {
        contentDescription = layout.model.manufacturer + " " + layout.model.modelName + "のリモコン配置"
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        setPadding(dp(10), dp(16), dp(10), dp(18))
        background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.rgb(34, 39, 43), Color.rgb(17, 20, 23), Color.rgb(37, 42, 46))).apply {
            cornerRadius = dp(26).toFloat()
            setStroke(dp(1), Color.rgb(80, 88, 93))
        }
    }
    fun row(row: RemoteLayoutRow, height: Int = 52): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        tag = "remote-row:" + row.id
        row.keys.forEach { key ->
            val view = if (key == null) View(context) else createKey(key)
            addView(view, LinearLayout.LayoutParams(0, dp(height), 1f).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            })
        }
    }
    var index = 0
    while (index < layout.rows.size) {
        val current = layout.rows[index]
        when (current.kind) {
            RemoteLayoutRowKind.DIRECTION_PAD -> {
                val group = layout.rows.drop(index).takeWhile { it.kind == RemoteLayoutRowKind.DIRECTION_PAD }
                val pad = column().apply {
                    setPadding(dp(7), dp(7), dp(7), dp(7))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.rgb(47, 53, 58))
                        setStroke(dp(2), Color.rgb(98, 107, 113))
                    }
                }
                group.forEach { pad.addView(row(it, 58)) }
                val width = minOf(dp(240), context.resources.displayMetrics.widthPixels - dp(100))
                body.addView(pad, LinearLayout.LayoutParams(width, -2).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    setMargins(0, dp(8), 0, dp(8))
                })
                index += group.size
            }
            RemoteLayoutRowKind.VOLUME_CHANNEL -> {
                val group = layout.rows.drop(index).takeWhile { it.kind == RemoteLayoutRowKind.VOLUME_CHANNEL }
                val keys = group.flatMap { it.keys }.filterIsInstance<RemoteLayoutKey.Sony>()
                    .associateBy { it.operation }
                val rockers = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
                fun rocker(up: SonyTvOperation, down: SonyTvOperation, label: String) = column().apply {
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(45, 51, 56)); cornerRadius = dp(22).toFloat()
                        setStroke(dp(1), Color.rgb(102, 112, 119))
                    }
                    setPadding(dp(2), dp(3), dp(2), dp(3))
                    keys[up]?.let { addView(createKey(it), LinearLayout.LayoutParams(-1, dp(60))) }
                    addView(caption(label))
                    keys[down]?.let { addView(createKey(it), LinearLayout.LayoutParams(-1, dp(60))) }
                }
                rockers.addView(rocker(SonyTvOperation.VOLUME_UP, SonyTvOperation.VOLUME_DOWN, "音量"),
                    LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
                val middle = column().apply {
                    gravity = Gravity.CENTER
                    keys[SonyTvOperation.MUTE]?.let { addView(createKey(it), LinearLayout.LayoutParams(-1, dp(52))) }
                }
                rockers.addView(middle, LinearLayout.LayoutParams(0, -1, .85f).apply { setMargins(dp(4), 0, dp(4), 0) })
                rockers.addView(rocker(SonyTvOperation.CHANNEL_UP, SonyTvOperation.CHANNEL_DOWN, "チャンネル"),
                    LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
                body.addView(rockers, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(8), 0, dp(8)) })
                index += group.size
            }
            RemoteLayoutRowKind.BUTTONS, RemoteLayoutRowKind.BRIGHTNESS_ROCKER -> {
                if (current.id == "power") {
                    val power = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; tag = "remote-row:power" }
                    current.keys.forEachIndexed { position, key ->
                        if (position > 0) power.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                        if (key != null) power.addView(createKey(key), LinearLayout.LayoutParams(dp(62), dp(56)))
                    }
                    body.addView(power, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                } else if (current.id == "television") {
                    current.keys.filterNotNull().forEach { key ->
                        body.addView(createKey(key), LinearLayout.LayoutParams(dp(76), dp(58)).apply {
                            gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, dp(7), 0, dp(7))
                        })
                    }
                } else {
                    body.addView(row(current, if (current.id == "voice-data") 64 else 50))
                }
                index++
            }
        }
    }
    body.addView(caption(layout.model.manufacturer).apply {
        textSize = 20f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(22), 0, dp(6))
    })
    body.addView(caption(layout.model.modelName))
    return body
}
