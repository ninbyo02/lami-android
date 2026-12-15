package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.drive.THREE_PHASE_MAX_FIELD_LENGTH
import io.github.ninbyo02.lami.drive.ThreePhaseYFields
import io.github.ninbyo02.lami.drive.ThreePhaseYSolution
import io.github.ninbyo02.lami.drive.ThreePhaseYVerification
import io.github.ninbyo02.lami.drive.readThreePhaseYFields
import io.github.ninbyo02.lami.drive.solveThreePhaseY
import io.github.ninbyo02.lami.util.ChatAttachmentImagePreparer
import io.github.ninbyo02.lami.util.readJapaneseImageText
import io.github.ninbyo02.lami.viewmodels.OllamaViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class ThreePhaseYReviewRequest(
    val prompt: String,
    val image: String?,
    val resumeChat: (() -> Unit)? = null,
)

@Composable
internal fun ThreePhaseYReviewDialog(
    request: ThreePhaseYReviewRequest,
    onDismiss: () -> Unit,
    onSave: (suspend (String?, ThreePhaseYSolution) -> Unit)?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val promptFields = remember(request.prompt) { readThreePhaseYFields(request.prompt) ?: ThreePhaseYFields() }
    var voltage by rememberSaveable { mutableStateOf(promptFields.lineVoltage) }
    var resistance by rememberSaveable { mutableStateOf(promptFields.resistance) }
    var reactance by rememberSaveable { mutableStateOf(promptFields.reactance) }
    var image by rememberSaveable { mutableStateOf(request.image) }
    var lastReadImage by rememberSaveable { mutableStateOf<String?>(null) }
    var imageNeedsInput by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val reading = image != lastReadImage
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            lastReadImage = null
            image = uri.toString()
            saveFailed = false
        }
    }
    LaunchedEffect(image, lastReadImage) {
        val sourceImage = image?.takeUnless { it == lastReadImage } ?: return@LaunchedEffect
        val text = try {
            withTimeoutOrNull(20_000) { readJapaneseImageText(context.applicationContext, Uri.parse(sourceImage)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val fields = readThreePhaseYFields(request.prompt + "\n" + text.orEmpty())
        if (fields == null && sourceImage == request.image && request.resumeChat != null) {
            onDismiss()
            request.resumeChat.invoke()
            return@LaunchedEffect
        }
        val read = fields ?: promptFields
        voltage = read.lineVoltage
        resistance = read.resistance
        reactance = read.reactance
        imageNeedsInput = read.conditions() == null
        lastReadImage = sourceImage
    }

    val solution = remember(voltage, resistance, reactance, reading) {
        if (reading) null else ThreePhaseYFields(voltage, resistance, reactance).conditions()?.let(::solveThreePhaseY)
    }
    AlertDialog(
        modifier = Modifier.testTag("three_phase_y_dialog"),
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.three_phase_y_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.three_phase_y_conditions_hint))
                if (reading) {
                    Text(stringResource(R.string.three_phase_y_reading))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    TextButton(
                        enabled = !saving,
                        onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    ) { Text(stringResource(R.string.three_phase_y_pick_image)) }
                    if (imageNeedsInput && solution == null) Text(stringResource(R.string.three_phase_y_image_needs_input))
                    ThreePhaseYField(R.string.three_phase_y_line_voltage, "line_voltage", voltage, !saving) { voltage = it }
                    ThreePhaseYField(R.string.three_phase_y_resistance, "resistance", resistance, !saving) { resistance = it }
                    ThreePhaseYField(R.string.three_phase_y_reactance, "reactance", reactance, !saving) { reactance = it }
                    if (solution == null && listOf(voltage, resistance, reactance).all(String::isNotBlank)) {
                        Text(stringResource(R.string.three_phase_y_invalid), color = MaterialTheme.colorScheme.error)
                    }
                    if (solution != null) {
                        threePhaseYAnswerLines(context, solution).forEach { Text(it) }
                        Text(
                            stringResource(solution.verification.label),
                            modifier = Modifier.testTag("three_phase_y_verification"),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(stringResource(R.string.three_phase_y_check_equations))
                    }
                    if (saveFailed) Text(stringResource(R.string.three_phase_y_save_failed), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (onSave != null) Button(
                modifier = Modifier.testTag("three_phase_y_save"),
                enabled = solution != null && !saving,
                onClick = {
                    if (saving || solution == null) return@Button
                    focus.clearFocus()
                    saving = true
                    saveFailed = false
                    scope.launch {
                        try {
                            onSave(image, solution)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            Log.w("ThreePhaseY", "Saving circuit answer failed", failure)
                            saveFailed = true
                        } finally {
                            saving = false
                        }
                    }
                },
            ) { Text(stringResource(if (saving) R.string.three_phase_y_saving else R.string.three_phase_y_save)) }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.drive_lite_close)) } },
    )
}

@Composable
private fun ThreePhaseYField(label: Int, tag: String, value: String, enabled: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.take(THREE_PHASE_MAX_FIELD_LENGTH + 1)) },
        modifier = Modifier.fillMaxWidth().testTag("three_phase_y_$tag"),
        label = { Text(stringResource(label)) },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
    )
}

private val ThreePhaseYVerification.label: Int
    get() = when (this) {
        ThreePhaseYVerification.VERIFIED -> R.string.three_phase_y_verified
        ThreePhaseYVerification.MISMATCH -> R.string.three_phase_y_mismatch
        ThreePhaseYVerification.UNAVAILABLE -> R.string.three_phase_y_unavailable
    }

private fun threePhaseYAnswerLines(context: Context, solution: ThreePhaseYSolution): List<String> = with(solution) {
    listOf(
        context.getString(R.string.three_phase_y_result_impedance, impedance.stripTrailingZeros().toPlainString()),
        context.getString(R.string.three_phase_y_result_phase_voltage, answer.phaseVoltage.toPlainString()),
        context.getString(R.string.three_phase_y_result_current, answer.lineCurrent.toPlainString()),
        context.getString(R.string.three_phase_y_result_power, answer.activePower.stripTrailingZeros().toPlainString()),
    )
}

internal suspend fun saveThreePhaseYTurn(
    context: Context,
    viewModel: OllamaViewModel,
    chatId: Int,
    prompt: String,
    image: String?,
    solution: ThreePhaseYSolution,
) {
    val (voltage, resistance, reactance) = solution.conditions
    val conditions = context.getString(
        R.string.three_phase_y_summary, voltage.toPlainString(), resistance.toPlainString(), reactance.toPlainString(),
    )
    val reply = listOf(
        conditions,
        threePhaseYAnswerLines(context, solution).joinToString("\n") { "- $it" },
        context.getString(solution.verification.label) + "\n" + context.getString(R.string.three_phase_y_check_equations),
    ).joinToString("\n\n")
    withContext(NonCancellable) {
        val file = image?.let { ChatAttachmentImagePreparer.prepare(context, listOf(Uri.parse(it)), persistent = true).single() }
        try {
            viewModel.insertCompletedTurn(chatId, prompt.ifBlank { conditions }, reply, file?.let { Uri.fromFile(it).toString() })
        } catch (failure: Exception) {
            withContext(Dispatchers.IO) { file?.delete() }
            throw failure
        }
    }
}
