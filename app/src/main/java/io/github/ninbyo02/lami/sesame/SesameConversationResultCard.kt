package io.github.ninbyo02.lami.sesame

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun SesameConversationResultCard(
    message: String,
    metadata: SesameResultCardMetadata,
    onRefresh: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    actionsEnabled: Boolean = true,
    latestInConversation: Boolean = true,
) {
    // Only the observation belongs to history. The controls are transient and
    // must never reopen merely because a saved result was rendered again.
    var expanded by remember(message, metadata, latestInConversation) { mutableStateOf(false) }
    LaunchedEffect(actionsEnabled) {
        if (!actionsEnabled) expanded = false
    }
    val outcome = metadata.outcome
    val needsAttention = outcome == SesameOperationOutcome.UNKNOWN ||
        outcome == SesameOperationOutcome.FAILED
    val title = when (outcome) {
        SesameOperationOutcome.CONFIRMED, SesameOperationOutcome.ALREADY_SATISFIED -> "セサミの操作"
        SesameOperationOutcome.UNKNOWN -> "セサミ・結果未確認"
        SesameOperationOutcome.FAILED -> "セサミ・確認が必要"
        SesameOperationOutcome.CANCELLED -> "セサミ・取り消し"
    }
    val replyContent: @Composable () -> Unit = {
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("sesame-conversation-result-message"),
        )
    }
    if (!expanded) {
        Column(modifier.fillMaxWidth().testTag("sesame-conversation-summary")) {
            replyContent()
            TextButton(
                onClick = { expanded = true },
                enabled = actionsEnabled,
                modifier = Modifier.testTag("sesame-conversation-expand"),
            ) { Text("セサミの操作を表示") }
        }
        return
    }
    Card(
        modifier = modifier.fillMaxWidth().testTag("sesame-conversation-result"),
        colors = CardDefaults.cardColors(
            containerColor = if (needsAttention) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = { expanded = false },
                    modifier = Modifier.testTag("sesame-conversation-close"),
                ) { Text("閉じる") }
            }
            replyContent()
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = {
                        expanded = false
                        onRefresh()
                    },
                    enabled = actionsEnabled,
                    modifier = Modifier.testTag("sesame-conversation-refresh"),
                ) { Text("状態を再確認") }
                if (needsAttention || metadata.registrationRevision == null) {
                    TextButton(
                        onClick = {
                            expanded = false
                            onOpenSettings()
                        },
                        enabled = actionsEnabled,
                        modifier = Modifier.testTag("sesame-conversation-settings"),
                    ) { Text("設定を確認") }
                }
            }
        }
    }
}
