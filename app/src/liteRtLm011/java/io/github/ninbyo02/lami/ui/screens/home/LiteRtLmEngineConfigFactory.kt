package io.github.ninbyo02.lami.ui.screens.home

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EngineConfig

internal fun createLiteRtLmEngineConfig(
    modelPath: String,
    backend: Backend,
    visionBackend: Backend?,
    audioBackend: Backend?,
    maxNumTokens: Int?,
    maxNumImages: Int?,
    cacheDir: String?,
): EngineConfig = EngineConfig(
    modelPath = modelPath,
    backend = backend,
    visionBackend = visionBackend,
    audioBackend = audioBackend,
    maxNumTokens = maxNumTokens,
    maxNumImages = maxNumImages,
    cacheDir = cacheDir,
)
