package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.runtime.saveable.listSaver
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteMuteMaskConfig
import io.github.ninbyo02.lami.data.boxesWithInternalIndex

data class BoxPosition(val x: Int, val y: Int)

data class SpriteSheetSnapshot(
    val boxSizePx: Int,
    val boxPositions: List<BoxPosition>,
    val mouthFrames: SpriteMouthFrames? = null,
    val mouthCrop: SpriteMouthCrop? = null,
    val mouthMode: SpriteMouthMode? = null,
    val muteMask: SpriteMuteMaskConfig? = null,
)

internal const val DEFAULT_BOX_SIZE_PX = 88

internal fun clampPosition(
    position: BoxPosition,
    boxSizePx: Int,
    sheetWidth: Int,
    sheetHeight: Int
): BoxPosition {
    val maxX = (sheetWidth - boxSizePx).coerceAtLeast(0)
    val maxY = (sheetHeight - boxSizePx).coerceAtLeast(0)
    return BoxPosition(
        x = position.x.coerceIn(0, maxX),
        y = position.y.coerceIn(0, maxY)
    )
}

internal fun boxPositionsSaver() = listSaver<List<BoxPosition>, Int>(
    save = { list -> list.flatMap { position -> listOf(position.x, position.y) } },
    restore = { flat ->
        flat.chunked(2).map { (x, y) ->
            BoxPosition(x = x, y = y)
        }
    }
)

internal fun spriteSheetSnapshotSaver() = listSaver<SpriteSheetSnapshot, Any>(
    save = { snapshot ->
        buildList {
            add(snapshot.boxSizePx)
            add(snapshot.boxPositions.size)
            snapshot.boxPositions.forEach { position ->
                add(position.x)
                add(position.y)
            }
            // Preserve the old face-crop slot so saved state still restores its mouth settings.
            add(0)
            add(snapshot.mouthFrames ?: 0)
            add(snapshot.mouthCrop ?: 0)
            add(snapshot.mouthMode?.name ?: "")
            add(snapshot.muteMask ?: 0)
        }
    },
    restore = { values ->
        if (values.size < 2) {
            SpriteSheetSnapshot(
                boxSizePx = DEFAULT_BOX_SIZE_PX,
                boxPositions = defaultBoxPositions(),
            )
        } else {
            val restoredBoxSize = values[0] as Int
            val restoredCount = (values[1] as Int).coerceAtLeast(0)
            val restoredPositions = mutableListOf<BoxPosition>()
            var cursor = 2
            repeat(restoredCount) {
                val x = values.getOrNull(cursor) as? Int ?: 0
                val y = values.getOrNull(cursor + 1) as? Int ?: 0
                restoredPositions.add(BoxPosition(x, y))
                cursor += 2
            }
            SpriteSheetSnapshot(
                boxSizePx = restoredBoxSize,
                boxPositions = restoredPositions,
                mouthFrames = values.getOrNull(cursor + 1) as? SpriteMouthFrames,
                mouthCrop = values.getOrNull(cursor + 2) as? SpriteMouthCrop,
                mouthMode = SpriteMouthMode.entries.firstOrNull { it.name == values.getOrNull(cursor + 3) },
                muteMask = values.getOrNull(cursor + 4) as? SpriteMuteMaskConfig,
            )
        }
    }
)

internal fun defaultBoxPositions(): List<BoxPosition> =
    SpriteSheetConfig.default3x3()
        .boxesWithInternalIndex()
        .sortedBy { it.frameIndex }
            .map { box -> BoxPosition(box.x, box.y) }
