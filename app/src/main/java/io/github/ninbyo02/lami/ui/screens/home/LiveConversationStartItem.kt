package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.clickable
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

internal const val LIVE_CONVERSATION_DRAINING = "前の処理を終了しています…"
internal const val LIVE_CONVERSATION_CLEANUP_FAILED = "前の処理の終了を確認できませんでした。LAMIの再起動が必要です。"

@Composable
internal fun LiveConversationStartItem(
    available: Boolean,
    ready: Boolean,
    cleanupFailed: Boolean,
    onStart: () -> Unit,
) {
    val hint = when {
        !available -> "会話に使うモデルを選択してください"
        cleanupFailed -> LIVE_CONVERSATION_CLEANUP_FAILED
        !ready -> "前の処理が終わると会話を開始できます。"
        else -> "音声のみで会話。カメラは声やボタンで切り替えられます"
    }
    ListItem(
        modifier = Modifier.testTag("chat-live-conversation-open")
            .clickable(enabled = available && ready && !cleanupFailed, onClick = onStart),
        headlineContent = { Text("ライブ会話を開始") },
        supportingContent = { Text(hint) },
    )
}
