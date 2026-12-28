package io.github.ninbyo02.lami.tts

import android.content.ContextWrapper
import android.media.AudioTrack
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpeechQualityCollectionInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun firstPlaybackAndPlaybackAfterReopeningRequireOptIn() = runBlocking<Unit> {
        val directory = newDirectory()
        try {
            withRuntime(directory) { runtime ->
                assertFalse(runtime.state.value.enabled)
                play(runtime, "初回の発話")
                assertTrue(runtime.store.readRequired().tasks.isEmpty())

                runtime.setCollectionEnabled(true)
                play(runtime, "保存する発話")
                assertEquals("保存する発話", runtime.store.readRequired().tasks.single().source)

                play(runtime, "切り替える発話", seconds = 3) { capture ->
                    assertTrue(runtime.store.readRequired().tasks.any { !it.confirmed })
                    runtime.setCollectionEnabled(false)
                    assertFalse(capture.collecting)
                    capture.offer("オフの後の区間", "おふ", 5, true, null)
                }
                val remaining = runtime.store.readRequired()
                assertEquals("保存する発話", remaining.tasks.single().source)
                assertEquals(1, runtime.store.audioDirectory.listFiles().orEmpty().size)
            }
            withRuntime(directory) { reopened ->
                assertFalse(reopened.state.value.enabled)
                play(reopened, "再起動後の発話")
                assertEquals("保存する発話", reopened.store.readRequired().tasks.single().source)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun expiryAndBothDeleteActionsPersistOnAndroidStorage() {
        val directory = newDirectory()
        try {
            val store = SpeechQualityStore(directory)
            val fingerprint = "f".repeat(64)
            store.setCollectionEnabled(true)
            store.adoptFingerprint(fingerprint)
            val now = System.currentTimeMillis()
            val pending = SpeechQualityTask(speechQualityHash("pending"), fingerprint, "期限の確認", "きげん",
                5, true, null, null, "pending", now)
            assertTrue(store.enqueue(pending, FloatArray(2_400)))
            val retained = pending.copy(id = speechQualityHash("retained"), source = "削除の確認", createdAt = now + 60_000)
            assertTrue(store.enqueue(retained))
            store.setCollectionEnabled(false)

            val reopened = SpeechQualityStore(directory)
            val audioDeadline = now + SpeechQualityPolicy.RETENTION_MS
            assertNotNull(reopened.readWithRetention(audioDeadline - 1).tasks.first().pcm)
            assertNull(reopened.readWithRetention(audioDeadline).tasks.first().pcm)
            assertEquals("期限の確認", reopened.readRequired().tasks.first().source)
            val textDeadline = now + SpeechQualityPolicy.TEXT_RETENTION_MS
            assertEquals(2, reopened.readWithRetention(textDeadline - 1).tasks.size)
            assertEquals(retained.id, reopened.readWithRetention(textDeadline).tasks.single().id)

            reopened.setCollectionEnabled(true)
            val recent = pending.copy(id = speechQualityHash("recent"), source = "音声だけ削除")
            assertTrue(reopened.enqueue(recent, FloatArray(2_400)))
            reopened.clearAudio()
            assertEquals(2, reopened.readRequired().tasks.size)
            assertTrue(reopened.audioDirectory.listFiles().orEmpty().isEmpty())
            reopened.clearPending()
            assertTrue(SpeechQualityStore(directory).readRequired().tasks.isEmpty())
            assertFalse(directory.resolve("state.json").readText().contains(recent.source))
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun newDirectory() = Files.createTempDirectory(context.cacheDir.toPath(), "speech-collection-").toFile()

    private suspend fun withRuntime(directory: File, check: suspend (SpeechQualityRuntime.Runtime) -> Unit) {
        val isolated = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir() = directory
            override fun getFilesDir() = directory
        }
        val runtime = SpeechQualityRuntime.Runtime(isolated)
        val priority = runtime.priority()
        try {
            runtime.recorder.flush()
            runtime.refresh()
            check(runtime)
        } finally {
            priority.close()
            runtime.scope.cancel()
            runtime.recorder.close()
            runtime.scope.coroutineContext[kotlinx.coroutines.Job]?.join()
        }
    }

    private suspend fun play(
        runtime: SpeechQualityRuntime.Runtime,
        source: String,
        seconds: Int = 1,
        whilePlaying: suspend (SpeechQualityCapture) -> Unit = {},
    ) = withTimeout(15_000) {
        coroutineScope {
            val capture = checkNotNull(runtime.begin(LamiSupertonicNpuBundle.CPU_MODEL_ID))
            val samples = FloatArray(LamiPcmContract.SAMPLE_RATE * seconds) { .04f }
            capture.offer(source, source, 5, true, ChatReplyPcm.recorded(listOf(samples)))
            runtime.recorder.flush()
            val chunks = Channel<FloatArray>(1)
            check(chunks.trySend(samples).isSuccess)
            chunks.close()
            val started = CompletableDeferred<Long>()
            val playback = async(Dispatchers.IO) {
                try {
                    withContext(capture) {
                        playVoicePcm(chunks, started, output = null,
                            onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) },
                            onTrackDrained = { assertEquals(0, it.underrunCount) })
                        capture.markComplete()
                    }
                } finally {
                    capture.finish()
                }
            }
            started.await()
            assertFalse(playback.isCompleted)
            whilePlaying(capture)
            playback.await()
            runtime.recorder.flush()
        }
    }
}
