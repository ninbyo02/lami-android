package io.github.ninbyo02.lami.ui.screens.home

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXRoute

internal fun liveConversationInferencePrompt(prompt: String): String =
    "$prompt\n\nまず質問への答えを、話し言葉の短い一文で伝えてください。" +
        "最初の一文は「。」で終え、必要な補足は次の文から続けてください。" +
        "見出しや箇条書き、文字の装飾は使わないでください。"

internal fun liveConversationPromptGuidanceEnabled(): Boolean =
    !BuildConfig.DEBUG || !Log.isLoggable("LamiLivePromptBaseline", Log.DEBUG)

@Composable
internal fun rememberLiveConversationVision(
    client: GenieXClient,
    route: GenieXRoute?,
    sessionId: Long?,
    prepareModel: Boolean,
): GenieXClient.ResidentVision? {
    val debugReuse = BuildConfig.DEBUG && Log.isLoggable("LamiLiveGenieXReuse", Log.DEBUG)
    if (sessionId == null || route?.compute != ComputeTarget.NPU || !route.model.imageInputSupported ||
        (!prepareModel && !debugReuse)
    ) return null

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var vision by remember(client, lifecycle, route, sessionId, prepareModel) {
        mutableStateOf<GenieXClient.ResidentVision?>(null)
    }
    DisposableEffect(client, lifecycle, route, sessionId, prepareModel) {
        fun acquire() {
            if (vision == null) vision = client.bindResidentVision(prewarmRoute = route.takeIf { prepareModel })
        }
        fun release() {
            vision?.close()
            vision = null
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> acquire()
                Lifecycle.Event.ON_PAUSE -> release()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) acquire()
        onDispose {
            lifecycle.removeObserver(observer)
            release()
        }
    }
    return vision
}
