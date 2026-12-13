package io.github.ninbyo02.lami.ui.screens.settings

import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.tts.SpeechQualityEvidencePolicy
import io.github.ninbyo02.lami.tts.SpeechQualityReview

@Composable
internal fun SpeechQualityEvidenceSection(
    reviews: List<SpeechQualityReview>, unresolved: Int, rechecked: Int, resolved: Int,
    pendingProof: Int, saving: Boolean, canListen: Boolean, retainedIds: Set<String>,
    onConfirm: (SpeechQualityReview, String) -> Unit,
    onPostpone: (String) -> Unit, onListen: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var batchIds by rememberSaveable { mutableStateOf(emptyList<String>()) }
    Column(Modifier.fillMaxWidth().testTag("speech-quality-evidence"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("読みの確認で改善を育てる", style = MaterialTheme.typography.titleSmall)
        Text("保存中の判断材料待ち $unresolved 区間 ／ 再検査 $rechecked 回 ／ 再判定完了 $resolved 区間",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("speech-quality-evidence-counts"))
        Text("正しい読みだけ教えてください。使う文はアプリが自動で判断し、充電中に検証して補正します。",
            style = MaterialTheme.typography.bodySmall)
        if (pendingProof > 0) Text("確認した読みの音声検証待ち $pendingProof 語。合格後に補正へ使います。", style = MaterialTheme.typography.bodySmall)
        if (reviews.isEmpty()) Text("現在、確認をお願いする語はありません。", style = MaterialTheme.typography.bodySmall)
        else TextButton(onClick = {
            if (!expanded) batchIds = reviews.take(3).map { it.id }
            expanded = !expanded
        }, modifier = Modifier.testTag("speech-quality-review-toggle")) {
            Text(if (expanded) "読みの確認を閉じる" else "読みを${minOf(reviews.size, 3)}語まで確認")
        }
        if (expanded && reviews.none { it.id in batchIds }) Text("今回の確認は終わりました。続きは後で確認できます。", style = MaterialTheme.typography.bodySmall)
        if (expanded) for (review in reviews.filter { it.id in batchIds }.take(3)) {
            SpeechQualityReadingReview(review, saving, canListen, review.evidenceId in retainedIds, onConfirm, onPostpone, onListen)
        }
    }
}

@Composable
private fun SpeechQualityReadingReview(
    review: SpeechQualityReview, saving: Boolean, canListen: Boolean, hasRecording: Boolean,
    onConfirm: (SpeechQualityReview, String) -> Unit, onPostpone: (String) -> Unit, onListen: (String) -> Unit,
) {
    var reading by rememberSaveable(review.id, review.evidenceId) { mutableStateOf("") }
    val targetColor = MaterialTheme.colorScheme.primary
    val context = remember(review.source, review.word, targetColor) {
        buildAnnotatedString {
            append(review.source)
            for (range in SpeechQualityEvidencePolicy.ranges(review.source, review.word)) {
                addStyle(SpanStyle(color = targetColor, fontWeight = FontWeight.Bold), range.first, range.last + 1)
            }
        }
    }
    Column(Modifier.fillMaxWidth().testTag("speech-quality-review-${review.id}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("確認する語：「${review.word}」", style = MaterialTheme.typography.bodyMedium,
            color = targetColor, fontWeight = FontWeight.Bold)
        Text("関連する記録 ${review.occurrences}件", style = MaterialTheme.typography.bodySmall)
        Text(context, style = MaterialTheme.typography.bodyMedium)
        if (review.readings.isNotEmpty()) {
            Text("読みの候補（未確認）", style = MaterialTheme.typography.bodySmall)
            for (candidate in review.readings) TextButton(onClick = { reading = candidate }, enabled = !saving) { Text(candidate) }
        }
        OutlinedTextField(value = reading, onValueChange = { reading = it }, enabled = !saving,
            label = { Text("「${review.word}」の読み（かな）") }, singleLine = true,
            supportingText = { Text("強調した語だけ入力してください。前後の文字は入力不要です。") },
            modifier = Modifier.fillMaxWidth().testTag("speech-quality-review-reading-${review.id}"))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onConfirm(review, reading) },
                enabled = !saving && SpeechQualityEvidencePolicy.kana(reading),
                modifier = Modifier.testTag("speech-quality-review-save-${review.id}")) { Text("読みを確認") }
            TextButton(onClick = { onPostpone(review.id) }, enabled = !saving,
                modifier = Modifier.testTag("speech-quality-review-later-${review.id}")) { Text("分からない・後で") }
        }
        if (hasRecording) TextButton(onClick = { onListen(review.evidenceId) }, enabled = canListen,
            modifier = Modifier.testTag("speech-quality-review-listen-${review.id}")) { Text("記録した音声を聴く") }
    }
}

@Preview(name = "読みの確認・明るい画面", showBackground = true, widthDp = 360)
@Preview(name = "読みの確認・暗い画面", showBackground = true, widthDp = 360, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SpeechQualityReadingReviewPreview() {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                for ((word, source) in listOf("人気" to "人気のない道です。", "ozaki2" to "今回はozaki2を使います。")) {
                    SpeechQualityReadingReview(SpeechQualityReview(word, word, source, source, emptyList(), 1, word),
                        saving = false, canListen = true, hasRecording = true, onConfirm = { _, _ -> }, onPostpone = {}, onListen = {})
                }
            }
        }
    }
}
