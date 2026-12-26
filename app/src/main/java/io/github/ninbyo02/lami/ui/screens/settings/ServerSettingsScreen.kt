package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.laya.AutoRoutingSettings
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.laya.LayaTrialMode
import io.github.ninbyo02.lami.laya.routingServerIdentity
import io.github.ninbyo02.lami.api.SERVER_SELECTION_REQUIRED_MESSAGE
import io.github.ninbyo02.lami.api.ssh.SshTunnels
import io.github.ninbyo02.lami.api.ssh.isSshServerHost
import io.github.ninbyo02.lami.api.ssh.parseSshPairing
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.ServerHost
import io.github.ninbyo02.lami.db.repository.BaseUrlRepository
import io.github.ninbyo02.lami.ui.components.CodexExecutionControl
import io.github.ninbyo02.lami.util.normalizeServerBaseUrl
import io.github.ninbyo02.lami.util.validateUrlFormat
import io.github.ninbyo02.lami.viewmodels.CodexDevelopmentStatus
import io.github.ninbyo02.lami.viewmodels.fetchCodexDevelopmentStatus
import io.github.ninbyo02.lami.viewmodels.CodexExecutionSettings
import io.github.ninbyo02.lami.viewmodels.ReleasableModel
import io.github.ninbyo02.lami.viewmodels.RemoteModelRelease
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import io.github.ninbyo02.lami.viewmodels.fetchAvailableModelsFromServer
import io.github.ninbyo02.lami.viewmodels.parseConnectionUrl
import io.github.ninbyo02.lami.viewmodels.supportsAutoRelease
import io.github.ninbyo02.lami.viewmodels.supportsManualRelease
import io.github.ninbyo02.lami.viewmodels.validateCodexPcConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class ServiceEditorTarget(val host: ServerHost, val endpoint: BaseUrl? = null)
private data class DeleteTarget(val name: String, val action: suspend () -> Unit)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ServerSettingsScreen(navController: NavController, hasActiveRemoteRequest: () -> Boolean) {
    val context = LocalContext.current
    val database = remember(context) { AppDatabase.getDatabase(context) }
    val profiles = remember(database) { ServerProfiles(database) }
    val activeUrl by remember(database) { BaseUrlRepository(database.baseUrlDao()).activeBaseUrl }.collectAsState()
    val preferences = remember(context) { SettingsPreferences(context) }
    val groups by profiles.groups.collectAsState(initial = emptyList())
    val activeProfile by remember(preferences) { preferences.remoteConnectionProfileFlow }.collectAsState(initial = null)
    val autoRouting by remember(preferences) { preferences.autoRoutingSettingsFlow }.collectAsState(initial = AutoRoutingSettings())
    val routingIdentity = activeProfile?.let {
        routingServerIdentity(it.provider, activeUrl)?.takeUnless { _ -> it.codex.isActive(it.provider) }
    }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var addingPc by remember { mutableStateOf(false) }
    var hostEditor by remember { mutableStateOf<ServerHost?>(null) }
    var endpointEditor by remember { mutableStateOf<ServiceEditorTarget?>(null) }
    var pendingSelection by remember { mutableStateOf<BaseUrl?>(null) }
    var releaseTarget by remember { mutableStateOf<ServiceEditorTarget?>(null) }
    var deleteTarget by remember { mutableStateOf<DeleteTarget?>(null) }
    var scanningSetup by remember { mutableStateOf(false) }
    var setupRegistration by remember { mutableStateOf<ServerSetupRegistration?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }

    fun operate(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        notice = ""
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IllegalArgumentException) {
                notice = error.message ?: "入力内容を確認してください"
            } catch (_: Exception) {
                notice = "接続または保存に失敗しました。設定を確認してください。"
            } finally {
                busy = false
            }
        }
    }

    if (!addingPc && hostEditor == null && endpointEditor == null) {
        Scaffold(topBar = { SettingsTopAppBar("サーバー設定") { navController.popBackStack() } }) { padding ->
            LazyColumn(
                state = listState,
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { notice = ""; scanningSetup = true }, enabled = !busy) { Text("QRでPCを追加") }
                        TextButton(onClick = { notice = ""; addingPc = true }, enabled = !busy) { Text("PCを追加") }
                    }
                }
                if (BuildConfig.DEBUG) item {
                    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Laya 自動ルーティング（試験）", style = MaterialTheme.typography.titleMedium)
                            Text(if (LayaChatTrial.mode(context) != LayaTrialMode.OFF && LayaChatTrial.hasPackagedNativeLibraries(context))
                                "Laya試験ランタイムの設定あり（推論成功は別途確認）"
                            else "Laya未準備：分類できない場合はスマホ内LLMのみを候補にします。",
                                style = MaterialTheme.typography.bodySmall)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(autoRouting.enabled, { value ->
                                    operate { preferences.saveAutoRoutingSettings(autoRouting.copy(enabled = value)) }
                                }, enabled = !busy)
                                Text("AUTO（オフの場合は従来の手動選択）")
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(routingIdentity != null && autoRouting.allowedServer == routingIdentity, { value ->
                                    operate {
                                        preferences.saveAutoRoutingSettings(autoRouting.copy(
                                            allowedServer = if (value) routingIdentity else null,
                                        ))
                                    }
                                }, enabled = !busy && autoRouting.enabled && routingIdentity != null)
                                Text("現在のサーバーをAUTO候補にする")
                            }
                            Text("サーバーへの送信は毎回確認。接続先が変われば再許可が必要です。Codex作業モードは会話AUTOの対象外。", style = MaterialTheme.typography.bodySmall)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(autoRouting.includeCodexSubscription, { value ->
                                    operate { preferences.saveAutoRoutingSettings(autoRouting.copy(includeCodexSubscription = value)) }
                                }, enabled = !busy && autoRouting.enabled)
                                Text("開発候補：Codex ChatGPT契約（実行未有効）")
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(autoRouting.includeCodexApi, { value ->
                                    operate { preferences.saveAutoRoutingSettings(autoRouting.copy(includeCodexApi = value)) }
                                }, enabled = !busy && autoRouting.enabled)
                                Text("開発候補：Codex API課金（実行未有効）")
                            }
                            Text("開発候補の設定だけでは認証・課金・リポジトリ変更を許可しません。", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (groups.isEmpty()) item { Text("PCを追加して、利用するサービスを選択してください。") }
                if (groups.isNotEmpty() && activeUrl.isBlank()) {
                    item {
                        Text(RetrofitClient.getLastInitializationState()?.errorMessage ?: SERVER_SELECTION_REQUIRED_MESSAGE)
                    }
                }
                if (activeUrl.isNotBlank()) {
                    item {
                        CodexExecutionControl(
                            settings = activeProfile?.codex ?: CodexExecutionSettings(),
                            supported = activeProfile?.provider?.supportsCodexExecution() == true,
                            busy = busy,
                            onCheckedChange = { value -> operate { preferences.saveCodexEnabled(value) } },
                        )
                    }
                }
                if (notice.isNotBlank()) item { Text(notice) }
                items(groups, key = { it.host.id }) { group ->
                    var developmentStatus by remember(group.host.codexUrl, group.host.codexKey) {
                        mutableStateOf<CodexDevelopmentStatus?>(null)
                    }
                    val viaSsh = isSshServerHost(group.host.address)
                    val addressLabel by produceState(if (viaSsh) "SSH" else group.host.address, group.host.address) {
                        if (viaSsh) value = withContext(Dispatchers.IO) {
                            runCatching { SshTunnels.addressLabel(group.host.address) }.getOrNull() ?: "SSH"
                        }
                    }
                    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(group.host.name, style = MaterialTheme.typography.titleMedium)
                                    if (group.host.name != addressLabel) Text(addressLabel)
                                }
                                TextButton(enabled = !busy, onClick = { notice = ""; hostEditor = group.host }) { Text("PCの編集") }
                            }
                            group.connections.sortedWith(compareBy<BaseUrl> {
                                serverServiceChoices.indexOf(RemoteProvider.fromStorage(it.provider))
                            }.thenBy { it.id }).forEach { endpoint ->
                                val provider = RemoteProvider.fromStorage(endpoint.provider)
                                val endpointUrl = normalizeServerBaseUrl(endpoint.url)
                                val selected = endpoint.isActive && endpointUrl?.trimEnd('/') == activeUrl
                                ListItem(
                                    modifier = Modifier.clickable(enabled = !busy) {
                                        notice = ""
                                        endpointEditor = ServiceEditorTarget(group.host, endpoint)
                                    },
                                    headlineContent = { Text(endpoint.label ?: provider.displayName) },
                                    supportingContent = { Text(endpoint.url, style = MaterialTheme.typography.bodySmall) },
                                    leadingContent = {
                                        RadioButton(
                                            selected = selected,
                                            enabled = !busy && endpointUrl != null && !selected,
                                            onClick = { notice = ""; pendingSelection = endpoint },
                                        )
                                    },
                                    trailingContent = {
                                        if (provider.supportsManualRelease()) {
                                            TextButton(enabled = !busy, onClick = {
                                                releaseTarget = ServiceEditorTarget(group.host, endpoint)
                                            }) { Text("モデル解放") }
                                        } else {
                                            Text("詳細")
                                        }
                                    },
                                )
                            }
                            if (group.host.codexUrl.isNotBlank()) {
                                ListItem(
                                    modifier = Modifier.clickable(enabled = !busy) { notice = ""; hostEditor = group.host },
                                    headlineContent = { Text("CodexのPC接続") },
                                    supportingContent = { Text(group.host.codexUrl, style = MaterialTheme.typography.bodySmall) },
                                )
                                ListItem(
                                    headlineContent = { Text("ChatGPTサブスク開発（プレビュー）") },
                                    supportingContent = {
                                        Text(developmentStatus?.userMessage ?: "現在のCodex接続とは別の経路・実行は未有効")
                                    },
                                    trailingContent = {
                                        TextButton(
                                            enabled = !busy && group.host.codexKey.isNotBlank(),
                                            onClick = {
                                                operate {
                                                    developmentStatus = fetchCodexDevelopmentStatus(
                                                        StrataConnectionSettings(group.host.codexUrl, group.host.codexKey),
                                                    )
                                                }
                                            },
                                        ) { Text("状態確認") }
                                    },
                                )
                            }
                            TextButton(enabled = !busy, onClick = {
                                notice = ""
                                endpointEditor = ServiceEditorTarget(group.host)
                            }) { Text("サービスを追加") }
                        }
                    }
                }
            }
        }
    }

    pendingSelection?.let { endpoint ->
        AlertDialog(
            onDismissRequest = { pendingSelection = null },
            title = { Text("送信先を確認") },
            text = { Text("使用する推論サービス\n${normalizeServerBaseUrl(endpoint.url) ?: endpoint.url}") },
            confirmButton = {
                TextButton(onClick = {
                    pendingSelection = null
                    operate { profiles.selectEndpoint(endpoint) }
                }) { Text("この接続先を使う") }
            },
            dismissButton = { TextButton(onClick = { pendingSelection = null }) { Text("キャンセル") } },
        )
    }

    if (scanningSetup) {
        ServerSetupScannerDialog(
            onRead = { text ->
                scanningSetup = false
                val ssh = parseSshPairing(text)
                if (ssh != null) {
                    operate { setupRegistration = registerSshSetup(ssh) }
                } else {
                    setupRegistration = parseServerSetupQr(text)
                    if (setupRegistration == null) notice = "LAMIのPC登録用QRを確認してください。"
                }
            },
            onDismiss = { scanningSetup = false },
        )
    }

    setupRegistration?.let { setup ->
        ServerSetupServiceDialog(
            setup = setup,
            busy = busy,
            notice = notice,
            onConfirm = { selected ->
                operate {
                    val verified = verifyServerSetupServices(setup, selected)
                    if (verified.isNotEmpty()) profiles.registerFromSetup(setup, verified)
                    val failed = selected - verified.toSet()
                    if (failed.isEmpty()) {
                        setupRegistration = null
                        notice = "${verified.size}件のバックエンドを登録しました。"
                    } else {
                        setupRegistration = setup.copy(services = setup.services - verified.toSet())
                        val failedNames = failed.joinToString("・") { it.provider.displayName }
                        notice = buildString {
                            if (verified.isNotEmpty()) append("${verified.size}件を登録しました。")
                            append("${failedNames}の接続を確認できません。PC側の起動状態とLAN接続を確認してください。")
                        }
                    }
                }
            },
            onDismiss = { setupRegistration = null; notice = "" },
        )
    }

    if (addingPc || hostEditor != null) {
        val saved = hostEditor
        HostEditor(
            host = saved, notice = notice, busy = busy,
            onDismiss = { addingPc = false; hostEditor = null },
            onSave = { name, address, presets, scheme, mode, codexUrl, codexKey ->
                operate {
                    if (saved == null) profiles.addHost(name, address, presets, scheme)
                    else {
                        profiles.saveHost(saved.copy(
                            name = name, address = address, unloadMode = mode.storageValue,
                            codexUrl = codexUrl, codexKey = codexKey,
                        ))
                        scope.launch { profiles.recognizeLegacyYasakaniConnections() }
                    }
                    addingPc = false
                    hostEditor = null
                }
            },
            onCheckCodex = { url, key ->
                operate {
                    val error = validateUrlFormat(url, authenticated = key.isNotBlank()).errorMessage
                    notice = if (error != null) error
                    else if (validateCodexPcConnection(StrataConnectionSettings(url, key))) {
                        "Codexブリッジに接続できました"
                    } else {
                        "Codexブリッジの起動状態、URL、PC接続キーを確認してください"
                    }
                }
            },
            onDelete = saved?.let { host ->
                { deleteTarget = DeleteTarget(host.name) { profiles.deleteHost(host.id); hostEditor = null } }
            },
        )
    }

    endpointEditor?.let { editor ->
        val saved = editor.endpoint
        ServiceEditor(
            target = editor, notice = notice, busy = busy,
            onDismiss = { endpointEditor = null },
            onSave = { endpoint ->
                operate { profiles.saveEndpoint(endpoint); endpointEditor = null }
            },
            onCheck = { provider, url, key ->
                operate {
                    val models = withContext(Dispatchers.IO) {
                        fetchAvailableModelsFromServer(url, provider, StrataConnectionSettings(url, key, exactApiPath = true))
                    }
                    notice = "接続できました（モデル ${models.size} 件）"
                }
            },
            onDelete = saved?.let { endpoint ->
                {
                    deleteTarget = DeleteTarget(endpoint.label ?: RemoteProvider.fromStorage(endpoint.provider).displayName) {
                        profiles.deleteEndpoint(endpoint.id)
                        endpointEditor = null
                    }
                }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("登録を削除") },
            text = { Text("「${target.name}」の接続設定を削除しますか？") },
            confirmButton = { TextButton(onClick = {
                deleteTarget = null
                operate(target.action)
            }) { Text("削除") } },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("キャンセル") } },
        )
    }
    releaseTarget?.let { saved ->
        ModelReleaseDialog(saved, hasActiveRemoteRequest, onDismiss = { releaseTarget = null })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HostEditor(
    host: ServerHost?,
    notice: String,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (String, String, Set<RemoteProvider>, String, LemonadeAutoUnloadMode, String, String) -> Unit,
    onCheckCodex: (String, String) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var name by remember(host) { mutableStateOf(host?.name.orEmpty()) }
    var address by remember(host) { mutableStateOf(host?.address.orEmpty()) }
    var presets by remember(host) { mutableStateOf(emptySet<RemoteProvider>()) }
    var scheme by remember(host) { mutableStateOf("https") }
    var mode by remember(host) { mutableStateOf(LemonadeAutoUnloadMode.fromStorage(host?.unloadMode)) }
    var codexUrl by remember(host) { mutableStateOf(host?.codexUrl.orEmpty()) }
    var codexKey by remember(host) { mutableStateOf(host?.codexKey.orEmpty()) }
    val defaultCodexUrl = runCatching { defaultCodexBridgeUrl(address) }.getOrDefault("")
    val bridgeUrl = codexUrl.trim().ifBlank { defaultCodexUrl.takeIf { codexKey.isNotBlank() }.orEmpty() }
    val bridgeError = bridgeUrl.takeIf(String::isNotBlank)
        ?.let { validateUrlFormat(it, authenticated = codexKey.isNotBlank()).errorMessage }
    ServerEditorLayout(
        title = if (host == null) "PCを追加" else "PCの編集",
        busy = busy,
        canSave = address.isNotBlank() && bridgeError == null,
        onDismiss = onDismiss,
        onSave = { onSave(name, address, presets, scheme, mode, bridgeUrl, codexKey) },
    ) {
        ServerTextField(name, { name = it }, "PCの名前（任意）")
        ServerTextField(address, { address = it }, "IPアドレスまたはホスト名")
        if (host == null) {
            Text("追加するサービス", style = MaterialTheme.typography.titleSmall)
            ServerChoice(scheme, listOf("https", "http"), ::serverSchemeLabel) { scheme = it }
            ServerPresetGrid(serverInferencePresets, presets, multiple = true) { preset ->
                presets = if (preset in presets) presets - preset else presets + preset
            }
        } else {
            Text("PC共通の自動解放", style = MaterialTheme.typography.titleSmall)
            Text("Ollama・Lemonade・LM Studio", style = MaterialTheme.typography.bodySmall)
            ServerChoice(mode, LemonadeAutoUnloadMode.entries, ::unloadModeLabel) { mode = it }
            Text("CodexのPC接続（任意）", style = MaterialTheme.typography.titleSmall)
            Text("PCにLAMI Codexブリッジをセットアップし、発行されたキーを入力します。",
                style = MaterialTheme.typography.bodySmall)
            ServerTextField(codexUrl, { codexUrl = it }, "CodexブリッジURL", placeholder = defaultCodexUrl)
            ServerTextField(codexKey, { codexKey = it }, "PC接続キー", secret = true)
            bridgeError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = !busy && bridgeError == null && bridgeUrl.isNotBlank() && codexKey.isNotBlank(),
                    onClick = { onCheckCodex(bridgeUrl, codexKey.trim()) }) { Text("Codexの接続を確認") }
                onDelete?.let { TextButton(onClick = it, enabled = !busy) { Text("PCの登録を削除") } }
            }
        }
        if (notice.isNotBlank()) Text(notice)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServiceEditor(
    target: ServiceEditorTarget,
    notice: String,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (BaseUrl) -> Unit,
    onCheck: (RemoteProvider, String, String) -> Unit,
    onDelete: (() -> Unit)?,
) {
    val saved = target.endpoint
    val originalProvider = RemoteProvider.fromStorage(saved?.provider)
    val address = saved?.let {
        val storedUrl = parseConnectionUrl(it.url) ?: return@let null
        if (originalProvider.usesOpenAiCompatibleApi() && !it.exactApiPath) {
            parseConnectionUrl(originalProvider.toOpenAiCompatibleConfig(storedUrl.toString()).baseUrl)
        } else storedUrl
    }
    var provider by remember(target) { mutableStateOf(originalProvider) }
    var name by remember(target) { mutableStateOf(saved?.label.orEmpty()) }
    var scheme by remember(target) { mutableStateOf(address?.scheme ?: "https") }
    var port by remember(target) { mutableStateOf(address?.port?.toString() ?: provider.defaultPort?.toString().orEmpty()) }
    var path by remember(target) { mutableStateOf(address?.encodedPath?.trimEnd('/')?.ifEmpty { "/" } ?: provider.defaultApiPath) }
    var key by remember(target) { mutableStateOf(saved?.apiKey.orEmpty()) }
    var mode by remember(target) { mutableStateOf(saved?.unloadMode?.let(LemonadeAutoUnloadMode::fromStorage)) }
    val preview = runCatching { serverServiceUrl(target.host.address, scheme, port, path) }
    val url = preview.getOrNull()
    val connectionError = if (url == null) preview.exceptionOrNull()?.message else
        validateUrlFormat(url, authenticated = key.isNotBlank()).errorMessage
    val canConnect = url != null && connectionError == null
    ServerEditorLayout(
        title = if (saved == null) "サービスを追加" else "サービスの詳細",
        busy = busy,
        canSave = canConnect,
        onDismiss = onDismiss,
        onSave = {
            onSave((saved ?: BaseUrl(url = "")).copy(
                hostId = target.host.id, provider = provider.storageValue, url = requireNotNull(url),
                label = name, apiKey = key, exactApiPath = true,
                unloadMode = mode?.storageValue?.takeIf { provider.supportsAutoRelease() },
            ))
        },
    ) {
        Text(target.host.name, style = MaterialTheme.typography.titleSmall)
        ServerPresetGrid(serverServiceChoices, setOf(provider), multiple = false) { selected ->
            if (saved == null || port == provider.defaultPort?.toString().orEmpty()) {
                port = selected.defaultPort?.toString().orEmpty()
            }
            if (saved == null || path == provider.defaultApiPath) path = selected.defaultApiPath
            provider = selected
        }
        ServerTextField(name, { name = it }, "サービス名（任意）", placeholder = provider.displayName)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val inlinePath = maxWidth >= 320.dp * LocalDensity.current.fontScale
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ServerChoice(scheme, listOf("https", "http"), ::serverSchemeLabel) { scheme = it }
                    ServerTextField(port, { port = it }, "ポート", modifier = Modifier.weight(1f), numeric = true,
                        placeholder = provider.defaultPort?.toString().orEmpty())
                    if (inlinePath) ServerTextField(path, { path = it }, "APIパス", modifier = Modifier.weight(1.6f))
                }
                if (!inlinePath) ServerTextField(path, { path = it }, "APIパス")
            }
        }
        ServerTextField(key, { key = it }, "接続キー（任意）", secret = true)
        url?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        connectionError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (provider.supportsAutoRelease()) {
            val configured = LemonadeAutoUnloadMode.fromStorage(target.host.unloadMode)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("自動解放", modifier = Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.titleSmall)
                ServerChoice(mode, listOf(null) + LemonadeAutoUnloadMode.entries, { choice ->
                    val selectedMode = choice ?: configured
                    val label = if (provider == RemoteProvider.LM_STUDIO && selectedMode == LemonadeAutoUnloadMode.AFTER_RESPONSE) {
                        "アイドル1秒後"
                    } else unloadModeLabel(selectedMode)
                    if (choice == null) "PC共通（$label）" else label
                }) { mode = it }
            }
            if (provider == RemoteProvider.LM_STUDIO) {
                Text("自動解放はAPIから自動ロードされたモデルに適用されます。", style = MaterialTheme.typography.bodySmall)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = !busy && canConnect, onClick = { onCheck(provider, requireNotNull(url), key.trim()) }) {
                Text("接続を確認")
            }
            TextButton(enabled = !busy, onClick = { port = provider.defaultPort?.toString().orEmpty(); path = provider.defaultApiPath }) {
                Text("ポートとパスを標準に戻す")
            }
            onDelete?.let { TextButton(onClick = it, enabled = !busy) { Text("登録を削除") } }
        }
        if (notice.isNotBlank()) Text(notice)
    }
}

@Composable
private fun ServerPresetGrid(
    choices: List<RemoteProvider>, checked: Set<RemoteProvider>, multiple: Boolean,
    onChoose: (RemoteProvider) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 300.dp * LocalDensity.current.fontScale) 2 else 1
        Column(Modifier.fillMaxWidth()) {
            choices.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { choice ->
                        val selected = choice in checked
                        val action = if (multiple) {
                            Modifier.toggleable(selected, role = Role.Checkbox) { onChoose(choice) }
                        } else {
                            Modifier.selectable(selected, role = Role.RadioButton) { onChoose(choice) }
                        }
                        Row(
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).then(action).padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (multiple) Checkbox(selected, onCheckedChange = null) else RadioButton(selected, onClick = null)
                            Column {
                                Text(choice.displayName, style = MaterialTheme.typography.bodyMedium)
                                if (multiple) {
                                    Text(choice.defaultPort.toString(), style = MaterialTheme.typography.bodySmall)
                                } else if (choice == RemoteProvider.OPENAI_COMPATIBLE) {
                                    Text("カスタム", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    if (row.size < columns) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun ServerEditorLayout(
    title: String,
    busy: Boolean,
    canSave: Boolean,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler { if (!busy) onDismiss() }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = { SettingsTopAppBar(title) { if (!busy) onDismiss() } },
        bottomBar = {
            Surface(tonalElevation = 2.dp) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss, enabled = !busy) { Text("キャンセル") }
                    Button(onClick = onSave, enabled = !busy && canSave) { Text(if (busy) "処理中…" else "保存") }
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

@Composable
private fun ModelReleaseDialog(target: ServiceEditorTarget, hasActiveRemoteRequest: () -> Boolean, onDismiss: () -> Unit) {
    val endpoint = requireNotNull(target.endpoint)
    val provider = RemoteProvider.fromStorage(endpoint.provider)
    val controller = remember(target) {
        RemoteModelRelease(
            provider, endpoint.url, StrataConnectionSettings(endpoint.url, endpoint.apiKey.orEmpty(), endpoint.exactApiPath),
            StrataConnectionSettings(target.host.codexUrl, target.host.codexKey),
        )
    }
    val scope = rememberCoroutineScope()
    var models by remember(target) { mutableStateOf<List<ReleasableModel>>(emptyList()) }
    var selected by remember(target) { mutableStateOf<String?>(null) }
    var sleeping by remember(target) { mutableStateOf(false) }
    var busy by remember(target) { mutableStateOf(true) }
    var status by remember(target) { mutableStateOf("モデルの状態を確認中…") }

    suspend fun refreshModels() {
        val state = controller.readState()
        models = state.models
        sleeping = state.sleeping
        selected = models.singleOrNull()?.takeUnless { it.busy }?.id
    }

    LaunchedEffect(controller) {
        try {
            refreshModels()
            status = when {
                sleeping -> "vLLMはスリープ中です"
                models.isEmpty() -> "ロード済みのモデルはありません"
                else -> ""
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            status = error.message ?: "モデルの状態を確認できませんでした"
        } finally {
            busy = false
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("モデルを解放") },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text("${target.host.name} · ${endpoint.label ?: provider.displayName}")
                if (provider == RemoteProvider.LM_STUDIO) {
                    Text("他のアプリの生成も完了してから解放してください。", style = MaterialTheme.typography.bodySmall)
                }
                if (provider == RemoteProvider.YASAKANI) {
                    Text("Codexの作業中は、完了後に解放します。", style = MaterialTheme.typography.bodySmall)
                }
                if (provider == RemoteProvider.VLLM) {
                    Text("スリープするとサーバー全体のモデルがVRAMから退避します。", style = MaterialTheme.typography.bodySmall)
                }
                models.forEach { model ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected == model.id, { selected = model.id }, enabled = !busy && !model.busy)
                        Text(if (model.busy) "${model.id}（使用中または固定）" else model.id)
                    }
                }
                if (status.isNotBlank()) Text(status)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && (sleeping || selected != null), onClick = {
                val waking = sleeping
                val model = selected
                if (!waking && model == null) return@TextButton
                if (!waking && provider != RemoteProvider.YASAKANI &&
                    (endpoint.isActive || provider == RemoteProvider.LM_STUDIO) && hasActiveRemoteRequest()
                ) {
                    status = "LAMIの生成が終わってから解放してください。"
                    return@TextButton
                }
                busy = true
                status = if (waking) "復帰の完了を待っています…" else "解放要求を送信中…"
                scope.launch {
                    try {
                        if (waking) {
                            val complete = controller.wakeVllm()
                            refreshModels()
                            status = if (complete) "復帰済み" else "サーバーで復帰の完了を待っています"
                        } else {
                            val complete = controller.release(requireNotNull(model)) {
                                status = "解放の完了を待っています…"
                            }
                            if (complete) {
                                models = models.filterNot { it.id == model }
                                sleeping = provider == RemoteProvider.VLLM
                                status = if (sleeping) "vLLMはスリープ中です" else "解放済み"
                            } else {
                                status = "サーバーで解放の完了を待っています"
                            }
                            selected = null
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        status = error.message ?: if (waking) "モデルを復帰できませんでした" else "モデルを解放できませんでした"
                    } finally {
                        busy = false
                    }
                }
            }) {
                Text(when {
                    sleeping -> "復帰する"
                    provider == RemoteProvider.VLLM -> "スリープする"
                    else -> "解放する"
                })
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}

private fun unloadModeLabel(mode: LemonadeAutoUnloadMode): String =
    if (mode == LemonadeAutoUnloadMode.OFF) "サーバーの設定に従う" else mode.displayName

private fun serverSchemeLabel(scheme: String): String = if (scheme == "http") "HTTP（ローカル）" else "HTTPS"

@Composable
private fun <T> ServerChoice(value: T, choices: List<T>, label: (T) -> String, onChange: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        TextButton(onClick = { expanded = true }) { Text("${label(value)} ▾") }
        DropdownMenu(expanded, { expanded = false }) {
            choices.forEach { choice ->
                DropdownMenuItem(text = { Text(label(choice)) }, onClick = { expanded = false; onChange(choice) })
            }
        }
    }
}

@Composable
private fun ServerTextField(
    value: String, onChange: (String) -> Unit, label: String,
    modifier: Modifier = Modifier.fillMaxWidth(), placeholder: String = "", secret: Boolean = false, numeric: Boolean = false,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, modifier = modifier, singleLine = true,
        placeholder = { if (placeholder.isNotEmpty()) Text(placeholder) },
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = when {
            secret -> KeyboardType.Password
            numeric -> KeyboardType.Number
            else -> KeyboardType.Uri
        }),
    )
}
