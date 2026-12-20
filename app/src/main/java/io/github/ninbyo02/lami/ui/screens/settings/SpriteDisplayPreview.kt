package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.sprite.SpriteSheetData
import io.github.ninbyo02.lami.ui.components.LamiSprite3x3
import io.github.ninbyo02.lami.ui.components.LamiSprite3x3FrameOverrides
import io.github.ninbyo02.lami.ui.components.LamiSprite3x3Layout
import io.github.ninbyo02.lami.ui.components.LamiStatusSpriteLayout
import io.github.ninbyo02.lami.ui.components.LamiAvatarShape
import io.github.ninbyo02.lami.ui.components.aboutAvatarPresentation
import io.github.ninbyo02.lami.ui.components.headerAvatarLayout
import io.github.ninbyo02.lami.ui.components.headerAvatarSpriteOffsetDp
import io.github.ninbyo02.lami.ui.components.liveAvatarLayout
import io.github.ninbyo02.lami.ui.components.rememberLamiCharacterBackdropColor
import io.github.ninbyo02.lami.ui.components.toFrameMaps
import io.github.ninbyo02.lami.ui.theme.OllamaTheme
import kotlinx.coroutines.delay

internal enum class SpritePreviewTarget(val label: String) {
    Chat48("チャット 48dp"),
    Chat64("チャット 64dp"),
    Live("ライブ会話 48dp"),
    About("About 円形"),
}

internal enum class SpritePreviewMouthPose(val label: String) {
    Original("元の口"),
    Closed("閉"),
    Small("小"),
    Open("大");

    fun frame(frames: SpriteMouthFrames?): Int? = when (this) {
        Original -> null
        Closed -> frames?.closed
        Small -> frames?.small
        Open -> frames?.open
    }
}

/** The normal renderer, frame maps and the presentation settings also used at the actual display sites. */
@Composable
internal fun SpriteDisplayPreview(
    sheet: SpriteSheetData,
    config: SpriteSheetConfig,
    frameIndex: Int,
    target: SpritePreviewTarget,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
    maxAboutSize: Dp = 200.dp,
    mouthFrameIndex: Int? = null,
) {
    val layout = when (target) {
        SpritePreviewTarget.Chat48 -> headerAvatarLayout(48.dp)
        SpritePreviewTarget.Chat64 -> headerAvatarLayout(64.dp)
        SpritePreviewTarget.Live -> liveAvatarLayout()
        SpritePreviewTarget.About -> LamiStatusSpriteLayout(
            sizeDp = maxAboutSize,
            maxSizeDp = maxAboutSize,
            contentOffsetDp = 0.dp,
            contentOffsetYDp = aboutAvatarPresentation(maxAboutSize).contentOffsetYDp,
        )
    }
    val shape = when (target) {
        SpritePreviewTarget.Chat48, SpritePreviewTarget.Chat64 -> LamiAvatarShape
        SpritePreviewTarget.Live -> null
        SpritePreviewTarget.About -> CircleShape
    }
    val horizontalOffset = when (target) {
        SpritePreviewTarget.Chat48, SpritePreviewTarget.Chat64 -> headerAvatarSpriteOffsetDp(layout.sizeDp, 48.dp)
        else -> 0.dp
    }
    val mouthMode = config.effectiveMouthMode(sheet.isOverride)
    val baseFrame = if (mouthMode == SpriteMouthMode.FULL_FRAME) mouthFrameIndex ?: frameIndex else frameIndex
    val frameMaps = remember(config, layout.useFaceCrop) {
        config.displayBoxes(layout.useFaceCrop).toFrameMaps(config)
    }
    Box(
        modifier = modifier.size(layout.sizeDp).then(
            if (shape == null) Modifier else Modifier.background(rememberLamiCharacterBackdropColor(), shape).clip(shape)
        )
    ) {
        LamiSprite3x3(
            frameIndex = baseFrame,
            spriteSheetConfig = config,
            sheetData = sheet,
            layout = LamiSprite3x3Layout(layout.sizeDp, layout.contentOffsetDp, layout.contentOffsetYDp),
            frameOverrides = LamiSprite3x3FrameOverrides(frameMaps = frameMaps),
            modifier = Modifier.offset(x = horizontalOffset),
            darkThemeOverride = darkTheme,
            mouthFrameIndexProvider = if (mouthMode == SpriteMouthMode.REGION && mouthFrameIndex != null) {
                { mouthFrameIndex }
            } else null,
        )
    }
}

@Composable
internal fun SpriteDisplayPreviewDialog(
    sheet: SpriteSheetData,
    config: SpriteSheetConfig,
    animationFrame: Int?,
    useDynamicColor: Boolean,
    onClose: () -> Unit,
    initialFrame: Int = 0,
    initialMouthPose: SpritePreviewMouthPose = SpritePreviewMouthPose.Original,
) {
    var target by rememberSaveable { mutableStateOf(SpritePreviewTarget.Chat64) }
    var showTargets by remember { mutableStateOf(false) }
    val systemDark = isSystemInDarkTheme()
    var darkOverride by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val darkTheme = darkOverride ?: systemDark
    var animated by rememberSaveable { mutableStateOf(animationFrame != null) }
    var staticFrame by rememberSaveable { mutableIntStateOf(animationFrame ?: initialFrame) }
    val count = config.frameCount.coerceAtLeast(1)
    val mouthFrames = config.effectiveMouthFrames(sheet.isOverride)
    var mouthPose by rememberSaveable { mutableStateOf(initialMouthPose) }
    var playMouth by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(playMouth, mouthFrames) {
        if (playMouth && mouthFrames != null) {
            val poses = listOf(SpritePreviewMouthPose.Closed, SpritePreviewMouthPose.Small,
                SpritePreviewMouthPose.Open, SpritePreviewMouthPose.Small)
            var index = 0
            while (true) {
                mouthPose = poses[index]
                delay(180L)
                index = (index + 1) % poses.size
            }
        }
    }
    val frame = (if (animated) animationFrame ?: staticFrame else staticFrame).coerceIn(0, count - 1)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("実表示プレビュー") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box {
                    OutlinedButton(onClick = { showTargets = true }, modifier = Modifier.fillMaxWidth().testTag("spritePreviewDisplayTarget")) {
                        Text(target.label)
                    }
                    DropdownMenu(expanded = showTargets, onDismissRequest = { showTargets = false }) {
                        SpritePreviewTarget.entries.forEach { value ->
                            DropdownMenuItem(text = { Text(value.label) }, onClick = { target = value; showTargets = false })
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = darkOverride == null, onClick = { darkOverride = null }, label = { Text("端末") })
                    FilterChip(selected = darkOverride == false, onClick = { darkOverride = false }, label = { Text("ライト") })
                    FilterChip(selected = darkOverride == true, onClick = { darkOverride = true }, label = { Text("ダーク") })
                }
                OllamaTheme(darkTheme = darkTheme, dynamicColor = useDynamicColor) {
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 84.dp).background(MaterialTheme.colorScheme.background).padding(8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        SpriteDisplayPreview(
                            sheet, config, frame, target, darkTheme,
                            maxAboutSize = minOf(maxWidth, 200.dp),
                            mouthFrameIndex = mouthPose.frame(mouthFrames),
                        )
                    }
                }
                if (animationFrame != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("アニメ再生", modifier = Modifier.weight(1f))
                        Switch(
                            checked = animated,
                            onCheckedChange = { enabled ->
                                staticFrame = frame
                                animated = enabled
                            },
                            modifier = Modifier.testTag("spritePreviewPlay"),
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { staticFrame = (frame + count - 1) % count; animated = false }) { Text("前へ") }
                    Text("基底 ${frame + 1}/$count")
                    OutlinedButton(onClick = { staticFrame = (frame + 1) % count; animated = false }) { Text("次へ") }
                }
                if (mouthFrames != null) {
                    Text(
                        config.effectiveMouthMode(sheet.isOverride).displayLabel(),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        SpritePreviewMouthPose.entries.forEach { pose ->
                            FilterChip(
                                selected = mouthPose == pose,
                                onClick = { playMouth = false; mouthPose = pose },
                                label = { Text(pose.label) },
                                modifier = Modifier.testTag("spritePreviewMouth_${pose.name}"),
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("口パク試験再生", modifier = Modifier.weight(1f))
                        Switch(
                            checked = playMouth,
                            onCheckedChange = { playMouth = it },
                            modifier = Modifier.testTag("spritePreviewMouthPlay"),
                        )
                    }
                    if (config.effectiveMouthMode(sheet.isOverride) == SpriteMouthMode.REGION &&
                        target != SpritePreviewTarget.About && frame in config.mouthOutsideFaceFrames()
                    ) {
                        Text(
                            "コマ ${frame + 1} の口枠が顔アップ枠からはみ出しています",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("閉じる") } },
    )
}
