package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.ui.model.InferenceDisplayRate
import io.github.ninbyo02.lami.ui.model.LiveInferenceProgress
import io.github.ninbyo02.lami.ui.util.buildLiveInferenceSummary
import io.github.ninbyo02.lami.viewmodels.RemoteInferenceProgress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun RemoteLiveInferenceIndicator(
    progressFlow: StateFlow<RemoteInferenceProgress?>,
    chatId: Int?,
) {
    val progress by progressFlow.collectAsState()
    val activeRequest = progress?.takeIf { it.chatId == chatId } ?: return
    key(activeRequest) {
        val streamingText by activeRequest.displayText.collectAsState()
        LiveInferenceIndicator(activeRequest.progress, streamingText)
    }
}

@Composable
internal fun LiveInferenceIndicator(progress: LiveInferenceProgress, streamingText: String?) {
    val latestText by rememberUpdatedState(streamingText)
    var elapsedMs by remember(progress) { mutableStateOf(progress.elapsedMs(SystemClock.elapsedRealtime())) }
    var firstVisibleMs by remember(progress) { mutableStateOf<Long?>(null) }
    var tokensPerSecond by remember(progress) { mutableStateOf<Double?>(null) }
    var charactersPerSecond by remember(progress) { mutableStateOf<Double?>(null) }
    val hasVisibleText = !streamingText.isNullOrBlank()
    LaunchedEffect(progress, hasVisibleText) {
        if (hasVisibleText && firstVisibleMs == null) {
            firstVisibleMs = progress.elapsedMs(SystemClock.elapsedRealtime())
        }
    }
    LaunchedEffect(progress) {
        val displayRate = InferenceDisplayRate()
        while (true) {
            val complete = progress.isComplete
            val nowMs = SystemClock.elapsedRealtime()
            elapsedMs = progress.elapsedMs(nowMs)
            charactersPerSecond = displayRate.sample(latestText, nowMs)
            tokensPerSecond = progress.backendTokensPerSecond
            if (complete) break
            delay(200)
        }
    }

    AssistantInferenceSummaryText(
        buildLiveInferenceSummary(
            LocalContext.current.resources,
            elapsedMs,
            firstVisibleMs,
            tokensPerSecond,
            charactersPerSecond,
        ),
    )
}

@Composable
internal fun AssistantInferenceSummaryText(summary: String, onClick: (() -> Unit)? = null) {
    Text(
        text = summary,
        modifier = Modifier.padding(start = 4.dp).testTag("assistantInferenceSummary").let { modifier ->
            if (onClick == null) modifier else modifier.clickable(onClick = onClick)
        },
        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
