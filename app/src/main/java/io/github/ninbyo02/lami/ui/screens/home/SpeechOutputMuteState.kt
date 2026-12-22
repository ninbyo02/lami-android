package io.github.ninbyo02.lami.ui.screens.home

import android.media.AudioManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.ninbyo02.lami.tts.ANDROID_VOICE_MODEL_ID
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.LiveVoicePlaybackState
import io.github.ninbyo02.lami.tts.SpeechOutputSilence
import io.github.ninbyo02.lami.tts.readSpeechOutputSilence
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Android has no public general-purpose stream-mute/volume listener for apps.
 * Check the actual streams only while the opt-in avatar feature is visible. */
@Composable
internal fun rememberSpeechOutputMuteState(
    enabled: Boolean,
    voiceModelId: String?,
    playback: StateFlow<LiveVoicePlaybackState>,
): SpeechOutputSilence {
    val context = LocalContext.current.applicationContext
    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val androidSelected by rememberUpdatedState(voiceModelId == null || voiceModelId == ANDROID_VOICE_MODEL_ID)
    val silence by produceState(SpeechOutputSilence(), enabled, audio, lifecycle, playback) {
        if (!enabled || audio == null) {
            value = SpeechOutputSilence()
            return@produceState
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                val androidVoice = when (playback.value.output) {
                    LiveVoiceOutput.ANDROID_REPLY -> true
                    LiveVoiceOutput.PCM_REPLY -> false
                    else -> androidSelected
                }
                value = withContext(Dispatchers.IO) { readSpeechOutputSilence(audio, androidVoice) }
                delay(250L)
            }
        }
    }
    return silence
}
