package io.github.ninbyo02.lami.geniex

import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class GgufProjectorCapabilities(
    val supportsImage: Boolean,
    val supportsAudio: Boolean,
    val visionProjectionDim: Long? = null,
    val audioProjectionDim: Long? = null,
)

internal const val GENIEX_NPU_COMPATIBILITY_REVISION = 1

/** Read the GGUF directory without allocating tensors or tokenizer arrays. */
internal object GgufModelPolicy {
    private const val MAGIC = 0x47475546
    private const val STRING = 8L
    private const val ARRAY = 9L
    private const val FILE_TYPE_Q4_0 = 2L
    private const val FILE_TYPE_Q4_K_M = 15L
    private const val TENSOR_TYPE_Q4_0 = 2L
    private const val TENSOR_TYPE_Q4_K = 12L
    private const val TENSOR_TYPE_Q6_K = 14L
    private val gemma3KQuantTypes = setOf(0L, 1L, 30L, TENSOR_TYPE_Q4_K, TENSOR_TYPE_Q6_K)
    private val defaultLimits = InspectionLimits()

    // Tokenizers can store several large arrays (tokens, merges, scores and types).
    // The size and count limits apply to each directory scan, including skipped values.
    internal data class InspectionLimits(
        val metadataEntries: Long = 65_536,
        val tensors: Long = 262_144,
        val arrayElements: Long = 8_388_608,
        val directoryBytes: Long = 256L * 1024 * 1024,
        val durationNanos: Long = 10_000_000_000L,
    )

    private class Inspection(
        private val context: CoroutineContext,
        val limits: InspectionLimits = defaultLimits,
        private val nanoTime: () -> Long = System::nanoTime,
    ) {
        private val started = nanoTime()

        fun checkpoint() {
            context.ensureActive()
            require(nanoTime() - started < limits.durationNanos) { "GGUFの検査が制限時間を超えました" }
        }

        fun <T> read(file: File, scan: (Cursor) -> T): T {
            checkpoint()
            return Cursor(file, this).use(scan).also { checkpoint() }
        }
    }

    fun checkPrefix(stream: DataInputStream) {
        require(stream.readInt() == MAGIC) { "GGUFファイルを選択してください" }
        require(Integer.reverseBytes(stream.readInt()) in 2..3) {
            "このGGUFのバージョンまたはバイト順に対応していません"
        }
    }

    suspend fun requireUsableModel(
        model: File,
        target: ComputeTarget,
        limits: InspectionLimits = defaultLimits,
        nanoTime: () -> Long = System::nanoTime,
    ): Boolean {
        val inspection = Inspection(currentCoroutineContext(), limits, nanoTime)
        val canRequestNpu = inspectNpuCompatibility(model, inspection)
        require(target != ComputeTarget.NPU || canRequestNpu) {
            "NPU指定にはQ4_0、またはGemma 3のQ4_K_MのGGUFが必要です"
        }
        return canRequestNpu
    }

    suspend fun inspectProjector(file: File): GgufProjectorCapabilities? =
        Inspection(currentCoroutineContext()).read(file) { cursor ->
            val header = cursor.readHeader()
            if (!header.isProjector) return@read null
            cursor.inspectTensorTypes(header)
            header.projector
        }

    suspend fun requireCompatibleProjector(model: File, projector: GgufProjectorCapabilities) {
        val projectionDimensions = listOfNotNull(
            projector.visionProjectionDim.takeIf { projector.supportsImage },
            projector.audioProjectionDim.takeIf { projector.supportsAudio },
        )
        if (projectionDimensions.isEmpty()) return

        // These metadata fields describe the language model's base embedding width.
        // The runtime validates tensor and architecture compatibility when loading the pair.
        val inspection = Inspection(currentCoroutineContext())
        val architecture = model.readMetadata(inspection, "general.architecture") { metadataString(it, 128) }
            ?: return
        val embeddingDim = model.readMetadata(inspection, "$architecture.embedding_length") { metadataU32(it) }
            ?: return
        require(projectionDimensions.all { it == embeddingDim }) {
            "モデル本体と mmproj の埋め込み次元が一致しません"
        }
    }

    private data class Header(
        val tensorCount: Long,
        val architecture: String,
        val kind: String,
        val fileType: Long?,
        val alignment: Long,
        val splitCount: Long,
        val projector: GgufProjectorCapabilities,
    ) {
        val isProjector: Boolean get() = architecture == "clip" || kind == "mmproj"
    }

    private fun Cursor.readHeader(): Header {
        val (tensorCount, metadataCount) = readDirectoryPrefix()
        var entries = metadataCount
        var architecture = ""
        var kind = "model"
        var fileType: Long? = null
        var alignment = 32L
        var splitCount = 1L
        var hasVision = false
        var hasAudio = false
        var visionProjectionDim: Long? = null
        var audioProjectionDim: Long? = null
        while (entries-- > 0) {
            val key = string(65_535, truncate = false)
            val type = u32()
            when (key) {
                "general.architecture" -> architecture = metadataString(type, 128)
                "general.type" -> kind = metadataString(type, 32)
                "general.file_type" -> fileType = metadataU32(type)
                "general.alignment" -> alignment = metadataU32(type)
                "split.count" -> splitCount = splitCount(type)
                "clip.has_vision_encoder" -> hasVision = metadataBoolean(type)
                "clip.has_audio_encoder" -> hasAudio = metadataBoolean(type)
                "clip.vision.projection_dim" -> visionProjectionDim = metadataU32(type)
                "clip.audio.projection_dim" -> audioProjectionDim = metadataU32(type)
                else -> skipValue(type)
            }
        }
        // Legacy CLIP converters can record the vision encoder's width or zero here.
        val projector = GgufProjectorCapabilities(
            supportsImage = hasVision,
            supportsAudio = hasAudio,
            visionProjectionDim = visionProjectionDim?.takeIf { kind == "mmproj" && it > 0 },
            audioProjectionDim = audioProjectionDim?.takeIf { kind == "mmproj" && it > 0 },
        )
        return Header(tensorCount, architecture, kind, fileType, alignment, splitCount, projector)
    }

    private fun <T> File.readMetadata(
        inspection: Inspection,
        key: String,
        readValue: Cursor.(Long) -> T,
    ): T? = inspection.read(this) { cursor ->
        var entries = cursor.readDirectoryPrefix().second
        while (entries-- > 0) {
            val entryKey = cursor.string(65_535, truncate = false)
            val type = cursor.u32()
            if (entryKey == key) return@read cursor.readValue(type)
            cursor.skipValue(type)
        }
        null
    }

    private fun inspectNpuCompatibility(model: File, inspection: Inspection): Boolean = inspection.read(model) { cursor ->
        val header = cursor.readHeader()
        require(header.architecture.isNotBlank() && !header.isProjector && header.kind == "model") {
            "テキスト生成用のGGUFモデルを選択してください"
        }
        val tensorTypes = cursor.inspectTensorTypes(header)
        val q4Count = tensorTypes[TENSOR_TYPE_Q4_0] ?: 0L
        val otherCount = tensorTypes.filterKeys { it != TENSOR_TYPE_Q4_0 }.values.maxOrNull() ?: 0L
        val q4Compatible = q4Count > 0 &&
            (header.fileType == FILE_TYPE_Q4_0 || (header.fileType == null && q4Count > otherCount))
        // The pinned Hexagon runtime has Q4_K/Q6_K kernels. The Gemma 3
        // Q4_K_M mix was verified with the text-model weights on SM8750.
        val gemma3KCompatible = header.architecture == "gemma3" &&
            header.fileType == FILE_TYPE_Q4_K_M && (tensorTypes[TENSOR_TYPE_Q4_K] ?: 0L) > 0 &&
            tensorTypes.keys.all { it in gemma3KQuantTypes }
        q4Compatible || gemma3KCompatible
    }

    private fun Cursor.inspectTensorTypes(header: Header): Map<Long, Long> {
        val alignment = header.alignment
        require(header.tensorCount > 0) { "無効なGGUFヘッダーです" }
        require(header.splitCount <= 1) { "分割版は、単一ファイルにまとめたGGUFを選択してください" }
        require(alignment > 0 && (alignment and (alignment - 1)) == 0L) {
            "GGUFのデータ境界が不正です"
        }
        require(header.tensorCount <= remaining / 24) { "GGUFのテンソル一覧が途中で切れています" }
        val tensorTypes = mutableMapOf<Long, Long>()
        var requiredDataBytes = 0L
        var tensors = header.tensorCount
        while (tensors-- > 0) {
            skipString()
            val dimensions = u32()
            require(dimensions in 1L..4L) { "GGUFのテンソル形状が不正です" }
            val shape = LongArray(dimensions.toInt()) { u64().also { require(it > 0) } }
            val type = u32()
            val offset = u64()
            require(offset % alignment == 0L) { "GGUFのテンソル位置が不正です" }
            val end = Math.addExact(offset, knownTensorBytes(type, shape))
            requiredDataBytes = maxOf(requiredDataBytes, end)
            tensorTypes[type] = (tensorTypes[type] ?: 0L) + 1L
        }
        val padding = (alignment - position % alignment) % alignment
        require(padding <= remaining && requiredDataBytes <= remaining - padding) {
            "GGUFの重みデータが途中で切れています"
        }
        return tensorTypes
    }

    private fun knownTensorBytes(type: Long, shape: LongArray): Long {
        // Common GGML storage types. GenieX validates the complete tensor
        // layout, including newer quantizations, when it opens the model.
        val (block, bytes) = when (type) {
            0L -> 1L to 4L // F32
            1L, 30L -> 1L to 2L // F16, BF16
            2L -> 32L to 18L // Q4_0
            3L -> 32L to 20L // Q4_1
            6L -> 32L to 22L // Q5_0
            7L -> 32L to 24L // Q5_1
            8L -> 32L to 34L // Q8_0
            10L -> 256L to 84L // Q2_K
            11L -> 256L to 110L // Q3_K
            12L -> 256L to 144L // Q4_K
            13L -> 256L to 176L // Q5_K
            14L -> 256L to 210L // Q6_K
            else -> return 1L
        }
        require(shape[0] % block == 0L) { "GGUFの量子化ブロックの幅が不正です" }
        val elements = shape.fold(1L, Math::multiplyExact)
        return Math.multiplyExact(elements / block, bytes)
    }

    private class Cursor(file: File, private val inspection: Inspection) : Closeable {
        private val length = file.length()
        private val input = DataInputStream(file.also {
            require(it.isFile && it.canRead()) { "モデルファイルを読み込めません" }
        }.inputStream().buffered(64 * 1024))
        var position = 0L
            private set
        val remaining get() = length - position
        private var remainingArrayElements = inspection.limits.arrayElements

        private fun reserve(bytes: Long) {
            inspection.checkpoint()
            require(bytes in 0..remaining) { "GGUFデータが途中で切れています" }
            require(bytes <= inspection.limits.directoryBytes - position) { "GGUFのディレクトリが大きすぎます" }
            position += bytes
        }

        fun readDirectoryPrefix(): Pair<Long, Long> {
            reserve(8)
            checkPrefix(input)
            val tensorCount = u64()
            val metadataCount = u64()
            require(tensorCount <= inspection.limits.tensors) { "GGUFのテンソルが多すぎます" }
            require(metadataCount <= inspection.limits.metadataEntries) { "GGUFのメタデータ項目が多すぎます" }
            require(metadataCount <= remaining / 13) { "無効なGGUFヘッダーです" }
            return tensorCount to metadataCount
        }

        fun u32(): Long {
            reserve(4)
            return Integer.toUnsignedLong(Integer.reverseBytes(input.readInt()))
        }

        fun u64(): Long {
            reserve(8)
            return java.lang.Long.reverseBytes(input.readLong()).also { require(it >= 0) }
        }

        private fun skip(bytes: Long) {
            reserve(bytes)
            input.skipNBytes(bytes)
        }

        fun string(limit: Int, truncate: Boolean = true): String {
            val size = u64()
            require(truncate || size <= limit) { "GGUFメタデータのキーが長すぎます" }
            require(size <= remaining) { "GGUF文字列が途中で切れています" }
            val prefix = minOf(size, limit.toLong()).toInt()
            val bytes = ByteArray(prefix)
            reserve(prefix.toLong())
            input.readFully(bytes)
            skip(size - prefix)
            return bytes.toString(Charsets.UTF_8)
        }

        fun skipString() = skip(u64())

        fun metadataString(type: Long, limit: Int): String {
            require(type == STRING) { "GGUFメタデータの型が不正です" }
            return string(limit)
        }

        fun metadataU32(type: Long): Long {
            require(type == 4L) { "GGUFメタデータの型が不正です" }
            return u32()
        }

        fun metadataBoolean(type: Long): Boolean {
            require(type == 7L) { "GGUFメタデータの型が不正です" }
            reserve(1)
            return input.readBoolean()
        }

        fun splitCount(type: Long): Long = if (type == 2L) {
            reserve(2)
            java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(input.readShort())).toLong()
        } else {
            metadataU32(type)
        }

        fun skipValue(type: Long) {
            when (type) {
                STRING -> skipString()
                ARRAY -> {
                    val elementType = u32()
                    var count = u64()
                    require(count <= remainingArrayElements) { "GGUFのメタデータ配列の要素が多すぎます" }
                    remainingArrayElements -= count
                    if (elementType == STRING) {
                        require(count <= remaining / 8) { "GGUF配列が途中で切れています" }
                        while (count-- > 0) skipString()
                    } else {
                        skip(Math.multiplyExact(count, scalarBytes(elementType)))
                    }
                }
                else -> skip(scalarBytes(type))
            }
        }

        private fun scalarBytes(type: Long): Long = when (type) {
            0L, 1L, 7L -> 1L
            2L, 3L -> 2L
            4L, 5L, 6L -> 4L
            10L, 11L, 12L -> 8L
            else -> throw IllegalArgumentException("GGUFメタデータの型が不正です")
        }

        override fun close() = input.close()
    }
}
