package io.github.ninbyo02.lami.assistant

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.util.Log
import io.github.ninbyo02.lami.tts.LamiPcmContract
import io.github.ninbyo02.lami.tts.playVoicePcm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** The selected local voice can prepare a reply without occupying the chat playback queue. */
internal suspend fun prepareWakeAcknowledgement(prepare: suspend () -> FloatArray?): FloatArray? = try {
    // Prepared replies are read from disk. Give an uncached selected voice a
    // bounded opportunity to synthesize its first reply.
    withTimeoutOrNull(5_000L) { prepare() }
} catch (cancelled: CancellationException) {
    currentCoroutineContext().ensureActive()
    null
} catch (failure: Exception) {
    Log.w("LamiWakeWord", "wake_reply_prepare_failed type=${failure.javaClass.simpleName}")
    null
} catch (failure: LinkageError) {
    Log.w("LamiWakeWord", "wake_reply_prepare_failed type=${failure.javaClass.simpleName}")
    null
}

/** Returns only after the spoken reply has drained, so the microphone cannot transcribe the cue. */
internal suspend fun playWakeAcknowledgement(context: Context, headset: Boolean, prepared: FloatArray?) {
    val audio = context.getSystemService(AudioManager::class.java)
    if (audio == null) {
        prepared?.fill(0f)
        return
    }
    if (prepared == null) {
        if (audio.ringerMode == AudioManager.RINGER_MODE_NORMAL) playListeningTone()
        return
    }

    val played = try {
        val samples = prepared
        val chunks = Channel<FloatArray>(1)
        try {
            LamiPcmContract.validate(samples)
            chunks.trySend(samples).getOrThrow()
            chunks.close()
            val started = CompletableDeferred<Long>()
            playVoicePcm(
                chunks,
                started,
                if (headset) audio.communicationDevice else null,
                onTrackReady = {}, onTrackDrained = {},
                communicationUsage = headset,
            )
            check(started.isCompleted && !started.isCancelled) { "wake acknowledgement was not played" }
            Log.i("LamiWakeWord", "wake_reply_played source=selected")
        } finally {
            chunks.cancel()
            samples.fill(0f)
        }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.w("LamiWakeWord", "wake_reply_playback_failed type=${failure.javaClass.simpleName}")
        false
    } catch (failure: LinkageError) {
        Log.w("LamiWakeWord", "wake_reply_playback_failed type=${failure.javaClass.simpleName}")
        false
    }
    if (!played && audio.ringerMode == AudioManager.RINGER_MODE_NORMAL) playListeningTone()
}

private suspend fun playListeningTone() {
    val tone = runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 65) }.getOrNull() ?: return
    try {
        if (runCatching { tone.startTone(ToneGenerator.TONE_PROP_BEEP, 100) }.getOrDefault(false)) delay(120)
    } finally {
        tone.release()
    }
}
