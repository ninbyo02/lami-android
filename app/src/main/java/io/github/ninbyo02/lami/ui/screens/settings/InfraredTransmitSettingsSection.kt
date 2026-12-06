package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettings
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.normalizeRemoEndpoint
import io.github.ninbyo02.lami.ui.theme.LamiTypographyTokens
import io.github.ninbyo02.remotest.RemoLocalClient
import io.github.ninbyo02.remotest.RemoLocalDiagnostic
import io.github.ninbyo02.remotest.RemoLocalDiagnosticStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Injectable settings/GET-only boundary; no transmitter or appliance-control callback is exposed. */
internal data class InfraredTransmitSettingsUiPorts(
    val load: () -> InfraredTransmitSettings,
    val save: (InfraredTransmitSettings) -> Unit,
    val diagnose: (String) -> RemoLocalDiagnostic,
)

@Composable
internal fun InfraredTransmitSettingsSection(
    modifier: Modifier = Modifier,
    ports: InfraredTransmitSettingsUiPorts? = null,
    settingsContext: Context = LocalContext.current.applicationContext,
) {
    val io = remember(settingsContext, ports) {
        ports ?: InfraredTransmitSettingsStore(settingsContext).let { store ->
            InfraredTransmitSettingsUiPorts(store::load, store::save) { RemoLocalClient(it).diagnose() }
        }
    }
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var saved by remember(io) { mutableStateOf<InfraredTransmitSettings?>(null) }
    var sourceName by rememberSaveable { mutableStateOf(InfraredTransmitSource.PHONE.name) }
    var host by rememberSaveable { mutableStateOf("") }
    var initialized by rememberSaveable { mutableStateOf(false) }
    var baselineSource by rememberSaveable { mutableStateOf(InfraredTransmitSource.PHONE.name) }
    var baselineHost by rememberSaveable { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var loadProblem by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("送信元を読み込んでいます…") }
    var details by remember { mutableStateOf<String?>(null) }
    var showDetails by remember { mutableStateOf(false) }
    var probing by remember { mutableStateOf(false) }
    var probeCancelled by remember { mutableStateOf(false) }
    var probeJob by remember { mutableStateOf<Job?>(null) }
    val generation = remember { java.util.concurrent.atomic.AtomicInteger() }
    val active = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    val source = InfraredTransmitSource.valueOf(sourceName)
    val remote = source == InfraredTransmitSource.NATURE_REMO
    val addressProblem = remember(host, remote) {
        if (remote && host.isNotBlank()) runCatching { normalizeRemoEndpoint(host) }.exceptionOrNull()?.message else null
    }
    val changed = saved?.let { source != it.source || (remote && host.trim() != it.remoHost) } == true
    val editable = saved != null && !loading && !saving && !probing && loadProblem == null

    fun cancelProbe() {
        if (!probing || probeCancelled) return
        generation.incrementAndGet()
        probeCancelled = true
        status = "接続確認を中止しました。確認処理の終了を待っています。"
        probeJob?.cancel()
    }
    fun readSettings() {
        scope.launch {
            loading = true
            try {
                val value = withContext(Dispatchers.IO) { io.load() }
                val settingsChanged = saved != value || loadProblem != null
                val draftWasUnchanged = !initialized || (sourceName == baselineSource && host == baselineHost)
                saved = value
                if (draftWasUnchanged) { sourceName = value.source.name; host = value.remoHost }
                baselineSource = value.source.name
                baselineHost = value.remoHost
                initialized = true
                loadProblem = null
                if (settingsChanged) {
                    status = "保存済み: ${value.source.label()}"
                    details = null
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                loadProblem = "送信元の設定を読み込めません。元の設定は保持しています。"
                status = requireNotNull(loadProblem)
                details = error.safeDetails()
            } finally { loading = false }
        }
    }
    LaunchedEffect(io) { readSettings() }
    DisposableEffect(lifecycleOwner, io) {
        active.set(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                    active.set(false); cancelProbe()
                }
                Lifecycle.Event.ON_RESUME -> {
                    active.set(true)
                    if (initialized && !saving && !probing) readSettings()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            active.set(false)
            generation.incrementAndGet()
            probeJob?.cancel()
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Card(modifier.fillMaxWidth().testTag("infrared-transmit-settings")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("送信元", style = MaterialTheme.typography.titleMedium)
            Text("リモコン操作とチャットで共通", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.selectableGroup()) {
                InfraredTransmitSource.entries.forEach { option ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag(if (option == InfraredTransmitSource.PHONE) "infrared-source-phone" else "infrared-source-remo")
                        .selectable(selected = source == option, enabled = editable, role = Role.RadioButton,
                            onClick = {
                                if (source != option) {
                                    sourceName = option.name; details = null; status = "未保存の変更があります。"
                                }
                            }),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        RadioButton(selected = source == option, enabled = editable, onClick = null)
                        Column {
                            Text(option.label(), style = MaterialTheme.typography.bodyLarge)
                            Text(if (option == InfraredTransmitSource.PHONE) "スマホを家電に向けて操作" else "Remoを通じて操作",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (remote) {
                OutlinedTextField(value = host, onValueChange = {
                    host = it; details = null; status = "接続先の変更は、保存するまで反映されません。"
                }, label = { Text("RemoのIPアドレス・ホスト名") }, placeholder = { Text("例: 192.168.1.20") },
                    singleLine = true, enabled = editable, isError = addressProblem != null,
                    supportingText = { Text(addressProblem ?: "照明・テレビなどの操作に使う、同じネットワーク上のRemoを指定します。") },
                    modifier = Modifier.fillMaxWidth().testTag("infrared-remo-host"))
                Text("接続確認では、入力した接続先から受信データの有無を読み取ります。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (probing) {
                    OutlinedButton(onClick = ::cancelProbe, enabled = !probeCancelled,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("infrared-remo-probe-cancel")) {
                        Text(if (probeCancelled) "確認処理の終了を待っています…" else "接続確認を中止")
                    }
                } else OutlinedButton(enabled = editable && host.isNotBlank() && addressProblem == null,
                    onClick = {
                        val address = host
                        val request = generation.incrementAndGet()
                        probing = true; probeCancelled = false; details = null
                        status = "Remoへの接続を確認しています…"
                        probeJob = scope.launch {
                            try {
                                val result = withContext(Dispatchers.IO) { io.diagnose(address) }
                                if (active.get() && generation.get() == request) {
                                    status = if (!result.connected) "Remoへの接続を確認できませんでした。" else when (result.status) {
                                        RemoLocalDiagnosticStatus.SIGNAL_AVAILABLE -> "Remoに接続できました。受信データがあります。"
                                        RemoLocalDiagnosticStatus.EMPTY_BUFFER -> "Remoに接続できました。受信データは空です。"
                                        RemoLocalDiagnosticStatus.REACHABLE_NO_SIGNAL -> "Remoに接続できました。受信データはまだありません。"
                                        RemoLocalDiagnosticStatus.REACHABLE_INVALID_SIGNAL -> "Remoに接続できました。最新の受信データは読み取れません。"
                                    }
                                    details = "接続先: ${result.endpoint}\nHTTP ${result.httpStatus}\n${result.message}\n赤外線は送信していません。"
                                }
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) {
                                if (active.get() && generation.get() == request) {
                                    status = "Remoに接続できませんでした。接続先とネットワークを確認してください。"
                                    details = error.safeDetails()
                                }
                            } finally {
                                probing = false; probeJob = null
                                if (probeCancelled) status = "接続確認を中止しました。赤外線は送信していません。"
                            }
                        }
                    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("infrared-remo-probe")) { Text("接続を確認") }
            }
            Button(enabled = editable && changed && (!remote || (host.isNotBlank() && addressProblem == null)), onClick = {
                val candidate = InfraredTransmitSettings(source,
                    if (remote) host.trim() else saved?.remoHost.orEmpty())
                saving = true
                scope.launch {
                    try {
                        val value = withContext(Dispatchers.IO) { io.save(candidate); io.load() }
                        saved = value; sourceName = value.source.name
                        if (remote) host = value.remoHost
                        baselineSource = value.source.name; baselineHost = value.remoHost
                        status = "送信元を保存しました: ${value.source.label()}"
                        details = null
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) {
                        status = "送信元を保存できませんでした。設定を確認してください。"
                        details = error.safeDetails()
                    } finally { saving = false }
                }
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("infrared-source-save")) {
                Text(if (saving) "保存しています…" else "送信元を保存")
            }
            Text(status, style = LamiTypographyTokens.bodyReadable(), modifier = Modifier.fillMaxWidth()
                .semantics { liveRegion = LiveRegionMode.Polite }.testTag("infrared-source-status"))
            if (changed) Text("未保存の変更があります。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("infrared-source-unsaved"))
            if (loadProblem != null) TextButton(onClick = ::readSettings, enabled = !loading,
                modifier = Modifier.heightIn(min = 48.dp).testTag("infrared-source-reload")) { Text("読み込み直す") }
            if (details != null) TextButton(onClick = { showDetails = true },
                modifier = Modifier.heightIn(min = 48.dp).testTag("infrared-source-details")) { Text("詳しい状況") }
        }
    }
    if (showDetails && details != null) AlertDialog(onDismissRequest = { showDetails = false },
        title = { Text("送信元の詳しい状況") }, text = { Text(requireNotNull(details), style = LamiTypographyTokens.bodyReadable()) },
        confirmButton = { TextButton(onClick = { showDetails = false }) { Text("閉じる") } })
}

internal fun InfraredTransmitSource.label(): String = if (this == InfraredTransmitSource.PHONE) "スマホの赤外線" else "Nature Remo"
private fun Exception.safeDetails(): String = "${javaClass.simpleName}\n${message.orEmpty().take(600)}"
