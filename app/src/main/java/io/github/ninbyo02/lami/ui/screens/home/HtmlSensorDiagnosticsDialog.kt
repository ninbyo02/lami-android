package io.github.ninbyo02.lami.ui.screens.home

import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.util.HtmlBrowserPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
internal fun HtmlSensorDiagnosticsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val probe = remember(context) { AndroidTiltSensorProbe(context.applicationContext) }
    var reading by remember { mutableStateOf(TiltSensorReading(true)) }
    var timedOut by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    var launchError by remember { mutableStateOf<String?>(null) }
    var foreground by remember { mutableStateOf(false) }
    var now by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    DisposableEffect(owner, probe) {
        fun start() { foreground = true; timedOut = false; probe.start { reading = it } }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> start()
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> { foreground = false; probe.close() }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) start()
        onDispose { owner.lifecycle.removeObserver(observer); probe.close() }
    }
    LaunchedEffect(foreground) {
        while (foreground) { now = SystemClock.elapsedRealtime(); delay(500) }
    }
    LaunchedEffect(reading.count, timedOut) {
        if (reading.count == 0 && !timedOut) { delay(3_500); timedOut = true }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("センサー診断") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("スマホ本体", style = MaterialTheme.typography.titleSmall)
                Text(when {
                    reading.error != null -> reading.error!!
                    reading.count > 0 && now - reading.receivedAtMs > 2_500 -> "傾きデータが途切れています。"
                    reading.count > 0 -> "傾きデータを受信しています"
                    timedOut -> "データ未受信。端末のセンサー設定を確認してください。"
                    else -> "傾きデータを確認中…"
                }, modifier = Modifier.testTag("nativeTiltStatus"))
                if (reading.count > 0) {
                    Text(String.format(Locale.JAPAN, "左右 %.1f° ／ 前後 %.1f°\n受信 %d 件", reading.roll, reading.pitch, reading.count),
                        modifier = Modifier.testTag("nativeTiltValues"))
                }
                Text("ブラウザ", style = MaterialTheme.typography.titleSmall)
                Text("センサー対応の診断ページをいつものブラウザで開き、「測定を開始」を押すと、許可状態と実際の受信を確認できます。")
                Text("端末本体とブラウザの許可は別です。ブラウザ側で許可されるまで、ゲームは傾きONになりません。",
                    style = MaterialTheme.typography.bodySmall)
                launchError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !opening, modifier = Modifier.testTag("browserSensorDiagnostic"), onClick = {
                opening = true
                launchError = null
                scope.launch {
                    try {
                        val html = withContext(Dispatchers.IO) {
                            context.assets.open("html/sensor-diagnostic.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
                        }
                        val url = HtmlBrowserPlayer.prepare(context, html, allowMotionSensors = true)
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, url), "診断するブラウザを選択"))
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { launchError = "診断ページを開けませんでした。もう一度お試しください。" }
                    finally { opening = false }
                }
            }) { Text(if (opening) "準備中…" else "ブラウザで診断") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}
