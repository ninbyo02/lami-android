package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.tts.*
import java.util.Locale

@Composable
internal fun LiveConversationLatencyPanel(report: LiveLatencySnapshot?) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().testTag("live-conversation-latency-panel")) {
        if (report == null) {
            Text("応答時間：次の発話から計測します。", style = MaterialTheme.typography.labelSmall)
            return@Column
        }
        val status = when (report.status) {
            LiveLatencyStatus.PROCESSING -> "計測中" + report.phase?.let { "（${phaseLabel(it)}）" }.orEmpty()
            LiveLatencyStatus.COMPLETED -> "完了"
            LiveLatencyStatus.NO_AUDIO -> "読み上げなし"
            LiveLatencyStatus.INTERRUPTED -> "中断"
            LiveLatencyStatus.FAILED -> "処理失敗"
        }
        val output = report.durationsMs[LiveLatencyMetric.OUTPUT_START]?.let { "出力開始 ${latencyTime(it)}／" }.orEmpty()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("応答時間：$output$status", style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.weight(1f).testTag("live-conversation-latency-summary"))
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("live-conversation-latency-details")) {
                Text(if (expanded) "閉じる" else "詳細")
            }
        }
        if (expanded) Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())
            .testTag("live-conversation-latency-breakdown")) {
            for (metric in LiveLatencyMetric.entries) {
                val duration = report.durationsMs[metric] ?: continue
                Text("${metricLabel(metric)}：${latencyTime(duration)}", style = MaterialTheme.typography.labelSmall)
            }
            if (!report.outputObserved) Text("出力開始：未計測", style = MaterialTheme.typography.labelSmall)
            report.underruns?.let { Text("バッファ不足（端末報告）：${it}回", style = MaterialTheme.typography.labelSmall) }
            report.voiceRequests?.let {
                Text("合成の要求経路：NPU ${it.npu}区間／CPU ${it.cpu}区間", style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.testTag("live-conversation-voice-requests"))
                Text("要求した経路の回数です。NPUの実稼働時間や使用率ではありません。", style = MaterialTheme.typography.labelSmall)
            }
            if (report.searchAttempts > 1 || report.answerAttempts > 1) {
                Text("検索 ${report.searchAttempts}回／回答生成 ${report.answerAttempts}回（条件更新を含む）", style = MaterialTheme.typography.labelSmall)
            }
            val anchor = if (report.anchorKnown) "区切り検出後の時間です。" else "発話の区切りは未取得です。"
            Text(anchor + "出力開始は端末内の推定です。一部の処理は並行します。", style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
internal fun LiveTurnComparisonPanel(stats: LiveTurnComparisonSnapshot) {
    Column(Modifier.fillMaxWidth().testTag("live-turn-comparison")) {
        val last = stats.lastEndpoint
        val summary = when {
            stats.unavailable -> "Smart Turnを準備できませんでした"
            last == null -> "次の発話から計測します"
            else -> {
                val baseline = last.legacyDelayMs?.let(::latencyTime) ?: "未計測"
                val candidate = when {
                    last.predictionDelayMs == null -> "未計測"
                    last.predictsEnd -> latencyTime(last.predictionDelayMs)
                    else -> "続きを待つ"
                }
                val wait = when {
                    last.shortenedByMs > 0 -> "／短縮 ${latencyTime(last.shortenedByMs)}"
                    last.extraWaitMs > 0 -> "／延長 ${latencyTime(last.extraWaitMs)}"
                    else -> ""
                }
                val baselineLabel = if (last.shortenedByMs > 0) "通常なら" else "通常判定"
                "$baselineLabel $baseline／Smart Turn $candidate$wait"
            }
        }
        Text("話し終わりの比較（試験）　$summary", style = MaterialTheme.typography.labelSmall)
        if (stats.pauses > 0) {
            Text("判定 ${stats.classified}/${stats.pauses}件・発話が続いた間での終了候補 ${stats.earlyCandidates}/${stats.continuations}件",
                style = MaterialTheme.typography.labelSmall)
        }
        if (stats.extendedPauses > 0) {
            Text("待ち時間を延長 ${stats.extendedPauses}件・その後に発話を再開 ${stats.resumedAfterExtension}件",
                style = MaterialTheme.typography.labelSmall)
        }
        if (stats.shortenedPauses > 0) {
            Text("待ち時間を短縮 ${stats.shortenedPauses}件", style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun latencyTime(ms: Long): String = if (ms < 1_000) "$ms ms" else String.format(Locale.ROOT, "%.2f 秒", ms / 1_000.0)
private fun phaseLabel(phase: LiveLatencyPhase) = when (phase) {
    LiveLatencyPhase.PREPARING -> "準備"
    LiveLatencyPhase.OBSERVING -> "画像確認"
    LiveLatencyPhase.SEARCHING -> "検索"
    LiveLatencyPhase.ANSWERING -> "回答生成"
    LiveLatencyPhase.ACTION -> "家電処理"
}
private fun metricLabel(metric: LiveLatencyMetric) = when (metric) {
    LiveLatencyMetric.RECOGNITION -> "聞き取りの確定・受付"
    LiveLatencyMetric.PREPARATION -> "推論の準備"
    LiveLatencyMetric.OBSERVATION -> "画像の確認"
    LiveLatencyMetric.SEARCH -> "検索・資料の確認"
    LiveLatencyMetric.ANSWER -> "回答生成"
    LiveLatencyMetric.ACTION -> "家電処理"
    LiveLatencyMetric.FIRST_TOKEN -> "回答生成から最初の文字"
    LiveLatencyMetric.VOICE_PREPARATION -> "音声モデルの準備"
    LiveLatencyMetric.VOICE_SYNTHESIS -> "最初の音声データの生成"
    LiveLatencyMetric.OUTPUT_WAIT -> "音声データから出力開始"
    LiveLatencyMetric.ANSWER_READY -> "区切りから回答確定"
    LiveLatencyMetric.OUTPUT_START -> "区切りから出力開始"
    LiveLatencyMetric.VOICE_QUEUE -> "読み上げの順番待ち"
    LiveLatencyMetric.VOICE_EXECUTION_WAIT -> "音声合成の実行待ち（初回）"
}
