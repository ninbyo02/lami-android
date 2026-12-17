package io.github.ninbyo02.lami.ui.screens.task

import android.os.SystemClock
import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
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
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.mcp.McpApproval
import io.github.ninbyo02.lami.mcp.McpClient
import io.github.ninbyo02.lami.mcp.McpChatDraft
import io.github.ninbyo02.lami.mcp.McpEffect
import io.github.ninbyo02.lami.mcp.McpEndpoint
import io.github.ninbyo02.lami.mcp.McpFailure
import io.github.ninbyo02.lami.mcp.McpHttpTransport
import io.github.ninbyo02.lami.mcp.McpService
import io.github.ninbyo02.lami.mcp.McpTool
import io.github.ninbyo02.lami.mcp.McpGoogleDecision
import io.github.ninbyo02.lami.mcp.McpGoogleReview
import io.github.ninbyo02.lami.mcp.googleScopes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Deliberately not a saved-state or Room-backed task: Workspace data must not enter durable history. */
@Composable
internal fun McpSessionDialog(initialService: McpService? = null, initialDraft: McpChatDraft? = null, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val authorization = remember(context) { Identity.getAuthorizationClient(context) }
    var service by remember { mutableStateOf(initialDraft?.service ?: initialService) }
    var draft by remember { mutableStateOf(initialDraft) }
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
    var allowWrites by remember { mutableStateOf(false) }
    var customStateless by remember { mutableStateOf(false) }
    var authRequest by remember { mutableStateOf<Any?>(null) }
    var consentVisible by remember { mutableStateOf(false) }
    var googleToken by remember { mutableStateOf<String?>(null) }
    var serverReview by remember { mutableStateOf<McpGoogleReview?>(null) }
    var serverDecision by remember { mutableStateOf<CompletableDeferred<McpGoogleDecision>?>(null) }

    fun clearGoogleToken() {
        googleToken?.let { credential ->
            runCatching { authorization.clearToken(ClearTokenRequest.builder().setToken(credential).build()) }
        }
        googleToken = null
        token = ""
    }

    fun finishAuthorization(grant: AuthorizationResult) {
        val choice = service
        val access = grant.accessToken
        authRequest = null
        consentVisible = false
        if (choice == null || !choice.isGoogle || access.isNullOrBlank() ||
            !grant.grantedScopes.orEmpty().containsAll(choice.googleScopes(allowWrites))) {
            access?.let { credential ->
                runCatching { authorization.clearToken(ClearTokenRequest.builder().setToken(credential).build()) }
            }
            notice = "必要な Google 権限が許可されませんでした。"
            return
        }
        googleToken = access
        token = access
        notice = "Google 認証済みです。接続するには下のボタンを押してください。"
    }

    val consentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { response ->
        if (authRequest != null && consentVisible) {
            consentVisible = false
            try {
                if (response.resultCode != Activity.RESULT_OK) throw McpFailure("Google 認証がキャンセルされました。")
                finishAuthorization(authorization.getAuthorizationResultFromIntent(response.data))
            } catch (_: Exception) {
                authRequest = null
                notice = "Google 認証を完了できませんでした。"
            }
        }
    }

    fun disconnect() {
        authRequest = null
        consentVisible = false
        serverDecision?.cancel()
        serverDecision = null
        serverReview = null
        clearGoogleToken()
        client?.close()
        job?.cancel()
        job = null
        client = null
        draft = null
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
            if (event == Lifecycle.Event.ON_STOP && !consentVisible) {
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
    LaunchedEffect(googleToken) {
        if (googleToken != null) {
            delay(McpClient.SESSION_MS)
            disconnect()
            notice = "Google 認証の有効期限が切れました。再認証してください。"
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
                            onClick = { clearGoogleToken(); if (service != option) draft = null; service = option; allowWrites = false; notice = null },
                            enabled = authRequest == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(if (service == option) "選択中：${option.label}" else option.label) }
                    }
                    val choice = service
                    if (choice != null) {
                        if (choice.isGoogle && !BuildConfig.WORKSPACE_MCP_OAUTH) {
                            Text(stringResource(R.string.mcp_google_separate_build))
                        } else if (choice.isGoogle) {
                            Text("Google 公式 MCP（AI エージェント用 OAuth）。必要なサービス・権限のみを要求します。書き込みには個別確認が必要です。")
                            OutlinedButton(
                                onClick = { clearGoogleToken(); allowWrites = !allowWrites; notice = null },
                                enabled = authRequest == null,
                            ) { Text(if (allowWrites) "読み取り・書き込み（変更）" else "読み取り専用（変更）") }
                            Button(onClick = {
                                clearGoogleToken()
                                val attempt = Any()
                                authRequest = attempt
                                notice = null
                                try {
                                    val request = AuthorizationRequest.builder()
                                        .setRequestedScopes(choice.googleScopes(allowWrites).map { Scope(it) })
                                        .setOptOutIncludingGrantedScopes(true)
                                        .build()
                                    authorization.authorize(request)
                                        .addOnSuccessListener { grant ->
                                            if (authRequest === attempt) {
                                                try {
                                                    if (grant.hasResolution()) {
                                                        val resolution = grant.pendingIntent ?: throw McpFailure("認証画面を開けませんでした。")
                                                        consentVisible = true
                                                        consentLauncher.launch(IntentSenderRequest.Builder(resolution.intentSender).build())
                                                    } else finishAuthorization(grant)
                                                } catch (_: Exception) {
                                                    authRequest = null
                                                    consentVisible = false
                                                    notice = "Google 認証を完了できませんでした。"
                                                }
                                            } else {
                                                grant.accessToken?.let { credential ->
                                                    runCatching { authorization.clearToken(ClearTokenRequest.builder().setToken(credential).build()) }
                                                }
                                            }
                                        }
                                        .addOnFailureListener {
                                            if (authRequest === attempt) {
                                                authRequest = null
                                                consentVisible = false
                                                notice = "Google 認証を開始できませんでした。OAuth クライアントの設定を確認してください。"
                                            }
                                        }
                                } catch (_: Exception) {
                                    authRequest = null
                                    notice = "Google 認証を開始できませんでした。"
                                }
                            }, enabled = authRequest == null) {
                                Text(if (authRequest != null) "Google 認証中…" else "Google のアクセス権を許可")
                            }
                            Text("Google の接続済みアプリ管理から付与済み権限を取り消せます。")
                            OutlinedButton(onClick = {
                                disconnect()
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://myaccount.google.com/connections"))) }
                            }, enabled = authRequest == null) { Text("Google の権限管理を開く") }
                        } else {
                            Text("信頼できる自分の MCP サーバーに限って接続してください。Google Workspace の代理接続には使わないでください。")
                            OutlinedButton(onClick = { customStateless = !customStateless }) {
                                Text(if (customStateless) "MCP 2026-07-28（変更）" else "MCP 2025（変更）")
                            }
                            OutlinedTextField(
                                value = customUrl, onValueChange = { customUrl = it.take(2_048) },
                                label = { Text("HTTPS MCP URL") }, singleLine = true,
                            )
                        }
                        if (!choice.isGoogle) OutlinedTextField(
                            value = token, onValueChange = { token = it.take(8_192) },
                            label = { Text("Bearer トークン（任意）") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            singleLine = true,
                        )
                        Button(
                            onClick = {
                                try {
                                    val endpoint = McpEndpoint.create(choice, customUrl, allowWrites, customStateless)
                                    val connection = McpClient(endpoint, McpHttpTransport(endpoint, token), SystemClock::elapsedRealtime)
                                    client = connection
                                    token = ""
                                    busy = true
                                    notice = null
                                    job = scope.launch {
                                        try {
                                            catalogue = connection.connect()
                                            val suggestion = draft
                                            if (suggestion?.service == choice) {
                                                catalogue.firstOrNull { it.name == suggestion.toolName }?.let { tool ->
                                                    selected = tool
                                                    arguments = suggestion.arguments
                                                    notice = "チャットからの候補です。引数と送信先を確認してください。"
                                                }
                                            }
                                            draft = null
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
                            enabled = !busy && authRequest == null && (!choice.isGoogle || token.isNotBlank()),
                            modifier = Modifier.testTag("mcp_connect"),
                        ) { Text("接続してツールを取得") }
                    }
                } else {
                    Text("接続先：${service?.label.orEmpty()}")
                    if (busy) Text("処理中…")
                    val review = pending
                    val googleReview = serverReview
                    if (googleReview != null) {
                        Text("Google 側の追加承認（60秒）", style = MaterialTheme.typography.titleMedium)
                        Text(googleReview.message)
                        if (googleReview.question.isNotBlank()) Text(googleReview.question)
                        Button(onClick = { serverDecision?.complete(McpGoogleDecision.ALLOW_ONCE) },
                            enabled = googleReview.canAllow && serverDecision?.isCompleted == false) {
                            Text("Google に今回のみ許可")
                        }
                        OutlinedButton(onClick = {
                            serverDecision?.complete(if (googleReview.canDeny) McpGoogleDecision.DENY_ONCE else McpGoogleDecision.CANCEL)
                        }, enabled = serverDecision?.isCompleted == false) { Text("Google の要求を拒否") }
                    } else if (review != null) {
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
                                        val reply = connection.execute(review) { request ->
                                            val response = CompletableDeferred<McpGoogleDecision>()
                                            serverDecision = response
                                            serverReview = request
                                            try {
                                                response.await()
                                            } finally {
                                                serverReview = null
                                                serverDecision = null
                                            }
                                        }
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
