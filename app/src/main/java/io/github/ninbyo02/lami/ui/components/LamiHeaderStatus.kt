package io.github.ninbyo02.lami.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.CodexExecutionSettings
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.ui.common.headerAvatarModifier
import io.github.ninbyo02.lami.viewmodels.LamiState
import io.github.ninbyo02.lami.viewmodels.LamiStatus
import io.github.ninbyo02.lami.viewmodels.ModelInfo
import io.github.ninbyo02.lami.viewmodels.ModelInputCapabilities

@Composable
fun LamiHeaderStatus(
    baseUrl: String,
    selectedModel: String?,
    lastError: String?,
    lamiStatus: LamiStatus,
    lamiState: LamiState,
    availableModels: List<ModelInfo>,
    onSelectModel: (String) -> Unit,
    onNavigateSettings: () -> Unit,
    selectedInferenceTarget: InferenceTarget = InferenceTarget.SERVER,
    localBaseModelDisplayName: String? = null,
    onSelectInferenceTarget: (InferenceTarget) -> Unit = {},
    localInferenceAvailable: Boolean? = null,
    localInferenceEngineState: LocalInferenceEngineState = LocalInferenceEngineState.UNINITIALIZED,
    debugOverlayEnabled: Boolean = true,
    syncEpochMs: Long = 0L,
    initialAvatarSize: Dp = 64.dp,
    minAvatarSize: Dp = 48.dp,
    maxAvatarSize: Dp = 64.dp,
    showAvatar: Boolean = true,
    onOpenControl: () -> Unit = {},
    statusTitleOverride: String? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            // アバター頭頂部の見切れを防ぐため、ヘッダー行のクリップを無効化
            .graphicsLayer { clip = false },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (showAvatar) {
            HeaderAvatar(
                baseUrl = baseUrl,
                selectedModel = selectedModel,
                lastError = lastError,
                lamiStatus = lamiStatus,
                lamiState = lamiState,
                availableModels = availableModels,
                onSelectModel = onSelectModel,
                onNavigateSettings = onNavigateSettings,
                selectedInferenceTarget = selectedInferenceTarget,
                onSelectInferenceTarget = onSelectInferenceTarget,
                localInferenceAvailable = localInferenceAvailable,
                localInferenceEngineState = localInferenceEngineState,
                debugOverlayEnabled = debugOverlayEnabled,
                syncEpochMs = syncEpochMs,
                initialAvatarSize = initialAvatarSize,
                minAvatarSize = minAvatarSize,
                maxAvatarSize = maxAvatarSize,
                localBaseModelDisplayName = localBaseModelDisplayName,
            )
        }
        HeaderStatusText(
            selectedModel = selectedModel,
            selectedInferenceTarget = selectedInferenceTarget,
            localBaseModelDisplayName = localBaseModelDisplayName,
            lamiStatus = lamiStatus,
            lamiState = lamiState,
            onOpenControl = onOpenControl,
            statusTitleOverride = statusTitleOverride,
        )
    }
}

@Composable
fun HeaderAvatar(
    baseUrl: String,
    selectedModel: String?,
    lastError: String?,
    lamiStatus: LamiStatus,
    lamiState: LamiState,
    availableModels: List<ModelInfo>,
    onSelectModel: (String) -> Unit,
    onNavigateSettings: () -> Unit,
    selectedInferenceTarget: InferenceTarget = InferenceTarget.SERVER,
    onSelectInferenceTarget: (InferenceTarget) -> Unit = {},
    localInferenceAvailable: Boolean? = null,
    localInferenceEngineState: LocalInferenceEngineState = LocalInferenceEngineState.UNINITIALIZED,
    debugOverlayEnabled: Boolean = true,
    syncEpochMs: Long = 0L,
    initialAvatarSize: Dp = 64.dp,
    minAvatarSize: Dp = 48.dp,
    maxAvatarSize: Dp = 64.dp,
    applyHeaderAvatarModifier: Boolean = true,
    openControlRequestKey: Int = 0,
    modifier: Modifier = Modifier,
    localBaseModelDisplayName: String? = null,
    modelInputCapabilities: ModelInputCapabilities? = null,
    videoCheck: VideoCheckUi? = null,
    modelToolCheck: ModelToolCheckUi? = null,
    modelCheckHistoryContent: (@Composable () -> Unit)? = null,
    onLightErrorCycleFinished: (() -> Unit)? = null,
    localModelPath: String? = null,
    showMuteMask: Boolean = false,
) {
    val avatarModifier = if (applyHeaderAvatarModifier) {
        modifier.headerAvatarModifier()
    } else {
        modifier
    }

    LamiAvatar(
        baseUrl = baseUrl,
        selectedModel = selectedModel,
        lastError = lastError,
        lamiStatus = lamiStatus,
        lamiState = lamiState,
        availableModels = availableModels,
        initialAvatarSize = initialAvatarSize,
        minAvatarSize = minAvatarSize,
        maxAvatarSize = maxAvatarSize,
        onSelectModel = onSelectModel,
        onNavigateSettings = onNavigateSettings,
        selectedInferenceTarget = selectedInferenceTarget,
        onSelectInferenceTarget = onSelectInferenceTarget,
        localInferenceAvailable = localInferenceAvailable,
        localInferenceEngineState = localInferenceEngineState,
        debugOverlayEnabled = debugOverlayEnabled,
        syncEpochMs = syncEpochMs,
        openControlRequestKey = openControlRequestKey,
        localBaseModelDisplayName = localBaseModelDisplayName,
        modelInputCapabilities = modelInputCapabilities,
        videoCheck = videoCheck,
        modelToolCheck = modelToolCheck,
        modelCheckHistoryContent = modelCheckHistoryContent,
        onLightErrorCycleFinished = onLightErrorCycleFinished,
        localModelPath = localModelPath,
        showMuteMask = showMuteMask,
        modifier = avatarModifier
            // 上端見切れを抑えるため、アバター側で安全マージンを追加確保
            .padding(top = 3.dp),
    )
}

@Composable
fun HeaderStatusText(
    selectedModel: String?,
    selectedInferenceTarget: InferenceTarget,
    localBaseModelDisplayName: String?,
    lamiStatus: LamiStatus,
    lamiState: LamiState,
    onOpenControl: () -> Unit,
    statusTitleOverride: String? = null,
) {
    val context = LocalContext.current
    val settings = remember(context) { SettingsPreferences(context) }
    val provider by settings.remoteProviderFlow.collectAsState(initial = RemoteProvider.OLLAMA)
    val codex by settings.codexExecutionSettingsFlow.collectAsState(initial = CodexExecutionSettings())
    val statusUi = rememberLamiStatusUi(
        status = lamiStatus,
        lamiState = lamiState
    )
    val modelDisplayName = remember(selectedModel, selectedInferenceTarget, localBaseModelDisplayName) {
        when (selectedInferenceTarget) {
            InferenceTarget.LOCAL -> compactHeaderModelName(localBaseModelDisplayName)
            InferenceTarget.SERVER -> compactHeaderModelName(selectedModel)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Row(
            modifier = Modifier
                .semantics {
                    contentDescription = "$modelDisplayName。Lami コントロールを開く"
                }
                .clickable(role = Role.Button, onClick = onOpenControl),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            InferenceTargetIcon(
                target = selectedInferenceTarget,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = modelDisplayName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = statusTitleOverride ?: statusUi.title,
                style = MaterialTheme.typography.titleSmall,
                color = statusUi.titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val subtitleText = if (selectedInferenceTarget == InferenceTarget.SERVER)
            "${provider.displayName} · Codex ${if (codex.isActive(provider)) "ON" else "OFF"}"
        else statusUi.subtitle.orEmpty()
        val subtitleAlpha = if (subtitleText.isEmpty()) 0f else 1f
        Text(
            text = subtitleText,
            style = MaterialTheme.typography.bodySmall.copy(
                lineHeight = MaterialTheme.typography.bodySmall.lineHeight * 0.95f
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.alpha(subtitleAlpha).testTag("inferenceServiceStatus")
        )
    }
}

private fun compactHeaderModelName(raw: String?): String = raw
    ?.trim()
    ?.takeIf { it.isNotBlank() }
    ?.removeSuffix(".litertlm")
    ?.replace("-it-int4", "")
    ?: "—"
