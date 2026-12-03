package io.github.ninbyo02.lami.tts

import android.database.sqlite.SQLiteDatabase
import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in diagnostic captures; no preference writes, model replacement or unsolicited playback. */
class NaturalJapaneseSpeechInstrumentedTest {
    @Test fun readsOnlyRecentAssistantReplies() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("naturalRecentReplies") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/natural-recent-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val rows = JSONArray()
        val file = context.getDatabasePath("chat-database")
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT messageID,message FROM chat_table WHERE isSendbyMe=0 AND status='COMPLETED' ORDER BY messageID DESC LIMIT 3", null).use { cursor ->
                while (cursor.moveToNext()) rows.put(JSONObject().put("id", cursor.getInt(0))
                    .put("text", cursor.getString(1).take(1600)))
            }
        }
        directory.resolve("replies.json").writeText(rows.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("natural_recent", directory.path) })
    }

    @Test fun comparesReadingFormsAndNativeVocoder() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("naturalProbe") == "true")
        val steps = args.getString("naturalProbeSteps")?.toInt() ?: 5
        val gain = args.getString("naturalProbeGain")?.toFloat() ?: 1f
        require(steps in listOf(5, 7, 10))
        val fullVocoder = args.getString("naturalProbeFullVocoder") == "true"
        val requested = args.getString("naturalProbeIds")?.split(',')?.toSet()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/natural-probe-$steps-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        // Headless PCM diagnostics must keep the CPU awake without dismissing
        // the keyguard, taking focus or changing the user's power settings.
        val wake = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Lami:NaturalSpeechProbe")
        wake.acquire(180_000L)
        try {
        // Pure PCM captures can run without taking focus; their timings are not a UI benchmark.
        val foreground = if (args.getString("naturalProbeForeground") == "true") QwenBenchmarkForeground.launch(context) else null
        val rows = JSONArray()
        val model = withContext(Dispatchers.IO) {
            supertonicAuditionModels(context, normalChatPlayback = true, preparedPhraseCacheEnabled = false,
                speechProsodyOverride = SupertonicPhraseProsody(1f, gain, steps),
                generationStepsOverride = steps, useUniDic = false)
                .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }.open()
        }
        try {
            model.prewarm()
            withContext(Dispatchers.Default) { LamiUniDicPronunciation.prepare() }
            val fixtures = if (args.getString("naturalProbeFixture") == "polite-context") linkedMapOf(
                "moshi-hira" to "もしよろしければ",
                "moshi-kanji" to "もし宜しければ",
                "moshi-kana" to "もしヨロシケレバ",
                "moshi-mixed" to "もしよろしケレバ",
                "moshi-period" to "もしよろしければ。",
                "moshi-comma" to "もしよろしければ、",
                "moshi-context-hira" to "もしよろしければご希望を教えてください。",
                "moshi-context-kanji" to "もし宜しければご希望を教えてください。",
                "moshi-context-kana" to "もしヨロシケレバご希望を教えてください。",
                "moshi-context-mixed" to "もしよろしケレバご希望を教えてください。",
                "moshi-short-hira" to "もしよろしければ教えてください。",
                "moshi-short-kanji" to "もし宜しければ教えてください。",
                "moshi-short-kana" to "もしヨロシケレバ教えてください。",
                "moshi-short-mixed" to "もしよろしケレバ教えてください。",
            ) else if (args.getString("naturalProbeFixture") == "polite-depiction") linkedMapOf(
                "please-hira" to "よろしければ",
                "please-period" to "よろしければ。",
                "please-kanji" to "宜しければ",
                "please-kana" to "ヨロシケレバ",
                "please-mixed" to "よろしケレバ",
                "please-context" to "よろしければご希望を教えてください。",
                "please-kanji-context" to "宜しければご希望を教えてください。",
                "please-kana-context" to "ヨロシケレバご希望を教えてください。",
                "depiction-kanji" to "描写",
                "depiction-hira" to "びょうしゃ",
                "depiction-kana" to "ビョウシャ",
                "depiction-long" to "びょーしゃ",
                "depiction-context" to "風景を描写します。",
                "depiction-hira-context" to "風景をびょうしゃします。",
                "depiction-kana-context" to "風景をビョウシャします。",
                "depiction-long-context" to "風景をびょーしゃします。",
            ) else if (args.getString("naturalProbeFixture") == "gloom-carrier") linkedMapOf(
                "carrier-prefix" to "単語は",
                "carrier-suffix" to "です。",
            ) else if (args.getString("naturalProbeFixture") == "gloom-length") buildMap {
                val spellings = linkedMapOf("base" to "ユウうつ", "length-a" to "ユウウうつ", "length-b" to "ユウーうつ",
                    "length-c" to "ユーううつ", "length-d" to "ゆうううつ", "length-e" to "ゆーううつ", "length-f" to "ユーウウツ")
                for ((key, spelling) in spellings) {
                    put("gloom-$key", spelling)
                    put("gloom-$key-context", spelling + "についてお話しします。")
                    put("gloom-$key-explain", spelling + "について説明します。")
                    put("gloom-$key-question", spelling + "について教えてください。")
                }
            } else if (args.getString("naturalProbeFixture") == "gloom-join") linkedMapOf(
                "gloom-word" to "ユウうつ",
                "topic-suffix" to "についてお話しします。",
                "topic-explain" to "について説明します。",
                "topic-question" to "について教えてください。",
                "topic-short" to "について。",
                "prefix-today" to "今日は",
                "full-topic" to "ユウうつについてお話しします。",
            ) else if (args.getString("naturalProbeFixture") == "gloom-mora") buildMap {
                val spellings = linkedMapOf("hira-pron" to "ゆーうつ", "kana" to "ユウウツ",
                    "mixed-a" to "ユーうつ", "mixed-b" to "ゆーウツ", "mixed-c" to "ユウうつ",
                    "mixed-d" to "ゆうウツ", "morpheme-a" to "ゆう うつ", "morpheme-b" to "ユー うつ",
                    "morpheme-c" to "ゆー うつ")
                for ((key, spelling) in spellings) {
                    put("gloom-$key", spelling)
                    put("gloom-$key-context", spelling + "についてお話しします。")
                    put("gloom-$key-natural", "少し" + spelling + "な気分です。")
                }
            } else if (args.getString("naturalProbeFixture") == "gloom-boundary") linkedMapOf(
                "gloom-hira-space-context" to "ゆううつ についてお話しします。",
                "gloom-pron-space-context" to "ユーウツ についてお話しします。",
                "gloom-kanji-space-context" to "憂鬱 についてお話しします。",
                "gloom-hira-space-desu" to "ゆううつ です。",
                "gloom-pron-space-desu" to "ユーウツ です。",
                "gloom-hira-space-natural" to "少しゆううつ な気分です。",
                "gloom-pron-space-natural" to "少しユーウツ な気分です。",
                "gloom-hira-quote-context" to "「ゆううつ」についてお話しします。",
                "gloom-pron-quote-context" to "「ユーウツ」についてお話しします。",
            ) else if (args.getString("naturalProbeFixture") == "gloom-detail") linkedMapOf(
                "gloom-kana-long" to "ユウーツ",
                "gloom-hira-long-context" to "ゆうーつについてお話しします。",
                "gloom-hira-long-desu" to "ゆうーつです。",
                "gloom-kanji-bracket" to "（憂鬱）",
                "gloom-hira-bracket" to "（ゆううつ）",
                "gloom-kana-bracket" to "（ユウウツ）",
                "gloom-pron-bracket" to "（ユーウツ）",
                "gloom-kanji-comma" to "憂鬱、",
                "gloom-hira-comma" to "ゆううつ、",
                "gloom-kana-comma" to "ユウウツ、",
                "gloom-hira-natural" to "少しゆううつな気分です。",
                "gloom-kanji-natural" to "少し憂鬱な気分です。",
            ) else if (args.getString("naturalProbeFixture") == "gloom") linkedMapOf(
                "gloom-kanji" to "憂鬱",
                "gloom-mixed" to "憂うつ",
                "gloom-reverse" to "ゆう鬱",
                "gloom-hira" to "ゆううつ",
                "gloom-kana" to "ユウウツ",
                "gloom-pron" to "ユーウツ",
                "gloom-hira-pron" to "ゆーうつ",
                "gloom-hira-long" to "ゆうーつ",
                "gloom-kanji-period" to "憂鬱。",
                "gloom-mixed-period" to "憂うつ。",
                "gloom-reverse-period" to "ゆう鬱。",
                "gloom-hira-period" to "ゆううつ。",
                "gloom-kana-period" to "ユウウツ。",
                "gloom-pron-period" to "ユーウツ。",
                "gloom-mixed-context" to "憂うつについてお話しします。",
                "gloom-pron-context" to "ユーウツについてお話しします。",
                "gloom-hira-context" to "ゆううつについてお話しします。",
                "gloom-mixed-desu" to "憂うつです。",
                "gloom-pron-desu" to "ユーウツです。",
                "gloom-kanji-context" to "憂鬱についてお話しします。",
            ) else linkedMapOf(
                "history" to "歴史についてお話しします。",
                "science" to "身近な科学について調べます。",
                "summary" to "この文章を要約します。",
                "mail" to "メールの作成をお手伝いします。",
                "atmosphere" to "雰囲気を確認しました。",
                "sharing" to "保存した設定を共有します。",
                "gloom" to "憂鬱です。",
                "polite" to "丁寧です。",
                "rest" to "休憩です。",
                "greeting" to "こんにちは。何かお手伝いできることはありますか？",
                "knowledge" to "知識と企画について説明します。",
                "detail" to "詳しい説明をお伝えします。",
                "translation" to "翻訳",
                "companion" to "雑談相手",
                "learning" to "学習のお手伝い",
                "definitions" to "定義の説明など",
                "example-hira" to "れい。",
                "example-kanji" to "例。",
                "example-comma" to "れい、",
                "example-kanji-comma" to "例、",
                "example-long" to "たとえば。",
                "rest-label" to "休憩",
                "polite-label" to "丁寧",
                "rest-period" to "休憩。",
                "polite-period" to "丁寧。",
                "translation-period" to "翻訳。",
                "companion-period" to "雑談相手。",
                "companion-mixed" to "雑談あいて",
                "companion-hira" to "ざつだんあいて",
                "companion-kata" to "ザツダンアイテ",
                "companion-mixed-period" to "雑談あいて。",
                "companion-hira-period" to "ざつだんあいて。",
                "companion-kata-period" to "ザツダンアイテ。",
                "history-period" to "れきし。",
                "science-period" to "科学。",
                "summary-period" to "よーやく。",
                "mail-period" to "めえる。",
            )
            for ((id, source) in fixtures) {
                if (requested != null && id !in requested) continue
                val normalized = if (args.getString("naturalProbeLiteral") == "true") source
                    else LamiSupertonicJapaneseText.normalize(source)
                val analysis = LamiUniDicPronunciation.analyze(normalized)
                val tokens = JapaneseMorphology.tokenize(normalized)
                val lexical = buildString {
                    var at = 0
                    for (change in analysis.changes) {
                        val part = tokens.firstOrNull { it.position == change.start }?.partOfSpeechLevel1
                        if (part !in listOf("動詞", "形容詞")) continue
                        append(normalized, at, change.start)
                        append(change.reading)
                        at = change.end
                    }
                    append(normalized, at, normalized.length)
                }
                val katakana = buildString {
                    var at = 0
                    for (change in analysis.changes) {
                        append(normalized, at, change.start)
                        append(change.reading.map { if (it in 'ぁ'..'ゖ') (it.code + 0x60).toChar() else it }.joinToString(""))
                        at = change.end
                    }
                    append(normalized, at, normalized.length)
                }
                val forms = linkedMapOf("source" to normalized, "unidic" to analysis.text, "katakana" to katakana, "lexical" to lexical)
                val requestedForms = args.getString("naturalProbeForms")?.split(',')?.toSet()
                for ((form, input) in forms.entries.filter { requestedForms == null || it.key in requestedForms }.distinctBy { it.value }) {
                    val started = SystemClock.elapsedRealtime()
                    val blocks = mutableListOf<FloatArray>()
                    if (fullVocoder) blocks += model.synthesize(input) else model.stream(input) { blocks += it.copyOf() }
                    val elapsed = SystemClock.elapsedRealtime() - started
                    val raw = mergeTtsSweepPcm(blocks)
                    val prepared = mergeTtsSweepPcm(ChatReplyPacing.prepare(normalized, blocks).blocks().toList())
                    assertTrue(raw.isNotEmpty() && raw.all(Float::isFinite))
                    val name = "$id-$form"
                    writeTtsSweepWav(directory.resolve("$name-raw.wav"), raw)
                    writeTtsSweepWav(directory.resolve("$name-prepared.wav"), prepared)
                    rows.put(JSONObject().put("id", id).put("source", source).put("normalized", normalized)
                        .put("form", form).put("input", input).put("native_ms", elapsed)
                        .put("equivalent_forms", JSONArray(forms.filterValues { it == input }.keys.toList()))
                        .put("raw", "$name-raw.wav").put("prepared", "$name-prepared.wav")
                        .put("raw_samples", raw.size).put("prepared_samples", prepared.size))
                }
                instrumentation.sendStatus(0, Bundle().apply { putString("natural_progress", "$id; captures=${rows.length()}") })
            }
        } finally {
            withContext(NonCancellable) { model.close() }
            foreground?.close()
        }
        val report = JSONObject().put("directory", directory.path).put("steps", steps)
            .put("full_vocoder", fullVocoder).put("foreground", foreground != null).put("speed", 1).put("gain", gain).put("cases", rows)
            .put("scope", "Controlled native phone CPU input-form probe; raw and prepared PCM; no AudioTrack")
        directory.resolve("report.json").writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("natural_probe", report.toString()) })
        } finally {
            if (wake.isHeld) wake.release()
        }
    }
}
