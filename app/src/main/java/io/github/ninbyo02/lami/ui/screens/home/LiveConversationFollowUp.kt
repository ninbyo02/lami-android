package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer

internal const val LIVE_CONVERSATION_FOLLOW_UP_MS = 8_000L

/** A completed chat reply can open one slot for a spoken follow-up. Main-thread confined. */
internal class LiveConversationFollowUp(
    private val clock: () -> Long,
    previousReply: LiveMemoryTurn? = null,
) {
    private var reply = previousReply
    private var closed = previousReply != null
    private var openedAt: Long? = null

    fun observe(completedReply: LiveMemoryTurn?, ready: Boolean) {
        if (reply !== completedReply) {
            reply = completedReply
            closed = false
            openedAt = null
        }
        if (ready && !closed && reply != null && openedAt == null) openedAt = clock()
    }

    fun atSpeechStart(): LiveMemoryTurn? =
        reply?.takeIf { openedAt?.let { opened -> clock() - opened in 0L until LIVE_CONVERSATION_FOLLOW_UP_MS } == true }

    fun accepts(startedUnder: LiveMemoryTurn?): Boolean = startedUnder != null && startedUnder === reply && !closed

    fun close() {
        closed = true
        openedAt = null
    }
}

internal fun isLiveConversationFollowUp(text: String): Boolean = LIVE_CONVERSATION_FOLLOW_UP.matches(
    text.trimEnd { it.isWhitespace() || it in "。.!?" },
)

/** Omission of the lead-in can confirm a complete primary request from the same caller. */
internal fun liveFollowUpRetryConfirmsPrimary(primary: String, isolated: String): Boolean {
    val requested = FULL_FOLLOW_UP_REVISION.matchEntire(followUpRevisionText(primary))?.groupValues?.get(1)
        ?: return false
    val heard = BARE_FOLLOW_UP_REVISION.matchEntire(followUpRevisionText(isolated))?.groupValues?.get(1)
        ?: return false
    return followUpRevisionMeaning(requested) == followUpRevisionMeaning(heard)
}

/** A complete revision directive can omit its lead-in once the isolated caller is verified. */
internal fun liveIsolatedRevisionDirective(text: String): String? =
    followUpRevisionText(text).takeIf(ISOLATED_REVISION_DIRECTIVE::matches)

private fun followUpRevisionText(text: String) =
    Normalizer.normalize(text, Normalizer.Form.NFKC).trim()
        .trimEnd { it.isWhitespace() || it in "。.!?" }

private fun followUpRevisionMeaning(word: String) = when (word) {
    "みじかく" -> "短く"
    "くわしく" -> "詳しく"
    "かんたんに" -> "簡単に"
    "わかりやすく" -> "分かりやすく"
    else -> word
}

private const val FOLLOW_UP_CONNECTOR = "(?:(?:じゃあ|では|それなら)[\\s、,]*)?"
private const val FOLLOW_UP_REVISION_LEAD_IN = "(?:もう少し|もうすこし|もっと)[\\s、,]*"
private const val FOLLOW_UP_POLITE_END = "(?:ください|下さい|くれ(?:る|ますか)?|もら(?:える|えますか|ってもいい)?|ほしい|欲しい|お願いします)?"
private const val FOLLOW_UP_REVISION_KIND = "(短く|みじかく|詳しく|くわしく|簡単に|かんたんに|分かりやすく|わかりやすく)"
private const val FOLLOW_UP_REVISION_VERB = "(?:して|せえ|せい|せよ|説明(?:して)?|教えて|まとめて)"
private const val FOLLOW_UP_REVISION = "$FOLLOW_UP_REVISION_KIND$FOLLOW_UP_REVISION_VERB?"
private val FULL_FOLLOW_UP_REVISION = Regex("$FOLLOW_UP_CONNECTOR$FOLLOW_UP_REVISION_LEAD_IN$FOLLOW_UP_REVISION$FOLLOW_UP_POLITE_END")
private val BARE_FOLLOW_UP_REVISION = Regex("$FOLLOW_UP_REVISION$FOLLOW_UP_POLITE_END")
private val ISOLATED_REVISION_DIRECTIVE = Regex("$FOLLOW_UP_REVISION_KIND$FOLLOW_UP_REVISION_VERB$FOLLOW_UP_POLITE_END")

// Whole-utterance forms for discussing the previous reply. No inferred device or camera commands.
private val LIVE_CONVERSATION_FOLLOW_UP = Regex(
    "$FOLLOW_UP_CONNECTOR(?:" +
        "$FOLLOW_UP_REVISION_LEAD_IN$FOLLOW_UP_REVISION$FOLLOW_UP_POLITE_END" +
        "|(?:要点|ようてん)(?:(?:だけ)?(?:を)?(?:教えて|まとめて)$FOLLOW_UP_POLITE_END|だけ|は)" +
        "|(?:さっき|今)の説明をもう(?:一度|いちど)(?:お願い(?:します)?|教えて|聞かせて|説明して)?$FOLLOW_UP_POLITE_END" +
        "|(?:それは|これは)?どういう意味(?:ですか|でしょうか|か)?" +
        "|(?:その)?(?:理由|具体例)(?:(?:も|を)?(?:教えて|挙げて|あげて)$FOLLOW_UP_POLITE_END|は)|たとえば|例えば" +
        "|最初の条件で(?:予定を)?まとめて$FOLLOW_UP_POLITE_END)",
)
