package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.litert.LiteRtLmModelCapabilities
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal class LocalResearchModel(
    context: Context,
    private val configuredModel: RemoteControlChatModel,
) : RemoteControlChatModel {
    private val appContext = context.applicationContext
    private var textOnlyRoute: LiteRtLmMediaRoute? = null

    override suspend fun generate(prompt: String): String {
        val route = textOnlyRoute ?: try {
            return configuredModel.generate(prompt)
        } catch (failure: RemoteControlPlannerException) {
            resolveTextOnlyFallback(failure)?.also { textOnlyRoute = it } ?: throw failure
        }
        return route.generate(
            context = appContext, text = prompt, initialTurns = emptyList(),
            imageFiles = emptyList(), audioFile = null, onPartial = {},
        ).text
    }

    override suspend fun finishSession() = configuredModel.finishSession()

    private suspend fun resolveTextOnlyFallback(failure: RemoteControlPlannerException): LiteRtLmMediaRoute? {
        if (failure.category != RemoteControlPlannerFailureCategory.INFERENCE_FAILURE &&
            failure.category != RemoteControlPlannerFailureCategory.UNSUPPORTED_CONFIG
        ) return null
        val settings = SettingsPreferences(appContext).localModelRoutingSettingsFlow.first()
        val preferred = settings.preferredBackend
        if (settings.inferenceTarget != InferenceTarget.LOCAL || preferred.name != failure.backend ||
            preferred !in setOf(PreferredBackendDryRunSetting.CPU, PreferredBackendDryRunSetting.GPU)
        ) return null
        val path = settings.genericModelPath ?: return null
        return withContext(Dispatchers.IO) {
            val capabilities = LiteRtLmModelCapabilities.inspect(File(path)) ?: return@withContext null
            LiteRtLmMediaRoute.resolve(path, capabilities, preferred, allowTextOnly = true)
        }
    }
}
