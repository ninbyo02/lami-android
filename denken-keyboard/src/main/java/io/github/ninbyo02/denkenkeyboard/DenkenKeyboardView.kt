package io.github.ninbyo02.denkenkeyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView

// Programmatic IME view: its callbacks are supplied by InputMethodService, never XML.
@SuppressLint("ViewConstructor")
class DenkenKeyboardView(
    context: Context,
    private val preferences: KeyboardPreferences,
    private val onKey: (MathKey) -> Unit,
    private val onPicker: () -> Unit,
    private val onSettings: () -> Unit,
    private val onHide: () -> Unit,
    private val onSwitchKeyboard: () -> Unit = onPicker,
) : LinearLayout(context) {
    private var page = KeyboardPage.MATH
    private var uppercase = false
    private val tabs = LinearLayout(context)
    private val keys = LinearLayout(context).apply { orientation = VERTICAL }
    private lateinit var notationButton: Button
    private var repeatingButton: Button? = null
    private var repeatAction: Runnable? = null
    private val compact = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private val rowHeight = if (compact) 36 else 48
    private val optionsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "ascii") render()
    }

    init {
        orientation = VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        setBackgroundColor(KeyboardStyle.background)
        setPadding(dp(4), dp(3), dp(4), dp(5))
        // Android 15+ can draw the IME behind the system navigation buttons.
        setOnApplyWindowInsetsListener { _, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout())
                // With enforced edge-to-edge the IME decor can consume the bar
                // inset without moving this view above it. Read the original
                // bottom inset so the comma/footer stay above three-button nav.
                val bottom = if (android.os.Build.VERSION.SDK_INT >= 35) {
                    maxOf(bars.bottom, rootWindowInsets?.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())?.bottom ?: 0)
                } else bars.bottom
                setPadding(dp(4) + bars.left, dp(3), dp(4) + bars.right, dp(5) + bottom)
            } else {
                @Suppress("DEPRECATION")
                setPadding(dp(4) + insets.systemWindowInsetLeft, dp(3), dp(4) + insets.systemWindowInsetRight, dp(5) + insets.systemWindowInsetBottom)
            }
            insets
        }
        addToolbar()
        addView(tabs, LayoutParams(LayoutParams.MATCH_PARENT, dp(if (compact) 32 else 40)))
        addView(keys, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addFooter()
        render()
    }

    fun reset() {
        stopRepeating()
        page = KeyboardPage.MATH
        uppercase = false
        render()
    }

    fun refresh() = render()

    private fun addToolbar() {
        val bar = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        bar.addView(TextView(context).apply {
            text = "電験キー"
            textSize = 12f
            setTextColor(KeyboardStyle.muted)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        listOf("2", "3").forEach { n ->
            bar.addView(toolButton("√$n", "平方根 $n を入力") {
                onKey(MathKey("√$n", Insertion("√$n"), Insertion("sqrt($n)")))
            }, LayoutParams(dp(44), LayoutParams.MATCH_PARENT))
        }
        notationButton = toolButton("", "記号とASCIIの表記を切り替え") {
            preferences.notation = if (preferences.notation == Notation.SYMBOLS) Notation.ASCII else Notation.SYMBOLS
        }
        bar.addView(notationButton, LayoutParams(dp(99), LayoutParams.MATCH_PARENT))
        bar.addView(toolButton("設定", "電験キーボードの設定") { onSettings() }, LayoutParams(dp(44), LayoutParams.MATCH_PARENT))
        addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, dp(if (compact) 30 else 38)))
    }

    private fun addFooter() {
        val footer = LinearLayout(context)
        listOf(
            Triple("日本語↔", "直前のキーボードへ切り替え、長押しで一覧", 1.5f),
            Triple(",", "カンマを入力", 0.85f),
            Triple("空白", "空白を入力", 1.4f),
            Triple("改行", "改行を入力", 1.2f),
            Triple("閉じる", "キーボードを閉じる", 1.1f),
        ).forEachIndexed { index, item ->
            val button = KeyboardStyle.button(context, item.first, if (index == 1) Color.WHITE else KeyboardStyle.action, if (index == 1) 24f else 13f).apply {
                contentDescription = item.second
                setOnClickListener {
                    feedback(this)
                    when (index) {
                        0 -> onSwitchKeyboard()
                        1 -> onKey(MathKeys.comma)
                        2 -> onKey(MathKey(" "))
                        3 -> onKey(MathKey("\n"))
                        4 -> onHide()
                    }
                }
                if (index == 0) {
                    tooltipText = "タップで前のキーボード、長押しで一覧"
                    setOnLongClickListener {
                        feedback(this)
                        onPicker()
                        true
                    }
                }
            }
            footer.addView(button, cellParams(item.third))
        }
        addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, dp(if (compact) 36 else 46)))
    }

    private fun render() {
        stopRepeating()
        notationButton.text = if (preferences.notation == Notation.SYMBOLS) "記号 ⇄ ASCII" else "ASCII ⇄ 記号"
        notationButton.setTextColor(KeyboardStyle.accent)
        tabs.removeAllViews()
        KeyboardPage.entries.forEach { target ->
            val active = target == page
            tabs.addView(KeyboardStyle.button(context, target.title, if (active) KeyboardStyle.accent else KeyboardStyle.background, 14f).apply {
                setTextColor(if (active) Color.WHITE else KeyboardStyle.muted)
                isSelected = active
                contentDescription = "${target.title}タブ"
                setOnClickListener {
                    feedback(this)
                    page = target
                    render()
                }
            }, cellParams())
        }
        keys.removeAllViews()
        if (page == KeyboardPage.MATH) {
            addKeyGrid(listOf(MathKeys.mathShortcuts), 6, if (compact) 30 else 36)
        }
        val height = if (page == KeyboardPage.MATH && !compact) 46 else rowHeight
        addKeyGrid(MathKeys.rows(page, uppercase), if (page == KeyboardPage.MATH) 5 else 6, height)
    }

    private fun addKeyGrid(rows: List<List<MathKey>>, columns: Int, height: Int) {
        val grid = GridLayout(context).apply {
            columnCount = columns
            rowCount = rows.size
            alignmentMode = GridLayout.ALIGN_BOUNDS
        }
        rows.forEachIndexed { row, rowKeys ->
            rowKeys.forEachIndexed { column, key ->
                val params = GridLayout.LayoutParams(
                    GridLayout.spec(row, key.rowSpan, GridLayout.FILL),
                    GridLayout.spec(column, 1, GridLayout.FILL, 1f),
                ).apply {
                    width = 0
                    this.height = dp(height) * key.rowSpan - dp(2) * 2
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
                grid.addView(keyButton(key, height <= 36), params)
            }
        }
        keys.addView(grid, LayoutParams(LayoutParams.MATCH_PARENT, dp(height) * rows.size))
    }

    private fun keyButton(key: MathKey, small: Boolean): Button {
        val fill = when (key.tone) {
            KeyTone.NUMBER -> Color.WHITE
            KeyTone.SYMBOL -> KeyboardStyle.symbol
            KeyTone.VARIABLE -> KeyboardStyle.variable
            KeyTone.ACTION -> KeyboardStyle.action
        }
        val label = key.label(preferences.notation)
        val fontSize = if (label.length >= 4) 14f else if (label.length == 3 || small) 17f else 22f
        return KeyboardStyle.button(context, label, fill, fontSize).apply {
            contentDescription = key.description
            setOnClickListener {
                feedback(this)
                if (key.action == KeyAction.SHIFT) {
                    uppercase = !uppercase
                    render()
                } else onKey(key)
            }
            if (key.action == KeyAction.BACKSPACE || key.action == KeyAction.LEFT || key.action == KeyAction.RIGHT) {
                makeRepeatable(this)
            }
        }
    }

    private fun toolButton(label: String, description: String, action: () -> Unit) =
        KeyboardStyle.button(context, label, KeyboardStyle.background, 12f).apply {
            contentDescription = description
            setOnClickListener { feedback(this); action() }
        }

    // Every press invokes Button.performClick(); accessibility ACTION_CLICK uses the same listener.
    @SuppressLint("ClickableViewAccessibility")
    private fun makeRepeatable(button: Button) {
        button.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopRepeating()
                    button.isPressed = true
                    repeatingButton = button
                    button.performClick()
                    val runnable = object : Runnable {
                        override fun run() {
                            if (repeatingButton === button && button.isPressed) {
                                button.performClick()
                                button.postDelayed(this, 65)
                            }
                        }
                    }
                    repeatAction = runnable
                    button.postDelayed(runnable, 400)
                }
                MotionEvent.ACTION_MOVE -> if (event.x !in 0f..button.width.toFloat() || event.y !in 0f..button.height.toFloat()) stopRepeating()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stopRepeating()
            }
            true
        }
    }

    fun stopRepeating() {
        repeatingButton?.let { button ->
            repeatAction?.let { button.removeCallbacks(it) }
            button.isPressed = false
        }
        repeatingButton = null
        repeatAction = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        preferences.register(optionsListener)
        render()
        requestApplyInsets()
    }

    override fun onDetachedFromWindow() {
        stopRepeating()
        preferences.unregister(optionsListener)
        super.onDetachedFromWindow()
    }

    private fun feedback(view: View) {
        if (preferences.haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun cellParams(weight: Float = 1f) = LayoutParams(0, LayoutParams.MATCH_PARENT, weight).apply {
        setMargins(dp(2), dp(2), dp(2), dp(2))
    }

    private fun dp(value: Int) = KeyboardStyle.dp(context, value)
}
