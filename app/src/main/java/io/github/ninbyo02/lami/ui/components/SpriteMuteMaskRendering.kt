package io.github.ninbyo02.lami.ui.components

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import io.github.ninbyo02.lami.data.BoxPosition
import kotlin.math.roundToInt

internal data class SpriteMuteMaskDrawRect(val offset: IntOffset, val size: IntSize)

/** Project both edges using the same source rectangle and offset as the base frame. */
internal fun resolveSpriteMuteMaskDrawRect(
    mask: BoxPosition,
    frame: SpriteDrawGeometry,
    dstSize: IntSize,
): SpriteMuteMaskDrawRect? {
    val source = frame.region
    if (source.srcSize.width <= 0 || source.srcSize.height <= 0) return null
    val maskRight = mask.x.toLong() + mask.width
    val maskBottom = mask.y.toLong() + mask.height
    if (maskRight <= source.srcOffset.x || maskBottom <= source.srcOffset.y ||
        mask.x >= source.srcOffset.x.toLong() + source.srcSize.width ||
        mask.y >= source.srcOffset.y.toLong() + source.srcSize.height
    ) return null
    val scaleX = dstSize.width.toDouble() / source.srcSize.width
    val scaleY = dstSize.height.toDouble() / source.srcSize.height
    fun mapX(x: Long) = (frame.dstOffset.x + (x - source.srcOffset.x) * scaleX).roundToInt()
    fun mapY(y: Long) = (frame.dstOffset.y + (y - source.srcOffset.y) * scaleY).roundToInt()
    val left = mapX(mask.x.toLong())
    val top = mapY(mask.y.toLong())
    val width = (mapX(maskRight).toLong() - left).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val height = (mapY(maskBottom).toLong() - top).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    if (width <= 0 || height <= 0) return null
    return SpriteMuteMaskDrawRect(IntOffset(left, top), IntSize(width, height))
}

internal fun DrawScope.drawSpriteMuteMask(
    image: ImageBitmap,
    mask: BoxPosition,
    frame: SpriteDrawGeometry,
    dstSize: IntSize,
    colorFilter: ColorFilter?,
) {
    val target = resolveSpriteMuteMaskDrawRect(mask, frame, dstSize) ?: return
    clipRect(
        left = frame.dstOffset.x.toFloat(),
        top = frame.dstOffset.y.toFloat(),
        right = frame.dstOffset.x.toFloat() + dstSize.width,
        bottom = frame.dstOffset.y.toFloat() + dstSize.height,
    ) {
        drawFrameRegion(
            sheet = image,
            region = SpriteFrameRegion(IntOffset.Zero, IntSize(image.width, image.height)),
            dstSize = target.size,
            dstOffset = target.offset,
            colorFilter = colorFilter,
        )
    }
}
