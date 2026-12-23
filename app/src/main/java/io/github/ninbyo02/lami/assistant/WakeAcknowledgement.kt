package io.github.ninbyo02.lami.assistant

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.tts.LamiPcmContract
import io.github.ninbyo02.lami.tts.WAKE_REPLY_PHRASES
import io.github.ninbyo02.lami.tts.WakeReplyReferenceVoice
import io.github.ninbyo02.lami.tts.playVoicePcm
import io.github.ninbyo02.lami.tts.wakeReplyPlaybackGain
import io.github.ninbyo02.lami.util.DebugTraceFile
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "LamiWakeWord"
private const val REPLY_PREPARE_TIMEOUT_MS = 1_500L
private const val ROUTE_TIMEOUT_MS = 2_000L
private const val REPLY_PLAYBACK_TIMEOUT_MS = 6_000L

/** The selected local voice can prepare a reply without occupying the chat playback queue. */
internal suspend fun prepareWakeAcknowledgement(prepare: suspend () -> FloatArray?): FloatArray? = try {
    // The bundled LAMI voice is available immediately if a cold engine needs
    // longer than this to generate the selected speaker's first reply.
    withTimeoutOrNull(REPLY_PREPARE_TIMEOUT_MS) { prepare() }
} catch (cancelled: CancellationException) {
    currentCoroutineContext().ensureActive()
    null
} catch (failure: Exception) {
    Log.w(TAG, "wake_reply_prepare_failed type=${failure.javaClass.simpleName}")
    null
} catch (failure: LinkageError) {
    Log.w(TAG, "wake_reply_prepare_failed type=${failure.javaClass.simpleName}")
    null
}

/** Returns only after the spoken reply has drained, so the microphone cannot transcribe the cue. */
internal suspend fun playWakeAcknowledgement(
    context: Context,
    headset: Boolean,
    prepared: FloatArray?,
    expectedBluetoothInputType: Int? = null,
    mediaVolume: WakeReplyMediaVolume? = null,
): Boolean {
    val audio = context.getSystemService(AudioManager::class.java)
    if (audio == null) {
        prepared?.fill(0f)
        return false
    }
    val replyMediaVolume = mediaVolume ?: readWakeReplyMediaVolume(audio)
    // A silent TTS volume also silences the spoken confirmation. The haptic
    // confirmation has already been delivered by the wake detector.
    if (replyMediaVolume?.muted == true || replyMediaVolume?.level == 0) {
        prepared?.fill(0f)
        return false
    }

    val selectedGain = prepared?.let(::wakeReplyPlaybackGain)
    val samples = if (selectedGain != null) prepared else {
        WakeReplyReferenceVoice.read(context, WAKE_REPLY_PHRASES.first())
    }
    try {
        val gain = selectedGain ?: samples?.let(::wakeReplyPlaybackGain)
        if (samples != null && gain != null) {
            for (index in samples.indices) samples[index] *= gain
            val source = if (selectedGain != null) "selected" else "bundled"
            repeat(2) { attempt ->
                val outputType = try {
                    withTimeoutOrNull(REPLY_PLAYBACK_TIMEOUT_MS) {
                        playWakeReplyPcm(audio, samples, headset, expectedBluetoothInputType, replyMediaVolume)
                    } ?: error("Wake reply playback timed out")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    trace(context, "wake_reply_playback_failed attempt=${attempt + 1} type=${failure.javaClass.simpleName} reason=${failure.message}")
                    null
                } catch (failure: LinkageError) {
                    trace(context, "wake_reply_playback_failed attempt=${attempt + 1} type=${failure.javaClass.simpleName}")
                    null
                }
                if (outputType != null) {
                    trace(context, "wake_reply_played source=$source gain=$gain output_type=$outputType attempt=${attempt + 1}")
                    return true
                }
                if (attempt == 0) delay(100L)
            }
        }
        if (audio.ringerMode == AudioManager.RINGER_MODE_NORMAL &&
            (!headset || currentHeadsetOutput(audio, expectedBluetoothInputType) != null)) {
            playListeningTone(if (headset) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC)
        }
        return false
    } finally {
        prepared?.fill(0f)
        if (samples !== prepared) samples?.fill(0f)
    }
}

/** Establish the actual output with silence before submitting any speech frames. */
private suspend fun playWakeReplyPcm(
    audio: AudioManager,
    samples: FloatArray,
    headset: Boolean,
    expectedBluetoothInputType: Int?,
    mediaVolume: WakeReplyMediaVolume?,
): Int = coroutineScope {
    val output = if (headset) awaitHeadsetOutput(audio, expectedBluetoothInputType) else null
    val silence = FloatArray(LamiPcmContract.SAMPLE_RATE / 20)
    val chunks = Channel<FloatArray>(1)
    val trackReady = CompletableDeferred<AudioTrack>()
    val started = CompletableDeferred<Long>()
    val confirmedOutput = AtomicReference<AudioDeviceInfo?>()
    var replyVolume: Closeable? = null

    fun routedOutput(track: AudioTrack): AudioDeviceInfo? = track.routedDevice?.takeIf {
        output == null || (it.id == output.id && audio.communicationDevice?.id == output.id)
    }
    fun checkRoute(track: AudioTrack) {
        confirmedOutput.get()?.let {
            check(routedOutput(track)?.id == it.id) { "Wake reply output route changed" }
        }
    }

    chunks.trySend(silence).getOrThrow()
    val playback = async(Dispatchers.IO) {
        playVoicePcm(chunks, started, output,
            onTrackReady = { trackReady.complete(it) },
            onTrackDrained = ::checkRoute,
            communicationUsage = headset,
            onTrackProgress = ::checkRoute,
        )
    }
    try {
        val track = trackReady.await()
        started.await()
        val readiness = WakeReplyRouteReadiness()
        val verified = withTimeoutOrNull(ROUTE_TIMEOUT_MS) {
            var ready: AudioDeviceInfo? = null
            while (ready == null) {
                val routed = routedOutput(track)
                if (readiness.observe(routed?.id, routed?.isBluetoothOutput == true,
                        track.playbackHeadPosition.toUInt().toLong(), SystemClock.elapsedRealtime())) {
                    ready = routed
                } else {
                    // Keep the mixer active while SCO/A2DP settles. The bounded
                    // handoff limits the silence queued ahead of the actual reply.
                    chunks.trySend(silence)
                    delay(20L)
                }
            }
            ready
        } ?: error("Wake reply output route did not stabilize")
        confirmedOutput.set(verified)
        checkRoute(track)
        replyVolume = acquireWakeReplyScoVolume(audio, verified, mediaVolume)
        if (replyVolume != null) {
            // Allow the headset to apply the HFP gain change before speech.
            chunks.send(FloatArray(LamiPcmContract.SAMPLE_RATE / 5))
        }
        chunks.send(samples)
        // Bluetooth may still have audible samples in its transport after the
        // mixer head reaches the end of the phrase. Drain a silent tail as well.
        if (verified.isBluetoothOutput) chunks.send(FloatArray(LamiPcmContract.SAMPLE_RATE * 150 / 1_000))
        chunks.close()
        playback.await()
        verified.type
    } finally {
        chunks.cancel()
        withContext(NonCancellable) {
            try {
                playback.cancelAndJoin()
            } finally {
                replyVolume?.close()
            }
        }
    }
}

/** A stale communication-device selection can disappear again during SCO handoff. */
internal class WakeReplyRouteReadiness {
    private var previousRoute: Int? = null
    private var stableSinceMs = 0L
    private var stableSinceFrame = 0L
    private var previousFrame = 0L

    fun observe(routeId: Int?, bluetooth: Boolean, playedFrames: Long, nowMs: Long): Boolean {
        if (routeId == null || playedFrames <= 0L) {
            previousRoute = null
            return false
        }
        if (routeId != previousRoute || playedFrames < previousFrame) {
            previousRoute = routeId
            stableSinceMs = nowMs
            stableSinceFrame = playedFrames
        }
        previousFrame = playedFrames
        val stableMs = if (bluetooth) 450L else 60L
        return nowMs - stableSinceMs >= stableMs &&
            playedFrames - stableSinceFrame >= LamiPcmContract.SAMPLE_RATE * stableMs / 1_000
    }
}

private suspend fun awaitHeadsetOutput(audio: AudioManager, expectedBluetoothInputType: Int?): AudioDeviceInfo =
    withTimeoutOrNull(ROUTE_TIMEOUT_MS) {
        var output = currentHeadsetOutput(audio, expectedBluetoothInputType)
        while (output == null) {
            delay(20L)
            output = currentHeadsetOutput(audio, expectedBluetoothInputType)
        }
        output
    } ?: error("Wake reply headset output unavailable")

private fun currentHeadsetOutput(audio: AudioManager, expectedBluetoothInputType: Int?): AudioDeviceInfo? =
    audio.communicationDevice?.takeIf {
        if (expectedBluetoothInputType != null) it.type == expectedBluetoothInputType
        else it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
    }

private val AudioDeviceInfo.isBluetoothOutput: Boolean
    get() = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
        type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
        type == AudioDeviceInfo.TYPE_BLE_BROADCAST

private fun trace(context: Context, message: String) {
    Log.i(TAG, message)
    DebugTraceFile.append(context, "${System.currentTimeMillis()} [$TAG] $message")
}

private suspend fun playListeningTone(stream: Int) {
    val tone = runCatching { ToneGenerator(stream, 65) }.getOrNull() ?: return
    try {
        if (runCatching { tone.startTone(ToneGenerator.TONE_PROP_BEEP, 100) }.getOrDefault(false)) delay(120)
    } finally {
        tone.release()
    }
}
