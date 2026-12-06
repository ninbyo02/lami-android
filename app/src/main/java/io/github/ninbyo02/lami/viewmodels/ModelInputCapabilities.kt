package io.github.ninbyo02.lami.viewmodels

enum class ModelCapability(val label: String) {
    TEXT("TXT"),
    IMAGE("IMG"),
    AUDIO("AUD"),
    VIDEO("VID"),
    TOOLS("TOOLS"),
}

/** A null value means that the selected model's capability is unknown. */
data class ModelInputCapabilities(
    val text: Boolean? = null,
    val image: Boolean? = null,
    val audio: Boolean? = null,
    val video: Boolean? = null,
    val tools: Boolean? = null,
    val reasons: Map<ModelCapability, String> = emptyMap(),
) {
    operator fun get(capability: ModelCapability): Boolean? = when (capability) {
        ModelCapability.TEXT -> text
        ModelCapability.IMAGE -> image
        ModelCapability.AUDIO -> audio
        ModelCapability.VIDEO -> video
        ModelCapability.TOOLS -> tools
    }
}
