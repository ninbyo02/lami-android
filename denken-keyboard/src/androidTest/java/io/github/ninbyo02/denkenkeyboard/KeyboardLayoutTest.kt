package io.github.ninbyo02.denkenkeyboard

import android.graphics.Rect
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeyboardLayoutTest {
    private fun withKeyboard(
        notation: Notation = Notation.SYMBOLS,
        onSwitchKeyboard: () -> Unit = {},
        onPicker: () -> Unit = {},
        test: (DenkenKeyboardView, EditText) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val preferences = KeyboardPreferences(context)
            val previous = preferences.notation
            try {
                preferences.notation = notation
                val field = EditText(context).apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                }
                val editor = MathInputEditor(field.onCreateInputConnection(EditorInfo())!!)
                val keyboard = DenkenKeyboardView(context, preferences, onKey = { key ->
                    when (key.action) {
                        KeyAction.INSERT -> editor.insert(key.insertion(preferences.notation))
                        KeyAction.BACKSPACE -> editor.backspace()
                        KeyAction.LEFT -> editor.moveCursor(-1)
                        KeyAction.RIGHT -> editor.moveCursor(1)
                        KeyAction.SHIFT -> Unit
                    }
                }, onPicker = onPicker, onSettings = {}, onHide = {}, onSwitchKeyboard = onSwitchKeyboard)
                val width = (374 * context.resources.displayMetrics.density).toInt()
                keyboard.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                keyboard.layout(0, 0, width, keyboard.measuredHeight)
                test(keyboard, field)
            } finally {
                preferences.notation = previous
            }
        }
    }

    private fun buttons(view: View): List<Button> = when (view) {
        is Button -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { buttons(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun button(keyboard: DenkenKeyboardView, label: String) = buttons(keyboard).single { it.text.toString() == label }
    private fun click(keyboard: DenkenKeyboardView, label: String) {
        assertTrue(button(keyboard, label).performClick())
    }

    private fun bounds(keyboard: DenkenKeyboardView, label: String): Rect {
        val button = button(keyboard, label)
        return Rect(0, 0, button.width, button.height).also { keyboard.offsetDescendantRectToMyCoords(button, it) }
    }

    @Test fun canonNumberColumnsAndTallPlusAlignOnScreen() = withKeyboard { keyboard, _ ->
        listOf(listOf("7", "4", "1", "00"), listOf("8", "5", "2", "."), listOf("9", "6", "3", "=")).forEach { column ->
            val left = bounds(keyboard, column.first()).left
            column.forEach { assertEquals("$it column", left, bounds(keyboard, it).left) }
        }
        val bottom = listOf("0", "00", ".", "=").map { bounds(keyboard, it) }
        bottom.forEach { assertEquals(bottom.first().top, it.top) }
        bottom.zipWithNext().forEach { (a, b) -> assertTrue(a.right < b.left) }
        val plus = bounds(keyboard, "+")
        assertEquals(bounds(keyboard, "1").top, plus.top)
        assertEquals(bounds(keyboard, "=").bottom, plus.bottom)
        listOf("÷", "×", "−").forEach { assertEquals(bounds(keyboard, it).right, plus.right) }
        assertTrue(plus.height() > bounds(keyboard, "1").height() * 1.9)
    }

    @Test fun commaButtonWorksOnEveryTabInBothNotations() {
        Notation.entries.forEach { notation ->
            withKeyboard(notation) { keyboard, field ->
                KeyboardPage.entries.forEach { page ->
                    click(keyboard, page.title)
                    val comma = button(keyboard, ",")
                    assertTrue(comma.performClick())
                }
                assertEquals(",,,,", field.text.toString())
            }
        }
    }

    @Test fun canonDoubleZeroAndCommaProduceLiteralNumberText() {
        Notation.entries.forEach { notation ->
            withKeyboard(notation) { keyboard, field ->
                listOf("1", "00", "0", ",", "2", "5").forEach { click(keyboard, it) }
                assertEquals("1000,25", field.text.toString())
            }
        }
    }

    @Test fun commaSeparatesVariablesInsideAutomaticParentheses() = withKeyboard { keyboard, field ->
        listOf("英字", "f", "数式", "( )", "x", ",", "y", ")").forEach { click(keyboard, it) }
        assertEquals("f(x,y)", field.text.toString())
        assertEquals(field.text.length, field.selectionStart)
    }

    @Test fun switchButtonUsesQuickSwitchOnTapAndPickerOnHold() {
        var switches = 0
        var pickers = 0
        withKeyboard(onSwitchKeyboard = { switches++ }, onPicker = { pickers++ }) { keyboard, _ ->
            val switch = button(keyboard, "日本語↔")
            assertTrue(switch.performClick())
            assertEquals(1, switches)
            assertEquals(0, pickers)
            assertTrue(switch.performLongClick())
            assertEquals(1, switches)
            assertEquals(1, pickers)
        }
    }
}
