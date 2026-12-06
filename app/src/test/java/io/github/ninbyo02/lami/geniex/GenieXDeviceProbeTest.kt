package io.github.ninbyo02.lami.geniex

import org.junit.Assert.assertEquals
import org.junit.Test

class GenieXDeviceProbeTest {
    private val libraries = setOf(
        "libgeniex.so",
        "libgeniex_plugin_llama_cpp.so",
        "libggml-cpu.so",
        "libggml-opencl.so",
        "libggml-hexagon.so",
        "libggml-htp-v79.so",
        "libggml-htp-v81.so",
    )

    @Test
    fun validatedSnapdragonUsesDeviceAndPackagedBackends() {
        assertEquals(GenieXDeviceCapabilities(cpu = true, gpu = true, npu = true), capabilities())
        assertEquals(GenieXDeviceCapabilities(cpu = true, gpu = true, npu = true), capabilities(socModel = "SM8850"))
    }

    @Test
    fun unavailableDriverOrMatchingHexagonLibraryDisablesOnlyThatBackend() {
        assertEquals(GenieXDeviceCapabilities(cpu = true, gpu = false, npu = true), capabilities(openCl = false))
        assertEquals(GenieXDeviceCapabilities(cpu = true, gpu = true, npu = false), capabilities(cdsp = false))
        assertEquals(
            GenieXDeviceCapabilities(cpu = true, gpu = true, npu = false),
            capabilities(packaged = libraries - "libggml-htp-v79.so"),
        )
        assertEquals(GenieXDeviceCapabilities(cpu = true, gpu = true, npu = false), capabilities(socModel = "SM8650"))
    }

    @Test
    fun unsupportedAbiOrMissingRuntimeDisablesEveryBackend() {
        val unavailable = GenieXDeviceCapabilities(cpu = false, gpu = false, npu = false)
        assertEquals(unavailable, capabilities(arm64 = false))
        assertEquals(unavailable, capabilities(snapdragon = false))
        assertEquals(unavailable, capabilities(packaged = libraries - "libgeniex_plugin_llama_cpp.so"))
    }

    private fun capabilities(
        arm64: Boolean = true,
        snapdragon: Boolean = true,
        socModel: String = "SM8750",
        openCl: Boolean = true,
        cdsp: Boolean = true,
        packaged: Set<String> = libraries,
    ) = resolveGenieXDeviceCapabilities(arm64, snapdragon, socModel, openCl, cdsp, packaged::contains)
}
