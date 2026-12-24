package io.github.ninbyo02.lami.ui.screens.task

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.spaces.compileCodeModeTypeScript
import io.github.ninbyo02.lami.spaces.compileSandboxCodeModeTypeScript
import io.github.ninbyo02.lami.task.CodeModeCoordinator
import io.github.ninbyo02.lami.task.CodeModeProposalRoute
import io.github.ninbyo02.lami.task.CodeModeRoutedSource
import io.github.ninbyo02.lami.laya.RoutingDestination
import io.github.ninbyo02.lami.task.CodeModeSandbox
import io.github.ninbyo02.lami.task.CodeModeTemplateGenerator
import io.github.ninbyo02.lami.task.EffectKind
import io.github.ninbyo02.lami.task.TaskPolicy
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
    var isolated by remember { mutableStateOf(true) }
    var source by remember { mutableStateOf(CodeModeCoordinator.SANDBOX_SAMPLE) }
    var request by remember { mutableStateOf("") }
    var serverModel by remember { mutableStateOf("") }
    var proposalRoute by remember { mutableStateOf<CodeModeProposalRoute?>(null) }
    var digest by remember { mutableStateOf<String?>(null) }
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
                Text("TypeScriptから既存Taskのプランを作成します。コードから直接操作は実行しません。")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = isolated,
                        enabled = !busy,
                        onCheckedChange = {
                            isolated = it
                            proposalRoute = null
                            source = if (it) CodeModeCoordinator.SANDBOX_SAMPLE else CodeModePlan.SAMPLE_SOURCE
                            preview = null
                            digest = null
                            error = null
                        },
                        modifier = Modifier.testTag("code_mode_isolated"),
                    )
                    Text("CM-02 隔離実行")
                }
                if (isolated) {
                    OutlinedTextField(
                        value = request,
                        onValueChange = { if (it.length <= 120) { request = it; proposalRoute = null } },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("code_mode_request"),
                        label = { Text("定型依頼（端末診断・承認デモ）") },
                        singleLine = true,
                    )
                    TextButton(
                        enabled = !busy && request.isNotBlank(),
                        modifier = Modifier.testTag("code_mode_propose"),
                        onClick = {
                            busy = true
                            preview = null
                            digest = null
                            error = null
                            val submitted = request
                            scope.launch {
                                try {
                                    source = CodeModeCoordinator.propose(submitted, CodeModeTemplateGenerator)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    error = failure.message?.take(1000) ?: "提案に失敗しました。"
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    ) { Text("定型コードを提案（実行しない）") }
                    OutlinedTextField(
                        value = serverModel,
                        onValueChange = { if (it.length <= 120) { serverModel = it; proposalRoute = null } },
                        enabled = !busy,
                        label = { Text("サーバー生成モデル名（任意）") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    TextButton(
                        enabled = !busy && request.isNotBlank(),
                        onClick = {
                            val submitted = request
                            val model = serverModel
                            busy = true
                            error = null
                            proposalRoute = null
                            scope.launch {
                                try {
                                    proposalRoute = CodeModeRoutedSource.prepare(context, submitted, model)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    error = "AI生成先を判定できません。AUTO設定・モデルを確認してください。"
                                } finally { busy = false }
                            }
                        },
                    ) { Text("LayaでAI生成先を判定（通信なし）") }
                    proposalRoute?.let { route ->
                        Text(route.label)
                        if (route.destination == RoutingDestination.SERVER) Text(
                            "確認して生成すると、依頼文と制約だけを上記のサーバーに送信します。費用が発生する場合があります。会話履歴・ファイル・ツール権限は送りません。"
                        )
                        TextButton(
                            enabled = !busy && route.destination != RoutingDestination.ASK_USER,
                            onClick = {
                                busy = true
                                preview = null
                                digest = null
                                error = null
                                scope.launch {
                                    try {
                                        source = CodeModeRoutedSource.generate(context, route)
                                        proposalRoute = null
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        error = "AIコード提案に失敗しました。自動で別のモデルへ再送していません。"
                                    } finally { busy = false }
                                }
                            },
                        ) { Text("確認してAIコード提案（実行しない）") }
                    }
                }
                OutlinedTextField(
                    value = source,
                    onValueChange = {
                        if (it.length <= CodeModePlan.MAX_SOURCE_LENGTH) {
                            source = it
                            preview = null
                            digest = null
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
                        digest = null
                        error = null
                        val submitted = source
                        val useSandbox = isolated
                        scope.launch {
                            try {
                                if (useSandbox) {
                                    val review = CodeModeCoordinator.review(
                                        submitted,
                                        compile = { compileSandboxCodeModeTypeScript(context, it) },
                                        executeIsolated = { CodeModeSandbox.evaluate(context, it) },
                                    )
                                    if (source == submitted && isolated == useSandbox) {
                                        preview = review.plan
                                        digest = review.sourceDigest
                                    }
                                } else {
                                    val plan = CodeModePlan.fromCompilerOutput(compileCodeModeTypeScript(context, submitted))
                                    if (source == submitted && isolated == useSandbox) preview = plan
                                }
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
                preview?.let { plan ->
                    Text("作成予定：${plan.steps.size}ステップ")
                    plan.descriptors(TaskPolicy()).forEachIndexed { index, descriptor ->
                        val label = if (descriptor.effect == EffectKind.WRITE) "承認必須の模擬操作" else "読み取り専用"
                        Text("${index + 1}. ${plan.steps[index].title}（$label）")
                    }
                    digest?.let { Text("検証済みソースID：${it.take(12)}") }
                    Text("Task作成後も既存のポリシー・承認・実行経路を利用します。")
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
