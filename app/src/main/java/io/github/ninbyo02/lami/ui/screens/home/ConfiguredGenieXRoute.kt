package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXDeviceCapabilities
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.resolveGenieXRoute
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelEngine
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelRoutingSettings
import io.github.ninbyo02.lami.ui.screens.settings.NpuStandardRouteSelectionSource
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting

internal val LocalModelRoutingSettings.explicitNpuSelected: Boolean
    get() = npuStandardRouteSelectionSource == NpuStandardRouteSelectionSource.USER_FACING_NPU_EXPERIMENTAL &&
        npuStandardRouteMode != NpuStandardRouteMode.OFF

internal val LocalModelRoutingSettings.hasLiteRtSelection: Boolean
    get() = npuModelPath != null || genericModelPath != null

internal val LocalModelRoutingSettings.explicitEngine: LocalModelEngine?
    get() = selectedEngine?.takeIf { genieX.hasSelection && hasLiteRtSelection }

internal fun resolveConfiguredGenieXRoute(
    settings: LocalModelRoutingSettings,
    capabilities: GenieXDeviceCapabilities,
    automaticLiteRtNpu: Boolean,
): GenieXRoute? {
    val engine = settings.explicitEngine
    val selection = settings.genieX
    if (!selection.hasSelection || engine == LocalModelEngine.LITERT_LM) return null

    // In Automatic, keep a pre-existing LiteRT slot eligible for the backend it used.
    val preserveLiteRt = engine == null && settings.hasLiteRtSelection
    if (preserveLiteRt) {
        val preferLiteRt = when {
            settings.explicitNpuSelected || settings.preferredBackend == PreferredBackendDryRunSetting.NPU ||
                settings.preferredBackend == PreferredBackendDryRunSetting.QUALCOMM_QNN_NPU ->
                settings.npuModelPath != null
            settings.preferredBackend != PreferredBackendDryRunSetting.DEFAULT ->
                settings.genericModelPath != null
            else -> automaticLiteRtNpu
        }
        if (preferLiteRt) return null
    }

    return resolveGenieXRoute(
        preferredBackend = settings.preferredBackend,
        explicitNpu = settings.explicitNpuSelected,
        automaticLiteRtNpu = false,
        npu = selection.legacyNpu,
        generic = selection.legacyGeneric,
        shared = selection.shared,
        capabilities = capabilities,
        automaticSharedTarget = ComputeTarget.CPU.takeIf {
            engine == null && !selection.sharedExplicit && selection.legacyNpu == null &&
                selection.legacyGeneric != null
        },
    )
}
