package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.ui.components.LocalInferenceEngineState
















internal const val GPU_TIMEOUT_PARTIAL_PRESERVED_APPLY_RESULT =
    "timeout-partial-output-preserved"

internal fun isGpuTimeoutPartialPreservedFailure(
    isErrorState: Boolean,
    response: String?,
    preferredBackendApplyResult: String?,
): Boolean =
    isErrorState &&
        !response.isNullOrBlank() &&
        preferredBackendApplyResult == GPU_TIMEOUT_PARTIAL_PRESERVED_APPLY_RESULT
