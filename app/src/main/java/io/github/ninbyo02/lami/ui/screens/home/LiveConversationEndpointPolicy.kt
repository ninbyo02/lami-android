package io.github.ninbyo02.lami.ui.screens.home

/** Bounded turn-end rules, shared by VAD and segmented/partial recognition callbacks. */
internal object LiveConversationEndpointPolicy {
    private const val QUICK_SILENCE_MS = 650L
    const val SMART_TURN_SILENCE_LIMIT_MS = 1_500L

    fun silenceMs(transcript: String, heldVowel: Boolean = false): Long {
        val text = liveSpeechWords(transcript)
        if (text.isEmpty()) return 1_600
        if (hasClearEnding(transcript, text)) return QUICK_SILENCE_MS
        if (THINKING_END.containsMatchIn(text)) return 2_400
        if (UNFINISHED_END.containsMatchIn(text)) return 1_800
        if (heldVowel && !CLEAR_REQUEST_END.containsMatchIn(text) && !isLiveUserBackchannel(text)) return 1_100
        return QUICK_SILENCE_MS
    }

    /** A Haas hypothesis may add punctuation to unfinished speech. Require a spoken ending. */
    fun haasShortSilenceMs(transcript: String): Long? =
        QUICK_SILENCE_MS.takeIf { HAAS_COMPLETE_END.containsMatchIn(liveSpeechWords(transcript)) }

    fun canWaitForContinuation(transcript: String, heldVowel: Boolean, silenceMs: Long): Boolean {
        if (silenceMs != QUICK_SILENCE_MS) return false
        val content = transcript.trim().replaceFirst(LIVE_SPEECH_ADDRESS, "")
        val words = liveSpeechWords(content)
        return words.isNotEmpty() && !hasClearEnding(content, words) && !isLiveUserBackchannel(words) &&
            !LIVE_SPEECH_STOP.matches(content) &&
            !POLITE_REQUEST_END.containsMatchIn(words) && (heldVowel || !CLEAR_REQUEST_END.containsMatchIn(words))
    }

    fun canShortenSilence(transcript: String, silenceMs: Long, requireAddress: Boolean): Boolean =
        silenceMs == QUICK_SILENCE_MS && (!requireAddress || liveSpeechHasAddress(transcript)) &&
            liveReplyPreparationQuestion(transcript.trim().replaceFirst(LIVE_SPEECH_ADDRESS, ""))
                ?.none { it in "「」『』（）()\"“”" } == true

    private fun hasClearEnding(transcript: String, words: String): Boolean =
        COMPLETE_END.containsMatchIn(words) || transcript.trimEnd().lastOrNull() in listOf('?', '？')

    private val THINKING_END = Regex("(?:えーと|ええと|えっと|あの|その|うーん|ううん|それで|それから|あと|ちょっと待って|待って)$")
    private val COMPLETE_END = Regex("(?:こんにちは|こんばんは|おはよう(?:ございます)?|ありがとう(?:ございます)?|なんで|どうして|どこ|いつ|だれ|誰|なに|何|どれ)$")
    private val UNFINISHED_END = Regex("(?:だけど|けれど|ので|から|について|という|例えば|たとえば|それと|それに|なら|を|が|の|と|で|に|は|も|や|けど|[0-9])$")
    private val CLEAR_REQUEST_END = Regex("(?:ください|下さい|お願いします|教えて|調べて|探して|して|ですか|ますか|でしょうか)$")
    private val POLITE_REQUEST_END = Regex("(?:ください|下さい|お願いします|ですか|ますか|でしょうか)$")
    private val HAAS_COMPLETE_END =
        Regex("(?:です|でした|でしょう|ます|ました|ません|ましょう|ください|下さい)(?:よね|かね|かな|か|ね|よ)?$")
}

/** A changing transcript is speech evidence even when a quiet voice is below the energy VAD threshold. */
internal class LiveConversationEndpointTracker(private val preferAddressedSpeech: Boolean = false) {
    var speaking = false
        private set
    private var quietAt: Long? = null
    var microphonePauseAt: Long? = null
        private set
    private var heldVowel = false
    private var text = ""
    private var addressedQuestionAt: Long? = null

    fun onSpeechActivity(active: Boolean, nowMs: Long, heldVowel: Boolean = false) {
        if (active && !speaking && addressedQuestionAt != null) addressedQuestionAt = nowMs
        microphonePauseAt = if (!active && speaking) nowMs else null
        speaking = active
        quietAt = if (active) null else nowMs
        this.heldVowel = !active && heldVowel
    }

    fun onTranscript(value: String, nowMs: Long, stableFollowUp: Boolean = false) {
        if (value == text) return
        text = value
        addressedQuestionAt = nowMs.takeIf { preferAddressedSpeech && (liveSpeechHasAddressedQuestion(text) || stableFollowUp) }
        if (!speaking) quietAt = nowMs
    }

    /** Continuous background audio can mask the pause after an eligible question. */
    fun remainingInputEndMs(nowMs: Long): Long? = remainingSilenceMs(nowMs) ?: addressedQuestionAt?.let {
        (ADDRESSED_QUESTION_STABILITY_MS - (nowMs - it)).coerceAtLeast(0)
    }

    fun remainingSilenceMs(nowMs: Long): Long? {
        if (speaking) return null
        val started = quietAt ?: nowMs.also { quietAt = it }
        return (LiveConversationEndpointPolicy.silenceMs(text, heldVowel) - (nowMs - started)).coerceAtLeast(0)
    }

    /** A new hypothesis restarts the short wait even if it arrives during the same acoustic pause. */
    fun smartTurnEarlyEndAtMs(prediction: LiveTurnPrediction?): Long? {
        if (speaking || heldVowel || prediction == null || prediction.probability !in EARLY_END_MIN_SCORE..1f) return null
        val pauseAt = microphonePauseAt ?: return null
        val silenceStarted = quietAt ?: return null
        val usualWait = LiveConversationEndpointPolicy.silenceMs(text)
        if (prediction.readyAtMs < pauseAt ||
            !LiveConversationEndpointPolicy.canShortenSilence(text, usualWait, preferAddressedSpeech)
        ) return null
        val earlyAt = maxOf(silenceStarted + EARLY_END_SILENCE_MS, prediction.readyAtMs)
        return earlyAt.takeIf { it < silenceStarted + usualWait }
    }

    /** Called at the existing cutoff. The acoustic pause owns the cap, even if a partial transcript arrives later. */
    fun remainingSmartTurnWaitMs(nowMs: Long, prediction: LiveTurnPrediction?): Long {
        if (speaking || prediction == null || prediction.probability !in 0f..<0.5f) return 0
        val pauseAt = microphonePauseAt ?: return 0
        val silenceStarted = quietAt ?: return 0
        val usualWait = LiveConversationEndpointPolicy.silenceMs(text, heldVowel)
        if (!LiveConversationEndpointPolicy.canWaitForContinuation(text, heldVowel, usualWait)) return 0
        val usualCutoff = silenceStarted + usualWait
        if (nowMs < usualCutoff || prediction.readyAtMs !in pauseAt..usualCutoff) return 0
        return (pauseAt + LiveConversationEndpointPolicy.SMART_TURN_SILENCE_LIMIT_MS - nowMs).coerceAtLeast(0)
    }

    private companion object {
        const val ADDRESSED_QUESTION_STABILITY_MS = 1_200L
        const val EARLY_END_MIN_SCORE = 0.95f
        const val EARLY_END_SILENCE_MS = 400L
    }
}
