package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.ninbyo02.lami.data.BoxPosition
import io.github.ninbyo02.lami.data.JapaneseVowel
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
    if (!sheet.isOverride && sheet.bitmap.width == 288 && sheet.bitmap.height == 288 && config.hasBundledNormalGeometry()) {
        SpriteMouthCrop.BUNDLED
    } else SpriteMouthCrop.suggested(config.boxesWithInternalIndex())

private enum class MouthSettingsTab(val label: String) {
    CROP("口枠"), SHAPES("口形"), REVIEW("確認"),
}

private enum class MouthReviewMode(val label: String) {
    ORIGINAL("元の口"), ALL("全組合せ"), APPLIED("反映結果"),
}

/** One draft shared by the three compact tabs in both Sprite Editor and Sprite Settings. */
@Composable
internal fun SpriteMouthFramesDialog(
    sheet: SpriteSheetData,
    config: SpriteSheetConfig,
    onConfirm: (SpriteSheetConfig) -> Unit,
    onDismiss: () -> Unit,
    selection: BoxPosition? = null,
) {
    val boxes = remember(config) { config.boxesWithInternalIndex().sortedBy { it.frameIndex } }
    val count = config.frameCount
    var crop by rememberSaveable {
        mutableStateOf(config.mouthCrop?.takeIf { it.fits(boxes) } ?: suggestedMouthCrop(sheet, config))
    }
    var frames by rememberSaveable {
        val existing = (config.mouthFrames?.normalized(count) ?: SpriteMouthFrames.standardComposition(count))
            .withPermissionDefaults(sheet.isOverride, count)
        mutableStateOf(existing.copy(
            vowelFrames = existing.configuredVowels(),
            vowelSyncEnabled = true,
            requiresCropReview = false,
        ))
    }
    var selectedTab by rememberSaveable { mutableStateOf(MouthSettingsTab.CROP) }
    var selectedVowel by rememberSaveable { mutableStateOf(JapaneseVowel.A) }
    var reviewMode by rememberSaveable { mutableStateOf(MouthReviewMode.ORIGINAL) }
    val draft = config.copy(faceCrop = null, mouthMode = SpriteMouthMode.REGION, mouthCrop = crop, mouthFrames = frames)
    val valid = draft.fitsImage(sheet.bitmap.width, sheet.bitmap.height)
    // Size the window from the host's usable area. A dialog measured at full display height
    // can extend beneath the navigation bar on compact Android windows.
    val configuration = LocalConfiguration.current
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val layoutDirection = LocalLayoutDirection.current
    val dialogHeight = (configuration.screenHeightDp.dp -
        insets.calculateTopPadding() - insets.calculateBottomPadding() - 16.dp).coerceIn(1.dp, 700.dp)
    val dialogWidth = (configuration.screenWidthDp.dp -
        insets.calculateLeftPadding(layoutDirection) - insets.calculateRightPadding(layoutDirection) - 16.dp).coerceIn(1.dp, 560.dp)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.padding(8.dp).size(width = dialogWidth, height = dialogHeight),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text("口パク設定", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(6.dp))
                TabRow(selectedTabIndex = selectedTab.ordinal) {
                    MouthSettingsTab.entries.forEach { tab ->
                        Tab(
                            selected = selectedTab == tab,
                            onClick = { selectedTab = tab },
                            text = { Text(tab.label) },
                            modifier = Modifier.testTag("spriteMouthTab_${tab.name}"),
                        )
                    }
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(top = 6.dp)) {
                    // Size the grids from the viewport; scrolling is a fallback for small windows or large text.
                    when (selectedTab) {
                        MouthSettingsTab.CROP -> MouthGeometryTab(sheet, draft, boxes, selection, maxWidth, maxHeight) { crop = it }
                        MouthSettingsTab.SHAPES -> MouthShapesTab(
                            sheet, boxes, crop, frames, selectedVowel, maxWidth, maxHeight,
                            onVowelSelected = { selectedVowel = it },
                            onDonorSelected = { donor ->
                                frames = frames.copy(vowelFrames = frames.configuredVowels().withFrame(selectedVowel, donor))
                            },
                        )
                        MouthSettingsTab.REVIEW -> MouthReviewTab(
                            sheet, draft, boxes, frames, selectedVowel, reviewMode, maxHeight,
                            onVowelSelected = { selectedVowel = it },
                            onModeChanged = { reviewMode = it },
                            onPermissionChanged = { index, permitted -> frames = frames.withPermission(index, permitted) },
                        )
                    }
                }
                if (!valid) Text(
                    draft.validate() ?: "切り出し範囲が画像内に収まっていません",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, modifier = Modifier.testTag("spriteMouthCancel")) { Text("キャンセル") }
                    TextButton(onClick = { onConfirm(draft) }, enabled = valid, modifier = Modifier.testTag("spriteMouthConfirm")) {
                        Text("適用")
                    }
                }
            }
        }
    }
}

@Composable
private fun MouthGeometryTab(
    sheet: SpriteSheetData,
    config: SpriteSheetConfig,
    boxes: List<BoxPosition>,
    selection: BoxPosition?,
    availableWidth: Dp,
    availableHeight: Dp,
    onCropChanged: (SpriteMouthCrop) -> Unit,
) {
    val crop = config.mouthCrop
    val offset = crop?.commonOffset
    if (crop == null || offset == null) {
        Text("通常枠を設定してください。")
        return
    }
    val regions = crop.regions(boxes).associateBy { it.frameIndex }
    val rows = ((boxes.size + 2) / 3).coerceAtLeast(1)
    val cellWidth = (availableWidth - 12.dp) / 3
    val faceSize = minOf((cellWidth - 4.dp) * 0.60f, (availableHeight - 210.dp) / rows - 18.dp).coerceIn(32.dp, 76.dp)
    val patchSize = minOf(cellWidth - faceSize - 4.dp, faceSize * 0.72f).coerceAtLeast(24.dp)
    val sourceBox = selection?.let { rect -> boxes.firstOrNull { it.contains(rect) } }
    val usableSelection = selection?.takeIf { rect ->
        sourceBox != null && boxes.all { rect.width <= it.width && rect.height <= it.height }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("全コマ共通の口枠・拡大表示", style = MaterialTheme.typography.labelLarge)
        MouthGrid(boxes) { box, modifier ->
            Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
                Text((box.frameIndex + 1).toString(), style = MaterialTheme.typography.labelSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    SpriteMouthRegionThumbnail(sheet, box, regions[box.frameIndex], Modifier.size(faceSize))
                    SpriteMouthRegionThumbnail(sheet, regions[box.frameIndex], modifier = Modifier.size(patchSize))
                }
            }
        }
        Text("X ${offset.x}   Y ${offset.y}   W ${crop.widthPx}   H ${crop.heightPx} px",
            style = MaterialTheme.typography.titleSmall, modifier = Modifier.align(Alignment.CenterHorizontally).testTag("spriteMouthCropCoordinates"))
        MouthCropStepButtons(
            labels = listOf("← 左", "右 →", "↑ 上", "下 ↓"),
            tags = listOf("XMinus", "XPlus", "YMinus", "YPlus"),
            actions = listOf(
                { onCropChanged(crop.move(offset.x - 1, offset.y, boxes)) },
                { onCropChanged(crop.move(offset.x + 1, offset.y, boxes)) },
                { onCropChanged(crop.move(offset.x, offset.y - 1, boxes)) },
                { onCropChanged(crop.move(offset.x, offset.y + 1, boxes)) },
            ),
        )
        MouthCropStepButtons(
            labels = listOf("幅 −", "幅 ＋", "高さ −", "高さ ＋"),
            tags = listOf("WMinus", "WPlus", "HMinus", "HPlus"),
            actions = listOf(
                { onCropChanged(crop.resized(crop.widthPx - 1, crop.heightPx, boxes)) },
                { onCropChanged(crop.resized(crop.widthPx + 1, crop.heightPx, boxes)) },
                { onCropChanged(crop.resized(crop.widthPx, crop.heightPx - 1, boxes)) },
                { onCropChanged(crop.resized(crop.widthPx, crop.heightPx + 1, boxes)) },
            ),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(
                onClick = { suggestedMouthCrop(sheet, config)?.let(onCropChanged) },
                modifier = Modifier.testTag("spriteMouthCropReset"),
            ) { Text("目安に戻す") }
            if (usableSelection != null && sourceBox != null) {
                TextButton(onClick = {
                    val resized = crop.resized(usableSelection.width, usableSelection.height, boxes)
                    onCropChanged(resized.move(usableSelection.x - sourceBox.x, usableSelection.y - sourceBox.y, boxes))
                }, modifier = Modifier.testTag("spriteMouthUseSelection")) { Text("選択矩形を使う") }
            }
        }
    }
}

@Composable
private fun MouthShapesTab(
    sheet: SpriteSheetData,
    boxes: List<BoxPosition>,
    crop: SpriteMouthCrop?,
    frames: SpriteMouthFrames,
    selectedVowel: JapaneseVowel,
    availableWidth: Dp,
    availableHeight: Dp,
    onVowelSelected: (JapaneseVowel) -> Unit,
    onDonorSelected: (Int) -> Unit,
) {
    val regions = crop?.regions(boxes).orEmpty().associateBy { it.frameIndex }
    val vowels = frames.configuredVowels()
    val rows = ((boxes.size + 2) / 3).coerceAtLeast(1)
    val patchSize = minOf((availableWidth - 12.dp) / 3 - 12.dp, (availableHeight - 124.dp) / rows - 28.dp)
        .coerceIn(32.dp, 76.dp)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("母音を選び、下の口をタップ", style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            JapaneseVowel.entries.forEach { vowel ->
                val selected = selectedVowel == vowel
                val donor = vowels.frame(vowel)
                Surface(
                    modifier = Modifier.weight(1f).selectable(selected = selected, role = Role.RadioButton,
                        onClick = { onVowelSelected(vowel) }).testTag("spriteMouthVowel_${vowel.name}"),
                    shape = MaterialTheme.shapes.medium,
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(vowel.label, style = MaterialTheme.typography.labelLarge)
                        SpriteMouthRegionThumbnail(sheet, donor?.let(regions::get), modifier = Modifier.size(30.dp))
                        Text(donor?.let { (it + 1).toString() } ?: "-", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        MouthGrid(boxes) { box, modifier ->
            val selected = vowels.frame(selectedVowel) == box.frameIndex
            Surface(
                modifier = modifier.selectable(selected = selected, role = Role.RadioButton,
                    onClick = { onDonorSelected(box.frameIndex) }).testTag("spriteMouthDonor_${box.frameIndex}"),
                shape = MaterialTheme.shapes.medium,
                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(Modifier.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    SpriteMouthRegionThumbnail(sheet, regions[box.frameIndex], modifier = Modifier.size(patchSize))
                    Text("コマ ${box.frameIndex + 1}", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MouthReviewTab(
    sheet: SpriteSheetData,
    config: SpriteSheetConfig,
    boxes: List<BoxPosition>,
    frames: SpriteMouthFrames,
    selectedVowel: JapaneseVowel,
    reviewMode: MouthReviewMode,
    availableHeight: Dp,
    onVowelSelected: (JapaneseVowel) -> Unit,
    onModeChanged: (MouthReviewMode) -> Unit,
    onPermissionChanged: (Int, Boolean) -> Unit,
) {
    val donor = frames.configuredVowels().frame(selectedVowel)
    val darkTheme = isSystemInDarkTheme()
    val rows = ((boxes.size + 2) / 3).coerceAtLeast(1)
    val previewSize = ((availableHeight - 164.dp) / rows - 32.dp).coerceIn(32.dp, 64.dp)
    val target = if (previewSize == 64.dp) SpritePreviewTarget.Chat64 else SpritePreviewTarget.Live
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("差し替えの許可はアニメ設定で選択できます", style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            JapaneseVowel.entries.forEach { vowel ->
                FilterChip(selected = selectedVowel == vowel, onClick = { onVowelSelected(vowel) }, label = { Text(vowel.label) },
                    modifier = Modifier.testTag("spriteMouthReviewVowel_${vowel.name}"))
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MouthReviewMode.entries.forEach { mode ->
                FilterChip(selected = reviewMode == mode, onClick = { onModeChanged(mode) }, label = { Text(mode.label) },
                    modifier = Modifier.testTag("spriteMouthReviewMode_${mode.name}"))
            }
        }
        Text("差し替えを許可する開口コマをチェック（${frames.permittedFrames.orEmpty().size}/${boxes.size}）",
            style = MaterialTheme.typography.bodySmall)
        MouthGrid(boxes) { box, modifier ->
            val permitted = frames.permitsReplacement(box.frameIndex)
            val previewMouth = donor.takeIf {
                reviewMode == MouthReviewMode.ALL ||
                    reviewMode == MouthReviewMode.APPLIED && permitted
            }
            Surface(
                modifier = modifier.toggleable(value = permitted, role = Role.Checkbox,
                    onValueChange = { onPermissionChanged(box.frameIndex, it) }).testTag("spriteMouthPermit_${box.frameIndex}"),
                shape = MaterialTheme.shapes.medium,
                color = if (permitted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, if (permitted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(Modifier.padding(3.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    SpriteDisplayPreview(
                        sheet, config, box.frameIndex, target, darkTheme,
                        mouthFrameIndex = previewMouth, maxAvatarSize = previewSize,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = permitted, onCheckedChange = null, modifier = Modifier.size(22.dp))
                        Text("${box.frameIndex + 1} ${if (permitted) "許可" else "元の口"}", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun MouthGrid(boxes: List<BoxPosition>, item: @Composable (BoxPosition, Modifier) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        boxes.chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { box -> item(box, Modifier.weight(1f)) }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

private fun BoxPosition.contains(rect: BoxPosition): Boolean =
    rect.x >= x && rect.y >= y && rect.x + rect.width <= x + width && rect.y + rect.height <= y + height

@Composable
private fun MouthCropStepButtons(labels: List<String>, tags: List<String>, actions: List<() -> Unit>) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        labels.forEachIndexed { index, label ->
            FilledTonalButton(
                onClick = actions[index],
                modifier = Modifier.weight(1f).height(40.dp).testTag("spriteMouthCrop${tags[index]}"),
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
                topLeft = Offset(dstOffset.x + (mouthOutline.x - region.x) * scaleX, dstOffset.y + (mouthOutline.y - region.y) * scaleY),
                size = Size(mouthOutline.width * scaleX, mouthOutline.height * scaleY),
                style = Stroke(width = 1.5.dp.toPx()),
            )
        }
    }
}
