package io.github.ninbyo02.lami.ui.screens.spriteeditor

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpriteEditorHistoryInstrumentedTest {
    @Test
    fun undoAndRedoShareAByteBudgetAndPreserveTheMostRecentSnapshots() {
        fun state(color: Int): SpriteEditorState = createInitialEditorState(
            Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(color) },
        )
        val history = SpriteEditorHistory(budgetBytes = 128)
        history.record(state(Color.RED))
        history.record(state(Color.GREEN))
        history.record(state(Color.BLUE))

        val blue = requireNotNull(history.undo(state(Color.WHITE)))
        assertEquals(Color.BLUE, blue.bitmap.getPixel(0, 0))
        val green = requireNotNull(history.undo(blue))
        assertEquals(Color.GREEN, green.bitmap.getPixel(0, 0))
        assertNull(history.undo(green))
        val restoredBlue = requireNotNull(history.redo(green))
        assertEquals(Color.BLUE, restoredBlue.bitmap.getPixel(0, 0))
        val white = requireNotNull(history.redo(restoredBlue))
        assertEquals(Color.WHITE, white.bitmap.getPixel(0, 0))
        assertNull(history.redo(white))
    }
}
