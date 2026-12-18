package io.github.ninbyo02.lami.models

/** Slots are capabilities, not directories or interchangeable model files. */
internal enum class ModelRole { LLM, VISION, TTS, ASR, ROUTER, EMBEDDING, VLA }

internal data class PinnedModelFile(val name: String, val bytes: Long, val sha256: String) {
    init {
        require(name.matches(Regex("[A-Za-z0-9._-]+")) && name !in setOf(".", ".."))
        require(bytes > 0 && sha256.matches(Regex("[0-9a-f]{64}")))
    }
}

/** Shared transport contract: any future published role may expose fixed artifacts. */
internal interface PinnedModelSource {
    val artifacts: List<PinnedModelFile>
    fun url(file: PinnedModelFile): String
}

/** A projector belongs only to the pinned body in the same package. */
internal data class ModelPackage(
    val id: String,
    val title: String,
    val repository: String,
    val revision: String,
    val licenseUrl: String,
    val body: PinnedModelFile,
    val projector: PinnedModelFile?,
) : PinnedModelSource {
    init {
        require(id.matches(Regex("[a-z0-9-]+")))
        require(repository.matches(Regex("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")) && repository.split("/").none { it in setOf(".", "..") })
        require(revision.matches(Regex("[0-9a-f]{40}")))
        require(body.name != projector?.name)
    }
    val role = ModelRole.LLM
    override val artifacts: List<PinnedModelFile> get() = listOfNotNull(body, projector)
    fun files(withProjector: Boolean): List<PinnedModelFile> =
        if (withProjector) listOf(body, requireNotNull(projector)) else listOf(body)
    override fun url(file: PinnedModelFile): String {
        require(file in artifacts)
        return "https://huggingface.co/$repository/resolve/$revision/${file.name}"
    }
}

/** Mirrors reviewed upstream pins in distribution/huggingface/catalog.json.
 * Unpublished Light5/Laya and runtime binaries intentionally have no automatic URL.
 */
internal object ModelCenterCatalog {
    val packages = listOf(
        ModelPackage(
            "nemotron-bolt-e4b-q4-0", "Nemotron Bolt E4B Q4_0",
            "bartowski/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF", "7a243bc11b80212594a71d2ecddde5798a43e265",
            "https://huggingface.co/nvidia/NVIDIA-Nemotron-3.5-Bolt-E4B-BF16",
            PinnedModelFile("NVIDIA-Nemotron-3.5-Bolt-E4B-Q4_0.gguf", 5223863648L, "576045a32183bd9945ecf4b7b007592da8eaa9f277beb7de566101571b1b6628"),
            PinnedModelFile("mmproj-NVIDIA-Nemotron-3.5-Bolt-E4B-f16.gguf", 990373664L, "64c6e621ee6a791765ad251f808b3981da5a1722c52b0ed473f0e4156617e6e2"),
        ),
        ModelPackage(
            "nemotron-bolt-e4b-official-q4-k-m", "Nemotron Bolt E4B Q4_K_M",
            "nvidia/NVIDIA-Nemotron-3.5-Bolt-E4B-4GB", "f42033d1f1cbbb6c01610ee05d33644e7a611f49",
            "https://openmdw.ai/license/1-1/",
            PinnedModelFile("Nemotron-3.5-Bolt-E4B-Q4_K_M.gguf", 6180446624L, "813360d24b7a366bd376f6ad479d4064d33c00568a9ca69eee514832f31f6514"),
            PinnedModelFile("Nemotron-3.5-Bolt-E4B-mmproj-BF16.gguf", 991551840L, "c63a6789192d19d8880b0a63c2d56cbda10a3e8f647ed3fd25deceb0bd00244b"),
        ),
    )
}
