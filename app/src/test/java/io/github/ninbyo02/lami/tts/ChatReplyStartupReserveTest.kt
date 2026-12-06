package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChatReplyStartupReserveTest {
    @Test fun aCompleteShortReplyStartsWithoutAnArtificialReserve() = runTest {
        val presentation = ChatReplyAudioPresentation(-1L) {}
        presentation.startupReserveMillis = 650
        presentation.followingPhraseReady.complete(Unit)
        presentation.awaitStartupReserve()
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun aReadyFollowingPhraseReleasesSpeechBeforeTheMaximumReserve() = runTest {
        val presentation = ChatReplyAudioPresentation(-1L) {}
        presentation.startupReserveMillis = 650
        val waiting = async { presentation.awaitStartupReserve(); testScheduler.currentTime }
        runCurrent()
        advanceTimeBy(120)
        presentation.followingPhraseReady.complete(Unit)
        assertEquals(120L, waiting.await())
    }

    @Test fun missingFollowingTextCannotHoldTheOpeningIndefinitely() = runTest {
        val presentation = ChatReplyAudioPresentation(-1L) {}
        presentation.startupReserveMillis = 650
        val waiting = async { presentation.awaitStartupReserve(); testScheduler.currentTime }
        assertEquals(650L, waiting.await())
    }

    @Test fun ordinaryPcmWithoutAReserveStartsImmediately() = runTest {
        val presentation = ChatReplyAudioPresentation(-1L) {}
        presentation.awaitStartupReserve()
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun cachedOpeningStartsItsReserveWhenTheNextClauseActuallyBegins() = runTest {
        val presentation = ChatReplyAudioPresentation(-1L) {}
        presentation.startupReserveMillis = 650
        presentation.startupTextLeadMillis = 750
        val waiting = async { presentation.awaitStartupReserve(); testScheduler.currentTime }
        runCurrent()
        advanceTimeBy(200)
        presentation.followingPhraseStarted.complete(Unit)
        assertEquals(850L, waiting.await())
    }

    @Test fun cachedOpeningStillStartsPromptlyWhenTheNextTextIsAlreadyAvailable() = runTest {
        val presentation = ChatReplyAudioPresentation(-1L) {}
        presentation.startupReserveMillis = 650
        presentation.startupTextLeadMillis = 750
        presentation.followingPhraseStarted.complete(Unit)
        presentation.awaitStartupReserve()
        assertEquals(650L, testScheduler.currentTime)
    }

    @Test fun cachedOpeningIsReleasedByCompleteAudioAndCannotWaitForeverForText() = runTest {
        val ready = ChatReplyAudioPresentation(-1L) {}
        ready.startupReserveMillis = 650
        ready.startupTextLeadMillis = 750
        val waiting = async { ready.awaitStartupReserve(); testScheduler.currentTime }
        runCurrent()
        advanceTimeBy(75)
        ready.followingPhraseReady.complete(Unit)
        assertEquals(75L, waiting.await())
        val missing = ChatReplyAudioPresentation(-1L) {}
        missing.startupReserveMillis = 650
        missing.startupTextLeadMillis = 750
        val start = testScheduler.currentTime
        missing.awaitStartupReserve()
        assertEquals(1_400L, testScheduler.currentTime - start)
    }

    @Test fun cancellationStopsTheWaitWithoutCancellingSynthesisReadiness() = runTest {
        val presentation = ChatReplyAudioPresentation(-1L) {}
        presentation.startupReserveMillis = 650
        val waiting = async { presentation.awaitStartupReserve() }
        runCurrent()
        advanceTimeBy(100)
        waiting.cancelAndJoin()
        assertTrue(waiting.isCancelled)
        assertFalse(presentation.followingPhraseReady.isCancelled)
        assertTrue(presentation.followingPhraseReady.complete(Unit))
    }
}
