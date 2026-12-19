package io.github.ninbyo02.lami.geniex

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GgufModelPolicyTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `vision and audio flags are independent of file name and GGUF projector variant`() {
        val legacyVision = gguf(
            "input.gguf",
            "general.architecture" to "clip",
            "general.type" to "clip-vision",
            "clip.has_vision_encoder" to true,
            "clip.vision.projection_dim" to 512,
        )
        val audio = gguf(
            "other.gguf",
            "general.architecture" to "clip",
            "general.type" to "mmproj",
            "clip.has_vision_encoder" to false,
            "clip.has_audio_encoder" to true,
            "clip.audio.projection_dim" to 2048,
        )
        val audioOutputOnly = gguf(
            "speech.gguf",
            "general.architecture" to "clip",
            "general.type" to "mmproj",
            "clip.has_gen_audio_encoder" to true,
        )

        assertEquals(GgufProjectorCapabilities(true, false), GgufModelPolicy.inspectProjector(legacyVision))
        assertEquals(GgufProjectorCapabilities(false, true, audioProjectionDim = 2048), GgufModelPolicy.inspectProjector(audio))
        assertEquals(GgufProjectorCapabilities(false, false), GgufModelPolicy.inspectProjector(audioOutputOnly))
    }

    @Test
    fun `a GGUF body is never classified from the name or a modality flag alone`() {
        val model = gguf(
            "mmproj-filename.gguf",
            "general.architecture" to "llama",
            "general.type" to "model",
            "clip.has_audio_encoder" to true,
        )

        assertNull(GgufModelPolicy.inspectProjector(model))
    }

    @Test
    fun `projector embedding dimensions must agree when metadata is available`() {
        val body = gguf(
            "model.gguf",
            "gemma4.embedding_length" to 1536,
            "general.architecture" to "gemma4",
        )
        GgufModelPolicy.requireCompatibleProjector(
            body, GgufProjectorCapabilities(true, true, visionProjectionDim = 1536, audioProjectionDim = 1536),
        )
        assertThrows(IllegalArgumentException::class.java) {
            GgufModelPolicy.requireCompatibleProjector(
                body, GgufProjectorCapabilities(true, true, visionProjectionDim = 1536, audioProjectionDim = 2048),
            )
        }
    }

    @Test
    fun `truncated projector weight data is rejected`() {
        val projector = gguf(
            "truncated.gguf",
            "general.architecture" to "clip",
            "clip.has_audio_encoder" to true,
            includeTensor = false,
        )

        assertThrows(IllegalArgumentException::class.java) { GgufModelPolicy.inspectProjector(projector) }
    }

    @Test
    fun `Gemma 3 Q4_K_M reaches the NPU selection while other K-quant architectures remain gated`() {
        val gemma = gguf("gemma.gguf", "general.architecture" to "gemma3", "general.file_type" to 15, tensorType = 12)
        val other = gguf("other.gguf", "general.architecture" to "llama", "general.file_type" to 15, tensorType = 12)
        assertEquals(true, GgufModelPolicy.requireUsableModel(gemma, ComputeTarget.NPU))
        assertEquals(false, GgufModelPolicy.requireUsableModel(other, ComputeTarget.CPU))
        assertThrows(IllegalArgumentException::class.java) { GgufModelPolicy.requireUsableModel(other, ComputeTarget.NPU) }
    }

    @Test
    fun `ordinary Q4_0 GGUF remains NPU selectable`() {
        val model = gguf("q4.gguf", "general.architecture" to "llama", "general.file_type" to 2, tensorType = 2)
        assertEquals(true, GgufModelPolicy.requireUsableModel(model, ComputeTarget.NPU))
    }

    private fun gguf(
        name: String,
        vararg metadata: Pair<String, Any>,
        includeTensor: Boolean = true,
        tensorType: Int = 0,
    ): File {
        val contents = ByteArrayOutputStream().apply {
            fun int(value: Int) = write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
            fun long(value: Long) = write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array())
            fun string(value: String) {
                val bytes = value.toByteArray()
                long(bytes.size.toLong())
                write(bytes)
            }

            write("GGUF".toByteArray())
            int(3)
            long(1)
            long(metadata.size.toLong())
            for ((key, value) in metadata) {
                string(key)
                when (value) {
                    is Boolean -> {
                        int(7)
                        write(if (value) 1 else 0)
                    }
                    is Int -> {
                        int(4)
                        int(value)
                    }
                    is String -> {
                        int(8)
                        string(value)
                    }
                    else -> error("Unsupported fixture type")
                }
            }
            string("weight")
            int(1)
            long(when (tensorType) {
                2 -> 32
                12 -> 256
                else -> 1
            })
            int(tensorType)
            long(0)
            write(ByteArray((32 - size() % 32) % 32))
            if (includeTensor) write(ByteArray(when (tensorType) {
                2 -> 18
                12 -> 144
                else -> 4
            }))
        }.toByteArray()
        return folder.newFile(name).apply { writeBytes(contents) }
    }
}
