package io.github.ninbyo02.lami.ui.screens.home

import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import io.github.ninbyo02.lami.util.HtmlBrowserPlayer
import io.github.ninbyo02.lami.util.HtmlCodeDownload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class HtmlFileAction { DOWNLOAD, SHARE }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HtmlCodeDownloadActions(code: String, fileName: String?, codexFile: CodexHtmlFile? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var fileAction by remember(code, fileName) { mutableStateOf<HtmlFileAction?>(null) }
    var savedUri by remember(code, fileName) { mutableStateOf<Uri?>(null) }
    var sharedZipUri by remember(code, fileName) { mutableStateOf<Uri?>(null) }
    var status by remember(code, fileName) { mutableStateOf<String?>(null) }
    var showSensorDiagnostics by remember { mutableStateOf(false) }
    var openingPlayer by remember { mutableStateOf(false) }
    var showPlayerOptions by remember(code, fileName) { mutableStateOf(false) }
    var showHistory by remember(codexFile) { mutableStateOf(false) }

    fun exportHtml(action: HtmlFileAction) {
        if (fileAction != null) return
        fileAction = action
        status = null
        val sharing = action == HtmlFileAction.SHARE
        val existingUri = if (sharing) sharedZipUri else savedUri
        scope.launch {
            try {
                val latest = codexFile?.takeUnless { sharing }?.let {
                    it.client.source(it.bridgeUrl, it.artifact)
                }
                val uri = withContext(Dispatchers.IO) {
                    val resolver = context.contentResolver
                    if (latest != null) {
                        return@withContext HtmlCodeDownload.saveVersioned(
                            context,
                            codexFile.artifact.id,
                            latest.version,
                            latest.source,
                            codexFile.artifact.fileName,
                        )
                    }
                    val reusableUri = existingUri?.takeIf {
                        runCatching { resolver.openFileDescriptor(it, "r")?.use { true } }.getOrNull() == true
                    }
                    reusableUri ?: if (sharing) {
                        HtmlCodeDownload.saveShareArchive(resolver, code, fileName)
                    } else {
                        HtmlCodeDownload.save(resolver, code, fileName)
                    }
                }
                if (sharing) {
                    sharedZipUri = uri
                    context.startActivity(Intent.createChooser(HtmlCodeDownload.shareIntent(uri), "ZIPファイルを共有"))
                    status = "受け取ったZIPを展開し、HTMLをブラウザで開いてください。"
                } else {
                    savedUri = uri
                    status = latest?.let { "ダウンロード → LAMI に v${it.version} を保存しました。" }
                        ?: "ダウンロード → LAMI にHTMLを保存しました。"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("HtmlCodeDownload", "Unable to export HTML for $action", failure)
                status = if (!sharing && codexFile != null && failure is java.io.IOException) {
                    failure.message ?: "HTMLの保存に失敗しました。もう一度お試しください。"
                } else if (sharing) {
                    "ZIPの共有に失敗しました。もう一度お試しください。"
                } else {
                    "HTMLの保存に失敗しました。もう一度お試しください。"
                }
            } finally {
                fileAction = null
            }
        }
    }

    if (showSensorDiagnostics) HtmlSensorDiagnosticsDialog { showSensorDiagnostics = false }
    if (showHistory && codexFile != null) {
        CodexHtmlHistoryDialog(codexFile, onDismiss = { showHistory = false })
    }
    if (showPlayerOptions) {
        HtmlBrowserRunDialog(onDismiss = { showPlayerOptions = false }, onRun = { allowMotionSensors ->
            showPlayerOptions = false
            openingPlayer = true
            status = null
            scope.launch {
                try {
                    val url = HtmlBrowserPlayer.prepare(context, code, allowMotionSensors)
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, url), "実行するブラウザを選択"))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    Log.w("HtmlCodeDownload", "Unable to open the local HTML player", failure)
                    status = "ブラウザでの実行を開始できませんでした。もう一度お試しください。"
                } finally { openingPlayer = false }
            }
        })
    }

    Column {
        FlowRow {
            TextButton(
                enabled = fileAction == null,
                modifier = Modifier.testTag("downloadHtmlCode"),
                onClick = { exportHtml(HtmlFileAction.DOWNLOAD) },
            ) {
                Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(when {
                    fileAction == HtmlFileAction.DOWNLOAD -> "保存中…"
                    codexFile != null -> "最新版をダウンロード"
                    else -> "ダウンロード"
                })
            }
            if (codexFile != null) {
                TextButton(
                    modifier = Modifier.testTag("codexHtmlHistory"),
                    onClick = { showHistory = true },
                ) { Text("履歴") }
            }
            TextButton(
                enabled = fileAction == null,
                modifier = Modifier.testTag("shareHtmlCode"),
                onClick = { exportHtml(HtmlFileAction.SHARE) },
            ) {
                Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (fileAction == HtmlFileAction.SHARE) "準備中…" else "共有（ZIP）")
            }
        }
        status?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, modifier = Modifier.testTag("htmlDownloadStatus"))
        }
        savedUri?.let { uri ->
            TextButton(
                modifier = Modifier.testTag("openDownloadedHtml"),
                onClick = {
                    try {
                        context.startActivity(Intent.createChooser(HtmlCodeDownload.openIntent(uri), "HTMLを開くアプリを選択"))
                    } catch (failure: Exception) {
                        Log.w("HtmlCodeDownload", "Unable to open HTML", failure)
                        status = "ファイルアプリの「ダウンロード → LAMI」からHTMLをブラウザで開いてください。"
                    }
                },
            ) {
                Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("保存ファイルを開く")
            }
        }
        TextButton(
            enabled = !openingPlayer,
            modifier = Modifier.testTag("openHtmlBrowserPlayer"),
            onClick = { showPlayerOptions = true },
        ) { Text(if (openingPlayer) "起動中…" else "ブラウザで実行") }
        TextButton(onClick = { showSensorDiagnostics = true }, modifier = Modifier.testTag("htmlSensorDiagnostics")) {
            Text("センサー診断")
        }
    }
}
