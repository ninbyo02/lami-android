package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.ui.model.InferenceStats
import io.github.ninbyo02.lami.ui.screens.settings.InferenceStatsDisplayMode

private val diagnosticCategory = Regex("[A-Za-z0-9_.-]{1,100}")
private val diagnosticNumber = Regex("-?[0-9]+(?:\\.[0-9]+)?")
private val diagnosticMetric = Regex("[a-z0-9_]+_(?:length|count|ms|ns|bytes|mb|tokens|chars|ratio|percent|pid)")
private val diagnosticFlag = Regex("[a-z0-9_]+_(?:exists|enabled|requested|started|finished|used|reused|closed|ignored|detected|suspected|available|blocked|present|invalidated|acquired|created|configured)")
private val diagnosticPath = Regex(
    """(?:^|[\s"'()=:,\[{])(?:/[\p{L}\p{N}._~/-]|[A-Za-z]:[/\\]|\\{2}|\.\.?[/\\])|(?:file|content):[/\\]""",
    RegexOption.IGNORE_CASE,
)
private val privateInferenceDiagnosticKey = Regex(
    "(?:.*_)?(?:model_(?:path|file)|library_path|artifact_path|cache_dir|native_library_dir|" +
        "(?:exception|cause|error)_message(?:_raw|_sanitized)?|exception_chain|stack_trace|abort_message|backtrace_head)",
)
private val emptyDiagnosticValues = setOf("-", "none", "null", "unknown", "unavailable")
private val releaseDiagnosticCategories = setOf(
    "stage", "status", "reason", "failure_stage", "selected_backend", "requested_backend",
    "effective_backend", "route_family", "backend_evidence", "preferred_backend",
    "preferred_backend_setting", "npu_standard_route_setting", "npu_standard_route_mode",
    "effective_npu_standard_route_mode", "engine_config_backend", "selected_model_slot",
    "model_kind", "baseline_role", "gpu_backend_setting", "gpu_timeout_stage",
    "gpu_watchdog_mode", "gpu_watchdog_failure_stage", "gpu_last_known_stage",
    "guard_recommendation", "blocked_reason", "failure_exception_class", "failure_cause_class",
    "failure_root_cause_class", "reflection_target_exception_class", "gpu_callback_exception_class",
    "gpu_generate_exception_class", "normal_chat_exception_class", "normal_chat_selected_model_slot",
    "normal_chat_requested_preferred_backend", "normal_chat_applied_preferred_backend",
    "normal_chat_engine_create_stage", "gpu_selected_model_slot", "gpu_normal_chat_engine_config_style",
    "gpu_recommended_next_config_variant", "normal_chat_engine_config_style",
)
private val standaloneDiagnosticFlags = setOf("timeout", "fresh_crash", "fallback_used")

internal fun containsDiagnosticPath(value: String): Boolean = diagnosticPath.containsMatchIn(value)

internal fun isPrivateInferenceDiagnosticValue(key: String, value: String): Boolean =
    containsDiagnosticPath(value) || (key.matches(privateInferenceDiagnosticKey) && value !in emptyDiagnosticValues)

/** Drop paths and exception text before emitting diagnostics, including in developer mode. */
internal fun inferenceDiagnosticOutputLines(lines: List<String>, includeDeveloperDetails: Boolean): List<String> =
    if (includeDeveloperDetails) {
        lines.filterNot { isPrivateInferenceDiagnosticValue(it.substringBefore('='), it.substringAfter('=', it)) }
    } else {
        releaseSafeInferenceDiagnosticLines(lines)
    }

/** Release diagnostics retain structured measurements and classifications only. */
internal fun releaseSafeInferenceDiagnosticLines(lines: List<String>): List<String> = lines.filter { line ->
    val key = line.substringBefore('=')
    val value = line.substringAfter('=', "")
    when {
        key in releaseDiagnosticCategories -> diagnosticCategory.matches(value)
        diagnosticMetric.matches(key) -> value == "unavailable" || diagnosticNumber.matches(value)
        key in standaloneDiagnosticFlags || diagnosticFlag.matches(key) -> value in setOf("true", "false", "unavailable")
        else -> false
    }
}

internal fun allowedInferenceStatsMode(
    requested: InferenceStatsDisplayMode,
    developerDetails: Boolean = BuildConfig.DEBUG,
): InferenceStatsDisplayMode = if (developerDetails || requested != InferenceStatsDisplayMode.DEVELOPER) {
    requested
} else {
    InferenceStatsDisplayMode.DETAILED
}

private fun publicModelLabel(value: String?): String? = value?.takeIf {
    it.isNotBlank() && '/' !in it && '\\' !in it && it.none(Char::isISOControl)
}

/** The public clipboard text is rebuilt from statistics, including for old saved traces. */
internal fun InferenceStats.forPublicDiagnosticCopy(): InferenceStats = copy(
    modelName = publicModelLabel(modelName),
    model = publicModelLabel(model),
    modelLabel = publicModelLabel(modelLabel),
    notes = null,
    localSourceSummary = null,
    deviceLabel = null,
    finishReason = finishReason?.takeIf {
        it in setOf("stop", "length", "eos", "error", "cancelled", "unknown", NpuStandardRouteS1Contract.FALLBACK_SAFE_GREETING)
    },
    tokenCountMode = tokenCountMode?.takeIf {
        it in setOf("exact", "estimated", "unavailable", "unknown", "native_reported", "estimated_code_points")
    },
)
