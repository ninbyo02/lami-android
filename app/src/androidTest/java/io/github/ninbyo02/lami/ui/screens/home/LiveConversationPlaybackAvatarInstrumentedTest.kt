package io.github.ninbyo02.lami.ui.screens.home

import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.LamiPcmContract
import io.github.ninbyo02.lami.tts.LamiSupertonicNpuBundle
import io.github.ninbyo02.lami.tts.LivePcmSentencePauses
import io.github.ninbyo02.lami.tts.LiveConversationLatency
import io.github.ninbyo02.lami.tts.LiveConversationModelTts
import io.github.ninbyo02.lami.tts.LiveConversationTtsTrace
import io.github.ninbyo02.lami.tts.LiveVoiceMouth
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.LiveVoicePlayback
import io.github.ninbyo02.lami.tts.LiveVoicePlaybackState
import io.github.ninbyo02.lami.tts.playVoicePcm
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Real Supertonic NPU output to a muted track and the production avatar on a visible Android surface. */
class LiveConversationPlaybackAvatarInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Probe {
        val outputAt = AtomicLong()
        val releasedAt = AtomicLong()
        val firstOpenDraw = AtomicLong()
        val stoppedAt = AtomicLong()
        val closedDrawAfterStop = AtomicLong()
        val silentDraw = AtomicBoolean()
        val resumedDraw = AtomicBoolean()
        val prematureDraw = AtomicBoolean()
        val latency = LiveConversationLatency(SystemClock::elapsedRealtime)
        private val start = SystemClock.elapsedRealtime()
        val trace = LiveConversationTtsTrace(start, latency.begin(start, true), logEvent = { event ->
            when {
                " stage=audio_presented " in event -> outputAt.compareAndSet(0, SystemClock.elapsedRealtime())
                " stage=audio_track_released " in event -> releasedAt.compareAndSet(0, SystemClock.elapsedRealtime())
                else -> Unit
            }
        }).apply { questionAccepted(start) }

        fun drew(state: LiveVoicePlaybackState, output: LiveVoiceOutput?) {
            val now = SystemClock.elapsedRealtime()
            if (state.output == output && output != null && state.mouth != LiveVoiceMouth.CLOSED) {
                if (outputAt.get() == 0L) prematureDraw.set(true)
                firstOpenDraw.compareAndSet(0, now)
                if (silentDraw.get()) resumedDraw.set(true)
            } else if (state.output == output && output != null && firstOpenDraw.get() > 0) {
                silentDraw.set(true)
            }
            if (stoppedAt.get() > 0 && state.mouth == LiveVoiceMouth.CLOSED) closedDrawAfterStop.compareAndSet(0, now)
        }

        fun report(case: String, streamedReply: Boolean = true) {
            val delta = firstOpenDraw.get() - outputAt.get()
            assertFalse(prematureDraw.get())
            assertTrue("$case must draw a voiced frame after AudioTrack presents it, delay=$delta ms", outputAt.get() > 0 && delta in 0..250)
            val npuRequests = latency.snapshot.value?.voiceRequests?.npu ?: 0
            val metrics = JSONObject().put("case", case).put("output_to_open_draw_ms", delta)
                .put("silent_frame_drawn", silentDraw.get()).put("resumed_after_silence", resumedDraw.get())
                .put("muted", true)
            if (streamedReply) {
                assertTrue("$case should exercise the NPU voice", npuRequests > 0)
                metrics.put("npu_requests", npuRequests)
            }
            if (stoppedAt.get() > 0) {
                metrics.put("stop_to_closed_draw_ms", closedDrawAfterStop.get() - stoppedAt.get())
                    .put("stop_to_track_release_ms", releasedAt.get() - stoppedAt.get())
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putString("live_avatar_pcm_alignment", metrics.toString())
            })
        }
    }

    private fun newMutedVoice(onPlayback: (LivePcmSentencePauses) -> Unit = {}): LiveConversationModelTts =
        compose.runOnIdle {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
            compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            LiveConversationModelTts(compose.activity, LamiSupertonicNpuBundle.MODEL_ID,
                allowDefaultOutput = true, preferredOutput = { null }, captureFactory = { _, _ -> null },
                playPcm = { chunks, started, output ->
                    onPlayback(checkNotNull(currentCoroutineContext()[LivePcmSentencePauses]))
                    playVoicePcm(chunks, started, output,
                        onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {},
                        prepareTrackBeforePcm = true, communicationUsage = true)
                })
        }

    @Test fun replyCueSilenceAndInterruptionAlignWithTheMutedNpuPlayback() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveAvatarPlayback") == "true")
        val voice = newMutedVoice()
        val cuePlayback = LiveVoicePlayback()
        var playingCue by mutableStateOf(false)
        var probe by mutableStateOf(Probe())
        compose.setContent {
            val playback = if (playingCue) cuePlayback.state else voice.playbackState
            val snapshot = playback.collectAsState()
            val output = snapshot.value.output
            val speaking by voice.isSpeaking.collectAsState()
            val drawProbe = probe
            val phase = when {
                output == LiveVoiceOutput.PCM_REPLY -> LiveConversationAvatarPhase.SPEAKING
                speaking -> LiveConversationAvatarPhase.THINKING
                else -> LiveConversationAvatarPhase.WAITING
            }
            MaterialTheme {
                LiveConversationListeningAvatar(0, null, phase, playback = playback, output = output,
                    preparingVoice = speaking && output == null,
                    syncSupertonicMouth = !playingCue && voice.usesSupertonicMouthSync,
                    modifier = Modifier.drawWithContent {
                        drawContent()
                        drawProbe.drew(snapshot.value, output)
                    })
            }
        }
        try {
            compose.onNodeWithTag("live-conversation-listening-avatar").assertIsDisplayed()
            val cueProbe = Probe()
            val cue = withTimeout(60_000) {
                withContext(cueProbe.trace) { requireNotNull(voice.prepareBackchannel("うん。")) }
            }
            val firstSentence = "明日の朝はいつもより早めに出発する予定です。"
            val secondSentence = "前の日に服を選んでおくと楽になります。"
            val reply = Probe()
            compose.runOnIdle { probe = reply; voice.speak(firstSentence + secondSentence, reply.trace) }
            compose.waitUntil(30_000) { reply.resumedDraw.get() }
            compose.waitUntil(20_000) { reply.releasedAt.get() > 0 && !voice.isSpeaking.value }
            assertEquals(LiveVoicePlaybackState(), voice.playbackState.value)
            reply.report("two_sentences")

            val streamed = Probe()
            val input = Channel<String>(2)
            input.trySend(firstSentence).getOrThrow()
            compose.runOnIdle { probe = streamed; voice.speakStream(input, streamed.trace) }
            try {
                // Let the first sentence start while the rest of the reply is still arriving.
                compose.waitUntil(30_000) { streamed.firstOpenDraw.get() > 0 }
                input.trySend(secondSentence).getOrThrow()
                input.close()
                compose.waitUntil(30_000) { streamed.resumedDraw.get() }
                compose.waitUntil(20_000) { streamed.releasedAt.get() > 0 && !voice.isSpeaking.value }
                streamed.report("streamed_sentences")
            } finally {
                input.cancel()
            }

            compose.runOnIdle { playingCue = true; probe = cueProbe }
            val cueAudio = async(Dispatchers.IO + cueProbe.trace) {
                val rate = LamiPcmContract.SAMPLE_RATE
                // A known leading silence and pause are kept in the played PCM to test both edges.
                val chunks = Channel<FloatArray>(1)
                chunks.trySend(FloatArray(rate / 5) + cue + FloatArray(rate * 3 / 10) + cue).getOrThrow()
                chunks.close()
                requireNotNull(cuePlayback.begin(LiveVoiceOutput.CUE)).use { owner ->
                    withContext(owner) {
                        playVoicePcm(chunks, CompletableDeferred(), null,
                            onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {}, communicationUsage = true)
                    }
                }
            }
            compose.waitUntil(15_000) { cueProbe.resumedDraw.get() }
            withTimeout(10_000) { cueAudio.await() }
            assertTrue(cueProbe.silentDraw.get())
            cueProbe.report("cue_with_pause", streamedReply = false)

            val interrupted = Probe()
            compose.runOnIdle {
                playingCue = false
                probe = interrupted
                voice.speak(firstSentence, interrupted.trace)
            }
            compose.waitUntil(30_000) { interrupted.firstOpenDraw.get() > 0 }
            compose.runOnIdle { interrupted.stoppedAt.set(SystemClock.elapsedRealtime()); voice.stop() }
            compose.waitUntil(8_000) { interrupted.closedDrawAfterStop.get() > 0 && interrupted.releasedAt.get() > 0 }
            assertTrue(interrupted.closedDrawAfterStop.get() - interrupted.stoppedAt.get() in 0..250)
            assertEquals(LiveVoicePlaybackState(), voice.playbackState.value)
            interrupted.report("interrupted_reply")
        } finally {
            compose.runOnIdle { voice.shutdown(); cuePlayback.clear() }
        }
    }

    @Test fun stoppedNpuReadingResumesWithTheNextUnfinishedSentence() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveAvatarPlayback") == "true")
        val playbacks = Channel<LivePcmSentencePauses>(Channel.UNLIMITED)
        val voice = newMutedVoice { playbacks.trySend(it).getOrThrow() }
        val first = "明日の朝はいつもより早めに出発する予定です。"
        val second = "前の日に服を選んでおくと楽になります。"
        val answer = first + second
        suspend fun awaitPlayback() = withTimeout(15_000) { playbacks.receive() }
        suspend fun awaitOutput() = withTimeout(30_000) {
            while (voice.playbackState.value.mouth == LiveVoiceMouth.CLOSED) delay(10)
        }
        try {
            val unconfirmed = Channel<String>(1).apply { trySend(first).getOrThrow() }
            compose.runOnIdle { voice.speakStream(unconfirmed, sentenceProgress = LivePcmSentencePauses()) }
            awaitPlayback()
            awaitOutput()
            compose.runOnIdle { voice.interruptReading(); assertNull(voice.resumeReading()) }
            unconfirmed.cancel()

            for (streamed in listOf(false, true)) {
                val input = if (streamed) Channel<String>(2).apply { trySend(first).getOrThrow() } else null
                val progress = LivePcmSentencePauses()
                compose.runOnIdle {
                    if (input == null) voice.speakCompletedReply(answer, answer, null)
                    else voice.speakStream(input, sentenceProgress = progress)
                }
                val original = awaitPlayback()
                awaitOutput()
                if (input != null) {
                    assertSame(progress, original)
                    input.trySend(second).getOrThrow()
                    compose.runOnIdle { voice.commitStreamReading(progress, answer, listOf(first, second)) }
                    input.close()
                }
                withTimeout(25_000) {
                    while (original.completedSentences == 0) delay(10)
                }
                val resumeAt = compose.runOnIdle {
                    assertEquals(1, original.completedSentences)
                    voice.interruptReading()
                    val startedAt = SystemClock.elapsedRealtime()
                    assertEquals(answer, voice.resumeReading())
                    assertNull(voice.resumeReading()) // Repeated recognition cannot enqueue a duplicate.
                    startedAt
                }
                val resumed = awaitPlayback()
                assertEquals(1, resumed.resumeAfterSentence)
                awaitOutput()
                val resumeOutputMs = SystemClock.elapsedRealtime() - resumeAt
                withTimeout(25_000) { while (voice.isSpeaking.value) delay(20) }
                assertEquals(2, resumed.completedSentences)
                compose.runOnIdle { voice.interruptReading(); assertNull(voice.resumeReading()) }
                InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                    putString("live_reading_resume", JSONObject().put("streamed", streamed)
                        .put("completed_before_stop", 1).put("completed_after_resume", resumed.completedSentences)
                        .put("resume_to_output_ms", resumeOutputMs).put("muted", true).toString())
                })
                input?.cancel()
            }
        } finally {
            compose.runOnIdle { voice.shutdown() }
            playbacks.cancel()
        }
    }
}
