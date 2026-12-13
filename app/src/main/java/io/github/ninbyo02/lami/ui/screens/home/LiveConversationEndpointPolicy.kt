package io.github.ninbyo02.lami.ui.screens.home

/** Bounded turn-end rules, shared by VAD and segmented/partial recognition callbacks. */
internal object LiveConversationEndpointPolicy {
    fun silenceMs(transcript: String, heldVowel: Boolean = false): Long {
        val text = liveSpeechWords(transcript)
        if (text.isEmpty()) return 1_600
        if (COMPLETE_END.containsMatchIn(text) || transcript.trimEnd().lastOrNull() in listOf('?', '？')) return 650
        if (THINKING_END.containsMatchIn(text)) return 2_400
        if (UNFINISHED_END.containsMatchIn(text)) return 1_800
        if (heldVowel && !CLEAR_REQUEST_END.containsMatchIn(text) && !isLiveUserBackchannel(text)) return 1_100
        return 650
    }

    private val THINKING_END = Regex("(?:えーと|ええと|えっと|あの|その|うーん|ううん|それで|それから|あと|ちょっと待って|待って)$")
    private val COMPLETE_END = Regex("(?:こんにちは|こんばんは|おはよう(?:ございます)?|ありがとう(?:ございます)?|なんで|どうして|どこ|いつ|だれ|誰|なに|何|どれ)$")
    private val UNFINISHED_END = Regex("(?:だけど|けれど|ので|から|について|という|例えば|たとえば|それと|それに|なら|を|が|の|と|で|に|は|も|や|けど|[0-9])$")
    private val CLEAR_REQUEST_END = Regex("(?:ください|下さい|お願いします|教えて|調べて|探して|して|ですか|ますか|でしょうか)$")
}

/** A changing transcript is speech evidence even when a quiet voice is below the energy VAD threshold. */
internal class LiveConversationEndpointTracker {
    var speaking = false
        private set
    private var quietAt: Long? = null
    var microphonePauseAt: Long? = null
        private set
    private var heldVowel = false
    private var text = ""

    fun onSpeechActivity(active: Boolean, nowMs: Long, heldVowel: Boolean = false) {
        microphonePauseAt = if (!active && speaking) nowMs else null
        speaking = active
        quietAt = if (active) null else nowMs
        this.heldVowel = !active && heldVowel
    }

    fun onTranscript(value: String, nowMs: Long) {
        if (value == text) return
        text = value
        if (!speaking) quietAt = nowMs
    }

    fun remainingSilenceMs(nowMs: Long): Long? {
        if (speaking) return null
        val started = quietAt ?: nowMs.also { quietAt = it }
        return (LiveConversationEndpointPolicy.silenceMs(text, heldVowel) - (nowMs - started)).coerceAtLeast(0)
    }
}
