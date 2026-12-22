package io.github.ninbyo02.lami.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantScreenContextTest {
    @Test fun explicitScreenQuestionsDoNotDependOnAReceivedScreenshot() {
        for (question in listOf("ラミィ、この画面を説明して", "いまの画面を見て", "画面を読んで", "表示中の内容を教えて", "今表示されている内容を説明して", "what is on my screen?")) {
            assertTrue(question, isAssistantScreenQuestion(question, allowContextual = false))
        }
    }

    @Test fun contextualReferencesUseTheScreenOnlyDuringAnAssistCapture() {
        for (question in listOf("このエラーの原因は？", "この設定はどういう意味？", "この商品について調べて", "この問題を解いて")) {
            assertTrue(question, isAssistantScreenQuestion(question, allowContextual = true))
            assertFalse(question, isAssistantScreenQuestion(question, allowContextual = false))
        }
    }

    @Test fun ordinaryCommandsAndScreenOptOutsDoNotUseAnImage() {
        for (question in listOf("今日の天気を教えて", "テレビの画面を明るくして", "この画面を閉じて", "スクリーンショットの撮り方は？", "画面は見ないで説明して", "『この画面を説明して』という言葉の意味は？")) {
            assertFalse(question, isAssistantScreenQuestion(question, allowContextual = true))
            assertFalse(question, shouldRequestAssistantScreen(question))
        }
        assertTrue(shouldRequestAssistantScreen(null))
        assertTrue(shouldRequestAssistantScreen("この画面を見て"))
    }

    @Test fun handoffIsSingleUseAndExpiresAndCannotBeReplacedByOldTicket() {
        var now = 1_000L
        val tickets = AssistantScreenTickets { now }
        val old = tickets.issue(null)
        val replacement = tickets.issue(null)
        tickets.discard(old)
        assertNull(tickets.consume(old))
        val screen = checkNotNull(tickets.consume(replacement))
        assertNull(screen.imageAt(now))
        assertNull(tickets.consume(replacement))
        val expired = tickets.issue(null)
        now += AssistantScreenTickets.TRANSFER_TIMEOUT_MS
        assertNull(tickets.consume(expired))
    }

    @Test fun screenIsOwnedByOnlyTheCurrentAssistantRequest() {
        val queue = IntegratedAssistantRequestQueue()
        val screen = AssistantScreenContext(null, 0L)
        val original = queue.request(autoSubmit = true, screen = screen)
        assertEquals(screen, queue.claim(original.id)?.screen)
        val fresh = queue.request(autoSubmit = true)
        assertFalse(queue.finish(original.id))
        assertNull(queue.claim(fresh.id)?.screen)
    }

}
