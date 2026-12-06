package io.github.ninbyo02.denkenkeyboard

import android.view.KeyEvent
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

/** Edits only the active field. No history, input logging, clipboard access or network. */
class MathInputEditor(private val connection: InputConnection) {
    fun insert(insertion: Insertion) = batch {
        val selected = connection.getSelectedText(0)?.toString().orEmpty()
        if (insertion == Insertion(")") && selected.isEmpty() && connection.getTextAfterCursor(1, 0)?.toString() == ")") {
            moveCursor(1)
            return@batch
        }
        // Two commits avoid stale absolute selection offsets in asynchronous editors.
        // Cursor position 0 means the start of the newly committed suffix.
        if (connection.commitText(insertion.prefix + if (insertion.suffix.isEmpty()) "" else selected, 1) &&
            insertion.suffix.isNotEmpty()
        ) {
            connection.commitText(insertion.suffix, 0)
        }
    }

    fun backspace() = batch {
        if (!connection.getSelectedText(0).isNullOrEmpty()) {
            connection.commitText("", 1)
        } else if (!connection.deleteSurroundingTextInCodePoints(1, 0)) {
            val before = connection.getTextBeforeCursor(2, 0)?.toString().orEmpty()
            if (before.isNotEmpty()) {
                connection.deleteSurroundingText(Character.charCount(Character.codePointBefore(before, before.length)), 0)
            }
        }
    }

    fun moveCursor(direction: Int) {
        val extracted = connection.getExtractedText(ExtractedTextRequest(), 0)
        if (extracted == null || extracted.selectionStart < 0 || extracted.selectionEnd < 0) {
            val key = if (direction < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            return
        }
        val start = extracted.startOffset + minOf(extracted.selectionStart, extracted.selectionEnd)
        val end = extracted.startOffset + maxOf(extracted.selectionStart, extracted.selectionEnd)
        val target = if (start != end) {
            if (direction < 0) start else end
        } else if (direction < 0) {
            val before = connection.getTextBeforeCursor(2, 0)?.toString().orEmpty()
            start - if (before.isEmpty()) 0 else Character.charCount(Character.codePointBefore(before, before.length))
        } else {
            val after = connection.getTextAfterCursor(2, 0)?.toString().orEmpty()
            end + if (after.isEmpty()) 0 else Character.charCount(Character.codePointAt(after, 0))
        }
        connection.setSelection(target.coerceAtLeast(0), target.coerceAtLeast(0))
    }

    private inline fun batch(edit: () -> Unit) {
        connection.beginBatchEdit()
        try {
            connection.finishComposingText()
            edit()
        } finally {
            connection.endBatchEdit()
        }
    }
}
