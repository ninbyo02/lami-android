package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LamiEarlyAudioTrackInstrumentedTest {
    @Test
    fun preparesTrackBeforePcmThenPlaysAndReleasesIt() = runBlocking {
        withTimeout(5_000) {
            val chunks = Channel<FloatArray>(1)
            val started = CompletableDeferred<Long>()
            val ready = CompletableDeferred<AudioTrack>()
            val drained = CompletableDeferred<AudioTrack>()
            val playback = launch(Dispatchers.IO) {
                playVoicePcm(chunks, started, output = null, prepareTrackBeforePcm = true,
                    onTrackReady = {
                        check(it.setVolume(0f) == AudioTrack.SUCCESS)
                        ready.complete(it)
                    },
                    onTrackDrained = {
                        assertEquals(AudioTrack.STATE_INITIALIZED, it.state)
                        drained.complete(it)
                    },
                )
            }

            val track = ready.await()
            assertEquals(AudioTrack.STATE_INITIALIZED, track.state)
            assertEquals(AudioTrack.PLAYSTATE_STOPPED, track.playState)
            assertFalse(started.isCompleted)
            assertFalse(drained.isCompleted)

            val rate = LamiPcmContract.SAMPLE_RATE
            chunks.send(FloatArray(rate / 10) { sample ->
                (0.1 * sin(2 * Math.PI * 440 * sample / rate)).toFloat()
            })
            chunks.close()
            playback.join()

            assertTrue(started.isCompleted)
            assertSame(track, drained.await())
            assertEquals(AudioTrack.STATE_UNINITIALIZED, track.state)
        }
    }

    @Test
    fun cancellingBeforeFirstPcmReleasesTrackWithoutPlaying() = runBlocking {
        withTimeout(5_000) {
            val chunks = Channel<FloatArray>()
            val started = CompletableDeferred<Long>()
            val ready = CompletableDeferred<AudioTrack>()
            val drained = CompletableDeferred<AudioTrack>()
            val playback = launch(Dispatchers.IO) {
                playVoicePcm(chunks, started, output = null, prepareTrackBeforePcm = true,
                    onTrackReady = { ready.complete(it) },
                    onTrackDrained = { drained.complete(it) },
                )
            }

            val track = ready.await()
            assertEquals(AudioTrack.PLAYSTATE_STOPPED, track.playState)
            assertFalse(started.isCompleted)
            playback.cancelAndJoin()
            chunks.cancel()

            assertEquals(AudioTrack.STATE_UNINITIALIZED, track.state)
            assertFalse(started.isCompleted)
            assertFalse(drained.isCompleted)
        }
    }
}
