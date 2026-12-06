package io.github.ninbyo02.lami.tts

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.skills.calendar.CalendarAgenda
import io.github.ninbyo02.lami.skills.calendar.CalendarAgendaEntry
import io.github.ninbyo02.lami.skills.calendar.CalendarQuery
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendar
import io.github.ninbyo02.lami.skills.calendar.calendarAgendaSpeech
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in synthesis using the installed voice and production calendar narration. No calendar writes or playback. */
class CalendarJapaneseVoiceInstrumentedTest {
    @Test fun rendersTheReportedClinicAndEnglishInTheSelectedLamiVoice() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("calendarJapaneseVoice") == "true")
        val context = instrumentation.targetContext
        // SettingsPreferences intentionally uses an isolated store under
        // instrumentation. Pin the voice checked from the real app outside it.
        val selected = args.getString("calendarJapaneseVoiceModel") ?: LamiSupertonicNpuBundle.MODEL_ID
        assertEquals(LamiSupertonicNpuBundle.MODEL_ID, selected)
        val out = context.filesDir.resolve("diagnostics/calendar-japanese-voice-${System.currentTimeMillis()}")
        check(out.mkdirs())
        instrumentation.sendStatus(0, Bundle().apply { putString("speech_preview_directory", out.path) })
        val date = LocalDate.parse("2026-12-19")
        val calendar = GoogleCalendar(1, "読み上げテスト", "test@example.invalid")
        val query = CalendarQuery(date, date.plusDays(1), ZoneId.of("Asia/Tokyo"))
        val entry = CalendarAgendaEntry(1, calendar, "眼科の診察", Instant.parse("2026-12-19T00:30:00Z").toEpochMilli(),
            Instant.parse("2026-12-19T01:30:00Z").toEpochMilli(), location = "お茶の水・井上眼科クリニック",
            description = "担当医師: 新患医師\n受付場所: 19階総合受付")
        val cases = linkedMapOf(
            "calendar" to "これは読み上げのテストです。" + calendarAgendaSpeech(CalendarAgenda(query, 1, listOf(entry))),
            "clinic" to "井上眼科クリニックで、診察の予定があるよ。",
            "english" to "Googleカレンダーの読み上げテストだよ。ICLは、アイシーエル。AIとTTS、YouTubeとAndroidも日本語でお伝えするね。",
        )
        val rows = JSONArray()
        val foreground = QwenBenchmarkForeground.launch(context)
        var session: LamiResidentPcmSession? = null
        try {
            withTimeout(180_000) {
                val option = withContext(Dispatchers.IO) { supertonicAuditionModels(context, normalChatPlayback = true).single { it.id == selected } }
                assertNull(option.unavailableReason)
                val active = option.open().also { session = it }
                active.prewarm()
                val runtime = SpeechQualityRuntime.runtime(context)
                withContext(Dispatchers.IO) { runtime.refresh() }
                val capture = SpeechQualityCapture(runtime.nextReplySnapshot, collect = false)
                withContext(capture) {
                    for ((id, source) in cases) {
                        val plan = option.splitText(SpeechTextBuilder.build(source))
                        if ("井上眼科" in source) assertTrue(plan.any { "いのうえがんか" in it })
                        if ("Google" in source) assertTrue(plan.any { "グーグル" in it })
                        if ("ICL" in source) assertTrue(plan.any { "アイシーエル" in it })
                        val parts = mutableListOf<FloatArray>()
                        active.streamReply(plan.asFlow()) { parts += it.copyOf() }
                        val pcm = mergeTtsSweepPcm(parts)
                        assertTrue(pcm.isNotEmpty() && pcm.all { it.isFinite() && it in -1f..1f })
                        assertEquals("$id clipped PCM", 0, pcm.count { kotlin.math.abs(it) >= 32767f / 32768f })
                        writeTtsSweepWav(out.resolve("$id.wav"), pcm)
                        rows.put(JSONObject().put("id", id).put("source", source).put("plan", JSONArray(plan))
                            .put("native_inputs", JSONArray(plan.map { phrase ->
                                val baseline = LamiSupertonicJapaneseText.nativeInput(phrase)
                                capture.decision(phrase, baseline)?.nativeText ?: baseline
                            })).put("samples", pcm.size).put("wav", "$id.wav"))
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { session?.close() }
            foreground.close()
            out.resolve("report.json").writeText(JSONObject().put("selected_voice", selected).put("cases", rows)
                .put("scope", "Production narration and installed voice synthesis, without playback or calendar writes").toString(2))
        }
    }
}
