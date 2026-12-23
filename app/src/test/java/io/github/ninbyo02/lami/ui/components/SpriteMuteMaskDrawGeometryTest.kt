package io.github.ninbyo02.lami.ui.components

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import io.github.ninbyo02.lami.data.BoxPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpriteMuteMaskDrawGeometryTest {
    @Test fun projectsMaskUsingTheBaseFramesSourceAndDestinationGeometry() {
        val frame = SpriteDrawGeometry(SpriteFrameRegion(IntOffset(120, 20), IntSize(88, 88)), IntOffset(3, -2))
        val mask = BoxPosition(0, 147, 74, 32, 17)
        assertEquals(
            SpriteMuteMaskDrawRect(IntOffset(18, 27), IntSize(17, 10)),
            resolveSpriteMuteMaskDrawRect(mask, frame, IntSize(48, 48)),
        )
        assertEquals(
            SpriteMuteMaskDrawRect(IntOffset(57, 106), IntSize(64, 34)),
            resolveSpriteMuteMaskDrawRect(mask, frame, IntSize(176, 176)),
        )
    }

    @Test fun croppedFrameProjectsPartiallyVisibleMaskAndSkipsAnOutsideMask() {
        val frame = SpriteDrawGeometry(SpriteFrameRegion(IntOffset(130, 40), IntSize(44, 44)), IntOffset(5, 6))
        assertEquals(
            SpriteMuteMaskDrawRect(IntOffset(-5, 26), IntSize(64, 34)),
            resolveSpriteMuteMaskDrawRect(BoxPosition(0, 125, 50, 32, 17), frame, IntSize(88, 88)),
        )
        assertNull(resolveSpriteMuteMaskDrawRect(BoxPosition(0, 90, 50, 32, 17), frame, IntSize(88, 88)))
    }
}
