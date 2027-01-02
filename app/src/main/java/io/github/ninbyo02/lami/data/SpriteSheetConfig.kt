package io.github.ninbyo02.lami.data

import android.content.Context
import android.os.Parcelable
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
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

/** Legacy face-crop payload retained for older JSON and Android parcel restoration. */
@Parcelize
data class SpriteFaceCrop(
    val sizePx: Int,
    val offsets: List<SpriteFaceOffset>,
) : Parcelable

enum class JapaneseVowel(val label: String) {
    A("あ"), I("い"), U("う"), E("え"), O("お"),
}

/** The five vowel donors in the same sheet, using zero-based indices. */
@Parcelize
data class SpriteVowelFrames(
    val a: Int?,
    val i: Int?,
    val u: Int?,
    val e: Int?,
    val o: Int?,
) : Parcelable {
    fun frame(vowel: JapaneseVowel): Int? = when (vowel) {
        JapaneseVowel.A -> a
        JapaneseVowel.I -> i
        JapaneseVowel.U -> u
        JapaneseVowel.E -> e
        JapaneseVowel.O -> o
    }

    fun withFrame(vowel: JapaneseVowel, index: Int): SpriteVowelFrames = when (vowel) {
        JapaneseVowel.A -> copy(a = index)
        JapaneseVowel.I -> copy(i = index)
        JapaneseVowel.U -> copy(u = index)
        JapaneseVowel.E -> copy(e = index)
        JapaneseVowel.O -> copy(o = index)
    }

    fun fits(frameCount: Int): Boolean = JapaneseVowel.entries.all { vowel ->
        frame(vowel)?.let { it in 0 until frameCount } == true
    }
}

/** Internal, zero-based frame indices for audio-driven mouth poses. */
@Parcelize
data class SpriteMouthFrames(
    val closed: Int,
    val small: Int,
    val open: Int,
    val vowelFrames: SpriteVowelFrames? = null,
    // Retained to migrate the previous sheet-wide switch into per-animation settings.
    val vowelSyncEnabled: Boolean = false,
    val permittedFrames: List<Int>? = null,
    val requiresCropReview: Boolean = false,
) : Parcelable {
    private fun levelFramesFit(frameCount: Int): Boolean =
        closed in 0 until frameCount && small in 0 until frameCount && open in 0 until frameCount

    fun fits(frameCount: Int): Boolean = levelFramesFit(frameCount) &&
        vowelFrames?.fits(frameCount) != false && (!vowelSyncEnabled || vowelFrames != null) &&
        permittedFrames?.let { indices -> indices.size == validPermissions(indices, frameCount).size } != false

    val activeVowels: SpriteVowelFrames?
        get() = vowelFrames.takeUnless { requiresCropReview }

    fun normalized(frameCount: Int): SpriteMouthFrames? {
        if (!levelFramesFit(frameCount)) return null
        val validVowels = vowelFrames?.takeIf { it.fits(frameCount) }
        return copy(
            vowelFrames = validVowels,
            vowelSyncEnabled = vowelSyncEnabled && validVowels != null,
            permittedFrames = permittedFrames?.let { validPermissions(it, frameCount) },
        )
    }

    fun donorFrames(): List<Int> = JapaneseVowel.entries.mapNotNull { activeVowels?.frame(it) }

    fun permitsReplacement(frameIndex: Int): Boolean = permittedFrames?.contains(frameIndex) == true

    fun withPermissionDefaults(isOverride: Boolean, frameCount: Int): SpriteMouthFrames =
        if (permittedFrames != null) this else copy(
            permittedFrames = if (!isOverride && frameCount == 9) listOf(1, 2, 3, 6) else emptyList(),
        )

    fun withPermission(frameIndex: Int, permitted: Boolean): SpriteMouthFrames {
        val indices = permittedFrames.orEmpty()
        return copy(permittedFrames = if (permitted) (indices + frameIndex).distinct().sorted() else indices - frameIndex)
    }

    fun configuredVowels(): SpriteVowelFrames = vowelFrames ?: SpriteVowelFrames(open, small, small, open, open)

    companion object {
        private fun validPermissions(indices: List<Int>, frameCount: Int): List<Int> =
            indices.filterNotNull().filter { it in 0 until frameCount }.distinct().sorted()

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
    val faceCrop: SpriteFaceCrop? = null, // Legacy JSON/parcel field; omitted from new settings.
    val mouthFrames: SpriteMouthFrames? = null,
    val mouthMode: SpriteMouthMode? = null,
    val mouthCrop: SpriteMouthCrop? = null,
    val muteMask: SpriteMuteMaskConfig? = null,
) : Parcelable {
    @IgnoredOnParcel
    val frameCount: Int = (rows * cols).coerceAtLeast(0)

    fun toJson(gson: Gson = Gson()): String = gson.toJson(
        if (faceCrop == null) this else copy(faceCrop = null)
    )

    fun validate(): String? {
        validateNormalGeometry()?.let { return it }
        if (mouthFrames?.fits(frameCount) == false) {
            return "口パク用コマは1〜${frameCount}の範囲で指定してください"
        }
        if (mouthCrop?.fits(boxesWithInternalIndex()) == false) {
            return "口枠は各コマの通常範囲内に収めてください"
        }
        if (mouthMode == SpriteMouthMode.REGION && mouthCrop == null) {
            return "口領域合成の口枠を設定してください"
        }
        if (muteMask?.fits(frameCount) == false) {
            return "マスクのサイズとコマ別補正を確認してください"
        }
        return null
    }

    internal fun validateNormalGeometry(): String? {
        if (rows <= 0) return "rows は1以上にしてください"
        if (cols <= 0) return "cols は1以上にしてください"
        if (frameWidth <= 0 || frameHeight <= 0) {
            return "frameWidth と frameHeight は1以上の整数にしてください"
        }
        val expectedFrameCount = rows.toLong() * cols
        if (boxes.size.toLong() != expectedFrameCount) {
            return "boxes の数は rows×cols ($expectedFrameCount) と一致させてください"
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
            muteMask = null,
        )
    }

    /** All display targets use the normal frames, including callers with the old face-crop option. */
    @Suppress("UNUSED_PARAMETER")
    fun displayBoxes(useFaceCrop: Boolean): List<BoxPosition> = boxesWithInternalIndex()

    fun effectiveMouthMode(isOverride: Boolean): SpriteMouthMode {
        val validCrop = mouthCrop?.fits(boxesWithInternalIndex()) == true
        return when (mouthMode) {
            SpriteMouthMode.REGION -> if (validCrop) SpriteMouthMode.REGION else SpriteMouthMode.STATE_ANIMATION
            SpriteMouthMode.FULL_FRAME -> SpriteMouthMode.FULL_FRAME
            SpriteMouthMode.STATE_ANIMATION -> SpriteMouthMode.STATE_ANIMATION
            null -> when {
                validCrop -> SpriteMouthMode.REGION
                mouthFrames?.normalized(frameCount) != null || !isOverride -> SpriteMouthMode.FULL_FRAME
                else -> SpriteMouthMode.STATE_ANIMATION
            }
        }
    }

    fun effectiveMouthFrames(isOverride: Boolean): SpriteMouthFrames? {
        val mode = effectiveMouthMode(isOverride)
        if (mode == SpriteMouthMode.STATE_ANIMATION) return null
        val frames = mouthFrames?.normalized(frameCount) ?: when (mode) {
            SpriteMouthMode.REGION -> SpriteMouthFrames.standardComposition(frameCount)
            else -> SpriteMouthFrames.standard(frameCount)
        }
        return if (mode == SpriteMouthMode.REGION) frames.withPermissionDefaults(isOverride, frameCount)
            else frames.copy(vowelFrames = null, vowelSyncEnabled = false)
    }

    fun hasBundledNormalGeometry(): Boolean =
        rows == 3 && cols == 3 && frameWidth == 88 && frameHeight == 88 &&
            boxesWithInternalIndex().sortedBy { it.frameIndex } == LEGACY_SAFE_FALLBACK.boxes

    /** Applied only when the repository is displaying the bundled PNG. */
    fun withBundledMouthDefaults(): SpriteSheetConfig {
        val config = if (mouthMode == null && mouthCrop == null && hasBundledNormalGeometry()) {
            copy(
                mouthMode = SpriteMouthMode.REGION,
                mouthCrop = SpriteMouthCrop.BUNDLED,
                mouthFrames = mouthFrames ?: SpriteMouthFrames.standardComposition(frameCount),
            )
        } else this
        val frames = config.mouthFrames
        return if (frames != null && config.effectiveMouthMode(isOverride = false) == SpriteMouthMode.REGION) {
            config.copy(mouthFrames = frames.withPermissionDefaults(isOverride = false, frameCount = config.frameCount))
        } else config
    }

    companion object {
        private const val DEFAULT_ASSET_PATH = "sprite_default_settings.json"
        private val strictGson = GsonBuilder().setStrictness(Strictness.STRICT).create()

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

        fun fromJson(json: String, gson: Gson = strictGson): SpriteSheetConfig? {
            return try {
                val sheet = strictGson.fromJson(json, JsonObject::class.java) ?: return null
                val boxes = requireNotNull(sheet.getAsJsonArray("boxes")).map { element ->
                    val box = element.asJsonObject
                    BoxPosition(
                        frameIndex = box.requiredInt("frameIndex"),
                        x = box.requiredInt("x"),
                        y = box.requiredInt("y"),
                        width = box.requiredInt("width"),
                        height = box.requiredInt("height"),
                    )
                }
                // Older files may include frameCount. The constructor derives it from the grid.
                SpriteSheetConfig(
                    rows = sheet.requiredInt("rows"),
                    cols = sheet.requiredInt("cols"),
                    frameWidth = sheet.requiredInt("frameWidth"),
                    frameHeight = sheet.requiredInt("frameHeight"),
                    boxes = boxes,
                    insertionEnabled = gson.fromJson(sheet.get("insertionEnabled"), Boolean::class.javaObjectType)
                        ?: false,
                    faceCrop = sheet.readOptionalObject("faceCrop") { crop ->
                        SpriteFaceCrop(crop.requiredInt("sizePx"), crop.readOffsets())
                    },
                    mouthFrames = sheet.readOptionalObject("mouthFrames") { it.readMouthFrames(gson) },
                    mouthMode = gson.fromJson(sheet.get("mouthMode"), SpriteMouthMode::class.java),
                    mouthCrop = sheet.readOptionalObject("mouthCrop") { crop ->
                        SpriteMouthCrop(crop.requiredInt("widthPx"), crop.requiredInt("heightPx"), crop.readOffsets())
                    },
                    muteMask = gson.fromJson(sheet.get("muteMask"), SpriteMuteMaskConfig::class.java),
                ).takeIf { it.validateNormalGeometry() == null }
            } catch (ex: RuntimeException) {
                null
            }
        }

        private fun JsonObject.optionalValue(name: String): JsonElement? = get(name)?.takeUnless { it.isJsonNull }

        private fun <T> JsonObject.readOptionalObject(name: String, decode: (JsonObject) -> T): T? {
            val value = optionalValue(name) ?: return null
            return try {
                decode(value.asJsonObject)
            } catch (ex: RuntimeException) {
                null
            }
        }

        private fun JsonObject.requiredInt(name: String): Int = requireNotNull(get(name)).asExactInt()

        private fun JsonElement.asExactInt(): Int {
            require(this is JsonPrimitive && isNumber)
            return asBigDecimal.intValueExact()
        }

        private fun JsonObject.readOffsets(): List<SpriteFaceOffset> =
            requireNotNull(getAsJsonArray("offsets")).map { element ->
                val offset = element.asJsonObject
                SpriteFaceOffset(offset.requiredInt("x"), offset.requiredInt("y"))
            }

        private fun JsonObject.readMouthFrames(gson: Gson): SpriteMouthFrames = SpriteMouthFrames(
            closed = requiredInt("closed"),
            small = requiredInt("small"),
            open = requiredInt("open"),
            vowelFrames = gson.fromJson(get("vowelFrames"), SpriteVowelFrames::class.java),
            vowelSyncEnabled = gson.fromJson(get("vowelSyncEnabled"), Boolean::class.javaObjectType) ?: false,
            permittedFrames = optionalValue("permittedFrames")?.asJsonArray?.mapNotNull { element ->
                element.takeUnless { it.isJsonNull }?.asExactInt()
            },
            requiresCropReview = gson.fromJson(get("requiresCropReview"), Boolean::class.javaObjectType) ?: false,
        )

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

fun SpriteSheetConfig.normalize(
    defaultConfig: SpriteSheetConfig = SpriteSheetConfig.default3x3(),
    bundledImage: Boolean = false,
): SpriteSheetConfig {
    val validationError = validateNormalGeometry()
    if (isUninitialized() || validationError != null) return defaultConfig
    val normalBoxes = boxesWithInternalIndex()
    val bundledGeometry = bundledImage && hasBundledNormalGeometry()
    val validMouthCrop = mouthCrop?.let { runCatching { it.sharedFor(normalBoxes, bundledGeometry) }.getOrNull() }
    val needsMouthReview = mouthCrop?.let { crop ->
        runCatching { !crop.hasCommonPosition && !(bundledGeometry && crop.isLegacyBundled) }.getOrDefault(true)
    } == true
    val normalizedMouthFrames = mouthFrames?.normalized(frameCount)?.let { frames ->
        // A legacy custom union can include pixels outside the old patches. Re-enable after previewing it.
        if (needsMouthReview || mouthMode == SpriteMouthMode.REGION && validMouthCrop == null) {
            frames.copy(vowelSyncEnabled = false, requiresCropReview = true)
        }
        else frames
    }
    return copy(
        boxes = normalBoxes,
        faceCrop = null,
        mouthFrames = normalizedMouthFrames,
        mouthCrop = validMouthCrop,
        muteMask = muteMask?.normalized(frameCount),
        mouthMode = if (mouthMode == SpriteMouthMode.REGION && validMouthCrop == null) {
            SpriteMouthMode.STATE_ANIMATION
        } else mouthMode,
    )
}
