package io.github.ninbyo02.lami.ui.screens.home

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EngineConfig
import io.github.ninbyo02.lami.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class LiteRtLmEngineConfigFactoryTest {
    @Test
    fun createsEngineConfigWithTheImageCapacitySupportedByTheVariant() {
        val backend = Backend.GPU()
        val visionBackend = Backend.CPU()
        val audioBackend = Backend.CPU()
        val config = createLiteRtLmEngineConfig(
            modelPath = "/models/example.litertlm",
            backend = backend,
            visionBackend = visionBackend,
            audioBackend = audioBackend,
            maxNumTokens = 1024,
            maxNumImages = 2,
            cacheDir = "/cache",
        )

        assertEquals("/models/example.litertlm", config.modelPath)
        assertSame(backend, config.backend)
        assertSame(visionBackend, config.visionBackend)
        assertSame(audioBackend, config.audioBackend)
        assertEquals(1024, config.maxNumTokens)
        assertEquals("/cache", config.cacheDir)
        val imageLimitGetter = EngineConfig::class.java.methods.singleOrNull { it.name == "getMaxNumImages" }
        if (BuildConfig.LITERTLM_ANDROID_VERSION == "0.10.0") {
            assertNull(imageLimitGetter)
        } else {
            assertEquals(2, requireNotNull(imageLimitGetter).invoke(config))
        }
    }
}
