package io.github.ninbyo02.lami.tts

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The shipped voice and unconstrained recognizers; no microphone or dictionary writes. */
class ClockSpeechInstrumentedTest {
    private data class Case(val id: String, val source: String, val reference: String)

    private fun containsPhones(reference: String, actual: String): Boolean {
        val size = reference.split(' ').size
        return actual.split(' ').filter(String::isNotBlank).windowed(size).any {
            SpeechQualityPhonemes.matches(reference, it.joinToString(" "))
        }
    }

    @Test fun clocksKeepEveryCounterAndItsJapanesePronunciationThroughTheNormalSpeechPath() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("clockSpeechProbe") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/clock-speech-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val saved = SpeechQualityStore.production(context).read()
        val snapshot = SpeechQualitySnapshot(saved.fingerprint, saved.rules)
        val cases = listOf(
            Case("reported-hm", "17時37分です。", "じゅうしちじさんじゅうななふん"),
            Case("reported-markdown", "**17時37分** です。", "じゅうしちじさんじゅうななふん"),
            Case("reported-hms", "17時37分28秒です。", "じゅうしちじさんじゅうななふんにじゅうはちびょう"),
            Case("four-eight-nine", "04:08:09です。", "よじはっぷんきゅうびょう"),
            Case("seven-zero", "7時00分です。", "しちじぜろふん"),
            Case("nine-nine", "9時09分です。", "くじきゅうふん"),
            Case("noon", "12時30分です。", "じゅうにじさんじゅっぷん"),
            Case("midnight", "00:00:00です。", "れいじぜろふんぜろびょう"),
            Case("late", "23:59:59です。", "にじゅうさんじごじゅうきゅうふんごじゅうきゅうびょう"),
            Case("eighteen-eight", "18時08分です。", "じゅうはちじはっぷん"),
            Case("eleven-one", "11時01分です。", "じゅういちじいっぷん"),
            Case("eight-eight-eight", "8時08分08秒です。", "はちじはっぷんはちびょう"),
            Case("seven-seven-seven", "7時07分07秒です。", "しちじななふんななびょう"),
            Case("thirteen-seventeen", "13時17分17秒です。", "じゅうさんじじゅうななふんじゅうななびょう"),
            Case("twenty", "20時20分20秒です。", "にじゅうじにじゅっぷんにじゅうびょう"),
            Case("meter-control", "推定精度は、半径およそ25メートルです。", "にじゅうごめーとる"),
            Case("reservation-date", "「照明」の消灯を11/29 21:30に予約しました。", "じゅういちがつにじゅうくにち"),
            Case("reservation-date-fullwidth", "予約は１１／２９　２１：３０に設定しました。", "じゅういちがつにじゅうくにち"),
            Case("reservation-date-only", "予約日は11/29です。", "じゅういちがつにじゅうくにち"),
            Case("calendar-first-short", "予定は4/1 09:00です。", "しがつついたち"),
            Case("calendar-seventeen-short", "予約は7/17 07:00です。", "しちがつじゅうしちにち"),
            Case("calendar-year-control", "予約は2026/11/29 21:30です。", "じゅういちがつにじゅうくにち"),
        )
        val rows = JSONArray()
        val report = JSONObject().put("directory", directory.path).put("cases", rows)
        val foreground = QwenBenchmarkForeground.launch(context)
        instrumentation.sendStatus(0, Bundle().apply { putString("clock_speech_directory", directory.path) })
        try {
            withContext(Dispatchers.IO) {
                SpeechQualityRecognizer(context) { true }.use { recognizer ->
                    SpeechQualityPhonemeRecognizer(context) { true }.use { phonemes ->
                        for (backend in listOf("cpu", "npu")) {
                            val id = if (backend == "cpu") LamiSupertonicNpuBundle.CPU_MODEL_ID else LamiSupertonicNpuBundle.MODEL_ID
                            val model = supertonicAuditionModels(context, normalChatPlayback = true,
                                preparedPhraseCacheEnabled = false).single { it.id == id }
                            val session = model.open()
                            val selected = if (backend == "cpu") cases else cases.filter {
                                it.id in listOf("reported-markdown", "reported-hms", "seven-seven-seven", "meter-control",
                                    "reservation-date", "reservation-date-fullwidth", "reservation-date-only")
                            }
                            try {
                                for (case in selected) {
                                    val speech = TtsSummaryBuilder.build(case.source, SpeechTextBuilder.build(case.source)).trim()
                                    val plan = model.splitText(ChatReplyPacing.retainLayout(case.source, speech))
                                    val parts = mutableListOf<FloatArray>()
                                    withContext(SpeechQualityCapture(snapshot, false)) {
                                        session.streamReply(plan.asFlow()) { parts += it.copyOf() }
                                    }
                                    val pcm = mergeTtsSweepPcm(parts)
                                    val result = phonemes.recognize(pcm)
                                    val expected = checkNotNull(SpeechQualityPhonemes.expected(SpeechQualityReading.canonical(case.reference), case.reference))
                                    val complete = containsPhones(expected, result.phones)
                                    val wave = SpeechQualityWave.inspect(pcm)
                                    writeTtsSweepWav(directory.resolve("$backend-${case.id}.wav"), pcm)
                                    val row = JSONObject().put("id", case.id).put("selected_backend", backend)
                                        .put("source", case.source).put("plan", JSONArray(plan))
                                        .put("native", JSONArray(plan.map { LamiSupertonicJapaneseText.nativeInput(it) }))
                                        .put("steps", JSONArray(plan.map { LamiSupertonicProsody.forText(it).denoiseSteps ?: 5 }))
                                        .put("reference", case.reference).put("expected", expected).put("phones", result.phones)
                                        .put("complete", complete).put("confidence", result.confidence)
                                        .put("recognized", recognizer.recognize(pcm)).put("samples", pcm.size)
                                        .put("clipped", wave.clipped).put("quiet_ms", wave.internalQuietMs).put("pitch", wave.pitch)
                                    rows.put(row)
                                    instrumentation.sendStatus(0, Bundle().apply { putString("clock_speech_case", row.toString()) })
                                    assertTrue("Clock PCM must stay finite and unclipped", pcm.isNotEmpty() && wave.clipped == 0)
                                }
                            } finally { session.close() }
                        }
                    }
                }
            }
            val failed = (0 until rows.length()).map(rows::getJSONObject).filter { !it.getBoolean("complete") }
            assertTrue("Time and unit phonemes must remain complete: $failed", failed.isEmpty())
            report.put("passed", true)
        } finally {
            directory.resolve("report.json").writeText(report.toString(2))
            foreground.close()
        }
    }
}
