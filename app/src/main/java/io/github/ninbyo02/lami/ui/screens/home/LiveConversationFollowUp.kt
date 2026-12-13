package io.github.ninbyo02.lami.ui.screens.home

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

// Whole-utterance forms for discussing the previous reply. No inferred device or camera commands.
private val LIVE_CONVERSATION_FOLLOW_UP = Regex(
    "(?:(?:じゃあ|では|それなら)[\\s、,]*)?(?:" +
        "(?:もう少し|もっと)[\\s、,]*(?:短く|詳しく|簡単に|分かりやすく|わかりやすく)(?:して|説明して|教えて|まとめて)?" +
        "|要点(?:だけ)?(?:を)?(?:教えて|まとめて)" +
        "|(?:さっき|今)の説明をもう一度(?:お願い(?:します)?|教えて|聞かせて|説明して)?" +
        "|それはどういう意味(?:ですか)?|(?:その)?(?:理由|具体例)(?:(?:も|を)?(?:教えて|挙げて)|は)|たとえば|例えば" +
        "|最初の条件で(?:予定を)?まとめて)(?:ください|下さい)?",
)
