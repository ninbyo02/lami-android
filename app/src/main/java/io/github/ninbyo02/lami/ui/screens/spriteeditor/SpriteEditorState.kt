package io.github.ninbyo02.lami.ui.screens.spriteeditor

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import kotlin.ConsistentCopyVisibility
import kotlin.math.min

@ConsistentCopyVisibility
data class RectPx private constructor(
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
) {
    companion object {
        fun of(x: Int, y: Int, w: Int, h: Int): RectPx {
            return RectPx(x = x, y = y, w = w.coerceAtLeast(1), h = h.coerceAtLeast(1))
        }
    }

    fun moveBy(dx: Int, dy: Int): RectPx = copy(x = x + dx, y = y + dy)

    fun resize(newW: Int, newH: Int): RectPx = copy(w = newW.coerceAtLeast(1), h = newH.coerceAtLeast(1))
}

data class SpriteEditorState(
    val bitmap: Bitmap,
    val imageBitmap: ImageBitmap,
    val selection: RectPx,
    val clipboard: Bitmap?,
    val savedSnapshot: Bitmap?,
    val initialBitmap: Bitmap,
    val widthInput: String,
    val heightInput: String,
    val sheetConfig: SpriteSheetConfig? = null,
    val initialSheetConfig: SpriteSheetConfig? = sheetConfig,
    val savedSheetConfig: SpriteSheetConfig? = null,
    val imageSource: String = "適用中の画像",
) {
    fun withBitmap(newBitmap: Bitmap): SpriteEditorState {
        return copy(
            bitmap = newBitmap,
            imageBitmap = newBitmap.asImageBitmap(),
            sheetConfig = if (newBitmap.width == bitmap.width && newBitmap.height == bitmap.height) {
                sheetConfig
            } else {
                (sheetConfig ?: SpriteSheetConfig.default3x3()).centeredGrid(newBitmap.width, newBitmap.height)
            },
        )
    }

    fun withSelection(newSelection: RectPx): SpriteEditorState {
        return copy(
            selection = newSelection,
            widthInput = newSelection.w.toString(),
            heightInput = newSelection.h.toString(),
        )
    }

    internal fun resetToBundledSprite(bundledBitmap: Bitmap): SpriteEditorState {
        val normalized = ensureArgb8888(bundledBitmap)
        val nextSelection = rectNormalizeClamp(selection, normalized.width, normalized.height)
        return copy(
            bitmap = normalized,
            imageBitmap = normalized.asImageBitmap(),
            sheetConfig = SpriteSheetConfig.default3x3().withBundledMouthDefaults(),
            imageSource = "標準ラミィの画像",
        ).withSelection(nextSelection)
    }

    fun withClipboard(newClipboard: Bitmap?): SpriteEditorState = copy(clipboard = newClipboard)

    fun withSavedSnapshot(newSnapshot: Bitmap?): SpriteEditorState = copy(
        savedSnapshot = newSnapshot,
        savedSheetConfig = sheetConfig.takeIf { newSnapshot != null },
    )
}

fun createInitialEditorState(bitmap: Bitmap, config: SpriteSheetConfig? = null): SpriteEditorState {
    val safeBitmap = ensureArgb8888(bitmap)
    val startSize = min(32, min(safeBitmap.width.coerceAtLeast(1), safeBitmap.height.coerceAtLeast(1)))
    val selection = rectNormalizeClamp(
        rect = RectPx.of(0, 0, startSize, startSize),
        imageW = safeBitmap.width,
        imageH = safeBitmap.height,
    )
    val sheetConfig = config?.takeIf { it.fitsImage(safeBitmap.width, safeBitmap.height) }?.copy(faceCrop = null)
        ?: SpriteSheetConfig.default3x3().centeredGrid(safeBitmap.width, safeBitmap.height)
    return SpriteEditorState(
        bitmap = safeBitmap,
        imageBitmap = safeBitmap.asImageBitmap(),
        selection = selection,
        clipboard = null,
        savedSnapshot = null,
        initialBitmap = safeBitmap,
        widthInput = selection.w.toString(),
        heightInput = selection.h.toString(),
        sheetConfig = sheetConfig,
        initialSheetConfig = sheetConfig,
    )
}
