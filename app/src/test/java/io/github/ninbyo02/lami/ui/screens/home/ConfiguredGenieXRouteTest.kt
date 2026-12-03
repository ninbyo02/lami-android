package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXDeviceCapabilities
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.ui.screens.settings.GenieXModelSelection
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelEngine
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelRoutingSettings
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConfiguredGenieXRouteTest {
    private val model = GenieXModel("model.gguf", "/models/model.gguf", canRequestNpu = true)
    private val capabilities = GenieXDeviceCapabilities(cpu = true, gpu = true, npu = true)
    private val migrated = LocalModelRoutingSettings(
        genieX = GenieXModelSelection(shared = model, legacyNpu = model),
    )

    @Test
    fun aGgufPreviouslySelectedOnlyForNpuAlsoSuppliesCpuAndGpu() {
        assertEquals(GenieXRoute(model, ComputeTarget.NPU), route(migrated))
        assertEquals(GenieXRoute(model, ComputeTarget.CPU), route(migrated.copy(preferredBackend = PreferredBackendDryRunSetting.CPU)))
        assertEquals(GenieXRoute(model, ComputeTarget.GPU), route(migrated.copy(preferredBackend = PreferredBackendDryRunSetting.GPU)))
    }

    @Test
    fun aMixedConfigurationCanKeepItsLiteRtChoiceOrExplicitlyUseGenieX() {
        val mixed = migrated.copy(npuModelPath = "/models/npu.litertlm")
        assertNull(route(mixed, automaticLiteRtNpu = true))
        assertEquals(
            GenieXRoute(model, ComputeTarget.NPU),
            route(mixed.copy(selectedEngine = LocalModelEngine.GENIEX), automaticLiteRtNpu = true),
        )
        assertNull(route(mixed.copy(selectedEngine = LocalModelEngine.LITERT_LM)))
    }

    private fun route(settings: LocalModelRoutingSettings, automaticLiteRtNpu: Boolean = false): GenieXRoute? =
        resolveConfiguredGenieXRoute(settings, capabilities, automaticLiteRtNpu)
}
