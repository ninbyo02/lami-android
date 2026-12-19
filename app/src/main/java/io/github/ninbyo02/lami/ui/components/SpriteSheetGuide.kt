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
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthMode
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
    editingFace: Boolean = false,
    editingMouth: Boolean = false,
    exampleMouthCrop: SpriteMouthCrop? = null,
) {
    if (scale <= 0f || config.rows <= 0 || config.cols <= 0) return
    val cellWidth = imageSize.width / config.cols
    val cellHeight = imageSize.height / config.rows
    if (cellWidth <= 0 || cellHeight <= 0) return
    val stroke = 1.dp.toPx()
    val dash = PathEffect.dashPathEffect(floatArrayOf(stroke * 4, stroke * 3))
    val recommended = minOf(cellWidth, cellHeight).toFloat()
    val safeSize = recommended * (80f / 96f) * scale
    val radius = recommended * (36f / 96f) * scale
    val cellSize = Size(cellWidth * scale, cellHeight * scale)
    val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textSize = (minOf(cellSize.width, cellSize.height) * 0.14f).coerceIn(9.dp.toPx(), 16.dp.toPx())
    }
    if (showRecommended) {
        for (index in 0 until config.frameCount) {
            val topLeft = origin + Offset((index % config.cols) * cellSize.width, (index / config.cols) * cellSize.height)
            val center = topLeft + Offset(cellSize.width / 2, cellSize.height / 2)
            drawRect(Color(0xFF64748B), topLeft, cellSize, style = Stroke(stroke))
            drawRect(
                color = Color(0xFF15803D),
                topLeft = center - Offset(safeSize / 2, safeSize / 2),
                size = Size(safeSize, safeSize),
                style = Stroke(stroke, pathEffect = dash),
            )
            drawCircle(Color(0xFFC56A11), radius, center, style = Stroke(stroke, pathEffect = dash))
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
        val selected = box.frameIndex == selectedIndex
        if (showRecommended || selected) {
            drawRect(
                color = if (selected && !editingFace && !editingMouth) Color.Red else Color(0xFF2563EB),
                topLeft = origin + Offset(box.x * scale, box.y * scale),
                size = Size(box.width * scale, box.height * scale),
                style = Stroke(if (selected) stroke * 2 else stroke),
            )
        }
    }
    if (config.faceCrop != null) {
        config.displayBoxes(useFaceCrop = true).forEach { box ->
            val selected = editingFace && !editingMouth && box.frameIndex == selectedIndex
            if (showRecommended || selected) {
                drawRect(
                    color = if (selected) Color.Red else Color(0xFF9333EA),
                    topLeft = origin + Offset(box.x * scale, box.y * scale),
                    size = Size(box.width * scale, box.height * scale),
                    style = Stroke(if (selected) stroke * 2 else stroke, pathEffect = dash),
                )
            }
        }
    }
    val mouth = config.mouthCrop ?: exampleMouthCrop
    val frames = config.mouthFrames?.takeIf { it.fits(config.frameCount) }
        ?: config.effectiveMouthFrames(isOverride = true)
        ?: exampleMouthCrop?.let { SpriteMouthFrames.standardComposition(config.frameCount) }
    mouth?.regions(config.boxesWithInternalIndex())?.forEach { box ->
        val selected = editingMouth && box.frameIndex == selectedIndex
        if (showRecommended || selected) {
            val mouthColor = Color(0xFF0D9488)
            val topLeft = origin + Offset(box.x * scale, box.y * scale)
            drawRect(
                color = if (selected) Color.Red else mouthColor,
                topLeft = topLeft,
                size = Size(box.width * scale, box.height * scale),
                style = Stroke(
                    width = if (selected) stroke * 2 else stroke * 1.5f,
                    pathEffect = if (config.mouthCrop == null) dash else null,
                ),
            )
            if (showRecommended && config.mouthMode != SpriteMouthMode.STATE_ANIMATION &&
                frames != null && box.width * scale >= 12.dp.toPx()
            ) {
                val label = buildList {
                    if (frames.closed == box.frameIndex) add("閉")
                    if (frames.small == box.frameIndex) add("小")
                    if (frames.open == box.frameIndex) add("大")
                }.joinToString("/")
                if (label.isNotEmpty()) {
                    drawIntoCanvas { canvas ->
                        val x = topLeft.x
                        val y = topLeft.y + box.height * scale + labelPaint.textSize
                        labelPaint.style = Paint.Style.STROKE
                        labelPaint.strokeWidth = 2.dp.toPx()
                        labelPaint.color = android.graphics.Color.WHITE
                        canvas.nativeCanvas.drawText(label, x, y, labelPaint)
                        labelPaint.style = Paint.Style.FILL
                        labelPaint.color = android.graphics.Color.rgb(15, 118, 110)
                        canvas.nativeCanvas.drawText(label, x, y, labelPaint)
                    }
                }
            }
        }
    }
}
