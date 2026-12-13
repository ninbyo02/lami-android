package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopClient
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopException
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopStore
import io.github.ninbyo02.lami.infrared.NatureCloudAirConditioner
import io.github.ninbyo02.lami.infrared.RemoteControlCoordinator
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.ui.theme.LamiTypographyTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun NatureCloudAcDeviceSettings(context: Context = LocalContext.current.applicationContext) {
    val registration = remember(context) {
        context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
    }
    val localDevices = remember(registration) { InfraredRemoteStore(registration) }
    val bindings = remember(context) { NatureCloudAcStopStore(context) }
    var rows by remember(context) { mutableStateOf<List<CloudAcDeviceRow>?>(null) }
    var loadFailed by remember(context) { mutableStateOf(false) }
    var selected by remember(context) { mutableStateOf<IrRemoteDevice?>(null) }
    var refresh by remember(context) { mutableIntStateOf(0) }

    DisposableEffect(registration) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == InfraredRemoteStore.STORAGE_KEY) refresh++
        }
        registration.registerOnSharedPreferenceChangeListener(listener)
        onDispose { registration.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    LaunchedEffect(localDevices, bindings, refresh) {
        try {
            rows = withContext(Dispatchers.IO) {
                localDevices.load().filter(::supportsNatureCloudAcSetup).map { device ->
                    val state = try {
                        if (bindings.load(device.id) == null) CloudAcBindingState.UNLINKED
                        else if (bindings.prefersCompatibleIr(device.id)) CloudAcBindingState.COMPATIBLE_IR
                        else CloudAcBindingState.LINKED
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        CloudAcBindingState.UNREADABLE
                    }
                    CloudAcDeviceRow(device, state)
                }
            }
            loadFailed = false
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            rows = null
            loadFailed = true
        }
    }

    if (loadFailed) {
        Text("エアコンの連携先を読み込めませんでした。", style = LamiTypographyTokens.bodyReadable())
    }
    val available = rows.orEmpty()
    if (available.isNotEmpty()) {
        Text("Nature Homeの機器連携", style = MaterialTheme.typography.titleSmall)
        val counts = available.groupingBy { it.device.name }.eachCount()
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            available.forEach { row ->
                key(row.device.id) {
                    val uniqueName = counts[row.device.name] == 1
                    Card(Modifier.fillMaxWidth()) {
                        SettingsNavRowItem(
                            headline = row.device.name,
                            supporting = if (uniqueName) row.state.label else "機器名を変更すると連携を設定できます",
                            leadingIcon = Icons.Filled.SettingsRemote,
                            enabled = uniqueName,
                            onClick = { selected = row.device },
                            testTag = "nature-cloud-ac-device-${row.device.id}",
                        )
                    }
                }
            }
        }
    }
    selected?.let { device ->
        key(device.id) {
            NatureCloudAcStopDialog(device, localDevices, bindings, onClose = {
                selected = null
                refresh++
            })
        }
    }
}

private data class CloudAcDeviceRow(val device: IrRemoteDevice, val state: CloudAcBindingState)

private enum class CloudAcBindingState(val label: String) {
    LINKED("Nature Home・連携済み"),
    COMPATIBLE_IR("0.5℃刻み・互換操作"),
    UNLINKED("Nature Homeに連携する"),
    UNREADABLE("Nature Home・要確認"),
}

private enum class StopSetupOperation { LIST, SAVE, REMOVE }

@Composable
private fun NatureCloudAcStopDialog(
    device: IrRemoteDevice,
    localDevices: InfraredRemoteStore,
    bindings: NatureCloudAcStopStore,
    onClose: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val uri = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val client = remember { NatureCloudAcStopClient() }
    // Keep the token only for the lifetime of this dialog and never restore it from saved state.
    var token by remember { mutableStateOf("") }
    var appliances by remember { mutableStateOf<List<NatureCloudAirConditioner>>(emptyList()) }
    var appliance by remember { mutableStateOf<NatureCloudAirConditioner?>(null) }
    var revision by remember { mutableStateOf<String?>(null) }
    var bindingReadable by remember { mutableStateOf<Boolean?>(null) }
    var compatibleIr by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var operation by remember { mutableStateOf<StopSetupOperation?>(null) }
    var status by remember { mutableStateOf("") }
    val ready = bindingReadable != null && operation == null
    val writable = ready && bindingReadable == true && editing
    val duplicateLabels = remember(appliances) { appliances.groupingBy { it.label() }.eachCount() }

    LaunchedEffect(device.id) {
        try {
            revision = withContext(Dispatchers.IO) { bindings.load(device.id)?.revision }
            compatibleIr = withContext(Dispatchers.IO) { bindings.prefersCompatibleIr(device.id) }
            bindingReadable = true
            editing = revision == null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            bindingReadable = false
            status = "保存した連携設定を読み込めません。解除して登録し直せます。"
        }
    }

    fun clearDraft() {
        token = ""
        appliances = emptyList()
        appliance = null
    }

    fun close() {
        if (operation != StopSetupOperation.SAVE && operation != StopSetupOperation.REMOVE) {
            clearDraft()
            onClose()
        }
    }

    fun selectControlRoute(enabled: Boolean) {
        if (!ready || bindingReadable != true || revision == null) return
        val expectedRevision = revision
        operation = StopSetupOperation.SAVE
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    synchronized(RemoteControlCoordinator.shared.transmissionLock) {
                        val eligible = localDevices.load().filter(::supportsNatureCloudAcSetup)
                        check(eligible.singleOrNull { it.name == device.name }?.id == device.id)
                        check(bindings.load(device.id)?.revision == expectedRevision)
                        bindings.preferCompatibleIr(device.id, enabled)
                    }
                }
                compatibleIr = enabled
                status = "操作方式を保存しました。温度や電源は変更していません。"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                status = "操作方式を保存できませんでした。設定画面を開き直して確認してください。"
            } finally { operation = null }
        }
    }

    fun listAppliances() {
        val credential = token.trim()
        if (operation != null || bindingReadable != true || !editing || credential.isEmpty()) return
        focus.clearFocus()
        operation = StopSetupOperation.LIST
        appliances = emptyList()
        appliance = null
        status = "Nature Homeの機器を読み込んでいます…"
        scope.launch {
            try {
                appliances = withContext(Dispatchers.IO) { client.listAirConditioners(credential) }
                status = if (appliances.isEmpty()) "Nature Homeに登録されたエアコンが見つかりませんでした。"
                    else "Nature Homeで操作できるエアコンを選んでください。"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: NatureCloudAcStopException) {
                status = when (error.httpStatus) {
                    401, 403 -> "認証できません。アクセストークンと権限を確認してください。"
                    429 -> "リクエストが集中しています。時間をおいて試してください。"
                    else -> "Nature Homeの機器一覧を取得できませんでした。"
                }
            } catch (_: Exception) {
                status = "Nature Homeの機器一覧を取得できませんでした。"
            } finally {
                operation = null
            }
        }
    }

    fun saveBinding() {
        if (operation != null || bindingReadable != true || !editing) return
        val remote = appliance ?: return
        val credential = token.trim()
        val expectedRevision = revision
        focus.clearFocus()
        operation = StopSetupOperation.SAVE
        scope.launch {
            try {
                revision = withContext(Dispatchers.IO) {
                    synchronized(RemoteControlCoordinator.shared.transmissionLock) {
                        val eligible = localDevices.load().filter(::supportsNatureCloudAcSetup)
                        check(eligible.singleOrNull { it.name == device.name }?.id == device.id)
                        check(bindings.load(device.id)?.revision == expectedRevision)
                        bindings.save(device.id, remote.id, credential)
                        requireNotNull(bindings.load(device.id)).revision
                    }
                }
                clearDraft()
                editing = false
                status = "「${device.name}」の連携先に「${remote.label()}」を保存しました。"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                status = "連携を保存できませんでした。設定画面を開き直して確認してください。"
            } finally {
                operation = null
            }
        }
    }

    fun removeBinding() {
        if (operation != null || bindingReadable == null) return
        val expectedRevision = revision
        val wasReadable = bindingReadable == true
        operation = StopSetupOperation.REMOVE
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    synchronized(RemoteControlCoordinator.shared.transmissionLock) {
                        if (wasReadable) check(bindings.load(device.id)?.revision == expectedRevision)
                        else check(runCatching { bindings.load(device.id) }.isFailure)
                        bindings.remove(device.id)
                    }
                }
                revision = null
                bindingReadable = true
                editing = true
                clearDraft()
                status = "「${device.name}」の連携を解除しました。"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                status = "連携を解除できませんでした。設定画面を開き直して確認してください。"
            } finally {
                operation = null
            }
        }
    }

    AlertDialog(
        onDismissRequest = ::close,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("${device.name}のNature Home連携") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Nature Homeの登録を使うか、0.5℃刻みの互換操作を使うかを選べます。", style = LamiTypographyTokens.bodyReadable())
                if (bindingReadable == null) Text("連携設定を読み込んでいます…")
                if (revision != null) {
                    Text("連携済み", color = MaterialTheme.colorScheme.primary)
                    AcControlRouteOptions(compatibleIr, ready && bindingReadable == true, ::selectControlRoute)
                    if (!editing) {
                        OutlinedButton(enabled = ready, onClick = {
                            status = ""
                            editing = true
                        }, modifier = Modifier.testTag("nature-cloud-ac-relink")) { Text("再連携する") }
                    }
                }
                if (bindingReadable == true && editing) {
                    Text("Natureで発行した、家電一覧の取得と赤外線送信が可能なアクセストークンを入力してください。", style = LamiTypographyTokens.bodyReadable())
                    TextButton(enabled = writable, onClick = {
                        try {
                            uri.openUri("https://home.nature.global/")
                        } catch (_: IllegalArgumentException) {
                            status = "ブラウザーで home.nature.global を開いてください。"
                        }
                    }) { Text("Natureのアカウントを開く") }
                    OutlinedTextField(
                        value = token,
                        onValueChange = {
                            token = it
                            appliances = emptyList()
                            appliance = null
                            status = ""
                        },
                        label = { Text("アクセストークン") },
                        singleLine = true,
                        enabled = writable,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().testTag("nature-cloud-stop-token"),
                    )
                    OutlinedButton(
                        onClick = ::listAppliances, enabled = writable && token.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("nature-cloud-stop-list"),
                    ) { Text("Nature Homeの機器一覧を取得") }
                }
                if (appliances.isNotEmpty()) {
                    CloudStopPicker(
                        title = "Nature Homeのエアコン", items = appliances, selected = appliance,
                        label = { it.label() }, enabled = writable,
                        itemEnabled = { duplicateLabels[it.label()] == 1 },
                        modifier = Modifier.testTag("nature-cloud-stop-appliance"),
                    ) { appliance = it }
                    if (duplicateLabels.values.any { it > 1 }) {
                        Text("同名の機器は、Nature Homeで別の名前を設定すると選択できます。", style = LamiTypographyTokens.bodyReadable())
                    }
                }
                if (revision != null || bindingReadable == false) {
                    TextButton(onClick = ::removeBinding, enabled = ready, modifier = Modifier.testTag("nature-cloud-stop-unlink")) {
                        Text("連携を解除")
                    }
                }
                if (status.isNotEmpty()) Text(
                    status, style = LamiTypographyTokens.bodyReadable(),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("nature-cloud-stop-status"),
                )
            }
        },
        confirmButton = {
            if (editing) {
                TextButton(
                    onClick = ::saveBinding, enabled = writable && appliance != null,
                    modifier = Modifier.testTag("nature-cloud-stop-save"),
                ) { Text("連携を保存") }
            }
        },
        dismissButton = {
            TextButton(
                onClick = ::close, enabled = operation != StopSetupOperation.SAVE && operation != StopSetupOperation.REMOVE,
                modifier = Modifier.testTag("nature-cloud-ac-close"),
            ) {
                Text("閉じる")
            }
        },
    )
}

@Composable
internal fun AcControlRouteOptions(compatibleIr: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("操作方式", style = MaterialTheme.typography.titleSmall)
        Text(if (compatibleIr) "0.5℃刻み（互換操作）" else "Nature Homeに登録した操作",
            modifier = Modifier.testTag("nature-ac-control-route-label"), style = LamiTypographyTokens.bodyReadable())
        Text(if (compatibleIr)
            "17.0〜30.0℃を0.5℃刻みで操作します。Nature Remo選択時、温度・風量の変更は互換操作、整数温度での起動と停止はNature Homeに登録した操作を使います。0.5℃を保持する起動は互換操作です。互換操作の変更はNature Home側の表示に反映されません。"
            else "Nature Homeの温度設定を使います。0.5℃刻みは互換操作で利用できます。",
            style = LamiTypographyTokens.bodyReadable())
        OutlinedButton(enabled = enabled, onClick = { onChange(!compatibleIr) },
            modifier = Modifier.fillMaxWidth().testTag("nature-ac-control-route-change")) {
            Text(if (compatibleIr) "Nature Homeの操作に戻す" else "0.5℃刻みで操作する")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> CloudStopPicker(
    title: String,
    items: List<T>,
    selected: T?,
    label: (T) -> String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    itemEnabled: (T) -> Boolean = { true },
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded && enabled,
        onExpandedChange = { expanded = it && enabled },
        modifier = modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = selected?.let(label).orEmpty(),
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            enabled = enabled,
            label = { Text(title) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded && enabled) },
            modifier = Modifier.menuAnchor().fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            items.forEach { item ->
                DropdownMenuItem(text = { Text(label(item)) }, enabled = itemEnabled(item), onClick = {
                    expanded = false
                    onSelect(item)
                })
            }
        }
    }
}

internal fun supportsNatureCloudAcSetup(device: IrRemoteDevice): Boolean {
    val model = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ
    return device.category == model.category && device.remoteModelId == model.id
}

private fun NatureCloudAirConditioner.label(): String =
    listOfNotNull(name, remoteName?.takeIf(String::isNotBlank)).joinToString(" / ")
