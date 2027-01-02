package io.github.ninbyo02.lami.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.memory.*
import kotlinx.coroutines.launch

/** Deliberate manual Personal notes only. No chat/agent/model integration. */
@Composable
internal fun GeneralMemorySettings(enabled: Boolean) {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { AndroidMemoryManager.get(context) }
    val scope = rememberCoroutineScope()
    val profile = INTENT_MEMORY_LOCAL_PROFILE
    var open by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf<GeneralMemoryState?>(null) }
    var busy by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<GeneralMemoryRecord?>(null) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<GeneralMemoryDraft?>(null) }
    var removal by remember { mutableStateOf<GeneralMemoryRecord?>(null) }
    var archiving by remember { mutableStateOf<GeneralMemoryRecord?>(null) }
    var all by remember { mutableStateOf(false) }

    fun refresh(search: Boolean = false) {
        busy = true; state = null
        val input = query
        scope.launch {
            state = if (search && input.isNotBlank()) manager.searchGeneral(profile, input) else manager.listGeneral(profile)
            busy = false
        }
    }

    fun mutate(block: suspend () -> MemoryChange) {
        busy = true; state = null
        scope.launch {
            feedback = when (block()) {
                MemoryChange.SAVED -> "記憶を更新しました。"
                MemoryChange.STALE, MemoryChange.CONFLICT -> "記憶が変更されました。確認し直してください。"
                MemoryChange.INVALID -> "入力、期限または件数上限を確認してください。"
                MemoryChange.UNAVAILABLE -> "記憶を更新できませんでした。"
            }
            query = ""
            state = manager.listGeneral(profile)
            busy = false
        }
    }

    fun begin(record: GeneralMemoryRecord?) {
        selected = record; title = record?.title.orEmpty(); content = record?.content.orEmpty()
        editing = true; feedback = ""
    }

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("一般記憶（Memory Manager・試験版）")
            Text("本人が確認したメモを端末内で管理・検索します。会話への自動追加や操作の許可には使いません。")
            TextButton(enabled = enabled && !busy, onClick = { open = true; query = ""; feedback = ""; refresh() }) {
                Text("一般記憶を管理")
            }
        }
    }
    if (open && !editing && preview == null && removal == null && archiving == null && !all) {
        AlertDialog(onDismissRequest = { if (!busy) { open = false; state = null; query = "" } },
            title = { Text("一般記憶（Personal / Growing）") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(value = query, onValueChange = { query = it.take(80) },
                        enabled = !busy, label = { Text("記憶を検索") })
                    TextButton(enabled = !busy && enabled, onClick = { refresh(search = true) }) { Text("検索") }
                    TextButton(enabled = !busy && enabled, onClick = { query = ""; refresh() }) { Text("全件表示") }
                    when (val current = state) {
                        null -> Text("読み込み中")
                        GeneralMemoryState.Unavailable -> Text("記憶を読み込めません。")
                        is GeneralMemoryState.Ready -> {
                            if (current.records.isEmpty()) Text("該当する記憶はありません。")
                            current.records.forEach { record ->
                                Text(record.title)
                                Text(record.content)
                                Text(if (record.lifecycle == GeneralMemoryLifecycle.ARCHIVED) "保管済み・検索対象外"
                                    else if (record.usable(System.currentTimeMillis())) "本人確認済み・有効（確認から90日）"
                                    else "要再確認・検索対象外")
                                TextButton(enabled = enabled && !busy, onClick = { begin(record) }) { Text("編集・再確認") }
                                if (record.lifecycle == GeneralMemoryLifecycle.ACTIVE)
                                    TextButton(enabled = enabled && !busy, onClick = { archiving = record }) { Text("保管（検索から除外）") }
                                TextButton(enabled = enabled && !busy, onClick = { removal = record }) { Text("忘却") }
                            }
                            TextButton(enabled = enabled && !busy, onClick = { begin(null) }) { Text("メモを登録") }
                        }
                    }
                    TextButton(enabled = enabled && !busy, onClick = { all = true }) { Text("一般記憶をすべて忘却") }
                    if (feedback.isNotBlank()) Text(feedback)
                }
            },
            confirmButton = { TextButton(enabled = !busy, onClick = { open = false; state = null; query = "" }) { Text("閉じる") } })
    }

    if (editing) AlertDialog(onDismissRequest = { editing = false }, title = { Text("記憶候補") },
        text = {
            Column {
                OutlinedTextField(value = title, onValueChange = { title = it.take(80) }, label = { Text("タイトル") })
                OutlinedTextField(value = content, onValueChange = { content = it.take(900) }, label = { Text("メモ") })
                Text("秘密・認証情報・機微情報は登録しないでください。操作指示や安全ルールとしては使われません。")
                if (feedback.isNotBlank()) Text(feedback)
            }
        }, confirmButton = {
            TextButton(enabled = enabled && !busy, onClick = {
                val draft = generalMemoryDraft(title, content)
                if (draft == null) feedback = "入力の長さと内容を確認してください。認証情報は登録できません。"
                else { preview = draft; editing = false }
            }) { Text("内容を確認") }
        }, dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } })

    preview?.let { draft ->
        AlertDialog(onDismissRequest = { preview = null }, title = { Text("この一般記憶を承認しますか？") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(draft.title); Text(draft.content)
                Text("本人確認済みとして端末内に保存し、90日間検索対象にします。モデルには送信しません。")
            } },
            confirmButton = { TextButton(enabled = enabled && !busy, onClick = {
                val expected = selected
                preview = null; selected = null; title = ""; content = ""
                mutate { manager.approveGeneral(draft, profile, expected) }
            }) { Text("承認して保存") } },
            dismissButton = { TextButton(onClick = { preview = null; editing = true }) { Text("戻る") } })
    }
    removal?.let { record ->
        AlertDialog(onDismissRequest = { removal = null }, title = { Text("この記憶を忘却しますか？") },
            text = { Text("「" + record.title + "」を一般記憶から削除します。") },
            confirmButton = { TextButton(enabled = enabled && !busy, onClick = {
                removal = null; mutate { manager.forgetGeneral(record, profile) }
            }) { Text("忘却") } },
            dismissButton = { TextButton(onClick = { removal = null }) { Text("取消") } })
    }
    archiving?.let { record ->
        AlertDialog(onDismissRequest = { archiving = null }, title = { Text("この記憶を保管しますか？") },
            text = { Text("検索から除外します。編集・再確認で再び有効にできます。") },
            confirmButton = { TextButton(enabled = enabled && !busy, onClick = {
                archiving = null; mutate { manager.archiveGeneral(record, profile) }
            }) { Text("保管") } },
            dismissButton = { TextButton(onClick = { archiving = null }) { Text("取消") } })
    }
    if (all) AlertDialog(onDismissRequest = { all = false }, title = { Text("一般記憶をすべて忘却しますか？") },
        text = { Text("この一般記憶だけを削除します。呼び方・音声訂正、チャット、機器登録、タスクには影響しません。") },
        confirmButton = { TextButton(enabled = enabled && !busy, onClick = {
            all = false; mutate { manager.forgetAllGeneral(profile) }
        }) { Text("すべて忘却") } },
        dismissButton = { TextButton(onClick = { all = false }) { Text("取消") } })
}
