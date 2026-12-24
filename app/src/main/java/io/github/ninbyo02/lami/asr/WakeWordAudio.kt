package io.github.ninbyo02.lami.asr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import io.github.ninbyo02.lami.assistant.WakeWordVerificationResult
import io.github.ninbyo02.lami.assistant.WakeReplyMediaVolume
import io.github.ninbyo02.lami.assistant.playWakeAcknowledgement
import io.github.ninbyo02.lami.assistant.prepareWakeAcknowledgement
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureEvent
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureObserver
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureInput
import io.github.ninbyo02.lami.asr.foundation.audio.AudioRecordFrameSource
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.vad.FinalizeReason
import io.github.ninbyo02.lami.asr.foundation.vad.VadEndpointConfig
import io.github.ninbyo02.lami.asr.foundation.vad.VadEndpointPolicy
import io.github.ninbyo02.lami.asr.foundation.vad.VadEndpointTerminal
import io.github.ninbyo02.lami.asr.foundation.vad.VadEngine
import io.github.ninbyo02.lami.asr.foundation.vad.VadEvent
import io.github.ninbyo02.lami.asr.foundation.wake.JapaneseWakeWord
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordAudioHistory
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordDetection
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordStandbySilence
import io.github.ninbyo02.lami.asr.platform.audio.AndroidAudioRecordInput
import io.github.ninbyo02.lami.asr.platform.audio.AndroidMicrophonePermissionGate
import io.github.ninbyo02.lami.asr.platform.audio.AudioInputSource
import io.github.ninbyo02.lami.asr.platform.sherpa.BundledReazonSpeech
import io.github.ninbyo02.lami.asr.platform.sherpa.JapaneseKeywordHit
import io.github.ninbyo02.lami.asr.platform.sherpa.JapaneseKeywordSpotter
import io.github.ninbyo02.lami.asr.platform.sherpa.SileroCommandVad
import io.github.ninbyo02.lami.asr.platform.sva.SvaArmResult
import io.github.ninbyo02.lami.asr.platform.sva.SvaCapture
import io.github.ninbyo02.lami.asr.platform.sva.SvaPcmInput
import io.github.ninbyo02.lami.asr.platform.sva.SvaQuietRetry
import io.github.ninbyo02.lami.asr.platform.sva.SvaShellConnection
import io.github.ninbyo02.lami.asr.platform.sva.SvaStandbyRecovery
import io.github.ninbyo02.lami.asr.platform.sva.SvaUnavailable
import io.github.ninbyo02.lami.asr.platform.sva.SvaWakeModel
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechResult
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun svaKeywordSearchSamples(keywordEndSamples: Int): Int {
    val batchSamples = 16_000 * 32 / 100
    val initialWindow = if (keywordEndSamples > 0) keywordEndSamples + 19_200 else 16_000 * 416 / 100
    val followUpWindow = initialWindow + 16_000 * 2
    // The complete capture is bounded to ten seconds. Keep room for the command tail.
    return ((followUpWindow + batchSamples - 1) / batchSamples).coerceAtMost(18) * batchSamples
}

/** Confirm the keyword window while recording the optional following command. */
internal class WakeWordListener(private val context: Context, private val phrase: JapaneseWakeWord) {
    suspend fun awaitDetection(
        onListening: () -> Unit,
        onConfirmed: suspend () -> Unit,
        headset: Boolean = false,
        expectedBluetoothInputType: Int? = null,
        retryWhenIdle: (() -> Boolean)? = null,
    ): WakeWordDetection? = withPreparedReazonSpeech(context, verification = true) { preparing ->
        JapaneseKeywordSpotter(context, phrase).use { spotter ->
            WakeWordStandby.microphone.withLock {
                // Retain microphone ownership across rejected candidates. The capture
                // worker buffers incoming frames while the independent ASR is running.
                WakeMicrophone(context,
                    sourceType = if (headset) AudioInputSource.VOICE_COMMUNICATION else AudioInputSource.MIC,
                    expectedBluetoothInputType = expectedBluetoothInputType).use { microphone ->
                    try {
                        var detection: WakeWordDetection? = null
                        while (detection == null) {
                            currentCoroutineContext().ensureActive()
                            detection = verifyCandidate(microphone, spotter, preparing, onListening, onConfirmed,
                                retryWhenIdle = retryWhenIdle)
                            if (detection == null) spotter.reset()
                        }
                        detection
                    } catch (_: WakeStandbyRetry) {
                        null
                    }
                }
            }
        }
    }

    /** The DSP only supplies a candidate and its captured history. Both existing OSS stages still run. */
    suspend fun awaitSvaDetection(
        model: SvaWakeModel,
        threshold: Int,
        reuseLoadedModel: Boolean,
        recovery: SvaStandbyRecovery,
        onListening: (SvaArmResult, Long?) -> Unit,
        onCaptureStarted: (SvaCapture) -> Unit,
        onConfirmed: suspend () -> Unit,
    ): WakeWordDetection = withPreparedReazonSpeech(context, verification = true) { preparing ->
        JapaneseKeywordSpotter(context, phrase).use { spotter ->
            // Warm both recognizers before arming the DSP so the first detection has
            // the same verifier available even if the application processor is asleep.
            val recognizer = preparing.await()
            withContext(Dispatchers.IO) {
                // Initialize the native decoder and hotword stream once before the
                // first DSP notification, while no microphone is needed.
                try {
                    recognizer.recognize(FloatArray(16_000), phrase.recognitionSpellings())
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: RuntimeException) {
                    // Warm-up is optional. A normal captured utterance can still be decoded.
                    currentCoroutineContext().ensureActive()
                }
            }
            WakeWordStandby.microphone.withLock {
                SvaShellConnection.use(context) { connection ->
                    var detection: WakeWordDetection? = null
                    var rejectedCaptureStart = 0L
                    var rejectedTrigger = 0L
                    try {
                        while (detection == null) {
                            currentCoroutineContext().ensureActive()
                            var captureStartedAt = 0L
                            var triggerElapsed = 0L
                            try {
                                connection.awaitCapture(model, threshold) { arm ->
                                    val now = SystemClock.elapsedRealtime()
                                    if (rejectedCaptureStart > 0L && recovery.shouldFallbackAfterRejection(rejectedCaptureStart, now)) {
                                        throw SvaUnavailable("Repeated DSP candidates could not be confirmed")
                                    }
                                    onListening(arm, rejectedTrigger.takeIf { it > 0L }?.let { (now - it).coerceAtLeast(0L) })
                                }.use { capture ->
                                    captureStartedAt = SystemClock.elapsedRealtime()
                                    triggerElapsed = capture.triggerElapsedMillis
                                    onCaptureStarted(capture)
                                    try {
                                        WakeMicrophone(context, input = SvaPcmInput(capture.pcm)).use { microphone ->
                                            // The vendor's keyword-end index includes the buffered audio.
                                            // Leave time for another call while the triggered microphone
                                            // is recording, including when the first DSP candidate was noise.
                                            val searchSamples = svaKeywordSearchSamples(capture.keywordEndSamples)
                                            detection = verifyCandidate(microphone, spotter, preparing, {}, onConfirmed,
                                                maxKeywordSamples = searchSamples)
                                        }
                                    } catch (_: WakeCaptureEnded) {
                                        // A genuine finite DSP capture can end without an OSS keyword hit.
                                        // A capture/transport failure, however, must restore CPU standby.
                                        connection.checkHealthy()
                                    }
                                }
                                if (detection == null) connection.checkHealthy()
                            } finally {
                                connection.finishCandidate(reuseLoadedModel && detection == null)
                            }
                            if (detection == null) {
                                connection.checkHealthy()
                                rejectedCaptureStart = captureStartedAt
                                rejectedTrigger = triggerElapsed
                                spotter.reset()
                            }
                        }
                        checkNotNull(detection)
                    } finally {
                        connection.stopRecognition()
                    }
                }
            }
        }
    }

    /** One explicit enrollment utterance, validated with the existing Japanese recognizer. */
    suspend fun recordSvaEnrollment(onListening: () -> Unit, onSpeech: () -> Unit): ShortArray =
        WakeWordStandby.withInteractiveMicrophone {
            withPreparedReazonSpeech(context, verification = true) { preparing ->
                val audio = WakeMicrophone(context).use { microphone ->
                    SileroCommandVad(context).use { vad ->
                        microphone.readUtterance(
                            vad,
                            VadEndpointConfig(minimumSpeechFrames = 6, postRollFrames = 10, endSilenceFrames = 30,
                                noSpeechTimeoutFrames = 250, hardLimitFrames = 500),
                            onListening,
                            onSpeech,
                        )
                    }
                } ?: error("No enrollment speech captured")
                try {
                    require(audio.complete && audio.pcm.size in 3200..48_000) { "Enrollment phrase length" }
                    val result = verifyFocused(preparing.await(), audio.pcm).detection
                    require(result != null && result.command == null) { "Enrollment phrase did not match" }
                    val peak = audio.pcm.maxOf { abs(it) }
                    require(peak > 0.001f) { "Enrollment speech is too quiet" }
                    // Preserve the utterance waveform. The vendor trainer expects quiet
                    // context around the phrase and consistent recording amplitude.
                    val padding = 8000
                    val samples = ShortArray(audio.pcm.size + padding * 2)
                    for (i in audio.pcm.indices) samples[padding + i] =
                        (audio.pcm[i] * (16384f / peak)).roundToInt().coerceIn(-32768, 32767).toShort()
                    samples
                } finally { audio.pcm.fill(0f) }
            }
        }

    private suspend fun verifyCandidate(
        microphone: WakeMicrophone,
        spotter: JapaneseKeywordSpotter,
        preparing: Deferred<BundledReazonSpeech>,
        onListening: () -> Unit,
        onConfirmed: suspend () -> Unit,
        maxKeywordSamples: Int? = null,
        retryWhenIdle: (() -> Boolean)? = null,
    ): WakeWordDetection? = coroutineScope {
        var focusedAudio: FloatArray? = null
        var retryAudio: FloatArray? = null
        // A finite DSP capture can contain a clipped keyword window. Keep the
        // fast verifier, and offer one fuller window only if that pass rejects it.
        val retryWindow = if (maxKeywordSamples != null) CompletableDeferred<FloatArray?>() else null
        var verification: Deferred<WakeVerification>? = null
        var audio: WakeAudioUtterance? = null
        val fastBareWake = AtomicBoolean(false)
        var result = WakeWordVerificationResult.INTERRUPTED
        try {
            val candidate = try {
                microphone.readWakeCandidate(spotter, onListening, onKeyword = { samples ->
                    WakeWordStandby.verificationStarted(samples.size / 16, samples.size / 16)
                    val focused = samples.copyOf()
                    focusedAudio = focused
                    verification = async(Dispatchers.IO) {
                        val recognizer = preparing.await()
                        var verified = verifyFocused(recognizer, focused)
                        if (verified.detection == null) {
                            retryWindow?.await()?.let { extended ->
                                WakeWordStandby.verificationRetried(extended.size / 16)
                                verified = verifyFocused(recognizer, extended)
                            }
                        }
                        if (verified.detection != null) {
                            fastBareWake.set(verified.detection.command == null)
                            onConfirmed()
                        }
                        verified
                    }
                }, canFinishBare = fastBareWake::get, maxKeywordSamples = maxKeywordSamples,
                    retryWhenIdle = retryWhenIdle,
                    onRetryAudio = retryWindow?.let { window ->
                        { samples ->
                            retryAudio = samples
                            window.complete(samples)
                            Unit
                        }
                    })
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // The wake can still open a fresh input session if its confirmed
                // phrase was captured before an interruption in the command tail.
                retryWindow?.complete(null)
                val early = verification?.await() ?: throw failure
                if (early.detection == null) throw failure
                result = early.result
                return@coroutineScope WakeWordDetection()
            }
            val captured = candidate.utterance
            audio = captured
            retryWindow?.complete(null)
            WakeWordStandby.verificationAudioCaptured(captured.pcm.size / 16)
            val early = checkNotNull(verification).await()
            val final = if (candidate.bareTail && early.detection != null && early.detection.command == null) {
                early
            } else try {
                verifyComplete(preparing.await(), captured, early)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (early.detection == null) throw failure
                early.copy(detection = WakeWordDetection())
            }
            result = final.result
            if (early.detection == null && final.detection != null) onConfirmed()
            final.detection
        } finally {
            // A decoder may be finishing native work during cancellation. Never
            // zero or release its input while it is using the focused window.
            withContext(NonCancellable) {
                retryWindow?.complete(null)
                verification?.cancelAndJoin()
                focusedAudio?.fill(0f)
                retryAudio?.fill(0f)
                audio?.pcm?.fill(0f)
                if (focusedAudio != null) WakeWordStandby.verificationFinished(result)
            }
        }
    }

    private suspend fun verifyFocused(recognizer: BundledReazonSpeech, audio: FloatArray): WakeVerification {
        val text = recognizer.recognize(audio)
        currentCoroutineContext().ensureActive()
        val plain = phrase.confirm(text)
        if (plain != null) return WakeVerification(WakeWordVerificationResult.CONFIRMED, plain)
        if (phrase.confirmTrailingWakeWord(text)) {
            return WakeVerification(WakeWordVerificationResult.CONFIRMED, WakeWordDetection())
        }
        // Contextual bias may confirm the wake, but cannot authorize a command.
        val biased = recognizer.recognize(audio, phrase.recognitionSpellings())
        currentCoroutineContext().ensureActive()
        val biasedDetection = phrase.confirm(biased)
        return if (biasedDetection != null && biasedDetection.command == null) {
            WakeVerification(WakeWordVerificationResult.BIASED_CONFIRMED, WakeWordDetection())
        } else WakeVerification(WakeWordVerificationResult.REJECTED)
    }

    private suspend fun verifyComplete(
        recognizer: BundledReazonSpeech,
        audio: WakeAudioUtterance,
        early: WakeVerification,
    ): WakeVerification {
        val text = recognizer.recognize(audio.pcm)
        currentCoroutineContext().ensureActive()
        val plain = phrase.confirm(text)
        if (plain != null) {
            return WakeVerification(WakeWordVerificationResult.CONFIRMED, if (audio.complete) plain else WakeWordDetection())
        }
        if (phrase.confirmTrailingWakeWord(text)) {
            return WakeVerification(WakeWordVerificationResult.CONFIRMED, WakeWordDetection())
        }
        return if (early.detection != null) early.copy(detection = WakeWordDetection()) else early
    }

    private data class WakeVerification(
        val result: WakeWordVerificationResult,
        val detection: WakeWordDetection? = null,
    )
}

/** Speech following a confirmed wake word uses the same OSS ASR, including offline-only devices. */
internal suspend fun recognizeWakeCommand(
    context: Context,
    headset: Boolean,
    onListening: () -> Unit,
    onSpeechStart: () -> Unit,
    onSpeechEnd: () -> Unit,
    prepareReply: suspend () -> FloatArray? = { null },
    expectedBluetoothInputType: Int? = null,
    mediaVolume: WakeReplyMediaVolume? = null,
    canStartRecording: () -> Boolean = { true },
): ChatLiveSpeechResult = WakeWordStandby.withInteractiveMicrophone { coroutineScope {
    if (!canStartRecording()) return@coroutineScope ChatLiveSpeechResult.NoSpeech
    val acknowledgement = async { prepareWakeAcknowledgement(prepareReply) }
    val preferences = SettingsPreferences(context)
    val settings = preferences.asrListeningSettingsFlow.first().copy(
        endSilenceMillis = preferences.voiceInputSilenceSecondsFlow.first() * 1000,
    )
    try {
        withPreparedReazonSpeech(context) { preparing ->
            val audio = WakeMicrophone(context, if (headset) AudioInputSource.VOICE_COMMUNICATION else AudioInputSource.MIC,
                expectedBluetoothInputType = expectedBluetoothInputType).use { microphone ->
                val vad = if (headset) settings.createVad() else SileroCommandVad(context)
                val endpoint = if (headset) settings.endpointConfig() else settings.wakeEndpointConfig()
                vad.use {
                    val reply = acknowledgement.await()
                    if (!canStartRecording()) {
                        reply?.fill(0f)
                        return@withPreparedReazonSpeech ChatLiveSpeechResult.NoSpeech
                    }
                    playWakeAcknowledgement(context, headset, reply, expectedBluetoothInputType, mediaVolume)
                    if (!canStartRecording()) return@withPreparedReazonSpeech ChatLiveSpeechResult.NoSpeech
                    microphone.readUtterance(it, endpoint, onListening, onSpeechStart)
                }
            } ?: return@withPreparedReazonSpeech ChatLiveSpeechResult.NoSpeech
            try {
                onSpeechEnd()
                if (!audio.complete) return@withPreparedReazonSpeech ChatLiveSpeechResult.Failed("発話が長すぎます。もう一度話しかけてください。")
                val text = preparing.await().recognize(audio.pcm)
                currentCoroutineContext().ensureActive()
                if (text.isBlank()) ChatLiveSpeechResult.NoSpeech else ChatLiveSpeechResult.Recognized(text)
            } finally {
                audio.pcm.fill(0f)
            }
        }
    } finally {
        acknowledgement.cancel()
    }
} }

/** Load once per listening session, concurrently with capture, and release after all native work finishes. */
private suspend fun <T> withPreparedReazonSpeech(
    context: Context,
    verification: Boolean = false,
    block: suspend (Deferred<BundledReazonSpeech>) -> T,
): T = coroutineScope {
    val owner = AtomicReference<BundledReazonSpeech?>()
    val preparing = async(Dispatchers.IO) {
        BundledReazonSpeech(context, verification).also(owner::set)
    }
    try {
        block(preparing)
    } finally {
        // A native constructor is not cancellable. Join it before releasing the recognizer,
        // even if Android stopped the service while the model was being opened.
        withContext(NonCancellable) {
            preparing.cancelAndJoin()
            owner.getAndSet(null)?.close()
        }
    }
}

private data class WakeAudioUtterance(val pcm: FloatArray, val complete: Boolean)
private data class WakeAudioCandidate(val utterance: WakeAudioUtterance, val bareTail: Boolean)
private class WakeCaptureEnded : IllegalStateException("Wake capture ended")
private class WakeStandbyRetry : Exception()

/** Reuse the existing bounded AudioRecord owner and keep the keyword stream independent of speech endpoints. */
private class WakeMicrophone(
    private val context: Context,
    private val sourceType: AudioInputSource = AudioInputSource.MIC,
    input: AudioCaptureInput? = null,
    expectedBluetoothInputType: Int? = null,
) : AutoCloseable {
    private val interrupted = AtomicBoolean(false)
    private val source = AudioRecordFrameSource(
        input = input ?: openMicrophone(sourceType, expectedBluetoothInputType),
        permissionGate = AndroidMicrophonePermissionGate(context),
        observer = AudioCaptureObserver { event ->
            when (event) {
                is AudioCaptureEvent.InputInterrupted -> interrupted.set(true)
                AudioCaptureEvent.InputResumed -> interrupted.set(false)
                else -> Unit
            }
        },
        capacityFrames = if (input == null) 100 else 550,
        publishLevels = false,
    )

    // The permission is checked immediately before constructing the recorder.
    // AudioRecordFrameSource checks it again before recording and on every read.
    @SuppressLint("MissingPermission")
    private fun openMicrophone(sourceType: AudioInputSource, expectedBluetoothInputType: Int?): AudioCaptureInput {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("microphone permission is not granted")
        }
        return AndroidAudioRecordInput.create(source = sourceType,
            expectedBluetoothInputType = expectedBluetoothInputType)
    }

    suspend fun readWakeCandidate(
        spotter: JapaneseKeywordSpotter,
        onReady: () -> Unit,
        onKeyword: (FloatArray) -> Unit,
        canFinishBare: () -> Boolean,
        maxKeywordSamples: Int? = null,
        retryWhenIdle: (() -> Boolean)? = null,
        onRetryAudio: ((FloatArray) -> Unit)? = null,
    ): WakeAudioCandidate {
        val historyCapacity = maxKeywordSamples?.coerceIn(FRAME_SAMPLES, MAX_WAKE_HISTORY_SAMPLES)
            ?: MAX_WAKE_HISTORY_SAMPLES
        val history = WakeWordAudioHistory(historyCapacity)
        val pcm = FloatArray(FRAME_SAMPLES)
        val quietRetry = retryWhenIdle?.let(::SvaQuietRetry)
        val standbySilence = if (maxKeywordSamples == null && sourceType == AudioInputSource.MIC) {
            spotter.standbyFramesPerDecode?.let { WakeWordStandbySilence(it * FRAME_SAMPLES) }
        } else null
        var ready = false
        var searchedSamples = 0
        try {
            while (true) {
                readStandbyFrame(pcm)
                if (!ready) {
                    ready = true
                    onReady()
                }
                val hit = when (val action = standbySilence?.accept(pcm)) {
                    WakeWordStandbySilence.Action.Skip -> null
                    is WakeWordStandbySilence.Action.Resume ->
                        replayWakeHistory(spotter, history, action.replaySamples) ?: spotter.acceptStandbyFrame(pcm)
                    else -> spotter.acceptStandbyFrame(pcm)
                }
                history.append(pcm)
                if (maxKeywordSamples != null) searchedSamples += pcm.size
                if (hit == null) {
                    if (maxKeywordSamples != null && searchedSamples >= maxKeywordSamples) throw WakeCaptureEnded()
                    if (quietRetry?.accept(pcm) == true) throw WakeStandbyRetry()
                    continue
                }
                // Phone timestamps measure the actual phrase duration. Reserve additional
                // context for encoder look-ahead, the final vowel and the first phone.
                val lookback = hit.phoneDurationSamples?.coerceAtMost(MAX_WAKE_HISTORY_SAMPLES)
                    ?.plus(WAKE_CONTEXT_SAMPLES) ?: MAX_WAKE_HISTORY_SAMPLES
                // ReazonSpeech needs leading acoustic context even when the hardware
                // lookback begins immediately before the first phone. Zero padding
                // preserves every real sample and also covers the independent command pass.
                val leadingPadding = if (maxKeywordSamples != null) DSP_ASR_LEADING_CONTEXT_SAMPLES else 0
                val wakeAudio = history.recent(lookback, leadingPadding)
                val retryHistory = onRetryAudio?.let { history.recent(historyCapacity, leadingPadding) }
                history.close()
                try {
                    onKeyword(wakeAudio)
                    return readWakeTail(wakeAudio, pcm, canFinishBare, retryHistory, onRetryAudio)
                } finally {
                    wakeAudio.fill(0f)
                    retryHistory?.fill(0f)
                }
            }
        } finally {
            history.close()
            pcm.fill(0f)
        }
    }

    private suspend fun replayWakeHistory(
        spotter: JapaneseKeywordSpotter,
        history: WakeWordAudioHistory,
        sampleCount: Int,
    ): JapaneseKeywordHit? {
        val recorded = history.recent(sampleCount)
        val frame = FloatArray(FRAME_SAMPLES)
        try {
            for (start in recorded.indices step frame.size) {
                currentCoroutineContext().ensureActive()
                recorded.copyInto(frame, startIndex = start, endIndex = start + frame.size)
                spotter.acceptStandbyFrame(frame)?.let { return it }
            }
            return null
        } finally {
            recorded.fill(0f)
            frame.fill(0f)
        }
    }

    private suspend fun readWakeTail(
        wakeAudio: FloatArray,
        pcm: FloatArray,
        canFinishBare: () -> Boolean,
        retryHistory: FloatArray?,
        onRetryAudio: ((FloatArray) -> Unit)?,
    ): WakeAudioCandidate {
        val buffer = FloatArray(wakeAudio.size + MAX_WAKE_TAIL_FRAMES * FRAME_SAMPLES)
        wakeAudio.copyInto(buffer)
        var size = wakeAudio.size
        var silenceFrames = 0
        var followingSpeech = false
        var complete = false
        val deadline = SystemClock.elapsedRealtime() + 4_000L
        try {
            SileroCommandVad(context).use { vad ->
                while (size < buffer.size && SystemClock.elapsedRealtime() < deadline) {
                    val frame = readFrame()
                    val vadEvent = try {
                        copyPcm(frame, pcm)
                        vad.accept(frame)
                    } finally { frame.zeroizeUndelivered() }
                    pcm.copyInto(buffer, destinationOffset = size)
                    size += pcm.size
                    // Add real trailing audio (240 ms) to the retained history.
                    // A successful focused pass never needs another ASR decode.
                    if (retryHistory != null && onRetryAudio != null &&
                        size == wakeAudio.size + DSP_RETRY_TAIL_SAMPLES && !canFinishBare()) {
                        val extended = FloatArray(retryHistory.size + DSP_RETRY_TAIL_SAMPLES)
                        retryHistory.copyInto(extended)
                        buffer.copyInto(extended, destinationOffset = retryHistory.size,
                            startIndex = wakeAudio.size, endIndex = size)
                        try {
                            onRetryAudio(extended)
                        } catch (failure: Throwable) {
                            extended.fill(0f)
                            throw failure
                        }
                    }
                    silenceFrames = when (vadEvent) {
                        VadEvent.SpeechStarted, VadEvent.Speech -> {
                            followingSpeech = true
                            0
                        }
                        VadEvent.SpeechEnded, VadEvent.Silence -> silenceFrames + 1
                    }
                    val silenceLimit = if (!followingSpeech && canFinishBare()) FAST_WAKE_END_SILENCE_FRAMES else WAKE_END_SILENCE_FRAMES
                    if (silenceFrames >= silenceLimit) {
                        complete = true
                        break
                    }
                }
            }
            return WakeAudioCandidate(WakeAudioUtterance(buffer.copyOf(size), complete),
                complete && !followingSpeech && canFinishBare())
        } finally {
            buffer.fill(0f)
        }
    }

    suspend fun readUtterance(
        vad: VadEngine,
        config: VadEndpointConfig,
        onReady: () -> Unit,
        onSpeech: () -> Unit,
    ): WakeAudioUtterance? {
        vad.reset()
        val endpoint = VadEndpointPolicy(config)
        var buffer: FloatArray? = null
        var size = 0
        var ready = false
        val pcm = FloatArray(config.samplesPerFrame)
        try {
            while (true) {
                val frame = readFrame()
                if (!ready) {
                    ready = true
                    onReady()
                }
                val decision = try { endpoint.onFrame(frame, vad.accept(frame)) }
                    finally { frame.zeroizeUndelivered() }
                try {
                    for (speechFrame in decision.framesForAsr) {
                        val target = buffer ?: FloatArray((config.hardLimitFrames + config.preRollFrames) * config.samplesPerFrame).also {
                            buffer = it
                            onSpeech()
                        }
                        copyPcm(speechFrame, pcm)
                        pcm.copyInto(target, destinationOffset = size)
                        size += pcm.size
                    }
                } finally { decision.framesForAsr.forEach { it.zeroizeUndelivered() } }
                when (val terminal = decision.terminal) {
                    is VadEndpointTerminal.Finalize -> return buffer?.let {
                        WakeAudioUtterance(it.copyOf(size), terminal.reason == FinalizeReason.END_SILENCE)
                    }
                    is VadEndpointTerminal.Discard -> return null
                    is VadEndpointTerminal.Failed -> error("Voice endpoint failed: ${terminal.reason}")
                    null -> Unit
                }
            }
        } finally {
            endpoint.cancelAndDiscard()
            buffer?.fill(0f)
            pcm.fill(0f)
        }
    }

    private suspend fun readFrame(): Pcm16Frame {
        currentCoroutineContext().ensureActive()
        val frame = source.read() ?: throw WakeCaptureEnded()
        if (interrupted.get()) {
            frame.zeroizeUndelivered()
            error("Microphone input is temporarily unavailable")
        }
        return frame
    }

    private suspend fun readStandbyFrame(pcm: FloatArray) {
        currentCoroutineContext().ensureActive()
        if (!source.readFloatInto(pcm)) throw WakeCaptureEnded()
        if (interrupted.get()) error("Microphone input is temporarily unavailable")
    }

    private fun copyPcm(frame: Pcm16Frame, pcm: FloatArray) {
        val samples = frame.copySamples()
        try {
            for (index in samples.indices) pcm[index] = samples[index] / 32768f
        } finally {
            samples.fill(0)
        }
    }

    override fun close() = source.close()

    private companion object {
        const val FRAME_SAMPLES = 320
        const val MAX_WAKE_HISTORY_SAMPLES = 16_000 * 30
        const val WAKE_CONTEXT_SAMPLES = 16_000 * 12 / 10
        const val DSP_ASR_LEADING_CONTEXT_SAMPLES = 16_000 * 16 / 100
        const val DSP_RETRY_TAIL_SAMPLES = 16_000 * 24 / 100
        const val MAX_WAKE_TAIL_FRAMES = 200
        const val WAKE_END_SILENCE_FRAMES = 40
        const val FAST_WAKE_END_SILENCE_FRAMES = 25
    }
}
