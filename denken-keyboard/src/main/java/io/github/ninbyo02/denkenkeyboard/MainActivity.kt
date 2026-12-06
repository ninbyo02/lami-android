package io.github.ninbyo02.denkenkeyboard

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var preferences: KeyboardPreferences
    private lateinit var status: TextView
    private lateinit var editor: EditText
    private lateinit var asciiSwitch: Switch
    private lateinit var enableButton: android.widget.Button
    private val optionsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "ascii") asciiSwitch.isChecked = preferences.notation == Notation.ASCII
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferences = KeyboardPreferences(this)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(KeyboardStyle.page)
            isFillViewport = true
            clipToPadding = false
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isFocusableInTouchMode = true
            setPadding(dp(22), dp(22), dp(22), dp(24))
        }
        scroll.addView(body)
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                // Resize the practice viewport as the edge-to-edge IME opens,
                // so ScrollView can keep the focused equation above the keys.
                val ime = insets.getInsets(WindowInsets.Type.ime())
                (view.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                    val bottom = (ime.bottom - bars.bottom).coerceAtLeast(0)
                    if (params.bottomMargin != bottom) {
                        params.bottomMargin = bottom
                        view.layoutParams = params
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(scroll)

        body.addView(text("電験のための、数式入力。", 12f, KeyboardStyle.accent, bold = true))
        body.addView(text("電験キーボード", 28f, KeyboardStyle.ink, bold = true), spaced(8, 8))
        body.addView(text("数字も、変数も、ルートも。\n学習メモやチャットに、途中式をすばやく。", 14f), spaced(0, 18))

        val setup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = KeyboardStyle.rounded(this@MainActivity, Color.WHITE, 16)
        }
        status = text("", 13f, KeyboardStyle.accent, bold = true).apply { id = R.id.keyboard_status }
        setup.addView(status)
        val actions = LinearLayout(this)
        enableButton = KeyboardStyle.button(this, "① 有効にする", KeyboardStyle.symbol, 14f).apply {
            setOnClickListener { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
        }
        actions.addView(enableButton, equalButton())
        actions.addView(KeyboardStyle.button(this, "② 選択する", KeyboardStyle.action, 14f).apply {
            setOnClickListener { getSystemService(InputMethodManager::class.java).showInputMethodPicker() }
        }, equalButton())
        setup.addView(actions, spaced(8, 0, 48))
        body.addView(setup, spaced(0, 20))

        val practiceHeader = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        practiceHeader.addView(text("試し書き", 17f, KeyboardStyle.ink, bold = true), LinearLayout.LayoutParams(0, dp(40), 1f))
        practiceHeader.addView(KeyboardStyle.button(this, "消去", KeyboardStyle.page, 13f).apply {
            setOnClickListener { editor.text.clear(); focusEditor() }
        }, LinearLayout.LayoutParams(dp(60), dp(40)))
        body.addView(practiceHeader)
        editor = EditText(this).apply {
            id = R.id.practice_editor
            hint = "ここをタップして入力\n例：V = √(R² + X²) × I"
            textSize = 18f
            typeface = Typeface.MONOSPACE
            setTextColor(KeyboardStyle.ink)
            setHintTextColor(KeyboardStyle.muted)
            gravity = Gravity.TOP or Gravity.START
            textDirection = View.TEXT_DIRECTION_LTR
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minLines = 3
            maxLines = 8
            background = KeyboardStyle.rounded(this@MainActivity, Color.WHITE)
            contentDescription = "数式の試し書き"
        }
        body.addView(editor, spaced(4, 10))
        body.addView(text("√・( )・関数は括弧の中から入力できます。\n式を選択して√を押すと、その式を囲みます。", 12f), spaced(0, 14))

        val samples = LinearLayout(this)
        listOf("三相電力", "インピーダンス").forEachIndexed { index, label ->
            samples.addView(KeyboardStyle.button(this, label, KeyboardStyle.symbol, 12f).apply {
                setOnClickListener {
                    val ascii = preferences.notation == Notation.ASCII
                    val sample = if (index == 0) {
                        if (ascii) "P = sqrt(3) * V * I * cos(theta)" else "P = √3 × V × I × cos(θ)"
                    } else {
                        if (ascii) "Z = sqrt(R^2 + X^2)" else "Z = √(R² + X²)"
                    }
                    editor.text.insert(editor.selectionStart.coerceAtLeast(0), sample)
                    focusEditor()
                }
            }, equalButton())
        }
        body.addView(samples, spaced(0, 4, 44))
        body.addView(text("三相電力の例：平衡三相の有効電力。Vは線間電圧、Iは線電流。", 11f), spaced(0, 14))

        asciiSwitch = Switch(this).apply {
            setText(R.string.ascii_option)
            textSize = 14f
            setTextColor(KeyboardStyle.ink)
            isChecked = preferences.notation == Notation.ASCII
            setOnCheckedChangeListener { _, checked -> preferences.notation = if (checked) Notation.ASCII else Notation.SYMBOLS }
        }
        body.addView(asciiSwitch, spaced(0, 0, 48))
        body.addView(text("√ → sqrt()、× → *、θ → theta、Ω → ohm\n表記の切り替えは、これから入力する文字に適用します。", 12f), spaced(0, 4))
        body.addView(Switch(this).apply {
            setText(R.string.haptics_option)
            textSize = 14f
            setTextColor(KeyboardStyle.ink)
            isChecked = preferences.haptics
            setOnCheckedChangeListener { _, checked -> preferences.haptics = checked }
        }, spaced(0, 8, 48))
        body.addView(text("「日本語↔」をタップして直前のキーボードへ。\n長押しでキーボードの一覧を表示できます。\n入力履歴の保存・通信は行いません。数式はテキストとして入力されます。", 12f), spaced(0, 4))
    }

    override fun onResume() {
        super.onResume()
        val component = ComponentName(this, DenkenInputMethodService::class.java)
        val manager = getSystemService(InputMethodManager::class.java)
        val enabled = manager.enabledInputMethodList.any { it.component == component }
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val active = current == component.flattenToShortString() || current == component.flattenToString()
        status.text = when {
            active -> "● 電験キーボードを使用中です"
            enabled -> "● 有効です。「② 選択する」で切り替え"
            else -> "まずはキーボードを有効にしてください"
        }
        enableButton.isEnabled = !enabled
        enableButton.alpha = if (enabled) 0.45f else 1f
        asciiSwitch.isChecked = preferences.notation == Notation.ASCII
        preferences.register(optionsListener)
    }

    override fun onPause() {
        preferences.unregister(optionsListener)
        super.onPause()
    }

    private fun focusEditor() {
        editor.requestFocus()
        editor.post { getSystemService(InputMethodManager::class.java).showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun text(value: String, size: Float, color: Int = KeyboardStyle.muted, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(dp(3).toFloat(), 1f)
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun spaced(top: Int, bottom: Int, height: Int = LinearLayout.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, if (height < 0) height else dp(height)).apply {
            setMargins(0, dp(top), 0, dp(bottom))
        }

    private fun equalButton() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
        setMargins(dp(2), dp(2), dp(2), dp(2))
    }

    private fun dp(value: Int) = KeyboardStyle.dp(this, value)
}
