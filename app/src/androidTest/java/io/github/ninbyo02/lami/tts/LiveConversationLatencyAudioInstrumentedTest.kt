package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CopyOnWriteArrayList

/** Create and release a real AudioTrack, but never call play or emit sound. */
@RunWith(AndroidJUnit4::class)
class LiveConversationLatencyAudioInstrumentedTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun cancellationReportsReleaseAfterThePreparedNativeHandleIsClosed() = runBlocking {
        val pcm = Channel<FloatArray>(1)
        val started = CompletableDeferred<Long>()
        val ready = CompletableDeferred<AudioTrack>()
        val records = CopyOnWriteArrayList<String>()
        val anchor = SystemClock.elapsedRealtime()
        val latency = LiveConversationLatency(SystemClock::elapsedRealtime)
        val trace = LiveConversationTtsTrace(anchor, latency.begin(anchor, true)) { line ->
            if ("stage=audio_track_released " in line) {
                assertEquals(AudioTrack.STATE_UNINITIALIZED, ready.getCompleted().state)
            }
            records += line
        }
        val microphonePauseAt = (anchor - 650).coerceAtLeast(0)
        trace.questionAccepted(anchor, microphonePauseAt)
        val playback = launch(Dispatchers.IO + trace) {
            playVoicePcm(pcm, started, null, onTrackReady = { ready.complete(it) }, onTrackDrained = {},
                prepareTrackBeforePcm = true)
        }
        try {
            withTimeout(5_000) { ready.await() }
            val interruptSpeechAt = SystemClock.elapsedRealtime()
            trace.cancel(interruptSpeechAt)
            playback.cancelAndJoin()
            assertTrue(records.first().contains("speech_boundary_ms=$anchor"))
            assertTrue(records.first().contains("mic_pause_ms=$microphonePauseAt"))
            assertTrue(records.any { "stage=cancelled " in it && "mic_interrupt_start_ms=$interruptSpeechAt" in it })
            assertTrue(records.last().contains("stage=audio_track_released "))
            assertTrue(records.last().endsWith("status=not_started"))
            assertEquals(LiveLatencyStatus.INTERRUPTED, latency.snapshot.value?.status)
            assertFalse(started.isCompleted)
        } finally { playback.cancelAndJoin(); pcm.cancel() }
    }

    @Test fun eachReleasedTrackIsReportedAndAnUnknownBoundaryStaysUnknown() {
        val records = mutableListOf<String>()
        val trace = LiveConversationTtsTrace(logEvent = records::add)
        trace.questionAccepted(null)
        trace.audioTrackReleased("drained")
        trace.audioTrackReleased("interrupted")
        assertTrue(records.first().contains("speech_boundary_ms=-1"))
        assertEquals(2, records.count { "stage=audio_track_released " in it })
    }

    @Test fun outputTrackIsReadyWhileSynthesisIsPendingAndCancellationReleasesIt() = runBlocking {
        val pcm = Channel<FloatArray>(1)
        val started = CompletableDeferred<Long>()
        val ready = CompletableDeferred<AudioTrack>()
        val beforePlay = AtomicBoolean(false)
        val playback = launch(Dispatchers.IO) {
            playVoicePcm(pcm, started, null, onTrackReady = { ready.complete(it) }, onTrackDrained = {},
                prepareTrackBeforePcm = true, beforePlay = { beforePlay.set(true) })
        }
        try {
            val track = withTimeout(5_000) { ready.await() }
            assertEquals(AudioTrack.STATE_INITIALIZED, track.state)
            assertFalse(started.isCompleted)
            assertFalse(beforePlay.get())
            playback.cancelAndJoin()
            assertEquals(AudioTrack.STATE_UNINITIALIZED, track.state)
        } finally { playback.cancelAndJoin(); pcm.cancel() }
    }

    @Test fun unavailableOutputAtPlaybackTimePreventsPlayAndReleasesThePreparedTrack() = runBlocking {
        supervisorScope {
            val pcm = Channel<FloatArray>(1)
            val started = CompletableDeferred<Long>()
            val ready = CompletableDeferred<AudioTrack>()
            val checkedRoute = AtomicBoolean(false)
            val playback = async(Dispatchers.IO) {
                playVoicePcm(pcm, started, null, onTrackReady = { ready.complete(it) }, onTrackDrained = {},
                    prepareTrackBeforePcm = true, beforePlay = {
                        checkedRoute.set(true)
                        error("Output disconnected during synthesis")
                    })
            }
            try {
                val track = withTimeout(5_000) { ready.await() }
                assertFalse(checkedRoute.get())
                pcm.send(FloatArray(256))
                val failure = runCatching { withTimeout(5_000) { playback.await() } }.exceptionOrNull()
                assertTrue(failure is IllegalStateException)
                assertTrue(checkedRoute.get())
                assertFalse(started.isCompleted)
                assertEquals(AudioTrack.STATE_UNINITIALIZED, track.state)
            } finally { playback.cancelAndJoin(); pcm.cancel() }
        }
    }

    @Test fun traceUsesPresentationForOutputAndLateCallbacksCannotOverwriteCancellation() {
        val anchor = SystemClock.elapsedRealtime()
        val latency = LiveConversationLatency(SystemClock::elapsedRealtime)
        val trace = LiveConversationTtsTrace(anchor, latency.begin(anchor, true))
        trace.mark("question_accepted")
        trace.audioTrackStarted(SystemClock.elapsedRealtime())
        assertFalse(checkNotNull(latency.snapshot.value).outputObserved)
        trace.audioPresented(SystemClock.elapsedRealtime())
        assertTrue(checkNotNull(latency.snapshot.value).outputObserved)
        trace.cancel()
        trace.finish("local_complete")
        assertEquals(LiveLatencyStatus.INTERRUPTED, latency.snapshot.value?.status)
        latency.clear()
        trace.mark("answer_ready")
        assertNull(latency.snapshot.value)
    }
}
