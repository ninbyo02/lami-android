package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.database.sqlite.SQLiteDatabase
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.genieXNpuActivity
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantStreamingTextForTts
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import io.github.ninbyo02.lami.ui.screens.home.splitQwenRealtimeStreamingText
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SupertonicParentheticalSpeechInstrumentedTest {
    @Test fun reportedReplyStreamsEveryPhraseAndPlaysEverySample() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e supertonicParentheticalReplay true", arguments.getString("supertonicParentheticalReplay") == "true")
        val fixture = arguments.getString("supertonicReplayFixture") ?: "information-search"
        val npuIdle = arguments.getString("supertonicReplayMode") == "npu-idle"
        val useUniDic = arguments.getString("supertonicReplayUniDic") == "true"
        val reportedReply = when (fixture) {
            "boundary-noise" -> "こんにちは！今日はどのようなご用件でしょうか？😊\n\n" +
                "* **何か知りたいこと**はありますか？（例：歴史、科学、最新ニュースなど）\n" +
                "* **手伝ってほしい作業**はありますか？（例：文章の作成、要約、翻訳、アイデア出しなど）\n" +
                "* **話したいこと**はありますか？（雑談、気分転換など）\n\n" +
                "お気軽にご相談ください！✨"
            "all-ordered-pairs" -> contextStressText()
            "travel-story" -> TRAVEL_STORY_REPLY
            "clarity" -> CLARITY_REPLY
            "comma" -> COMMA_REPLY
            "summary" -> SUMMARY_REPLY
            "fact" -> FACT_REPLY
            "gloom" -> "こんにちは。憂鬱。\n\n" +
                "憂鬱についてお話しします。\n少し憂鬱な気分です。\n\n" +
                "憂鬱なときは、無理しないでください。"
            "natural" -> "こんにちは！科学、要約、メール。\n\n" +
                "詳しい説明をお伝えします。雰囲気を確認しました。\n" +
                "保存した設定を共有します。\n\n" +
                "例：休憩、丁寧、翻訳、雑談相手。\n" +
                "学習のお手伝いもできます。\n\n" +
                "歴史についてお話しします。どうぞよろしくお願いします。"
            "unidic" -> "こんにちは！科学、要約、メール。\n\n" +
                "雰囲気を確認しました。丁寧に説明します。\n" +
                "保存した設定を共有します。暖かい場所で休憩します。\n" +
                "文章作成（メール、ブログ記事など）\n\n" +
                "例：挨拶、知識、企画、旅行先、短い物語。\n" +
                "歴史についてお話しします。どうぞよろしくお願いします。"
            "three-readings" -> "こんにちは！科学、要約、メール。\n\n" +
                "身近な科学について調べます。この文章を要約します。\n" +
                "メールの作成をお手伝いします。\n文章作成（メール、ブログ記事など）\n\n" +
                "（例：科学、要約、メール）\n科学の話、文章の要約、メールの作成です。"
            "clean-ending" -> "こんにちは！お手伝いします。確認します。ラミィはここにいます。\n\n" +
                "歴史についてお話しします。\n歴史、科学、事実。\n今日もよろしくお願いします。\n\n" +
                "いつでも始められます。情報を調べて説明します。"
            else -> REPORTED_REPLY
        }
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/supertonic-parenthetical-replay-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        // Opt-in AudioTrack validation also works under the existing keyguard;
        // this headless mode makes no claim about Home-screen rendering.
        val foreground = if (arguments.getString("supertonicReplayHeadless") == "true") null
            else QwenBenchmarkForeground.launch(context)
        val phrases = CopyOnWriteArrayList<String>()
        val captured = CopyOnWriteArrayList<FloatArray>()
        val ready = CompletableDeferred<Unit>()
        val playbackBegan = CompletableDeferred<Unit>()
        val drained = CompletableDeferred<Pair<Int, Long>>()
        var tracks = 0
        var playedAt = 0L
        var feedFinishedAt = 0L
        val id = LamiSupertonicNpuBundle.MODEL_ID
        val speaker = context.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val model = withContext(Dispatchers.IO) {
            supertonicAuditionModels(context, normalChatPlayback = true, useUniDic = useUniDic).single { it.id == id }
        }
        val controller = LamiSelectedVoiceEngine(MutableStateFlow(id), create = {
            LamiChatModelVoiceEngine(context, id, fallback = { error("Local voice must be available") },
                resolveModel = { model.copy(splitText = { text -> model.splitText(text).also(phrases::addAll) }) },
                idleRetentionMillis = 120_000L,
                onLocalVoiceAvailable = { if (it) ready.complete(Unit) },
                playPcm = { source, started -> coroutineScope {
                    started.invokeOnCompletion { failure -> if (failure == null) playbackBegan.complete(Unit) }
                    val observed = Channel<FloatArray>(Channel.RENDEZVOUS)
                    val tee = launch {
                        try { for (part in source) { captured += part.copyOf(); observed.send(part) } }
                        finally { observed.close() }
                    }
                    try {
                        playVoicePcm(observed, started, speaker,
                            onTrackReady = { tracks++ },
                            onTrackDrained = { track -> drained.complete(track.underrunCount to track.playbackHeadPosition.toUInt().toLong()) },
                            prepareTrackBeforePcm = true)
                        playedAt = started.await()
                    } finally { tee.cancel(); observed.cancel() }
                } },
            )
        })
        try {
            val timeout = arguments.getString("supertonicReplayTimeoutMs")?.toLong()?.also { require(it in 120_000L..900_000L) } ?: 120_000L
            withTimeout(timeout) {
                controller.prepareForReply()
                ready.await()
                // Exercise the production CPU route chosen during GenieX NPU requests.
                // This fixture controls token arrival; it does not benchmark actual LLM latency.
                suspend fun feedReply() {
                    var consumed = 0
                    var prefix: String? = null
                    fun offer(raw: String, final: Boolean) {
                        val text = readMarkdownLinkLabelsForSpeech(raw, holdPendingLink = !final)
                        val chunks = requireNotNull(splitQwenRealtimeStreamingText(text, final, consumed, prefix, shortPhrases = true))
                        consumed = chunks.consumedLength
                        prefix = text.trimStart().take(consumed)
                        for (chunk in chunks.texts) sanitizeAssistantStreamingTextForTts(chunk, preserveLayout = true).takeIf { it.isNotEmpty() }
                            ?.let { controller.appendReplySpeech(1, it) }
                    }
                    val beforeTail = reportedReply.lastIndexOf("\n\n") + 2
                    check(beforeTail in 1 until reportedReply.length)
                    for (end in 1..reportedReply.length) {
                        offer(reportedReply.take(end), false)
                        // Keep a real continuation pending: playback must not require final input.
                        // This controls only the fixture producer, not the product's LLM callbacks.
                        if (end == beforeTail) withTimeout(10_000) { playbackBegan.await() }
                        delay(8)
                    }
                    offer(reportedReply, true)
                    feedFinishedAt = SystemClock.elapsedRealtime()
                    controller.finishReplySpeech()
                    drained.await()
                    controller.isSpeaking.first { !it }
                }
                if (npuIdle) feedReply() else genieXNpuActivity.during(ComputeTarget.NPU) { feedReply() }
                assertEquals(1, tracks)
                assertEquals(0, drained.await().first)
                assertTrue("Speech must begin while the fixture's text is arriving", playedAt < feedFinishedAt)
                // Labels and connected phrases use the separately compared mail
                // and summary spellings. Canonicalize only these same readings;
                // keep the exact coverage/repetition check for all other characters.
                fun meaningful(text: String) = text.replace("めえる", "メール")
                    .replace("よーやく", "ヨーヤク").replace("たとえば", "れい").filter(Char::isLetterOrDigit)
                val expectedText = meaningful(LamiSupertonicJapaneseText.normalize(
                    SpeechTextBuilder.build(sanitizeAssistantTextForTts(reportedReply, preserveLayout = true))))
                assertEquals("Every meaningful character must reach synthesis once", expectedText,
                    meaningful(phrases.joinToString("")))
                for (phrase in phrases) {
                    for ((open, close) in listOf('（' to '）', '(' to ')', '「' to '」', '『' to '』')) {
                        var depth = 0
                        for (char in phrase) {
                            if (char == open) depth++
                            if (char == close) depth--
                            assertTrue("A synthesis phrase must not start with an unmatched closer: $phrase", depth >= 0)
                        }
                        assertEquals("A synthesis phrase must retain complete parenthetical context: $phrase", 0, depth)
                    }
                }
                controller.shutdownAndAwait()
                val cpu = withContext(Dispatchers.IO) {
                    val referenceId = if (npuIdle) LamiSupertonicNpuBundle.MODEL_ID else LamiSupertonicNpuBundle.CPU_MODEL_ID
                    supertonicAuditionModels(context, normalChatPlayback = true, useUniDic = useUniDic).single { it.id == referenceId }
                }.open()
                val reference = mutableListOf<FloatArray>()
                val segments = JSONArray()
                try {
                    cpu.prewarm()
                    var pendingBreaks = 0
                    var previousQuiet = 0
                    var referenceFrames = 0
                    var hasSpeech = false
                    var afterExample = false
                    var afterComma = false
                    val preparedPhrases = mutableMapOf<String, ChatReplyPcm>()
                    val preparedBlocks = mutableMapOf<String, List<FloatArray>>()
                    for (phrase in phrases) {
                        if (ChatReplyPacing.isComma(phrase)) {
                            afterComma = true
                            continue
                        }
                        if (phrase.isBlank()) {
                            pendingBreaks = (pendingBreaks + ChatReplyPacing.breakCount(phrase)).coerceAtMost(2)
                            continue
                        }
                        val padding = ChatReplyPacing.additionalSilenceFrames(pendingBreaks, previousQuiet, hasSpeech, afterExample, afterComma)
                        if (padding > 0) { reference += FloatArray(padding); referenceFrames += padding }
                        val startFrame = referenceFrames
                        val prepared = preparedPhrases[phrase] ?: run {
                            val raw = mutableListOf<FloatArray>()
                            cpu.stream(phrase) { raw += it.copyOf() }
                            ChatReplyPacing.prepare(phrase, raw).also { preparedPhrases[phrase] = it }
                        }
                        reference += preparedBlocks.getOrPut(phrase) { prepared.blocks().toList() }
                        referenceFrames += prepared.size
                        segments.put(JSONObject().put("text", phrase).put("start_frame", startFrame)
                            .put("end_frame", referenceFrames).put("preceding_breaks", if (hasSpeech) pendingBreaks else 0)
                            .put("example_label", ChatReplyPacing.isExampleLabel(phrase))
                            .put("preceding_example", hasSpeech && afterExample)
                            .put("preceding_comma", hasSpeech && afterComma))
                        pendingBreaks = 0
                        previousQuiet = prepared.trailingQuietFrames()
                        hasSpeech = true
                        afterExample = ChatReplyPacing.isExampleLabel(phrase)
                        afterComma = false
                    }
                } finally { withContext(NonCancellable) { cpu.close() } }
                val actual = mergeTtsSweepPcm(captured)
                val expected = mergeTtsSweepPcm(reference)
                assertTtsReplyWithShortenedTail(expected, actual)
                segments.getJSONObject(segments.length() - 1).put("end_frame", actual.size)
                assertTrue("AudioTrack must play every supplied speech frame", drained.await().second >= actual.size)
                writeWav(directory.resolve("reported-reply.wav"), actual)
                val report = JSONObject().put("directory", directory.path).put("phrases", JSONArray(phrases)).put("fixture", fixture)
                    .put("headless", foreground == null)
                    .put("mode", if (npuIdle) "npu-idle" else "cpu-overlap").put("segments", segments)
                    .put("samples", actual.size).put("played_frames", drained.await().second).put("underruns", drained.await().first)
                    .put("tracks", tracks).put("output_type", speaker.type).put("pcm_bit_exact", true)
                    .put("trimmed_tail_frames", expected.size - actual.size)
                    .put("text_complete", true).put("audio_before_text_finished_ms", feedFinishedAt - playedAt)
                    .put("pcm_sha256", ttsSweepPcmSha(actual))
                directory.resolve("report.json").writeText(report.toString(2))
                instrumentation.sendStatus(0, Bundle().apply { putString("parenthetical_replay", report.toString()) })
            }
        } finally {
            withContext(NonCancellable) { withTimeout(20_000) { controller.shutdownAndAwait() } }
            foreground?.close()
        }
    }

    private fun contextStressText(): String {
        val rows = InstrumentationRegistry.getInstrumentation().context.assets.open("tts/stress.tsv")
            .bufferedReader().use { it.readLines() }
        return rows.drop(1).first { it.startsWith("all-ordered-pairs\t") }.substringAfter('\t')
            .replace("\\n", "\n")
    }

    @Test fun capturesTheReportedParentheticalClause() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e supertonicParentheticalProbe true",
            arguments.getString("supertonicParentheticalProbe") == "true")
        val probeFixture = arguments.getString("supertonicProbeFixture")
        val intonation = probeFixture?.startsWith("intonation") == true || probeFixture in listOf("clarity", "travel-story", "fact", "clear-high-diction", "clean-ending", "three-readings")
        val factContext = if (probeFixture == "fact") recentFactClause(instrumentation.targetContext) else null
        if (probeFixture == "fact") instrumentation.sendStatus(0, Bundle().apply {
            putString("fact_context", JSONObject().put("clause", factContext ?: JSONObject.NULL).toString())
        })
        val fixtures = if (probeFixture == "asr-punctuation") linkedMapOf(
            "format-greeting" to "こんにちは。音声入力のテストです。",
            "format-clauses" to "明日は晴れますが、午後は雨です。",
        ) else if (probeFixture == "reported-place-time") linkedMapOf(
            "adachi" to "足立区",
            "seventeenth" to "17日",
            "zero-minute" to "00分",
            "place-date-time" to "足立区の予定は17日の10時00分です。",
        ) else if (probeFixture == "intonation-boundary-candidates") linkedMapOf(
            "hello-bang" to "こんにちは！",
            "hello-period" to "こんにちは。",
            "help-original" to "手伝ってほしい作業はありますか？",
            "help-hira-stem" to "てつだってほしい作業はありますか？",
            "help-kanji-hira-work" to "手伝ってほしいさぎょうはありますか？",
            "help-all-hira" to "てつだってほしいさぎょうはありますか？",
            "chat-aside" to "（雑談）",
            "chat-bare" to "雑談。",
            "chat-hira-aside" to "（ざつだん）",
            "chat-hira-bare" to "ざつだん。",
            "chat-kata-aside" to "（ザツダン）",
            "chat-kata-bare" to "ザツダン。",
        ) else if (probeFixture == "intonation-boundary-noise") linkedMapOf(
            "hello" to "こんにちは！",
            "help" to "手伝ってほしい作業はありますか？",
            "talk" to "話したいことはありますか？",
            "chat" to "（雑談）",
            "news" to "（最新ニュースなど）",
        ) else if (probeFixture == "intonation-idea") linkedMapOf(
            "idea-original-bare" to "アイデア出し。",
            "idea-mixed-bare" to "アイデアだし。",
            "idea-hira-bare" to "あいであだし。",
            "idea-kata-bare" to "アイデアダシ。",
            "idea-original-aside" to "（アイデア出しなど）",
            "idea-mixed-aside" to "（アイデアだしなど）",
            "idea-hira-aside" to "（あいであだしなど）",
            "idea-kata-aside" to "（アイデアダシなど）",
            "idea-original-context" to "アイデア出しをお手伝いします。",
            "idea-mixed-context" to "アイデアだしをお手伝いします。",
            "idea-hira-context" to "あいであだしをお手伝いします。",
            "idea-kata-context" to "アイデアダシをお手伝いします。",
        ) else if (probeFixture == "intonation-search-short") linkedMapOf(
            "short-kata" to "調べ物（ジョウホウケンサク）",
            "short-hira" to "調べ物（じょうほうけんさく）",
            "short-mixed-tail" to "調べ物（じょうほうケンサク）",
            "short-mixed-last" to "調べ物（じょうほうけんさク）",
            "short-hira-inner-period" to "調べ物（じょうほうけんさく。）",
            "short-hira-outer-period" to "調べ物（じょうほうけんさく）。",
            "short-kata-long" to "調べ物（ジョーホーケンサク）",
            "short-hira-long" to "調べ物（じょーほーけんさく）",
        ) else if (probeFixture == "intonation-search") linkedMapOf(
            "search-hira" to "じょうほうけんさく",
            "search-kata" to "ジョウホウケンサク",
            "search-hira-aside" to "調べ物（じょうほうけんさく、定義の説明など）",
            "search-kata-aside" to "調べ物（ジョウホウケンサク、定義の説明など）",
            "search-long-aside" to "調べ物（ジョーホーケンサク、定義の説明など）",
            "search-hira-sentence" to "じょうほうけんさくをお手伝いします。",
            "search-kata-sentence" to "ジョウホウケンサクをお手伝いします。",
        ) else if (probeFixture == "three-readings") linkedMapOf(
            "science-hira" to "かがく",
            "science-kata" to "カガク",
            "science-kanji" to "科学",
            "science-hira-period" to "かがく。",
            "science-kata-period" to "カガク。",
            "science-hira-list" to "（かがく）",
            "science-kata-list" to "（カガク）",
            "science-hira-context" to "身近なかがくについて調べます。",
            "science-kata-context" to "身近なカガクについて調べます。",
            "science-kanji-context" to "身近な科学について調べます。",
            "summary-hira" to "ようやく",
            "summary-kata" to "ヨウヤク",
            "summary-long" to "ヨーヤク",
            "summary-kanji" to "要約",
            "summary-hira-list" to "（ようやく）",
            "summary-kata-list" to "（ヨウヤク）",
            "summary-long-list" to "（ヨーヤク）",
            "summary-hira-context" to "この文章をようやくします。",
            "summary-kata-context" to "この文章をヨウヤクします。",
            "summary-long-context" to "この文章をヨーヤクします。",
            "summary-hlong-bare" to "よーやく",
            "summary-hlong-list" to "（よーやく）",
            "summary-hlong-double" to "よおやく",
            "summary-hlong-double-list" to "（よおやく）",
            "summary-hlong-period" to "ようやく。",
            "summary-hlong-dash-period" to "よーやく。",
            "mail-hira" to "めえる",
            "mail-long" to "めーる",
            "mail-kata" to "メール",
            "mail-hira-list" to "（めえる）",
            "mail-long-list" to "（めーる）",
            "mail-kata-list" to "（メール）",
            "mail-hira-context" to "めえるの作成をお手伝いします。",
            "mail-long-context" to "めーるの作成をお手伝いします。",
            "mail-kata-context" to "メールの作成をお手伝いします。",
        ) else if (probeFixture == "clean-ending") linkedMapOf(
            "history-hira" to "れきし",
            "history-hira-period" to "れきし。",
            "history-kata" to "レキシ",
            "history-kata-period" to "レキシ。",
            "history-hira-context" to "れきしについてお話しします。",
            "history-kata-context" to "レキシについてお話しします。",
            "history-kanji-context" to "歴史についてお話しします。",
            "masu-confirm" to "確認します。",
            "masu-confirm-kata" to "確認しマス。",
            "masu-help" to "お手伝いします。",
            "masu-help-kata" to "お手伝いしマス。",
            "masu-imasu" to "ラミィはここにいます。",
            "masu-yoroshiku" to "今日もよろしくお願いします。",
            "masu-knowledge" to "ちしきの確認をお手伝いします。",
            "masu-greeting" to "こんにちは。お手伝いします。",
        ) else if (probeFixture == "clear-high-diction") linkedMapOf(
            "history-bare-hira" to "れきし",
            "history-period-hira" to "れきし。",
            "history-bracket-hira" to "（れきし）",
            "history-bracket-kata" to "（レキシ）",
            "story-context-kanji" to "短い物語の作成をお手伝いします。",
            "story-context-hira" to "みじかいものがたりの作成をお手伝いします。",
            "story-context-mixed" to "短いものがたりの作成をお手伝いします。",
            "story-context-kana-prefix" to "みじかい物語の作成をお手伝いします。",
            "story-context-kata" to "ミジカイモノガタリの作成をお手伝いします。",
            "search-context-hira" to "調べ物（じょうほうけんさく）",
            "search-context-kata" to "調べ物（ジョウホウケンサク）",
            "search-label-hira" to "（じょうほうけんさく）",
        ) else if (probeFixture == "fact") linkedMapOf(
            "fact-bare-kanji" to "事実",
            "fact-bare-hiragana" to "じじつ",
            "fact-bare-katakana" to "ジジツ",
            "fact-period-kanji" to "事実。",
            "fact-period-hiragana" to "じじつ。",
            "fact-period-katakana" to "ジジツ。",
            "fact-list-kanji" to "（事実）",
            "fact-list-hiragana" to "（じじつ）",
            "fact-list-katakana" to "（ジジツ）",
            "fact-context-kanji" to "事実を確認します。",
            "fact-context-hiragana" to "じじつを確認します。",
            "fact-context-katakana" to "ジジツを確認します。",
            "fact-suffix-kanji" to "これは事実です。",
            "fact-suffix-hiragana" to "これはじじつです。",
            "fact-suffix-katakana" to "これはジジツです。",
            "fact-sequence-kanji" to "事実、意見、推測を分けて説明します。",
            "fact-sequence-hiragana" to "じじつ、意見、推測を分けて説明します。",
            "fact-adverb-kanji" to "事実上の変更はありません。",
            "fact-adverb-hiragana" to "じじつじょうの変更はありません。",
        ).also { cases -> factContext?.let { raw ->
            val clean = SpeechTextBuilder.build(io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts(raw))
            val clause = LamiSupertonicJapaneseText.normalize(clean)
            cases["reported-kanji"] = clause
            cases["reported-hiragana"] = clause.replace("事実", "じじつ")
            cases["reported-katakana"] = clause.replace("事実", "ジジツ")
        } } else if (probeFixture == "travel-story") linkedMapOf(
            "destination-bare-kanji" to "旅行先",
            "destination-bare-hiragana" to "りょこうさき",
            "destination-bare-katakana" to "リョコウサキ",
            "destination-bare-long-vowel" to "りょこーさき",
            "destination-list-kanji" to "（旅行先）",
            "destination-list-hiragana" to "（りょこうさき）",
            "destination-list-katakana" to "（リョコウサキ）",
            "destination-list-long-vowel" to "（りょこーさき）",
            "destination-context-kanji" to "旅行先のご相談",
            "destination-context-hiragana" to "りょこうさきのご相談",
            "destination-context-katakana" to "リョコウサキのご相談",
            "story-bare-kanji" to "短い物語",
            "story-bare-hiragana" to "みじかいものがたり",
            "story-bare-katakana" to "ミジカイモノガタリ",
            "story-bare-mixed" to "短いものがたり",
            "story-list-kanji" to "（短い物語）",
            "story-list-hiragana" to "（みじかいものがたり）",
            "story-list-katakana" to "（ミジカイモノガタリ）",
            "story-list-mixed" to "（短いものがたり）",
            "story-context-kanji" to "短い物語の作成をお手伝いします。",
            "story-context-hiragana" to "みじかいものがたりの作成をお手伝いします。",
            "story-context-mixed" to "短いものがたりの作成をお手伝いします。",
        ) else if (probeFixture == "clarity") linkedMapOf(
            "knowledge-bare-kanji" to "知識",
            "knowledge-bare-hiragana" to "ちしき",
            "knowledge-bare-katakana" to "チシキ",
            "knowledge-list-kanji" to "（知識）",
            "knowledge-list-hiragana" to "（ちしき）",
            "knowledge-list-katakana" to "（チシキ）",
            "mail-bare-katakana" to "メール",
            "mail-bare-hiragana" to "めーる",
            "mail-bare-long-vowel" to "めえる",
            "mail-list-katakana" to "（メール）",
            "mail-list-hiragana" to "（めーる）",
            "mail-list-long-vowel" to "（めえる）",
            "plan-bare-kanji" to "企画",
            "plan-bare-hiragana" to "きかく",
            "plan-bare-katakana" to "キカク",
            "plan-list-kanji" to "（企画）",
            "plan-list-hiragana" to "（きかく）",
            "plan-list-katakana" to "（キカク）",
            "plan-tail-kanji" to "（企画など）",
            "plan-tail-hiragana" to "（きかくなど）",
            "plan-tail-katakana" to "（キカクなど）",
            "mail-context-katakana" to "メールの作成をお手伝いします。",
            "mail-context-hiragana" to "めーるの作成をお手伝いします。",
            "mail-context-long-vowel" to "めえるの作成をお手伝いします。",
            "context-kanji" to "知識の確認や、メールの作成、企画のご相談などをお手伝いします。",
            "context-hiragana" to "ちしきの確認や、めーるの作成、きかくのご相談などをお手伝いします。",
            "context-katakana" to "チシキの確認や、メールの作成、キカクのご相談などをお手伝いします。",
        ) else if (probeFixture == "intonation-list") linkedMapOf(
            "writing-list-kanji" to "（文章の作成）",
            "writing-list-hiragana" to "（ぶんしょうのさくせい）",
            "writing-list-katakana" to "（ブンショウノサクセイ）",
            "writing-bare-kanji" to "文章の作成",
            "writing-bare-hiragana" to "ぶんしょうのさくせい",
            "writing-bare-katakana" to "ブンショウノサクセイ",
        ) else if (intonation) linkedMapOf(
            "history-list-hiragana" to "（れきし）",
            "history-list-katakana" to "（レキシ）",
            "history-list-kanji" to "（歴史）",
            "history-hiragana" to "れきし。",
            "history-katakana" to "レキシ。",
            "history-kanji" to "歴史。",
            "history-context-hiragana" to "れきしについてお話しします。",
            "history-context-katakana" to "レキシについてお話しします。",
            "history-context-kanji" to "歴史についてお話しします。",
            "writing-kanji" to "文章の作成。",
            "writing-hiragana" to "ぶんしょうのさくせい。",
            "writing-katakana" to "ブンショウノサクセイ。",
            "writing-long-vowels" to "ぶんしょーのさくせー。",
            "writing-context-kanji" to "文章の作成をお手伝いします。",
            "writing-context-hiragana" to "ぶんしょうのさくせいをお手伝いします。",
            "writing-context-katakana" to "ブンショウノサクセイをお手伝いします。",
            "writing-context-long-vowels" to "ぶんしょーのさくせーをお手伝いします。",
        ) else if (arguments.getString("supertonicProbeFixture") == "example-pause") linkedMapOf(
            "colon" to "（例：文章の作成、ようやく、翻訳、アイデア出しなど）",
            "comma" to "（例、文章の作成、ようやく、翻訳、アイデア出しなど）",
            "kana-comma" to "（れい、文章の作成、ようやく、翻訳、アイデア出しなど）",
            "for-example" to "（たとえば、文章の作成、ようやく、翻訳、アイデア出しなど）",
        ) else linkedMapOf(
            "open" to "調べ物（情報検索、",
            "balanced" to "調べ物（情報検索、定義の説明など）",
            "flat-open" to "調べ物、情報検索、",
            "flat-balanced" to "調べ物、情報検索、定義の説明など。",
            "kana-open" to "調べ物、じょうほうけんさく、",
        )
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/supertonic-parenthetical-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val foreground = if (arguments.getString("supertonicProbeHeadless") == "true") null
            else QwenBenchmarkForeground.launch(context)
        val rows = JSONArray()
        val prefixes = arguments.getString("supertonicProbeCasePrefixes")?.split(',').orEmpty()
        val selectedFixtures = fixtures.filterKeys { name -> prefixes.isEmpty() || prefixes.any(name::startsWith) }
        check(selectedFixtures.isNotEmpty())
        val probeProsody = arguments.getString("supertonicProbeSpeed")?.toFloat()?.let {
            SupertonicPhraseProsody(it, arguments.getString("supertonicProbeGain")?.toFloat() ?: 1f)
        }
        val probeSteps = arguments.getString("supertonicProbeSteps")?.toInt()
        val normalChatProbe = arguments.getString("supertonicProbeNormalChat") == "true"
        val selectedBackends = arguments.getString("supertonicProbeBackends")?.split(',').orEmpty()
        try {
            val models = withContext(Dispatchers.IO) {
                supertonicAuditionModels(context, normalChatPlayback = normalChatProbe,
                    speechProsodyOverride = probeProsody, generationStepsOverride = probeSteps,
                    useUniDic = arguments.getString("supertonicProbeUseUniDic") != "false") +
                    if (intonation) androidAuditionModels(context) else emptyList()
            }
            val backends = listOf("cpu" to LamiSupertonicNpuBundle.CPU_MODEL_ID, "npu" to LamiSupertonicNpuBundle.MODEL_ID) +
                if (intonation) listOf("android" to ANDROID_VOICE_MODEL_ID) else emptyList()
            for ((backend, id) in backends) {
                if (selectedBackends.isNotEmpty() && backend !in selectedBackends) continue
                val model = models.single { it.id == id }
                check(model.unavailableReason == null) { model.unavailableReason.orEmpty() }
                val session = withContext(Dispatchers.Main) { model.open() }
                try {
                    session.prewarm()
                    for ((name, text) in selectedFixtures) {
                        val parts = mutableListOf<FloatArray>()
                        // Compare exactly specified graphemes without the pronunciation dictionary.
                        val inputs = if (intonation) listOf(text) else model.splitText(text)
                        for (phrase in inputs) session.stream(phrase) { parts += it.copyOf() }
                        val raw = parts.fold(FloatArray(0)) { a, b -> a + b }
                        writeWav(directory.resolve("$backend-$name.wav"), raw)
                        val prepared = ChatReplyPcm.prepare(parts, trailingPauseMillis = 160).blocks().toList()
                            .fold(FloatArray(0)) { a, b -> a + b }
                        writeWav(directory.resolve("$backend-$name-trimmed.wav"), prepared)
                        rows.put(JSONObject().put("backend", backend).put("case", name).put("text", text)
                            .put("native_speed_override", probeProsody?.speed?.toDouble() ?: JSONObject.NULL)
                            .put("native_steps_override", probeSteps ?: JSONObject.NULL)
                            .put("normal_chat_probe", normalChatProbe)
                            .put("native_inputs", JSONArray(inputs.map {
                                LamiSupertonicJapaneseText.nativeInput(it, arguments.getString("supertonicProbeUseUniDic") != "false")
                            }))
                            .put("samples", raw.size).put("trimmed_samples", prepared.size))
                    }
                } finally { withContext(NonCancellable) { session.close() } }
            }
        } finally { foreground?.close() }
        val report = JSONObject().put("directory", directory.path).put("cases", rows).put("frontend_bypassed", intonation)
        directory.resolve("report.json").writeText(report.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("parenthetical_probe", report.toString()) })
    }

    private fun writeWav(file: File, samples: FloatArray) {
        writeTtsSweepWav(file, samples)
    }

    /** Read only the latest matching assistant clause; never migrate or modify the user's DB. */
    private fun recentFactClause(context: android.content.Context): String? = runCatching {
        val file = context.getDatabasePath("chat-database")
        if (!file.isFile) return@runCatching null
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT message FROM chat_table WHERE isSendbyMe=0 AND instr(message,?)>0 ORDER BY messageID DESC LIMIT 1",
                arrayOf("事実")).use { rows ->
                if (!rows.moveToFirst()) return@use null
                val text = rows.getString(0)
                val at = text.indexOf("事実")
                val punctuation = charArrayOf('。', '！', '？', '!', '?', '\n')
                val start = maxOf(0, at - 40, text.lastIndexOfAny(punctuation, at - 1) + 1)
                val next = text.indexOfAny(punctuation, at + 2).takeIf { it >= 0 }?.plus(1) ?: text.length
                text.substring(start, minOf(next, at + 60))
            }
        }
    }.getOrNull()

    private companion object {
        const val TRAVEL_STORY_REPLY = "はい、喜んでお手伝いします。\n\n" +
            "ご相談はありますか？（例：旅行先、短い物語）\n" +
            "旅行先のご相談、短い物語の作成をお手伝いします。\n" +
            "知識、メール、企画、文章の作成、要約、情報検索にも対応します。\n\n" +
            "項目は、旅行先、短い物語。"

        const val CLARITY_REPLY = "はい、喜んでお手伝いします。\n\n" +
            "ご相談はありますか？（例：知識、メール、企画など）\n" +
            "知識の確認、メールの作成、企画のご相談をお手伝いします。\n" +
            "文章の作成、要約、情報検索にも対応します。\n\n" +
            "項目は、知識、メール、企画。"

        const val COMMA_REPLY = "はい、喜んでお手伝いします。\n\n" +
            "ご相談はありますか？（例：歴史、科学、映画、音楽など）\n" +
            "調べ物（情報検索、定義の説明など）\n" +
            "文章の作成、要約、翻訳をお手伝いします。\n\n" +
            "最後まで、順番にご案内します。"

        const val SUMMARY_REPLY = "こんにちは！今日はどのようなご用件でしょうか？😊\n\n" +
            "* **何か知りたいこと**はありますか？（例：歴史、科学、最新ニュースなど）\n" +
            "* **手伝ってほしい作業**はありますか？（例：文章の作成、要約、翻訳、アイデア出しなど）\n" +
            "* **話したいこと**はありますか？（雑談、気分転換など）\n\nお気軽にご相談ください！✨"

        const val FACT_REPLY = "* **質問に答える** (事実、知識など)\n\n" +
            "事実。\n（事実）\n(事実)\n\n" +
            "事実を確認します。\nこれは事実です。\n事実上の変更はありません。\n\n" +
            "確認は以上です。"

        const val REPORTED_REPLY = "こんにちは！😊 今日はいかがお過ごしですか？\n\n" +
            "何かお手伝いできることはありますか？例えば…\n\n" +
            "* **調べ物**（情報検索、定義の説明など）\n" +
            "* **文章作成**（メール、ブログ記事、アイデア出しなど）\n" +
            "* **翻訳**\n* **雑談相手**\n* **学習のお手伝い**（語学練習、知識の確認など）\n\n" +
            "どうぞ、お気軽にご要望を教えてくださいね！✨"
    }
}
