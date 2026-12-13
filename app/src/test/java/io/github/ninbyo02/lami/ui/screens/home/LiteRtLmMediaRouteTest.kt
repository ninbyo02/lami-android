package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.litert.LiteRtLmModelCapabilities
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtLmMediaRouteTest {
    private val capabilities = LiteRtLmModelCapabilities(
        supportsAudio = true,
        supportsImage = true,
        backendConstraint = "cpu,gpu",
        audioEncoderBackendConstraint = "cpu",
        imageEncoderBackendConstraint = "gpu",
        requiresAcceleratorDispatch = false,
        audioRequiresAcceleratorDispatch = false,
        imageRequiresAcceleratorDispatch = false,
        acceleratorManufacturer = null,
        acceleratorSocModel = null,
    )

    @Test
    fun `renamed audio model uses the available backends declared by each component`() {
        val route = requireNotNull(LiteRtLmMediaRoute.resolve("renamed.litertlm", capabilities, PreferredBackendDryRunSetting.DEFAULT))
        assertEquals(listOf(LiteRtMediaBackend.GPU, LiteRtMediaBackend.CPU), route.textBackends)
        assertEquals(LiteRtMediaBackend.CPU, route.mediaBackends.audio)
        assertEquals(LiteRtMediaBackend.GPU, route.mediaBackends.image)
    }

    @Test
    fun `an incompatible audio executor does not hide a supported image executor`() {
        val packageCapabilities = capabilities.copy(audioRequiresAcceleratorDispatch = true)
        val route = requireNotNull(LiteRtLmMediaRoute.resolve("model.litertlm", packageCapabilities, PreferredBackendDryRunSetting.CPU))
        assertEquals(listOf(LiteRtMediaBackend.CPU), route.textBackends)
        assertNull(route.mediaBackends.audio)
        assertEquals(LiteRtMediaBackend.GPU, route.mediaBackends.image)
    }

    @Test
    fun `explicit backend remains subject to the package constraint`() {
        assertNull(LiteRtLmMediaRoute.resolve(
            "model.litertlm", capabilities.copy(backendConstraint = "cpu"), PreferredBackendDryRunSetting.GPU,
        ))
    }

    @Test
    fun `audio only live conversation can use a text only model without media encoders`() {
        val textOnly = capabilities.copy(supportsImage = false, supportsAudio = false)
        assertNull(LiteRtLmMediaRoute.resolve("text.litertlm", textOnly, PreferredBackendDryRunSetting.CPU))
        val route = requireNotNull(LiteRtLmMediaRoute.resolve(
            "text.litertlm", textOnly, PreferredBackendDryRunSetting.CPU, allowTextOnly = true,
        ))
        assertEquals(listOf(LiteRtMediaBackend.CPU), route.textBackends)
        assertNull(route.mediaBackends.image)
        assertNull(route.mediaBackends.audio)
        assertNull(LiteRtLmMediaRoute.resolve(
            "text.litertlm", textOnly.copy(backendConstraint = "gpu"), PreferredBackendDryRunSetting.CPU, allowTextOnly = true,
        ))
    }

    @Test
    fun `accelerator package needs a compatible target rather than a matching filename`() {
        val packageCapabilities = capabilities.copy(
            requiresAcceleratorDispatch = true,
            acceleratorManufacturer = "Qualcomm",
            acceleratorSocModel = "SM8750",
        )
        assertTrue(packageCapabilities.targetsSm8750("SM8750", knownPackageName = false))
        assertFalse(packageCapabilities.targetsSm8750("SM8650", knownPackageName = true))
        assertFalse(packageCapabilities.copy(acceleratorSocModel = "SM8650").targetsSm8750("SM8750", knownPackageName = true))
        assertFalse(capabilities.targetsSm8750("SM8750", knownPackageName = true))
        assertNull(LiteRtLmMediaRoute.resolve("npu.litertlm", packageCapabilities, PreferredBackendDryRunSetting.DEFAULT))
    }
}
