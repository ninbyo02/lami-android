package io.github.ninbyo02.lami.ui.screens.home

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.drive.DriveLiteChatCheck
import io.github.ninbyo02.lami.drive.DriveLiteChatReview
import io.github.ninbyo02.lami.drive.DriveLiteExpressionRequest
import io.github.ninbyo02.lami.drive.DriveLiteFinalAnswerCheck
import io.github.ninbyo02.lami.drive.DriveLiteRequest
import io.github.ninbyo02.lami.drive.DriveLiteResult
import io.github.ninbyo02.lami.ui.text.LatexMathNote

internal const val MAX_DRIVE_LITE_STEP_DETAILS = 8

@Composable
internal fun DriveLiteChatVerification(
    review: DriveLiteChatReview,
    proseChecks: List<DriveLiteChatCheck>,
    displayedSteps: Int,
) {
    val resources = LocalContext.current.resources
    val notes = buildList {
        when (val final = review.finalAnswer) {
            is DriveLiteFinalAnswerCheck.Checked -> add(final.check.verificationNote(resources, finalAnswer = true))
            is DriveLiteFinalAnswerCheck.Unverified -> {
                val reason = when (final) {
                    DriveLiteFinalAnswerCheck.Unverified.QUESTION -> R.string.drive_lite_chat_question_unrecognized
                    DriveLiteFinalAnswerCheck.Unverified.ANSWER -> R.string.drive_lite_chat_answer_unrecognized
                    DriveLiteFinalAnswerCheck.Unverified.UNIT -> R.string.drive_lite_chat_answer_missing_unit
                }
                add(LatexMathNote(resources.getString(R.string.drive_lite_chat_final_unavailable, resources.getString(reason)), false))
            }
            null -> Unit
        }
        if (review.replyTooLong) add(LatexMathNote(resources.getString(R.string.drive_lite_chat_reply_too_long), false))
        if (review.hasUnparsedSteps) add(LatexMathNote(resources.getString(R.string.drive_lite_chat_unparsed_steps), false))
        if (displayedSteps < review.steps.size) {
            val verified = review.steps.count { it.result is DriveLiteResult.Verified }
            val corrected = review.steps.count { it.result is DriveLiteResult.Corrected }
            val unavailable = review.steps.size - verified - corrected
            add(LatexMathNote(
                resources.getString(R.string.drive_lite_chat_step_summary, verified, corrected, unavailable, displayedSteps),
                corrected > 0,
            ))
        }
        addAll(proseChecks.map { it.verificationNote(resources) })
    }
    if (notes.isNotEmpty()) DriveLiteVerificationNotes(notes)
}

@Composable
internal fun DriveLiteVerificationNotes(notes: List<LatexMathNote>) {
    Column(
        modifier = Modifier.padding(top = 8.dp).testTag("drive_lite_chat_verification"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (note in notes) {
            Text(
                text = note.text,
                modifier = Modifier.testTag("drive_lite_chat_status"),
                style = MaterialTheme.typography.bodySmall,
                color = if (note.correction) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

internal fun DriveLiteChatCheck.verificationNote(resources: Resources, finalAnswer: Boolean = false): LatexMathNote {
    val text = when (val result = result) {
        is DriveLiteResult.Verified -> resources.getString(
            if (finalAnswer) R.string.drive_lite_chat_final_verified else R.string.drive_lite_chat_verified,
            verificationEquation(resources, request, result.expected, result.approximate),
        )
        is DriveLiteResult.Corrected -> resources.getString(
            if (finalAnswer) R.string.drive_lite_chat_final_corrected else R.string.drive_lite_chat_corrected,
            verificationEquation(resources, request, result.expected, result.approximate),
        )
        is DriveLiteResult.CouldNotVerify -> resources.getString(
            if (finalAnswer) R.string.drive_lite_chat_final_unavailable else R.string.drive_lite_chat_unavailable,
            resources.getString(result.reason.messageResource),
        )
    }
    return LatexMathNote(text, result is DriveLiteResult.Corrected)
}

private fun verificationEquation(
    resources: Resources,
    request: DriveLiteRequest,
    expected: String,
    approximate: Boolean,
): String = when (request) {
    is DriveLiteRequest.Arithmetic -> "${request.left} ${request.operator.symbol} ${request.right} = $expected"
    is DriveLiteRequest.Conversion -> "${request.value} ${request.from.symbol} = $expected ${request.to.symbol}"
    is DriveLiteExpressionRequest -> {
        val relation = if (approximate) "≈" else "="
        "${request.source} $relation $expected"
    }
    is DriveLiteRequest.Threshold -> {
        val comparison = "${request.value} ${request.comparison.symbol} ${request.limit}"
        val truth = resources.getString(if (expected == "true") R.string.drive_lite_true else R.string.drive_lite_false)
        resources.getString(R.string.drive_lite_chat_predicate, comparison, truth)
    }
}
