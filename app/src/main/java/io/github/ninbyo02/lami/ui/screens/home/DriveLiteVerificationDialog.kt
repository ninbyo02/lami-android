package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.drive.DriveLiteComparison
import io.github.ninbyo02.lami.drive.DriveLiteFailure
import io.github.ninbyo02.lami.drive.DriveLiteOperator
import io.github.ninbyo02.lami.drive.DriveLiteRequest
import io.github.ninbyo02.lami.drive.DriveLiteResult
import io.github.ninbyo02.lami.drive.DriveLiteUnit
import io.github.ninbyo02.lami.drive.DriveLiteVerifier

private enum class VerificationKind(val label: Int, val tag: String) {
    ARITHMETIC(R.string.drive_lite_arithmetic, "drive_lite_kind_arithmetic"),
    CONVERSION(R.string.drive_lite_conversion, "drive_lite_kind_conversion"),
    THRESHOLD(R.string.drive_lite_threshold, "drive_lite_kind_threshold"),
}

@Composable
internal fun DriveLiteVerificationDialog(onDismiss: () -> Unit) {
    var kind by rememberSaveable { mutableStateOf(VerificationKind.ARITHMETIC) }
    var left by rememberSaveable { mutableStateOf("") }
    var right by rememberSaveable { mutableStateOf("") }
    var claimed by rememberSaveable { mutableStateOf("") }
    var operator by rememberSaveable { mutableStateOf(DriveLiteOperator.ADD) }
    var value by rememberSaveable { mutableStateOf("") }
    var from by rememberSaveable { mutableStateOf(DriveLiteUnit.CENTIMETER) }
    var to by rememberSaveable { mutableStateOf(DriveLiteUnit.METER) }
    var limit by rememberSaveable { mutableStateOf("") }
    var comparison by rememberSaveable { mutableStateOf(DriveLiteComparison.LESS_THAN) }
    var claimedPredicate by rememberSaveable { mutableStateOf(true) }
    var check by remember { mutableStateOf<Pair<DriveLiteRequest, DriveLiteResult>?>(null) }

    val request = when (kind) {
        VerificationKind.ARITHMETIC -> DriveLiteRequest.Arithmetic(left, operator, right, claimed)
        VerificationKind.CONVERSION -> DriveLiteRequest.Conversion(value, from, to, claimed)
        VerificationKind.THRESHOLD -> DriveLiteRequest.Threshold(value, comparison, limit, claimedPredicate)
    }
    val result = check?.takeIf { it.first == request }?.second
    val trueLabel = stringResource(R.string.drive_lite_true)
    val falseLabel = stringResource(R.string.drive_lite_false)
    val focusManager = LocalFocusManager.current

    AlertDialog(
        modifier = Modifier.testTag("drive_lite_dialog"),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.drive_lite_open)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.drive_lite_hint))
                VerificationMenu(
                    label = stringResource(R.string.drive_lite_kind),
                    selected = kind,
                    options = VerificationKind.entries,
                    labelFor = { stringResource(it.label) },
                    onSelect = { kind = it },
                    tag = "drive_lite_kind",
                    tagFor = { it.tag },
                )
                when (kind) {
                    VerificationKind.ARITHMETIC -> {
                        NumberField(left, { left = it }, R.string.drive_lite_left, "drive_lite_left")
                        VerificationMenu(
                            stringResource(R.string.drive_lite_operator), operator, DriveLiteOperator.entries,
                            { it.displaySymbol }, { operator = it }, "drive_lite_operator",
                        )
                        NumberField(right, { right = it }, R.string.drive_lite_right, "drive_lite_right")
                    }
                    VerificationKind.CONVERSION -> {
                        NumberField(value, { value = it }, R.string.drive_lite_value, "drive_lite_value")
                        VerificationMenu(
                            stringResource(R.string.drive_lite_from), from, DriveLiteUnit.entries,
                            { it.displaySymbol }, { from = it }, "drive_lite_from",
                        )
                        VerificationMenu(
                            stringResource(R.string.drive_lite_to), to, DriveLiteUnit.entries,
                            { it.displaySymbol }, { to = it }, "drive_lite_to",
                        )
                    }
                    VerificationKind.THRESHOLD -> {
                        NumberField(value, { value = it }, R.string.drive_lite_value, "drive_lite_value")
                        VerificationMenu(
                            stringResource(R.string.drive_lite_comparison), comparison, DriveLiteComparison.entries,
                            { it.displaySymbol }, { comparison = it }, "drive_lite_comparison",
                        )
                        NumberField(limit, { limit = it }, R.string.drive_lite_limit, "drive_lite_limit")
                        VerificationMenu(
                            stringResource(R.string.drive_lite_claimed), claimedPredicate, listOf(true, false),
                            { if (it) trueLabel else falseLabel }, { claimedPredicate = it }, "drive_lite_predicate",
                        )
                    }
                }
                if (kind != VerificationKind.THRESHOLD) {
                    NumberField(claimed, { claimed = it }, R.string.drive_lite_claimed, "drive_lite_claimed")
                }
                if (result != null) VerificationResult(result, trueLabel, falseLabel)
            }
        },
        confirmButton = {
            Button(
                modifier = Modifier.testTag("drive_lite_verify"),
                onClick = {
                    focusManager.clearFocus()
                    check = request to DriveLiteVerifier.verify(request)
                },
            ) {
                Text(stringResource(R.string.drive_lite_verify))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.drive_lite_close)) } },
    )
}

@Composable
private fun NumberField(value: String, onValueChange: (String) -> Unit, label: Int, tag: String) {
    OutlinedTextField(
        value = value,
        // Keep one excess character so an oversized paste remains invalid.
        onValueChange = { onValueChange(it.take(DriveLiteVerifier.MAX_LITERAL_LENGTH + 1)) },
        modifier = Modifier.fillMaxWidth().testTag(tag),
        label = { Text(stringResource(label)) },
        singleLine = true,
    )
}

@Composable
private fun <T> VerificationMenu(
    label: String,
    selected: T,
    options: List<T>,
    labelFor: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    tag: String,
    tagFor: (T) -> String = { "${tag}_$it" },
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            modifier = Modifier.fillMaxWidth().testTag(tag),
            onClick = { expanded = true },
        ) {
            Text(stringResource(R.string.drive_lite_selection, label, labelFor(selected)))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    modifier = Modifier.testTag(tagFor(option)),
                    text = { Text(labelFor(option)) },
                    onClick = {
                        expanded = false
                        onSelect(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun VerificationResult(result: DriveLiteResult, trueLabel: String, falseLabel: String) {
    val status = when (result) {
        is DriveLiteResult.Verified -> R.string.drive_lite_verified
        is DriveLiteResult.Corrected -> R.string.drive_lite_corrected
        is DriveLiteResult.CouldNotVerify -> R.string.drive_lite_could_not_verify
    }
    Text(
        stringResource(status),
        modifier = Modifier.testTag("drive_lite_status"),
        style = MaterialTheme.typography.titleMedium,
    )
    val expected = when (result) {
        is DriveLiteResult.Verified -> result.expected
        is DriveLiteResult.Corrected -> result.expected
        is DriveLiteResult.CouldNotVerify -> {
            val reason = when (result.reason) {
                DriveLiteFailure.INVALID_NUMBER -> R.string.drive_lite_invalid_number
                DriveLiteFailure.DIVISION_BY_ZERO -> R.string.drive_lite_division_by_zero
                DriveLiteFailure.INCOMPATIBLE_UNITS -> R.string.drive_lite_incompatible_units
            }
            Text(stringResource(reason))
            return
        }
    }
    val shownValue = when (expected) {
        "true" -> trueLabel
        "false" -> falseLabel
        else -> expected
    }
    Text(
        stringResource(R.string.drive_lite_expected, shownValue),
        modifier = Modifier.testTag("drive_lite_expected"),
    )
}

private val DriveLiteOperator.displaySymbol: String
    get() = when (this) {
        DriveLiteOperator.ADD -> "+"
        DriveLiteOperator.SUBTRACT -> "−"
        DriveLiteOperator.MULTIPLY -> "×"
        DriveLiteOperator.DIVIDE -> "÷"
    }

private val DriveLiteComparison.displaySymbol: String
    get() = when (this) {
        DriveLiteComparison.LESS_THAN -> "<"
        DriveLiteComparison.LESS_OR_EQUAL -> "≤"
        DriveLiteComparison.EQUAL -> "="
        DriveLiteComparison.GREATER_OR_EQUAL -> "≥"
        DriveLiteComparison.GREATER_THAN -> ">"
    }

private val DriveLiteUnit.displaySymbol: String
    get() = when (this) {
        DriveLiteUnit.MILLIMETER -> "mm"
        DriveLiteUnit.CENTIMETER -> "cm"
        DriveLiteUnit.METER -> "m"
        DriveLiteUnit.KILOMETER -> "km"
        DriveLiteUnit.MILLIGRAM -> "mg"
        DriveLiteUnit.GRAM -> "g"
        DriveLiteUnit.KILOGRAM -> "kg"
        DriveLiteUnit.MILLISECOND -> "ms"
        DriveLiteUnit.SECOND -> "s"
        DriveLiteUnit.MINUTE -> "min"
        DriveLiteUnit.HOUR -> "h"
    }
