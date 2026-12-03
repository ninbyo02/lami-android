package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.ui.screens.home.currentLocationSpeech
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Compares real unit audio, including the user's saved reading, without changing it. */
class LocationAccuracySpeechInstrumentedTest {
    @Test fun comparesCandidateInputsWithoutChangingTheSavedDictionary() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("locationMeterCandidates") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val planFile = java.io.File(requireNotNull(args.getString("locationMeterCandidateFile"))).canonicalFile
        require(planFile.path.startsWith(context.filesDir.resolve("diagnostics/").canonicalPath + "/"))
        val cases = JSONArray(planFile.readText())
        require(cases.length() in 1..96)
        val directory = context.filesDir.resolve("diagnostics/location-meter-candidates-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val foreground = QwenBenchmarkForeground.launch(context)
        val rows = JSONArray()
        val sessions = mutableMapOf<String, LamiResidentPcmSession>()
        instrumentation.sendStatus(0, Bundle().apply { putString("location_meter_directory", directory.path) })
        try {
            withContext(Dispatchers.IO) {
                SpeechQualityRecognizer(context) { true }.use { recognizer ->
                    SpeechQualityPhonemeRecognizer(context) { true }.use { phonemes ->
                        for (i in 0 until cases.length()) {
                            val item = cases.getJSONObject(i)
                            val input = item.getString("input"); require(input.length in 1..80)
                            val steps = item.optInt("steps", 7); require(steps in listOf(5, 7, 9))
                            val seed = item.optInt("seed", 42); require(seed in listOf(42, 17, 73))
                            val key = "$steps:$seed"
                            val session = sessions[key] ?: supertonicAuditionModels(context, normalChatPlayback = true,
                                preparedPhraseCacheEnabled = false, generationStepsOverride = steps,
                                generationSeedOverride = seed, useUniDic = false,
                                speechProsodyOverride = SupertonicPhraseProsody(1f, 1f, steps))
                                .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }.open().also { sessions[key] = it }
                            val blocks = mutableListOf<FloatArray>()
                            session.stream(input) { blocks += it.copyOf() }
                            val pcm = ChatReplyPacing.prepare(input, blocks).qualitySamples()
                            val result = phonemes.recognize(pcm)
                            val expected = item.getString("expected")
                            val complete = (" " + result.phones + " ").contains(" $expected ")
                            val wave = SpeechQualityWave.inspect(pcm)
                            writeTtsSweepWav(directory.resolve("case-$i.wav"), pcm)
                            val row = JSONObject(item.toString()).put("index", i).put("complete", complete)
                                .put("recognized", recognizer.recognize(pcm)).put("phones", result.phones)
                                .put("confidence", result.confidence).put("clipped", wave.clipped).put("samples", pcm.size)
                            rows.put(row)
                            instrumentation.sendStatus(0, Bundle().apply { putString("location_meter_candidate", row.toString()) })
                            assertTrue(pcm.isNotEmpty() && wave.clipped == 0)
                        }
                    }
                }
            }
        } finally {
            sessions.values.forEach { it.close() }
            directory.resolve("report.json").writeText(JSONObject().put("directory", directory.path).put("cases", rows).toString(2))
            foreground.close()
        }
    }

    @Test fun retainsTheMeterUnitInGpsAndNetworkAccuracyReadouts() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("locationMeterProbe") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/location-meter-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val saved = SpeechQualityStore.production(context).read()
        val snapshots = listOf("default" to SpeechQualitySnapshot.EMPTY,
            "saved" to SpeechQualitySnapshot(saved.fingerprint, saved.rules))
        val foreground = QwenBenchmarkForeground.launch(context)
        val rows = JSONArray()
        val report = JSONObject().put("directory", directory.path).put("cases", rows)
        instrumentation.sendStatus(0, Bundle().apply { putString("location_meter_directory", directory.path) })
        try {
            withContext(Dispatchers.IO) {
                SpeechQualityRecognizer(context) { true }.use { recognizer ->
                    SpeechQualityPhonemeRecognizer(context) { true }.use { phonemes ->
                        for (backend in listOf("cpu", "npu")) {
                            val id = if (backend == "cpu") LamiSupertonicNpuBundle.CPU_MODEL_ID else LamiSupertonicNpuBundle.MODEL_ID
                            val model = supertonicAuditionModels(context, normalChatPlayback = true,
                                preparedPhraseCacheEnabled = false).single { it.id == id }
                            val session = model.open()
                            try {
                                for ((snapshotName, snapshot) in snapshots) {
                                    for (meters in listOf(16, 25, 33, 2000)) {
                                        val label = "推定精度：半径約${meters}メートル"
                                        for ((shape, source) in listOf("label" to label, "sentence" to currentLocationSpeech(label))) {
                                            val plan = model.splitText(SpeechTextBuilder.build(source))
                                            val blocks = mutableListOf<FloatArray>()
                                            val started = SystemClock.elapsedRealtime()
                                            withContext(SpeechQualityCapture(snapshot, false)) {
                                                session.streamReply(plan.asFlow()) { blocks += it.copyOf() }
                                            }
                                            val pcm = mergeTtsSweepPcm(blocks)
                                            val millis = SystemClock.elapsedRealtime() - started
                                            val text = recognizer.recognize(pcm)
                                            val phones = phonemes.recognize(pcm)
                                            val meter = "m e e t o r u"
                                            val completeMeter = (" " + phones.phones + " ").contains(" $meter ")
                                            val number = when (meters) {
                                                16 -> "j u u r o k u"
                                                25 -> "n i j u u g o"
                                                33 -> "s a N j u u s a N"
                                                else -> "n i s e N"
                                            }
                                            val completeNumberAndUnit = (" " + phones.phones + " ").contains(" $number $meter ")
                                            val wave = SpeechQualityWave.inspect(pcm)
                                            val file = "$backend-$snapshotName-$meters-$shape.wav"
                                            writeTtsSweepWav(directory.resolve(file), pcm)
                                            val row = JSONObject().put("backend", backend).put("snapshot", snapshotName)
                                                .put("meters", meters).put("shape", shape).put("source", source)
                                                .put("plan", JSONArray(plan)).put("recognized", text).put("phones", phones.phones)
                                                .put("meter_complete", completeMeter).put("confidence", phones.confidence)
                                                .put("number_and_unit_complete", completeNumberAndUnit)
                                                .put("clipped", wave.clipped).put("quiet_ms", wave.internalQuietMs)
                                                .put("pitch", wave.pitch).put("samples", pcm.size).put("synthesis_ms", millis)
                                                .put("wav", file)
                                            rows.put(row)
                                            instrumentation.sendStatus(0, Bundle().apply { putString("location_meter_case", row.toString()) })
                                            assertTrue("No clipped or empty PCM: $file", pcm.isNotEmpty() && wave.clipped == 0)
                                        }
                                    }
                                }
                            } finally { session.close() }
                        }
                    }
                }
            }
            val sentences = (0 until rows.length()).map(rows::getJSONObject).filter { it.getString("shape") == "sentence" }
            assertTrue("Each accuracy sentence must preserve all number and meter phonemes: " + sentences.filter { !it.getBoolean("number_and_unit_complete") },
                sentences.all { it.getBoolean("number_and_unit_complete") })
            report.put("passed", true)
        } finally {
            directory.resolve("report.json").writeText(report.toString(2))
            foreground.close()
        }
    }
}
