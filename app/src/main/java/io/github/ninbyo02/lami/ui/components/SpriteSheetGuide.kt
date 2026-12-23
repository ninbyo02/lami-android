package io.github.ninbyo02.lami.ui.components

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.boxesWithInternalIndex

/** Drawn over the bitmap in both sprite tools. These lines never enter the exported image. */
internal fun DrawScope.drawSpriteSheetGuide(
    config: SpriteSheetConfig,
    imageSize: IntSize,
    origin: Offset,
    scale: Float,
    selectedIndex: Int? = null,
    showRecommended: Boolean = true,
    exampleMouthCrop: SpriteMouthCrop? = null,
) {
    if (scale <= 0f || config.rows <= 0 || config.cols <= 0) return
    val cellWidth = imageSize.width / config.cols
    val cellHeight = imageSize.height / config.rows
    if (cellWidth <= 0 || cellHeight <= 0) return
    val stroke = 1.dp.toPx()
    val dash = PathEffect.dashPathEffect(floatArrayOf(stroke * 4, stroke * 3))
    val cellSize = Size(cellWidth * scale, cellHeight * scale)
    val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textSize = (minOf(cellSize.width, cellSize.height) * 0.14f).coerceIn(9.dp.toPx(), 16.dp.toPx())
    }
    if (showRecommended) {
        for (index in 0 until config.frameCount) {
            val topLeft = origin + Offset((index % config.cols) * cellSize.width, (index / config.cols) * cellSize.height)
            drawRect(Color(0xFF64748B), topLeft, cellSize, style = Stroke(stroke))
            if (minOf(cellSize.width, cellSize.height) >= 24.dp.toPx()) {
                drawIntoCanvas { canvas ->
                    val x = topLeft.x + stroke * 3
                    val y = topLeft.y + labelPaint.textSize + stroke * 2
                    labelPaint.style = Paint.Style.STROKE
                    labelPaint.strokeWidth = stroke * 2
                    labelPaint.color = android.graphics.Color.WHITE
                    canvas.nativeCanvas.drawText((index + 1).toString(), x, y, labelPaint)
                    labelPaint.style = Paint.Style.FILL
                    labelPaint.color = android.graphics.Color.BLACK
                    canvas.nativeCanvas.drawText((index + 1).toString(), x, y, labelPaint)
                }
            }
        }
    }
    config.boxesWithInternalIndex().forEach { box ->
        if (box.frameIndex == selectedIndex) {
            drawRect(
                color = Color.Red,
                topLeft = origin + Offset(box.x * scale, box.y * scale),
                size = Size(box.width * scale, box.height * scale),
                style = Stroke(stroke * 2),
            )
        }
    }
    val mouth = config.mouthCrop ?: exampleMouthCrop
    mouth?.regions(config.boxesWithInternalIndex())?.forEach { box ->
        if (showRecommended) {
            val mouthColor = Color(0xFF0D9488)
            val topLeft = origin + Offset(box.x * scale, box.y * scale)
            drawRect(
                color = mouthColor,
                topLeft = topLeft,
                size = Size(box.width * scale, box.height * scale),
                style = Stroke(
                    width = stroke * 1.5f,
                    pathEffect = if (config.mouthCrop == null) dash else null,
                ),
            )
        }
    }
}
