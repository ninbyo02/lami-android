package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal fun LiveConversationCameraControls(config: ChatLiveConversationConfig) {
    val camera = config.camera ?: return
    fun change(enabled: Boolean) { camera.request(enabled); config.onCameraChanged(enabled) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(when {
            !camera.enabled -> "カメラ OFF・音声のみ"
            camera.error != null -> "カメラを利用できません"
            camera.ready -> "カメラ ON"
            else -> "カメラ準備中"
        }, modifier = Modifier.weight(1f).testTag("live-camera-state"), style = MaterialTheme.typography.labelLarge)
        TextButton(onClick = { change(!camera.enabled) }, enabled = camera.enabled || config.cameraAvailable,
            modifier = Modifier.testTag("live-camera-toggle")) { Text(if (camera.enabled) "オフにする" else "オンにする") }
    }
    camera.notice?.let { Text(it, style = MaterialTheme.typography.labelSmall, modifier = Modifier.testTag("live-camera-notice")) }
    if (!camera.enabled && !config.cameraAvailable) Text("カメラ入力は画像対応モデルで使えます。", style = MaterialTheme.typography.labelSmall)
    if (camera.enabled && camera.error != null) TextButton(onClick = { change(false) },
        modifier = Modifier.testTag("live-camera-continue-audio")) { Text("音声のみで続ける") }
    LaunchedEffect(config.cameraAvailable) {
        if (!config.cameraAvailable && camera.enabled) {
            change(false)
            camera.reject("このモデルではカメラを使えないため、音声のみで続けます。")
        }
    }
    val message = camera.notice
    val speech = camera.noticeSpeech
    val owner = camera.epoch
    val revision = camera.noticeSpeechRevision
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsState()
    val resumed = state.isAtLeast(Lifecycle.State.RESUMED)
    // The coroutine owns this clip. OFF cancels an old ON notice, including synthesis
    // that has not produced PCM yet, without stopping or queuing behind an explanation.
    LaunchedEffect(camera, message, speech, revision, owner, resumed, config.enabled, config.busy, config.speaking, config.backchannelVoice) {
        // Consume unavailable/busy notices too: an answer must never acquire a delayed
        // camera status at its end. Consumption belongs to the session, not this view.
        val voice = config.backchannelVoice
        if (!config.enabled || !resumed || config.busy || config.speaking || voice == null) {
            camera.discardNoticeSpeech(revision)
            return@LaunchedEffect
        }
        if (message != null && speech != null) playLiveCameraNotice(camera, message, owner, voice, revision)
    }
}
