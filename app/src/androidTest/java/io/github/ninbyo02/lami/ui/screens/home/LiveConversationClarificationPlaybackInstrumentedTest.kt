package io.github.ninbyo02.lami.ui.screens.home

import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.LamiSupertonicGpuBundle
import io.github.ninbyo02.lami.tts.LiveConversationModelTts
import io.github.ninbyo02.lami.tts.LivePcmSentencePauses
import io.github.ninbyo02.lami.tts.LiveReadingResume
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.playVoicePcm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiveConversationClarificationPlaybackInstrumentedTest {
    private data class Playback(
        val resumeAfter: Int?,
        val drained: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    @Test(timeout = 120_000)
    fun supertonicResumesAfterTheClarificationAndHonorsCancellation() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveClarificationPlayback") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = context.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val playbacks = Channel<Playback>(Channel.UNLIMITED)
        val voice = withContext(Dispatchers.Main.immediate) {
            LiveConversationModelTts(context, LamiSupertonicGpuBundle.MODEL_ID, true, { output },
                playPcm = { samples, started, device ->
                    val run = Playback(currentCoroutineContext()[LivePcmSentencePauses]?.resumeAfterSentence)
                    playbacks.trySend(run).getOrThrow()
                    playVoicePcm(samples, started, device,
                        onTrackReady = {}, onTrackDrained = { run.drained.complete(Unit) },
                        beforePlay = { check(it.setVolume(0f) == 0) }, communicationUsage = true)
                }, captureFactory = { _, _ -> null })
        }
        val original = "まず端末のマイクで声を拾います。エコーキャンセルでスピーカーの音を減らします。" +
            "聞こえた言葉に合わせて、ラミィが会話の返事をします。"
        val clarification = "スピーカーから出た音を、マイクの入力から取り除く処理です。"
        suspend fun interruptOriginal(): LiveReadingResume {
            withContext(Dispatchers.Main.immediate) { voice.speakCompletedReply(original, original, null) }
            assertNull(withTimeout(20_000) { playbacks.receive() }.resumeAfter)
            withTimeout(20_000) { voice.playbackState.first { it.output == LiveVoiceOutput.PCM_REPLY && it.isSentencePause } }
            return withContext(Dispatchers.Main.immediate) {
                voice.interruptReading()
                checkNotNull(voice.takeReadingContinuation { isLiveReadingClarification("エコーキャンセルって何ですか", it) })
            }
        }

        try {
            val saved = interruptOriginal()
            val mayResume = CompletableDeferred<Boolean>()
            val resumed = CompletableDeferred<String>()
            withContext(Dispatchers.Main.immediate) {
                assertTrue(voice.speakClarificationThenResume(clarification, clarification, null, saved, { mayResume.await() }, resumed::complete))
            }
            val shortReply = withTimeout(20_000) { playbacks.receive() }
            assertNull(shortReply.resumeAfter)
            withTimeout(20_000) { shortReply.drained.await() }
            assertFalse(resumed.isCompleted)
            mayResume.complete(true)
            assertEquals(original, withTimeout(20_000) { resumed.await() })
            val resumedReply = withTimeout(20_000) { playbacks.receive() }
            assertEquals(1, resumedReply.resumeAfter)
            withTimeout(25_000) { voice.isSpeaking.first { !it } }
            assertTrue(resumedReply.drained.isCompleted)

            val pending = interruptOriginal()
            val unexpected = CompletableDeferred<String>()
            withContext(Dispatchers.Main.immediate) {
                assertTrue(voice.speakClarificationThenResume(clarification, clarification, null, pending, { true }, unexpected::complete))
            }
            withTimeout(20_000) { playbacks.receive() }
            withTimeout(20_000) { voice.playbackState.first { it.output == LiveVoiceOutput.PCM_REPLY } }
            withContext(Dispatchers.Main.immediate) { voice.stop() }
            withTimeout(10_000) { voice.isSpeaking.first { !it } }
            assertFalse(unexpected.isCompleted)
            assertTrue(playbacks.tryReceive().isFailure)
        } finally {
            withContext(Dispatchers.Main.immediate) { voice.shutdown() }
            playbacks.close()
        }
    }
}
