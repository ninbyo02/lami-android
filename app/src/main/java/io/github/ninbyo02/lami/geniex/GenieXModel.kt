package io.github.ninbyo02.lami.geniex

import java.io.File
import org.json.JSONObject

internal fun isGgufModelName(name: String?): Boolean =
    name?.endsWith(".gguf", ignoreCase = true) == true

internal fun isLiteRtModelName(name: String?): Boolean =
    name?.endsWith(".litertlm", ignoreCase = true) == true

internal fun isLocalModelName(name: String?): Boolean =
    isLiteRtModelName(name) || isGgufModelName(name)

internal enum class ComputeTarget(val value: String) {
    CPU("cpu"), GPU("gpu"), NPU("npu"),
}

/** Digests used by registrations saved before projectors had their own metadata. */
internal enum class GenieXModelPair(
    val modelSha256: String,
    val projectorSha256: String,
    val projectorBytes: Long,
) {
    BOLT(
        "576045a32183bd9945ecf4b7b007592da8eaa9f277beb7de566101571b1b6628",
        "71efe04f5d6bff626717d2b052b441ac250c946ba0d9470f37f12af50b1ddb35",
        990_372_256L,
    ),
    UNCENSORED(
        "db136b97aa2d792ae75e20157e9d3c622606c541b4602ef10599ca31c01271af",
        "363c7e1403138648c29975d6aa5f756b629afa1547c060d67181169439e2f20c",
        985_654_240L,
    );

    fun projectorIn(directory: File) = directory.resolve("$projectorSha256.mmproj.gguf")
}

private val sha256Pattern = Regex("[0-9a-f]{64}")

internal data class GenieXProjector(
    val sha256: String,
    val bytes: Long,
    val supportsImage: Boolean,
    val supportsAudio: Boolean,
) {
    init {
        require(sha256Pattern.matches(sha256) && bytes > 0 && (supportsImage || supportsAudio))
    }

    fun storageFile(model: File): File = model.parentFile.resolve("${model.nameWithoutExtension}-$sha256.mmproj.gguf")

    fun toJson() = JSONObject().apply {
        put("sha256", sha256)
        put("bytes", bytes)
        put("supportsImage", supportsImage)
        put("supportsAudio", supportsAudio)
    }

    companion object {
        fun fromJson(json: JSONObject) = GenieXProjector(
            sha256 = json.getString("sha256"),
            bytes = json.getLong("bytes"),
            supportsImage = json.getBoolean("supportsImage"),
            supportsAudio = json.getBoolean("supportsAudio"),
        )
    }
}

internal fun File.isGenieXProjectorFor(model: File): Boolean {
    val directory = model.parentFile ?: return false
    if (parentFile != directory) return false
    val modelSha256 = model.nameWithoutExtension
    if (!sha256Pattern.matches(modelSha256)) return false
    if (name.startsWith("$modelSha256-") && name.endsWith(".mmproj.gguf")) {
        return sha256Pattern.matches(name.removePrefix("$modelSha256-").removeSuffix(".mmproj.gguf"))
    }
    return GenieXModelPair.entries.any { pair ->
        pair.modelSha256 == modelSha256 && this == pair.projectorIn(directory) && length() == pair.projectorBytes
    }
}

internal data class GenieXModel(
    val displayName: String,
    val path: String,
    val canRequestNpu: Boolean,
    val projectorName: String? = null,
    val projector: GenieXProjector? = null,
) {
    val modelFile get() = File(path)
    private val legacyPair get() = GenieXModelPair.entries.firstOrNull { modelFile.nameWithoutExtension == it.modelSha256 }

    val imageInputSupported get() = projectorFile() != null && (projector?.supportsImage ?: true)
    val audioInputSupported get() = projectorFile() != null && (projector?.supportsAudio ?: true)

    fun projectorStorageFile(): File? {
        if (projectorName == null || modelFile.parentFile == null) return null
        return projector?.storageFile(modelFile) ?: legacyPair?.projectorIn(modelFile.parentFile)
    }

    fun projectorFile(): File? {
        val bytes = projector?.bytes ?: legacyPair?.projectorBytes ?: return null
        return projectorStorageFile()?.takeIf { it.isFile && it.length() == bytes }
    }

    fun toJson() = JSONObject().apply {
        put("displayName", displayName)
        put("path", path)
        put("canRequestNpu", canRequestNpu)
        put("npuCompatibilityRevision", GENIEX_NPU_COMPATIBILITY_REVISION)
        put("projectorName", projectorName)
        put("projector", projector?.toJson())
    }

    companion object {
        fun fromJson(json: JSONObject) = GenieXModel(
            displayName = json.getString("displayName"),
            path = json.getString("path"),
            canRequestNpu = json.getBoolean("canRequestNpu"),
            projectorName = if (json.isNull("projectorName")) null else json.getString("projectorName"),
            projector = json.optJSONObject("projector")?.let(GenieXProjector::fromJson),
        )
    }
}
