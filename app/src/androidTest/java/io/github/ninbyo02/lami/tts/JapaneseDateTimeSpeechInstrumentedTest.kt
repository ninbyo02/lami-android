package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in synthesis with the installed voice. No chat, settings, IR or AudioTrack writes. */
class JapaneseDateTimeSpeechInstrumentedTest {
    @Test fun comparesYearReadingsInSeparatePhrasesWithoutChangingTheVoice() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("dateTimeYearProbe") == "true")
        val backend = args.getString("dateTimeBackend") ?: "cpu"
        require(backend in listOf("cpu", "npu"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/datetime-year-$backend-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        instrumentation.sendStatus(0, Bundle().apply { putString("datetime_directory", directory.path) })
        val option = withContext(Dispatchers.IO) {
            supertonicAuditionModels(context, normalChatPlayback = true, preparedPhraseCacheEnabled = false, useUniDic = false)
                .single { it.id == if (backend == "cpu") LamiSupertonicNpuBundle.CPU_MODEL_ID else LamiSupertonicNpuBundle.MODEL_ID }
        }
        check(option.unavailableReason == null) { option.unavailableReason.orEmpty() }
        val model = withContext(Dispatchers.Main) { option.open() }
        val rows = JSONArray()
        try {
            withTimeout(180_000) {
                model.prewarm()
                SpeechQualityRecognizer(context) { true }.use { recognizer ->
                    for (year in listOf(2026, 2027)) {
                        val ending = if (year == 2026) "ろく" else "なな"
                        val kanji = if (year == 2026) "六" else "七"
                        val prefix = if (year == 2026) "現在の時刻は" else ""
                        val suffix = if (year == 2026) "じゅういちがつにじゅうはちにち" else "しがつついたち"
                        val forms = linkedMapOf("baseline" to "にせんにじゅう${ending}ねん", "space" to "にせん にじゅう${ending}ねん",
                            "kanji" to "二千二十${kanji}年", "katakana" to "ニセンニジュウ${if (year == 2026) "ロク" else "ナナ"}ネン",
                            "long-vowel" to "にせんにじゅー${ending}ねん")
                        for ((form, reading) in forms) {
                            val text = prefix + reading + suffix
                            val raw = mutableListOf<FloatArray>()
                            model.stream(text) { raw += it.copyOf() }
                            val samples = mergeTtsSweepPcm(ChatReplyPacing.prepare(text, raw).blocks().toList())
                            val recognized = withContext(Dispatchers.Default) { recognizer.recognize(samples) }
                            writeTtsSweepWav(directory.resolve("$year-$form.wav"), samples)
                            rows.put(JSONObject().put("year", year).put("form", form).put("native_input", text).put("recognized", recognized))
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { model.close() }
            directory.resolve("report.json").writeText(JSONObject().put("backend", backend).put("cases", rows)
                .put("scope", "Separate-phrase diagnostic only; no saved reading or voice changes").toString(2))
        }
    }

    @Test fun synthesizesCalendarAndClockReadingsWithTheInstalledVoice() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e dateTimeSpeech true", args.getString("dateTimeSpeech") == "true")
        val backend = args.getString("dateTimeBackend") ?: "cpu"
        require(backend in listOf("cpu", "npu"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/datetime-$backend-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        instrumentation.sendStatus(0, Bundle().apply { putString("datetime_directory", directory.path) })
        val wake = (context.getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Lami:DateTimeSpeechTest")
        wake.acquire(300_000L)
        var session: LamiResidentPcmSession? = null
        val recognizer = if (args.getString("dateTimeRecognize") == "true") SpeechQualityRecognizer(context) { true } else null
        val rows = JSONArray()
        try {
            withTimeout(240_000) {
                val option = withContext(Dispatchers.IO) {
                    supertonicAuditionModels(context, normalChatPlayback = true, preparedPhraseCacheEnabled = false)
                        .single { it.id == if (backend == "cpu") LamiSupertonicNpuBundle.CPU_MODEL_ID else LamiSupertonicNpuBundle.MODEL_ID }
                }
                check(option.unavailableReason == null) { option.unavailableReason.orEmpty() }
                val active = withContext(Dispatchers.Main) { option.open() }
                session = active
                active.prewarm()
                val cases = linkedMapOf(
                    "sensor-retrieval" to "取得時刻：2026年11月28日 22時55分41秒",
                    "sensor-record" to "センサー記録：2026年11月28日 21時45分14秒",
                    "sensor-no-space" to "取得時刻：2026年11月28日22時55分41秒",
                    "calendar-first" to "2027年4月1日、午前7時08分09秒です。",
                    "calendar-irregular" to "9月14日と7月20日、4時01分と9時06分です。",
                    "requested-readings" to "足立区の予定は17日の10時00分です。",
                    "iso-date" to "現在の時刻は2026-11-28T22:55:41+09:00です。",
                )
                for ((id, source) in cases) {
                    val speech = SpeechTextBuilder.build(source)
                    val plan = option.splitText(speech)
                    val native = plan.map(LamiSupertonicJapaneseText::nativeInput)
                    assertTrue("Unresolved date/time digits: $native", native.none { text ->
                        text.replace(Regex("[0-9]+時間"), "").any(Char::isDigit)
                    })
                    assertTrue("An expanded date exceeded the native budget: $native", native.all { it.codePointCount(0, it.length) <= VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS })
                    val blocks = mutableListOf<FloatArray>()
                    val start = SystemClock.elapsedRealtime()
                    var firstPcm: Long? = null
                    active.streamReply(plan.asFlow()) { block ->
                        if (block.isNotEmpty() && firstPcm == null) firstPcm = SystemClock.elapsedRealtime() - start
                        blocks += block.copyOf()
                    }
                    val samples = mergeTtsSweepPcm(blocks)
                    assertTrue("No usable speech for $id", samples.isNotEmpty() && samples.all { it.isFinite() && it in -1f..1f })
                    val clipped = samples.count { kotlin.math.abs(it) >= 32767f / 32768f }
                    assertEquals("Clipped audio: $id", 0, clipped)
                    writeTtsSweepWav(directory.resolve("$id.wav"), samples)
                    rows.put(JSONObject().put("id", id).put("source", source).put("speech", speech)
                        .put("plan", JSONArray(plan)).put("native_inputs", JSONArray(native))
                        .put("samples", samples.size).put("first_pcm_ms", firstPcm)
                        .put("synthesis_ms", SystemClock.elapsedRealtime() - start)
                        .put("clipped_samples", clipped).put("pcm_sha256", ttsSweepPcmSha(samples))
                        .put("recognized", recognizer?.let { withContext(Dispatchers.Default) { it.recognize(samples) } }))
                    instrumentation.sendStatus(0, Bundle().apply { putString("datetime_progress", "$backend $id: ${samples.size} samples") })
                }
            }
        } finally {
            withContext(NonCancellable) { withTimeout(20_000) { session?.close() } }
            recognizer?.close()
            if (wake.isHeld) wake.release()
            directory.resolve("report.json").writeText(JSONObject().put("backend", backend).put("cases", rows)
                .put("scope", "Installed-model PCM synthesis; no AudioTrack playback or subjective listening verdict")
                .put("settings_changed", false).put("infrared_transmitted", false).toString(2))
        }
    }
}
