package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun SparkLightingConfirmationDialog(
    confirmation: SparkLightingConfirmation,
    onConfirm: (rememberApproval: Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    var rememberApproval by remember(confirmation.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("家電操作の確認") },
        text = {
            Column {
                Text(confirmation.acknowledgment)
                Text("機器：${confirmation.deviceName}")
                Text("操作：${confirmation.operationLabel}")
                Text("送信元：${confirmation.sourceLabel}")
                confirmation.notice?.let { Text(it, Modifier.padding(top = 8.dp)) }
                if (confirmation.canRememberApproval) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("laya-lighting-remember-approval")
                            .toggleable(rememberApproval, role = Role.Checkbox, onValueChange = { rememberApproval = it }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = rememberApproval, onCheckedChange = null)
                        Text(confirmation.rememberLabel, Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(rememberApproval) },
                modifier = Modifier.testTag("laya-lighting-confirm"),
            ) { Text(confirmation.buttonLabel) }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取り消す") } },
    )
}

@Composable
internal fun RemoteChatConfirmationDialog(confirmation: RemoteChatConfirmation, onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("家電操作の確認") },
        text = {
            Column {
                Text("${confirmation.deviceName}：${confirmation.operationLabel}")
                confirmation.notice?.let { Text(it, Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("remote-chat-permission-confirm")) {
                Text(confirmation.confirmLabel)
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取り消す") } },
    )
}
