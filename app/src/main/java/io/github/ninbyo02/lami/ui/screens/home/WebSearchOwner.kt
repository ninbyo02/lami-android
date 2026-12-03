package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.ui.components.InferenceTarget

/** Binds retrieval to the draft and inference destination, including server/model switches. */
internal data class WebSearchOwner(val chatId: Int, val draft: String, val destination: String)

internal fun webSearchDestination(target: InferenceTarget, localModel: String?, server: String, provider: String, model: String?): String =
    when (target) {
        InferenceTarget.LOCAL -> "local:${localModel.orEmpty()}"
        InferenceTarget.SERVER -> "server:$provider:$server:${model.orEmpty()}"
    }
