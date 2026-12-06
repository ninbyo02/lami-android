package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.ninbyo02.lami.skills.motion.DeviceMotionReading
import io.github.ninbyo02.lami.skills.motion.DeviceMotionRequest
import io.github.ninbyo02.lami.skills.motion.DeviceStability
import io.github.ninbyo02.lami.skills.motion.LEVEL_CENTER_HOLD
import java.util.Locale
import kotlin.math.abs

private val MotionFeedbackExamples = listOf(
    LEVEL_CENTER_HOLD, "ほぼ水平。そのまま保ってください", "測定中。端末を静止してください",
    "揺れが収まるまで静止してください", "画面を上に向けてください",
    "画面の右側を少し下げてください。", "画面の左側を少し下げてください。",
    "画面の上側を少し下げてください。", "画面の下側を少し下げてください。",
)

@Composable
internal fun DeviceMotionDialog(conversation: DeviceMotionConversation) {
    if (!conversation.active && conversation.failure == null) return
    Dialog(
        onDismissRequest = { conversation.stop(); conversation.dismissFailure() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), contentAlignment = Alignment.Center) {
            DeviceMotionPanel(conversation, Modifier.widthIn(max = 820.dp).fillMaxWidth())
        }
    }
}

/** The same bounded panel is used by the dialog and small-window layout checks. */
@Composable
internal fun DeviceMotionPanel(conversation: DeviceMotionConversation, modifier: Modifier = Modifier) {
    val session = conversation.pending
    val failure = conversation.failure
    val meter = session?.request == DeviceMotionRequest.METER
    if (meter) DeviceMotionKeepScreenOn()
    val tolerance = if (meter) conversation.meterOptions.toleranceDegrees else 2.0
    val reading = session?.reading
    val measured = reading?.takeIf { it.reliableTilt }
    val centered = meter && session.centered
    val accent = if (centered) Color(0xFF16864A) else MaterialTheme.colorScheme.primary
    val bodyColor = MaterialTheme.colorScheme.onSurfaceVariant
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    BoxWithConstraints(modifier) {
        val wide = maxWidth >= 480.dp && maxHeight < 500.dp
        val compact = maxHeight < 620.dp || maxWidth < 340.dp
        val gap = if (compact) 4.dp else 8.dp
        val padding = if (compact) 10.dp else 16.dp
        val dialSize = if (compact) 96.dp else 136.dp
        val numberStyle = MaterialTheme.typography.bodyLarge.copy(
            fontSize = if (compact) 16.sp else 22.sp,
            lineHeight = if (compact) 20.sp else 28.sp, fontFeatureSettings = "tnum",
        )
        val detailStyle = MaterialTheme.typography.bodySmall.copy(
            fontSize = if (compact) 11.sp else 12.sp, lineHeight = if (compact) 14.sp else 16.sp,
        )
        val feedbackStyle = MaterialTheme.typography.bodyMedium.copy(
            fontSize = if (compact) 12.sp else 14.sp, lineHeight = if (compact) 16.sp else 20.sp,
        )
        val readoutPixels = remember(numberStyle, detailStyle, density, textMeasurer) {
            val numberHeight = textMeasurer.measure("88.8°", style = numberStyle, maxLines = 1).size.height
            val labelHeight = textMeasurer.measure("前後", style = detailStyle, maxLines = 1).size.height
            val directionHeight = listOf("右側が高い", "左側が高い", "上側が高い", "下側が高い", "ほぼ水平", "測定待ち")
                .maxOf { textMeasurer.measure(it, style = detailStyle, maxLines = 1).size.height }
            (maxOf(numberHeight, labelHeight) + directionHeight) * 2
        }
        val readoutHeight = with(density) { readoutPixels.toDp() } + 8.dp
        val gaugeHeight = maxOf(dialSize, readoutHeight)
        val feedback = when {
            centered -> LEVEL_CENTER_HOLD
            reading == null -> "測定中。端末を静止してください"
            !reading.reliableTilt || reading.stability != DeviceStability.STILL -> "揺れが収まるまで静止してください"
            !reading.screenUp -> "画面を上に向けてください"
            reading.isLevel(tolerance) -> "ほぼ水平。そのまま保ってください"
            else -> reading.guidance(tolerance)
        }
        val stop: () -> Unit = { conversation.stop(); conversation.dismissFailure() }
        val gauge: @Composable () -> Unit = {
            Row(Modifier.fillMaxWidth().height(gaugeHeight), horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                MotionLevelDial(reading, meter, centered, tolerance, accent, Modifier.size(dialSize))
                Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}.testTag("device-motion-angles"),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MotionAxis("左右", measured?.rightEdgeDegrees, "右側", "左側",
                        numberStyle, detailStyle, "device-motion-roll")
                    MotionAxis("前後", measured?.topEdgeDegrees, "上側", "下側",
                        numberStyle, detailStyle, "device-motion-pitch")
                }
            }
        }
        val feedbackBlock: @Composable () -> Unit = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val shaking = when (reading?.stability) {
                    DeviceStability.STILL -> "静止中"
                    DeviceStability.SLIGHT -> "少し揺れ"
                    DeviceStability.STRONG -> "大きな揺れ"
                    null -> "測定待ち"
                }
                Text(shaking, Modifier.weight(1f).testTag("device-motion-shake"), style = detailStyle, color = bodyColor, maxLines = 1)
                Text("角度は目安です", style = detailStyle, color = bodyColor, maxLines = 1)
            }
            StableMotionText(feedback, feedbackStyle, Modifier.testTag("device-motion-guidance"),
                if (centered) accent else bodyColor)
        }
        val controls: @Composable () -> Unit = {
            if (meter) {
                MotionChoiceRow("音声", "調整中の音声間隔", listOf(3, 5, 10),
                    conversation.meterOptions.speechIntervalSeconds, { "${it}秒" }, conversation::setSpeechInterval,
                    "device-motion-interval", feedbackStyle)
                MotionChoiceRow("目安", "水平とみなす角度", listOf(0.5, 1.0, 2.0), tolerance,
                    { if (it == 0.5) "0.5°" else "${it.toInt()}°" }, conversation::setLevelTolerance,
                    "device-motion-tolerance", feedbackStyle)
            }
            Text(if (meter) "画面を上向きに・中心では無音" else "画面を上に向けてください", Modifier.fillMaxWidth().testTag("device-motion-hint"),
                style = detailStyle, color = bodyColor, maxLines = 1)
            Button(onClick = stop, modifier = Modifier.fillMaxWidth().height(48.dp).testTag("device-motion-stop")) {
                Text(if (session != null) "測定を停止" else "閉じる", style = feedbackStyle, maxLines = 1)
            }
        }
        Surface(Modifier.fillMaxWidth().heightIn(max = maxHeight).testTag("device-motion-card"),
            shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(gap)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val title = when (session?.request) {
                        DeviceMotionRequest.METER -> "水平器"
                        DeviceMotionRequest.GUIDE -> "水平調整"
                        else -> "傾き測定"
                    }
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = if (compact) 18.sp else 22.sp, lineHeight = if (compact) 22.sp else 28.sp), maxLines = 1)
                    val status = when {
                        session == null -> "確認できませんでした"
                        meter -> "測定中 ${session.elapsedSeconds / 60}:${(session.elapsedSeconds % 60).toString().padStart(2, '0')}"
                        else -> "あと${session.remainingSeconds}秒"
                    }
                    Text(status, Modifier.testTag("device-motion-status"), style = detailStyle.copy(fontFeatureSettings = "tnum"),
                        color = bodyColor, maxLines = 1)
                }
                if (session != null) {
                    if (wide) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(gap)) { gauge(); feedbackBlock() }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(gap)) { controls() }
                        }
                    } else {
                        gauge()
                        feedbackBlock()
                        controls()
                    }
                } else {
                    Text(failure.orEmpty(), style = feedbackStyle)
                    Button(onClick = stop, modifier = Modifier.fillMaxWidth().height(48.dp).testTag("device-motion-stop")) { Text("閉じる") }
                }
            }
        }
    }
}

@Composable
private fun MotionAxis(label: String, angle: Double?, positive: String, negative: String,
    numberStyle: TextStyle, detailStyle: TextStyle, tag: String) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = detailStyle, maxLines = 1)
            val value = angle?.let { String.format(Locale.JAPAN, "%.1f°", abs(it)) } ?: "—°"
            Text(value, Modifier.testTag(tag), style = numberStyle, maxLines = 1)
        }
        val direction = when {
            angle == null -> "測定待ち"
            abs(angle) < 0.05 -> "ほぼ水平"
            angle > 0 -> "${positive}が高い"
            else -> "${negative}が高い"
        }
        Text(direction, style = detailStyle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun <T> MotionChoiceRow(label: String, description: String, values: List<T>, selected: T,
    valueLabel: (T) -> String, onSelect: (T) -> Unit, tag: String, style: TextStyle) {
    val labelWidth = maxOf(34.dp, with(LocalDensity.current) { style.fontSize.toDp() * 2 } + 2.dp)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("${tag}s"),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(labelWidth).semantics { contentDescription = description }, style = style, maxLines = 1)
        values.forEach { value ->
            FilterChip(selected = selected == value, onClick = { onSelect(value) },
                modifier = Modifier.weight(1f).testTag("$tag-$value"), label = { Text(valueLabel(value), style = style, maxLines = 1) })
        }
    }
}

@Composable
private fun MotionLevelDial(reading: DeviceMotionReading?, meter: Boolean, centered: Boolean,
    tolerance: Double, accent: Color, modifier: Modifier) {
    val track = MaterialTheme.colorScheme.outline
    val usable = reading?.reliableTilt == true
    Canvas(modifier.testTag("device-motion-level").semantics {
        stateDescription = when { centered -> "中心に安定しています"; usable -> "傾きを調整中"; else -> "傾きを確認できません" }
    }) {
        val radius = size.minDimension / 2 - 8.dp.toPx()
        val center = Offset(size.width / 2, size.height / 2)
        drawCircle(track, radius, center, style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
        val range = if (meter) 5.0 else 45.0
        val targetRadius = radius * (tolerance / range).coerceIn(.04, .4).toFloat() * .8f
        val stroke = if (meter && tolerance <= .5) .75.dp.toPx() else 1.dp.toPx()
        drawCircle(if (centered) accent else track, targetRadius, center, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
        drawLine(track, center.copy(x = center.x - radius), center.copy(x = center.x + radius))
        drawLine(track, center.copy(y = center.y - radius), center.copy(y = center.y + radius))
        if (usable && reading != null) {
            val dx = (reading.rightEdgeDegrees / range).toFloat()
            val dy = (-reading.topEdgeDegrees / range).toFloat()
            val scale = kotlin.math.hypot(dx, dy).coerceAtLeast(1f)
            val marker = if (meter) minOf(4.dp.toPx(), targetRadius * .45f).coerceAtLeast(1.dp.toPx()) else 8.dp.toPx()
            drawCircle(accent, marker, center + Offset(dx / scale * radius * .8f, dy / scale * radius * .8f))
        }
    }
}

/** Reserve the longest concise instruction before first draw, using the current width and font scale. */
@Composable
private fun StableMotionText(text: String, style: TextStyle, modifier: Modifier, color: Color) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = constraints.maxWidth.coerceAtLeast(1)
        val height = remember(width, style, density, measurer) {
            MotionFeedbackExamples.maxOf { measurer.measure(it, style = style, constraints = Constraints(maxWidth = width)).size.height }
        }
        Text(text, modifier.fillMaxWidth().height(with(density) { height.toDp() }), style = style, color = color)
    }
}

@Composable
private fun DeviceMotionKeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        val previous = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
}
