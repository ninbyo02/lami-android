package io.github.ninbyo02.lami.ui.screens.home

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EngineConfig

// LiteRT-LM 0.10.0 uses its default image capacity. Callers validate image inputs.
internal fun createLiteRtLmEngineConfig(
    modelPath: String,
    backend: Backend,
    visionBackend: Backend?,
    audioBackend: Backend?,
    maxNumTokens: Int?,
    @Suppress("UNUSED_PARAMETER") maxNumImages: Int?,
    cacheDir: String?,
): EngineConfig = EngineConfig(
    modelPath = modelPath,
    backend = backend,
    visionBackend = visionBackend,
    audioBackend = audioBackend,
    maxNumTokens = maxNumTokens,
    cacheDir = cacheDir,
)
