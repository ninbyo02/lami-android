package io.github.ninbyo02.lami.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.viewmodels.CodexExecutionSettings

@Composable
internal fun CodexExecutionControl(
    settings: CodexExecutionSettings,
    supported: Boolean,
    busy: Boolean = false,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text("CodexでPC作業", style = MaterialTheme.typography.titleSmall)
            Text(
                when {
                    !supported -> "Strata・Lemonade・Ollamaで使用できます"
                    !settings.isConfigured -> "設定でCodexのPC接続先を登録してください"
                    else -> "選択中のモデルでファイル編集・コマンド実行"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = settings.enabled && supported,
            enabled = supported && settings.isConfigured && !busy,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag("codexExecutionToggle"),
        )
    }
}
