package io.github.ninbyo02.lami.tts

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityRecorderTest {
    private val fingerprint = "f".repeat(64)
    private fun store() = SpeechQualityStore(Files.createTempDirectory("speech-quality-recorder").toFile()).also {
        it.setCollectionEnabled(true)
        it.adoptFingerprint(fingerprint)
    }
    private fun pcm() = ChatReplyPacing.prepare("科学", listOf(FloatArray(4_800) { .1f }))
    private fun capture(recorder: SpeechQualityRecorder, store: SpeechQualityStore) =
        recorder.capture(SpeechQualitySnapshot(fingerprint, emptyList()), store.read().recordingGeneration)

    @Test fun switchingOffAndDeletingInvalidatePartsFromAlreadyStartedPlayback() = runBlocking<Unit> {
        withTimeout(15_000) {
            val store = store()
            SpeechQualityRecorder(store).use { recorder ->
                recorder.flush()
                val disabled = capture(recorder, store)
                disabled.offer("途中の発話", "とちゅう", 5, true, pcm())
                recorder.flush()
                assertFalse(store.read().tasks.single().confirmed)
                store.setCollectionEnabled(false)
                assertTrue(store.read().tasks.isEmpty())
                assertTrue(store.audioDirectory.listFiles().orEmpty().isEmpty())

                store.setCollectionEnabled(true)
                val deleted = capture(recorder, store)
                deleted.offer("削除の対象", "さくじょ", 5, true, pcm())
                recorder.flush()
                assertEquals("削除の対象", store.read().tasks.single().source)
                store.clearPending()
                for (old in listOf(disabled, deleted)) {
                    // The worker can still receive a stale part even if its caller has not observed the change.
                    old.offer("遅れて届いた区間", "おくれ", 5, true, pcm())
                    old.markComplete()
                    old.playbackDrained(0)
                    old.finish()
                }
                recorder.flush()
                assertTrue(store.read().tasks.isEmpty())
                assertTrue(store.audioDirectory.listFiles().orEmpty().isEmpty())

                val fresh = capture(recorder, store)
                fresh.offer("新しい発話", "あたらしい", 5, true, pcm())
                fresh.markComplete()
                fresh.playbackDrained(0)
                fresh.finish()
                recorder.flush()
                assertEquals("新しい発話", store.read().tasks.single().source)
                assertEquals(1, store.read().recorded)
            }
        }
    }

    @Test fun allTwentyPhrasesIncludingDuplicatesAreSpoolledInOrderAndSealedOnlyAfterDrain() = runBlocking<Unit> {
        withTimeout(15_000) {
            val store = store()
            SpeechQualityRecorder(store).use { recorder ->
                recorder.flush()
                val capture = recorder.capture(SpeechQualitySnapshot(fingerprint, emptyList()), store.read().recordingGeneration)
                repeat(20) { index -> capture.offer(if (index % 2 == 0) "科学" else "歴史", "科学", 5, true, pcm()) }
                recorder.flush()
                assertEquals(20, capture.offeredCount())
                assertTrue("Production capture must not retain every PCM reference", capture.selected().isEmpty())
                assertEquals(0, recorder.bufferedFrames())
                assertEquals(20, store.read().tasks.size)
                assertTrue(store.read().tasks.none { it.confirmed })
                assertNull(store.claim("not-yet-played"))
                capture.markComplete(); capture.playbackDrained(0); capture.finish(); capture.finish()
                recorder.flush()
                val saved = store.read()
                assertEquals(20, saved.recorded)
                assertTrue(saved.tasks.all { it.confirmed && it.pcm != null })
                assertEquals((0 until 20).map { if (it % 2 == 0) "科学" else "歴史" }, saved.tasks.map { it.source })
                assertEquals(20, saved.tasks.map { it.id }.distinct().size)
            }
        }
    }

    @Test fun memoryPressureKeepsEveryPendingTextAndMarksOriginalAudioUnavailable() = runBlocking<Unit> {
        withTimeout(15_000) {
            val store = store()
            SpeechQualityRecorder(store, maxBufferedFrames = 0).use { recorder ->
                recorder.flush()
                val capture = recorder.capture(SpeechQualitySnapshot(fingerprint, emptyList()), store.read().recordingGeneration)
                repeat(20) { capture.offer("科学", "科学", 5, true, pcm()) }
                capture.markComplete(); capture.playbackDrained(0); capture.finish()
                recorder.flush()
                val saved = store.read()
                assertEquals(20, saved.recorded)
                assertEquals(20, saved.audioUnavailable)
                assertEquals(20, saved.tasks.size)
                assertTrue(saved.tasks.all { it.pcm == null && it.audioUnavailable == "memory" && it.confirmed })
                assertEquals(0, saved.notRecorded)
                assertNotNull(store.claim("replay"))
            }
        }
    }

    @Test fun cancelledSpoolIsRemovedWithoutTreatingItsTextAsAReadingFailure() = runBlocking<Unit> {
        withTimeout(15_000) {
            val store = store()
            SpeechQualityRecorder(store).use { recorder ->
                recorder.flush()
                val capture = recorder.capture(SpeechQualitySnapshot(fingerprint, emptyList()), store.read().recordingGeneration)
                repeat(5) { capture.offer("科学", "科学", 5, true, pcm()) }
                recorder.flush()
                capture.finish(); recorder.flush()
                assertTrue(store.read().tasks.isEmpty())
                assertEquals(5, store.read().cancelled)
                assertEquals(0, store.read().deferred)
                assertTrue(store.audioDirectory.listFiles().orEmpty().isEmpty())
            }
        }
    }

    @Test fun longJapaneseSourceAndEightSecondPcmAreKept() = runBlocking<Unit> {
        withTimeout(15_000) {
            val store = store()
            val source = "穏やかな声で自然な文章を丁寧に読み上げながら音声の抜けや言い間違いがないか最後まで確かめます。"
            assertTrue(source.length > 40)
            assertTrue(SpeechQualityReading.eligible(source))
            SpeechQualityRecorder(store).use { recorder ->
                recorder.flush()
                val capture = recorder.capture(SpeechQualitySnapshot(fingerprint, emptyList()), store.read().recordingGeneration)
                val longPcm = ChatReplyPcm.prepare(listOf(FloatArray(24_000 * 8) { .1f }))
                capture.offer(source, source, 5, true, longPcm)
                capture.markComplete(); capture.playbackDrained(0); capture.finish(); recorder.flush()
                val task = store.read().tasks.single()
                assertEquals(source, task.source)
                assertEquals(longPcm.size, SpeechQualityAudio.read(store.audioDirectory.resolve(task.pcm!!)).size)
                assertEquals(0, store.read().audioUnavailable)
            }
        }
    }
    @Test fun earlyReplyBeforeFingerprintPublicationStillRecordsItsWholeText() = runBlocking<Unit> {
        withTimeout(15_000) {
            val store = store()
            SpeechQualityRecorder(store).use { recorder ->
                recorder.flush()
                val capture = recorder.capture(SpeechQualitySnapshot.EMPTY, store.read().recordingGeneration)
                capture.offer("こんにちは。", "こんにちは。", 5, true, pcm())
                capture.markComplete(); capture.playbackDrained(0); capture.finish(); recorder.flush()
                assertEquals(1, store.read().recorded)
                assertEquals(fingerprint, store.read().tasks.single().fingerprint)
                assertEquals(0, store.read().notRecorded)
            }
        }
    }

}
