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

/** One common rectangle relative to every normal frame. The repeated offsets retain the JSON format. */
@Parcelize
data class SpriteMouthCrop(
    val widthPx: Int,
    val heightPx: Int,
    val offsets: List<SpriteFaceOffset>,
) : Parcelable {
    val commonOffset: SpriteFaceOffset? get() = offsets.firstOrNull()

    val hasCommonPosition: Boolean get() = commonOffset?.let { offset -> offsets.all { it == offset } } == true

    internal val isLegacyBundled: Boolean get() = this == LEGACY_BUNDLED

    fun fits(boxes: List<BoxPosition>): Boolean = hasCommonPosition && fitsLegacyGeometry(boxes)

    private fun fitsLegacyGeometry(boxes: List<BoxPosition>): Boolean =
        widthPx > 0 && heightPx > 0 && boxes.isNotEmpty() && offsets.size == boxes.size &&
            boxes.all { box ->
                val offset = offsets.getOrNull(box.frameIndex) ?: return@all false
                widthPx <= box.width && heightPx <= box.height &&
                    offset.x in 0..(box.width - widthPx) && offset.y in 0..(box.height - heightPx)
            }

    fun regions(boxes: List<BoxPosition>): List<BoxPosition> {
        val offset = commonOffset ?: return emptyList()
        return boxes.map { box ->
            box.copy(x = box.x + offset.x, y = box.y + offset.y, width = widthPx, height = heightPx)
        }
    }

    /** Legacy custom positions are enclosed in one rectangle if that rectangle fits every frame. */
    internal fun sharedFor(boxes: List<BoxPosition>, bundledGeometry: Boolean): SpriteMouthCrop? {
        if (!fitsLegacyGeometry(boxes)) return null
        if (hasCommonPosition) return this
        if (bundledGeometry && isLegacyBundled) return BUNDLED
        val left = offsets.minOf { it.x }
        val top = offsets.minOf { it.y }
        val right = offsets.maxOf { it.x + widthPx }
        val bottom = offsets.maxOf { it.y + heightPx }
        return SpriteMouthCrop(right - left, bottom - top, List(boxes.size) { SpriteFaceOffset(left, top) })
            .takeIf { it.fits(boxes) }
    }

    fun resized(width: Int, height: Int, boxes: List<BoxPosition>): SpriteMouthCrop =
        adjusted(commonOffset ?: SpriteFaceOffset(0, 0), width, height, boxes)

    fun move(x: Int, y: Int, boxes: List<BoxPosition>): SpriteMouthCrop =
        adjusted(SpriteFaceOffset(x, y), widthPx, heightPx, boxes)

    fun clampedTo(boxes: List<BoxPosition>): SpriteMouthCrop = resized(widthPx, heightPx, boxes)

    private fun adjusted(offset: SpriteFaceOffset, width: Int, height: Int, boxes: List<BoxPosition>): SpriteMouthCrop {
        if (boxes.isEmpty()) return this
        val maxWidth = boxes.minOf { it.width }.coerceAtLeast(1)
        val maxHeight = boxes.minOf { it.height }.coerceAtLeast(1)
        val safeWidth = width.coerceIn(1, maxWidth)
        val safeHeight = height.coerceIn(1, maxHeight)
        val safeOffset = SpriteFaceOffset(offset.x.coerceIn(0, maxWidth - safeWidth), offset.y.coerceIn(0, maxHeight - safeHeight))
        return SpriteMouthCrop(safeWidth, safeHeight, List(boxes.size) { safeOffset })
    }

    companion object {
        /** Measured common region enclosing all nine mouths in the bundled 88px normal frames. */
        val BUNDLED = SpriteMouthCrop(
            widthPx = 12,
            heightPx = 15,
            offsets = List(9) { SpriteFaceOffset(37, 51) },
        )

        private val LEGACY_BUNDLED = SpriteMouthCrop(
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
            val minWidth = boxes.minOf { it.width }
            val minHeight = boxes.minOf { it.height }
            val width = (minWidth * (12f / 88f)).roundToInt().coerceAtLeast(1)
            val height = (minHeight * (15f / 88f)).roundToInt().coerceAtLeast(1)
            val offset = SpriteFaceOffset(
                (minWidth * (37f / 88f)).roundToInt(),
                (minHeight * (51f / 88f)).roundToInt(),
            )
            return SpriteMouthCrop(width, height, List(boxes.size) { offset }).clampedTo(boxes)
        }
    }
}
