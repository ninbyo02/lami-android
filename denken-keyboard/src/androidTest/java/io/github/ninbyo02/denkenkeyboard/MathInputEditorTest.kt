package io.github.ninbyo02.denkenkeyboard

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.EditText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android EditableInputConnection coverage, including UTF-16 and selection semantics. */
@RunWith(AndroidJUnit4::class)
class MathInputEditorTest {
    private fun withEditor(initial: String = "", test: (EditText, MathInputEditor, InputConnection) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val view = EditText(instrumentation.targetContext).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                setText(initial)
                setSelection(text.length)
            }
            val connection = view.onCreateInputConnection(EditorInfo())!!
            test(view, MathInputEditor(connection), connection)
        }
    }

    @Test fun rootLeavesCursorInsideAndPreservesFollowingText() = withEditor("V =  × I") { view, editor, _ ->
        view.setSelection(4)
        editor.insert(MathKeys.root.symbols)
        editor.insert(Insertion("3"))
        assertEquals("V = √(3) × I", view.text.toString())
        assertEquals(7, view.selectionStart)
    }

    @Test fun rootWrapsSelectedExpression() = withEditor("Z = R² + X²") { view, editor, _ ->
        view.setSelection(4, view.text.length)
        editor.insert(MathKeys.root.symbols)
        assertEquals("Z = √(R² + X²)", view.text.toString())
        assertEquals(view.text.length - 1, view.selectionStart)
    }

    @Test fun asciiFunctionCanBeNestedWithinRoot() = withEditor { view, editor, _ ->
        editor.insert(MathKeys.root.ascii)
        editor.insert(MathKeys.rows(KeyboardPage.FUNCTIONS)[0][1].ascii)
        editor.insert(Insertion("theta"))
        assertEquals("sqrt(cos(theta))", view.text.toString())
        assertEquals(14, view.selectionStart)
    }

    @Test fun scientificNotationEditsExponentAndMovesPastSuffix() = withEditor("2") { view, editor, _ ->
        editor.insert(MathKeys.scientific.symbols)
        editor.insert(Insertion("-3"))
        editor.moveCursor(1)
        editor.insert(Insertion(" F"))
        assertEquals("2×10^(-3) F", view.text.toString())
    }

    @Test fun parenthesesWrapSelectionInMiddleOfField() = withEditor("I = a+b / R") { view, editor, _ ->
        view.setSelection(4, 7)
        editor.insert(MathKeys.parentheses.symbols)
        assertEquals("I = (a+b) / R", view.text.toString())
        assertEquals(8, view.selectionStart)
    }

    @Test fun ordinaryInsertionReplacesSelection() = withEditor("x = old") { view, editor, _ ->
        view.setSelection(4, 7)
        editor.insert(Insertion("42"))
        assertEquals("x = 42", view.text.toString())
        assertEquals(6, view.selectionStart)
    }

    @Test fun closingParenthesisStepsOverAutomaticallyInsertedCloser() = withEditor { view, editor, _ ->
        editor.insert(MathKeys.root.symbols)
        editor.insert(Insertion("3"))
        editor.insert(Insertion(")"))
        editor.insert(Insertion(" + x"))
        assertEquals("√(3) + x", view.text.toString())
        assertEquals(view.text.length, view.selectionStart)
    }

    @Test fun closingParenthesisInsertsWhenNoCloserIsPresent() = withEditor("(x") { view, editor, _ ->
        editor.insert(Insertion(")"))
        assertEquals("(x)", view.text.toString())
    }

    @Test fun backspaceDeletesWholeSupplementaryCharacter() = withEditor("R𝑥") { view, editor, _ ->
        editor.backspace()
        assertEquals("R", view.text.toString())
        assertEquals(1, view.selectionStart)
    }

    @Test fun selectedDeletionPreservesAdjacentCharacters() = withEditor("a√(3)b") { view, editor, _ ->
        view.setSelection(1, 5)
        editor.backspace()
        assertEquals("ab", view.text.toString())
        assertEquals(1, view.selectionStart)
    }

    @Test fun deletionFallsBackToUtf16Safely() = withEditor("x😀") { view, _, connection ->
        val legacy = object : InputConnectionWrapper(connection, false) {
            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) = false
        }
        MathInputEditor(legacy).backspace()
        assertEquals("x", view.text.toString())
    }

    @Test fun arrowsMoveAcrossWholeSupplementaryCharacter() = withEditor("x𝑦z") { view, editor, _ ->
        editor.moveCursor(-1)
        assertEquals(3, view.selectionStart)
        editor.moveCursor(-1)
        assertEquals(1, view.selectionStart)
        editor.moveCursor(1)
        assertEquals(3, view.selectionStart)
    }

    @Test fun arrowsCollapseSelectionAndStopAtFieldBoundary() = withEditor("xyz") { view, editor, _ ->
        view.setSelection(0, 3)
        editor.moveCursor(-1)
        assertEquals(0, view.selectionStart)
        editor.moveCursor(-1)
        assertEquals(0, view.selectionStart)
        view.setSelection(0, 3)
        editor.moveCursor(1)
        assertEquals(3, view.selectionStart)
        editor.moveCursor(1)
        assertEquals(3, view.selectionStart)
    }

    @Test fun asciiKeysProduceOnlyAsciiIncludingUnitsAndGreekLetters() {
        KeyboardPage.entries.forEach { page ->
            MathKeys.rows(page).flatten().filter { it.action == KeyAction.INSERT }.forEach { key ->
                val insertion = key.ascii
                assertFalse("${key.label} contains Unicode in ASCII mode", (insertion.prefix + insertion.suffix).any { it.code > 127 })
            }
        }
    }

    @Test fun installedKeyboardHasNoNetworkPermissionAndRequiresImeBinding() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS or android.content.pm.PackageManager.GET_SERVICES)
        assertFalse(info.requestedPermissions.orEmpty().contains("android.permission.INTERNET"))
        val service = info.services?.singleOrNull { it.name.endsWith("DenkenInputMethodService") }
        assertNotNull(service)
        assertEquals("android.permission.BIND_INPUT_METHOD", service!!.permission)
    }
}
