package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.data.SpriteFaceOffset
import io.github.ninbyo02.lami.data.SpriteMuteMaskColor
import io.github.ninbyo02.lami.data.SpriteMuteMaskConfig
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.boxesWithInternalIndex
import io.github.ninbyo02.lami.data.muteMaskMouthCrop
import io.github.ninbyo02.lami.data.muteMaskRegions
import io.github.ninbyo02.lami.sprite.SpriteSheetData
import io.github.ninbyo02.lami.ui.components.LamiSprite3x3
import io.github.ninbyo02.lami.ui.components.LamiSprite3x3FrameOverrides
import io.github.ninbyo02.lami.ui.components.LamiSprite3x3Layout
import io.github.ninbyo02.lami.ui.components.rememberLamiCharacterBackdropColor
import io.github.ninbyo02.lami.ui.components.toFrameMaps
import io.github.ninbyo02.lami.ui.theme.OllamaTheme
import kotlin.math.roundToInt

@Composable
internal fun SpriteMuteMaskSettingsDialog(
    sheet: SpriteSheetData,
    config: SpriteSheetConfig,
    initialFrame: Int,
    useDynamicColor: Boolean,
    onConfirm: (SpriteMuteMaskConfig?) -> Unit,
    onDismiss: () -> Unit,
) {
    val count = config.frameCount.coerceAtLeast(1)
    var frame by rememberSaveable { mutableIntStateOf(initialFrame.coerceIn(0, count - 1)) }
    var mask by rememberSaveable {
        mutableStateOf((config.muteMask ?: SpriteMuteMaskConfig()).normalized(config.frameCount))
    }
    var individualPosition by rememberSaveable { mutableStateOf(false) }
    var darkOverride by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val dark = darkOverride ?: isSystemInDarkTheme()
    val draft = config.copy(muteMask = mask)
    val mouth = remember(config) { config.muteMaskMouthCrop() }
    val boxes = remember(config) { config.boxesWithInternalIndex().associateBy { it.frameIndex } }
    val regions = remember(draft, sheet.isOverride) { draft.muteMaskRegions(sheet.isOverride) }
    val region = regions.firstOrNull { it.frameIndex == frame }
    val box = boxes[frame]
    val outside = regions.filter { region ->
        val normal = boxes[region.frameIndex] ?: return@filter true
        region.x < normal.x || region.y < normal.y ||
            region.x.toLong() + region.width > normal.x.toLong() + normal.width ||
            region.y.toLong() + region.height > normal.y.toLong() + normal.height
    }.map { it.frameIndex + 1 }
    val position = if (individualPosition) mask.frameOffset(frame) else SpriteFaceOffset(mask.offsetX, mask.offsetY)
    fun move(dx: Int, dy: Int) {
        mask = if (individualPosition) {
            mask.withFrameOffset(frame, config.frameCount, SpriteFaceOffset(position.x + dx, position.y + dy))
        } else mask.copy(offsetX = position.x + dx, offsetY = position.y + dy)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ミュートマスク設定") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (config.mouthCrop == null) {
                    Text("口枠が未設定のため、目安の口枠に合わせて配置します。実際の口枠は口パク設定で調整できます。",
                        style = MaterialTheme.typography.bodySmall)
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = { frame = (frame + count - 1) % count },
                        modifier = Modifier.testTag("spriteMuteMaskPrev")) { Text("前へ") }
                    Text("コマ ${frame + 1}/$count", style = MaterialTheme.typography.labelLarge)
                    TextButton(onClick = { frame = (frame + 1) % count },
                        modifier = Modifier.testTag("spriteMuteMaskNext")) { Text("次へ") }
                }
                OllamaTheme(darkTheme = dark, dynamicColor = useDynamicColor) {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val previewSize = minOf((maxWidth - 8.dp) / 2, 144.dp).coerceAtLeast(1.dp)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                MuteMaskFitPreview(sheet, draft, frame, previewSize, dark, masked = false)
                                Text("口枠", style = MaterialTheme.typography.labelSmall)
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                MuteMaskFitPreview(sheet, draft, frame, previewSize, dark, masked = true)
                                Text("マスク装着", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("48dp", style = MaterialTheme.typography.labelSmall)
                        SpriteDisplayPreview(sheet, draft, frame, SpritePreviewTarget.Chat48, dark, showMuteMask = true)
                        SpriteDisplayPreview(sheet, draft, frame, SpritePreviewTarget.Live, dark, showMuteMask = true)
                    }
                }
                if (region != null && box != null && mouth?.commonOffset != null) {
                    val reference = requireNotNull(mouth.commonOffset)
                    Text(
                        "口枠 ${mouth.widthPx}×${mouth.heightPx}px　マスク ${region.width}×${region.height}px\n" +
                            "口枠から X ${region.x - box.x - reference.x}　Y ${region.y - box.y - reference.y}px",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.testTag("spriteMuteMaskCoordinates"),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = mask.effectiveColor == SpriteMuteMaskColor.WHITE,
                        onClick = { mask = mask.copy(color = SpriteMuteMaskColor.WHITE) },
                        label = { Text("白") },
                        modifier = Modifier.testTag("spriteMuteMaskWhite"),
                    )
                    FilterChip(
                        selected = mask.effectiveColor == SpriteMuteMaskColor.BLACK,
                        onClick = { mask = mask.copy(color = SpriteMuteMaskColor.BLACK) },
                        label = { Text("黒") },
                        modifier = Modifier.testTag("spriteMuteMaskBlack"),
                    )
                    FilterChip(
                        selected = dark,
                        onClick = { darkOverride = !dark },
                        label = { Text(if (dark) "ダーク" else "ライト") },
                    )
                }
                Text("サイズ ${mask.scalePercent}%", style = MaterialTheme.typography.titleSmall)
                Slider(
                    value = mask.scalePercent.toFloat(),
                    onValueChange = { mask = mask.copy(scalePercent = it.roundToInt()) },
                    valueRange = SpriteMuteMaskConfig.MIN_SCALE_PERCENT.toFloat()..SpriteMuteMaskConfig.MAX_SCALE_PERCENT.toFloat(),
                    modifier = Modifier.testTag("spriteMuteMaskScale"),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    TextButton(
                        onClick = { mask = mask.copy(scalePercent = (mask.scalePercent - 5).coerceAtLeast(SpriteMuteMaskConfig.MIN_SCALE_PERCENT)) },
                        modifier = Modifier.testTag("spriteMuteMaskScaleMinus"),
                    ) { Text("サイズ −5%") }
                    TextButton(
                        onClick = { mask = mask.copy(scalePercent = (mask.scalePercent + 5).coerceAtMost(SpriteMuteMaskConfig.MAX_SCALE_PERCENT)) },
                        modifier = Modifier.testTag("spriteMuteMaskScalePlus"),
                    ) { Text("サイズ ＋5%") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = !individualPosition,
                        onClick = { individualPosition = false },
                        label = { Text("全コマ共通") },
                        modifier = Modifier.testTag("spriteMuteMaskCommonPosition"),
                    )
                    FilterChip(
                        selected = individualPosition,
                        onClick = { individualPosition = true },
                        label = { Text("選択コマ") },
                        modifier = Modifier.testTag("spriteMuteMaskFramePosition"),
                    )
                }
                MaskPositionStepRow("X 補正", position.x, "X", { move(-1, 0) }, { move(1, 0) })
                MaskPositionStepRow("Y 補正", position.y, "Y", { move(0, -1) }, { move(0, 1) })
                if (outside.isNotEmpty()) {
                    Text("通常枠からはみ出すコマ: ${outside.joinToString("、")}",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { mask = SpriteMuteMaskConfig() }, modifier = Modifier.testTag("spriteMuteMaskReset")) {
                    Text("初期値に戻す")
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(mask.takeUnless { it == SpriteMuteMaskConfig() }) },
                enabled = region != null && mask.fits(config.frameCount),
                modifier = Modifier.testTag("spriteMuteMaskConfirm"),
            ) { Text("適用") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

@Composable
private fun MaskPositionStepRow(label: String, value: Int, axis: String, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        TextButton(onClick = onMinus, modifier = Modifier.testTag("spriteMuteMask${axis}Minus")) { Text("−") }
        Text("${value}px", style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = onPlus, modifier = Modifier.testTag("spriteMuteMask${axis}Plus")) { Text("＋") }
    }
}

@Composable
private fun MuteMaskFitPreview(
    sheet: SpriteSheetData,
    config: SpriteSheetConfig,
    frame: Int,
    previewSize: Dp,
    dark: Boolean,
    masked: Boolean,
) {
    val maps = remember(config) { config.boxesWithInternalIndex().toFrameMaps(config) }
    val normal = config.boxesWithInternalIndex().firstOrNull { it.frameIndex == frame }
    val mouth = config.muteMaskMouthCrop()
    Box(Modifier.size(previewSize).background(rememberLamiCharacterBackdropColor())) {
        LamiSprite3x3(
            frameIndex = frame,
            spriteSheetConfig = config,
            sheetData = sheet,
            layout = LamiSprite3x3Layout(previewSize),
            frameOverrides = LamiSprite3x3FrameOverrides(frameMaps = maps),
            darkThemeOverride = dark,
            showMuteMask = masked,
        )
        val offset = mouth?.commonOffset
        if (!masked && normal != null && mouth != null && offset != null) {
            Canvas(Modifier.matchParentSize()) {
                val sx = size.width / normal.width
                val sy = size.height / normal.height
                drawRect(
                    color = Color(0xFF009F9D),
                    topLeft = Offset(offset.x * sx, offset.y * sy),
                    size = Size(mouth.widthPx * sx, mouth.heightPx * sy),
                    style = Stroke(1.5.dp.toPx()),
                )
            }
        }
    }
}
