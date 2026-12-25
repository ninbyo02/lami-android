package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import io.github.ninbyo02.lami.memory.IntentMemoryDraft
import io.github.ninbyo02.lami.memory.IntentWorkingContext
import io.github.ninbyo02.lami.memory.MemoryChange

internal data class PendingIntentDraft(
    val turn: IntentWorkingContext.Turn, val draft: IntentMemoryDraft, val createdAt: Long,
)

internal fun PendingIntentDraft.validAt(now: Long) = now >= createdAt && now - createdAt <= 60_000L

internal fun intentMemoryChangeMessage(result: MemoryChange): String = when (result) {
    MemoryChange.SAVED -> "個人記憶を更新しました。"
    MemoryChange.CONFLICT -> "同じ表現の記憶があります。記憶設定から編集してください。"
    MemoryChange.STALE -> "依頼、登録機器、または記憶が変わりました。もう一度確認してください。"
    MemoryChange.UNAVAILABLE -> "個人記憶を読み書きできません。"
    MemoryChange.INVALID -> "個人記憶の表現または上限を確認してください。"
}

@Composable
internal fun IntentMemoryConversationDialog(draft: IntentMemoryDraft, busy: Boolean,
    onConfirm: () -> Unit, onCancel: () -> Unit) {
    val (title, detail, label) = when (draft) {
        is IntentMemoryDraft.Save -> Triple("個人記憶を保存しますか？",
            "「${draft.candidate.expression}」→「${draft.candidate.target.command}」\n端末内の記憶候補として90日間保存します。機器操作や権限付与はしません。",
            "承認して保存")
        is IntentMemoryDraft.Forget -> Triple("個人記憶を忘却しますか？",
            "「${draft.record.candidate.expression}」→「${draft.record.candidate.target.command}」\nこの記憶だけを削除します。機器登録・他の記憶・履歴には影響しません。",
            "忘却")
        IntentMemoryDraft.Rejected -> return
    }
    AlertDialog(onDismissRequest = { if (!busy) onCancel() }, title = { Text(title) },
        text = { Text(detail) },
        confirmButton = { TextButton(enabled = !busy, onClick = onConfirm) { Text(label) } },
        dismissButton = { TextButton(enabled = !busy, onClick = onCancel) { Text("取消") } })
}
