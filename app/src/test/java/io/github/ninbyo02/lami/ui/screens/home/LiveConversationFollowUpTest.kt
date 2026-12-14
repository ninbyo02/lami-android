package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LiveConversationFollowUpTest {
    @Test fun conciseFollowUpsStillNeedACompleteConversationalIntent() {
        for (request in listOf("もう少し詳しく説明", "もっと詳しく説明してくれ", "もっと詳しくせえ", "もう少し短くまとめてもらえる",
            "どういう意味ですか？", "要点だけ", "その具体例をあげてください")
        ) {
            assertTrue(request, isLiveConversationFollowUp(request.replace('？', '?')))
        }
        for (fragment in listOf("もう少し", "もっと", "要点", "どういう", "もう少し右",
            "もう少し待って", "もっと詳しく説明して、テレビをつけて")
        ) {
            assertFalse(fragment, isLiveConversationFollowUp(fragment))
        }
    }

    @Test fun theWindowStartsAfterTheReplyAndUsesTheBeginningOfTheUtterance() {
        var now = 100L
        val window = LiveConversationFollowUp({ now })
        val answer = LiveMemoryTurn("")
        window.observe(answer, ready = false)
        now += 15_000 // Inference and playback take longer than the follow-up window.
        assertNull(window.atSpeechStart())

        window.observe(answer, ready = true)
        assertSame(answer, window.atSpeechStart())
        now += LIVE_CONVERSATION_FOLLOW_UP_MS - 1
        val inTime = window.atSpeechStart()
        assertSame(answer, inTime)
        now++
        window.observe(answer, ready = true)
        assertNull(window.atSpeechStart())
        assertTrue(window.accepts(inTime))
    }

    @Test fun anEarlierReplyCannotReopenOnRestartOrSupplyALateResult() {
        var now = 100L
        val previous = LiveMemoryTurn("")
        val window = LiveConversationFollowUp({ now }, previous)
        window.observe(previous, ready = true)
        assertNull(window.atSpeechStart())
        val next = LiveMemoryTurn("")
        window.observe(next, ready = true)
        val onset = window.atSpeechStart()
        assertSame(next, onset)

        window.close()
        window.observe(next, ready = true)
        assertNull(window.atSpeechStart())
        assertFalse(window.accepts(onset))
        now++
        window.observe(LiveMemoryTurn("new"), ready = true)
        assertNotNull(window.atSpeechStart())
        assertFalse(window.accepts(onset))
        window.observe(null, ready = true)
        assertNull(window.atSpeechStart())
    }

    @Test fun onlyAnOwnedCompletedChatReplyCanProvideAWindow() {
        val memory = LiveConversationMemory { 100L }
        val scope = LiveMemoryScope(1, 2, "model")
        val remote = memory.prepare(scope, "照明をオンにして", emptyList())
        memory.markRemote(remote.turn)
        assertNull(memory.complete(remote.turn, "送信しました。"))
        val search = memory.prepare(scope, "この照明のメーカーを教えて", emptyList())
        assertNotNull(search.search)
        assertNull(memory.complete(search.turn, "候補があります。"))
        val greeting = memory.prepare(scope, "もしもし", emptyList())
        assertNull(memory.complete(greeting.turn, "はい、聞こえています。"))
        val stopped = memory.prepare(scope, "朝の支度の工夫を教えて", emptyList())
        memory.interrupt(stopped.turn)
        assertNull(memory.complete(stopped.turn, "遅れて届いた回答。"))
        val chat = memory.prepare(scope, "散歩のコツを教えて", emptyList())
        assertSame(chat.turn, memory.complete(chat.turn, "近所を5分から始めましょう。"))
    }
}
