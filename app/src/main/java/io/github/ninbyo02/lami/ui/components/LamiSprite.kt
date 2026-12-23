package io.github.ninbyo02.lami.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.annotation.DrawableRes
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteMuteMaskColor
import io.github.ninbyo02.lami.data.muteMaskRegions
import io.github.ninbyo02.lami.data.normalize
import io.github.ninbyo02.lami.sprite.SpriteImageLimits
import io.github.ninbyo02.lami.sprite.SpriteMouthCompositionCache
import io.github.ninbyo02.lami.sprite.SpriteMouthCompositor
import io.github.ninbyo02.lami.sprite.SpriteMouthFrameKey
import io.github.ninbyo02.lami.sprite.SpriteSheetData
import io.github.ninbyo02.lami.sprite.SpriteSheetLoadResult
import io.github.ninbyo02.lami.sprite.rememberLamiSpriteSheetState
import io.github.ninbyo02.lami.viewmodels.LamiState
import io.github.ninbyo02.lami.viewmodels.LamiStatus
import io.github.ninbyo02.lami.ui.components.mapToLamiSpriteStatus
import kotlinx.coroutines.flow.collect
import kotlin.math.roundToInt

private val DefaultSpriteSheetConfig = SpriteSheetConfig.default3x3()

// ダーク時の白ピークを抑えて眩しさを軽減するためのゲイン
private const val NightSpriteColorGain = 0.90f
// ダーク時の黒つぶれを防ぐための微小バイアス
private const val NightSpriteColorBias = 6f

@Composable
fun LamiSprite(
    spriteRes: Int,
    frameIndex: Int,
    frameWidth: Int,
    frameHeight: Int,
    columns: Int,
    modifier: Modifier = Modifier,
) {
    val bitmap = rememberSpriteSheet(spriteRes)
    val resolvedFrameWidth = frameWidth.takeIf { it > 0 } ?: bitmap.width
    val resolvedFrameHeight = frameHeight.takeIf { it > 0 } ?: bitmap.height

    val cols = columns.coerceAtLeast(1)
    val safeFrame = frameIndex.coerceAtLeast(0)
    val col = safeFrame % cols
    val row = safeFrame / cols

    val srcX = col * resolvedFrameWidth
    val srcY = row * resolvedFrameHeight
    val spriteColorFilter = rememberNightSpriteColorFilterForDarkTheme()
    val spritePaint = remember(spriteColorFilter) {
        Paint().apply { colorFilter = spriteColorFilter }
    }

    Canvas(modifier = modifier) {
        val dstW = size.width.roundToInt().coerceAtLeast(1)
        val dstH = size.height.roundToInt().coerceAtLeast(1)
        val side = dstW.coerceAtMost(dstH)
        val offsetX = (dstW - side) / 2
        val offsetY = (dstH - side) / 2

        drawIntoCanvas { canvas ->
            canvas.drawImageRect(
                image = bitmap,
                srcOffset = IntOffset(srcX, srcY),
                srcSize = IntSize(resolvedFrameWidth, resolvedFrameHeight),
                dstOffset = IntOffset(offsetX, offsetY),
                dstSize = IntSize(side, side),
                paint = spritePaint
            )
        }
    }
}

@Immutable
data class LamiSprite3x3Layout(
    val sizeDp: Dp = 48.dp,
    val contentOffsetDp: Dp = 0.dp,
    val contentOffsetYDp: Dp = 0.dp,
)

@Immutable
data class LamiSprite3x3FrameOverrides(
    val frameXOffsetPxMap: Map<Int, Int> = emptyMap(),
    val frameYOffsetPxMap: Map<Int, Int> = emptyMap(),
    val frameSrcOffsetMap: Map<Int, IntOffset> = emptyMap(),
    val frameSrcSizeMap: Map<Int, IntSize> = emptyMap(),
    val autoCropTransparentArea: Boolean = false,
    val frameSizePx: IntSize? = null,
    val frameMaps: LamiSpriteFrameMaps? = null,
)

@Composable
fun LamiSprite3x3(
    frameIndex: Int,
    modifier: Modifier = Modifier,
    layout: LamiSprite3x3Layout = LamiSprite3x3Layout(),
    frameOverrides: LamiSprite3x3FrameOverrides = LamiSprite3x3FrameOverrides(),
    spriteSheetConfig: SpriteSheetConfig = DefaultSpriteSheetConfig,
    frameIndexProvider: (() -> Int)? = null,
    sheetData: SpriteSheetData? = null,
    darkThemeOverride: Boolean? = null,
    mouthFrameIndexProvider: ((Int) -> Int?)? = null,
    prewarmMouthFrames: Boolean = true,
    showMuteMask: Boolean = false,
) {
    val sizeDp = layout.sizeDp
    val contentOffsetDp = layout.contentOffsetDp
    val contentOffsetYDp = layout.contentOffsetYDp
    val frameXOffsetPxMap = frameOverrides.frameXOffsetPxMap
    val frameYOffsetPxMap = frameOverrides.frameYOffsetPxMap
    val frameSrcOffsetMap = frameOverrides.frameSrcOffsetMap
    val frameSrcSizeMap = frameOverrides.frameSrcSizeMap
    val autoCropTransparentArea = frameOverrides.autoCropTransparentArea
    val frameSizePx = frameOverrides.frameSizePx
    val frameMaps = frameOverrides.frameMaps
    val normalizedConfig = remember(spriteSheetConfig, sheetData?.isOverride) {
        spriteSheetConfig.normalize(DefaultSpriteSheetConfig, bundledImage = sheetData?.isOverride == false)
    }
    val sheet = if (sheetData != null) {
        sheetData
    } else {
        val spriteSheetState by rememberLamiSpriteSheetState(normalizedConfig)
        (spriteSheetState as? SpriteSheetLoadResult.Success)?.data ?: return
    }
    val density = LocalDensity.current
    val dstSize = with(density) { sizeDp.roundToPx().coerceAtLeast(1).let { IntSize(it, it) } }
    val contentOffset = with(density) { IntOffset(contentOffsetDp.roundToPx(), contentOffsetYDp.roundToPx()) }
    val geometry = remember(
        sheet, normalizedConfig, frameSizePx, frameMaps, frameSrcOffsetMap, frameSrcSizeMap,
        autoCropTransparentArea, dstSize, contentOffset, frameXOffsetPxMap, frameYOffsetPxMap,
    ) {
        SpriteDrawGeometryCache { index ->
            val source = sheet.frameRegion(index)?.let { SpriteFrameRegion(it.srcOffset, it.srcSize) }
            resolveSpriteDrawGeometry(
                frameIndex = index,
                sheetRegion = source,
                defaultFrameSize = frameSizePx ?: frameMaps?.frameSize ?: source?.srcSize
                    ?: IntSize(normalizedConfig.frameWidth, normalizedConfig.frameHeight),
                frameMaps = frameMaps,
                frameSrcOffsetMap = frameSrcOffsetMap,
                frameSrcSizeMap = frameSrcSizeMap,
                autoCrop = autoCropTransparentArea,
                dstSize = dstSize,
                contentOffset = contentOffset,
                frameXOffsetPxMap = frameXOffsetPxMap,
                frameYOffsetPxMap = frameYOffsetPxMap,
            )
        }
    }
    val spriteColorFilter = rememberNightSpriteColorFilterForDarkTheme(darkThemeOverride = darkThemeOverride)
    val maskRegions = remember(normalizedConfig, sheet.isOverride, showMuteMask) {
        if (showMuteMask) normalizedConfig.muteMaskRegions(sheet.isOverride).associateBy { it.frameIndex }
        else emptyMap()
    }
    val maskBitmap = if (maskRegions.isNotEmpty()) {
        val resource = if (normalizedConfig.muteMask?.effectiveColor == SpriteMuteMaskColor.BLACK) {
            R.drawable.lami_mute_mask_black
        } else R.drawable.lami_mute_mask_white
        rememberSpriteSheet(resource)
    } else null
    val useMouthComposition = mouthFrameIndexProvider != null &&
        normalizedConfig.effectiveMouthMode(sheet.isOverride) == SpriteMouthMode.REGION
    val context = LocalContext.current
    val mouthCacheBytes = remember(context) { SpriteImageLimits.forDevice(context).mouthCacheBytes }
    val mouthCache = remember(sheet.bitmap, normalizedConfig.boxes, normalizedConfig.mouthCrop, useMouthComposition, mouthCacheBytes) {
        if (useMouthComposition) {
            SpriteMouthCompositor.create(sheet.bitmap, normalizedConfig)?.let { SpriteMouthCompositionCache(it, mouthCacheBytes) }
        } else null
    }
    val composedImages = mouthCache?.images?.collectAsState()
    val latestBaseIndex = rememberUpdatedState(frameIndex)
    val latestBaseProvider = rememberUpdatedState(frameIndexProvider)
    val latestMouthProvider = rememberUpdatedState(mouthFrameIndexProvider)
    val latestShowMuteMask = rememberUpdatedState(showMuteMask)
    val mouthFrames = normalizedConfig.effectiveMouthFrames(sheet.isOverride)
    val lastIndex = (normalizedConfig.frameCount - 1).coerceAtLeast(0)
    LaunchedEffect(mouthCache, mouthFrames, lastIndex, prewarmMouthFrames) {
        val cache = mouthCache ?: return@LaunchedEffect
        if (prewarmMouthFrames) mouthFrames?.let { cache.prepare(it.donorFrames(), it.permittedFrames.orEmpty()) }
        snapshotFlow {
            if (latestShowMuteMask.value) return@snapshotFlow null
            val baseIndex = (latestBaseProvider.value?.invoke() ?: latestBaseIndex.value).coerceIn(0, lastIndex)
            val mouthIndex = latestMouthProvider.value?.invoke(baseIndex)
            mouthIndex?.takeIf { it in 0..lastIndex }?.let { SpriteMouthFrameKey(baseIndex, it) }
        }.collect { frame -> frame?.let { cache.load(it) } }
    }
    // Isolate frame redraws from parent drawing; retain default compositing and no clipping.
    Canvas(modifier = modifier.size(sizeDp).graphicsLayer()) {
        // Snapshot reads here invalidate drawing, not composition or layout.
        val index = (frameIndexProvider?.invoke() ?: frameIndex)
            .coerceIn(0, lastIndex)
        val frame = geometry.get(index) ?: return@Canvas
        val mouthIndex = if (!showMuteMask && mouthCache != null) mouthFrameIndexProvider?.invoke(index) else null
        val composed = mouthIndex?.let { composedImages?.value?.get(SpriteMouthFrameKey(index, it)) }
        // Translate the existing absolute drawing rectangle into the composed frame's local coordinates.
        val localRegion = composed?.let { image ->
            val origin = mouthCache?.normalOrigin(index) ?: return@let null
            val offset = frame.region.srcOffset - origin
            frame.region.copy(srcOffset = offset).takeIf {
                offset.x >= 0 && offset.y >= 0 &&
                    offset.x <= image.width - it.srcSize.width && offset.y <= image.height - it.srcSize.height
            }
        }
        val drawn = drawFrameRegion(
            sheet = if (localRegion != null) composed else sheet.imageBitmap,
            region = localRegion ?: frame.region,
            dstSize = dstSize,
            dstOffset = frame.dstOffset,
            colorFilter = spriteColorFilter,
            placeholder = { offset, size -> drawFramePlaceholder(offset, size) },
        )
        if (drawn && maskBitmap != null) {
            maskRegions[index]?.let { region ->
                drawSpriteMuteMask(maskBitmap, region, frame, dstSize, spriteColorFilter)
            }
        }
    }
}

@Immutable
data class LamiSpriteFrameMaps(
    val offsetMap: Map<Int, IntOffset>,
    val sizeMap: Map<Int, IntSize>,
    val frameSize: IntSize,
    val columns: Int,
)

fun LamiSpriteFrameMaps.toFrameXOffsetPxMap(): Map<Int, Int> {
    val frameWidth = frameSize.width.coerceAtLeast(1)
    val safeColumns = columns.coerceAtLeast(1)
    return offsetMap.mapValues { (index, offset) ->
        val colLeft = (index % safeColumns) * frameWidth
        offset.x - colLeft
    }
}

fun LamiSpriteFrameMaps.toFrameYOffsetPxMap(): Map<Int, Int> {
    val frameHeight = frameSize.height.coerceAtLeast(1)
    val safeColumns = columns.coerceAtLeast(1)
    return offsetMap.mapValues { (index, offset) ->
        val rowTop = (index / safeColumns) * frameHeight
        offset.y - rowTop
    }
}

@Composable
private fun rememberSpriteSheet(@DrawableRes resId: Int): ImageBitmap {
    val context = LocalContext.current
    return remember(resId) {
        BitmapFactory
            .decodeResource(context.resources, resId)
            .asImageBitmap()
    }
}

@Immutable
data class LamiSpritePresentation(
    val shape: Shape = RoundedCornerShape(8.dp),
    val backgroundColor: Color? = null,
    val contentPadding: Dp = 6.dp,
    val contentOffsetYDp: Dp = 0.dp,
    val tightContainer: Boolean = false,
    val maxStatusSpriteSizeDp: Dp = 100.dp,
)

internal val LamiAvatarShape = RoundedCornerShape(8.dp)

internal fun headerAvatarLayout(size: Dp) =
    LamiStatusSpriteLayout(sizeDp = size, contentOffsetDp = 0.dp)

internal val LiveAvatarSize = 48.dp

internal fun liveAvatarLayout() = LamiStatusSpriteLayout(sizeDp = LiveAvatarSize)

internal fun aboutAvatarPresentation(size: Dp) = LamiSpritePresentation(
    shape = CircleShape,
    contentPadding = 0.dp,
    contentOffsetYDp = 2.dp,
    tightContainer = true,
    maxStatusSpriteSizeDp = size,
)

@Composable
fun LamiSprite(
    state: LamiState,
    lamiStatus: LamiStatus? = null,
    sizeDp: Dp,
    modifier: Modifier = Modifier,
    presentation: LamiSpritePresentation = LamiSpritePresentation(),
    options: LamiStatusSpriteOptions = LamiStatusSpriteOptions(),
    syncEpochMs: Long = 0L,
) {
    val resolvedBackgroundColor = resolveLamiSpriteBackgroundColor(
        state = state,
        backgroundColor = presentation.backgroundColor,
    )
    val spriteStatus = mapToLamiSpriteStatus(
        lamiState = state,
        lamiStatus = lamiStatus,
    )

    val spriteSize = (sizeDp - (presentation.contentPadding * 2)).coerceAtLeast(0.dp)
    val containerSize = if (presentation.tightContainer) spriteSize else sizeDp
    val resolvedPadding = if (presentation.tightContainer) 0.dp else presentation.contentPadding

    Box(
        modifier = modifier
            .size(containerSize)
            .background(resolvedBackgroundColor, presentation.shape)
            // 内側：スプライトを中央に収めるための padding（tightContainer 時は余白を無効化）
            .padding(resolvedPadding),
        contentAlignment = Alignment.Center
    ) {
        LamiStatusSprite(
            status = spriteStatus,
            modifier = Modifier.clip(presentation.shape),
            layout = LamiStatusSpriteLayout(
                sizeDp = spriteSize,
                maxSizeDp = presentation.maxStatusSpriteSizeDp,
                // センター表示に揃えるためオフセットを 0.dp に固定する
                contentOffsetDp = 0.dp,
                contentOffsetYDp = presentation.contentOffsetYDp,
            ),
            options = options,
            syncEpochMs = syncEpochMs,
        )
    }
}

@Composable
fun rememberInvertColorFilterForDarkTheme(
    contrast: Float = 1.15f,
    brightness: Float = 0.25f,
): ColorFilter? {
    return rememberBrightContrastColorFilterForDarkTheme(
        contrast = contrast,
        brightness = brightness,
    )
}

@Composable
fun rememberNightSpriteColorFilterForDarkTheme(
    gain: Float = NightSpriteColorGain,
    bias: Float = NightSpriteColorBias,
    darkThemeOverride: Boolean? = null,
): ColorFilter? {
    val darkTheme = darkThemeOverride ?: isSystemInDarkTheme()
    return remember(darkTheme, gain, bias) {
        if (!darkTheme) {
            null
        } else {
            val matrix = ColorMatrix(
                floatArrayOf(
                    gain, 0f, 0f, 0f, bias,
                    0f, gain, 0f, 0f, bias,
                    0f, 0f, gain, 0f, bias,
                    0f, 0f, 0f, 1f, 0f,
                )
            )
            ColorFilter.colorMatrix(matrix)
        }
    }
}

@Composable
fun rememberBrightContrastColorFilterForDarkTheme(
    contrast: Float = 1.15f,
    brightness: Float = 0.25f,
): ColorFilter? {
    val darkTheme = isSystemInDarkTheme()
    return remember(darkTheme, contrast, brightness) {
        if (!darkTheme) {
            null
        } else {
            val brightnessOffset = 255f * brightness
            val matrix = ColorMatrix(
                floatArrayOf(
                    contrast, 0f, 0f, 0f, brightnessOffset,
                    0f, contrast, 0f, 0f, brightnessOffset,
                    0f, 0f, contrast, 0f, brightnessOffset,
                    0f, 0f, 0f, 1f, 0f,
                )
            )
            ColorFilter.colorMatrix(matrix)
        }
    }
}
