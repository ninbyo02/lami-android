package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.codex.CodexConversation
import io.github.ninbyo02.lami.skills.BundledAgentSkills
import io.github.ninbyo02.lami.skills.payment.LinkTestCard
import io.github.ninbyo02.lami.skills.payment.LinkTestCommand
import io.github.ninbyo02.lami.skills.payment.LinkTestPaymentClient
import io.github.ninbyo02.lami.skills.payment.LinkTestReceipt
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.viewmodels.CodexExecutionSettings
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LinkTestDialogRequest(
    val chatId: Int, val prompt: String, val command: LinkTestCommand, val bridgeUrl: String?, val sessionId: Long? = null,
)

internal fun linkTestDialogRequest(
    chatId: Int, prompt: String, command: LinkTestCommand, codex: CodexExecutionSettings?, sessionId: Long? = null,
): LinkTestDialogRequest {
    val bridgeUrl = codex?.takeIf { it.isConfigured }?.connection?.let { connection ->
        RemoteProvider.CODEX.toOpenAiCompatibleConfig(connection.baseUrl, connection)
            .takeIf { !it.defaultApiKey.isNullOrBlank() }?.baseUrl
    }
    return LinkTestDialogRequest(chatId, prompt, command, bridgeUrl, sessionId)
}

@Composable
internal fun LinkTestChatDialog(
    request: LinkTestDialogRequest,
    settings: SettingsPreferences,
    conversation: suspend (Int, Context) -> CodexConversation?,
    onReport: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val client = remember(request, settings, conversation, context) {
        request.bridgeUrl?.let { LinkTestPaymentClient(settings, it) { conversation(request.chatId, context) } }
    }
    LinkTestPaymentDialog(request.command, client, onReport, onDismiss)
}

@Composable
internal fun LinkTestPaymentDialog(
    command: LinkTestCommand,
    client: LinkTestPaymentClient?,
    onReport: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    var amountText by remember(command) { mutableStateOf(command.amount?.toString().orEmpty()) }
    var cards by remember { mutableStateOf(emptyList<LinkTestCard>()) }
    var selectedCard by remember { mutableStateOf<String?>(null) }
    var country by remember { mutableStateOf<String?>(null) }
    var receipt by remember { mutableStateOf<LinkTestReceipt?>(null) }
    var setupReady by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var draftId by remember { mutableStateOf<String?>(null) }
    var reported by remember { mutableStateOf(false) }

    fun report(message: String) {
        if (!reported) {
            reported = true
            onReport(message)
        }
    }

    suspend fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = (failure as? IOException)?.message ?: "Linkテスト決済の状態を確認できませんでした。"
        } finally {
            busy = false
        }
    }

    suspend fun load() {
        if (client == null) return
        perform {
            withContext(Dispatchers.IO) { BundledAgentSkills(context.applicationContext).load("link-test-payment") }
            val setup = client.setup()
            country = setup.country
            cards = setup.cards
            selectedCard = setup.cards.firstOrNull { it.eligible && it.isDefault }?.id
                ?: setup.cards.firstOrNull { it.eligible }?.id
            val latest = setup.latest
            if (latest != null && (command.showLatest || latest.isWaiting)) {
                receipt = latest
                amountText = latest.amount.toString()
                selectedCard = latest.cardId
            }
            setupReady = true
        }
    }

    fun openApproval(current: LinkTestReceipt) {
        val url = current.approvalUrl ?: return
        if (!runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.isSuccess) {
            error = "Linkの承認画面を開けませんでした。"
        }
    }

    fun createRequest(amount: Int, cardId: String, key: String) {
        if (client == null || busy) return
        draftId = key
        scope.launch {
            perform {
                val created = client.create(key, amount, cardId)
                receipt = created
                if (created.approvalUrl != null) openApproval(created)
            }
        }
    }

    fun refresh() {
        val current = receipt ?: return
        if (client == null || busy) return
        scope.launch { perform { receipt = client.status(current.requestId) } }
    }

    LaunchedEffect(client) { load() }
    // On returning from Link, refresh immediately. A user may also approve on another device.
    LaunchedEffect(client, lifecycle, receipt?.requestId, receipt?.status) {
        val current = receipt ?: return@LaunchedEffect
        if (client == null || !lifecycle.isAtLeast(Lifecycle.State.RESUMED) ||
            current.status !in setOf("created", "pending_approval", "requires_action")) return@LaunchedEffect
        while (receipt?.requestId == current.requestId && receipt?.isWaiting == true) {
            perform { receipt = client.status(current.requestId) }
            if (error != null) break
            delay(4_000)
        }
    }
    LaunchedEffect(receipt?.requestId, receipt?.status, receipt?.credentialVerified) {
        receipt?.takeUnless { it.isWaiting }?.let { report(it.historyMessage()) }
    }

    fun close() {
        val message = receipt?.historyMessage() ?: when {
            draftId != null -> "Link テスト決済の作成結果は未確認です。Link テスト決済の状況で再確認できます。"
            error != null -> "Link テスト決済を確認できませんでした。${error.orEmpty()}"
            else -> "Link テスト決済の確認画面を閉じました。"
        }
        report(message)
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = ::close,
        title = { Text("Link テスト決済", modifier = Modifier.testTag("linkTestTitle")) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("テスト環境 · 実際の請求は発生しません", color = MaterialTheme.colorScheme.primary)
                if (client == null) {
                    Text("設定 → サーバー設定で、このPCのCodex接続先と接続キーを登録してください。")
                } else if (!setupReady) {
                    if (busy) Text("Linkの登録カードを確認中…")
                } else {
                    val current = receipt
                    if (current == null) {
                        country?.let { Text("Linkアカウント $it", style = MaterialTheme.typography.bodySmall) }
                        if (command.showLatest && draftId == null) Text("このチャットのテスト要求はありません。新しいテストを作成できます。")
                        OutlinedTextField(
                            value = amountText,
                            onValueChange = { if (it.length <= 10 && it.all(Char::isDigit)) amountText = it },
                            label = { Text("金額（円）") },
                            singleLine = true,
                            enabled = !busy && draftId == null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth().testTag("linkTestAmount"),
                        )
                        Text("販売店 Example Store (LAMI test)", style = MaterialTheme.typography.bodyMedium)
                        if (cards.isEmpty()) Text("Linkウォレットにクレジットカードを登録してください。")
                        cards.forEach { card ->
                            Row(
                                Modifier.fillMaxWidth().clickable(enabled = !busy && draftId == null && card.eligible) {
                                    selectedCard = card.id
                                },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = selectedCard == card.id,
                                    onClick = null,
                                    enabled = !busy && draftId == null && card.eligible,
                                )
                                Text(card.label + if (card.eligible) "" else "（利用不可）")
                            }
                        }
                    } else {
                        Text("${String.format(java.util.Locale.JAPAN, "%,d", current.amount)}円", style = MaterialTheme.typography.headlineSmall)
                        Text("${current.brand.uppercase()} •••• ${current.last4}")
                        Text(current.statusMessage, modifier = Modifier.testTag("linkTestStatus"),
                            color = if (current.credentialVerified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                        if (current.status in setOf("created", "pending_approval", "requires_action")) {
                            val deadline = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                .format(Date(current.approvalDeadline * 1000))
                            Text("承認期限 $deadline", style = MaterialTheme.typography.bodySmall)
                        }
                        if (current.status == "approved" && current.credentialVerified) Text("Linkのテスト用仮想カード情報を取得できました。")
                        if (current.approvalUrl != null) TextButton(onClick = { openApproval(current) },
                            modifier = Modifier.testTag("linkTestOpenApproval"), enabled = !busy) { Text("Linkで承認する") }
                        if (current.status == "unconfirmed") {
                            TextButton(onClick = { createRequest(current.amount, current.cardId, current.requestId) },
                                enabled = !busy) { Text("同じ要求を再確認") }
                        } else if (current.isWaiting) {
                            TextButton(onClick = ::refresh, enabled = !busy, modifier = Modifier.testTag("linkTestRefresh")) { Text("状態を再確認") }
                            if (current.status != "approved") {
                                TextButton(enabled = !busy, onClick = {
                                    scope.launch { perform { receipt = client.cancel(current.requestId) } }
                                }) { Text("テスト要求を取り消す") }
                            }
                        }
                    }
                }
                if (busy && setupReady) Text("Linkに接続中…", style = MaterialTheme.typography.bodySmall)
                error?.let { message ->
                    Text(message, color = MaterialTheme.colorScheme.error)
                    if (!setupReady && client != null) TextButton(enabled = !busy, onClick = { scope.launch { load() } }) { Text("再確認") }
                }
            }
        },
        confirmButton = {
            val amount = amountText.toIntOrNull()?.takeIf { it > 0 }
            val card = cards.firstOrNull { it.id == selectedCard && it.eligible }
            if (setupReady && receipt == null && client != null) {
                TextButton(
                    enabled = !busy && amount != null && card != null,
                    modifier = Modifier.testTag("linkTestCreate"),
                    onClick = {
                        if (amount != null && card != null) createRequest(amount, card.id, draftId ?: UUID.randomUUID().toString())
                    },
                ) { Text(if (draftId == null) "テスト要求を作成" else "同じ要求を再確認") }
            } else {
                TextButton(onClick = ::close) { Text("閉じる") }
            }
        },
        dismissButton = if (setupReady && receipt == null) {
            { TextButton(onClick = ::close) { Text("閉じる") } }
        } else null,
    )
}
