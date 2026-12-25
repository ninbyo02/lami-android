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
import io.github.ninbyo02.lami.memory.*
import io.github.ninbyo02.lami.ui.screens.home.intentMemoryRevision
import kotlinx.coroutines.launch

/** Explicit, local user review rather than automatic learning or a new Laya-owned store. */
@Composable
internal fun IntentMemorySettings(enabled: Boolean) {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { AndroidMemoryManager.get(context) }
    val state by manager.state.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(manager) { manager.load() }
    var editing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<IntentMemoryRecord?>(null) }
    var kind by remember { mutableStateOf(IntentMemoryKind.PC_ALIAS) }
    var target by remember { mutableStateOf(IntentMemoryTarget.PC_WAKE) }
    var expression by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<IntentMemoryCandidate?>(null) }
    var removing by remember { mutableStateOf<IntentMemoryRecord?>(null) }
    var busy by remember { mutableStateOf(false) }
    var forgetAll by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf("") }

    fun begin(record: IntentMemoryRecord?) {
        selected = record
        kind = record?.candidate?.kind ?: IntentMemoryKind.PC_ALIAS
        target = record?.candidate?.target ?: IntentMemoryTarget.PC_WAKE
        expression = record?.candidate?.expression.orEmpty()
        feedback = ""
        editing = true
    }
    fun message(change: MemoryChange): String = when (change) {
        MemoryChange.SAVED -> "記憶を更新しました。"
        MemoryChange.CONFLICT -> "同じ表現の記憶があります。既存の記憶を編集または忘却してください。"
        MemoryChange.STALE -> "登録機器または記憶が変わりました。確認し直してください。"
        MemoryChange.UNAVAILABLE -> "記憶を読み書きできません。操作はしていません。"
        MemoryChange.INVALID -> "表現、対象または記憶数の上限を確認してください。"
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("Laya 個人記憶（Memory Manager）")
            Text("端末内のみに保存します。登録した呼び方や確定音声の誤変換は確認候補に使い、機器操作の許可には使いません。保存から90日で再確認が必要です。")
            when (val current = state) {
                IntentMemoryState.Loading -> Text("記憶を読み込み中")
                IntentMemoryState.Unavailable -> Text("記憶を読み込めません。個人記憶による補正は利用できません。")
                is IntentMemoryState.Ready -> {
                    current.records.forEach { record ->
                        val stale = System.currentTimeMillis() !in record.createdAt until record.expiresAt ||
                            intentMemoryRevision(context, record.candidate.target) != record.candidate.targetRevision
                        Text(record.candidate.expression + " → " + record.candidate.target.command)
                        Text(if (stale) "要再確認・利用不可" else "本人確認済み・Personal / Growing")
                        TextButton(enabled = enabled && !busy, onClick = { begin(record) }) { Text("編集・再確認") }
                        TextButton(enabled = enabled && !busy, onClick = { removing = record }) { Text("忘却") }
                    }
                    TextButton(enabled = enabled && !busy && current.records.size < INTENT_MEMORY_MAX,
                        onClick = { begin(null) }) { Text("呼び方・誤変換を登録") }
                }
            }
            if (state == IntentMemoryState.Unavailable || (state as? IntentMemoryState.Ready)?.records?.isNotEmpty() == true) {
                TextButton(enabled = enabled && !busy, onClick = { forgetAll = true }) { Text("Layaの個人記憶をすべて忘却") }
            }
            if (feedback.isNotBlank()) Text(feedback)
        }
    }
    if (forgetAll) AlertDialog(onDismissRequest = { if (!busy) forgetAll = false },
        title = { Text("Layaの個人記憶をすべて忘却しますか？") },
        text = { Text("この機能で保存した呼び方と音声訂正をすべて削除します。会話履歴、機器登録、他の設定には影響しません。") },
        confirmButton = { TextButton(enabled = enabled && !busy, onClick = {
            busy = true
            scope.launch {
                feedback = message(manager.forgetAll(INTENT_MEMORY_LOCAL_PROFILE))
                busy = false; forgetAll = false
            }
        }) { Text("すべて忘却") } },
        dismissButton = { TextButton(enabled = !busy, onClick = { forgetAll = false }) { Text("取消") } })
    if (editing) AlertDialog(onDismissRequest = { editing = false }, title = { Text("記憶候補") },
        text = {
            Column {
                TextButton(onClick = { kind = IntentMemoryKind.PC_ALIAS; target = IntentMemoryTarget.PC_WAKE }) {
                    Text(if (kind == IntentMemoryKind.PC_ALIAS) "● PCの呼び方" else "PCの呼び方")
                }
                TextButton(onClick = { kind = IntentMemoryKind.VOICE_CORRECTION }) {
                    Text(if (kind == IntentMemoryKind.VOICE_CORRECTION) "● 確定音声の誤変換" else "確定音声の誤変換")
                }
                if (kind == IntentMemoryKind.VOICE_CORRECTION) IntentMemoryTarget.entries.forEach { choice ->
                    TextButton(onClick = { target = choice }) { Text((if (choice == target) "● " else "") + choice.command) }
                }
                OutlinedTextField(value = expression, onValueChange = { expression = it.take(100) },
                    label = { Text(if (kind == IntentMemoryKind.PC_ALIAS) "呼び方（例：メイン機）" else "誤認識した確定指示（全文）") })
                Text("認証情報・個人情報を入力しないでください。")
                if (feedback.isNotBlank()) Text(feedback)
            }
        }, confirmButton = {
            TextButton(onClick = {
                val revision = intentMemoryRevision(context, target)
                val candidate = revision?.let { intentCandidate(kind, expression, target, it) }
                if (candidate == null) feedback = "対応する機器の登録、短い表現と明示操作を確認してください。"
                else { preview = candidate; editing = false }
            }) { Text("内容を確認") }
        }, dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } })
    preview?.let { candidate ->
        AlertDialog(onDismissRequest = { if (!busy) preview = null }, title = { Text("この記憶を承認しますか？") },
            text = { Text("「${candidate.expression}」を「${candidate.target.command}」の候補として端末内の記憶に保存します。操作は実行せず、権限も追加しません。") },
            confirmButton = { TextButton(enabled = enabled && !busy, onClick = {
                val expected = selected
                busy = true
                scope.launch {
                    val result = manager.approve(candidate, INTENT_MEMORY_LOCAL_PROFILE, expected) {
                        intentMemoryRevision(context, candidate.target) == candidate.targetRevision
                    }
                    feedback = message(result); busy = false; preview = null
                }
            }) { Text("承認して保存") } },
            dismissButton = { TextButton(enabled = !busy, onClick = { preview = null; editing = true }) { Text("戻る") } })
    }
    removing?.let { record ->
        AlertDialog(onDismissRequest = { if (!busy) removing = null }, title = { Text("この記憶を忘却しますか？") },
            text = { Text("「${record.candidate.expression}」を削除し、以後の候補検索から除外します。機器登録は変更しません。") },
            confirmButton = { TextButton(enabled = enabled && !busy, onClick = {
                busy = true
                scope.launch {
                    feedback = message(manager.forget(record, INTENT_MEMORY_LOCAL_PROFILE))
                    busy = false; removing = null
                }
            }) { Text("忘却") } },
            dismissButton = { TextButton(enabled = !busy, onClick = { removing = null }) { Text("取消") } })
    }
}
