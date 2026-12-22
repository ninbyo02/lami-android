package io.github.ninbyo02.lami.data

import android.os.Parcelable
import com.google.gson.annotations.SerializedName
import kotlinx.parcelize.Parcelize
import kotlin.math.roundToInt

enum class SpriteMuteMaskColor {
    @SerializedName("white")
    WHITE,

    @SerializedName("black")
    BLACK,
}

/** Adjustments in the source image's pixels, relative to the shared mouth region. */
@Parcelize
data class SpriteMuteMaskConfig(
    val color: SpriteMuteMaskColor? = SpriteMuteMaskColor.WHITE,
    val scalePercent: Int = 100,
    val offsetX: Int = 0,
    val offsetY: Int = 0,
    val frameOffsets: List<SpriteFaceOffset?>? = null,
) : Parcelable {
    val effectiveColor: SpriteMuteMaskColor
        get() = color ?: SpriteMuteMaskColor.WHITE

    fun fits(frameCount: Int): Boolean =
        scalePercent in MIN_SCALE_PERCENT..MAX_SCALE_PERCENT &&
            frameOffsets?.size?.let { it == frameCount } != false

    fun normalized(frameCount: Int): SpriteMuteMaskConfig = copy(
        color = effectiveColor,
        scalePercent = scalePercent.takeIf { it in MIN_SCALE_PERCENT..MAX_SCALE_PERCENT } ?: 100,
        frameOffsets = frameOffsets?.takeIf { it.size == frameCount },
    )

    fun frameOffset(index: Int): SpriteFaceOffset =
        frameOffsets?.getOrNull(index) ?: SpriteFaceOffset(0, 0)

    fun withFrameOffset(index: Int, frameCount: Int, offset: SpriteFaceOffset): SpriteMuteMaskConfig {
        if (index !in 0 until frameCount) return this
        val offsets = List(frameCount) { frame -> if (frame == index) offset else frameOffset(frame) }
        return copy(frameOffsets = offsets.takeUnless { it.all { value -> value.x == 0 && value.y == 0 } })
    }

    companion object {
        const val MIN_SCALE_PERCENT = 10
        const val MAX_SCALE_PERCENT = 1000
        const val WIDTH_PX = 32
        const val HEIGHT_PX = 17

        // Reproduce the approved placements of the nine original expressions
        // around the bundled image's current 12×15 shared mouth rectangle.
        internal val BUNDLED_FRAME_OFFSETS = listOf(
            SpriteFaceOffset(1, 1), SpriteFaceOffset(1, 2), SpriteFaceOffset(0, 1),
            SpriteFaceOffset(0, -2), SpriteFaceOffset(0, 0), SpriteFaceOffset(0, -1),
            SpriteFaceOffset(0, 1), SpriteFaceOffset(0, 0), SpriteFaceOffset(0, 0),
        )
    }
}

/** A mouth guide is also available for imported images whose lip-sync region is unset. */
fun SpriteSheetConfig.muteMaskMouthCrop(): SpriteMouthCrop? {
    val normal = boxesWithInternalIndex()
    return mouthCrop?.takeIf { it.fits(normal) } ?: SpriteMouthCrop.suggested(normal)
}

/** Absolute sheet coordinates, so every display size can use the base sprite's transform. */
fun SpriteSheetConfig.muteMaskRegions(isOverride: Boolean): List<BoxPosition> {
    val crop = muteMaskMouthCrop() ?: return emptyList()
    val mouth = crop.commonOffset ?: return emptyList()
    val mask = (muteMask ?: SpriteMuteMaskConfig()).normalized(frameCount)
    // The broad central area accommodates a wide, short mouth without making
    // the mask excessively tall. The user can refine this initial size.
    val scale = maxOf(crop.heightPx / 15.0, crop.widthPx / 22.0) * mask.scalePercent / 100.0
    val width = (SpriteMuteMaskConfig.WIDTH_PX * scale).roundToInt().coerceAtLeast(1)
    val height = (SpriteMuteMaskConfig.HEIGHT_PX * scale).roundToInt().coerceAtLeast(1)
    val left = mouth.x + crop.widthPx / 2.0 - 16.0 * scale
    val top = mouth.y + crop.heightPx / 2.0 - 6.0 * scale
    val bundled = !isOverride && hasBundledNormalGeometry()
    return boxesWithInternalIndex().map { box ->
        val correction = if (bundled) {
            SpriteMuteMaskConfig.BUNDLED_FRAME_OFFSETS[box.frameIndex]
        } else SpriteFaceOffset(0, 0)
        val frameOffset = mask.frameOffset(box.frameIndex)
        box.copy(
            x = (box.x + left + mask.offsetX + correction.x + frameOffset.x).roundToInt(),
            y = (box.y + top + mask.offsetY + correction.y + frameOffset.y).roundToInt(),
            width = width,
            height = height,
        )
    }
}
