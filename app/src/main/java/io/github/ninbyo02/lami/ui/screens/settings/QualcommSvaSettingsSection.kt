package io.github.ninbyo02.lami.ui.screens.settings

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.asr.WakeWordListener
import io.github.ninbyo02.lami.asr.foundation.wake.JapaneseWakeWord
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordConfiguration
import io.github.ninbyo02.lami.asr.platform.sva.SvaEnrollmentInfo
import io.github.ninbyo02.lami.asr.platform.sva.SvaAdbPairingService
import io.github.ninbyo02.lami.asr.platform.sva.SvaLanguageSource
import io.github.ninbyo02.lami.asr.platform.sva.SvaLocalShell
import io.github.ninbyo02.lami.asr.platform.sva.SvaShellConnection
import io.github.ninbyo02.lami.asr.platform.sva.SvaShizuku
import io.github.ninbyo02.lami.asr.platform.sva.SvaTrainingRecordings
import io.github.ninbyo02.lami.asr.platform.sva.SvaWakeWordStore
import io.github.ninbyo02.lami.asr.platform.sva.trainSvaEnrollment
import io.github.ninbyo02.lami.assistant.WakeWordBackend
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import io.github.ninbyo02.lami.sva.adb.LocalAdb
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** The hardware option is offered only on devices with the installed Qualcomm runtime. */
@Composable
internal fun QualcommSvaSettingsSection(configuration: WakeWordConfiguration?, selected: Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext
    val supported = remember(app) { SvaWakeWordStore.isQualcommDevice(app) }
    if (!supported) return
    val scope = rememberCoroutineScope()
    val revision by SvaWakeWordStore.revision.collectAsState()
    val backend by WakeWordStandby.backend.collectAsState()
    var phrase by remember { mutableStateOf<JapaneseWakeWord?>(null) }
    var enabled by remember { mutableStateOf(false) }
    var languageReady by remember { mutableStateOf(false) }
    var languageSource by remember { mutableStateOf(SvaLanguageSource.LAMI) }
    var checkingLanguage by remember { mutableStateOf(true) }
    var enrollmentInfo by remember { mutableStateOf<SvaEnrollmentInfo?>(null) }
    val score = enrollmentInfo?.matchingScore
    var threshold by remember { mutableIntStateOf(SvaWakeWordStore.DEFAULT_THRESHOLD) }
    var reuseLoadedModel by remember { mutableStateOf(true) }
    var shizukuRunning by remember { mutableStateOf(false) }
    var localRunning by remember { mutableStateOf(false) }
    var localPaired by remember { mutableStateOf(false) }
    var authorized by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var connectionVerified by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var enrollment by remember { mutableStateOf<SvaEnrollmentRequest?>(null) }
    var removeConfirmation by remember { mutableStateOf(false) }
    var restoreConfirmation by remember { mutableStateOf(false) }
    var deleteRecordingsConfirmation by remember { mutableStateOf(false) }
    var downloadDialog by remember { mutableStateOf(false) }
    var pairingDialog by remember { mutableStateOf(false) }
    var manualPairing by remember { mutableStateOf(false) }
    var manualConnection by remember { mutableStateOf(false) }

    fun openDebuggingSettings() {
        val opened = runCatching { context.startActivity(Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS")) }.isSuccess ||
            runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }.isSuccess
        if (!opened) error = "Androidの設定からワイヤレスデバッグを開いてください。"
    }

    fun beginPairing() {
        if (app.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            try {
                SvaAdbPairingService.start(app)
                openDebuggingSettings()
            } catch (_: Exception) {
                manualPairing = true
            }
        } else {
            manualPairing = true
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) beginPairing() else manualPairing = true
    }

    fun startLocal(port: Int? = null, pairingCode: String? = null) {
        scope.launch {
            busy = true
            error = null
            try {
                if (pairingCode != null) {
                    LocalAdb.pair(app, requireNotNull(port), pairingCode)
                    SvaWakeWordStore.changed()
                }
                SvaLocalShell.start(app, if (pairingCode == null) port else null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("LamiSva", "local_adb_manual_start_failed", failure)
                error = "DSP接続を開始できませんでした。ワイヤレスデバッグの設定、接続ポート、ペア設定を確認してください。"
            } catch (failure: LinkageError) {
                Log.w("LamiSva", "local_adb_unavailable", failure)
                error = "この端末でADB接続を初期化できませんでした。"
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(app) {
        try { withContext(Dispatchers.IO) { SvaWakeWordStore.prepareLanguageModels(app) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { }
        finally { checkingLanguage = false }
    }

    LaunchedEffect(configuration, revision) {
        // React to phrase changes, model writes, and arrival/death of the DSP binder.
        val snapshot = withContext(Dispatchers.IO) {
            val target = configuration?.let { runCatching { JapaneseWakeWord.compile(it.phrase, it.reading) }.getOrNull() }
            val source = SvaWakeWordStore.languageSource(app)
            SvaSettingsSnapshot(target, SvaWakeWordStore.isEnabled(app), SvaWakeWordStore.threshold(app),
                SvaWakeWordStore.reuseLoadedModel(app),
                source, SvaWakeWordStore.hasLanguageModel(app, source),
                target?.let { SvaWakeWordStore.enrollmentInfo(app, it) })
        }
        phrase = snapshot.phrase
        enabled = snapshot.enabled
        threshold = snapshot.threshold
        reuseLoadedModel = snapshot.reuseLoadedModel
        languageReady = snapshot.languageReady
        languageSource = snapshot.languageSource
        enrollmentInfo = snapshot.enrollmentInfo
        localRunning = SvaLocalShell.binder() != null
        localPaired = SvaLocalShell.paired(app)
        shizukuRunning = !localPaired && SvaShizuku.running()
        authorized = SvaShellConnection.authorized(app)
        if (!authorized) connectionVerified = false
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            error = null
            try {
                withContext(Dispatchers.IO) { SvaWakeWordStore.importLanguageModel(app, uri) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "対応するUDK言語モデルを読み込めませんでした。" }
            finally { busy = false }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("省電力DSP待機（試験対応）", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Switch(
                checked = enabled,
                enabled = !busy && (enabled || (selected && configuration?.enabled == true && authorized && score != null)),
                modifier = Modifier.testTag("wake-sva-enabled"),
                onCheckedChange = { requested -> scope.launch {
                    busy = true
                    try { withContext(Dispatchers.IO) { SvaWakeWordStore.setEnabled(app, requested) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = "DSP待機の設定を保存できませんでした。" }
                    finally { busy = false }
                } },
            )
        }
        Text(
            when {
                backend.backend == WakeWordBackend.QUALCOMM_SVA -> "Qualcomm DSPで待機中"
                backend.headset -> "ヘッドセットのマイクを使用するためCPUで待機中"
                enabled && backend.fallback -> "DSP待機が利用できないためCPUで待機中"
                enabled && !authorized -> "DSP接続が利用可能になるまでCPUで待機します。"
                enabled && score == null -> "現在の呼びかけ語の登録が必要です。"
                else -> "DSP検出後も既存の日本語音声認識で呼びかけを確認します。"
            }, style = MaterialTheme.typography.bodySmall,
        )
        if (enabled) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("DSPモデル再利用（省電力）", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Switch(
                    checked = reuseLoadedModel,
                    enabled = !busy,
                    modifier = Modifier.testTag("wake-sva-reuse-model"),
                    onCheckedChange = { requested -> scope.launch {
                        busy = true
                        try { withContext(Dispatchers.IO) { SvaWakeWordStore.setReuseLoadedModel(app, requested) } }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { error = "DSPモデル再利用の設定を保存できませんでした。" }
                        finally { busy = false }
                    } },
                )
            }
            Text("対応端末では検出後もDSP内のモデルを保持し、再待機時の処理を減らします。", style = MaterialTheme.typography.bodySmall)
        }
        if (localRunning) {
            Text("LAMI内蔵ADB接続 起動中", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(if (localPaired) "LAMIのADBペア設定済み。ワイヤレスデバッグを有効にしてDSP接続を開始してください。"
                else "LAMI内蔵ADB接続を利用できます。初回はワイヤレスデバッグのペア設定が必要です。",
                style = MaterialTheme.typography.bodySmall)
            if (localPaired) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { startLocal() }, enabled = !busy, modifier = Modifier.testTag("wake-sva-local-start")) {
                        Text("DSP接続を開始")
                    }
                    TextButton(onClick = { manualConnection = true }, enabled = !busy) { Text("ポートを指定") }
                }
            }
            TextButton(onClick = { pairingDialog = true }, enabled = !busy, modifier = Modifier.testTag("wake-sva-local-pair")) {
                Text(if (localPaired) "LAMIのADBを再ペア設定" else "LAMIのADBペア設定")
            }
            TextButton(onClick = { manualPairing = true }, enabled = !busy) { Text("ペア設定情報を手動入力") }
            if (!localPaired) {
                if (authorized) {
                    Text("従来のShizukuで接続中。LAMIのADBペア設定で内蔵接続に移行できます。",
                        style = MaterialTheme.typography.bodySmall)
                } else if (shizukuRunning) {
                    TextButton(onClick = { runCatching { SvaShizuku.requestPermission() } }) { Text("従来のShizukuを許可する") }
                } else if (context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api") != null) {
                    TextButton(onClick = {
                        context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.let { runCatching { context.startActivity(it) } }
                    }) { Text("従来のShizukuを開く") }
                }
            }
        }
        if (authorized) {
            TextButton(onClick = { scope.launch {
                busy = true
                error = null
                try {
                    connectionVerified = withContext(Dispatchers.IO) {
                        WakeWordStandby.withInteractiveMicrophone { SvaShellConnection.use(app) { true } }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    connectionVerified = false
                    error = "Qualcomm DSPの接続を確認できませんでした。"
                } finally { busy = false }
            } }, enabled = !busy, modifier = Modifier.testTag("wake-sva-check")) {
                Text(if (connectionVerified) "DSP接続確認済み" else "DSPの接続を確認")
            }
        }
        Text("学習用モデル", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (source in SvaLanguageSource.entries) FilterChip(
                selected = source == languageSource,
                enabled = !busy && !checkingLanguage,
                label = { Text(if (source == SvaLanguageSource.LAMI) "LAMI独自（試験対応）" else source.label) },
                onClick = { scope.launch {
                    busy = true
                    error = null
                    try {
                        withContext(Dispatchers.IO) {
                            SvaWakeWordStore.setLanguageSource(app, source)
                            if (source == SvaLanguageSource.QUALCOMM) SvaWakeWordStore.importInstalledLanguageModel(app)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = "学習用モデルを切り替えられませんでした。" }
                    finally { busy = false }
                } },
                modifier = Modifier.testTag("wake-sva-language-${source.name.lowercase()}"),
            )
        }
        Text(when {
            languageReady && languageSource == SvaLanguageSource.LAMI ->
                "LAMI独自の日本語学習モデル 読み込み済み"
            languageReady -> "Qualcomm UDK言語モデル 読み込み済み"
            checkingLanguage -> "端末内のUDK言語モデルを確認中…"
            languageSource == SvaLanguageSource.LAMI -> "同梱のLAMI学習モデルを読み込めませんでした。"
            else -> "学習に必要なUDK言語モデル（default.lm）を準備してください。"
        },
            style = MaterialTheme.typography.bodySmall)
        if (!languageReady && !checkingLanguage && languageSource == SvaLanguageSource.QUALCOMM) {
            if (busy) Text("UDK言語モデルを準備しています…", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { scope.launch {
                busy = true
                error = null
                try {
                    if (!withContext(Dispatchers.IO) { SvaWakeWordStore.importInstalledLanguageModel(app) }) {
                        error = "端末内に対応するUDK言語モデルが見つかりませんでした。"
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { error = "端末内のUDK言語モデルを確認できませんでした。" }
                finally { busy = false }
            } }, enabled = !busy, modifier = Modifier.testTag("wake-sva-find-language")) {
                Text("端末内のモデルを探す")
            }
            TextButton(onClick = { downloadDialog = true }, enabled = !busy,
                modifier = Modifier.testTag("wake-sva-download-language")) { Text("URLから取得して読み込む") }
        }
        TextButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy && !checkingLanguage) {
            Text("ファイルからUDK言語モデルを読み込む")
        }
        score?.let {
            Text("現在の声の登録 ${enrollmentInfo?.languageSource?.label.orEmpty()} 学習一致度 $it/100",
                style = MaterialTheme.typography.bodySmall)
            Text("DSP検出しきい値 $threshold", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = threshold.toFloat(),
                onValueChange = { threshold = it.roundToInt() },
                onValueChangeFinished = { scope.launch {
                    busy = true
                    try { withContext(Dispatchers.IO) { SvaWakeWordStore.setThreshold(app, threshold) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = "DSPしきい値の設定を保存できませんでした。" }
                    finally { busy = false }
                } },
                valueRange = SvaWakeWordStore.thresholdRange.first.toFloat()..SvaWakeWordStore.thresholdRange.last.toFloat(),
                steps = (SvaWakeWordStore.thresholdRange.last - SvaWakeWordStore.thresholdRange.first) / 5 - 1,
                enabled = !busy,
                modifier = Modifier.testTag("wake-sva-threshold"),
            )
            Text("小さい値ほど呼びかけを検出しやすくなります。普段の呼びかけと待機中の反応を確認して調整してください。",
                style = MaterialTheme.typography.bodySmall)
        }
        val canEnroll = !busy && !checkingLanguage && selected && configuration?.enabled == true &&
            phrase != null && authorized && languageReady
        if (score == null) {
            Button(
                onClick = { phrase?.let { enrollment = SvaEnrollmentRequest(it, SvaEnrollmentMode.INITIAL, languageSource) } },
                enabled = canEnroll,
                modifier = Modifier.testTag("wake-sva-enroll"),
            ) { Text("呼びかけ語を5回録音して登録") }
        } else {
            val canAdd = enrollmentInfo?.additionalTrainingAvailable == true
            if (enrollmentInfo?.languageSource != languageSource) {
                Text("選んだ学習用モデルを使うには学習が必要です。", style = MaterialTheme.typography.bodySmall)
            }
            if (canAdd) Button(onClick = {
                phrase?.let { enrollment = SvaEnrollmentRequest(it, SvaEnrollmentMode.SAVED, languageSource) }
            }, enabled = canEnroll, modifier = Modifier.testTag("wake-sva-train-saved")) {
                Text("保存済みの5回の録音で学習")
            }
            Button(onClick = { phrase?.let { enrollment = SvaEnrollmentRequest(it, SvaEnrollmentMode.ADDITIONAL, languageSource) } },
                enabled = canEnroll && canAdd, modifier = Modifier.testTag("wake-sva-add-training")) {
                Text("追加学習（2回録音）")
            }
            if (canAdd) {
                Text("保存済みの3回分と新しい2回分を組み合わせて学習します。", style = MaterialTheme.typography.bodySmall)
            } else {
                Text("追加学習用の録音がありません。再学習で録音を保存すると追加学習できるようになります。",
                    style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = { phrase?.let { enrollment = SvaEnrollmentRequest(it, SvaEnrollmentMode.RETRAIN, languageSource) } },
                enabled = canEnroll, modifier = Modifier.testTag("wake-sva-retrain")) {
                Text("再学習（5回録音）")
            }
            if (enrollmentInfo?.previousModelAvailable == true) {
                TextButton(onClick = { restoreConfirmation = true }, enabled = !busy,
                    modifier = Modifier.testTag("wake-sva-restore")) { Text("前の学習に戻す") }
            }
            if (canAdd) TextButton(onClick = { deleteRecordingsConfirmation = true }, enabled = !busy) {
                Text("追加学習用の録音を削除")
            }
            TextButton(onClick = { removeConfirmation = true }, enabled = !busy) { Text("声の登録を削除") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }

    if (pairingDialog) AlertDialog(
        onDismissRequest = { pairingDialog = false },
        title = { Text("LAMI DSPのペア設定") },
        text = { Text("Androidの開発者向けオプションでワイヤレスデバッグを有効にし、「ペア設定コードによるデバイスのペア設定」を開きます。LAMIの通知に表示される入力欄へ6桁のコードを入力してください。") },
        confirmButton = { TextButton(onClick = {
            pairingDialog = false
            if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) beginPairing()
            else notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }) { Text("設定を開く") } },
        dismissButton = { TextButton(onClick = { pairingDialog = false }) { Text("キャンセル") } },
    )
    if (manualPairing || manualConnection) SvaAdbPortDialog(
        pairing = manualPairing,
        onOpenSettings = ::openDebuggingSettings,
        onDismiss = { manualPairing = false; manualConnection = false },
        onSubmit = { port, code ->
            manualPairing = false
            manualConnection = false
            startLocal(port, code)
        },
    )
    enrollment?.let { request ->
        SvaEnrollmentDialog(request, onDismiss = { enrollment = null })
    }
    if (downloadDialog) SvaLanguageDownloadDialog(onDismiss = { downloadDialog = false }, onDownload = { address ->
        downloadDialog = false
        scope.launch {
            busy = true
            error = null
            try { SvaWakeWordStore.downloadLanguageModel(app, address) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "UDK言語モデルを取得できませんでした。URLと対応ファイルを確認してください。" }
            finally { busy = false }
        }
    })
    if (restoreConfirmation) AlertDialog(
        onDismissRequest = { restoreConfirmation = false },
        title = { Text("前の学習済みモデルに戻しますか？") },
        text = { Text("直前の学習状態に戻します。DSP待機の設定は引き継ぎます。") },
        confirmButton = { TextButton(onClick = {
            restoreConfirmation = false
            phrase?.let { target -> scope.launch {
                busy = true
                error = null
                try { withContext(Dispatchers.IO) { SvaWakeWordStore.restorePrevious(app, target) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { error = "前のモデルに戻せませんでした。" }
                finally { busy = false }
            } }
        }) { Text("戻す") } },
        dismissButton = { TextButton(onClick = { restoreConfirmation = false }) { Text("キャンセル") } },
    )
    if (deleteRecordingsConfirmation) AlertDialog(
        onDismissRequest = { deleteRecordingsConfirmation = false },
        title = { Text("保存した学習用録音を削除しますか？") },
        text = { Text("学習済みのウェイクワードは引き続き使用できます。追加学習には再学習が必要になります。") },
        confirmButton = { TextButton(onClick = {
            deleteRecordingsConfirmation = false
            scope.launch {
                busy = true
                error = null
                try { withContext(Dispatchers.IO) { SvaWakeWordStore.clearTrainingRecordings(app) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { error = "学習用録音を削除できませんでした。" }
                finally { busy = false }
            }
        }) { Text("削除") } },
        dismissButton = { TextButton(onClick = { deleteRecordingsConfirmation = false }) { Text("キャンセル") } },
    )
    if (removeConfirmation) AlertDialog(
        onDismissRequest = { removeConfirmation = false },
        title = { Text("DSP用の声の登録を削除しますか？") },
        text = { Text("CPUでの呼びかけ待機に戻ります。") },
        confirmButton = { TextButton(onClick = {
            removeConfirmation = false
            scope.launch { withContext(Dispatchers.IO) { SvaWakeWordStore.clearEnrollment(app) } }
        }) { Text("削除") } },
        dismissButton = { TextButton(onClick = { removeConfirmation = false }) { Text("キャンセル") } },
    )
}

@Composable
private fun SvaAdbPortDialog(pairing: Boolean, onOpenSettings: () -> Unit, onDismiss: () -> Unit, onSubmit: (Int, String?) -> Unit) {
    var portText by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    val port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (pairing) "ADBペア設定情報" else "ADB接続ポート") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (pairing) "分割画面でAndroidのペア設定コードを表示し、ペア設定用のポート番号と6桁コードを入力してください。"
                    else "ワイヤレスデバッグ画面の「IPアドレスとポート」に表示されるポート番号を入力してください。")
                TextButton(onClick = onOpenSettings) { Text("Androidの設定を開く") }
                OutlinedTextField(portText, { portText = it.filter(Char::isDigit).take(5) }, singleLine = true,
                    label = { Text("ポート番号") })
                if (pairing) OutlinedTextField(code, { code = it.filter { char -> char in '0'..'9' }.take(6) }, singleLine = true,
                    label = { Text("6桁のペア設定コード") })
            }
        },
        confirmButton = {
            TextButton(onClick = { port?.let { onSubmit(it, code.takeIf { pairing }) } },
                enabled = port != null && (!pairing || code.length == 6)) { Text(if (pairing) "ペア設定" else "開始") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

private data class SvaSettingsSnapshot(
    val phrase: JapaneseWakeWord?,
    val enabled: Boolean,
    val threshold: Int,
    val reuseLoadedModel: Boolean,
    val languageSource: SvaLanguageSource,
    val languageReady: Boolean,
    val enrollmentInfo: SvaEnrollmentInfo?,
)

private enum class SvaEnrollmentMode { INITIAL, ADDITIONAL, RETRAIN, SAVED }

private data class SvaEnrollmentRequest(
    val phrase: JapaneseWakeWord,
    val mode: SvaEnrollmentMode,
    val languageSource: SvaLanguageSource,
)

@Composable
private fun SvaLanguageDownloadDialog(onDismiss: () -> Unit, onDownload: (String) -> Unit) {
    var address by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("UDK言語モデルを取得") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("利用できるdefault.lmまたはAPKのダウンロードURLを指定してください。取得したモデルを検証して端末内に保存します。")
                OutlinedTextField(value = address, onValueChange = { address = it },
                    modifier = Modifier.fillMaxWidth().testTag("wake-sva-language-url"),
                    label = { Text("ダウンロードURL") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(onClick = { onDownload(address) }, enabled = address.isNotBlank()) { Text("取得") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

@Composable
private fun SvaEnrollmentDialog(request: SvaEnrollmentRequest, onDismiss: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val phrase = request.phrase
    val additional = request.mode == SvaEnrollmentMode.ADDITIONAL
    val saved = request.mode == SvaEnrollmentMode.SAVED
    val targetCount = when {
        saved -> 0
        additional -> SvaTrainingRecordings.ADDITIONAL_COUNT
        else -> SvaTrainingRecordings.RECORDING_COUNT
    }
    val requests = remember { Channel<Unit>(1) }
    var count by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf(if (saved) "保存済みの録音を使って学習できます。" else "準備ができたら録音を開始してください。") }
    var recording by remember { mutableStateOf(false) }
    var learning by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    var retainRecordings by remember { mutableStateOf(true) }

    LaunchedEffect(request) {
        val recordings = mutableListOf<ShortArray>()
        var prior: List<ShortArray> = emptyList()
        try {
            if (saved) requests.receive()
            if (additional || saved) {
                withContext(Dispatchers.IO) { prior = SvaWakeWordStore.trainingRecordings(app, phrase).orEmpty() }
                if (prior.isEmpty()) {
                    message = "追加学習用の録音を読み込めませんでした。再学習してください。"
                    return@LaunchedEffect
                }
            }
            while (recordings.size < targetCount) {
                requests.receive()
                recording = true
                message = "マイクを準備しています…"
                var sample: ShortArray? = null
                val activeCapture = AtomicBoolean(true)
                try {
                    withContext(Dispatchers.IO) {
                        sample = WakeWordListener(app, phrase).recordSvaEnrollment(
                            onListening = { app.mainExecutor.execute { if (activeCapture.get()) message = "「${phrase.phrase}」と話してください。" } },
                            onSpeech = { app.mainExecutor.execute { if (activeCapture.get()) message = "録音中…" } },
                        )
                    }
                    activeCapture.set(false)
                    recordings += checkNotNull(sample)
                    sample = null
                    count = recordings.size
                    message = "録音を確認しました。"
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { message = "呼びかけ語を確認できませんでした。もう一度録音してください。" }
                finally {
                    activeCapture.set(false)
                    sample?.fill(0)
                    recording = false
                }
            }
            learning = true
            message = "端末内でDSPモデルを学習しています…"
            val training = when {
                saved -> prior
                additional -> SvaTrainingRecordings.additional(prior, recordings)
                else -> recordings
            }
            val retain = saved || additional || retainRecordings
            val matchingScore = trainSvaEnrollment(app, phrase, training, retain,
                request.mode == SvaEnrollmentMode.INITIAL, request.languageSource)
            message = if (SvaWakeWordStore.isEnabled(app)) {
                "学習が完了しました（学習一致度 $matchingScore/100）。DSP待機を有効にしています。普段の呼びかけで反応を確認してください。"
            } else "学習が完了しました（学習一致度 $matchingScore/100）。DSP待機を有効にして反応を確認してください。"
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { message = "DSPモデルの学習に失敗しました。静かな場所で登録し直してください。" }
        finally {
            recordings.forEach { it.fill(0) }
            recordings.clear()
            prior.forEach { it.fill(0) }
            learning = false
            finished = true
        }
    }

    AlertDialog(
        onDismissRequest = { if (!learning) onDismiss() },
        title = { Text(when (request.mode) {
            SvaEnrollmentMode.INITIAL -> "「${phrase.phrase}」の声を登録"
            SvaEnrollmentMode.ADDITIONAL -> "「${phrase.phrase}」の追加学習"
            SvaEnrollmentMode.RETRAIN -> "「${phrase.phrase}」の再学習"
            SvaEnrollmentMode.SAVED -> "保存済みの録音で学習"
        }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("学習用モデル：${request.languageSource.label}")
                if (!saved) Text("普段呼びかける距離と声で、毎回同じ呼びかけ語だけを話してください。")
                if (saved) {
                    Text("端末内の5回分の録音で学習します。学習後も前の登録に戻せます。")
                } else if (additional) {
                    Text("保存済みの3回分と新しい2回分を使用します。学習用録音は端末内に暗号化保存します。")
                } else if (!finished) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = retainRecordings, onCheckedChange = { retainRecordings = it },
                            enabled = !recording && !learning && count == 0,
                            modifier = Modifier.testTag("wake-sva-retain-training"))
                        Text("追加学習用の録音を端末内に暗号化保存する")
                    }
                    Text(if (retainRecordings) "録音は端末内だけに保存し、追加学習に使用します。"
                        else "学習後に追加学習用の録音を消去します。", style = MaterialTheme.typography.bodySmall)
                }
                if (!saved) Text("録音 $count / $targetCount")
                Text(message)
            }
        },
        confirmButton = {
            if (finished) TextButton(onClick = onDismiss) { Text("閉じる") }
            else Button(onClick = { requests.trySend(Unit) }, enabled = !recording && !learning,
                modifier = Modifier.testTag("wake-sva-record")) { Text(if (saved) "学習する" else "${count + 1}回目を録音") }
        },
        dismissButton = { if (!finished) TextButton(onClick = onDismiss, enabled = !learning) { Text("中止") } },
    )
}
