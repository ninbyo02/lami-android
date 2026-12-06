package io.github.ninbyo02.lami.geniex

import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting

internal data class GenieXRoute(val model: GenieXModel, val compute: ComputeTarget)

internal data class GenieXDeviceCapabilities(
    val cpu: Boolean,
    val gpu: Boolean,
    val npu: Boolean,
)

internal fun resolveGenieXBackendModels(
    shared: GenieXModel?,
    npu: GenieXModel?,
    generic: GenieXModel?,
    capabilities: GenieXDeviceCapabilities,
): Map<ComputeTarget, GenieXModel> {
    val cpuAndGpuModel = shared ?: generic
    val npuModel = (shared ?: npu)?.takeIf { it.canRequestNpu }
    return buildMap {
        if (capabilities.cpu && cpuAndGpuModel != null) put(ComputeTarget.CPU, cpuAndGpuModel)
        if (capabilities.gpu && cpuAndGpuModel != null) put(ComputeTarget.GPU, cpuAndGpuModel)
        if (capabilities.npu && npuModel != null) put(ComputeTarget.NPU, npuModel)
    }
}

internal fun resolveGenieXRoute(
    preferredBackend: PreferredBackendDryRunSetting,
    explicitNpu: Boolean,
    automaticLiteRtNpu: Boolean,
    npu: GenieXModel?,
    generic: GenieXModel?,
    capabilities: GenieXDeviceCapabilities,
    shared: GenieXModel? = null,
    automaticSharedTarget: ComputeTarget? = null,
): GenieXRoute? {
    val models = resolveGenieXBackendModels(shared, npu, generic, capabilities)
    val target = when {
        explicitNpu || preferredBackend == PreferredBackendDryRunSetting.NPU ||
            preferredBackend == PreferredBackendDryRunSetting.QUALCOMM_QNN_NPU -> ComputeTarget.NPU
        preferredBackend == PreferredBackendDryRunSetting.CPU -> ComputeTarget.CPU
        preferredBackend == PreferredBackendDryRunSetting.GPU -> ComputeTarget.GPU
        automaticLiteRtNpu -> return null
        shared != null && automaticSharedTarget != null && models.containsKey(automaticSharedTarget) -> automaticSharedTarget
        ComputeTarget.NPU in models -> ComputeTarget.NPU
        shared != null && ComputeTarget.GPU in models -> ComputeTarget.GPU
        else -> ComputeTarget.CPU
    }
    return models[target]?.let { GenieXRoute(it, target) }
}

internal fun resolveLocalChatModelPath(
    genieXRoute: GenieXRoute?,
    liteRtNpuSelected: Boolean,
    npuModelPath: String?,
    selectedModelPath: String?,
): String? = genieXRoute?.model?.path
    ?: npuModelPath?.takeIf { liteRtNpuSelected && isLiteRtModelName(it) }
    ?: selectedModelPath?.takeUnless(::isGgufModelName)
