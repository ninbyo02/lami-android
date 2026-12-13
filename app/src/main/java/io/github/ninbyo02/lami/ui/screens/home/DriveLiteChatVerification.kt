package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.drive.DriveLiteChatCheck
import io.github.ninbyo02.lami.drive.DriveLiteExpressionRequest
import io.github.ninbyo02.lami.drive.DriveLiteRequest
import io.github.ninbyo02.lami.drive.DriveLiteResult

@Composable
internal fun DriveLiteChatVerification(checks: List<DriveLiteChatCheck>) {
    Column(
        modifier = Modifier.padding(top = 8.dp).testTag("drive_lite_chat_verification"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((request, result) in checks) {
            val text = when (result) {
                is DriveLiteResult.Verified -> stringResource(
                    R.string.drive_lite_chat_verified, verificationEquation(request, result.expected, result.approximate),
                )
                is DriveLiteResult.Corrected -> stringResource(
                    R.string.drive_lite_chat_corrected, verificationEquation(request, result.expected, result.approximate),
                )
                is DriveLiteResult.CouldNotVerify ->
                    stringResource(R.string.drive_lite_chat_unavailable, stringResource(result.reason.messageResource))
            }
            Text(
                text = text,
                modifier = Modifier.testTag("drive_lite_chat_status"),
                style = MaterialTheme.typography.bodySmall,
                color = if (result is DriveLiteResult.Corrected) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun verificationEquation(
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
        val truth = stringResource(if (expected == "true") R.string.drive_lite_true else R.string.drive_lite_false)
        stringResource(R.string.drive_lite_chat_predicate, comparison, truth)
    }
}
