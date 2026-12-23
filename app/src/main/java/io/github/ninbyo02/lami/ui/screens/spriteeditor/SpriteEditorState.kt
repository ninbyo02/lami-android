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
    val safeBitmap = immutableArgb8888(bitmap)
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

/** Keep both undo and redo within one retained-bitmap budget. */
internal class SpriteEditorHistory(private val budgetBytes: Long) {
    private class Snapshot(state: SpriteEditorState) {
        val bitmap = immutableArgb8888(state.bitmap)
        val selection = state.selection
        val sheetConfig = state.sheetConfig
        val imageSource = state.imageSource
    }

    private val undo = ArrayDeque<Snapshot>()
    private val redo = ArrayDeque<Snapshot>()

    fun record(current: SpriteEditorState) {
        redo.clear()
        addSnapshot(undo, redo, current)
    }

    fun undo(current: SpriteEditorState): SpriteEditorState? {
        val snapshot = undo.removeLastOrNull() ?: return null
        addSnapshot(redo, undo, current)
        return current.restore(snapshot)
    }

    fun redo(current: SpriteEditorState): SpriteEditorState? {
        val snapshot = redo.removeLastOrNull() ?: return null
        addSnapshot(undo, redo, current)
        return current.restore(snapshot)
    }

    private fun addSnapshot(target: ArrayDeque<Snapshot>, other: ArrayDeque<Snapshot>, current: SpriteEditorState) {
        val incomingBytes = maxOf(
            current.bitmap.allocationByteCount.toLong(),
            current.bitmap.width.toLong() * current.bitmap.height * 4L,
        )
        if (incomingBytes > budgetBytes) {
            undo.clear()
            redo.clear()
            return
        }
        // Release old history references before making any new immutable copy. A snapshot can
        // still be referenced by the editor or renderer, so leave reclamation to the runtime.
        while (undo.size + redo.size >= MAX_HISTORY || retainedBytes() > budgetBytes - incomingBytes) {
            if (target.isNotEmpty()) target.removeFirst() else other.removeFirst()
        }
        target.addLast(Snapshot(current))
    }

    private fun retainedBytes(): Long =
        undo.sumOf { it.bitmap.allocationByteCount.toLong() } + redo.sumOf { it.bitmap.allocationByteCount.toLong() }

    private fun SpriteEditorState.restore(snapshot: Snapshot): SpriteEditorState {
        val normalized = rectNormalizeClamp(snapshot.selection, snapshot.bitmap.width, snapshot.bitmap.height)
        return copy(
            bitmap = snapshot.bitmap,
            imageBitmap = snapshot.bitmap.asImageBitmap(),
            selection = normalized,
            widthInput = normalized.w.toString(),
            heightInput = normalized.h.toString(),
            sheetConfig = snapshot.sheetConfig,
            imageSource = snapshot.imageSource,
        )
    }

    private companion object {
        const val MAX_HISTORY = 10
    }
}

private fun immutableArgb8888(bitmap: Bitmap): Bitmap =
    if (bitmap.config == Bitmap.Config.ARGB_8888 && !bitmap.isMutable) bitmap else ensureArgb8888(bitmap)
