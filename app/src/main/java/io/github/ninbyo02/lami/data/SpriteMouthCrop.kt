package io.github.ninbyo02.lami.data

import android.os.Parcelable
import com.google.gson.annotations.SerializedName
import kotlinx.parcelize.Parcelize
import kotlin.math.roundToInt

enum class SpriteMouthMode {
    @SerializedName("region")
    REGION,

    @SerializedName("full_frame")
    FULL_FRAME,

    @SerializedName("state_animation")
    STATE_ANIMATION,
}

/** One common rectangle size, with positions relative to the normal frames. */
@Parcelize
data class SpriteMouthCrop(
    val widthPx: Int,
    val heightPx: Int,
    val offsets: List<SpriteFaceOffset>,
) : Parcelable {
    fun fits(boxes: List<BoxPosition>): Boolean =
        widthPx > 0 && heightPx > 0 && boxes.isNotEmpty() && offsets.size == boxes.size &&
            boxes.all { box ->
                val offset = offsets.getOrNull(box.frameIndex) ?: return@all false
                widthPx <= box.width && heightPx <= box.height &&
                    offset.x in 0..(box.width - widthPx) && offset.y in 0..(box.height - heightPx)
            }

    fun regions(boxes: List<BoxPosition>): List<BoxPosition> = boxes.mapNotNull { box ->
        val offset = offsets.getOrNull(box.frameIndex) ?: return@mapNotNull null
        box.copy(x = box.x + offset.x, y = box.y + offset.y, width = widthPx, height = heightPx)
    }

    fun resized(width: Int, height: Int, boxes: List<BoxPosition>): SpriteMouthCrop {
        val safeWidth = width.coerceIn(1, boxes.minOf { it.width }.coerceAtLeast(1))
        val safeHeight = height.coerceIn(1, boxes.minOf { it.height }.coerceAtLeast(1))
        return SpriteMouthCrop(
            safeWidth,
            safeHeight,
            boxes.sortedBy { it.frameIndex }.map { box ->
                val offset = offsets.getOrNull(box.frameIndex) ?: SpriteFaceOffset(0, 0)
                offset.clampedTo(box, safeWidth, safeHeight)
            },
        )
    }

    fun move(index: Int, x: Int, y: Int, boxes: List<BoxPosition>): SpriteMouthCrop {
        val box = boxes.firstOrNull { it.frameIndex == index } ?: return this
        if (index !in offsets.indices) return this
        return copy(offsets = offsets.toMutableList().apply {
            this[index] = SpriteFaceOffset(x, y).clampedTo(box, widthPx, heightPx)
        })
    }

    fun copyPositionToAll(index: Int, boxes: List<BoxPosition>): SpriteMouthCrop {
        val offset = offsets.getOrNull(index) ?: return this
        return copy(offsets = boxes.sortedBy { it.frameIndex }.map { box ->
            offset.clampedTo(box, widthPx, heightPx)
        })
    }

    /** Keep the source image coordinates when the user moves a normal cropping rectangle. */
    fun rebased(oldBoxes: List<BoxPosition>, newBoxes: List<BoxPosition>): SpriteMouthCrop {
        if (oldBoxes.size != offsets.size || newBoxes.size != offsets.size) return this
        val oldByIndex = oldBoxes.associateBy { it.frameIndex }
        return copy(offsets = newBoxes.sortedBy { it.frameIndex }.map { box ->
            val old = oldByIndex.getValue(box.frameIndex)
            val offset = offsets[box.frameIndex]
            SpriteFaceOffset(old.x + offset.x - box.x, old.y + offset.y - box.y)
        })
    }

    companion object {
        /** Measured coordinates in the bundled 288px image's original 88px normal frames. */
        val BUNDLED = SpriteMouthCrop(
            widthPx = 14,
            heightPx = 14,
            offsets = listOf(
                SpriteFaceOffset(37, 53), SpriteFaceOffset(37, 54), SpriteFaceOffset(36, 53),
                SpriteFaceOffset(36, 50), SpriteFaceOffset(36, 52), SpriteFaceOffset(36, 51),
                SpriteFaceOffset(36, 53), SpriteFaceOffset(36, 52), SpriteFaceOffset(36, 52),
            ),
        )

        /** A lower-center guide for a new sheet. The author confirms the actual mouth pixels. */
        fun suggested(boxes: List<BoxPosition>): SpriteMouthCrop? {
            if (boxes.isEmpty()) return null
            val width = (boxes.minOf { it.width } * (14f / 88f)).roundToInt().coerceAtLeast(1)
            val height = (boxes.minOf { it.height } * (14f / 88f)).roundToInt().coerceAtLeast(1)
            return SpriteMouthCrop(width, height, boxes.sortedBy { it.frameIndex }.map { box ->
                SpriteFaceOffset(
                    (box.width * (37f / 88f)).roundToInt(),
                    (box.height * (53f / 88f)).roundToInt(),
                ).clampedTo(box, width, height)
            })
        }
    }
}

private fun SpriteFaceOffset.clampedTo(box: BoxPosition, width: Int, height: Int) =
    SpriteFaceOffset(
        x.coerceIn(0, (box.width - width).coerceAtLeast(0)),
        y.coerceIn(0, (box.height - height).coerceAtLeast(0)),
    )
