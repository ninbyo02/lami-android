package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer

/** One reaction per spoken boundary; the cooldown and phrase history survive microphone restarts. */
internal class LiveConversationBackchannelPolicy {
    private var listening = false
    private var speaking = false
    private var heardSpeech = false
    private var pauseAt: Long? = null
    private var heldVowelPause = false
    private var text = ""
    private var transcript = ""
    private var reactedText = ""
    private var reactionPrefix = ""
    private var reactedLength = 0
    private var lastReactionAt: Long? = null
    private var lastPhrase: String? = null

    fun beginUtterance() {
        listening = true
        speaking = false
        heardSpeech = false
        pauseAt = null
        heldVowelPause = false
        text = ""
        transcript = ""
        reactedText = ""
        reactionPrefix = ""
        reactedLength = 0
    }

    fun finishUtterance() {
        listening = false
        pauseAt = null
    }

    fun onTranscript(value: String) {
        // Long/malformed partials never make an old, truncated sentiment look current.
        transcript = if (value.length <= MAX_TRANSCRIPT_CHARACTERS) Normalizer.normalize(value, Normalizer.Form.NFKC) else ""
        text = transcript.filter { it.isLetterOrDigit() }
    }

    private fun content(prefix: String = reactedText): LiveBackchannelContent {
        if (!text.startsWith(prefix)) return LiveBackchannelContent.NOD_ONLY
        var remaining = prefix.length
        var start = 0
        while (remaining > 0 && start < transcript.length) {
            if (transcript[start++].isLetterOrDigit()) remaining--
        }
        return liveBackchannelContent(transcript.substring(start), transcript)
    }

    fun preparationPhrases(): List<String> = if (text.isEmpty()) LIVE_BACKCHANNEL_OPENING_PHRASES else
        content().let { it.preferred + it.fallback }

    fun permitsPhrase(phrase: String): Boolean = content(reactionPrefix).let { phrase in it.preferred || phrase in it.fallback }

    fun onSpeechActivity(active: Boolean, nowMs: Long, heldVowel: Boolean = false) {
        if (!listening) return
        val wasSpeaking = speaking
        speaking = active
        if (active) {
            heardSpeech = true
            pauseAt = null
            heldVowelPause = false
        } else if (heardSpeech && wasSpeaking) {
            pauseAt = nowMs
            heldVowelPause = heldVowel
        }
    }

    fun boundaryDelayMs(nowMs: Long): Long? {
        val pause = pauseAt ?: return null
        if (!listening || speaking || nowMs - pause > MAX_PAUSE_MS) return null
        return (MIN_PAUSE_MS - (nowMs - pause)).coerceAtLeast(0)
    }

    /** A missing/slow voice still produces a nod; it never queues speech for a later boundary. */
    fun takeReaction(nowMs: Long, availablePhrases: Set<String>): Reaction? {
        val pause = pauseAt ?: return null
        if (!listening || speaking || nowMs - pause !in MIN_PAUSE_MS..MAX_PAUSE_MS) return null
        if (text.length - reactedLength < MIN_NEW_CHARACTERS) return null
        if (lastReactionAt?.let { nowMs - it < COOLDOWN_MS } == true) return null
        val context = content()
        fun choose(pool: List<String>): String? {
            val previous = pool.indexOf(lastPhrase)
            return pool.indices.asSequence().map { pool[(previous + it + 1) % pool.size] }
                .firstOrNull { it != lastPhrase && it in availablePhrases }
        }
        val phrase = if (heldVowelPause) null else choose(context.preferred) ?: choose(context.fallback)
        reactedLength = text.length
        reactionPrefix = reactedText
        reactedText = text
        pauseAt = null
        lastReactionAt = nowMs
        if (phrase != null) lastPhrase = phrase
        return Reaction(phrase)
    }

    data class Reaction(val phrase: String?)

    companion object {
        const val MIN_PAUSE_MS = 320L
        const val MAX_PAUSE_MS = 900L
        const val COOLDOWN_MS = 6_000L
        private const val MIN_NEW_CHARACTERS = 8
        private const val MAX_TRANSCRIPT_CHARACTERS = 2_000
    }
}
