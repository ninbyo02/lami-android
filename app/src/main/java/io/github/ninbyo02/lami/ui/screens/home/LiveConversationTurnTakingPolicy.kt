package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer
import java.util.Locale

internal enum class LiveSpeechIntent { IGNORE, BACKCHANNEL, STOP, REQUEST }
internal enum class LiveSpeechAddress { NONE, EXPLICIT, FOLLOW_UP }

internal data class LiveSpeechDecision(
    val intent: LiveSpeechIntent,
    val text: String = "",
    val interrupt: Boolean = false,
    val explicitStop: Boolean = false,
    val address: LiveSpeechAddress = LiveSpeechAddress.NONE,
)

/** One capture owns its overlap evidence, even if playback finishes before the final ASR result. */
internal class LiveConversationTurnTakingPolicy {
    private var replyObserved = false
    private var playbackObserved = false
    private var unsafePlaybackObserved = false
    private var heardBackchannel = false
    private val spoken = ArrayDeque<String>()

    fun observe(replyActive: Boolean, speaking: Boolean, duplexSafe: Boolean, playbackText: String?) {
        replyObserved = replyObserved || replyActive || speaking
        if (!speaking) return
        playbackObserved = true
        unsafePlaybackObserved = unsafePlaybackObserved || !duplexSafe
        val text = liveSpeechWords(playbackText.orEmpty()).takeLast(4_000)
        if (text.isNotEmpty() && spoken.lastOrNull() != text) {
            if (spoken.size == 4) spoken.removeFirst()
            spoken.addLast(text)
        }
    }

    fun onMicrophoneSpeechStart() {
        heardBackchannel = false
    }

    private fun isPlaybackEcho(words: String): Boolean = playbackObserved && words.length >= 2 && spoken.any {
        words in it || it.length >= 8 && it in words
    }

    /** An interim question can yield playback. Only the recognizer's final result can become a request. */
    fun interimQuestion(text: String, requireAddress: Boolean): String? {
        val question = liveSpeechConversationQuestion(liveSpeechPrefix(text)) ?: return null
        val decision = decide(text, final = true, requireAddress = requireAddress)
        return question.takeIf {
            decision.intent == LiveSpeechIntent.REQUEST && decision.interrupt &&
                !decision.explicitStop && decision.address == LiveSpeechAddress.NONE
        }
    }

    fun decide(
        text: String,
        final: Boolean,
        requireAddress: Boolean,
        followUpMode: Boolean = false,
        followUpInTime: Boolean = false,
    ): LiveSpeechDecision {
        val original = liveSpeechPrefix(text)
        val addressed = LIVE_SPEECH_ADDRESS.find(original)
        val content = (addressed?.let { original.drop(it.value.length) } ?: original).trimStart(' ', '、', ',', '。')
        val words = liveSpeechWords(content)
        if (words.isEmpty()) return LiveSpeechDecision(LiveSpeechIntent.IGNORE)
        // AEC availability is necessary for speaker overlap, not proof that every echo was removed.
        if (unsafePlaybackObserved) return LiveSpeechDecision(LiveSpeechIntent.IGNORE)
        val echo = isPlaybackEcho(words)
        if (replyObserved) {
            val kana = liveAcknowledgmentKana(words)
            if (LIVE_USER_BACKCHANNEL.matches(kana)) {
                heardBackchannel = true
                return LiveSpeechDecision(if (echo) LiveSpeechIntent.IGNORE else LiveSpeechIntent.BACKCHANNEL)
            }
            if (!echo && !final && LIVE_USER_BACKCHANNEL_WORDS.any { it.startsWith(kana) }) {
                return LiveSpeechDecision(LiveSpeechIntent.BACKCHANNEL)
            }
            // The recognizer can join an acknowledgment to part of our current audio.
            val prefix = LIVE_USER_BACKCHANNEL.find(kana)
            if (prefix != null) {
                val tail = words.drop(prefix.value.length)
                if (tail.length >= 4 && isPlaybackEcho(tail)) return LiveSpeechDecision(LiveSpeechIntent.IGNORE)
            }
        }
        if (echo || LIVE_ONLY_FILLER.matches(words)) return LiveSpeechDecision(LiveSpeechIntent.IGNORE)

        val separator = LIVE_SPEECH_SEPARATOR.find(content)
        val command = if (replyObserved && separator != null &&
            isLiveUserBackchannel(liveSpeechWords(content.take(separator.range.first)))) {
            content.drop(separator.range.last + 1)
        } else content
        val stop = LIVE_SPEECH_STOP.find(command)
        val remainder = stop?.let { command.drop(it.value.length).trimStart(' ', '、', ',', '。') }
        val onlyStop = stop != null && liveSpeechWords(remainder.orEmpty()).isEmpty()
        if (stop != null && command != content && isPlaybackEcho(liveSpeechWords(command))) {
            return LiveSpeechDecision(LiveSpeechIntent.IGNORE)
        }
        // One brief burst can be revised from an acknowledgment to an isolated stop word.
        // Another burst, a full command or the final result can still provide an explicit stop.
        if (!final && playbackObserved && heardBackchannel && addressed == null && command == content && onlyStop) {
            return LiveSpeechDecision(LiveSpeechIntent.IGNORE)
        }
        if (onlyStop) {
            if (requireAddress && followUpMode && addressed == null) return LiveSpeechDecision(LiveSpeechIntent.IGNORE)
            return LiveSpeechDecision(LiveSpeechIntent.STOP, interrupt = replyObserved, explicitStop = true)
        }
        if (requireAddress && addressed == null) {
            return if (followUpMode && followUpInTime && final && !replyObserved && isLiveConversationFollowUp(content)) {
                LiveSpeechDecision(LiveSpeechIntent.REQUEST, content, address = LiveSpeechAddress.FOLLOW_UP)
            } else LiveSpeechDecision(LiveSpeechIntent.IGNORE)
        }

        if (final && liveAcknowledgmentKana(words) == "うん" && !content.trimEnd().endsWith('?')) {
            return LiveSpeechDecision(LiveSpeechIntent.BACKCHANNEL)
        }

        val correction = LIVE_SPEECH_CORRECTION.containsMatchIn(content)
        if (playbackObserved && stop == null && !correction && words.length < 4 &&
            !LIVE_SHORT_REQUEST.matches(words) && !content.trimEnd().endsWith('?')) {
            return LiveSpeechDecision(LiveSpeechIntent.IGNORE)
        }
        val explicitInterruption = stop != null || correction || addressed != null
        if (!final) return if (replyObserved && explicitInterruption) {
            LiveSpeechDecision(LiveSpeechIntent.STOP, interrupt = true, explicitStop = stop != null)
        } else LiveSpeechDecision(LiveSpeechIntent.IGNORE)
        return LiveSpeechDecision(LiveSpeechIntent.REQUEST, remainder ?: content, interrupt = replyObserved,
            explicitStop = stop != null, address = if (addressed != null) LiveSpeechAddress.EXPLICIT else LiveSpeechAddress.NONE)
    }
}

internal fun liveSpeechWords(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

internal fun liveSpeechHasAddress(value: String): Boolean = LIVE_SPEECH_ADDRESS.containsMatchIn(liveSpeechPrefix(value))

internal fun liveSpeechHasAddressedQuestion(value: String): Boolean {
    val text = liveSpeechPrefix(value)
    val address = LIVE_SPEECH_ADDRESS.find(text) ?: return false
    return liveSpeechConversationQuestion(text.drop(address.value.length)) != null
}

private fun liveSpeechConversationQuestion(content: String): String? {
    val question = content.trimEnd { it.isWhitespace() || it in "。.!?" }
    if (question.length < 4 || LIVE_INTERIM_QUESTION_BREAK.containsMatchIn(question)) return null
    val asksForExplanation = LIVE_INTERIM_EXPLANATION_END.containsMatchIn(question)
    val asksAQuestion = LIVE_INTERIM_QUESTION_END.containsMatchIn(question) ||
        LIVE_INTERIM_QUESTION_WORD.containsMatchIn(question) && (content.endsWith('?') || question.endsWith("なの"))
    return question.takeIf { asksForExplanation || asksAQuestion }
}

internal fun liveBackgroundSearchStopCommand(value: String, onlySearchIsActive: Boolean): Boolean {
    val command = liveSpeechPrefix(value).replaceFirst(LIVE_SPEECH_ADDRESS, "")
        .trimEnd { it.isWhitespace() || it in "。.!！" }
    return LIVE_SEARCH_CANCEL.matches(command) || onlySearchIsActive && LIVE_SPEECH_STOP.matches(command)
}

internal fun liveCalendarReadStopCommand(value: String): Boolean {
    val command = liveSpeechPrefix(value).replaceFirst(LIVE_SPEECH_ADDRESS, "")
        .trimEnd { it.isWhitespace() || it in "。.!！" }.filterNot(Char::isWhitespace)
    return LIVE_CALENDAR_READ_CANCEL.matches(command)
}

internal fun liveReadingResumeCommand(value: String): Boolean {
    val command = liveSpeechPrefix(value).replaceFirst(LIVE_SPEECH_ADDRESS, "")
        .trimEnd { it.isWhitespace() || it in "。.!！" }.filterNot(Char::isWhitespace)
    return LIVE_READING_RESUME.matches(command)
}

private fun liveSpeechPrefix(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .trim().replaceFirst(LIVE_SPEECH_FILLER, "")

internal val LIVE_SPEECH_ADDRESS = Regex("(?i)^(?:ねえ[\\s、,。]*)?(?:ラミィ|ラミー|らみぃ|らみー|lami|(?:ラミ|らみ)(?=ちゃん|[\\s、,。]|$))(?:ちゃん)?[\\s、,。]*")
private val LIVE_READING_RESUME = Regex(
    "(?:(?:読み上げの)?(?:続き|つづき)(?:を|から)?(?:読んで|よんで|読み上げて)|読み上げ(?:を)?再開して)(?:ください|下さい)?",
)
private val LIVE_SEARCH_CANCEL = Regex("検索(?:を|は)?(?:止めて|やめて|中止して|キャンセルして)(?:ください|下さい)?")
private val LIVE_CALENDAR_READ_CANCEL = Regex(
    "(?:予定|スケジュール|(?i:Google)?カレンダー)(?:の)?(?:確認|照会|読み取り)(?:を|は)?" +
        "(?:やめて|止めて|辞めて|中止して|キャンセルして)(?:ください|下さい)?",
)
internal val LIVE_SPEECH_CORRECTION = Regex("^(?:違う|ちがう|そうじゃなく(?:て)?|訂正(?:して)?|ううん|いや(?=[\\s、,。0-9]|$))")
internal val LIVE_SPEECH_STOP = Regex("^(?:(?:ちょっと)?待って(?!る|いる|いた|います)(?:ください|下さい)?|ストップ(?:して)?|(?:説明|話|読み上げ|検索)(?:を|は)?(?:止めて|やめて|中止して)|止めて|やめて|止まって|黙って)[\\s、,。!！]*")
private val LIVE_USER_BACKCHANNEL_WORDS = listOf(
    "うん", "うーん", "ううん", "うぅん", "んー", "ん", "はい", "ええ", "へえ", "へぇ", "へー", "ほう", "なるほど",
    "そっか", "そうか", "そうなんだ", "そうですね", "そうだね", "そうそう", "そう", "いや",
)
private val LIVE_USER_BACKCHANNEL = Regex("^(?:(?:${LIVE_USER_BACKCHANNEL_WORDS.sortedByDescending { it.length }.joinToString("|")})(?:ねえ|なあ|ね)?)+")
private fun liveAcknowledgmentKana(words: String): String = buildString(words.length) {
    for (letter in words) append(if (letter in 'ァ'..'ヶ') letter - 0x60 else letter)
}
internal fun isLiveUserBackchannel(words: String): Boolean = LIVE_USER_BACKCHANNEL.matches(liveAcknowledgmentKana(words))
private val LIVE_SHORT_REQUEST = Regex("なぜ|なんで|いつ|どこ|なに|何|だれ|誰|どれ|何時|いくら|見せて|消して|出して|押して|切って|つけて")
private val LIVE_SPEECH_SEPARATOR = Regex("[\\s、,。]+")
private val LIVE_SPEECH_FILLER = Regex("^(?:(?:えーと|ええと|えっと|あの|その)[\\s、,。]+)+")
private val LIVE_ONLY_FILLER = Regex("(?:えーと|ええと|えっと|あの|その|うーん)")
private val LIVE_INTERIM_QUESTION_BREAK = Regex("[。.!?「」『』（）()\\\"“”]")
private val LIVE_INTERIM_EXPLANATION_END = Regex(
    "(?:教えて|説明して|要約して|解説して)(?:くれますか|もらえますか|ください(?:ますか)?|下さい)?$",
)
private val LIVE_INTERIM_QUESTION_WORD = Regex("何|なに|なんで|なぜ|どう|どこ|どれ|どちら|誰|だれ|いつ|いくつ|いくら")
private val LIVE_INTERIM_QUESTION_END = Regex("(?:ですか|ますか|でしょうか|だっけ|どういう意味|どうして|なぜ)$")
