package io.github.ninbyo02.lami.ui.screens.home

import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OpenInBrowser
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
import io.github.ninbyo02.lami.util.HtmlCodeDownload
import io.github.ninbyo02.lami.util.HtmlBrowserPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HtmlCodeDownloadActions(code: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember(code) { mutableStateOf(false) }
    var savedUri by remember(code) { mutableStateOf<Uri?>(null) }
    var status by remember(code) { mutableStateOf<String?>(null) }
    var showSensorDiagnostics by remember { mutableStateOf(false) }
    var openingPlayer by remember { mutableStateOf(false) }

    if (showSensorDiagnostics) HtmlSensorDiagnosticsDialog { showSensorDiagnostics = false }

    Column {
        TextButton(
            enabled = !saving,
            modifier = Modifier.testTag("downloadHtmlCode"),
            onClick = {
                saving = true
                status = null
                scope.launch {
                    try {
                        savedUri = withContext(Dispatchers.IO) {
                            HtmlCodeDownload.save(context.contentResolver, code)
                        }
                        status = "ダウンロード → LAMI にHTMLを保存しました。"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w("HtmlCodeDownload", "Unable to save HTML", failure)
                        status = "HTMLの保存に失敗しました。もう一度お試しください。"
                    } finally {
                        saving = false
                    }
                }
            },
        ) {
            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (saving) "保存中…" else "ダウンロード")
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
        TextButton(onClick = { showSensorDiagnostics = true }, modifier = Modifier.testTag("htmlSensorDiagnostics")) {
            Text("センサー診断")
        }
    }
}
