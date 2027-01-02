package io.github.ninbyo02.lami.ui.screens.home

import android.database.sqlite.SQLiteException
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.github.ninbyo02.lami.sesame.SesameAction
import io.github.ninbyo02.lami.sesame.SesameChatRequest
import io.github.ninbyo02.lami.sesame.SesameLockState
import io.github.ninbyo02.lami.sesame.SesameOperationOutcome
import io.github.ninbyo02.lami.sesame.SesameOperationResult
import io.github.ninbyo02.lami.sesame.SesameRegistration
import io.github.ninbyo02.lami.sesame.SesameResultCardMetadata
import io.github.ninbyo02.lami.sesame.SesameSnapshot
import io.github.ninbyo02.lami.sesame.cardMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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
        assertEquals(listOf(fixture.confirmed.cardMetadata()), fixture.savedCards)
        assertTrue(fixture.handler.captureSuspended(12L))
        assertEquals(emptyList<String>(), fixture.liveSpeech)
        assertEquals(0, fixture.discarded)

        fixture.lifecycle.currentState = Lifecycle.State.RESUMED
        fixture.handler.deliverSavedReply()
        fixture.handler.completed(request, fixture.confirmed)
        fixture.handler.deliverSavedReply()

        assertEquals(listOf(fixture.confirmed.spokenMessage()), fixture.liveSpeech)
        assertEquals(0, fixture.discarded)
        assertTrue(fixture.historyFailures.isEmpty())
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

        assertEquals(listOf(fixture.confirmed.formatChatMessage()), fixture.historyFailures)
        assertEquals(listOf(null to fixture.confirmed.spokenMessage()), fixture.composerSpeech)
    }

    @Test
    fun liveStatusRecheckAlsoReadsTheResult() = runTest {
        val fixture = Fixture(this, sessionId = 12L)
        fixture.handler.completed(fixture.start(), fixture.confirmed)
        fixture.handler.refreshResult(7, checkNotNull(fixture.handler.liveResult).metadata)
        val request = checkNotNull(fixture.handler.active)
        assertEquals(SesameChatRequest.STATUS, request.entry.request)

        val status = fixture.confirmed.copy(operationId = "status", action = null, commandAttempted = false)
        fixture.handler.completed(request, status)

        assertEquals(listOf(fixture.confirmed.spokenMessage(), status.spokenMessage()), fixture.liveSpeech)
    }

    @Test
    fun anOldReceiptCanOnlyRefreshItsOwnChatAndTheMatchingRegistration() = runTest {
        val fixture = Fixture(this, sessionId = null)
        fixture.handler.completed(fixture.start(), fixture.confirmed)
        val metadata = checkNotNull(fixture.savedCards.single())

        fixture.handler.refreshResult(8, metadata)
        assertNull(fixture.handler.active)

        fixture.handler.refreshResult(7, metadata.copy(registrationRevision = "previous"))
        assertEquals(SesameChatRequest.OPEN, fixture.handler.active?.entry?.request)
    }

    @Test fun absentRegistrationCannotHandOffAWriteAndNewRegistrationDoesNotInheritIt() = runTest {
        val fixture = Fixture(this, sessionId = null)
        fixture.registered = null
        fixture.handler.readRegistration()
        assertTrue(fixture.handler.submit(SesameChatInput(7, null, "unregistered", "セサミを解錠して")))
        assertNull(fixture.handler.active)
        fixture.registered = SesameRegistration("セサミ", "test-device", "revision", true)
        fixture.handler.readRegistration()
        assertNull(fixture.handler.active)
        assertEquals(listOf(7), fixture.savedChats)
    }

    @Test fun anotherDeviceTurnDisarmsAnEarlierKeyClarification() = runTest {
        val fixture = Fixture(this, sessionId = null)
        fixture.registered = SesameRegistration("玄関", "test-device", "revision", true)
        fixture.handler.readRegistration()
        assertTrue(fixture.handler.submit(SesameChatInput(7, null, "key-desire", "玄関の鍵を開けたい")))
        assertTrue(fixture.handler.clarificationPending)
        fixture.handler.cancelClarificationForOtherDevice()
        assertFalse(fixture.handler.clarificationPending)
        assertFalse(fixture.handler.acceptsText("はい"))
        assertNull(fixture.handler.active)
    }

    private class Fixture(scope: CoroutineScope, private val sessionId: Long?) {
        private val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val lifecycle = owner.lifecycle.apply { currentState = Lifecycle.State.RESUMED }
        val savedChats = mutableListOf<Int>()
        val savedCards = mutableListOf<SesameResultCardMetadata?>()
        val liveSpeech = mutableListOf<String>()
        val composerSpeech = mutableListOf<Pair<Int?, String>>()
        var failHistory = false
        var discarded = 0
        val historyFailures = mutableListOf<String>()
        var registered: SesameRegistration? = SesameRegistration("セサミ", "test-device", "revision", canOperate = true)
        val handler = SesameChatConversation(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            lifecycle = lifecycle,
            createModel = { error("Direct key requests do not use a model") },
            saveReply = { input, _, metadata ->
                savedChats += input.chatId
                if (failHistory) throw SQLiteException("test write failure")
                savedCards += metadata
                23
            },
            speakComposerReply = { _, id, speech -> composerSpeech += id to speech },
            presentLiveCardReply = { _, speech -> liveSpeech += speech },
            beforeRequest = {},
            voiceSpeaking = { false },
            saveFailure = { historyFailures += it },
            loadRegistration = { registered },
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

        suspend fun start(): SesameChatDialogRequest {
            handler.readRegistration()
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
