package io.github.ninbyo02.lami.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.graphics.Shape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.ninbyo02.lami.viewmodels.CodexExecutionSettings
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.tts.LiveVoicePlaybackState
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.viewmodels.LamiState
import io.github.ninbyo02.lami.viewmodels.LamiStatus
import io.github.ninbyo02.lami.viewmodels.ModelCapability
import io.github.ninbyo02.lami.viewmodels.ModelInfo
import io.github.ninbyo02.lami.viewmodels.ModelInputCapabilities
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow

import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

enum class ModelCheckState { IDLE, CHECKING, VERIFIED, FAILED, UNSUPPORTED }

data class VideoCheckUi(
    val state: ModelCheckState = ModelCheckState.IDLE,
    val reason: String? = null,
    val onCheck: (() -> Unit)? = null,
    val audioState: ModelCheckState? = null,
    val audioReason: String? = null,
    val audioAvailable: Boolean? = null,
)

data class ModelToolCheckUi(
    val status: String,
    val state: ModelCheckState,
    val reason: String?,
    val showBadge: Boolean,
    val onCheck: (() -> Unit)?,
)

internal val LocalLamiAvatarPlayback = staticCompositionLocalOf<StateFlow<LiveVoicePlaybackState>?> { null }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun LamiAvatar(
    baseUrl: String,
    selectedModel: String?,
    lastError: String?,
    lamiStatus: LamiStatus = LamiStatus.CONNECTING,
    lamiState: LamiState,
    availableModels: List<ModelInfo> = emptyList(),
    modifier: Modifier = Modifier,
    avatarShape: Shape = LamiAvatarShape,
    backgroundColor: Color? = null,
    initialAvatarSize: Dp = 36.dp,
    minAvatarSize: Dp = 32.dp,
    maxAvatarSize: Dp = 64.dp,
    onSelectModel: (String) -> Unit = {},
    onNavigateSettings: (() -> Unit)? = null,
    selectedInferenceTarget: InferenceTarget = InferenceTarget.SERVER,
    onSelectInferenceTarget: (InferenceTarget) -> Unit = {},
    localInferenceAvailable: Boolean? = null,
    localInferenceEngineState: LocalInferenceEngineState = LocalInferenceEngineState.UNINITIALIZED,
    debugOverlayEnabled: Boolean = true,
    syncEpochMs: Long = 0L,
    openControlRequestKey: Int = 0,
    localBaseModelDisplayName: String? = null,
    modelInputCapabilities: ModelInputCapabilities? = null,
    videoCheck: VideoCheckUi? = null,
    modelToolCheck: ModelToolCheckUi? = null,
    modelCheckHistoryContent: (@Composable () -> Unit)? = null,
    onLightErrorCycleFinished: (() -> Unit)? = null,
    localModelPath: String? = null,
    showMuteMask: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    val selectModelAndKeepSheetOpen: (String) -> Unit = { modelName ->
        onSelectModel(modelName)
        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
    }
    var showSheet by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val settingsPreferences = remember(context) { SettingsPreferences(context) }
    val animationsEnabled by settingsPreferences.characterAnimationEnabledFlow.collectAsState(initial = true)
    val voicePlayback = LocalLamiAvatarPlayback.current?.collectAsState()
    val mouthFrameProvider: ((SpriteMouthFrames) -> Int?)? = remember(voicePlayback, animationsEnabled) {
        voicePlayback?.let { state ->
            { frames: SpriteMouthFrames -> frames.frameForPlayback(state.value, animationsEnabled) }
        }
    }
    val speechStatus by remember(voicePlayback) {
        derivedStateOf {
            val playback = voicePlayback?.value
            when {
                playback?.output == null -> null
                playback.isSentencePause -> LamiStatus.READY
                else -> LamiStatus.TALKING
            }
        }
    }
    val speechPlaying = speechStatus != null
    val waitingForVoice = voicePlayback != null && !speechPlaying && lamiStatus != LamiStatus.ERROR &&
        (lamiState == LamiState.Thinking || lamiState is LamiState.Speaking ||
            lamiStatus == LamiStatus.THINKING || lamiStatus == LamiStatus.TALKING)
    val avatarStatus = speechStatus ?: if (waitingForVoice) LamiStatus.THINKING else lamiStatus
    val showErrorAnimation = avatarStatus == LamiStatus.ERROR
    val avatarState = when {
        waitingForVoice -> LamiState.Thinking
        speechPlaying || showErrorAnimation -> LamiState.Idle
        else -> lamiState
    }
    val remoteProfile by remember(settingsPreferences) { settingsPreferences.remoteConnectionProfileFlow }
        .collectAsState(initial = null)
    val remoteProvider = remoteProfile?.provider ?: RemoteProvider.OLLAMA
    val codexSettings = remoteProfile?.codex ?: CodexExecutionSettings()
    val connectionSettings = remoteProfile?.connection ?: StrataConnectionSettings()
    var replacementEnabled by rememberSaveable { mutableStateOf(true) }
    // 左上アバターもセンターと同じ Ready アニメになるよう既定は true
    var blinkEffectEnabled by rememberSaveable { mutableStateOf(true) }
    val minSizeDp = minAvatarSize.value.roundToInt().dp
    val avatarSize = initialAvatarSize.value.roundToInt().dp
        .coerceIn(minSizeDp, maxAvatarSize.value.roundToInt().dp)
    var lastUpdated by rememberSaveable { mutableStateOf("") }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val formatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    val initializationMessage = RetrofitClient.getLastInitializationState()?.errorMessage
    val debugEnabled = BuildConfig.DEBUG
    val outlineColor = MaterialTheme.colorScheme.outline
    val resolvedBackgroundColor = resolveLamiSpriteBackgroundColor(
        state = avatarState,
        backgroundColor = backgroundColor,
    )
    val avatarStatusState = rememberUpdatedState(avatarStatus)
    val controlUiText = remember(
        selectedInferenceTarget,
        baseUrl,
        lamiStatus,
        availableModels,
    ) {
        resolveLamiControlUiText(
            selectedInferenceTarget = selectedInferenceTarget,
            baseUrl = baseUrl,
            lamiStatus = lamiStatus,
            availableModels = availableModels,
        )
    }
    val connectionMeasurement by produceState<ConnectionMeasurement?>(
        initialValue = null,
        showSheet,
        baseUrl,
        lamiStatus,
        selectedInferenceTarget,
        remoteProvider,
        connectionSettings,
    ) {
        value = null
        if (showSheet && selectedInferenceTarget == InferenceTarget.SERVER && baseUrl.isNotBlank()) {
            value = ConnectionMeasurement(
                latencyMs = measureConnectionLatency(baseUrl, remoteProvider, connectionSettings),
                checkedAtEpochMs = System.currentTimeMillis(),
            )
        }
    }
    val latencyMs = connectionMeasurement?.latencyMs
    val connectionLabel = if (selectedInferenceTarget == InferenceTarget.SERVER && baseUrl.isNotBlank()) {
        connectionMeasurementLabel(connectionMeasurement)
    } else {
        controlUiText.connectionLabel
    }
    val connectionLastUpdated = connectionMeasurement?.let { formatter.format(Date(it.checkedAtEpochMs)) } ?: lastUpdated
    val latencyQualityLevel = remember(latencyMs) { latencyMsToQualityLevel(latencyMs) }
    val latencyText = remember(latencyMs) { formatLatencyText(latencyMs) }
    LaunchedEffect(baseUrl, selectedModel, lastError, initializationMessage) {
        lastUpdated = formatter.format(Date())
    }
    LaunchedEffect(openControlRequestKey) {
        if (openControlRequestKey > 0) {
            showSheet = true
        }
    }

    Box(
        modifier = modifier
            .size(avatarSize)
            // 背景色の責務はアバター側に統一して外部依存を減らす
            .background(resolvedBackgroundColor, avatarShape)
            .clip(avatarShape)
            .combinedClickable(
                role = Role.Button,
                onClick = {
                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                    showSheet = true
                }
            )
            .semantics {
                contentDescription = "Lami コントロールを開く"
                if (showMuteMask) stateDescription = "音声出力ミュート中"
            }
            .then(
                if (debugEnabled && debugOverlayEnabled) {
                    Modifier.border(1.dp, outlineColor)
                } else {
                    Modifier
                }
            )
    ) {
        val adjustedOffsetDp = headerAvatarSpriteOffsetDp(avatarSize, minSizeDp)
        LamiStatusSprite(
            status = avatarStatusState,
            lamiState = avatarState,
            layout = headerAvatarLayout(avatarSize),
            modifier = Modifier
                .offset(x = adjustedOffsetDp)
                .fillMaxWidth()
                .drawWithContent { drawContent() },
            options = LamiStatusSpriteOptions(
                animationsEnabled = animationsEnabled,
                replacementEnabled = replacementEnabled,
                blinkEffectEnabled = blinkEffectEnabled,
                debugOverlayEnabled = debugOverlayEnabled,
                onLightErrorCycleFinished = onLightErrorCycleFinished,
                showMuteMask = showMuteMask,
            ),
            frameOverrides = LamiStatusSpriteFrameOverrides(mouthFrameIndexProvider = mouthFrameProvider),
            // Streaming text updates must not restart the speech or thinking loop.
            syncEpochMs = if (speechPlaying || waitingForVoice) 0L else syncEpochMs,
            lastError = lastError.takeIf { showErrorAnimation },
        )
        if (debugEnabled && debugOverlayEnabled) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val centerX = size.width / 2f
                val centerY = size.height / 2f
                val offsetDx = adjustedOffsetDp.toPx()
                val shiftedCenterX = centerX + offsetDx
                val strokeWidth = 1.dp.toPx()
                drawLine(
                    color = outlineColor,
                    start = Offset(centerX, 0f),
                    end = Offset(centerX, size.height),
                    strokeWidth = strokeWidth,
                )
                drawLine(
                    color = outlineColor,
                    start = Offset(shiftedCenterX, 0f),
                    end = Offset(shiftedCenterX, size.height),
                    strokeWidth = strokeWidth,
                )
                drawLine(
                    color = outlineColor,
                    start = Offset(0f, centerY),
                    end = Offset(size.width, centerY),
                    strokeWidth = strokeWidth,
                )
            }
        }
        if (showSheet) {
            val activeModelName = when (selectedInferenceTarget) {
                InferenceTarget.LOCAL -> localBaseModelDisplayName
                InferenceTarget.SERVER -> selectedModel
            }?.takeIf { it.isNotBlank() }
            val activeModelCapabilities = modelInputCapabilities ?: if (selectedInferenceTarget == InferenceTarget.SERVER) {
                availableModels.firstOrNull { it.name == selectedModel }?.capabilities
            } else {
                null
            }
            ModalBottomSheet(
                sheetState = sheetState,
                onDismissRequest = { showSheet = false }
            ) {
                val localInference = selectedInferenceTarget == InferenceTarget.LOCAL
                val localResources = if (localInference) rememberLocalDeviceResources(localModelPath) else null
                val sheetMaxHeight = LocalConfiguration.current.screenHeightDp.dp * 0.94f
                val listState: LazyListState = rememberLazyListState()
                val scope = rememberCoroutineScope()
                var searchQuery by rememberSaveable { mutableStateOf("") }
                val lamiSheetBg = MaterialTheme.colorScheme.surface
                val filteredModels by remember(availableModels, searchQuery) {
                    derivedStateOf {
                        availableModels.filter { model ->
                            searchQuery.isBlank() || model.name.contains(searchQuery, ignoreCase = true)
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = sheetMaxHeight),
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        state = listState,
                        // 上下の視認性を維持しつつ、初期表示でより多くの項目を見せるため最小限に詰める
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        // シート先頭・末尾の余白のみ半歩だけ縮め、一覧の操作範囲を広げる
                        contentPadding = PaddingValues(start = 24.dp, top = 0.dp, end = 24.dp, bottom = 14.dp)
                    ) {
                        stickyHeader {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(lamiSheetBg)
                                    .padding(top = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "Lami コントロール",
                                        modifier = Modifier.padding(start = 20.dp),
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = if (selectedInferenceTarget == InferenceTarget.SERVER)
                                        "${remoteProvider.displayName} ／ ${activeModelName ?: "未選択"}"
                                    else activeModelName ?: "未選択",
                                    modifier = Modifier.padding(horizontal = 20.dp),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        color = MaterialTheme.colorScheme.onSurface,
                                        fontWeight = FontWeight.Medium,
                                        lineHeight = 18.sp,
                                        letterSpacing = 0.sp,
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (activeModelName != null) {
                                    ModelCapabilitiesSummary(
                                        modelName = activeModelName,
                                        capabilities = activeModelCapabilities ?: ModelInputCapabilities(),
                                        videoCheck = videoCheck,
                                        modelToolCheck = modelToolCheck,
                                        modelCheckHistoryContent = modelCheckHistoryContent,
                                        modifier = Modifier.padding(horizontal = 20.dp),
                                    )
                                }
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                        }
                        }
                    item {
                        ConnectionSummaryStatusRow(
                            label = "接続状態",
                            value = connectionLabel,
                            valueStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.Medium,
                                letterSpacing = 0.sp,
                            ),
                            latencyText = latencyText,
                            qualityLevel = latencyQualityLevel,
                            showLatency = selectedInferenceTarget == InferenceTarget.SERVER && baseUrl.isNotBlank(),
                        )
                    }
                    if (selectedInferenceTarget == InferenceTarget.SERVER) {
                        item {
                            CodexExecutionControl(
                                settings = codexSettings,
                                supported = remoteProvider.supportsCodexExecution(),
                                busy = lamiState != LamiState.Idle,
                                onCheckedChange = { enabled -> scope.launch { settingsPreferences.saveCodexEnabled(enabled) } },
                            )
                        }
                    }
                    item {
                        StatusInfoItem(
                            label = "推論サーバー",
                            value = controlUiText.destinationLabel,
                            valueStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.Normal,
                                letterSpacing = 0.sp,
                            ),
                        )
                    }
                    if (localResources != null) {
                        item { LocalDeviceResourceStatus(localResources.value) }
                    }
                    val yasakaniUrl = connectionSettings.baseUrl.ifBlank { baseUrl }
                    if (remoteProvider == RemoteProvider.YASAKANI && yasakaniUrl.isNotBlank()) {
                        item {
                            if (localInference) {
                                CollapsibleYasakaniStatus(yasakaniUrl, connectionSettings)
                            } else {
                                YasakaniResourceStatus(yasakaniUrl, connectionSettings)
                            }
                        }
                    }
                    item {
                        StatusInfoItem(
                            label = "最終更新",
                            value = connectionLastUpdated,
                            valueStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.Normal,
                                letterSpacing = 0.sp,
                            ),
                        )
                    }
                    if (localInferenceAvailable != null) {
                        item {
                            StatusInfoItem(
                                label = "ローカルモデル",
                                value = if (localInferenceAvailable) "利用可能" else "未設定",
                                valueStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                    lineHeight = 20.sp,
                                    fontWeight = FontWeight.Normal,
                                    letterSpacing = 0.sp,
                                ),
                            )
                        }
                        item {
                            StatusInfoItem(
                                label = "ローカル推論エンジン",
                                value = when (localInferenceEngineState) {
                                    LocalInferenceEngineState.UNINITIALIZED ->
                                        if (localResources?.value?.loadedContext != null) "利用可能" else "未初期化"
                                    LocalInferenceEngineState.PREPARING -> "準備中"
                                    LocalInferenceEngineState.READY -> "利用可能"
                                    LocalInferenceEngineState.ERROR -> "エラー"
                                },
                                valueStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                    lineHeight = 20.sp,
                                    fontWeight = FontWeight.Normal,
                                    letterSpacing = 0.sp,
                                ),
                            )
                        }
                        item {
                            InferenceTargetSelectorRow(
                                selectedTarget = selectedInferenceTarget,
                                isLocalTargetEnabled = localInferenceAvailable,
                                onSelectTarget = onSelectInferenceTarget,
                            )
                        }
                    }
                    item {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = controlUiText.modelListTitle,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            )
                            if (controlUiText.showModelSearch) {
                                LamiControlSearchPill(
                                    value = searchQuery,
                                    lamiSheetBg = lamiSheetBg,
                                    onValueChange = { query -> searchQuery = query },
                                    onClear = { searchQuery = "" },
                                    onSearch = { scope.launch { listState.animateScrollToItem(0) } },
                                )
                            }
                        }
                    }
                    val modelListMessage = controlUiText.modelListMessage
                    if (modelListMessage != null) {
                        item { Text(modelListMessage) }
                    } else if (filteredModels.isEmpty()) {
                        item { Text("モデルを取得できませんでした") }
                    } else {
                        items(filteredModels, key = { model -> model.name }) { model ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    // 行の圧迫感を避けながら縦密度を半歩だけ上げる
                                    .padding(vertical = 1.dp)
                                    .selectable(
                                        selected = selectedModel == model.name,
                                        onClick = {
                                            selectModelAndKeepSheetOpen(model.name)
                                        },
                                        role = Role.RadioButton
                                    )
                                    .semantics {
                                        contentDescription = "モデル ${model.name} を選択"
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = selectedModel == model.name,
                                    onClick = null,
                                    modifier = Modifier.semantics { contentDescription = "モデル ${model.name}" }
                                )
                                Text(
                                    text = model.name,
                                    modifier = Modifier
                                        .weight(1f)
                                        // ラジオボタンとの可読性を保ちつつ、モデル名の実効横幅を優先する
                                        .padding(start = 4.dp, end = 0.dp),
                                    maxLines = Int.MAX_VALUE,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = FontWeight.Normal,
                                        lineHeight = 18.sp,
                                    ),
                                )
                            }
                        }
                    }
                    item { Spacer(modifier = Modifier.height(8.dp)) }
                    if (controlUiText.showSettingsButton) {
                        item {
                            TextButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    onNavigateSettings?.invoke()
                                    showSheet = false
                                }
                            ) {
                                Text("設定画面へ移動")
                            }
                        }
                    }
                    }
                }
            }
        }
    }
}

enum class InferenceTarget {
    SERVER,
    LOCAL,
}

enum class LocalInferenceEngineState {
    UNINITIALIZED,
    PREPARING,
    READY,
    ERROR,
}

internal data class LamiControlUiText(
    val connectionLabel: String,
    val destinationLabel: String,
    val modelListTitle: String,
    val modelListMessage: String?,
    val showModelSearch: Boolean,
    val showSettingsButton: Boolean,
)

internal fun resolveLamiControlUiText(
    selectedInferenceTarget: InferenceTarget,
    baseUrl: String,
    lamiStatus: LamiStatus,
    availableModels: List<ModelInfo>,
): LamiControlUiText {
    val normalizedBaseUrl = baseUrl.trim()
    if (selectedInferenceTarget == InferenceTarget.LOCAL) {
        return LamiControlUiText(
            connectionLabel = "ローカルモード",
            destinationLabel = "ローカル推論",
            modelListTitle = "利用可能なモデル",
            modelListMessage = "ローカルモードではサーバーモデルを使用しません",
            showModelSearch = false,
            showSettingsButton = false,
        )
    }
    if (normalizedBaseUrl.isBlank()) {
        return LamiControlUiText(
            connectionLabel = "サーバー未設定",
            destinationLabel = "なし",
            modelListTitle = "利用可能なモデル",
            modelListMessage = "サーバーが登録されていません",
            showModelSearch = false,
            showSettingsButton = true,
        )
    }

    val hasAvailableModels = availableModels.isNotEmpty()
    val connectionFailed = !hasAvailableModels && (
        lamiStatus == LamiStatus.DEGRADED ||
            lamiStatus == LamiStatus.OFFLINE ||
            lamiStatus == LamiStatus.ERROR
        )
    val connectionLabel = when {
        hasAvailableModels -> "接続OK"
        lamiStatus == LamiStatus.CONNECTING -> "接続中"
        lamiStatus == LamiStatus.READY ||
            lamiStatus == LamiStatus.THINKING ||
            lamiStatus == LamiStatus.TALKING ||
            lamiStatus == LamiStatus.NO_MODELS -> "接続OK"
        else -> "接続失敗"
    }
    return LamiControlUiText(
        connectionLabel = connectionLabel,
        destinationLabel = normalizedBaseUrl,
        modelListTitle = "利用可能なモデル",
        modelListMessage = when {
            hasAvailableModels -> null
            lamiStatus == LamiStatus.NO_MODELS -> "利用可能なモデルがありません"
            else -> "モデルを取得できませんでした"
        },
        showModelSearch = hasAvailableModels,
        showSettingsButton = connectionFailed,
    )
}


@Composable
private fun ModelCapabilitiesSummary(
    modelName: String,
    capabilities: ModelInputCapabilities,
    videoCheck: VideoCheckUi?,
    modelToolCheck: ModelToolCheckUi?,
    modelCheckHistoryContent: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var showDetails by rememberSaveable(modelName) { mutableStateOf(false) }
    val supportedLabels = ModelCapability.entries
        .filter { capability ->
            if (capability == ModelCapability.TOOLS && modelToolCheck != null) modelToolCheck.showBadge
            else capabilities[capability] == true
        }
        .joinToString(" · ") { it.label }
        .ifEmpty {
            if (ModelCapability.entries.any { capabilities[it] == null }) "対応情報は未確認" else "対応項目なし"
        }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = "モデルの対応項目を表示",
                onClick = { showDetails = true },
            ),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = supportedLabels,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "詳細",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    if (showDetails) {
        AlertDialog(
            onDismissRequest = { showDetails = false },
            title = { Text("モデルの対応項目") },
            text = {
                ModelCapabilitiesDetails(capabilities, videoCheck, modelToolCheck, modelCheckHistoryContent)
            },
            confirmButton = { TextButton(onClick = { showDetails = false }) { Text("閉じる") } },
        )
    }
}

@Composable
private fun ModelCapabilitiesDetails(
    capabilities: ModelInputCapabilities,
    videoCheck: VideoCheckUi?,
    toolCheck: ModelToolCheckUi?,
    modelCheckHistoryContent: (@Composable () -> Unit)? = null,
) {
    val videoExplanation = capabilities.reasons[ModelCapability.VIDEO]
    val videoAudioAvailable = when {
        capabilities.video == false || videoCheck?.audioState == ModelCheckState.UNSUPPORTED -> false
        videoCheck?.audioState == ModelCheckState.VERIFIED -> true
        else -> videoCheck?.audioAvailable
    }
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ModelCapability.entries.forEach { capability ->
                val label = when (capability) {
                    ModelCapability.TEXT -> "テキスト"
                    ModelCapability.IMAGE -> "画像"
                    ModelCapability.AUDIO -> "音声"
                    ModelCapability.VIDEO -> "動画の映像"
                    ModelCapability.TOOLS -> "モデルの関数呼び出し"
                }
                val status = toolCheck?.status.takeIf { capability == ModelCapability.TOOLS }
                    ?: capabilityAvailabilityLabel(capabilities[capability])
                ModelCapabilityStatusRow(label, status, MaterialTheme.typography.bodyMedium)
                if (capability == ModelCapability.VIDEO) {
                    if (videoCheck == null && videoExplanation != null) {
                        ModelCheckDescription(videoExplanation)
                    }
                    ModelCapabilityStatusRow(
                        "動画の音声トラック",
                        capabilityAvailabilityLabel(videoAudioAvailable),
                        MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        if (videoCheck != null || toolCheck != null) {
            HorizontalDivider()
            ModelCheckButtons(videoCheck, toolCheck)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("確認結果", style = MaterialTheme.typography.labelLarge)
                videoCheck?.let {
                    ModelCheckProgress(
                        "動画の映像", it.state,
                        it.reason ?: videoExplanation.takeIf { capabilities.video == true },
                    )
                    val audioState = when {
                        capabilities.video == false -> ModelCheckState.UNSUPPORTED
                        it.audioState != null -> it.audioState
                        videoAudioAvailable == false -> ModelCheckState.UNSUPPORTED
                        else -> ModelCheckState.IDLE
                    }
                    ModelCheckProgress(
                        label = "動画の音声トラック",
                        state = audioState,
                        reason = it.audioReason,
                        explanation = "サンプル動画から音声を取り出し、発話を聞き取れるか確認します。",
                    )
                }
                toolCheck?.let {
                    ModelCheckProgress(
                        label = "関数呼び出し",
                        state = it.state,
                        reason = it.reason,
                        explanation = "テスト用の関数を呼び出し、戻り値を回答に使えるか確認します。",
                    )
                }
            }
        }
        modelCheckHistoryContent?.invoke()
    }
}

private fun capabilityAvailabilityLabel(available: Boolean?): String = when (available) {
    true -> "対応"
    false -> "利用不可"
    null -> "未確認"
}

@Composable
private fun ModelCheckButtons(videoCheck: VideoCheckUi?, toolCheck: ModelToolCheckUi?) {
    val actions = listOfNotNull(
        videoCheck?.let { "動画を確認" to it.onCheck },
        toolCheck?.let { "関数を確認" to it.onCheck },
    )
    val style = MaterialTheme.typography.labelLarge
    val gap = 8.dp
    val horizontalPadding = 8.dp
    val verticalPadding = 8.dp
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val paddingWidth = with(density) { 2 * horizontalPadding.roundToPx() }
        val halfWidth = with(density) { (constraints.maxWidth - gap.roundToPx()) / 2 }
        val sideBySide = actions.size == 2 && actions.all { (label, _) ->
            textMeasurer.measure(label, style = style, maxLines = 1).size.width + paddingWidth <= halfWidth
        }
        val buttonWidth = if (sideBySide) halfWidth else constraints.maxWidth
        val labelWidth = (buttonWidth - paddingWidth).coerceAtLeast(1)
        val maxLabelHeight = actions.maxOf { (label, _) ->
            textMeasurer.measure(label, style = style, constraints = Constraints(maxWidth = labelWidth)).size.height
        }
        val minHeight = maxOf(48.dp, with(density) { maxLabelHeight.toDp() } + verticalPadding * 2)
        val width = with(density) { buttonWidth.toDp() }
        val buttons: @Composable () -> Unit = {
            actions.forEach { (label, onCheck) ->
                OutlinedButton(
                    onClick = { onCheck?.invoke() },
                    enabled = onCheck != null,
                    modifier = Modifier.width(width).heightIn(min = minHeight),
                    contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = verticalPadding),
                ) {
                    Text(label, style = style, textAlign = TextAlign.Center)
                }
            }
        }
        if (sideBySide) {
            Row(horizontalArrangement = Arrangement.spacedBy(gap), content = { buttons() })
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(gap), content = { buttons() })
        }
    }
}

@Composable
private fun ModelCapabilityStatusRow(
    label: String,
    status: String,
    style: TextStyle,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = label, modifier = Modifier.weight(1f), style = style)
        Text(text = status, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ModelCheckProgress(label: String, state: ModelCheckState, reason: String?, explanation: String? = null) {
    val status = when (state) {
        ModelCheckState.IDLE -> "未確認"
        ModelCheckState.CHECKING -> "確認中"
        ModelCheckState.VERIFIED -> "動作確認済み"
        ModelCheckState.FAILED -> "確認できず"
        ModelCheckState.UNSUPPORTED -> "利用不可"
    }
    Column(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            liveRegion = LiveRegionMode.Polite
        },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ModelCapabilityStatusRow(label, status, MaterialTheme.typography.bodySmall)
        explanation?.let { ModelCheckDescription(it) }
        reason?.let { ModelCheckDescription(it) }
    }
}

@Composable
private fun ModelCheckDescription(text: String) {
    Text(text = text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private val ConnectionSummaryRowStartPadding = 20.dp
private val ConnectionSummaryLabelMinWidth = 72.dp
private val ConnectionSummaryLabelValueSpacing = 12.dp

private const val BytesPerGibibyte = 1_073_741_824.0

@Composable
private fun LocalDeviceResourceStatus(resources: LocalDeviceResources) {
    val available = resources.availableRamBytes
    val total = resources.totalRamBytes
    val loadedContext = resources.loadedContext
    val limit = loadedContext?.limitTokens

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusInfoItem(
            label = stringResource(R.string.local_available_ram),
            value = if (available != null && total != null) {
                stringResource(R.string.resource_gib_of_total, available / BytesPerGibibyte, total / BytesPerGibibyte)
            } else {
                stringResource(R.string.resource_value_unavailable)
            },
        )
        StatusInfoItem(
            label = stringResource(R.string.local_context_limit),
            value = when {
                loadedContext == null -> stringResource(R.string.local_context_unloaded)
                limit == null -> stringResource(R.string.resource_value_unavailable)
                else -> stringResource(R.string.local_context_tokens, NumberFormat.getIntegerInstance().format(limit))
            },
        )
    }
}

@Composable
private fun CollapsibleYasakaniStatus(baseUrl: String, settings: StrataConnectionSettings) {
    var expanded by rememberSaveable(baseUrl) { mutableStateOf(false) }
    val state = stringResource(if (expanded) R.string.yasakani_status_expanded else R.string.yasakani_status_collapsed)
    Column {
        TextButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.fillMaxWidth().semantics { stateDescription = state },
            contentPadding = PaddingValues(start = ConnectionSummaryRowStartPadding, end = 8.dp),
        ) {
            Text(stringResource(R.string.yasakani_status), modifier = Modifier.weight(1f))
            Icon(
                imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = null,
            )
        }
        if (expanded) YasakaniResourceStatus(baseUrl, settings)
    }
}

@Composable
private fun YasakaniResourceStatus(baseUrl: String, settings: StrataConnectionSettings) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val status by produceState<YasakaniGpuStatus?>(null, baseUrl, settings, lifecycle) {
        value = null
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = readYasakaniGpuStatus(baseUrl, settings)
                delay(5_000)
            }
        }
    }
    val current = status
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusInfoItem(
            label = stringResource(R.string.yasakani_server_vram),
            value = if (current != null) {
                stringResource(
                    R.string.resource_gib_of_total,
                    current.usedBytes / BytesPerGibibyte,
                    current.totalBytes / BytesPerGibibyte,
                )
            } else {
                stringResource(R.string.resource_value_unavailable)
            },
        )
        if (current != null) {
            val contextTokens = NumberFormat.getIntegerInstance().format(current.activeContext ?: current.contextLimit)
            StatusInfoItem(
                label = stringResource(R.string.yasakani_context_limit),
                value = when {
                    !current.automaticContext -> contextTokens
                    current.activeContext == null -> stringResource(R.string.yasakani_auto_context_limit, contextTokens)
                    else -> stringResource(R.string.yasakani_active_auto_context, contextTokens)
                },
            )
        }
    }
}

@Composable
private fun StatusInfoItem(
    label: String,
    value: String,
    valueStyle: TextStyle = MaterialTheme.typography.bodyLarge,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = ConnectionSummaryRowStartPadding),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
            modifier = Modifier
                .widthIn(min = ConnectionSummaryLabelMinWidth)
                .alignByBaseline(),
        )
        Spacer(modifier = Modifier.width(ConnectionSummaryLabelValueSpacing))
        Text(
            text = value,
            modifier = Modifier
                .weight(1f)
                .alignByBaseline(),
            style = valueStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ConnectionSummaryStatusRow(
    label: String,
    value: String,
    valueStyle: TextStyle,
    latencyText: String,
    qualityLevel: Int,
    showLatency: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = ConnectionSummaryRowStartPadding),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
            modifier = Modifier
                .widthIn(min = ConnectionSummaryLabelMinWidth)
                .alignByBaseline(),
        )
        Spacer(modifier = Modifier.width(ConnectionSummaryLabelValueSpacing))
        Text(
            text = value,
            style = valueStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.alignByBaseline(),
        )
        if (showLatency) {
            // 接続状態テキストと品質バーを少し離して視認性を整える
            Spacer(modifier = Modifier.width(12.dp))
            LatencyQualityIndicator(
                qualityLevel = qualityLevel,
                modifier = Modifier.align(Alignment.Bottom).offset(y = (-5).dp),
            )
            // 品質バーと遅延表示は意味のまとまりを優先して最小限だけ空ける
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = latencyText,
                style = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Normal,
                    letterSpacing = 0.sp,
                ),
                maxLines = 1,
                modifier = Modifier.alignByBaseline(),
            )
        }
    }
}

@Composable
private fun InferenceTargetSelectorRow(
    selectedTarget: InferenceTarget,
    isLocalTargetEnabled: Boolean,
    onSelectTarget: (InferenceTarget) -> Unit,
) {
    val options = remember {
        listOf(
            InferenceTarget.SERVER to "サーバー",
            InferenceTarget.LOCAL to "ローカル",
        )
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = ConnectionSummaryRowStartPadding)
            .selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "推論先",
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
        )
        options.forEach { (target, label) ->
            val enabled = target != InferenceTarget.LOCAL || isLocalTargetEnabled
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = selectedTarget == target,
                        enabled = enabled,
                        onClick = { onSelectTarget(target) },
                        role = Role.RadioButton,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = selectedTarget == target,
                    onClick = null,
                    enabled = enabled,
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

@Composable
private fun LatencyQualityIndicator(
    qualityLevel: Int,
    modifier: Modifier = Modifier,
) {
    val activeColor = MaterialTheme.colorScheme.onSurface
    val inactiveColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f)
    val barHeights = remember { listOf(8.dp, 11.dp, 14.dp, 17.dp) }
    Row(
        modifier = modifier.semantics {
            stateDescription = "接続品質 ${qualityLevel.coerceIn(0, 4)}/4"
        },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        barHeights.forEachIndexed { index, height ->
            Box(
                modifier = Modifier
                    .size(width = 3.dp, height = height)
                    .clip(RoundedCornerShape(percent = 50))
                    .background(if (index < qualityLevel) activeColor else inactiveColor)
            )
        }
    }
}

internal fun latencyMsToQualityLevel(latencyMs: Long?): Int = when {
    latencyMs == null -> 0
    latencyMs <= 120L -> 4
    latencyMs <= 250L -> 3
    latencyMs <= 500L -> 2
    else -> 1
}

internal fun formatLatencyText(latencyMs: Long?): String = latencyMs?.let { "${it}ms" } ?: "--ms"

@Composable
private fun LamiControlSearchPill(
    value: String,
    lamiSheetBg: Color,
    onValueChange: (String) -> Unit,
    onClear: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val height = 40.dp
    val shape = RoundedCornerShape(height / 2)
    val textStyle: TextStyle = MaterialTheme.typography.bodyMedium.copy(
        color = MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.Medium,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
    )
    val placeholderStyle: TextStyle = textStyle.copy(
        color = MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.Normal,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
            .background(lamiSheetBg, shape)
            // 左：検索アイコンとの間を取り、ピル内の詰まりを防ぐ。
            .padding(start = 16.dp, top = 1.dp, end = 0.dp, bottom = 1.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = "モデル検索",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 左アイコンと入力テキストの間に最小限の余白を確保。
            Spacer(modifier = Modifier.size(10.dp))
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = textStyle,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch() }),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                decorationBox = { innerTextField ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(
                                text = "モデルを検索",
                                style = placeholderStyle,
                            )
                        }
                        innerTextField()
                    }
                },
            )
            if (value.isNotEmpty()) {
                IconButton(onClick = onClear) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "検索文字列をクリア",
                    )
                }
            }
        }
    }
}

// 視認が難しい場合は一時的にオフセットを変更して確認する
private val AVATAR_SPRITE_OFFSET_X_DP = 1.dp
private val AVATAR_MIN_OFFSET_ADJUST_DP = 1.dp

internal fun headerAvatarSpriteOffsetDp(avatarSize: Dp, minSizeDp: Dp): Dp {
    val computedOffsetDp = if (avatarSize <= minSizeDp) {
        AVATAR_SPRITE_OFFSET_X_DP - AVATAR_MIN_OFFSET_ADJUST_DP
    } else {
        AVATAR_SPRITE_OFFSET_X_DP
    }
    // 表示サイズごとの非線形補正を実表示とプレビューで共有する。
    return computedOffsetDp + headerAvatarExtraOffsetBySizeDp(avatarSize)
}

private fun headerAvatarExtraOffsetBySizeDp(sizeDp: Dp): Dp {
    val offsetTable = listOf(
        48 to 0.00f,
        50 to -1.00f,
        52 to -1.00f,
        54 to -0.68f,
        56 to -0.87f,
        58 to -0.85f,
        60 to -1.03f,
        62 to -0.92f,
        64 to -1.10f,
    )

    val roundedSizeDp = sizeDp.value.roundToInt()
    offsetTable.firstOrNull { it.first == roundedSizeDp }?.let { return it.second.dp }

    val lower = offsetTable.lastOrNull { it.first < roundedSizeDp }
    val upper = offsetTable.firstOrNull { it.first > roundedSizeDp }

    if (lower == null && upper == null) return 0.dp
    if (lower == null) return upper!!.second.dp
    if (upper == null) return lower.second.dp

    val t = (roundedSizeDp - lower.first).toFloat() / (upper.first - lower.first).toFloat()
    val interpolated = lower.second + (upper.second - lower.second) * t
    return interpolated.dp
}
