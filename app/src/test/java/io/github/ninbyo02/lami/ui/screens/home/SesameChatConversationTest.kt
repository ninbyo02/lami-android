package io.github.ninbyo02.lami.ui.screens.home

import android.database.sqlite.SQLiteException
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import io.github.ninbyo02.lami.sesame.SesameAction
import io.github.ninbyo02.lami.sesame.SesameChatRequest
import io.github.ninbyo02.lami.sesame.SesameLockState
import io.github.ninbyo02.lami.sesame.SesameOperationOutcome
import io.github.ninbyo02.lami.sesame.SesameOperationResult
import io.github.ninbyo02.lami.sesame.SesameRegistration
import io.github.ninbyo02.lami.sesame.SesameSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SesameChatConversationTest {
    @Test
    fun confirmedOperationIsReadOnceWhenTheSameConversationResumes() = runTest {
        val fixture = Fixture(this, sessionId = 12L)
        val request = fixture.start()
        fixture.lifecycle.currentState = Lifecycle.State.STARTED
        fixture.handler.completed(request, fixture.confirmed)
        assertEquals(listOf(7), fixture.savedChats)
        assertTrue(fixture.handler.captureSuspended(12L))
        assertEquals(emptyList<String>(), fixture.liveSpeech)
        assertEquals(0, fixture.discarded)

        fixture.lifecycle.currentState = Lifecycle.State.RESUMED
        fixture.handler.deliverSavedReply()
        fixture.handler.completed(request, fixture.confirmed)
        fixture.handler.deliverSavedReply()

        assertEquals(listOf(fixture.confirmed.spokenMessage()), fixture.liveSpeech)
        assertEquals(0, fixture.discarded)
        assertEquals(0, fixture.historyFailures)
    }

    @Test
    fun resumedResultCannotBeSpokenInAnotherChat() = runTest {
        val fixture = Fixture(this, sessionId = 12L)
        val request = fixture.start()
        fixture.lifecycle.currentState = Lifecycle.State.STARTED
        fixture.handler.completed(request, fixture.confirmed)
        fixture.handler.updateOwner(8, 13L, "model")
        fixture.lifecycle.currentState = Lifecycle.State.RESUMED
        fixture.handler.deliverSavedReply()

        assertEquals(listOf(7), fixture.savedChats)
        assertEquals(emptyList<String>(), fixture.liveSpeech)
        assertEquals(1, fixture.discarded)
        assertFalse(fixture.handler.busy)
    }

    @Test
    fun historyFailureKeepsTheConfirmedResultAndComposerReadAloud() = runTest {
        val fixture = Fixture(this, sessionId = null)
        fixture.failHistory = true
        fixture.handler.completed(fixture.start(), fixture.confirmed)

        assertEquals(SesameOperationOutcome.CONFIRMED, fixture.handler.lastResult?.result?.displayOutcome)
        assertEquals(listOf(null to fixture.confirmed.spokenMessage()), fixture.composerSpeech)
        assertEquals(1, fixture.historyFailures)
    }

    @Test
    fun liveStatusRecheckAlsoReadsTheResult() = runTest {
        val fixture = Fixture(this, sessionId = 12L)
        fixture.handler.completed(fixture.start(), fixture.confirmed)
        fixture.handler.refreshResult()
        val request = checkNotNull(fixture.handler.active)
        assertEquals(SesameChatRequest.STATUS, request.entry.request)

        val status = fixture.confirmed.copy(operationId = "status", action = null, commandAttempted = false)
        fixture.handler.completed(request, status)

        assertEquals(listOf(fixture.confirmed.spokenMessage(), status.spokenMessage()), fixture.liveSpeech)
    }

    private class Fixture(scope: CoroutineScope, private val sessionId: Long?) {
        private val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val lifecycle = owner.lifecycle.apply { currentState = Lifecycle.State.RESUMED }
        val savedChats = mutableListOf<Int>()
        val liveSpeech = mutableListOf<String>()
        val composerSpeech = mutableListOf<Pair<Int?, String>>()
        var failHistory = false
        var discarded = 0
        var historyFailures = 0
        val handler = SesameChatConversation(
            context = ApplicationProvider.getApplicationContext(),
            scope = scope,
            lifecycle = lifecycle,
            createModel = { error("Direct key requests do not use a model") },
            saveReply = { input, _ ->
                savedChats += input.chatId
                if (failHistory) throw SQLiteException("test write failure")
                23
            },
            speakComposerReply = { _, id, speech -> composerSpeech += id to speech },
            speakLiveCardReply = { liveSpeech += it },
            beforeRequest = {},
            voiceSpeaking = { false },
            saveFailure = { historyFailures++ },
        ).apply { updateOwner(7, sessionId, "model") }

        val confirmed = SesameOperationResult(
            operationId = "operation",
            registration = SesameRegistration("セサミ", "test-device", "revision", canOperate = true),
            action = SesameAction.LOCK,
            outcome = SesameOperationOutcome.CONFIRMED,
            snapshot = SesameSnapshot(SesameLockState.LOCKED, null, null, 1_000L, 1_000L),
            completedAtMs = 1_000L,
            commandAttempted = true,
            safeMessage = "",
        )

        fun start(): SesameChatDialogRequest {
            assertTrue(handler.submit(SesameChatInput(
                chatId = 7,
                sessionId = sessionId,
                turnId = "turn",
                text = "セサミを施錠して",
                voice = sessionId != null,
                onReply = { _, speech -> if (sessionId != null) liveSpeech += speech },
                onDiscard = { discarded++ },
            )))
            return checkNotNull(handler.active)
        }
    }
}
