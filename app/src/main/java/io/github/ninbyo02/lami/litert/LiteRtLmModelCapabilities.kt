package io.github.ninbyo02.lami.litert

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Capabilities declared by the container. The selected runtime still has to load the model. */
internal data class LiteRtLmModelCapabilities(
    val supportsAudio: Boolean,
    val supportsImage: Boolean,
    val backendConstraint: String?,
    val audioEncoderBackendConstraint: String?,
    val imageEncoderBackendConstraint: String?,
    val requiresAcceleratorDispatch: Boolean,
    val acceleratorManufacturer: String?,
    val acceleratorSocModel: String?,
    val audioRequiresAcceleratorDispatch: Boolean,
    val imageRequiresAcceleratorDispatch: Boolean,
) {
    companion object {
        fun inspect(file: File): LiteRtLmModelCapabilities? = readModel(file, ::readCapabilities)

        /** Checks the header and declared section bounds before opening the native engine. */
        fun hasCompleteContainer(file: File): Boolean = readModel(file, ::readContainerSections) != null
    }
}

private fun <T> readModel(file: File, read: (RandomAccessFile) -> T?): T? = try {
    RandomAccessFile(file, "r").use(read)
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: SecurityException) {
    null
}

private const val HEADER_PREFIX_SIZE = 32L
private const val MAX_HEADER_SIZE = 4 * 1024 * 1024L
private const val TFLITE_MODEL_SECTION = 3
private const val STRING_METADATA_VALUE = 9
private const val MAX_METADATA_ENTRIES = 128
private const val MAX_OPERATOR_CODES = 1024
private const val TFLITE_CUSTOM_OPERATOR = 32
private const val BUILD_STAMP_FIELD_SIZE = 125

// The ordinals below follow LiteRT-LM's litertlm_header_schema.fbs and TFLite schema.fbs.
private fun readContainerSections(file: RandomAccessFile): List<FlatBuffer.Table>? {
    val magic = ByteArray(8)
    file.readFully(magic)
    if (magic.decodeToString() != "LITERTLM" || Integer.reverseBytes(file.readInt()) != 1) return null
    file.seek(24)
    val headerEnd = java.lang.Long.reverseBytes(file.readLong())
    val fileLength = file.length()
    require(headerEnd in (HEADER_PREFIX_SIZE + 4)..minOf(fileLength, MAX_HEADER_SIZE))
    val header = FlatBuffer(file, HEADER_PREFIX_SIZE, headerEnd)
    val sections = header.root().childTable(1)?.tables(0, MAX_METADATA_ENTRIES) ?: return null
    sections.forEach { section ->
        val end = section.long(2)
        require(section.long(1) in headerEnd..end && end <= fileLength)
    }
    return sections.takeIf { it.isNotEmpty() }
}

private fun readCapabilities(file: RandomAccessFile): LiteRtLmModelCapabilities? {
    val containerSections = readContainerSections(file) ?: return null
    val sections = containerSections.mapNotNull { section ->
        if (section.byte(3) != TFLITE_MODEL_SECTION) return@mapNotNull null
        val metadata = section.tables(0, MAX_METADATA_ENTRIES).mapNotNull metadataEntry@{ item ->
            val key = item.string(0)?.lowercase() ?: return@metadataEntry null
            if (item.byte(1) != STRING_METADATA_VALUE) return@metadataEntry null
            val value = item.childTable(2)?.string(0) ?: return@metadataEntry null
            key to value
        }.toMap()
        ModelSection(
            type = metadata["model_type"]?.lowercase() ?: "tf_lite_prefill_decode",
            backendConstraint = metadata["backend_constraint"]?.trim()?.lowercase()?.takeIf(String::isNotEmpty),
            begin = section.long(1),
            end = section.long(2),
        )
    }.associateBy(ModelSection::type)

    val text = sections["tf_lite_prefill_decode"] ?: return null
    val audio = sections["tf_lite_audio_encoder_hw"]
    val audioAdapter = sections["tf_lite_audio_adapter"]
    val image = sections["tf_lite_vision_encoder"]
    val imageAdapter = sections["tf_lite_vision_adapter"]
    val supportsAudio = audio != null && audioAdapter != null
    val supportsImage = image != null && imageAdapter != null
    val textModel = text.model(file)
    val requiresAcceleratorDispatch = textModel.usesAcceleratorDispatch()
    val accelerator = if (requiresAcceleratorDispatch) textModel.acceleratorStamp() else null
    return LiteRtLmModelCapabilities(
        supportsAudio = supportsAudio,
        supportsImage = supportsImage,
        backendConstraint = text.backendConstraint,
        audioEncoderBackendConstraint = audio?.backendConstraint,
        imageEncoderBackendConstraint = image?.backendConstraint,
        requiresAcceleratorDispatch = requiresAcceleratorDispatch,
        acceleratorManufacturer = accelerator?.manufacturer,
        acceleratorSocModel = accelerator?.socModel,
        audioRequiresAcceleratorDispatch = supportsAudio &&
            (requireNotNull(audio).model(file).usesAcceleratorDispatch() ||
                requireNotNull(audioAdapter).model(file).usesAcceleratorDispatch()),
        imageRequiresAcceleratorDispatch = supportsImage &&
            (requireNotNull(image).model(file).usesAcceleratorDispatch() ||
                requireNotNull(imageAdapter).model(file).usesAcceleratorDispatch()),
    )
}

private data class ModelSection(val type: String, val backendConstraint: String?, val begin: Long, val end: Long) {
    fun model(file: RandomAccessFile): FlatBuffer.Table {
        require(end - begin >= 8)
        file.seek(begin + 4)
        val identifier = ByteArray(4)
        file.readFully(identifier)
        require(identifier.decodeToString() == "TFL3")
        return FlatBuffer(file, begin, end).root()
    }
}

// Tables may be anywhere in the section, including after large tensor buffers.
// Seek to the operator codes instead of reading or mapping the model weights.
private fun FlatBuffer.Table.usesAcceleratorDispatch(): Boolean = tables(1, MAX_OPERATOR_CODES).any { code ->
    (code.byte(0) == TFLITE_CUSTOM_OPERATOR || code.int(3) == TFLITE_CUSTOM_OPERATOR) &&
        code.string(1) == "DISPATCH_OP"
}

private data class AcceleratorStamp(val manufacturer: String, val socModel: String)

private fun FlatBuffer.Table.acceleratorStamp(): AcceleratorStamp? {
    val metadata = tables(6, MAX_METADATA_ENTRIES).firstOrNull { it.string(0) == "LiteRtStamp" } ?: return null
    // LiteRT's core/build_stamp.h defines two consecutive NUL-terminated 125-byte fields.
    val stamp = tableAt(4, metadata.int(1))?.bytes(0, BUILD_STAMP_FIELD_SIZE * 2) ?: return null
    if (stamp.size != BUILD_STAMP_FIELD_SIZE * 2) return null
    val manufacturer = stamp.stampField(0) ?: return null
    val socModel = stamp.stampField(BUILD_STAMP_FIELD_SIZE) ?: return null
    return AcceleratorStamp(manufacturer, socModel)
}

private fun ByteArray.stampField(start: Int): String? {
    val end = (start until start + BUILD_STAMP_FIELD_SIZE).firstOrNull { this[it] == 0.toByte() } ?: return null
    if (end == start || (start until end).any { this[it].toInt() !in 32..126 }) return null
    return decodeToString(startIndex = start, endIndex = end)
}

/** Read just the FlatBuffer fields used above, with all offsets relative to the current section. */
private class FlatBuffer(private val file: RandomAccessFile, private val begin: Long, private val end: Long) {
    fun root(): Table = table(offset(begin))

    fun table(position: Long): Table {
        val vtable = position - readInt(position)
        val vtableSize = readShort(vtable)
        val objectSize = readShort(vtable + 2)
        require(vtableSize >= 4 && vtableSize % 2 == 0 && objectSize >= 4)
        checkRange(vtable, vtableSize)
        checkRange(position, objectSize)
        return Table(position, vtable, vtableSize, objectSize)
    }

    inner class Table(
        private val position: Long,
        private val vtable: Long,
        private val vtableSize: Int,
        private val objectSize: Int,
    ) {
        private fun field(index: Int, width: Int): Long? {
            val entry = 4 + index * 2
            if (entry >= vtableSize) return null
            val displacement = readShort(vtable + entry)
            if (displacement == 0) return null
            require(displacement in 4..(objectSize - width))
            return position + displacement
        }

        fun reference(index: Int): Long? = field(index, 4)?.let(::offset)

        fun childTable(index: Int): Table? = reference(index)?.let(this@FlatBuffer::table)

        fun byte(index: Int): Int = field(index, 1)?.let(::readByte) ?: 0

        fun int(index: Int): Int = field(index, 4)?.let(::readInt) ?: 0

        fun long(index: Int): Long = field(index, 8)?.let { location ->
            seek(location, 8)
            java.lang.Long.reverseBytes(file.readLong())
        } ?: 0L

        fun string(index: Int): String? = reference(index)?.let { pointer ->
            val length = readInt(pointer)
            require(length in 0..4096)
            seek(pointer + 4, length + 1)
            val bytes = ByteArray(length)
            file.readFully(bytes)
            require(file.readUnsignedByte() == 0)
            bytes.decodeToString()
        }

        fun tables(index: Int, maximum: Int): List<Table> {
            val pointer = reference(index) ?: return emptyList()
            val size = readInt(pointer)
            require(size in 0..maximum)
            val items = pointer + 4
            checkRange(items, size * 4)
            return List(size) { table(offset(items + it * 4L)) }
        }

        fun tableAt(index: Int, item: Int): Table? {
            val pointer = reference(index) ?: return null
            val size = readInt(pointer)
            val items = pointer + 4
            require(size >= 0 && size <= (end - items) / 4)
            return if (item in 0 until size) table(offset(items + item * 4L)) else null
        }

        fun bytes(index: Int, maximum: Int): ByteArray? {
            val pointer = reference(index) ?: return null
            val length = readInt(pointer)
            if (length !in 0..maximum) return null
            seek(pointer + 4, length)
            return ByteArray(length).also(file::readFully)
        }
    }

    private fun offset(position: Long): Long {
        val relative = Integer.toUnsignedLong(readInt(position))
        require(relative >= 4 && relative < end - position)
        return position + relative
    }

    private fun readByte(position: Long): Int {
        seek(position, 1)
        return file.readUnsignedByte()
    }

    private fun readShort(position: Long): Int {
        seek(position, 2)
        return java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(file.readShort()))
    }

    private fun readInt(position: Long): Int {
        seek(position, 4)
        return Integer.reverseBytes(file.readInt())
    }

    private fun seek(position: Long, size: Int) {
        checkRange(position, size)
        file.seek(position)
    }

    private fun checkRange(position: Long, size: Int) {
        require(position >= begin && position <= end - size)
    }
}
