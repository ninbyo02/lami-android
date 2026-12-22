package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.ninbyo02.lami.game.GameAgentTools
import io.github.ninbyo02.lami.game.RemoteGameApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Manual verification only. A lost UI lease disconnects the remote player. */
@Composable
internal fun RemoteGameGatewayButton() {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text("ゲーム Gateway（試験）") }
    if (open) RemoteGameGatewayDialog { open = false }
}

@Composable
private fun RemoteGameGatewayDialog(onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var endpoint by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var api by remember { mutableStateOf<RemoteGameApi?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var capabilities by remember { mutableStateOf(JsonArray()) }
    var observation by remember { mutableStateOf(JsonObject()) }
    var action by remember { mutableStateOf("") }
    var args by remember { mutableStateOf("{}") }
    var actionId by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }

    fun runOperation(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        failure = null
        scope.launch {
            try { block() } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failure = "通信または操作に失敗しました。自動再試行しません。" }
            finally { busy = false }
        }
    }
    fun disconnect() = runOperation {
        val current = api
        api = null
        try { withContext(Dispatchers.IO) { current?.close() } }
        finally { token = ""; onDismiss() }
    }

    LaunchedEffect(api, actionId) {
        val current = api ?: return@LaunchedEffect
        try {
            while (true) {
                val id = actionId
                val snapshot = withContext(Dispatchers.IO) {
                    Triple(current.getCapabilities(), current.observe(), id?.let { current.getActionStatus(it) })
                }
                capabilities = snapshot.first
                observation = snapshot.second
                status = snapshot.third?.toString().orEmpty()
                delay(1000)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failure = "接続が途切れました。操作の結果は不明です。" }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) disconnect() },
        title = { Text("LAMI Game Gateway") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                if (api == null) {
                    Text("HTTPSで接続してください。HTTPは開発用ループバックのみ使用できます。")
                    OutlinedTextField(endpoint, { endpoint = it }, label = { Text("Gateway URL") }, singleLine = true, enabled = !busy)
                    OutlinedTextField(token, { token = it }, label = { Text("接続キー") }, singleLine = true,
                        enabled = !busy, visualTransformation = PasswordVisualTransformation())
                    TextButton(enabled = !busy && endpoint.isNotBlank() && token.isNotBlank(), onClick = {
                        runOperation {
                            val url = endpoint
                            val key = token
                            api = withContext(Dispatchers.IO) { RemoteGameApi.connect(url, key) }
                            token = ""
                        }
                    }) { Text("接続") }
                } else {
                    Text("状態: ${observation.toString().take(1500)}")
                    capabilities.forEach {
                        val spec = it.asJsonObject
                        TextButton(onClick = { action = spec.get("name").asString }) {
                            Text(spec.get("name").asString + " — " + spec.get("description").asString)
                        }
                    }
                    OutlinedTextField(action, { action = it }, label = { Text("操作名") })
                    OutlinedTextField(args, { args = it }, label = { Text("引数 (JSON)") })
                    TextButton(enabled = !busy && action.isNotBlank(), onClick = {
                        runOperation {
                            val current = api ?: return@runOperation
                            val name = action
                            val parameters = JsonParser.parseString(args).asJsonObject
                            actionId = withContext(Dispatchers.IO) {
                                GameAgentTools(current).invoke("execute", JsonObject().apply {
                                    addProperty("action", name); add("arguments", parameters)
                                }) as String
                            }
                        }
                    }) { Text("操作を実行") }
                    TextButton(enabled = !busy && actionId != null, onClick = {
                        runOperation {
                            val id = actionId ?: return@runOperation
                            val current = api ?: return@runOperation
                            withContext(Dispatchers.IO) { current.cancel(id) }
                        }
                    }) { Text("操作を中断") }
                    if (status.isNotEmpty()) Text(status.take(1500))
                }
                failure?.let { Text(it) }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = ::disconnect) { Text("切断して閉じる") } },
    )
}
