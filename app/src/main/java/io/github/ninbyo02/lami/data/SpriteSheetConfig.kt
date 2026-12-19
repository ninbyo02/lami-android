package io.github.ninbyo02.lami.data

import android.content.Context
import android.os.Parcelable
import com.google.gson.Gson
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize
import kotlin.math.roundToInt

@Parcelize
data class BoxPosition(
    val frameIndex: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
) : Parcelable

@Parcelize
data class SpriteFaceOffset(val x: Int, val y: Int) : Parcelable

/** A common square size, with one offset relative to each normal frame's top-left corner. */
@Parcelize
data class SpriteFaceCrop(
    val sizePx: Int,
    val offsets: List<SpriteFaceOffset>,
) : Parcelable {
    fun fits(boxes: List<BoxPosition>): Boolean =
        sizePx > 0 && offsets.size == boxes.size && boxes.all { box ->
            val offset = offsets.getOrNull(box.frameIndex) ?: return@all false
            sizePx <= box.width && sizePx <= box.height &&
                offset.x in 0..(box.width - sizePx) && offset.y in 0..(box.height - sizePx)
        }

    fun clampedTo(boxes: List<BoxPosition>): SpriteFaceCrop {
        val side = sizePx.coerceIn(1, boxes.minOf { minOf(it.width, it.height) }.coerceAtLeast(1))
        return SpriteFaceCrop(
            sizePx = side,
            offsets = boxes.sortedBy { it.frameIndex }.map { box ->
                val offset = offsets.getOrNull(box.frameIndex) ?: SpriteFaceOffset(0, 0)
                SpriteFaceOffset(
                    x = offset.x.coerceIn(0, (box.width - side).coerceAtLeast(0)),
                    y = offset.y.coerceIn(0, (box.height - side).coerceAtLeast(0)),
                )
            },
        )
    }
}

/** Internal, zero-based frame indices for the three PCM mouth poses. */
@Parcelize
data class SpriteMouthFrames(
    val closed: Int,
    val small: Int,
    val open: Int,
) : Parcelable {
    fun fits(frameCount: Int): Boolean =
        closed in 0 until frameCount && small in 0 until frameCount && open in 0 until frameCount

    companion object {
        fun standard(frameCount: Int): SpriteMouthFrames {
            val last = (frameCount - 1).coerceAtLeast(0)
            return SpriteMouthFrames(0, minOf(1, last), minOf(6, last))
        }

        fun standardComposition(frameCount: Int): SpriteMouthFrames {
            val last = (frameCount - 1).coerceAtLeast(0)
            return SpriteMouthFrames(0, minOf(1, last), minOf(2, last))
        }
    }
}

@Parcelize
data class SpriteSheetConfig(
    val rows: Int,
    val cols: Int,
    val frameWidth: Int,
    val frameHeight: Int,
    val boxes: List<BoxPosition>,
    val insertionEnabled: Boolean = false,
    val faceCrop: SpriteFaceCrop? = null,
    val mouthFrames: SpriteMouthFrames? = null,
    val mouthMode: SpriteMouthMode? = null,
    val mouthCrop: SpriteMouthCrop? = null,
) : Parcelable {
    @IgnoredOnParcel
    val frameCount: Int = (rows * cols).coerceAtLeast(0)

    fun toJson(gson: Gson = Gson()): String = gson.toJson(this)

    fun validate(): String? {
        validateNormalGeometry()?.let { return it }
        if (faceCrop?.fits(boxesWithInternalIndex()) == false) {
            return "顔アップ範囲は各コマの通常範囲内に収めてください"
        }
        if (mouthFrames?.fits(frameCount) == false) {
            return "口パク用コマは1〜${frameCount}の範囲で指定してください"
        }
        if (mouthCrop?.fits(boxesWithInternalIndex()) == false) {
            return "口枠は各コマの通常範囲内に収めてください"
        }
        if (mouthMode == SpriteMouthMode.REGION && mouthCrop == null) {
            return "口領域合成の口枠を設定してください"
        }
        return null
    }

    internal fun validateNormalGeometry(): String? {
        if (rows <= 0) return "rows は1以上にしてください"
        if (cols <= 0) return "cols は1以上にしてください"
        if (frameWidth <= 0 || frameHeight <= 0) {
            return "frameWidth と frameHeight は1以上の整数にしてください"
        }
        if (boxes.size != frameCount) {
            return "boxes の数は rows×cols (${rows * cols}) と一致させてください"
        }
        val frameIndexRangeMessage = "frameIndex は 1..${frameCount} または 0..${frameCount - 1} の範囲にしてください"
        boxes.forEach { box ->
            if (box.width <= 0 || box.height <= 0) {
                return "各 box の width と height は1以上にしてください"
            }
            if (box.x < 0 || box.y < 0) {
                return "各 box の x, y は0以上にしてください"
            }
        }
        val internalBoxes = boxesWithInternalIndex()
        if (internalBoxes.size != frameCount) return frameIndexRangeMessage
        if (internalBoxes.map { it.frameIndex }.toSet().size != frameCount) {
            return "frameIndex が重複しています"
        }
        return null
    }

    fun fitsImage(width: Int, height: Int): Boolean =
        validate() == null && boxes.all { box ->
            box.width <= width && box.height <= height &&
                box.x <= width - box.width && box.y <= height - box.height
        }

    /** Start with evenly spaced square frames, leaving the same margin as the 288px template. */
    fun centeredGrid(width: Int, height: Int): SpriteSheetConfig? {
        if (rows <= 0 || cols <= 0 || width < cols || height < rows) return null
        val cellWidth = width / cols
        val cellHeight = height / rows
        val side = (minOf(cellWidth, cellHeight) * (88f / 96f)).roundToInt().coerceAtLeast(1)
        return copy(
            frameWidth = side,
            frameHeight = side,
            boxes = List(frameCount) { index ->
                BoxPosition(
                    frameIndex = index,
                    x = (index % cols) * cellWidth + (cellWidth - side) / 2,
                    y = (index / cols) * cellHeight + (cellHeight - side) / 2,
                    width = side,
                    height = side,
                )
            },
            faceCrop = null,
            mouthCrop = null,
            mouthMode = null,
            mouthFrames = null,
        )
    }

    fun displayBoxes(useFaceCrop: Boolean): List<BoxPosition> {
        val normalBoxes = boxesWithInternalIndex()
        val face = faceCrop?.takeIf { useFaceCrop && it.fits(normalBoxes) } ?: return normalBoxes
        return normalBoxes.map { box ->
            val offset = face.offsets[box.frameIndex]
            box.copy(
                x = box.x + offset.x,
                y = box.y + offset.y,
                width = face.sizePx,
                height = face.sizePx,
            )
        }
    }

    fun effectiveMouthMode(isOverride: Boolean): SpriteMouthMode {
        val validCrop = mouthCrop?.fits(boxesWithInternalIndex()) == true
        return when (mouthMode) {
            SpriteMouthMode.REGION -> if (validCrop) SpriteMouthMode.REGION else SpriteMouthMode.STATE_ANIMATION
            SpriteMouthMode.FULL_FRAME -> SpriteMouthMode.FULL_FRAME
            SpriteMouthMode.STATE_ANIMATION -> SpriteMouthMode.STATE_ANIMATION
            null -> when {
                validCrop -> SpriteMouthMode.REGION
                mouthFrames?.fits(frameCount) == true || !isOverride -> SpriteMouthMode.FULL_FRAME
                else -> SpriteMouthMode.STATE_ANIMATION
            }
        }
    }

    fun effectiveMouthFrames(isOverride: Boolean): SpriteMouthFrames? {
        val mode = effectiveMouthMode(isOverride)
        if (mode == SpriteMouthMode.STATE_ANIMATION) return null
        return mouthFrames?.takeIf { it.fits(frameCount) } ?: when (mode) {
            SpriteMouthMode.REGION -> SpriteMouthFrames.standardComposition(frameCount)
            else -> SpriteMouthFrames.standard(frameCount)
        }
    }

    fun hasBundledNormalGeometry(): Boolean =
        rows == 3 && cols == 3 && frameWidth == 88 && frameHeight == 88 &&
            boxesWithInternalIndex().sortedBy { it.frameIndex } == LEGACY_SAFE_FALLBACK.boxes

    /** Applied only when the repository is displaying the bundled PNG. */
    fun withBundledMouthDefaults(): SpriteSheetConfig =
        if (mouthMode == null && mouthCrop == null && hasBundledNormalGeometry()) {
            copy(
                mouthMode = SpriteMouthMode.REGION,
                mouthCrop = SpriteMouthCrop.BUNDLED,
                mouthFrames = mouthFrames ?: SpriteMouthFrames.standardComposition(frameCount),
            )
        } else this

    fun mouthOutsideFaceFrames(): List<Int> {
        val normal = boxesWithInternalIndex()
        val face = faceCrop?.takeIf { it.fits(normal) } ?: return emptyList()
        val mouth = mouthCrop?.takeIf { it.fits(normal) } ?: return emptyList()
        return normal.mapNotNull { box ->
            val f = face.offsets[box.frameIndex]
            val m = mouth.offsets[box.frameIndex]
            if (m.x < f.x || m.y < f.y ||
                m.x + mouth.widthPx > f.x + face.sizePx || m.y + mouth.heightPx > f.y + face.sizePx
            ) box.frameIndex else null
        }
    }

    companion object {
        private const val DEFAULT_ASSET_PATH = "sprite_default_settings.json"

        private val LEGACY_SAFE_FALLBACK: SpriteSheetConfig = SpriteSheetConfig(
            rows = 3,
            cols = 3,
            frameWidth = 88,
            frameHeight = 88,
            boxes = listOf(
                BoxPosition(0, 4, 3, 88, 88),
                BoxPosition(1, 100, 3, 88, 88),
                BoxPosition(2, 196, 3, 88, 88),
                BoxPosition(3, 4, 99, 88, 88),
                BoxPosition(4, 101, 100, 88, 88),
                BoxPosition(5, 196, 100, 88, 88),
                BoxPosition(6, 4, 195, 88, 88),
                BoxPosition(7, 100, 195, 88, 88),
                BoxPosition(8, 196, 195, 88, 88),
            ),
            insertionEnabled = false,
        )

        val DEFAULT: SpriteSheetConfig by lazy {
            loadDefaultFromAssets() ?: LEGACY_SAFE_FALLBACK
        }

        fun default3x3(): SpriteSheetConfig = DEFAULT

        fun fromJson(json: String, gson: Gson = Gson()): SpriteSheetConfig? {
            return try {
                // Gson may bypass the constructor. Recalculate the derived frame count.
                gson.fromJson(json, SpriteSheetConfig::class.java)?.copy()
            } catch (ex: RuntimeException) {
                null
            }
        }

        private fun loadDefaultFromAssets(): SpriteSheetConfig? {
            val applicationContext = resolveApplicationContext() ?: return null
            return runCatching {
                applicationContext.assets.open(DEFAULT_ASSET_PATH).bufferedReader().use { reader ->
                    fromJson(reader.readText())
                }
            }.getOrNull()
        }

        private fun resolveApplicationContext(): Context? {
            val currentApplication = runCatching {
                val activityThreadClass = Class.forName("android.app.ActivityThread")
                val currentApplicationMethod = activityThreadClass.getDeclaredMethod("currentApplication")
                currentApplicationMethod.invoke(null)
            }.getOrNull() as? Context

            if (currentApplication != null) return currentApplication.applicationContext

            return runCatching {
                val appGlobalsClass = Class.forName("android.app.AppGlobals")
                val initialApplicationMethod = appGlobalsClass.getDeclaredMethod("getInitialApplication")
                initialApplicationMethod.invoke(null)
            }.getOrNull() as? Context
        }
    }
}

data class SpriteSheetSelection(
    val config: SpriteSheetConfig,
    val overrideEnabled: Boolean = false,
    val updatedAt: Long? = null,
)

fun SpriteSheetConfig.toInternalFrameIndex(frameIndex: Int): Int? {
    if (frameCount <= 0) return null
    return when {
        frameIndex in 0 until frameCount -> frameIndex
        frameIndex in 1..frameCount -> frameIndex - 1
        else -> null
    }
}

fun SpriteSheetConfig.boxesWithInternalIndex(): List<BoxPosition> {
    val oneBased = boxes.size == frameCount && boxes.all { it.frameIndex in 1..frameCount }
    return boxes.mapNotNull { box ->
        val internalIndex = if (oneBased) box.frameIndex - 1
            else toInternalFrameIndex(box.frameIndex) ?: return@mapNotNull null
        box.copy(frameIndex = internalIndex)
    }
}

fun SpriteSheetConfig.isUninitialized(): Boolean {
    return frameWidth <= 0 || frameHeight <= 0 || boxes.isEmpty()
}

fun SpriteSheetConfig.toSpriteBoxes(): List<BoxPosition> = boxesWithInternalIndex()

fun SpriteSheetConfig.normalize(defaultConfig: SpriteSheetConfig = SpriteSheetConfig.default3x3()): SpriteSheetConfig {
    val validationError = validateNormalGeometry()
    if (isUninitialized() || validationError != null) return defaultConfig
    val normalBoxes = boxesWithInternalIndex()
    val validMouthCrop = mouthCrop?.takeIf { runCatching { it.fits(normalBoxes) }.getOrDefault(false) }
    return copy(
        boxes = normalBoxes,
        faceCrop = faceCrop?.takeIf { runCatching { it.fits(normalBoxes) }.getOrDefault(false) },
        mouthFrames = mouthFrames?.takeIf { it.fits(frameCount) },
        mouthCrop = validMouthCrop,
        mouthMode = if (mouthMode == SpriteMouthMode.REGION && validMouthCrop == null) {
            SpriteMouthMode.STATE_ANIMATION
        } else mouthMode,
    )
}
