package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
internal fun HtmlBrowserRunDialog(onDismiss: () -> Unit, onRun: (allowMotionSensors: Boolean) -> Unit) {
    var allowMotionSensors by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("HTMLの実行") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("外部通信を厳格に制限できる Chrome 152 以降などのブラウザを選択してください。")
                Text("傾きや加速度で操作するHTMLでのみ、センサーを許可してください。")
                Row(
                    modifier = Modifier.testTag("htmlMotionSensorPermission").toggleable(
                        value = allowMotionSensors,
                        role = Role.Checkbox,
                        onValueChange = { allowMotionSensors = it },
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(checked = allowMotionSensors, onCheckedChange = null)
                    Text("モーションセンサーを許可")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onRun(allowMotionSensors) }, modifier = Modifier.testTag("confirmHtmlBrowserRun")) {
                Text("ブラウザで実行")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}
