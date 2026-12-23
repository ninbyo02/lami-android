package io.github.ninbyo02.lami.tts

import android.media.AudioAttributes
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Use a harmless tone on the actual output, without any calendar data. */
class CalendarSpeechOutputInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun permittedOutputPlaysAndDrainsAfterSilentRouteVerification() = runBlocking(Dispatchers.IO) {
        val output = checkNotNull(RoutedSpeechOutput.current(context, AudioAttributes.USAGE_MEDIA))
        val permit = SpeechOutputAuthorization(output)
        val samples = tone(300)
        val chunks = Channel<FloatArray>(1).apply { send(samples); close() }
        try {
            val stats = withTimeout(10_000) {
                LamiPcmStreamPlayer.play(context, chunks, {}, {}, authorization = permit)
            }
            assertEquals(samples.size, stats.samples)
        } finally { permit.revoke() }
    }

    @Test fun revokingTheOutputDiscardsAcceptedAudioWithoutWaitingForMorePcm() = runBlocking(Dispatchers.IO) {
        val output = checkNotNull(RoutedSpeechOutput.current(context, AudioAttributes.USAGE_MEDIA))
        val permit = SpeechOutputAuthorization(output)
        val chunks = Channel<FloatArray>(1).apply { send(tone(220)) }
        val started = CompletableDeferred<Unit>()
        val playback = async {
            runCatching { LamiPcmStreamPlayer.play(context, chunks, { started.complete(Unit) }, {}, authorization = permit) }
        }
        try {
            withTimeout(10_000) { started.await() }
            permit.revoke()
            val result = withTimeout(5_000) { playback.await() }
            assertNotNull(result.exceptionOrNull())
            assertFalse(permit.isCurrent())
        } finally {
            permit.revoke()
            chunks.cancel()
            playback.cancel()
        }
    }

    private fun tone(milliseconds: Int) = FloatArray(24 * milliseconds) { sample ->
        (sin(2 * PI * 220 * sample / LamiPcmContract.SAMPLE_RATE) * 0.02).toFloat()
    }
}
