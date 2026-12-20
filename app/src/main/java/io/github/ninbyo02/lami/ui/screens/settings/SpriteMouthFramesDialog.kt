package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.data.BoxPosition
import io.github.ninbyo02.lami.data.SpriteMouthCrop
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.boxesWithInternalIndex
import io.github.ninbyo02.lami.sprite.SpriteSheetData
import io.github.ninbyo02.lami.ui.components.rememberLamiEditorSpriteBackdropColor
import io.github.ninbyo02.lami.ui.components.toDstRect

internal fun SpriteMouthMode.displayLabel(): String = when (this) {
    SpriteMouthMode.REGION -> "口領域合成"
    SpriteMouthMode.FULL_FRAME -> "コマ全体の音声連動"
    SpriteMouthMode.STATE_ANIMATION -> "状態別アニメーション"
}

internal fun suggestedMouthCrop(sheet: SpriteSheetData, config: SpriteSheetConfig): SpriteMouthCrop? =
    if (!sheet.isOverride && sheet.bitmap.width == 288 && sheet.bitmap.height == 288 &&
        config.hasBundledNormalGeometry()
    ) SpriteMouthCrop.BUNDLED else SpriteMouthCrop.suggested(config.boxesWithInternalIndex())

@Composable
internal fun SpriteMouthFramesDialog(
    sheet: SpriteSheetData,
    config: SpriteSheetConfig,
    onConfirm: (SpriteSheetConfig) -> Unit,
    onDismiss: () -> Unit,
    initialFrame: Int = 0,
    selection: BoxPosition? = null,
    showGeometryInitially: Boolean = false,
    useDynamicColor: Boolean = false,
) {
    val boxes = remember(config) { config.boxesWithInternalIndex().sortedBy { it.frameIndex } }
    val count = config.frameCount.coerceAtLeast(1)
    val selectedBox = selection?.let { rect -> boxes.firstOrNull { it.contains(rect) } }
    var mode by rememberSaveable {
        mutableStateOf(
            if (showGeometryInitially && config.mouthCrop == null) SpriteMouthMode.REGION
            else config.mouthMode ?: config.effectiveMouthMode(sheet.isOverride),
        )
    }
    var crop by rememberSaveable {
        mutableStateOf(config.mouthCrop ?: suggestedMouthCrop(sheet, config).takeIf { mode == SpriteMouthMode.REGION })
    }
    var frames by rememberSaveable {
        mutableStateOf(config.mouthFrames ?: when (mode) {
            SpriteMouthMode.FULL_FRAME -> SpriteMouthFrames.standard(count)
            else -> SpriteMouthFrames.standardComposition(count)
        })
    }
    var framesEdited by rememberSaveable { mutableStateOf(config.mouthFrames != null) }
    var baseIndex by rememberSaveable { mutableIntStateOf((selectedBox?.frameIndex ?: initialFrame).coerceIn(0, count - 1)) }
    var showModes by remember { mutableStateOf(false) }
    var editGeometry by rememberSaveable { mutableStateOf(showGeometryInitially) }
    var showPreview by rememberSaveable { mutableStateOf(false) }
    val draft = config.copy(mouthMode = mode, mouthCrop = crop, mouthFrames = frames)
    val valid = draft.fitsImage(sheet.bitmap.width, sheet.bitmap.height)
    val cropValid = crop?.fits(boxes) == true
    val region = crop?.regions(boxes)?.firstOrNull { it.frameIndex == baseIndex }
    val baseBox = boxes.firstOrNull { it.frameIndex == baseIndex }
    val scrollState = rememberScrollState()

    if (showPreview) {
        SpriteDisplayPreviewDialog(
            sheet = sheet,
            config = draft,
            animationFrame = null,
            useDynamicColor = useDynamicColor,
            initialFrame = baseIndex,
            initialMouthPose = if (mode == SpriteMouthMode.STATE_ANIMATION) SpritePreviewMouthPose.Original
                else SpritePreviewMouthPose.Closed,
            onClose = { showPreview = false },
        )
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("口パク設定") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box {
                    OutlinedButton(
                        onClick = { showModes = true },
                        modifier = Modifier.fillMaxWidth().testTag("spriteMouthMode"),
                    ) { Text(mode.displayLabel()) }
                    DropdownMenu(expanded = showModes, onDismissRequest = { showModes = false }) {
                        SpriteMouthMode.entries.forEach { value ->
                            DropdownMenuItem(
                                text = { Text(value.displayLabel()) },
                                onClick = {
                                    mode = value
                                    if (value == SpriteMouthMode.REGION && crop == null) {
                                        crop = suggestedMouthCrop(sheet, config)
                                    }
                                    if (!framesEdited && value != SpriteMouthMode.STATE_ANIMATION) {
                                        frames = if (value == SpriteMouthMode.REGION) SpriteMouthFrames.standardComposition(count)
                                        else SpriteMouthFrames.standard(count)
                                    }
                                    showModes = false
                                },
                            )
                        }
                    }
                }
                Text(
                    when (mode) {
                        SpriteMouthMode.REGION -> "基底コマの表情を保ち、口枠の画素だけを音声に合わせて置換します。"
                        SpriteMouthMode.FULL_FRAME -> "従来のライブ会話の相槌などで、指定したコマ全体を切り替えます。"
                        SpriteMouthMode.STATE_ANIMATION -> "設定された状態別アニメーションで表示します。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                if (mode != SpriteMouthMode.STATE_ANIMATION) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { baseIndex = (baseIndex + count - 1) % count }) { Text("前へ") }
                        Text("基底 ${baseIndex + 1}/$count")
                        OutlinedButton(onClick = { baseIndex = (baseIndex + 1) % count }) { Text("次へ") }
                    }
                }
                if (mode == SpriteMouthMode.REGION) {
                    val currentCrop = crop
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SpriteMouthRegionThumbnail(sheet, baseBox, region, Modifier.size(72.dp))
                        SpriteMouthRegionThumbnail(sheet, region, modifier = Modifier.size(56.dp))
                        Column(Modifier.weight(1f)) {
                            val relative = currentCrop?.offsets?.getOrNull(baseIndex)
                            Text(currentCrop?.let { "${it.widthPx}×${it.heightPx}px" } ?: "口枠未設定")
                            relative?.let { Text("X ${it.x}  Y ${it.y}", style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                    TextButton(
                        onClick = { editGeometry = !editGeometry },
                        modifier = Modifier.testTag("spriteMouthEditGeometry"),
                    ) { Text(if (editGeometry) "口枠調整を閉じる" else "口枠を調整") }
                    if (editGeometry) {
                        if (currentCrop != null && boxes.isNotEmpty()) {
                            MouthCropStepButtons(
                                labels = listOf("W-", "W+", "H-", "H+"),
                                actions = listOf(
                                    { crop = currentCrop.resized(currentCrop.widthPx - 1, currentCrop.heightPx, boxes) },
                                    { crop = currentCrop.resized(currentCrop.widthPx + 1, currentCrop.heightPx, boxes) },
                                    { crop = currentCrop.resized(currentCrop.widthPx, currentCrop.heightPx - 1, boxes) },
                                    { crop = currentCrop.resized(currentCrop.widthPx, currentCrop.heightPx + 1, boxes) },
                                ),
                            )
                            currentCrop.offsets.getOrNull(baseIndex)?.let { offset ->
                                MouthCropStepButtons(
                                    labels = listOf("X-", "X+", "Y-", "Y+"),
                                    actions = listOf(
                                        { crop = currentCrop.move(baseIndex, offset.x - 1, offset.y, boxes) },
                                        { crop = currentCrop.move(baseIndex, offset.x + 1, offset.y, boxes) },
                                        { crop = currentCrop.move(baseIndex, offset.x, offset.y - 1, boxes) },
                                        { crop = currentCrop.move(baseIndex, offset.x, offset.y + 1, boxes) },
                                    ),
                                )
                            }
                            TextButton(
                                onClick = { crop = currentCrop.copyPositionToAll(baseIndex, boxes) },
                                modifier = Modifier.testTag("spriteMouthCopyOffset"),
                            ) { Text("位置を全コマへ適用") }
                        }
                        if (selection != null) {
                            val canUseSelection = selectedBox != null && boxes.all {
                                selection.width <= it.width && selection.height <= it.height
                            }
                            Text(
                                "選択矩形 ${selection.width}×${selection.height}px" +
                                    (selectedBox?.let { " / コマ ${it.frameIndex + 1}" } ?: " / 通常枠に収めてください"),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            TextButton(
                                enabled = canUseSelection,
                                onClick = {
                                    val box = selectedBox ?: return@TextButton
                                    val initial = crop ?: suggestedMouthCrop(sheet, config) ?: return@TextButton
                                    baseIndex = box.frameIndex
                                    crop = initial.resized(selection.width, selection.height, boxes)
                                        .move(baseIndex, selection.x - box.x, selection.y - box.y, boxes)
                                },
                                modifier = Modifier.testTag("spriteMouthUseSelection"),
                            ) { Text("選択矩形を口枠に設定") }
                        }
                        TextButton(
                            onClick = { crop = suggestedMouthCrop(sheet, config) },
                            modifier = Modifier.testTag("spriteMouthResetCrop"),
                        ) { Text("目安の口枠で初期化") }
                        Text("幅・高さは全コマ共通、X・Yは通常枠からの相対位置です。", style = MaterialTheme.typography.bodySmall)
                    }
                    if (!cropValid) {
                        Text("口枠を全コマの通常枠内に収めてください", color = MaterialTheme.colorScheme.error)
                    }
                    val outsideFace = draft.mouthOutsideFaceFrames()
                    if (outsideFace.isNotEmpty()) {
                        Text(
                            "顔アップ枠からはみ出す口枠: ${outsideFace.joinToString("、") { (it + 1).toString() }}",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                } else if (crop != null) {
                    TextButton(onClick = { crop = null }, modifier = Modifier.testTag("spriteMouthRemoveCrop")) {
                        Text("保存する口枠を解除")
                    }
                }
                if (mode != SpriteMouthMode.STATE_ANIMATION) {
                    Text(if (mode == SpriteMouthMode.REGION) "元コマ・口枠・基底への合成" else "切り替えるコマ",
                        style = MaterialTheme.typography.labelMedium)
                    MouthFrameSelector("閉", "closed", frames.closed, baseIndex, sheet, draft) {
                        frames = frames.copy(closed = it)
                        framesEdited = true
                    }
                    MouthFrameSelector("小", "small", frames.small, baseIndex, sheet, draft) {
                        frames = frames.copy(small = it)
                        framesEdited = true
                    }
                    MouthFrameSelector("大", "open", frames.open, baseIndex, sheet, draft) {
                        frames = frames.copy(open = it)
                        framesEdited = true
                    }
                }
                OutlinedButton(
                    onClick = { showPreview = true },
                    modifier = Modifier.fillMaxWidth().testTag("spriteMouthDisplayPreview"),
                    enabled = valid,
                ) { Text("実表示プレビュー") }
                if (!valid) {
                    draft.validate()?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = { onConfirm(draft) },
                modifier = Modifier.testTag("spriteMouthConfirm"),
            ) { Text("適用") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

private fun BoxPosition.contains(rect: BoxPosition): Boolean =
    rect.x >= x && rect.y >= y && rect.x + rect.width <= x + width && rect.y + rect.height <= y + height

@Composable
internal fun MouthCropStepButtons(labels: List<String>, actions: List<() -> Unit>, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        labels.forEachIndexed { index, label ->
            FilledTonalButton(
                onClick = actions[index],
                enabled = enabled,
                modifier = Modifier.weight(1f).height(40.dp),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) { Text(label) }
        }
    }
}

/** Source pixels at an enlarged, aspect-correct scale. The optional outline shows the mouth in context. */
@Composable
internal fun SpriteMouthRegionThumbnail(
    sheet: SpriteSheetData,
    region: BoxPosition?,
    mouthOutline: BoxPosition? = null,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier.background(rememberLamiEditorSpriteBackdropColor()).border(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        if (region == null || region.x < 0 || region.y < 0 || region.width <= 0 || region.height <= 0 ||
            region.x + region.width > sheet.bitmap.width || region.y + region.height > sheet.bitmap.height
        ) return@Canvas
        val srcSize = IntSize(region.width, region.height)
        val (dstSize, dstOffset) = ContentScale.Fit.toDstRect(srcSize, size)
        drawImage(
            image = sheet.imageBitmap,
            srcOffset = IntOffset(region.x, region.y),
            srcSize = srcSize,
            dstOffset = dstOffset,
            dstSize = dstSize,
            filterQuality = FilterQuality.None,
        )
        if (mouthOutline != null) {
            val scaleX = dstSize.width.toFloat() / srcSize.width
            val scaleY = dstSize.height.toFloat() / srcSize.height
            drawRect(
                Color(0xFF0D9488),
                topLeft = Offset(dstOffset.x + (mouthOutline.x - region.x) * scaleX,
                    dstOffset.y + (mouthOutline.y - region.y) * scaleY),
                size = Size(mouthOutline.width * scaleX, mouthOutline.height * scaleY),
                style = Stroke(width = 1.5.dp.toPx()),
            )
        }
    }
}

@Composable
private fun MouthFrameSelector(
    label: String,
    tag: String,
    index: Int,
    baseIndex: Int,
    sheet: SpriteSheetData,
    config: SpriteSheetConfig,
    onSelect: (Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val normal = config.boxesWithInternalIndex()
    val regionMode = config.mouthMode == SpriteMouthMode.REGION
    val region = config.mouthCrop?.regions(normal)?.firstOrNull { it.frameIndex == index }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        if (regionMode) {
            SpriteMouthRegionThumbnail(sheet, normal.firstOrNull { it.frameIndex == index }, region, Modifier.size(40.dp))
            SpriteMouthRegionThumbnail(sheet, region, modifier = Modifier.size(40.dp))
        }
        SpriteDisplayPreview(
            sheet = sheet,
            config = config,
            frameIndex = baseIndex,
            mouthFrameIndex = index,
            target = SpritePreviewTarget.Live,
            darkTheme = isSystemInDarkTheme(),
        )
        Box(Modifier.weight(1f)) {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth().testTag("spriteMouthFrame_$tag"),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) { Text("コマ ${index + 1}") }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                repeat(config.frameCount) { frame ->
                    DropdownMenuItem(
                        text = { Text("コマ ${frame + 1}") },
                        onClick = { expanded = false; onSelect(frame) },
                    )
                }
            }
        }
    }
}
