package io.github.ninbyo02.lami.litert

import io.github.ninbyo02.lami.litert.LiteRtLmModelFixture.Section
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiteRtLmModelCapabilitiesTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `audio capability comes from encoder and adapter sections independently of image support`() {
        val file = writeModel(
            Section("TF_LITE_PREFILL_DECODE", "CPU,GPU"),
            Section("tf_lite_audio_encoder_hw", "cpu"),
            Section("tf_lite_audio_adapter"),
            Section("tf_lite_vision_encoder", "gpu"),
            Section("tf_lite_vision_adapter", tflite = false),
        )

        val capabilities = requireNotNull(LiteRtLmModelCapabilities.inspect(file))
        assertTrue(capabilities.supportsAudio)
        assertFalse(capabilities.supportsImage)
        assertEquals("cpu,gpu", capabilities.backendConstraint)
        assertEquals("cpu", capabilities.audioEncoderBackendConstraint)
        assertFalse(capabilities.requiresAcceleratorDispatch)
    }

    @Test
    fun `a dispatch operator in the text and vision models is distinguished from CPU audio`() {
        val file = writeModel(
            Section("tf_lite_prefill_decode", operator = "DISPATCH_OP", stamp = "Qualcomm" to "SM8750"),
            Section("tf_lite_audio_encoder_hw", operator = "OTHER_CUSTOM_OP"),
            Section("tf_lite_audio_adapter"),
            Section("tf_lite_vision_encoder", "npu", operator = "DISPATCH_OP"),
            Section("tf_lite_vision_adapter"),
        )

        val capabilities = requireNotNull(LiteRtLmModelCapabilities.inspect(file))
        assertTrue(capabilities.supportsAudio)
        assertTrue(capabilities.supportsImage)
        assertTrue(capabilities.requiresAcceleratorDispatch)
        assertEquals("Qualcomm", capabilities.acceleratorManufacturer)
        assertEquals("SM8750", capabilities.acceleratorSocModel)
        assertFalse(capabilities.audioRequiresAcceleratorDispatch)
        assertTrue(capabilities.imageRequiresAcceleratorDispatch)
        assertEquals("npu", capabilities.imageEncoderBackendConstraint)
    }

    @Test
    fun `truncated sections and unsupported headers do not expose capabilities`() {
        val file = writeModel(Section("tf_lite_prefill_decode"), Section("tf_lite_audio_encoder_hw"))
        val capabilities = requireNotNull(LiteRtLmModelCapabilities.inspect(file))
        assertFalse(capabilities.supportsAudio)
        assertTrue(LiteRtLmModelCapabilities.hasCompleteContainer(file))
        RandomAccessFile(file, "rw").use { it.setLength(it.length() - 1) }
        assertNull(LiteRtLmModelCapabilities.inspect(file))
        assertFalse(LiteRtLmModelCapabilities.hasCompleteContainer(file))

        val wrongVersion = writeModel(Section("tf_lite_prefill_decode"))
        RandomAccessFile(wrongVersion, "rw").use {
            it.seek(8)
            it.writeInt(Integer.reverseBytes(2))
        }
        assertNull(LiteRtLmModelCapabilities.inspect(wrongVersion))
    }

    private fun writeModel(vararg sections: Section): File = LiteRtLmModelFixture.writeModel(
        temporary.newFile("model-${temporary.root.listFiles().orEmpty().size}.litertlm"),
        *sections,
    )
}

internal object LiteRtLmModelFixture {
    data class Section(
        val type: String,
        val backend: String? = null,
        val operator: String? = null,
        val tflite: Boolean = true,
        val stamp: Pair<String, String>? = null,
    )

    fun writeModel(file: File, vararg sections: Section): File {
        val header = FlatBufferFixture()
        val root = header.table(2, 1)
        header.reference(0, root)
        val sectionMetadata = header.table(1, 0)
        header.reference(header.field(root, 1), sectionMetadata)
        val objects = header.vector(sections.size)
        header.reference(header.field(sectionMetadata, 0), objects)
        val models = sections.mapIndexed { index, spec ->
            val model = tfliteModel(spec.operator, spec.stamp)
            val begin = (index + 1L) * 16 * 1024
            val section = header.table(4, 0, 1, 2, 3)
            header.reference(objects + 4 + index * 4, section)
            header.bytes.putLong(header.field(section, 1), begin)
            header.bytes.putLong(header.field(section, 2), begin + model.size)
            header.bytes.put(header.field(section, 3), if (spec.tflite) 3 else 1)
            val metadata = buildList {
                add("model_type" to spec.type)
                spec.backend?.let { add("backend_constraint" to it) }
            }
            val items = header.vector(metadata.size)
            header.reference(header.field(section, 0), items)
            metadata.forEachIndexed { itemIndex, (key, value) ->
                val entry = header.table(3, 0, 1, 2)
                header.reference(items + 4 + itemIndex * 4, entry)
                header.reference(header.field(entry, 0), header.string(key))
                header.bytes.put(header.field(entry, 1), 9)
                val valueTable = header.table(1, 0)
                header.reference(header.field(entry, 2), valueTable)
                header.reference(header.field(valueTable, 0), header.string(value))
            }
            begin to model
        }
        RandomAccessFile(file, "rw").use { output ->
            output.setLength(0)
            val data = header.data()
            output.write("LITERTLM".encodeToByteArray())
            output.writeInt(Integer.reverseBytes(1))
            output.write(ByteArray(12))
            output.writeLong(java.lang.Long.reverseBytes(32L + data.size))
            output.write(data)
            models.forEach { (offset, model) ->
                output.seek(offset)
                output.write(model)
            }
        }
        return file
    }

    private fun tfliteModel(operator: String?, stamp: Pair<String, String>?): ByteArray {
        val fixture = FlatBufferFixture(prefixBytes = 8)
        fixture.bytes.position(4)
        fixture.bytes.put("TFL3".encodeToByteArray())
        val fields = buildList {
            if (operator != null) add(1)
            if (stamp != null) addAll(listOf(4, 6))
        }
        val root = fixture.table(7, *fields.toIntArray())
        fixture.reference(0, root)
        if (operator != null) {
            val vector = fixture.vector(1)
            fixture.reference(fixture.field(root, 1), vector)
            val code = fixture.table(4, 0, 1, 3)
            fixture.reference(vector + 4, code)
            fixture.bytes.put(fixture.field(code, 0), 32)
            fixture.bytes.putInt(fixture.field(code, 3), 32)
            fixture.reference(fixture.field(code, 1), fixture.string(operator))
        }
        if (stamp != null) {
            val buffers = fixture.vector(2)
            fixture.reference(fixture.field(root, 4), buffers)
            fixture.reference(buffers + 4, fixture.table(1))
            val stampBuffer = fixture.table(1, 0)
            fixture.reference(buffers + 8, stampBuffer)
            val stampBytes = ByteArray(250)
            stamp.first.encodeToByteArray().copyInto(stampBytes)
            stamp.second.encodeToByteArray().copyInto(stampBytes, destinationOffset = 125)
            fixture.reference(fixture.field(stampBuffer, 0), fixture.byteVector(stampBytes))
            val metadata = fixture.vector(1)
            fixture.reference(fixture.field(root, 6), metadata)
            val entry = fixture.table(2, 0, 1)
            fixture.reference(metadata + 4, entry)
            fixture.reference(fixture.field(entry, 0), fixture.string("LiteRtStamp"))
            fixture.bytes.putInt(fixture.field(entry, 1), 1)
        }
        return fixture.data()
    }

    private class FlatBufferFixture(prefixBytes: Int = 4) {
        val bytes: ByteBuffer = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        private var end = prefixBytes

        fun table(fieldCount: Int, vararg present: Int): Int {
            val vtableSize = 4 + fieldCount * 2
            val objectSize = 8 + fieldCount * 8
            val vtable = reserve(vtableSize, 2)
            val table = reserve(objectSize, 8)
            bytes.putShort(vtable, vtableSize.toShort())
            bytes.putShort(vtable + 2, objectSize.toShort())
            present.forEach { bytes.putShort(vtable + 4 + it * 2, (field(table, it) - table).toShort()) }
            bytes.putInt(table, table - vtable)
            return table
        }

        fun field(table: Int, index: Int): Int = table + 8 + index * 8

        fun reference(location: Int, target: Int) {
            bytes.putInt(location, target - location)
        }

        fun vector(size: Int): Int = reserve(4 + size * 4, 4).also { bytes.putInt(it, size) }

        fun byteVector(data: ByteArray): Int {
            val offset = reserve(4 + data.size, 4)
            bytes.putInt(offset, data.size)
            bytes.position(offset + 4)
            bytes.put(data)
            return offset
        }

        fun string(value: String): Int {
            val data = value.encodeToByteArray()
            val offset = reserve(5 + data.size, 4)
            bytes.putInt(offset, data.size)
            bytes.position(offset + 4)
            bytes.put(data)
            return offset
        }

        fun data(): ByteArray = bytes.array().copyOf(end)

        private fun reserve(size: Int, alignment: Int): Int {
            val aligned = (end + alignment - 1) / alignment * alignment
            end = aligned + size
            return aligned
        }
    }
}
