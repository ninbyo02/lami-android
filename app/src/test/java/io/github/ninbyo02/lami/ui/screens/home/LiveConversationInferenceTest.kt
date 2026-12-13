package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveConversationInferenceTest {
    private val oldEcho = "はい、承知しました。今後は質問への回答を話し言葉の短い一文で始め、最初の一文は句点で終えます。見出しや箇条書き、文字の装飾は一切使用しません。"

    private fun idleConfig() = ChatLiveConversationConfig(true, false, LiveConversationMicPreference.AUTO, { _, _, _ -> true })

    @Test fun aToolThatFinishesBeforeTheNextFrameDoesNotCauseAStartTimeout() = runTest {
        val completed = idleConfig().copy(answer = "点灯の送信要求を受け付けました。")
        assertTrue(awaitLiveConversationTurnAcknowledgment { completed })
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun aMissedBusyTransitionCanStillBeAcknowledgedByTheResult() = runTest {
        var config = idleConfig()
        val pending = async { awaitLiveConversationTurnAcknowledgment { config } }
        runCurrent()
        advanceTimeBy(20)
        config = config.copy(answer = "消灯の送信要求を受け付けました。")
        advanceUntilIdle()
        assertTrue(pending.await())
    }

    @Test fun anOperationErrorAcknowledgesTheTurnWithoutAddingARecognitionError() = runTest {
        var config = idleConfig()
        val pending = async { awaitLiveConversationTurnAcknowledgment { config } }
        runCurrent()
        config = config.copy(turnError = "家電の許可設定を確認してください。")
        advanceUntilIdle()
        assertTrue(pending.await())
    }

    @Test fun aMissingRequestStillTimesOut() = runTest {
        assertFalse(awaitLiveConversationTurnAcknowledgment { idleConfig() })
        assertEquals(3_000L, testScheduler.currentTime)
    }

    @Test fun aGreetingUsesOnlyItsUserTextWhileGuidanceUsesTheSystemRole() {
        val question = GenieXTurn("user", "こんにちは。いや", imagePath = "/test/camera.jpg")
        val turns = liveConversationGenieXTurns(listOf(question))
        assertEquals(listOf("system", "user"), turns.map { it.role })
        assertEquals(question.copy(imagePath = null), turns.last())
        assertTrue(turns.first().text.contains("挨拶には短く挨拶"))
        assertFalse(turns.last().text.contains("返答方法"))
    }

    @Test fun aPreviouslyPersistedStyleAcknowledgmentCannotBecomeFutureConversationContext() {
        val input = listOf(GenieXTurn("user", "こんにちは"), GenieXTurn("assistant", oldEcho),
            GenieXTurn("user", "こんにちは。いや", imagePaths = listOf("/test/current.jpg")))
        val turns = liveConversationGenieXTurns(input)
        assertEquals(listOf("system", "user"), turns.map { it.role })
        assertFalse(turns.any { it.text == oldEcho })
        assertTrue(turns.last().orderedImagePaths.isEmpty())
        assertTrue(turns.last().text.endsWith("こんにちは。いや"))
        assertEquals(oldEcho, input[1].text) // persisted history itself is untouched
    }

    @Test fun greetingsWithARealQuestionStillKeepTheCameraAndConversation() {
        for (text in listOf("こんにちは、この照明は何ですか", "もしもし、この照明は何ですか", "ありがとう。この製品を調べて", "何が写っていますか")) {
            assertFalse(isStandaloneLiveGreeting(text))
            val question = GenieXTurn("user", text, imagePath = "/test/camera.jpg")
            assertSame(question, liveConversationGenieXTurns(listOf(question)).last())
        }
        for (text in listOf("もしもし？", "こんにちは。いや", "こんにちは", "おはようございます。", "ありがとうございます！"))
            assertTrue(text, isStandaloneLiveGreeting(text))
    }

    @Test fun onlyAStandaloneMicrophoneCheckGetsTheDirectReply() {
        for (text in listOf("もしもし", "もしもし。", " もしもし！？\n")) {
            assertEquals(text, "はい、聞こえています。", liveMicrophoneCheckReply(text))
        }
        for (text in listOf("もしもし、明日の予定は？", "もしもし。照明を消して。", "「もしもし」と言って", "こんにちは")) {
            assertNull(text, liveMicrophoneCheckReply(text))
        }
    }

    @Test fun ordinaryAnswersAndExplicitQuestionsAboutWritingRulesRemainInTheConversation() {
        val explanation = "見出しは文章の区切りを示し、箇条書きは並列な項目に使います。"
        assertFalse(isLiveConversationGuidanceEcho(explanation))
        val input = listOf(GenieXTurn("user", "文章の書き方を教えて"), GenieXTurn("assistant", explanation),
            GenieXTurn("user", "短い一文で話すとは？"))
        assertEquals(input, liveConversationGenieXTurns(input).drop(1))
    }

    @Test fun theSystemGuidanceReservesRoomInsteadOfExpandingTheHistoryBudget() {
        val question = GenieXTurn("user", "こんにちは")
        val history = listOf(Message(chatId = 1, message = "古".repeat(2_900), isSendbyMe = true))
        val input = buildGenieXConversation(history, question, false, false,
            reservedContextCharacters = LIVE_CONVERSATION_INSTRUCTIONS.length)
        assertEquals(listOf(question), input)
        assertTrue(liveConversationGenieXTurns(input).sumOf { it.text.length } <= 3_000)
    }
}
