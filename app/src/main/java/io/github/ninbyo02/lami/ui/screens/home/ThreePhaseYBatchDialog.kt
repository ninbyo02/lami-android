package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.drive.Ozaki2HtpSession
import io.github.ninbyo02.lami.drive.THREE_PHASE_BATCH_MAX_CASES
import io.github.ninbyo02.lami.drive.THREE_PHASE_BATCH_MAX_LENGTH
import io.github.ninbyo02.lami.drive.THREE_PHASE_MAX_FIELD_LENGTH
import io.github.ninbyo02.lami.drive.ThreePhaseYAnswer
import io.github.ninbyo02.lami.drive.ThreePhaseYBatchBackend
import io.github.ninbyo02.lami.drive.ThreePhaseYBatchDraft
import io.github.ninbyo02.lami.drive.ThreePhaseYBatchResult
import io.github.ninbyo02.lami.drive.ThreePhaseYVerification
import io.github.ninbyo02.lami.drive.parseThreePhaseYBatch
import io.github.ninbyo02.lami.drive.verifyThreePhaseYBatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ThreePhaseYBatchDialog(onDismiss: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val canUseNpu = remember(app) { Ozaki2HtpSession.isAvailable(app) }
    var resistance by rememberSaveable { mutableStateOf("") }
    var reactance by rememberSaveable { mutableStateOf("") }
    var cases by rememberSaveable { mutableStateOf("") }
    var tryNpu by rememberSaveable { mutableStateOf(false) }
    var invalid by remember { mutableStateOf<ThreePhaseYBatchDraft?>(null) }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ThreePhaseYBatchResult?>(null) }
    var durationMs by remember { mutableStateOf(0L) }

    AlertDialog(
        modifier = Modifier.testTag("three_phase_y_batch_dialog"),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.three_phase_y_batch_title)) },
        text = {
            val completed = result
            if (completed == null) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.three_phase_y_batch_hint, THREE_PHASE_BATCH_MAX_CASES))
                    OutlinedTextField(
                        value = resistance,
                        onValueChange = { resistance = it.take(THREE_PHASE_MAX_FIELD_LENGTH + 1); invalid = null },
                        modifier = Modifier.fillMaxWidth().testTag("three_phase_y_batch_resistance"),
                        label = { Text(stringResource(R.string.three_phase_y_resistance)) },
                        enabled = !running,
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = reactance,
                        onValueChange = { reactance = it.take(THREE_PHASE_MAX_FIELD_LENGTH + 1); invalid = null },
                        modifier = Modifier.fillMaxWidth().testTag("three_phase_y_batch_reactance"),
                        label = { Text(stringResource(R.string.three_phase_y_reactance)) },
                        enabled = !running,
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = cases,
                        onValueChange = { cases = it.take(THREE_PHASE_BATCH_MAX_LENGTH + 1); invalid = null },
                        modifier = Modifier.fillMaxWidth().testTag("three_phase_y_batch_cases"),
                        label = { Text(stringResource(R.string.three_phase_y_batch_cases)) },
                        placeholder = { Text("200\n400 230.94 23.09 12800") },
                        enabled = !running,
                        minLines = 3,
                        maxLines = 6,
                    )
                    if (canUseNpu) {
                        Row(
                            Modifier.fillMaxWidth().toggleable(tryNpu, enabled = !running, role = Role.Checkbox) { tryNpu = it },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Checkbox(tryNpu, onCheckedChange = null, enabled = !running)
                            Text(stringResource(R.string.three_phase_y_batch_try_npu))
                        }
                    }
                    val issue = when (val draft = invalid) {
                        ThreePhaseYBatchDraft.InvalidLoad -> stringResource(R.string.three_phase_y_batch_invalid_load)
                        ThreePhaseYBatchDraft.Empty -> stringResource(R.string.three_phase_y_batch_empty)
                        ThreePhaseYBatchDraft.TooLarge -> stringResource(R.string.three_phase_y_batch_too_large, THREE_PHASE_BATCH_MAX_CASES)
                        is ThreePhaseYBatchDraft.InvalidLine -> stringResource(R.string.three_phase_y_batch_invalid_line, draft.number)
                        else -> null
                    }
                    if (issue != null) Text(issue, color = MaterialTheme.colorScheme.error)
                    if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            } else {
                ThreePhaseYBatchResults(completed, durationMs)
            }
        },
        confirmButton = {
            if (result != null) {
                TextButton(onClick = { result = null }) { Text(stringResource(R.string.three_phase_y_batch_edit)) }
            } else {
                Button(
                    enabled = !running,
                    modifier = Modifier.testTag("three_phase_y_batch_verify"),
                    onClick = {
                        if (running) return@Button
                        val draft = parseThreePhaseYBatch(resistance, reactance, cases)
                        if (draft !is ThreePhaseYBatchDraft.Ready) {
                            invalid = draft
                            return@Button
                        }
                        focus.clearFocus()
                        val npuRequested = canUseNpu && tryNpu
                        running = true
                        scope.launch {
                            val started = SystemClock.elapsedRealtime()
                            try {
                                result = withContext(Dispatchers.Default) {
                                    val session = if (npuRequested) Ozaki2HtpSession.open(app) else null
                                    session.use { verifyThreePhaseYBatch(draft.input, npuRequested, it) }
                                }
                                durationMs = SystemClock.elapsedRealtime() - started
                            } finally {
                                running = false
                            }
                        }
                    },
                ) {
                    Text(stringResource(if (running) R.string.three_phase_y_batch_running else R.string.drive_lite_verify))
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.drive_lite_close)) } },
    )
}

@Composable
private fun ThreePhaseYBatchResults(result: ThreePhaseYBatchResult, durationMs: Long) {
    val backend = when (result.backend) {
        ThreePhaseYBatchBackend.CPU -> R.string.three_phase_y_batch_cpu
        ThreePhaseYBatchBackend.NPU -> R.string.three_phase_y_batch_npu
        ThreePhaseYBatchBackend.CPU_FALLBACK -> R.string.three_phase_y_batch_fallback
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(backend, durationMs), modifier = Modifier.testTag("three_phase_y_batch_backend"))
        Text(stringResource(
            R.string.three_phase_y_batch_count,
            result.rows.count { it.verification == ThreePhaseYVerification.VERIFIED },
            result.rows.size,
        ), style = MaterialTheme.typography.titleSmall)
        LazyColumn(Modifier.heightIn(max = 320.dp).testTag("three_phase_y_batch_results"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(result.rows, key = { it.input.line }) { row ->
                Column(Modifier.fillMaxWidth().testTag("three_phase_y_batch_row_${row.input.line}")) {
                    val status = when (row.verification) {
                        ThreePhaseYVerification.VERIFIED -> R.string.drive_lite_verified
                        ThreePhaseYVerification.MISMATCH -> R.string.three_phase_y_batch_mismatch
                        ThreePhaseYVerification.UNAVAILABLE -> R.string.drive_lite_could_not_verify
                    }
                    Text(
                        stringResource(R.string.three_phase_y_batch_row, row.input.line, row.input.voltage.toPlainString(), stringResource(status)),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (row.verification == ThreePhaseYVerification.MISMATCH && row.input.claim != null) {
                        Text(stringResource(R.string.three_phase_y_batch_entered, batchAnswer(row.input.claim)))
                    }
                    Text(batchAnswer(row.expected))
                    HorizontalDivider(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun batchAnswer(value: ThreePhaseYAnswer): String = stringResource(
    R.string.three_phase_y_batch_answer,
    value.phaseVoltage.toPlainString(), value.lineCurrent.toPlainString(), value.activePower.stripTrailingZeros().toPlainString(),
)
