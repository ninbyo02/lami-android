package io.github.ninbyo02.lami.ui.screens.task

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.mcp.McpApproval
import io.github.ninbyo02.lami.mcp.McpClient
import io.github.ninbyo02.lami.mcp.McpEffect
import io.github.ninbyo02.lami.mcp.McpEndpoint
import io.github.ninbyo02.lami.mcp.McpFailure
import io.github.ninbyo02.lami.mcp.McpHttpTransport
import io.github.ninbyo02.lami.mcp.McpService
import io.github.ninbyo02.lami.mcp.McpTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Deliberately not a saved-state or Room-backed task: Workspace data must not enter durable history. */
@Composable
internal fun McpSessionDialog(onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var service by remember { mutableStateOf<McpService?>(null) }
    var customUrl by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var client by remember { mutableStateOf<McpClient?>(null) }
    var catalogue by remember { mutableStateOf<List<McpTool>>(emptyList()) }
    var selected by remember { mutableStateOf<McpTool?>(null) }
    var arguments by remember { mutableStateOf("{}") }
    var pending by remember { mutableStateOf<McpApproval?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun disconnect() {
        client?.close()
        job?.cancel()
        job = null
        client = null
        catalogue = emptyList()
        selected = null
        arguments = "{}"
        pending = null
        result = null
        token = ""
        busy = false
    }

    fun error(failure: Exception, uncertain: Boolean = false) {
        notice = if (uncertain) "実行結果を確認できませんでした。再実行する前に接続先で結果を確認してください。" else
            (failure as? McpFailure)?.message ?: "MCP 操作を完了できませんでした。"
    }

    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                disconnect()
                onDismiss()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            disconnect()
        }
    }
    LaunchedEffect(client) {
        if (client != null) {
            delay(McpClient.SESSION_MS)
            disconnect()
            notice = "接続の有効期限が切れました。取得データを破棄しました。"
        }
    }
    LaunchedEffect(pending) {
        val review = pending ?: return@LaunchedEffect
        delay(McpClient.APPROVAL_MS)
        client?.reject(review)
        pending = null
        notice = "承認期限が切れました。"
    }

    Dialog(
        onDismissRequest = { disconnect(); onDismiss() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        Card(Modifier.fillMaxWidth().testTag("mcp_session_dialog")) {
            Column(
                Modifier.padding(16.dp).heightIn(max = 640.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("MCP 接続（試験）", style = MaterialTheme.typography.titleLarge)
                Text("接続先とツールを手動で指定し、送信内容を確認して実行します。取得したデータはこの画面のみで表示し、履歴やモデルに渡しません。")
                if (client == null) {
                    Text("接続先", style = MaterialTheme.typography.titleMedium)
                    McpService.entries.forEach { option ->
                        OutlinedButton(
                            onClick = { service = option; token = ""; notice = null },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(if (service == option) "選択中：${option.label}" else option.label) }
                    }
                    val choice = service
                    if (choice != null) {
                        if (choice.isGoogle) {
                            Text("Google 公式 self-mode（対応ツールのみ）。AI エージェント用 OAuth クライアントで発行した短期アクセストークンが必要です。権限を必要最小限にしてください。自動サインインと Google 側の対話型承認には未対応です。")
                        } else {
                            Text("信頼できる自分の MCP サーバーに限って接続してください。Google Workspace の代理接続には使わないでください。")
                            OutlinedTextField(
                                value = customUrl, onValueChange = { customUrl = it.take(2_048) },
                                label = { Text("HTTPS MCP URL") }, singleLine = true,
                            )
                        }
                        OutlinedTextField(
                            value = token, onValueChange = { token = it.take(8_192) },
                            label = { Text(if (choice.isGoogle) "短期アクセストークン" else "Bearer トークン（任意）") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            singleLine = true,
                        )
                        Button(
                            onClick = {
                                try {
                                    val endpoint = McpEndpoint.create(choice, customUrl)
                                    val connection = McpClient(endpoint, McpHttpTransport(endpoint, token), SystemClock::elapsedRealtime)
                                    client = connection
                                    token = ""
                                    busy = true
                                    notice = null
                                    job = scope.launch {
                                        try {
                                            catalogue = connection.connect()
                                            if (catalogue.isEmpty()) notice = "利用可能な対応ツールがありません。"
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (failure: Exception) {
                                            disconnect()
                                            error(failure)
                                        } finally {
                                            if (client === connection) busy = false
                                        }
                                    }
                                } catch (failure: Exception) {
                                    error(failure)
                                }
                            },
                            enabled = !busy && (!choice.isGoogle || token.isNotBlank()),
                            modifier = Modifier.testTag("mcp_connect"),
                        ) { Text("接続してツールを取得") }
                    }
                } else {
                    Text("接続先：${service?.label.orEmpty()}")
                    if (busy) Text("処理中…")
                    val review = pending
                    if (review != null) {
                        Text("送信内容の確認（60秒）", style = MaterialTheme.typography.titleMedium)
                        Text(review.destination)
                        Text(review.tool.name)
                        Text(when (review.tool.effect) {
                            McpEffect.READ -> "指定データを取得します。"
                            McpEffect.WRITE -> "接続先のデータを変更します。"
                            McpEffect.UNVERIFIED -> "外部操作です。読み取り専用とは保証できません。"
                        })
                        Text(review.arguments)
                        Button(
                            onClick = {
                                val connection = client ?: return@Button
                                if (busy || pending !== review) return@Button
                                pending = null
                                result = null
                                notice = null
                                busy = true
                                job = scope.launch {
                                    try {
                                        val reply = connection.execute(review)
                                        result = reply.toString()
                                        notice = if (reply.get("isError")?.let {
                                                it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean
                                            } == true) "ツールがエラーを返しました。再実行前に結果を確認してください。" else "MCP 応答を受信しました。"
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        disconnect()
                                        error(failure, uncertain = true)
                                    } finally {
                                        if (client === connection) busy = false
                                    }
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.testTag("mcp_approve"),
                        ) { Text("承認して1回実行") }
                        OutlinedButton(onClick = {
                            val connection = client
                            pending = null
                            scope.launch { connection?.reject(review) }
                        }, enabled = !busy) { Text("拒否") }
                    } else {
                        catalogue.forEach { tool ->
                            OutlinedButton(
                                onClick = {
                                    selected = tool
                                    arguments = "{}"
                                    result = null
                                    notice = null
                                },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !busy,
                            ) { Text(if (selected == tool) "選択中：${tool.name}" else tool.name) }
                        }
                        val tool = selected
                        if (tool != null) {
                            Text(tool.description)
                            Text("入力仕様：${tool.inputSchema}")
                            OutlinedTextField(
                                value = arguments,
                                onValueChange = { arguments = it.take(32_768); result = null },
                                label = { Text("引数 JSON") },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                maxLines = 6,
                            )
                            Button(onClick = {
                                val connection = client ?: return@Button
                                if (busy) return@Button
                                busy = true
                                result = null
                                notice = null
                                job = scope.launch {
                                    try {
                                        pending = connection.prepare(tool.name, arguments)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        error(failure)
                                    } finally {
                                        if (client === connection) busy = false
                                    }
                                }
                            }, enabled = !busy, modifier = Modifier.testTag("mcp_review")) { Text("送信内容を確認") }
                        }
                    }
                    result?.let {
                        Text("受信結果（画面を閉じると破棄）", style = MaterialTheme.typography.titleMedium)
                        Text(it.take(24_000) + if (it.length > 24_000) "\n（表示上限に達しました）" else "")
                    }
                    OutlinedButton(onClick = {
                        val wasBusy = busy
                        disconnect()
                        notice = if (wasBusy) "通信を停止しました。送信済み操作は接続先で完了している可能性があります。" else "接続を終了し、画面内データを破棄しました。"
                    }) { Text("切断・データ破棄") }
                }
                notice?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
                OutlinedButton(onClick = { disconnect(); onDismiss() }) { Text("閉じる") }
            }
        }
    }
}
