package io.github.ninbyo02.lami.ui.screens.home

internal sealed interface ChatLiveSpeechResult {
    data class Recognized(val text: String, val microphonePauseAt: Long? = null) : ChatLiveSpeechResult
    data object NoSpeech : ChatLiveSpeechResult
    data object Unavailable : ChatLiveSpeechResult
    data class Failed(val message: String, val retryable: Boolean = false) : ChatLiveSpeechResult
}

internal data class ChatLiveSpeechAudioFeedback(
    val requestEchoCancellation: Boolean = false,
    val onEchoCancellationReady: suspend (Boolean) -> Unit = {},
    val onSpeechActivity: suspend (LiveSpeechActivity) -> Unit = {},
)

internal data class LiveSpeechReplyState(val busy: Boolean, val speaking: Boolean, val text: String?)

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
) {
    val timing: LiveSpeechTiming get() = LiveSpeechTiming(speechEndedAt,
        (speech as? ChatLiveSpeechResult.Recognized)?.microphonePauseAt)
}

internal data class LiveSpeechTiming(val boundaryAt: Long?, val microphonePauseAt: Long?)
internal data class LiveSpeechRequest(val timing: LiveSpeechTiming, val address: LiveSpeechAddress = LiveSpeechAddress.NONE)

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

    private fun mayBackchannel(): Boolean = current().let {
        backchannelEnabled && !it.busy && !it.speaking && !interrupted
    }

    private fun observeReply() {
        if (!continuationCaptured) {
            continuationCaptured = true
            taskContinuation = continuation()
        }
        val reply = current()
        policy.observe(reply.busy, reply.speaking, headset() || echoCancellationReady, reply.text)
    }

    private fun interruptIfNeeded(decision: LiveSpeechDecision, final: Boolean = false) {
        if (!interrupted && taskContinuation?.isCurrent?.invoke() == false) return
        if (!final && !decision.explicitStop && taskContinuation?.isCurrent?.invoke() == true) return
        if (decision.interrupt && !interrupted) {
            interrupted = interrupt(microphoneSpeechStartedAt)
            if (interrupted) backchannels.finishUtterance()
        }
    }

    suspend fun recognize(): LiveSpeechCaptureResult = try {
        capture()
    } finally {
        active = false
        taskContinuation?.close?.invoke()
    }

    private suspend fun capture(): LiveSpeechCaptureResult {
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
                        backchannels.finishUtterance()
                        val endedAt = clock()
                        speechEndedAt = endedAt
                        speechFrames = framesAt(speechStartedAt, endedAt)
                        status(LiveSpeechCapturePhase.TRANSCRIBING)
                    }
                },
                onPartialTranscript = { text ->
                    if (active) {
                        observeReply()
                        val decision = policy.decide(text, final = false, requireAddress = requireAddress(), followUpMode = followUp != null)
                        if (!appControl(text) && !appControl(decision.text)) interruptIfNeeded(decision)
                        if (mayBackchannel()) {
                            backchannels.onTranscript(if (!requireAddress() || liveSpeechHasAddress(text)) text else "")
                        } else backchannels.finishUtterance()
                    }
                },
                audioFeedback = ChatLiveSpeechAudioFeedback(
                    requestEchoCancellation = true,
                    onEchoCancellationReady = {
                        if (active) { echoCancellationReady = it; echoReady(it) }
                    },
                    onSpeechActivity = { activity ->
                        if (active) {
                            if (activity.speaking) {
                                microphoneSpeechStartedAt = clock()
                                policy.onMicrophoneSpeechStart()
                            }
                            if (mayBackchannel()) backchannels.onSpeechActivity(activity.speaking, activity.heldVowel)
                            else backchannels.finishUtterance()
                        }
                    },
                ),
            ))
        } finally { active = false }
        backchannels.finishUtterance()
        if (speech !is ChatLiveSpeechResult.Recognized) return LiveSpeechCaptureResult(speech)
        observeReply()
        val decision = policy.decide(speech.text, final = true, requireAddress = requireAddress(),
            followUpMode = followUp != null, followUpInTime = followUp?.accepts(followUpAtOnset) == true)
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
        interruptIfNeeded(decision, final = true)
        val frames = if (decision.intent == LiveSpeechIntent.REQUEST && decision.address != LiveSpeechAddress.FOLLOW_UP) {
            speechFrames ?: framesAt(speechStartedAt, clock())
        } else emptyList()
        return LiveSpeechCaptureResult(speech, decision, frames, speechEndedAt)
    }
}
