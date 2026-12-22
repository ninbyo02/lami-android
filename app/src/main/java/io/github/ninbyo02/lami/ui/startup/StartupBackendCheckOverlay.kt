package io.github.ninbyo02.lami.ui.startup

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.ninbyo02.lami.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

private const val STARTUP_CHECK_TIMEOUT_MS = 1_500L
private const val RESOLVED_DISPLAY_MS = 450L
private const val STEP_PACING_MS = 90L
private val LamiPurple80 = Color(0xFFD0BCFF)
private val LamiDark = Color(0xFF141218)

internal suspend fun runStartupBackendChecks(
    timeoutMillis: Long,
    resolvedDisplayMillis: Long,
    loadPlan: suspend () -> StartupCheckPlan,
    onSequenceChanged: (StartupBackendCheckSequence) -> Unit,
    onFinished: () -> Unit,
    stepPacingMillis: Long = STEP_PACING_MS,
) {
    val plan = try {
        withTimeoutOrNull(timeoutMillis) { loadPlan() }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }
    if (plan != null) {
        var sequence = StartupBackendCheckSequence(
            title = plan.title,
            items = plan.rows.map { (backend, _) -> StartupBackendCheckItem(backend) },
        )
        onSequenceChanged(sequence)
        delay(stepPacingMillis)
        plan.rows.forEachIndexed { index, (backend, available) ->
            sequence = sequence.copy(visibleCount = index + 1)
            onSequenceChanged(sequence)
            delay(stepPacingMillis)
            sequence = sequence.resolve(backend, available)
            onSequenceChanged(sequence)
        }
        delay(resolvedDisplayMillis)
    }
    onFinished()
}

@Composable
internal fun StartupBackendSplash(
    loadPlan: suspend () -> StartupCheckPlan,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var sequence by remember { mutableStateOf(StartupBackendCheckSequence()) }
    val currentLoadPlan by rememberUpdatedState(loadPlan)
    val currentOnFinished by rememberUpdatedState(onFinished)
    LaunchedEffect(Unit) {
        runStartupBackendChecks(
            timeoutMillis = STARTUP_CHECK_TIMEOUT_MS,
            resolvedDisplayMillis = RESOLVED_DISPLAY_MS,
            loadPlan = { currentLoadPlan() },
            onSequenceChanged = { sequence = it },
            onFinished = { currentOnFinished() },
        )
    }
    StartupSplashFrame(modifier) {
        val title = sequence.title
        if (title == null) {
            StartupProgressIndicator()
        } else {
            Column(
                modifier = Modifier.widthIn(max = 176.dp).fillMaxWidth().padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = title,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                )
                sequence.items.forEachIndexed { index, item ->
                    AnimatedVisibility(
                        visible = index < sequence.visibleCount,
                        enter = fadeIn() + slideInHorizontally(initialOffsetX = { -it / 3 }),
                    ) {
                        BackendStatusRow(item)
                    }
                }
            }
        }
    }
}

@Composable
internal fun StartupPreparationSplash(failed: Boolean, onRetry: () -> Unit) {
    StartupSplashFrame(Modifier.testTag(if (failed) "startup-failed" else "startup-preparing")) {
        if (failed) {
            Text(
                text = stringResource(R.string.startup_initialization_failed),
                modifier = Modifier.padding(horizontal = 24.dp),
                color = Color.White,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onRetry, modifier = Modifier.testTag("startup-retry")) {
                Text(stringResource(R.string.startup_retry))
            }
        } else {
            StartupProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.startup_preparing), color = Color.White)
        }
    }
}

@Composable
private fun StartupSplashFrame(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Box(modifier.fillMaxSize().background(LamiDark)) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "LAMI",
                color = LamiPurple80,
                fontSize = 42.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 5.sp,
            )
            Spacer(Modifier.height(40.dp))
            content()
        }
    }
}

@Composable
private fun BackendStatusRow(item: StartupBackendCheckItem) {
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            stateDescription = item.status.accessibilityLabel
        },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            item.backend.name,
            color = Color.White.copy(alpha = 0.9f),
            style = MaterialTheme.typography.bodyMedium,
        )
        when (item.status) {
            StartupBackendStatus.CHECKING -> StartupProgressIndicator()
            StartupBackendStatus.AVAILABLE -> Text("✓", color = Color(0xFF81C784), fontSize = 16.sp)
            StartupBackendStatus.UNAVAILABLE -> Text("—", color = Color.White.copy(alpha = 0.45f), fontSize = 16.sp)
        }
    }
}

@Composable
private fun StartupProgressIndicator() {
    CircularProgressIndicator(
        modifier = Modifier.size(14.dp),
        color = LamiPurple80,
        strokeWidth = 1.5.dp,
    )
}
