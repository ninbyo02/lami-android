package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.ui.screens.home.PcWakeStore
import io.github.ninbyo02.lami.ui.screens.home.normalizePcMac
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Separate from inference server profiles: the user explicitly authorizes a single LAN wake target. */
@Composable
internal fun PcWakeSettings(enabled: Boolean) {
    val context = LocalContext.current
    val store = remember(context) { PcWakeStore(context) }
    val scope = rememberCoroutineScope()
    var registration by remember(store) { mutableStateOf(store.read()) }
    var editing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var mac by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("PC起動（Wake-on-LAN）")
            Text(registration?.let { "登録先：${it.name}（チャットから起動許可）" } ?: "未登録・起動不可")
            Text("Wi-Fiの同一LANで起動信号を送信します。PC側のWake-on-LAN設定が必要です。起動成功は確認できません。")
            TextButton(enabled = enabled && !busy, onClick = {
                name = registration?.name.orEmpty(); mac = registration?.mac.orEmpty(); error = ""; editing = true
            }) { Text("対象PCを登録・変更") }
            if (registration != null) TextButton(enabled = enabled && !busy, onClick = {
                busy = true
                scope.launch {
                    val cleared = withContext(Dispatchers.IO) { store.clear() }
                    registration = store.read()
                    if (!cleared) error = "登録解除に失敗しました。"
                    busy = false
                }
            }) { Text("登録解除・起動許可を取り消す") }
            if (error.isNotBlank() && !editing) Text(error)
        }
    }
    if (editing) AlertDialog(
        onDismissRequest = { if (!busy) editing = false },
        title = { Text("PC起動の登録") },
        text = {
            Column {
                Text("登録すると「PCを起動して」などの明示指示で、このPCに起動信号を送信できます。1台のみ登録可能です。")
                OutlinedTextField(name, { name = it.take(48) }, label = { Text("PC表示名") }, singleLine = true, enabled = !busy)
                OutlinedTextField(mac, { mac = it.take(32) }, label = { Text("有線LANのMACアドレス") }, singleLine = true, enabled = !busy)
                if (error.isNotBlank()) Text(error)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && name.isNotBlank() && normalizePcMac(mac) != null, onClick = {
                busy = true; error = ""
                scope.launch {
                    val saved = withContext(Dispatchers.IO) { store.register(name, mac) }
                    registration = store.read()
                    busy = false
                    if (saved) editing = false else error = "登録できませんでした。入力を確認してください。"
                }
            }) { Text("登録して起動を許可") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { editing = false }) { Text("キャンセル") } },
    )
}
