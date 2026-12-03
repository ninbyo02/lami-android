package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiQwenSentenceAuditionInstrumentedTest {
    @Test
    fun settingsControllerReusesTheSelectedQwenSession() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("qwenWarmAudition") == "true")
        assumeTrue(Build.SOC_MODEL.equals("SM8750", ignoreCase = true))
        val model = qwenAuditionModels(instrumentation.targetContext).single { it.id == QWEN_LAMI_GPU_VOICE_MODEL_ID }
        assertNull(model.unavailableReason, model.unavailableReason)
        withContext(Dispatchers.Main.immediate) {
            var opens = 0
            var samples = 0
            val tracked = model.copy(open = {
                opens++
                model.open()
            })
            val controller = VoiceAuditionController(
                scope = this,
                loadModels = { listOf(tracked) },
                playPcm = { chunks, started ->
                    for (pcm in chunks) {
                        samples += pcm.size
                        started.complete(SystemClock.elapsedRealtime())
                    }
                },
            )
            try {
                withTimeout(120_000) {
                    controller.setForeground(true)
                    controller.setVisible(true)
                    controller.selectModel(model.id)
                    val prepared = controller.state.first { it.readyOptionId == model.id || it.error != null }
                    assertNull(prepared.error, prepared.error)
                    repeat(2) { index ->
                        controller.play(model.id, PREVIEW_TEXT)
                        val result = controller.state.first { !it.busy && (model.id in it.results || it.error != null) }
                        assertNull(result.error, result.error)
                        val played = checkNotNull(result.results[model.id])
                        assertTrue(played.firstAudioMs in 1L..20_000L && played.readyAtTap)
                        assertEquals(prepared.preparationMs, played.preparationMs)
                        val report = JSONObject().put("round", index + 1).put("prepare_ms", played.preparationMs)
                            .put("from_tap_ms", played.tapToAudioMs).put("after_ready_ms", played.firstAudioMs)
                        instrumentation.sendStatus(0, Bundle().apply { putString("qwen_warm_audition", report.toString()) })
                    }
                    assertEquals(1, opens)
                    assertEquals(134_400, samples)
                    controller.setVisible(false)
                    assertNull(controller.state.first { it.readyOptionId == null }.readyOptionId)
                }
            } finally {
                controller.close()
            }
        }
    }

    @Test
    fun comparesWarmPlaybackOfTheSamePreviewText() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("qwenSentenceAudition") == "true")
        assumeTrue(Build.SOC_MODEL.equals("SM8750", ignoreCase = true))
        val context = instrumentation.targetContext
        val models = readVoiceAuditionModels(context)
        val directory = context.filesDir.resolve("diagnostics/qwen-sentence-audition").apply { mkdirs() }
        val qwen = models.single { it.id == QWEN_LAMI_GPU_VOICE_MODEL_ID }
        val supertonic = models.single { it.id == "supertonic3-light5" }
        val split = VoiceAuditionTextChunks.split(PREVIEW_TEXT)
        assertEquals(listOf("こんにちは。", "ラミィがお手伝いします。"), split)

        withTimeout(180_000) {
            withPreparedSession(qwen) { session, preparationMs ->
                val unsplit = qwen.splitText(PREVIEW_TEXT)
                for ((index, splitFirst) in listOf(false, true, true, false).withIndex()) {
                    val name = if (splitFirst) "qwen-split" else "qwen-whole"
                    measure(session, if (splitFirst) split else unsplit, directory, name, index + 1, preparationMs)
                }
            }
            withPreparedSession(supertonic) { session, preparationMs ->
                repeat(2) { index ->
                    measure(session, supertonic.splitText(PREVIEW_TEXT), directory, "supertonic", index + 1, preparationMs)
                }
            }
        }
    }

    private suspend fun withPreparedSession(
        model: VoiceAuditionModel,
        block: suspend (LamiResidentPcmSession, Long) -> Unit,
    ) {
        assertNull(model.unavailableReason, model.unavailableReason)
        val started = SystemClock.elapsedRealtime()
        val session = model.open()
        try {
            session.prewarm()
            block(session, SystemClock.elapsedRealtime() - started)
        } finally {
            withContext(NonCancellable) { session.close() }
        }
    }

    private suspend fun measure(
        session: LamiResidentPcmSession,
        phrases: List<String>,
        directory: File,
        mode: String,
        round: Int,
        preparationMs: Long,
    ) = coroutineScope {
        val chunks = Channel<FloatArray>(capacity = 2)
        val audioStarted = CompletableDeferred<Long>()
        val parts = mutableListOf<FloatArray>()
        val arrivals = mutableListOf<Long>()
        val started = SystemClock.elapsedRealtime()
        val synthesis = launch(Dispatchers.Default) {
            try {
                for (phrase in phrases) {
                    session.stream(phrase) { pcm ->
                        LamiPcmContract.validate(pcm)
                        arrivals += SystemClock.elapsedRealtime() - started
                        parts += pcm
                        chunks.send(pcm)
                        if (parts.size == 1) audioStarted.await()
                    }
                }
            } finally {
                chunks.close()
            }
        }
        var underruns = -1
        withContext(Dispatchers.IO) {
            playVoicePcm(
                chunks, audioStarted, output = null,
                onTrackReady = { track -> check(track.setVolume(0f) == AudioTrack.SUCCESS) },
                onTrackDrained = { track -> underruns = track.underrunCount },
            )
        }
        val drainedMs = SystemClock.elapsedRealtime() - started
        synthesis.join()
        assertTrue(parts.isNotEmpty() && audioStarted.isCompleted && underruns >= 0)
        val startMs = audioStarted.await() - started
        var readyThroughMs = startMs.toDouble()
        var supplyGapMs = 0.0
        for ((index, part) in parts.withIndex()) {
            val arrivalMs = arrivals[index].toDouble()
            supplyGapMs += maxOf(0.0, arrivalMs - readyThroughMs)
            readyThroughMs = maxOf(readyThroughMs, arrivalMs) + part.size * 1_000.0 / LamiPcmContract.SAMPLE_RATE
        }
        withContext(Dispatchers.IO) {
            writeWave(directory.resolve("$mode-$round.wav"), parts)
        }
        val report = JSONObject().put("mode", mode).put("round", round).put("preparation_ms", preparationMs)
            .put("phrases", phrases.size).put("first_pcm_ms", arrivals.first()).put("audio_track_start_ms", startMs)
            .put("drained_ms", drainedMs).put("underruns", underruns).put("estimated_supply_gap_ms", supplyGapMs)
            .put("chunk_ready_ms", JSONArray(arrivals)).put("chunk_samples", JSONArray(parts.map { it.size }))
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("qwen_sentence_audition", report.toString())
        })
    }

    private fun writeWave(file: File, parts: List<FloatArray>) {
        val dataBytes = parts.sumOf { it.size } * Short.SIZE_BYTES
        val rate = LamiPcmContract.SAMPLE_RATE
        val wave = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + dataBytes)
            .put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * Short.SIZE_BYTES).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(dataBytes)
        for (part in parts) {
            for (sample in part) wave.putShort((sample * Short.MAX_VALUE).toInt().toShort())
        }
        file.writeBytes(wave.array())
    }

    private companion object {
        const val PREVIEW_TEXT = "こんにちは。ラミィがお手伝いします。"
    }
}
