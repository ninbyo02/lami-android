package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.ninbyo02.lami.game.GameAgentTools
import io.github.ninbyo02.lami.util.HtmlBrowserPlayer
import kotlinx.coroutines.delay

/** Explicit developer/user verification console; auto-play/model routing is not enabled here. */
@Composable
internal fun GameControlDialog(onDismiss: () -> Unit) {
    val api = remember { HtmlBrowserPlayer.activeGame() }
    val tools = remember(api) { api?.let(::GameAgentTools) }
    var capabilities by remember { mutableStateOf(JsonArray()) }
    var observation by remember { mutableStateOf(JsonObject()) }
    var action by remember { mutableStateOf("") }
    var arguments by remember { mutableStateOf("{}") }
    var actionId by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(api, actionId) {
        while (api != null) {
            capabilities = api.getCapabilities()
            observation = api.observe()
            status = actionId?.let { api.getActionStatus(it)?.toString() }.orEmpty()
            delay(500)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("LAMI Game API") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Text(if (observation.get("connected")?.asBoolean == true) "接続中" else "ゲームの接続を待っています")
                Text("状態: ${observation.toString().take(1500)}")
                for (item in capabilities) {
                    val spec = item.asJsonObject
                    val name = spec.get("name").asString
                    TextButton(onClick = { action = name }) { Text(name + " — " + spec.get("description").asString) }
                }
                OutlinedTextField(value = action, onValueChange = { action = it }, label = { Text("操作名") }, singleLine = true)
                OutlinedTextField(value = arguments, onValueChange = { arguments = it }, label = { Text("引数 (JSON)") })
                TextButton(enabled = tools != null && action.isNotBlank(), onClick = {
                    failure = null
                    runCatching {
                        actionId = tools?.invoke("execute", JsonObject().apply {
                            addProperty("action", action)
                            add("arguments", JsonParser.parseString(arguments).asJsonObject)
                        }) as? String
                    }.onFailure { failure = it.message ?: "操作できませんでした" }
                }) { Text("操作を実行") }
                TextButton(enabled = actionId != null, onClick = { actionId?.let { api?.cancel(it) } }) { Text("行動をキャンセル") }
                if (status.isNotEmpty()) Text(status.take(1500))
                failure?.let { Text(it) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
        dismissButton = { TextButton(onClick = { HtmlBrowserPlayer.stopGame(); onDismiss() }) { Text("ゲームAPIを停止") } },
    )
}
