package io.github.ninbyo02.lami.ui.screens.home

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.codex.CodexHtmlFile
import io.github.ninbyo02.lami.codex.CodexHtmlVersion
import io.github.ninbyo02.lami.util.HtmlBrowserPlayer
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun CodexHtmlHistoryDialog(file: CodexHtmlFile, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dates = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    var versions by remember(file) { mutableStateOf(emptyList<CodexHtmlVersion>()) }
    var busy by remember(file) { mutableStateOf(true) }
    var error by remember(file) { mutableStateOf<String?>(null) }
    var status by remember(file) { mutableStateOf<String?>(null) }
    var restoreVersion by remember(file) { mutableStateOf<Long?>(null) }
    var playVersion by remember(file) { mutableStateOf<Long?>(null) }

    suspend fun perform(action: suspend () -> Unit) {
        busy = true
        error = null
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = (failure as? IOException)?.message ?: "HTML履歴を操作できませんでした。"
        } finally {
            busy = false
        }
    }

    suspend fun loadHistory() {
        versions = file.client.history(file.bridgeUrl, file.artifact)
    }

    LaunchedEffect(file) { perform { loadHistory() } }
    val latest = versions.firstOrNull()?.number
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${file.artifact.fileName} の履歴") },
        text = {
            Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (busy) Text("PCに接続中…")
                status?.let { Text(it, modifier = Modifier.testTag("codexHtmlRestoreStatus")) }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                    TextButton(enabled = !busy, onClick = { scope.launch { perform { loadHistory() } } }) {
                        Text("履歴を再読み込み")
                    }
                }
                versions.forEach { version ->
                    Text(
                        "v${version.number}" + if (version.number == latest) " · 最新版" else "",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(dates.format(Date(version.createdAt)), style = MaterialTheme.typography.bodySmall)
                    version.restoredFrom?.let {
                        Text("v$it から復元", style = MaterialTheme.typography.bodySmall)
                    }
                    Row {
                        TextButton(enabled = !busy, onClick = { playVersion = version.number }) { Text("ブラウザで開く") }
                        TextButton(
                            enabled = !busy,
                            modifier = Modifier.testTag("restoreCodexHtmlVersion${version.number}"),
                            onClick = { restoreVersion = version.number },
                        ) { Text("この版に戻す") }
                    }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
    playVersion?.let { version ->
        HtmlBrowserRunDialog(onDismiss = { playVersion = null }, onRun = { allowMotionSensors ->
            playVersion = null
            scope.launch {
                perform {
                    val source = file.client.source(file.bridgeUrl, file.artifact, version)
                    val uri = HtmlBrowserPlayer.prepare(context, source.source, allowMotionSensors)
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, uri), "実行するブラウザを選択"))
                }
            }
        })
    }
    val selected = restoreVersion
    if (selected != null && latest != null) {
        AlertDialog(
            onDismissRequest = { restoreVersion = null },
            title = { Text("v$selected に戻しますか？") },
            text = { Text("PC上の ${file.artifact.fileName} を選んだ版の内容で更新します。") },
            confirmButton = {
                TextButton(modifier = Modifier.testTag("confirmCodexHtmlRestore"), onClick = {
                    restoreVersion = null
                    scope.launch {
                        perform {
                            val restored = file.client.restore(file.bridgeUrl, file.artifact, selected, latest)
                            status = "PC上のファイルを v$restored として復元しました。"
                            loadHistory()
                        }
                    }
                }) { Text("復元する") }
            },
            dismissButton = { TextButton(onClick = { restoreVersion = null }) { Text("キャンセル") } },
        )
    }
}
