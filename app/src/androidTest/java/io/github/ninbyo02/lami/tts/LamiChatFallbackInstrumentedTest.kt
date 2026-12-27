package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioTrack
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiChatFallbackInstrumentedTest {
    @Test fun failureBeforePlaybackIncludesTheWholeReply() = runBlocking { verify(Fault.BEFORE_PLAYBACK) }

    @Test fun failedClauseAndLaterFragmentsContinueInAndroidTts() = runBlocking { verify(Fault.SYNTHESIS) }

    @Test fun resumingDoesNotReadCompletedSentencesAgain() = runBlocking { verify(Fault.AFTER_RESUME) }

    @Test fun outputFailureFinishesThePartialPcmBeforeFallingBack() = runBlocking { verify(Fault.OUTPUT) }

    @Test fun light5SynthesisFailureDuringPlaybackAlsoFallsBack() = runBlocking { verify(Fault.LIGHT5) }

    private enum class Fault { BEFORE_PLAYBACK, SYNTHESIS, AFTER_RESUME, OUTPUT, LIGHT5 }

    private suspend fun verify(fault: Fault) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("lamiTtsFallbackDevice") == "true")
        val context = instrumentation.targetContext
        val realLocalVoice = fault == Fault.LIGHT5
        val opening = if (realLocalVoice || fault == Fault.AFTER_RESUME) FIRST_SENTENCE else OPENING
        val firstAudio = if (fault == Fault.SYNTHESIS || fault == Fault.OUTPUT) androidPcm(context, opening) else FloatArray(0)
        val secondAudio = if (fault == Fault.OUTPUT) androidPcm(context, FAILED) else FloatArray(0)
        val modelId = if (realLocalVoice || fault == Fault.AFTER_RESUME) LamiSupertonicNpuBundle.CPU_MODEL_ID else "fallback-test"
        val reply = Channel<String>(1)
        val playing = CompletableDeferred<Unit>()
        val faultTriggered = CompletableDeferred<Unit>()
        val fallbackText = mutableListOf<String>()
        var drainedFrames = 0L
        var cutAt = 0
        var repairedPcm = FloatArray(0)
        var playbackAttempts = 0
        val engine = LamiChatModelVoiceEngine(
            context = context,
            modelId = modelId,
            fallback = {
                val android = AndroidTtsController(context, requireOfflineJapanese = true)
                object : LamiVoiceEngine by android {
                    override fun speak(text: String) {
                        fallbackText += text
                        android.speak(text)
                    }
                }
            },
            resolveModel = {
                if (realLocalVoice) {
                    val model = requireNotNull(resolveSupertonicChatModel(context, modelId))
                    check(model.unavailableReason == null) { model.unavailableReason.orEmpty() }
                    model.copy(open = {
                        val local = model.open()
                        object : LamiResidentPcmSession by local {
                            override suspend fun streamReply(phrases: Flow<String>, emit: suspend (FloatArray) -> Unit) {
                                var rendering = ""
                                local.streamReply(phrases.onEach { rendering = it }) { samples ->
                                    emit(samples)
                                    if (rendering == FAILED && samples.any { abs(it) > 0.01f }) {
                                        playing.await()
                                        faultTriggered.complete(Unit)
                                        error("Injected Light5 failure after partial synthesis")
                                    }
                                }
                            }
                        }
                    })
                } else VoiceAuditionModel(modelId, "Fixture", "Fixture", null, open = {
                    object : LamiResidentPcmSession {
                        override suspend fun synthesize(text: String): FloatArray = error("Use the streaming test voice")

                        override suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) {
                            when {
                                fault == Fault.BEFORE_PLAYBACK && text == opening -> faultTriggered.complete(Unit)
                                fault == Fault.AFTER_RESUME && text == FAILED -> faultTriggered.complete(Unit)
                                text == opening && fault != Fault.AFTER_RESUME -> return emit(firstAudio)
                                text == FAILED && fault == Fault.OUTPUT -> return emit(secondAudio)
                                text == FAILED && fault == Fault.SYNTHESIS -> {
                                    playing.await()
                                    emit(FloatArray(2400) { 0.1f })
                                    faultTriggered.complete(Unit)
                                }
                                else -> error("Unexpected local synthesis: $text")
                            }
                            error("Injected local synthesis failure")
                        }

                        override suspend fun close() = Unit
                    }
                }, splitText = { text -> if (text == opening + FAILED) listOf(opening, FAILED) else listOf(text) })
            },
            captureFactory = { _, _ -> null },
            animateSentencePauses = fault == Fault.AFTER_RESUME,
            playPcm = { chunks, started ->
                val firstAttempt = ++playbackAttempts == 1
                val input = if (firstAttempt) chunks else {
                    val tail = Channel<FloatArray>(Channel.UNLIMITED)
                    val blocks = mutableListOf<FloatArray>()
                    for (block in chunks) {
                        blocks += block
                        tail.trySend(block).getOrThrow()
                    }
                    tail.close()
                    repairedPcm = ChatReplyPcm.recorded(blocks).let { it.copyFrames(0, it.size) }
                    tail
                }
                playVoicePcm(input, started, output = null, onTrackReady = {},
                    onTrackProgress = { track ->
                        val head = track.playbackHeadPosition
                        if (track.playState == AudioTrack.PLAYSTATE_PLAYING && head > 0) playing.complete(Unit)
                        if (firstAttempt && fault == Fault.OUTPUT && head > firstAudio.size + secondAudio.size / 3) {
                            track.pause()
                            cutAt = track.playbackHeadPosition
                            faultTriggered.complete(Unit)
                            error("Injected AudioTrack failure within rendered speech")
                        }
                    }, onTrackDrained = { track -> drainedFrames = track.playbackHeadPosition.toUInt().toLong() })
            },
        )
        try {
            withTimeout(90_000) {
                reply.send(opening + FAILED)
                withContext(Dispatchers.Main.immediate) {
                    val resume = if (fault == Fault.AFTER_RESUME) LivePcmSentencePauses(resumeAfterSentence = 1) else null
                    engine.speakStream(reply, sentenceProgress = resume)
                }
                launch {
                    faultTriggered.await()
                    reply.send(FOLLOWING)
                    reply.close()
                }
                engine.isSpeaking.first { !it }
                assertTrue("The intended fault must have fired", faultTriggered.isCompleted)
                val expected = when (fault) {
                    Fault.BEFORE_PLAYBACK -> listOf(opening + FAILED, FOLLOWING)
                    Fault.OUTPUT -> listOf(FOLLOWING)
                    else -> listOf(FAILED, FOLLOWING)
                }
                instrumentation.sendStatus(0, Bundle().apply {
                    putInt("tts_fallback_pid", android.os.Process.myPid())
                    putString("tts_fallback_case", fault.name)
                    putLong("tts_fallback_local_drained_frames", drainedFrames)
                    putInt("tts_fallback_local_interrupted_frame", cutAt)
                    putInt("tts_fallback_pcm_recovered_frames", repairedPcm.size)
                    putString("tts_fallback_android", fallbackText.joinToString(" | "))
                })
                assertEquals(expected.joinToString(""), fallbackText.joinToString("").filterNot(Char::isWhitespace))
                when (fault) {
                    Fault.BEFORE_PLAYBACK, Fault.AFTER_RESUME -> assertEquals(0L, drainedFrames)
                    Fault.SYNTHESIS -> {
                        assertTrue(playing.isCompleted)
                        assertTrue("No partial PCM from the failed clause should be played",
                            drainedFrames in firstAudio.size.toLong() until firstAudio.size + 2400L)
                    }
                    Fault.OUTPUT -> {
                        assertEquals(2, playbackAttempts)
                        assertTrue(cutAt in (firstAudio.size + 1) until (firstAudio.size + secondAudio.size))
                        assertArrayEquals(secondAudio.copyOfRange(cutAt - firstAudio.size, secondAudio.size), repairedPcm, 0f)
                        assertTrue(drainedFrames >= repairedPcm.size)
                    }
                    Fault.LIGHT5 -> assertTrue(playing.isCompleted && drainedFrames > 0)
                }
            }
        } finally {
            reply.cancel()
            withContext(NonCancellable) { engine.shutdownAndAwait() }
        }
    }

    private suspend fun androidPcm(context: Context, text: String): FloatArray {
        val session = withContext(Dispatchers.Main.immediate) {
            openRoutedAndroidSpeechSession(context, true,
                AndroidTtsController.DEFAULT_SPEECH_RATE, AndroidTtsController.DEFAULT_PITCH)
        }
        return try {
            withTimeout(30_000) { session.synthesize(text) }
        } finally {
            withContext(NonCancellable) { session.close() }
        }
    }

    private companion object {
        const val OPENING = "青い鳥が、"
        const val FIRST_SENTENCE = "青い鳥が鳴きました。"
        const val FAILED = "窓辺で鳴きます。"
        const val FOLLOWING = "続いて庭を見ます。"
    }
}
