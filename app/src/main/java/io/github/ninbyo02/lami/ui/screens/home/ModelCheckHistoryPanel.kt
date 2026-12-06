package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun ModelCheckHistoryPanel(subject: ModelCheckSubject?) {
    if (subject == null) return
    val context = LocalContext.current.applicationContext
    val store = remember(context) { ModelCheckHistoryStore(context) }
    val records by remember(store, subject) { store.observe(subject) }.collectAsState(initial = emptyList())
    var expanded by rememberSaveable(subject.key) { mutableStateOf(false) }
    val current = if (subject.configurationKey == null) records else records.filter {
        it.configurationKey == subject.configurationKey
    }
    val dateFormat = remember { SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.getDefault()) }
    fun date(entry: ModelCheckHistoryEntry) = entry.checkedAtMs?.let { dateFormat.format(Date(it)) } ?: "実行日時不明"

    HorizontalDivider()
    Column(Modifier.fillMaxWidth().testTag("model-check-history"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("保存済みのテスト結果", style = MaterialTheme.typography.labelLarge)
        Text("${subject.displayName} · ${subject.environment}", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("各項目の最新${ModelCheckHistoryStore.MAX_PER_FEATURE}件を保存し、再起動後も確認できます。",
            style = MaterialTheme.typography.bodySmall)
        for (feature in ModelCheckFeature.entries) {
            val entries = current.filter { it.feature == feature }
            val latest = entries.lastOrNull()
            Column(Modifier.fillMaxWidth().testTag("model-check-history-summary-${feature.name}"),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(feature.label, style = MaterialTheme.typography.bodySmall)
                    Text(latest?.outcome?.label ?: "記録なし", style = MaterialTheme.typography.bodySmall)
                }
                if (latest != null) {
                    Text("成功 ${entries.count { it.outcome == ModelCheckOutcome.PASSED }} / 保存 ${entries.size} · ${date(latest)}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    latest.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        if (records.isNotEmpty()) {
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("model-check-history-toggle")) {
                Text(if (expanded) "実行履歴を閉じる" else "実行履歴を表示（${records.size}件）")
            }
            if (expanded) {
                for (entry in records.asReversed()) {
                    Column(Modifier.fillMaxWidth().testTag("model-check-history-entry-${entry.id}"),
                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${entry.feature.label} · ${entry.outcome.label} · ${date(entry)}",
                            style = MaterialTheme.typography.bodySmall)
                        val older = subject.configurationKey != null && entry.configurationKey != subject.configurationKey
                        Text(listOf(entry.environment, entry.source, "以前の実行設定".takeIf { older }).filterNotNull().joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        entry.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
    }
}
