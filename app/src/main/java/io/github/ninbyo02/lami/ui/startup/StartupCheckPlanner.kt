package io.github.ninbyo02.lami.ui.startup

import android.content.Context
import android.os.Build
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.hasAndroidOpenClLibrary
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.geniex.resolveGenieXBackendModels
import io.github.ninbyo02.lami.litert.LiteRtLmModelCapabilities
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.home.LiteRtMediaBackend
import io.github.ninbyo02.lami.ui.screens.home.NpuImageInputPolicy
import io.github.ninbyo02.lami.ui.screens.home.NpuKotlinConversationProductRoute
import io.github.ninbyo02.lami.ui.screens.home.explicitEngine
import io.github.ninbyo02.lami.ui.screens.home.hasLiteRtSelection
import io.github.ninbyo02.lami.ui.screens.home.resolveConfiguredGenieXRoute
import io.github.ninbyo02.lami.ui.screens.home.resolveNpuStandardRouteS1ModelEligibility
import io.github.ninbyo02.lami.ui.screens.home.targetsSm8750
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelEngine
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal suspend fun loadStartupCheckPlan(
    context: Context,
    settingsPreferences: SettingsPreferences,
    resolvedBaseUrl: String,
): StartupCheckPlan = withContext(Dispatchers.IO) {
    val settings = settingsPreferences.localModelRoutingSettingsFlow.first()
    if (settings.inferenceTarget == InferenceTarget.SERVER) {
        val provider = settingsPreferences.remoteProfileFor(resolvedBaseUrl).provider
        val title = when (provider) {
            RemoteProvider.OPENAI_COMPATIBLE -> "OAI API"
            else -> provider.displayName
        }
        // Retrofit has already resolved a valid stored endpoint.
        return@withContext StartupCheckPlan.server(title, configured = resolvedBaseUrl.isNotBlank())
    }

    val selection = settings.genieX
    val npuModel = settings.npuModelPath?.let(::File)?.takeIf(File::isReadableModel)
    val npuModelCapabilities = npuModel?.let(LiteRtLmModelCapabilities::inspect)
    val knownNpuPackage = NpuImageInputPolicy.isSm8750Package(settings.npuModelPath)
    val targetsSm8750 = npuModelCapabilities?.targetsSm8750(Build.SOC_MODEL, knownNpuPackage)
    val automaticLiteRtNpu = settings.preferredBackend == PreferredBackendDryRunSetting.DEFAULT &&
        settings.npuModelPath != null &&
        resolveNpuStandardRouteS1ModelEligibility(
            selectedModelName = settings.npuModelDisplayName,
            selectedModelFile = settings.npuModelPath,
            modelTargetsNpu = targetsSm8750,
        ).npuModelEligible

    val openClAvailable = hasAndroidOpenClLibrary(context)
    if (selection.hasSelection && settings.explicitEngine != LocalModelEngine.LITERT_LM) {
        val device = readGenieXDeviceCapabilities(context, openClAvailable)
        val genieXRoute = resolveConfiguredGenieXRoute(settings, device, automaticLiteRtNpu)
        if (genieXRoute != null || !settings.hasLiteRtSelection || settings.explicitEngine == LocalModelEngine.GENIEX) {
            val models = resolveGenieXBackendModels(selection.shared, selection.legacyNpu, selection.legacyGeneric, device)
            val available = models.values.distinctBy { it.path }.filter { it.modelFile.isReadableModel() }.toSet()
            return@withContext StartupCheckPlan.local(
                title = LocalModelEngine.GENIEX.label,
                cpuAvailable = models[ComputeTarget.CPU] in available,
                gpuAvailable = models[ComputeTarget.GPU] in available,
                npuAvailable = models[ComputeTarget.NPU] in available,
            )
        }
    }

    val libraries = File(context.applicationInfo.nativeLibraryDir)
    val liteRtAvailable = libraries.resolve("liblitertlm_jni.so").isReadableModel()
    val genericModel = settings.genericModelPath?.let(::File)?.takeIf(File::isReadableModel)
    val genericCapabilities = genericModel?.let(LiteRtLmModelCapabilities::inspect)
    val genericAvailable = liteRtAvailable && genericCapabilities?.requiresAcceleratorDispatch == false
    val canUseNpu = targetsSm8750 ?: (knownNpuPackage && Build.SOC_MODEL.equals("SM8750", ignoreCase = true))
    StartupCheckPlan.local(
        title = if (settings.hasLiteRtSelection) LocalModelEngine.LITERT_LM.label else "LOCAL",
        cpuAvailable = genericAvailable && LiteRtMediaBackend.CPU.isAllowedBy(genericCapabilities?.backendConstraint),
        gpuAvailable = genericAvailable && openClAvailable &&
            LiteRtMediaBackend.GPU.isAllowedBy(genericCapabilities?.backendConstraint),
        npuAvailable = liteRtAvailable && npuModel != null && canUseNpu && NpuKotlinConversationProductRoute.enabled &&
            libraries.resolve("libLiteRtDispatch_Qualcomm.so").isReadableModel() &&
            libraries.resolve("libQnnHtp.so").isReadableModel(),
    )
}

private fun File.isReadableModel(): Boolean = isFile && canRead() && length() > 0
