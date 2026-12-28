package io.github.ninbyo02.lami.asr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.asr.foundation.asr.AsrEngine
import io.github.ninbyo02.lami.asr.foundation.asr.AsrEvent
import io.github.ninbyo02.lami.asr.foundation.asr.AsrResult
import io.github.ninbyo02.lami.asr.foundation.asr.AsrSession
import io.github.ninbyo02.lami.asr.foundation.asr.VerifiedModel
import io.github.ninbyo02.lami.asr.foundation.audio.AudioCaptureInput
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.model.DistributionReview
import io.github.ninbyo02.lami.asr.foundation.model.ModelArtifactFile
import io.github.ninbyo02.lami.asr.foundation.model.ModelArtifactManifest
import io.github.ninbyo02.lami.asr.foundation.model.ModelFileRole
import io.github.ninbyo02.lami.asr.foundation.model.ModelLicenseEvidence
import io.github.ninbyo02.lami.asr.foundation.model.toHex
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptOrigin
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptRevision
import io.github.ninbyo02.lami.asr.foundation.transcript.TranscriptTiming
import io.github.ninbyo02.lami.asr.foundation.vad.VadEndpointConfig
import io.github.ninbyo02.lami.asr.platform.audio.AndroidAudioRecordInput
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MeetingCaptureOverflowInstrumentedTest {
    @get:Rule val microphone: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    @Test fun retainsAudioDuringDecoding() = runBlocking { verifyCapture(duringDecoding = true, overflows = false) }

    @Test fun retainsAudioBetweenSegments() = runBlocking { verifyCapture(duringDecoding = false, overflows = false) }

    @Test fun stopsAndRecoversDuringDecoding() = runBlocking { verifyCapture(duringDecoding = true, overflows = true) }

    @Test fun stopsAndRecoversBetweenSegments() = runBlocking { verifyCapture(duringDecoding = false, overflows = true) }

    @SuppressLint("MissingPermission")
    private suspend fun verifyCapture(duringDecoding: Boolean, overflows: Boolean): Unit = coroutineScope {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val modelDirectory = Files.createTempDirectory(context.cacheDir.toPath(), "meeting-asr-test-")
        val engine = ScriptedEngine(retainBacklog = !overflows)
        val inputs = mutableListOf<NumberedMicrophone>()
        val controller = PrivacyLocalAsrController(
            context = context,
            engine = engine,
            preparedModel = fixtureModel(modelDirectory),
            captureInputFactory = { NumberedMicrophone(AndroidAudioRecordInput.create()).also { inputs += it } },
        )
        try {
            assertEquals(PrivacyAsrPhase.READY, controller.prepare().phase)
            val recording = async { controller.recordMeetingUtterance() }
            val firstLastFrame = withTimeout(15_000) { engine.firstDecodeStarted.await() }
            val original = inputs.single()
            if (!duringDecoding) {
                engine.finishFirstDecode.complete(Unit)
                assertFinal(withTimeout(10_000) { recording.await() })
                controller.releaseReview()
            }

            val firstPendingFrame = firstLastFrame + 1
            if (overflows) {
                val framesReadAtStop = withTimeout(50_000) { original.stopped.await() }
                val pendingFrames = framesReadAtStop - firstPendingFrame
                // A native read can return an additional frame after the first rejected frame.
                assertTrue("Stopped with $pendingFrames unread frames", pendingFrames in 1_501..1_502)
                Log.i(TAG, "Stopped at $pendingFrames unread frames, duringDecoding=$duringDecoding")
            } else {
                delay(6_000)
                withTimeout(15_000) {
                    while (original.framesRead < firstPendingFrame + SIX_SECONDS_OF_FRAMES) delay(20)
                }
                assertFalse(original.stopped.isCompleted)
            }

            if (duringDecoding) {
                engine.finishFirstDecode.complete(Unit)
                val result = withTimeout(10_000) { recording.await() }
                assertFinal(result)
                if (overflows) assertOverflowNotice(result)
                controller.releaseReview()
            } else if (overflows) {
                val result = withTimeout(10_000) { controller.recordMeetingUtterance() }
                assertEquals(result.detail, PrivacyAsrPhase.ERROR, result.phase)
                assertOverflowNotice(result)
                assertEquals(PrivacyAsrPhase.READY, controller.prepare().phase)
            }

            assertFinal(withTimeout(15_000) { controller.recordMeetingUtterance() })
            if (overflows) {
                assertEquals(2, inputs.size)
                assertTrue(inputs.last().framesRead > 0)
                Log.i(TAG, "Reported discarded audio and restarted recording, duringDecoding=$duringDecoding")
            } else {
                val expected = (firstPendingFrame until firstPendingFrame + SIX_SECONDS_OF_FRAMES).toList()
                assertEquals(expected, engine.replayedFrames)
                assertEquals(1, inputs.size)
                assertFalse(original.stopped.isCompleted)
                Log.i(TAG, "Kept ${expected.size} consecutive frames, duringDecoding=$duringDecoding")
            }
        } finally {
            engine.finishFirstDecode.complete(Unit)
            try {
                controller.close()
            } finally {
                modelDirectory.toFile().deleteRecursively()
            }
        }
    }

    private fun assertFinal(result: PrivacyAsrScreenState) {
        assertEquals(result.detail, PrivacyAsrPhase.FINAL, result.phase)
        assertEquals(TRANSCRIPT, result.transcript?.text)
    }

    private fun assertOverflowNotice(result: PrivacyAsrScreenState) {
        assertTrue(result.detail, result.detail.contains("30秒分の上限"))
        assertTrue(result.detail, result.detail.contains("未処理の音声は破棄されました"))
    }

    // Use the real Android read and stop calls. Number samples in memory so the test can prove
    // which frames arrived at ASR even when the emulator microphone is silent.
    private class NumberedMicrophone(private val microphone: AudioCaptureInput) : AudioCaptureInput by microphone {
        @Volatile private var sampleCount = 0
        val framesRead: Int get() = sampleCount / FRAME_SAMPLES
        val stopped = CompletableDeferred<Int>()

        override fun read(target: ShortArray, offset: Int, length: Int): Int {
            val read = microphone.read(target, offset, length)
            if (read > 0) {
                val firstSample = sampleCount
                for (index in 0 until read) {
                    target[offset + index] = (BASE_SAMPLE + (firstSample + index) / FRAME_SAMPLES).toShort()
                }
                sampleCount += read
            }
            return read
        }

        override fun stop() {
            microphone.stop()
            stopped.complete(framesRead)
        }
    }

    private class ScriptedEngine(private val retainBacklog: Boolean) : AsrEngine {
        val firstDecodeStarted = CompletableDeferred<Int>()
        val finishFirstDecode = CompletableDeferred<Unit>()
        val replayedFrames = mutableListOf<Int>()
        private var sessionCount = 0

        override suspend fun open(model: VerifiedModel): AsrSession {
            val session = ++sessionCount
            val replay = retainBacklog && session == 2
            val segmentFrames = if (replay) SIX_SECONDS_OF_FRAMES else VadEndpointConfig().minimumSpeechFrames
            return object : AsrSession {
                private var accepted = 0
                private var lastFrame = -1

                override suspend fun accept(frame: Pcm16Frame): List<AsrEvent> {
                    lastFrame = frame.copySamples().first().toInt() - BASE_SAMPLE
                    if (replay) replayedFrames += lastFrame
                    if (++accepted < segmentFrames) return emptyList()
                    return listOf(AsrEvent.Endpoint(TRANSCRIPT))
                }

                override suspend fun finish(): AsrResult {
                    if (session == 1) {
                        firstDecodeStarted.complete(lastFrame)
                        finishFirstDecode.await()
                    }
                    val transcript = TranscriptRevision.final(
                        text = TRANSCRIPT,
                        timing = TranscriptTiming(0, accepted * 20L),
                        confidence = null,
                        origin = TranscriptOrigin("test-engine", "meeting-fixture", "1"),
                    )
                    return AsrResult(TRANSCRIPT, transcript)
                }

                override fun cancel() = Unit

                override fun close() = Unit
            }
        }

        override fun close() = Unit
    }

    private fun fixtureModel(directory: Path): VerifiedModel {
        val files = ModelFileRole.entries.map { role ->
            val bytes = role.name.toByteArray()
            val name = role.name.lowercase()
            Files.write(directory.resolve(name), bytes)
            ModelArtifactFile(role, name, bytes.size.toLong(), MessageDigest.getInstance("SHA-256").digest(bytes).toHex())
        }
        val manifest = ModelArtifactManifest(
            id = "meeting-fixture",
            version = "1",
            engine = "sherpa-onnx",
            runtimeVersion = "1",
            sampleRateHz = 16_000,
            languages = listOf("ja"),
            sourceUrl = "https://example.invalid/meeting-model",
            files = files,
            license = ModelLicenseEvidence(
                spdxId = "Apache-2.0",
                evidenceUrl = "https://example.invalid/license",
                digestEvidenceUrl = "https://example.invalid/digests",
                decisionOwner = "test-fixture",
                reviewedAt = "2026-12-27",
                distributionReview = DistributionReview.APPROVED,
            ),
        )
        Files.write(directory.resolve(".install-complete"), manifest.contentFingerprint.toByteArray(Charsets.US_ASCII))
        return VerifiedModel.fromVerifiedInstallation(manifest, directory)
    }

    private companion object {
        const val TAG = "MeetingCaptureTest"
        const val TRANSCRIPT = "会議録音テスト"
        const val FRAME_SAMPLES = 320
        const val SIX_SECONDS_OF_FRAMES = 300
        const val BASE_SAMPLE = 2_000
    }
}
