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
    var showHistory by remember(codexFile) { mutableStateOf(false) }
    var showGameControls by remember { mutableStateOf(false) }
    var gameLaunched by remember { mutableStateOf(false) }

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

    if (showGameControls) GameControlDialog { showGameControls = false; gameLaunched = HtmlBrowserPlayer.activeGame() != null }
    if (showSensorDiagnostics) HtmlSensorDiagnosticsDialog { showSensorDiagnostics = false }
    if (showHistory && codexFile != null) {
        CodexHtmlHistoryDialog(codexFile, onDismiss = { showHistory = false })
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
        TextButton(enabled = !openingPlayer, modifier = Modifier.testTag("openHtmlSensorPlayer"), onClick = {
            openingPlayer = true
            status = null
            scope.launch {
                try {
                    val url = HtmlBrowserPlayer.prepare(context, code)
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, url), "実行するブラウザを選択"))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    Log.w("HtmlCodeDownload", "Unable to open the local HTML player", failure)
                    status = "ブラウザでの実行を開始できませんでした。もう一度お試しください。"
                } finally { openingPlayer = false }
            }
        }) { Text(if (openingPlayer) "起動中…" else "ブラウザで実行（センサー対応）") }
        if ("lami-game.js" in code) {
            TextButton(enabled = !openingPlayer, modifier = Modifier.testTag("openHtmlGameApi"), onClick = {
                openingPlayer = true
                status = null
                scope.launch {
                    try {
                        val url = HtmlBrowserPlayer.prepare(context, code, gameEnabled = true)
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, url), "ゲームを実行するブラウザを選択"))
                        gameLaunched = true
                        status = "ゲーム内で接続後、LAMIのゲーム操作を開いてください。"
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        HtmlBrowserPlayer.stopGame()
                        Log.w("HtmlCodeDownload", "Unable to open game API", failure)
                        status = "ゲームAPIを起動できませんでした。"
                    } finally { openingPlayer = false }
                }
            }) { Text("LAMIゲームAPIで実行") }
            if (gameLaunched || HtmlBrowserPlayer.activeGame() != null) {
                TextButton(onClick = { showGameControls = true }, modifier = Modifier.testTag("htmlGameControls")) {
                    Text("ゲーム操作")
                }
            }
        }
        TextButton(enabled = !openingPlayer, onClick = {
            openingPlayer = true
            scope.launch {
                try {
                    val demo = withContext(Dispatchers.IO) {
                        context.assets.open("game/maze-demo.html").bufferedReader().use { it.readText() }
                    }
                    val url = HtmlBrowserPlayer.prepare(context, demo, gameEnabled = true)
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, url), "迷路ゲームを開く"))
                    gameLaunched = true
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { HtmlBrowserPlayer.stopGame(); status = "迷路の起動に失敗しました。" }
                finally { openingPlayer = false }
            }
        }) { Text("ゲームAPI検証（迷路）") }
        if ("lami-game.js" !in code && (gameLaunched || HtmlBrowserPlayer.activeGame() != null)) {
            TextButton(onClick = { showGameControls = true }) { Text("ゲーム操作") }
        }
        TextButton(onClick = { showSensorDiagnostics = true }, modifier = Modifier.testTag("htmlSensorDiagnostics")) {
            Text("センサー診断")
        }
    }
}
