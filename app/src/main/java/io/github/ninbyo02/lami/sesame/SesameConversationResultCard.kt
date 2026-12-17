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
) {
    val outcome = metadata.outcome
    val needsAttention = outcome == SesameOperationOutcome.UNKNOWN ||
        outcome == SesameOperationOutcome.FAILED
    val title = when (outcome) {
        SesameOperationOutcome.CONFIRMED, SesameOperationOutcome.ALREADY_SATISFIED -> null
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
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(
                onClick = onRefresh,
                enabled = actionsEnabled,
                modifier = Modifier.testTag("sesame-conversation-refresh"),
            ) { Text("状態を再確認") }
            if (needsAttention || metadata.registrationRevision == null) {
                TextButton(
                    onClick = onOpenSettings,
                    enabled = actionsEnabled,
                    modifier = Modifier.testTag("sesame-conversation-settings"),
                ) { Text("設定を確認") }
            }
        }
    }
    if (title == null) {
        Column(modifier.fillMaxWidth().testTag("sesame-conversation-summary")) {
            replyContent()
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
            Text(title, style = MaterialTheme.typography.labelLarge)
            replyContent()
        }
    }
}
