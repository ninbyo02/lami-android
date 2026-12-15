package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveOpeningPcmTest {
    private val voice = Any()
    private val source = Any()
    private val phrase = "わかりました。"
    private val signature = "voice:5:speed:1:seed:42"

    @Test fun completedAudioIsCopiedAndTransferredOnlyOnceAndSurvivesCandidateCleanup() = runTest {
        val events = mutableListOf<String>()
        val emitted = mutableListOf<FloatArray>()
        var cancels = 0
        val candidate = LiveOpeningPcmPreparation(voice, 1, { 0L }, events::add)
        candidate.attachCancellation { cancels++ }
        val native = floatArrayOf(0.1f, -0.2f, 0.3f)
        candidate.append(native)
        native.fill(0.9f)
        assertTrue(candidate.complete(source, phrase, signature))
        assertTrue(emitted.isEmpty())

        val committed = checkNotNull(candidate.commit(voice))
        candidate.close() // PreparedLiveReply.consume always closes its original owner.
        assertNull(candidate.commit(voice))
        assertTrue(committed.replay(source, phrase, signature, emitted::add))
        assertArrayEquals(floatArrayOf(0.1f, -0.2f, 0.3f), emitted.single(), 0f)
        assertFalse(committed.replay(source, phrase, signature, emitted::add))
        committed.close()
        assertEquals(0, cancels)
        assertFalse(events.contains("tts_pcm_preparation_discarded"))
    }

    @Test fun takingAnIncompleteCandidateNeverWaitsAndRevokesLateCallbacks() = runTest {
        var cancels = 0
        val events = mutableListOf<String>()
        val candidate = LiveOpeningPcmPreparation(voice, 2, { 0L }, events::add)
        candidate.attachCancellation { cancels++ }
        candidate.append(floatArrayOf(0.1f))
        assertNull(candidate.commit(voice))
        candidate.append(floatArrayOf(0.2f))
        assertFalse(candidate.complete(source, phrase, signature))
        assertNull(candidate.commit(voice))
        candidate.close()
        assertEquals(1, cancels)
        assertEquals(1, events.count { it == "tts_pcm_preparation_discarded" })
    }

    @Test fun anotherVoiceCannotTakeEvenIdenticalText() = runTest {
        var cancelled = false
        val candidate = ready()
        candidate.attachCancellation { cancelled = true }
        assertNull(candidate.commit(Any()))
        assertTrue(cancelled)
        assertNull(candidate.commit(voice))
    }

    @Test fun changedSessionPhraseOrSynthesisSettingsDiscardWithoutEmittingOrMatchingALaterPhrase() = runTest {
        data class Attempt(val source: Any, val text: String, val signature: String?)
        for (attempt in listOf(
            Attempt(Any(), phrase, signature),
            Attempt(source, phrase + "違います。", signature),
            Attempt(source, phrase, "voice:5:speed:1.04:seed:42"),
            Attempt(source, phrase, null),
        )) {
            val committed = checkNotNull(ready().commit(voice))
            val emitted = mutableListOf<FloatArray>()
            assertFalse(committed.replay(attempt.source, attempt.text, attempt.signature, emitted::add))
            assertTrue(emitted.isEmpty())
            assertFalse(committed.replay(source, phrase, signature, emitted::add))
        }
    }

    @Test fun invalidSilentOrOversizeAudioCannotBecomeAPlaybackCapability() = runTest {
        for (blocks in listOf(
            listOf(floatArrayOf(Float.NaN)),
            listOf(floatArrayOf(Float.POSITIVE_INFINITY)),
            listOf(floatArrayOf(1.01f)),
            listOf(FloatArray(4)),
            listOf(FloatArray(5) { 0.1f }),
            listOf(FloatArray(3) { 0.1f }, FloatArray(2) { 0.2f }),
            emptyList(),
        )) {
            val events = mutableListOf<String>()
            val candidate = LiveOpeningPcmPreparation(voice, 3, { 0L }, events::add, maxSamples = 4)
            blocks.forEach(candidate::append)
            assertFalse(candidate.complete(source, phrase, signature))
            assertNull(candidate.commit(voice))
            assertEquals(1, events.count { it == "tts_pcm_preparation_discarded" })
        }
    }

    @Test fun tooManyTinyCallbacksAreBoundedAsWellAsSampleCount() = runTest {
        val candidate = LiveOpeningPcmPreparation(voice, 4, { 0L }, maxSamples = 100)
        repeat(33) { candidate.append(floatArrayOf(0.1f)) }
        assertFalse(candidate.complete(source, phrase, signature))
        assertNull(candidate.commit(voice))
    }

    @Test fun expiryIsCheckedBothAtAcceptanceAndAtTheOrdinarySynthesisBoundary() = runTest {
        var time = 0L
        val candidate = ready(now = { time })
        time = LIVE_OPENING_PCM_LIFETIME_MS
        assertNull(candidate.commit(voice))

        time = 0
        val committed = checkNotNull(ready(now = { time }).commit(voice))
        time = LIVE_OPENING_PCM_LIFETIME_MS
        assertFalse(committed.replay(source, phrase, signature) { error("Expired PCM reached output") })
    }

    @Test fun stoppingAfterTransferDropsAudioAndDoesNotReuseItInAnotherRequest() = runTest {
        val events = mutableListOf<String>()
        val candidate = ready(events = events)
        val committed = checkNotNull(candidate.commit(voice))
        committed.close()
        assertFalse(committed.replay(source, phrase, signature) { error("Cancelled PCM reached output") })
        committed.close()
        assertEquals(1, events.count { it == "tts_pcm_preparation_discarded" })
    }

    @Test fun noPronunciationRuntimeAndItsEmptySnapshotUseTheSameSynthesisIdentity() = runTest {
        val preparedSignature = liveOpeningPronunciationFingerprint(SpeechQualitySnapshot.EMPTY)
        val ordinarySignature = liveOpeningPronunciationFingerprint(null)
        val candidate = LiveOpeningPcmPreparation(voice, 5, { 0L })
        candidate.append(floatArrayOf(0.1f))
        assertTrue(candidate.complete(source, phrase, preparedSignature))
        val committed = checkNotNull(candidate.commit(voice))
        var emitted = false
        assertTrue(committed.replay(source, phrase, ordinarySignature) { emitted = true })
        assertTrue(emitted)
    }

    private fun ready(now: () -> Long = { 0L }, events: MutableList<String> = mutableListOf()): LiveOpeningPcmPreparation =
        LiveOpeningPcmPreparation(voice, 9, now, events::add).also {
            it.append(floatArrayOf(0.1f, -0.1f))
            assertTrue(it.complete(source, phrase, signature))
        }
}
