package io.github.ninbyo02.lami.task

import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import kotlinx.coroutines.flow.first

internal suspend fun SettingsPreferences.readTaskRuntimeStatus(): TaskRuntimeStatus {
    val current = localModelRoutingSettingsFlow.first()
    return TaskRuntimeStatus(
        appVersion = BuildConfig.VERSION_NAME,
        target = when (current.inferenceTarget) {
            InferenceTarget.LOCAL -> "端末内"
            InferenceTarget.SERVER -> "サーバー（${current.remoteProvider.displayName}）"
        },
        preferredBackend = current.preferredBackend.takeUnless { it == PreferredBackendDryRunSetting.DEFAULT }?.name ?: "自動",
        localEngine = current.selectedEngine?.label ?: "未指定",
        hasLocalModelSelection = current.genieX.hasSelection || current.npuModelPath != null || current.genericModelPath != null,
    )
}
