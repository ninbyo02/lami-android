package io.github.ninbyo02.lami.models

/** Planning estimates, NOT measured runtime requirements or a compatibility guarantee. */
internal data class ModelCenterDevice(
    val soc: String,
    val totalRamBytes: Long,
    val availableRamBytes: Long,
    val lowRam: Boolean,
    val freeStorageBytes: Long,
    val cpuRuntime: Boolean,
    val gpuRuntime: Boolean,
    val npuRuntime: Boolean,
)

internal enum class ModelSetupMode { SERVER, LOCAL_TEXT, LOCAL_MEDIA, MANUAL }
internal enum class ModelCandidateStatus { CANDIDATE, NO_RUNTIME, LOW_RAM, LOW_STORAGE, UNKNOWN }

internal data class ModelCandidate(
    val model: ModelPackage,
    val withProjector: Boolean,
    val additionalBytes: Long,
    val status: ModelCandidateStatus,
    val lowAvailableRam: Boolean,
)

/** Conservative admission hints. A download remains available manually and never auto-activates a runtime. */
internal object ModelCenterRecommendation {
    private const val GIB = 1_073_741_824L
    private const val STORAGE_RESERVE = 512L * 1024L * 1024L
    private const val TEXT_RAM_FLOOR = 10L * GIB
    private const val MEDIA_RAM_FLOOR = 12L * GIB

    fun assess(
        device: ModelCenterDevice,
        model: ModelPackage,
        withProjector: Boolean,
        alreadyPresentBytes: Map<String, Long> = emptyMap(),
    ): ModelCandidate {
        val artifacts = model.files(withProjector)
        val bytes = artifacts.sumOf { it.bytes - (alreadyPresentBytes[it.sha256] ?: 0L).coerceIn(0L, it.bytes) }
        val estimatedRam = maxOf(
            if (withProjector) MEDIA_RAM_FLOOR else TEXT_RAM_FLOOR,
            artifacts.sumOf { it.bytes } + 3L * GIB,
        )
        val status = when {
            !device.cpuRuntime -> ModelCandidateStatus.NO_RUNTIME
            device.totalRamBytes <= 0 || device.freeStorageBytes < 0 -> ModelCandidateStatus.UNKNOWN
            device.lowRam || device.totalRamBytes < estimatedRam -> ModelCandidateStatus.LOW_RAM
            device.freeStorageBytes < bytes + STORAGE_RESERVE -> ModelCandidateStatus.LOW_STORAGE
            else -> ModelCandidateStatus.CANDIDATE
        }
        return ModelCandidate(model, withProjector, bytes, status,
            device.availableRamBytes in 1 until (artifacts.sumOf { it.bytes } + GIB))
    }

    fun choose(
        device: ModelCenterDevice,
        mode: ModelSetupMode,
        models: List<ModelPackage>,
        presentBytes: Map<String, Long> = emptyMap(),
    ): ModelCandidate? {
        if (mode == ModelSetupMode.SERVER || mode == ModelSetupMode.MANUAL) return null
        return models.asSequence()
            .filter { mode != ModelSetupMode.LOCAL_MEDIA || it.projector != null }
            .map { assess(device, it, mode == ModelSetupMode.LOCAL_MEDIA, presentBytes) }
            .filter { it.status == ModelCandidateStatus.CANDIDATE }
            // A smaller model is a better default until runtime benchmarks prove otherwise.
            .sortedWith(compareBy<ModelCandidate> { it.model.files(it.withProjector).sumOf { file -> file.bytes } }
                .thenBy { it.additionalBytes })
            .firstOrNull()
    }
}
