package io.github.ninbyo02.lami.geniex

import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GenieXRouteTest {
    private val npu = GenieXModel("npu.gguf", "/npu.gguf", canRequestNpu = true)
    private val generic = GenieXModel("generic.gguf", "/generic.gguf", canRequestNpu = false)
    private val allCapabilities = GenieXDeviceCapabilities(cpu = true, gpu = true, npu = true)

    @Test
    fun explicitNpuChoosesItsSlotEvenWhenGenericHasAModel() {
        assertEquals(GenieXRoute(npu, ComputeTarget.NPU), route(explicitNpu = true))
        assertNull(route(explicitNpu = true, npuModel = null))
    }

    @Test
    fun cpuAndGpuChooseGenericAndRespectTheSelectedBackend() {
        assertEquals(GenieXRoute(generic, ComputeTarget.CPU), route(PreferredBackendDryRunSetting.CPU))
        assertEquals(GenieXRoute(generic, ComputeTarget.GPU), route(PreferredBackendDryRunSetting.GPU))
        assertNull(route(PreferredBackendDryRunSetting.CPU, genericModel = null))
    }

    @Test
    fun automaticPreservesAnEligibleLiteRtNpuRoute() {
        assertNull(route(automaticLiteRtNpu = true))
        assertEquals(GenieXRoute(npu, ComputeTarget.NPU), route())
        assertEquals(GenieXRoute(generic, ComputeTarget.CPU), route(snapdragon = false))
    }

    @Test
    fun sharedModelIsUsedByEverySupportedBackend() {
        val backendModels = resolveGenieXBackendModels(npu, npu, generic, allCapabilities)
        assertEquals(
            mapOf(ComputeTarget.CPU to npu, ComputeTarget.GPU to npu, ComputeTarget.NPU to npu),
            backendModels,
        )
        assertEquals(GenieXRoute(npu, ComputeTarget.CPU), route(PreferredBackendDryRunSetting.CPU, shared = npu))
        assertEquals(GenieXRoute(npu, ComputeTarget.GPU), route(PreferredBackendDryRunSetting.GPU, shared = npu))
        assertEquals(GenieXRoute(npu, ComputeTarget.NPU), route(explicitNpu = true, shared = npu))
    }

    @Test
    fun sharedModelRequiresBothCompatibleQuantisationAndDeviceForNpu() {
        assertNull(route(explicitNpu = true, shared = generic))
        assertNull(route(explicitNpu = true, shared = npu, capabilities = allCapabilities.copy(npu = false)))
        assertNull(route(PreferredBackendDryRunSetting.GPU, shared = npu, capabilities = allCapabilities.copy(gpu = false)))
        assertNull(route(PreferredBackendDryRunSetting.CPU, shared = npu, capabilities = allCapabilities.copy(cpu = false)))
    }

    @Test
    fun automaticUsesAvailableSharedBackendAndKeepsInferredLegacyCpuPreference() {
        assertEquals(GenieXRoute(npu, ComputeTarget.NPU), route(shared = npu))
        assertEquals(GenieXRoute(generic, ComputeTarget.GPU), route(shared = generic))
        assertEquals(GenieXRoute(generic, ComputeTarget.CPU), route(shared = generic, capabilities = allCapabilities.copy(gpu = false)))
        assertEquals(GenieXRoute(npu, ComputeTarget.CPU), route(shared = npu, automaticSharedTarget = ComputeTarget.CPU))
    }

    @Test
    fun aGenericGgufDoesNotBlockChatWhenLiteRtNpuIsSelected() {
        val npuLiteRt = "/gemma-SM8750-NPU.litertlm"
        assertEquals(npuLiteRt, resolveLocalChatModelPath(null, true, npuLiteRt, generic.path))
        assertNull(resolveLocalChatModelPath(null, false, npuLiteRt, generic.path))
        assertEquals(generic.path, resolveLocalChatModelPath(route(snapdragon = false), false, npuLiteRt, generic.path))
    }

    private fun route(
        backend: PreferredBackendDryRunSetting = PreferredBackendDryRunSetting.DEFAULT,
        explicitNpu: Boolean = false,
        automaticLiteRtNpu: Boolean = false,
        snapdragon: Boolean = true,
        npuModel: GenieXModel? = npu,
        genericModel: GenieXModel? = generic,
        shared: GenieXModel? = null,
        capabilities: GenieXDeviceCapabilities = allCapabilities.copy(npu = snapdragon),
        automaticSharedTarget: ComputeTarget? = null,
    ) = resolveGenieXRoute(
        backend, explicitNpu, automaticLiteRtNpu, npuModel, genericModel, capabilities,
        shared = shared,
        automaticSharedTarget = automaticSharedTarget,
    )
}
