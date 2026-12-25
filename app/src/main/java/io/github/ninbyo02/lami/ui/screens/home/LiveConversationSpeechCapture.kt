package io.github.ninbyo02.lami.ui.screens.home

import android.media.AudioDeviceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val LIVE_INTERIM_QUESTION_STABILITY_MS = 180L

internal sealed interface ChatLiveSpeechResult {
    data class Recognized(val text: String, val microphonePauseAt: Long? = null) : ChatLiveSpeechResult
    data object NoSpeech : ChatLiveSpeechResult
    data object Unavailable : ChatLiveSpeechResult
    data class Failed(
        val message: String,
        val retryable: Boolean = false,
        val minimumRetryDelayMs: Long = 0L,
        val backendUnavailable: Boolean = false,
        val ambiguousIntent: Boolean = false,
    ) : ChatLiveSpeechResult
}

internal data class ChatLiveSpeechAudioFeedback(
    val requestEchoCancellation: Boolean = false,
    val onEchoCancellationReady: suspend (Boolean) -> Unit = {},
    val onSpeechActivity: suspend (LiveSpeechActivity) -> Unit = {},
    val speakerAudio: LiveSpeakerAudio? = null,
    val canEndFollowUp: (String) -> Boolean = { false },
    val canRetryFollowUp: () -> Boolean = { false },
    val onFinalConfidence: (Float?) -> Unit = {},
    val preferredCaptureDevice: AudioDeviceInfo? = null,
)

internal data class LiveSpeechReplyState(
    val busy: Boolean,
    val speaking: Boolean,
    val text: String?,
    val readingReply: Boolean = speaking,
)

internal data class ChatLiveSpeechCallbacks(
    val onListening: () -> Unit,
    val onSpeechStart: () -> Unit,
    val onSpeechEnd: () -> Unit,
    val onPartialTranscript: (String) -> Unit,
    val audioFeedback: ChatLiveSpeechAudioFeedback,
)

internal fun interface ChatLiveSpeechRecognition {
    suspend fun recognize(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult
}

/** A speech turn borrows a task-specific token; it cannot refine a replacement search. */
internal class LiveSpeechContinuation(
    val isCurrent: () -> Boolean,
    val accept: (String) -> Boolean,
    val close: () -> Unit = {},
)

internal data class LiveSpeechCaptureResult(
    val speech: ChatLiveSpeechResult,
    val decision: LiveSpeechDecision? = null,
    val frames: List<ChatLiveCameraFrame> = emptyList(),
    val speechEndedAt: Long? = null,
    val continued: Boolean = false,
    val needsAddress: Boolean = false,
    val followUpRecognition: LiveFollowUpRecognitionEvent? = null,
) {
    val timing: LiveSpeechTiming get() = LiveSpeechTiming(speechEndedAt,
        (speech as? ChatLiveSpeechResult.Recognized)?.microphonePauseAt)
}

internal data class LiveSpeechTiming(val boundaryAt: Long?, val microphonePauseAt: Long?)
internal data class LiveSpeechRequest(
    val timing: LiveSpeechTiming,
    val address: LiveSpeechAddress = LiveSpeechAddress.NONE,
    val preparedReply: PreparedLiveReply? = null,
    val interruptedReading: Boolean = false,
)

/** One capture owns all callbacks and overlap evidence; the continuous loop only handles its result. */
internal class LiveConversationSpeechCapture(
    private val recognition: ChatLiveSpeechRecognition,
    private val current: () -> LiveSpeechReplyState,
    private val interrupt: (microphoneSpeechStartedAt: Long?) -> Boolean,
    private val framesAt: (Long, Long) -> List<ChatLiveCameraFrame>,
    private val backchannels: LiveConversationBackchannelController,
    private val backchannelEnabled: Boolean,
    private val headset: () -> Boolean,
    private val requireAddress: () -> Boolean,
    private val clock: () -> Long,
    private val status: (LiveSpeechCapturePhase) -> Unit,
    private val echoReady: (Boolean) -> Unit,
    private val continuation: () -> LiveSpeechContinuation? = { null },
    private val appControl: (String) -> Boolean = { false },
    private val followUp: LiveConversationFollowUp? = null,
    private val replyPreparation: LiveReplyPreparation? = null,
    private val speakerVerification: LiveSpeakerVerification? = null,
    private val recognizeSeparated: (suspend (FloatArray) -> ChatLiveSpeechResult)? = null,
    private val includeFollowUpFrames: Boolean = false,
    private val speakerDuplexEnabled: Boolean = true,
    private val preferredCaptureDevice: AudioDeviceInfo? = null,
) {
    private val policy = LiveConversationTurnTakingPolicy()
    private var active = true
    private var interrupted = false
    private var echoCancellationReady = false
    private var speechStartedAt = clock()
    private var microphoneSpeechStartedAt: Long? = null
    private var speechEndedAt: Long? = null
    private var speechFrames: List<ChatLiveCameraFrame>? = null
    private var followUpAtOnset: LiveMemoryTurn? = null
    private var continuationCaptured = false
    private var taskContinuation: LiveSpeechContinuation? = null
    private var preparationBlocked = false
    private var pendingQuestion: String? = null
    private var questionJob: Job? = null
    private var heardAddress = false
    private var finalConfidence: Float? = null
    private val speakerAudio = if (followUp != null && speakerVerification != null) LiveSpeakerAudio() else null

    private fun mayBackchannel(): Boolean = current().let {
        backchannelEnabled && !it.busy && !it.speaking && !interrupted
    }

    private fun duplexSafe(): Boolean = headset() || (speakerDuplexEnabled && echoCancellationReady)

    private fun observeReply() {
        if (!continuationCaptured) {
            continuationCaptured = true
            taskContinuation = continuation()
        }
        val reply = current()
        if (reply.busy || reply.speaking) preparationBlocked = true
        policy.observe(reply.busy, reply.speaking, duplexSafe(), reply.text)
    }

    private fun interruptIfNeeded(decision: LiveSpeechDecision, final: Boolean = false) {
        if (!interrupted && taskContinuation?.isCurrent?.invoke() == false) return
        if (!final && !decision.explicitStop && taskContinuation?.isCurrent?.invoke() == true) return
        if (decision.interrupt && !interrupted) {
            interrupted = interrupt(microphoneSpeechStartedAt)
            if (interrupted) backchannels.finishUtterance()
        }
    }

    private fun cancelInterimQuestion() {
        questionJob?.cancel()
        questionJob = null
        pendingQuestion = null
    }

    private fun interimQuestion(text: String): String? {
        if (!active || interrupted || speechEndedAt != null || microphoneSpeechStartedAt == null ||
            taskContinuation != null || !duplexSafe() || !current().readingReply
        ) return null
        return policy.interimQuestion(text, requireAddress())
    }

    private fun considerInterimQuestion(scope: CoroutineScope, text: String, isControl: Boolean) {
        val question = if (isControl) null else interimQuestion(text)
        if (question == pendingQuestion) return
        cancelInterimQuestion()
        if (question == null) return
        pendingQuestion = question
        questionJob = scope.launch {
            delay(LIVE_INTERIM_QUESTION_STABILITY_MS)
            pendingQuestion = null
            questionJob = null
            observeReply()
            if (interimQuestion(text) == question && !appControl(text) && !appControl(question)) {
                interruptIfNeeded(LiveSpeechDecision(LiveSpeechIntent.STOP, interrupt = true))
            }
        }
    }

    suspend fun recognize(): LiveSpeechCaptureResult = try {
        capture()
    } finally {
        active = false
        speakerAudio?.clear()
        taskContinuation?.close?.invoke()
    }

    private suspend fun <T> withSpeakerAudio(allowShort: Boolean = false, use: suspend (FloatArray?) -> T): T {
        val waveform = speakerAudio?.let { if (allowShort) it.followUpWaveform() else it.waveform() }
        return try {
            use(waveform)
        } finally {
            waveform?.fill(0f)
        }
    }

    private fun followUpIsCurrent(): Boolean =
        requireAddress() && followUp?.accepts(followUpAtOnset) == true &&
            taskContinuation?.isCurrent?.invoke() != false && current().let { !it.busy && !it.speaking }

    private fun canRetryFollowUp(): Boolean =
        !heardAddress && !preparationBlocked && !interrupted && followUpIsCurrent() &&
            speakerVerification?.canSeparate == true && recognizeSeparated != null

    private fun primaryControl(text: String): Boolean = text.isNotBlank() && (
        appControl(text) || liveCameraVoiceCommand(text) != null || liveReadingResumeCommand(text) ||
            liveCalendarReadStopCommand(text) || liveBackgroundSearchStopCommand(text, onlySearchIsActive = false) ||
            LIVE_SPEECH_STOP.containsMatchIn(text.trimStart()) ||
            RemoteControlConversationPolicy().canRouteWithoutChatModel(text, emptyList())
        )

    private suspend fun reviewFollowUp(
        speech: ChatLiveSpeechResult,
        decision: LiveSpeechDecision?,
    ): LiveSpeechCaptureResult? {
        val original = decision?.address == LiveSpeechAddress.FOLLOW_UP
        val transcript = speech as? ChatLiveSpeechResult.Recognized
        val words = transcript?.text.orEmpty()
        val backchannel = isLiveUserBackchannel(liveSpeechWords(words))
        // A brief TV response can dominate the transcript of a longer caller utterance.
        val longEnoughForSpeech = (speakerAudio?.position() ?: 0) >= FOLLOW_UP_ACKNOWLEDGMENT_SAMPLES
        val allowsRetry = canRetryFollowUp() && !liveSpeechHasAddress(words) &&
            (!backchannel || longEnoughForSpeech) && (original || !primaryControl(words))
        if (!original && !allowsRetry) return null

        val captureContext = currentCoroutineContext().minusKey(Job)
        var retried = false
        val retry = recognizeSeparated?.takeIf { allowsRetry }
        val check = speakerVerification?.let { verifier ->
            withSpeakerAudio(allowShort = true) { waveform ->
                verifier.checkFollowUp(
                    waveform, unclearTranscript = !original || finalConfidence?.let { it <= LOW_CONFIDENCE } == true,
                    retry = retry?.let { recognize ->
                        { isolated ->
                            withContext(captureContext) {
                                if (retried || !canRetryFollowUp()) null
                                else {
                                    retried = true
                                    status(LiveSpeechCapturePhase.RECOGNIZING_AGAIN)
                                    recognize(isolated)
                                }
                            }
                        }
                    },
                )
            }
        } ?: LiveFollowUpSpeakerCheck(LiveSpeakerMatch.UNCERTAIN)
        if (!followUpIsCurrent()) return ignoredFollowUp(speech)

        val outcome = when (val result = check.retryResult) {
            is ChatLiveSpeechResult.Recognized -> {
                val directive = if (!original && retried && check.match == LiveSpeakerMatch.SAME) {
                    liveIsolatedRevisionDirective(result.text)
                } else null
                val retryText = directive?.let { "もう少し$it" } ?: result.text
                val recovered = policy.decide(retryText, final = true, requireAddress = true,
                    followUpMode = true, followUpInTime = true)
                if (original && retried && check.match == LiveSpeakerMatch.SAME &&
                    decision?.let { liveFollowUpRetryConfirmsPrimary(it.text, result.text) } == true
                ) {
                    return LiveSpeechCaptureResult(speech, decision, speechEndedAt = speechEndedAt,
                        followUpRecognition = LiveFollowUpRecognitionEvent(LiveFollowUpRecognitionOutcome.RECOVERED, retried))
                }
                if (recovered.address == LiveSpeechAddress.FOLLOW_UP) {
                    return LiveSpeechCaptureResult(result.copy(microphonePauseAt = transcript?.microphonePauseAt),
                        if (directive == null) recovered else recovered.copy(text = directive), speechEndedAt = speechEndedAt,
                        followUpRecognition = LiveFollowUpRecognitionEvent(LiveFollowUpRecognitionOutcome.RECOVERED, retried))
                }
                LiveFollowUpRecognitionOutcome.TRANSCRIPT_MISSED
            }
            ChatLiveSpeechResult.NoSpeech -> LiveFollowUpRecognitionOutcome.TRANSCRIPT_MISSED
            ChatLiveSpeechResult.Unavailable, is ChatLiveSpeechResult.Failed -> LiveFollowUpRecognitionOutcome.RETRY_UNAVAILABLE
            null -> when {
                original && check.match == LiveSpeakerMatch.SAME ->
                    return LiveSpeechCaptureResult(speech, decision, speechEndedAt = speechEndedAt)
                original || check.overlap && check.match == LiveSpeakerMatch.UNCERTAIN ->
                    LiveFollowUpRecognitionOutcome.SPEAKER_MISSED
                check.match == LiveSpeakerMatch.SAME && (check.overlap || transcript == null) ->
                    LiveFollowUpRecognitionOutcome.TRANSCRIPT_MISSED
                else -> return null
            }
        }
        if (backchannel) return null
        val needsAddress = when (outcome) {
            LiveFollowUpRecognitionOutcome.SPEAKER_MISSED -> original && check.match == LiveSpeakerMatch.UNCERTAIN
            else -> true
        }
        if (needsAddress) {
            followUp?.close()
            speakerVerification?.replaceReference(null)
        }
        return ignoredFollowUp(speech, needsAddress, LiveFollowUpRecognitionEvent(outcome, retried))
    }

    private fun ignoredFollowUp(
        speech: ChatLiveSpeechResult,
        needsAddress: Boolean = false,
        event: LiveFollowUpRecognitionEvent? = null,
    ) = LiveSpeechCaptureResult(
        speech, LiveSpeechDecision(LiveSpeechIntent.IGNORE), speechEndedAt = speechEndedAt,
        needsAddress = needsAddress, followUpRecognition = event,
    )

    private suspend fun capture(): LiveSpeechCaptureResult {
        val captureScope = CoroutineScope(currentCoroutineContext())
        echoReady(false)
        if (mayBackchannel()) backchannels.beginUtterance()
        val speech = try {
            recognition.recognize(ChatLiveSpeechCallbacks(
                onListening = { if (active) status(LiveSpeechCapturePhase.WAITING) },
                onSpeechStart = {
                    if (active) {
                        speechStartedAt = clock()
                        followUpAtOnset = followUp?.atSpeechStart()
                        observeReply()
                        status(LiveSpeechCapturePhase.HEARING)
                    }
                },
                onSpeechEnd = {
                    if (active) {
                        cancelInterimQuestion()
                        backchannels.finishUtterance()
                        val endedAt = clock()
                        speechEndedAt = endedAt
                        speechFrames = framesAt(speechStartedAt, endedAt)
                        status(LiveSpeechCapturePhase.TRANSCRIBING)
                    }
                },
                onPartialTranscript = { text ->
                    if (active) {
                        heardAddress = heardAddress || liveSpeechHasAddress(text)
                        observeReply()
                        val decision = policy.decide(text, final = false, requireAddress = requireAddress(), followUpMode = followUp != null)
                        val control = appControl(text) || appControl(decision.text)
                        if (!control) interruptIfNeeded(decision)
                        considerInterimQuestion(captureScope, text, control)
                        replyPreparation?.let { preparation ->
                            val preview = if (!preparationBlocked && !interrupted && !control && taskContinuation == null) {
                                policy.decide(text, final = true, requireAddress = requireAddress())
                                    .takeIf { it.intent == LiveSpeechIntent.REQUEST && !it.explicitStop }?.text
                            } else null
                            preparation.onTranscript(preview)
                        }
                        if (mayBackchannel()) {
                            backchannels.onTranscript(if (!requireAddress() || liveSpeechHasAddress(text)) text else "")
                        } else backchannels.finishUtterance()
                    }
                },
                audioFeedback = ChatLiveSpeechAudioFeedback(
                    requestEchoCancellation = speakerDuplexEnabled || headset(),
                    preferredCaptureDevice = preferredCaptureDevice,
                    speakerAudio = speakerAudio,
                    canEndFollowUp = { text ->
                        active && !preparationBlocked && followUpIsCurrent() && isLiveConversationFollowUp(text)
                    },
                    canRetryFollowUp = { active && canRetryFollowUp() },
                    onFinalConfidence = { if (active) finalConfidence = it },
                    onEchoCancellationReady = { ready ->
                        if (active) {
                            echoCancellationReady = ready
                            if (!duplexSafe()) cancelInterimQuestion()
                            echoReady(ready && speakerDuplexEnabled)
                        }
                    },
                    onSpeechActivity = { activity ->
                        if (active) {
                            replyPreparation?.onActivity(activity)
                            if (activity.speaking) {
                                cancelInterimQuestion()
                                microphoneSpeechStartedAt = clock()
                                policy.onMicrophoneSpeechStart()
                            }
                            if (mayBackchannel()) backchannels.onSpeechActivity(activity.speaking, activity.heldVowel)
                            else backchannels.finishUtterance()
                        }
                    },
                ),
            ))
        } finally {
            active = false
            cancelInterimQuestion()
        }
        backchannels.finishUtterance()
        if (speech == ChatLiveSpeechResult.NoSpeech) {
            reviewFollowUp(speech, decision = null)?.let { return withFollowUpFrames(it) }
        }
        if (speech !is ChatLiveSpeechResult.Recognized) return LiveSpeechCaptureResult(speech)
        observeReply()
        val decision = policy.decide(speech.text, final = true, requireAddress = requireAddress(),
            followUpMode = followUp != null, followUpInTime = followUp?.accepts(followUpAtOnset) == true)
        if (preparationBlocked || decision.interrupt || decision.explicitStop) replyPreparation?.close()
        // Revoking camera input is safe even when speaker echo cannot be cancelled.
        // The app predicate still enforces addressing and bounded, unquoted controls;
        // ON and every model/appliance request keep the ordinary echo checks.
        if (appControl(speech.text) && liveCameraVoiceCommand(speech.text)?.enabled == false) {
            val text = decision.text.ifBlank { speech.text }
            return LiveSpeechCaptureResult(speech, LiveSpeechDecision(LiveSpeechIntent.REQUEST, text),
                speechEndedAt = speechEndedAt)
        }
        if (decision.intent != LiveSpeechIntent.IGNORE && (appControl(decision.text) || appControl(speech.text))) {
            return LiveSpeechCaptureResult(speech, decision, speechEndedAt = speechEndedAt)
        }
        if (!interrupted && taskContinuation?.isCurrent?.invoke() == false) {
            return LiveSpeechCaptureResult(speech, LiveSpeechDecision(LiveSpeechIntent.IGNORE), speechEndedAt = speechEndedAt)
        }
        if (decision.intent == LiveSpeechIntent.REQUEST && decision.address != LiveSpeechAddress.FOLLOW_UP &&
            !decision.explicitStop && !interrupted &&
            taskContinuation?.accept?.invoke(decision.text) == true
        ) return LiveSpeechCaptureResult(speech, decision, speechEndedAt = speechEndedAt, continued = true)
        if (decision.address == LiveSpeechAddress.FOLLOW_UP || decision.intent == LiveSpeechIntent.IGNORE) {
            reviewFollowUp(speech, decision)?.let { return withFollowUpFrames(it) }
        }
        if (speakerVerification != null && decision.address == LiveSpeechAddress.EXPLICIT) {
            // Replace the reference even when overlap makes this utterance unsuitable for enrollment.
            if (preparationBlocked || decision.explicitStop) speakerVerification.replaceReference(null)
            else withSpeakerAudio(use = speakerVerification::replaceReference)
        }
        interruptIfNeeded(decision, final = true)
        val frames = if (decision.intent == LiveSpeechIntent.REQUEST &&
            (includeFollowUpFrames || decision.address != LiveSpeechAddress.FOLLOW_UP)
        ) {
            speechFrames ?: framesAt(speechStartedAt, clock())
        } else emptyList()
        return LiveSpeechCaptureResult(speech, decision, frames, speechEndedAt)
    }

    private fun withFollowUpFrames(result: LiveSpeechCaptureResult): LiveSpeechCaptureResult =
        if (includeFollowUpFrames && result.decision?.intent == LiveSpeechIntent.REQUEST) {
            result.copy(frames = speechFrames ?: framesAt(speechStartedAt, clock()))
        } else result

    private companion object {
        const val LOW_CONFIDENCE = 0.45f
        const val FOLLOW_UP_ACKNOWLEDGMENT_SAMPLES = 16_000 // One second of VAD-retained audio.
    }
}
