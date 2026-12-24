package io.github.ninbyo02.lami.ui.screens.task

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.spaces.compileCodeModeTypeScript
import io.github.ninbyo02.lami.task.CodeModePlan
import io.github.ninbyo02.lami.task.TaskPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun CodeModePlanDialog(
    canSubmit: Boolean,
    onDismiss: () -> Unit,
    onCreate: (TaskPlan) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf(CodeModePlan.SAMPLE_SOURCE) }
    var preview by remember { mutableStateOf<TaskPlan?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Code Mode（試験）") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("TypeScriptを実行せず、端末診断（読み取り専用）のTaskに変換します。")
                OutlinedTextField(
                    value = source,
                    onValueChange = {
                        if (it.length <= CodeModePlan.MAX_SOURCE_LENGTH) {
                            source = it
                            preview = null
                            error = null
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("code_mode_source"),
                    label = { Text("TypeScript") },
                    minLines = 3,
                )
                TextButton(
                    enabled = !busy && source.isNotBlank(),
                    modifier = Modifier.testTag("code_mode_validate"),
                    onClick = {
                        busy = true
                        preview = null
                        error = null
                        val submitted = source
                        scope.launch {
                            try {
                                val plan = CodeModePlan.fromCompilerOutput(compileCodeModeTypeScript(context, submitted))
                                if (source == submitted) preview = plan
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = failure.message?.take(1000) ?: "プランの検証に失敗しました。"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text(if (busy) "検証中…" else "型検査・プラン確認") }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                preview?.let {
                    Text("作成予定：端末内の状態確認 × ${it.steps.size}（読み取り専用）")
                    Text("既存のTaskポリシーと承認・実行経路を利用します。")
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSubmit && !busy && preview != null,
                modifier = Modifier.testTag("code_mode_create"),
                onClick = { preview?.let(onCreate) },
            ) { Text("Taskを作成") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}
