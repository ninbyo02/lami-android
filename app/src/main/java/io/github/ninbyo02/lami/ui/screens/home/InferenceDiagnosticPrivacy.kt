package io.github.ninbyo02.lami.ui.screens.home

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.ui.model.InferenceStats
import io.github.ninbyo02.lami.ui.screens.settings.InferenceStatsDisplayMode
import io.github.ninbyo02.lami.util.DebugTraceFile

private val diagnosticCategory = Regex("[A-Za-z0-9_.-]{1,100}")
private val diagnosticNumber = Regex("-?[0-9]+(?:\\.[0-9]+)?")
private val diagnosticMetric = Regex("[a-z0-9_]+_(?:length|count|ms|ns|bytes|mb|tokens|chars|ratio|percent|pid)")
private val diagnosticFlag = Regex("[a-z0-9_]+_(?:exists|enabled|requested|started|finished|used|reused|closed|ignored|detected|suspected|available|blocked|present|invalidated|acquired|created|configured)")
private val diagnosticPath = Regex(
    """(?:^|[\s"'()=:;,\[{])(?:/[\p{L}\p{N}._~/-]|[A-Za-z]:[/\\]|\\{2}|\.\.?[/\\])|(?:file|content):[/\\]""",
    RegexOption.IGNORE_CASE,
)
private val privateInferenceDiagnosticKey = Regex(
    "(?:.*_)?(?:model_path|library_path|artifact_path|cache_dir|native_library_dir|" +
        "(?:exception|cause|error)_message(?:_raw|_sanitized)?|stack_trace|abort_message|backtrace_head)",
)
private val emptyDiagnosticValues = setOf("-", "none", "null", "unknown", "unavailable")
private val throwableType = Regex("""(?:[A-Za-z_$][\w$]*\.)+[A-Za-z_$][\w$]*|[A-Za-z_$][\w$]*(?:Exception|Error|Throwable)""")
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

internal fun String.inferenceDiagnosticCode(): String =
    takeIf(diagnosticCategory::matches) ?: "unavailable"

private val npuPublicReasons = setOf(
    NpuStandardRouteS1Contract.REASON_SUCCESS,
    NpuStandardRouteS1Contract.REASON_COMPLETED_ROUTE_KILL_SWITCH_DISABLED,
    NpuStandardRouteS1Contract.REASON_EMPTY_AFTER_SANITIZE,
    NpuStandardRouteS1Contract.REASON_MIXED_LANGUAGE,
    NpuStandardRouteS1Contract.REASON_QUESTION_ECHO,
    NpuStandardRouteS1Contract.REASON_ASSISTANT_STUB,
    NpuStandardRouteS1Contract.REASON_RAW_ROLE_CONTAMINATION,
    NpuStandardRouteS1Contract.REASON_MODEL_NOT_NPU_COMPATIBLE,
)

internal fun NpuStandardRouteS1Result.storedDiagnosticReason(): String =
    reason.takeIf(npuPublicReasons::contains) ?: npuStandardRouteS1FailureKind(this)

internal fun containsDiagnosticPath(value: String): Boolean = diagnosticPath.containsMatchIn(value)

internal fun developerInferenceDiagnosticValue(key: String, value: String): String = when {
    value in emptyDiagnosticValues -> value
    key.endsWith("exception_chain") || key.endsWith("exception_cause_chain") ->
        value.split(" -> ").map { it.substringBefore(':').trim() }.filter(throwableType::matches)
            .joinToString(" -> ").ifBlank { "unavailable" }
    key == "held_engine_snapshot_before_destroy" ->
        value.split(';').joinToString(";") { field ->
            if (field.startsWith("model_path=") || containsDiagnosticPath(field)) {
                "${field.substringBefore('=')}=unavailable"
            } else {
                field
            }
        }
    key.matches(privateInferenceDiagnosticKey) || containsDiagnosticPath(value) -> "unavailable"
    key.endsWith("model_file") && ('/' in value || '\\' in value) -> "unavailable"
    else -> value
}

internal fun developerInferenceDiagnosticText(text: String): String = text.lineSequence().mapNotNull { line ->
    val separator = line.indexOf('=')
    if (separator > 0) {
        val key = line.substring(0, separator).substringAfterLast(": ").trim()
        line.substring(0, separator + 1) + developerInferenceDiagnosticValue(key, line.substring(separator + 1))
    } else {
        line.takeUnless(::containsDiagnosticPath)
    }
}.joinToString("\n")

/** Drop paths and exception text before emitting diagnostics, including in developer mode. */
internal fun inferenceDiagnosticOutputLines(lines: List<String>, includeDeveloperDetails: Boolean): List<String> =
    if (includeDeveloperDetails) {
        lines.map { line ->
            val key = line.substringBefore('=')
            if ('=' in line) "$key=${developerInferenceDiagnosticValue(key, line.substringAfter('='))}" else line
        }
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

/** Only use with diagnostic formatters that encode each free-text value on a single line. */
internal fun storedLocalInferenceDiagnosticSummary(text: String?): String? =
    text?.let { releaseSafeInferenceDiagnosticLines(it.lines()).joinToString("\n") }
        ?.takeIf(String::isNotBlank)

/** Generate NPU row metadata without passing the assistant display text through a diagnostic parser. */
internal fun NpuStandardRouteS1Result.storedDiagnosticSummary(): String = buildString {
    appendLine("selected_backend=NPU")
    appendLine("route_family=npu_standard")
    appendLine("status=${status.inferenceDiagnosticCode()}")
    appendLine("reason=${storedDiagnosticReason()}")
    appendLine("failure_stage=${npuStandardRouteS1FailureStage(this@storedDiagnosticSummary).inferenceDiagnosticCode()}")
    appendLine("quality_classification=${qualityClassification.inferenceDiagnosticCode()}")
    appendLine("run_decode_reached=$runDecodeReached")
    appendLine("fallback_used=$fallbackUsed")
    appendLine("timeout=$timeout")
    append("fresh_crash=$freshCrash")
}

internal fun allowedInferenceStatsMode(
    requested: InferenceStatsDisplayMode,
    developerDetails: Boolean = BuildConfig.DEBUG,
): InferenceStatsDisplayMode = if ((BuildConfig.DEBUG && developerDetails) || requested != InferenceStatsDisplayMode.DEVELOPER) {
    requested
} else {
    InferenceStatsDisplayMode.DETAILED
}

internal fun copyDeveloperInferenceDiagnostics(
    context: Context,
    session: DebugTraceFile.Session?,
    label: String,
    text: () -> String,
) {
    if (!DebugTraceFile.isActive(session)) return
    val clip = ClipData.newPlainText(label, developerInferenceDiagnosticText(text()))
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    DebugTraceFile.whileActive(session) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    }
}

internal fun diagnosticModelLabel(value: String?): String? = value?.takeIf {
    it.isNotBlank() && '/' !in it && '\\' !in it && it.none(Char::isISOControl)
}

internal fun diagnosticModelName(stats: InferenceStats): String? =
    diagnosticModelLabel(stats.modelName) ?: diagnosticModelLabel(stats.model) ?: diagnosticModelLabel(stats.modelLabel)

internal fun InferenceStats.withPublicDiagnosticLabels(): InferenceStats = copy(
    modelName = diagnosticModelLabel(modelName),
    model = diagnosticModelLabel(model),
    modelLabel = diagnosticModelLabel(modelLabel),
    finishReason = finishReason?.takeIf {
        it in setOf(
            "stop", "success", "length", "content_filter", "eos", "error", "cancelled", "unknown",
            NpuStandardRouteS1Contract.FALLBACK_SAFE_GREETING,
        )
    },
)

/** The public clipboard text is rebuilt from statistics, including for old saved traces. */
internal fun InferenceStats.forPublicDiagnosticCopy(): InferenceStats = withPublicDiagnosticLabels().copy(
    notes = null,
    localSourceSummary = null,
    deviceLabel = null,
    tokenCountMode = tokenCountMode?.takeIf {
        it in setOf("exact", "estimated", "unavailable", "unknown", "native_reported", "estimated_code_points")
    },
)
