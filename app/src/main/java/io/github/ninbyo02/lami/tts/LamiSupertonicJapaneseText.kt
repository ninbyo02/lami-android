package io.github.ninbyo02.lami.tts

/** Prepares Japanese readings and punctuation only in the text sent to Supertonic. */
internal object LamiSupertonicJapaneseText {
    private const val DIGIT = "[0-9０-９]"
    private const val ALNUM = "A-Za-zＡ-Ｚａ-ｚ0-9０-９_"
    private const val START = "(?<![$ALNUM+＋−－/／.．-])(?<!$DIGIT[,:，：])"
    private const val END = "(?![$ALNUM]|[.,:．，：]$DIGIT)"
    private const val SIGN = "[+＋−－-]"
    private const val WHOLE = "(?:$DIGIT{1,3}(?:[,，]$DIGIT{3})+|$DIGIT+)"
    private const val KM = "[kKｋＫ][mMｍＭ]"

    private val protectedSpans = speechLiteralSpans
    private val quantity = Regex("$START($SIGN?)(?=$DIGIT|[.．]$DIGIT)($WHOLE)?(?:[.．]($DIGIT+))?[ \\t　]*" +
        "([VＶAＡWＷ](?![型形版])|[%％](?![ \\t]*[$ALNUM])|$KM(?![ \\t　]*[/／²³])|キロメートル|メートル|円|℃|°[ \\t]*[CcＣｃ])$END")
    private val kilometer = Regex(KM)
    private val quantityPrefix = Regex("$START$SIGN?$DIGIT+(?:[,，]$DIGIT{0,3})*(?:[.．]$DIGIT*)?" +
        "(?:[ \\t　]*[kKｋＫ][mMｍＭ]?)?[ \\t　]*$")
    private val digits = listOf("ゼロ", "イチ", "ニ", "サン", "ヨン", "ゴ", "ロク", "ナナ", "ハチ", "キュウ")
    private val counterSpellings = listOf("17日", "１７日", "1７日", "１7日",
        "0分", "０分", "00分", "００分", "0０分", "０0分")
    private val counterReadings = listOf("じゅうしちにち", "ぜろふん")
    private val readings = mapOf(
        "足立区" to "あだちく",
        // Compared appointment names need their Japanese compound reading.
        // Keep other surnames and medical nouns in their original context.
        "お茶の水・井上眼科" to "おちゃのみず、いのうえがんか",
        "お茶の水" to "おちゃのみず", "井上眼科" to "いのうえがんか",
        "担当医師" to "たんとういし", "新患医師" to "しんかんいし",
        "受付場所" to "うけつけばしょ", "総合受付" to "そうごううけつけ", "受付" to "うけつけ",
        // Keep the conditional /ba/ with its adjective through both streaming
        // and synthesis limits; the unchanged hiragana is clear when complete.
        "よろしければ" to "よろしければ", "宜しければ" to "よろしければ",
        "描写" to "びょうしゃ",
        // The written science word keeps its initial accent in both backends.
        "歴史" to "れきし", "科学" to "科学",
        "喜んで" to "よろこんで", "映画" to "えいが", "音楽" to "おんがく", "要約" to "ヨーヤク",
        "情報検索" to "じょうほうけんさく",
        // This complete suffix context has clearer prosody in its original spelling.
        "企画など" to "企画など",
        // Keep the long-vowel spelling in connected mail phrases. Standalone
        // labels use the separately compared bracketed reading below.
        "知識" to "ちしき", "メール" to "メール", "企画" to "きかく",
        // The parenthetical kanji label detached its final syllable. Keep the
        // compared connected compound, and give the label an explicit reading.
        "事実上" to "事実上", "事実" to "じじつ",
        // Travel keeps its compared connected spelling. Story needs the explicit
        // compound reading in sentences as well as labels on the learned voice.
        "旅行先の" to "旅行先の", "旅行先を" to "旅行先を",
        "短い物語の" to "短いものがたりの", "短い物語を" to "短いものがたりを",
        "旅行先" to "リョコウサキ", "短い物語" to "短いものがたり",
        // The isolated compound lost its final 相手 in both native backends.
        "雑談相手" to "ざつだんあいて",
        // UniDic: ユーウツ, four morae and flat accent. Mixed kana keeps
        // the third /u/ and final /ts/ without adding a pause inside the word.
        "憂鬱" to "ユウうつ", "憂うつ" to "ユウうつ",
        "ユウウツ" to "ユウうつ", "ユーウツ" to "ユウうつ", "ゆううつ" to "ユウうつ",
    )
    private val readingWords = Regex(readings.keys.sortedByDescending(String::length).joinToString("|") { Regex.escape(it) })
    private val pronunciationOverrides = Regex((readings.keys + readings.values + counterReadings + listOf(WRITING_READING))
        .distinct().sortedByDescending(String::length).joinToString("|") { Regex.escape(it) })
    private val exampleLabel = Regex("(?<![\\p{L}\\p{N}])例[:：]")
    private val searchAside = Regex("(調べ物[ \\t　]*[（(])(?:情報検索|じょうほうけんさく)(?=[、，,）)])")
    private val mailAside = Regex("([（(][ \\t　]*)(?:メール|めえる|めーる)(?=[、，,）)])")
    private val writingLabel = Regex("(?<![\\p{L}\\p{N}])文章の作成(?![\\p{L}\\p{N}])")
    private const val WRITING_READING = "ぶんしょうのさくせい"
    private val particles = "のをにがはともでへや"
    private val ideaDraftingReadings = listOf("アイデア出し", "アイデアだし", "アイデアダシ", "あいであだし")
    private val nativeReadingWords = Regex("ユウうつ|ジョウホウケンサク|アイデア(?:出し|だし|ダシ)|てつだって|" +
        "ひとけ(?=のない道(?![\\p{sc=Han}\\p{sc=Katakana}]))")
    private fun connectedReadings(words: Collection<String>): List<String> = buildList {
        addAll(words)
        for (word in words.distinct()) {
            if (word.lastOrNull()?.isLetter() != true || word.last() in particles) continue
            for (suffix in particles + "。！？!?、，,") add(word + suffix)
        }
    }
    private val readingBoundary = ProtectedReadingBoundary(connectedReadings(readings.keys + ideaDraftingReadings + counterSpellings + listOf("例：", "例:", "文章の作成")))
    private val normalizedBoundary = ProtectedReadingBoundary(connectedReadings(
        readings.keys + readings.values + ideaDraftingReadings + counterSpellings + counterReadings + listOf("レキシ", "かがく", "カガク", "ようやく", "ヨウヤク", "よーやく", "めえる", "めーる",
            "ジョウホウケンサク", WRITING_READING, "文章の作成", "れい、")))

    /** Keep a reading token together, including a prefix still waiting for its next token. */
    fun splitsReading(text: String, boundary: Int): Boolean = readingBoundary.splits(text, boundary) ||
        LamiJapaneseLoanwords.splits(text, boundary) ||
        SpeechJapaneseDateTime.splitsReading(text, boundary) ||
        SpeechUnits.splitsReading(text, boundary) ||
        SpeechQualityRuntime.currentSnapshot.splits(text, boundary) ||
        LamiUniDicPronunciation.protectsBoundaryIfPrepared(text, boundary)

    fun quantityRanges(text: String): List<IntRange> = quantity.findAll(text).map { it.range }.toList()

    fun pendingQuantityStart(text: String): Int? = quantityPrefix.find(text)?.range?.first

    internal fun hasIdeaDraftingReading(text: String): Boolean = ideaDraftingReadings.any(text::contains)

    internal fun hasDepictionReading(text: String): Boolean =
        listOf("描写", "びょうしゃ", "ビョウシャ").any(text::contains)

    internal fun hasAppointmentReading(text: String): Boolean =
        listOf("井上眼科", "いのうえがんか", "総合受付", "そうごううけつけ", "受付場所", "うけつけばしょ").any(text::contains)

    internal fun pronunciationProtectedRanges(text: String): List<IntRange> =
        protectedSpans.findAll(text).map { it.range }.toList() + pronunciationOverrides.findAll(text).map { it.range }.toList()

    /** Keep the individually compared labels at their original synthesis settings. */
    fun isComparedReadingLabel(text: String): Boolean {
        val core = text.trim { it.isWhitespace() || it in "（()）「」『』【】［］[]。.!！?？" }
        return core in readings || core in readings.values || core in counterReadings || core == WRITING_READING || core == "レキシ" ||
            core == "ジョウホウケンサク"
    }

    /** Run only on the TTS worker, after source phrase/prosody selection. */
    internal fun nativeInput(text: String, useUniDic: Boolean = true): String {
        if (!useUniDic) return text
        // These individually compared forms avoid a detached breath before the
        // chat label and a transient after the greeting. Keep source punctuation
        // and layout for routing/pacing; only the model sees the native ending.
        if (text.trim() in listOf("こんにちは！", "こんにちは!")) return "こんにちは。"
        val label = text.trim { it.isWhitespace() || it in "（()）「」『』【】［］[]。.!！?？" }
        if (label == "雑談") return "雑談。"
        val standardized = JisX0213SpeechText.normalize(text, forSynthesis = true)
        // A script change makes the prefecture audible at the start of a long
        // address without inserting a pause or changing its postal reading.
        val placeNames = LamiPostalPronunciation.renderIfPrepared(standardized,
            VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS, forSupertonic = true)
        val contextual = LamiContextualPronunciation.render(placeNames, VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS)
        // Keep the kanji surrounding corrected names and allow the new, exact
        // predicate forms to take effect elsewhere in the same phrase.
        val pronunciation = if (placeNames == standardized) LamiUniDicPronunciation.render(contextual)
            else LamiUniDicPronunciation.renderContemporary(contextual)
        val spoken = SpeechJapaneseDateTime.nativeClockInput(SpeechJapaneseDateTime.nativeCalendarInput(
            nativeComparedReadings(pronunciation)))
        // The native normalizer otherwise inserts an ASCII period. Japanese
        // noun labels need their native ending, while compared labels retain
        // their individually measured shapes and synthesis settings.
        if (text in setOf("雰囲気", "流暢") || isComparedReadingLabel(text) || text.codePointCount(0, text.length) > 12 ||
            text.isEmpty() || text.any { !it.isLetter() && it != 'ー' && it != '・' } ||
            text.any { Character.UnicodeScript.of(it.code) !in listOf(
                Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA,
                Character.UnicodeScript.KATAKANA, Character.UnicodeScript.COMMON) }) return spoken
        val words = JapaneseMorphology.tokenize(text)
        val nominal = words.isNotEmpty() && words.all { it.isKnown && it.partOfSpeechLevel2 != "固有名詞" &&
            it.partOfSpeechLevel1 in listOf("名詞", "接頭詞") }
        return if (nominal) "$spoken。" else spoken
    }

    /** Keep the routing/cache label separate from the model's Japanese spelling.
     * The idea compound needs its complete kana reading with the compared
     * quality setting; its mixed spelling rushed the voiced syllables.
     * A hiragana stem keeps the search label's delivery steady, while its
     * katakana ending retains the final /ku/ in short parenthetical phrases.
     * The mixed kana blurred into 唯一 in independent on-device recognition.
     * UniDic's long-vowel spelling is clear in isolated words; ordinary hiragana
     * keeps the same four morae inside sentences. No rest or time-stretch is added.
     */
    private fun nativeComparedReadings(text: String): String {
        if (!nativeReadingWords.containsMatchIn(text)) return text
        val protected = protectedSpans.findAll(text).map { it.range }.toList()
        val reading = if (isComparedReadingLabel(text)) "ゆーうつ" else "ゆううつ"
        return nativeReadingWords.replace(text) { match ->
            if (protected.any { it.first <= match.range.last && it.last >= match.range.first }) match.value
            else when (match.value) {
                "ジョウホウケンサク" -> "じょうほうケンサク"
                "ユウうつ" -> reading
                "ひとけ" -> "ヒトケ"
                // The dictionary's kana verb produced an isolated unvoiced
                // prelude on this voice. Its native kanji keeps /te/ complete.
                "てつだって" -> "手伝って"
                else -> "あいであだし"
            }
        }
    }

    /** Preserve the compared CPU ending; HTP also saturated the bare place label. */
    internal fun prefersCpuDiction(text: String): Boolean = text == "丁寧" || text == "丁寧。" ||
        text.trim { it.isWhitespace() || it in "（()）「」『』【】［］[]。.!！?？" } == "あだちく"

    fun split(text: String): List<String> = split(text, null)

    fun split(text: String, onSentenceEnd: ((phraseIndex: Int) -> Unit)?): List<String> =
        ChatReplyPacing.splitLayout(normalize(text)) { line ->
            val learned = SpeechQualityCapture.current()?.snapshot ?: SpeechQualityRuntime.currentSnapshot
            val words = if (line.codePointCount(0, line.length) > VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS)
                LamiUniDicPronunciation.synthesisWordRanges(line) else emptyList()
            val dates = SpeechJapaneseDateTime.spokenTokenRanges(line)
            val places = LamiPostalPronunciation.scanIfPrepared(line).places
            val contextual = LamiContextualPronunciation.scan(line).readings
            val literals = speechLiteralSpans.findAll(line).map { it.range }
                .filter { line.codePointCount(it.first, it.last + 1) <= VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS }.toList()
            VoiceAuditionTextChunks.split(line, places, contextual) { source, end ->
                !normalizedBoundary.splits(source, end) && !LamiJapaneseLoanwords.splits(source, end) && !learned.splits(source, end) &&
                    words.none { end > it.first && end <= it.last } && dates.none { end > it.first && end <= it.last } &&
                    literals.none { end > it.first && end <= it.last }
            }
                .flatMap(ChatReplyPacing::splitExampleOpening)
                .flatMap(ChatReplyPacing::splitCommaPauses)
        }.mapIndexed { index, phrase ->
            // Keep the source boundary even when a compared reading removes the punctuation.
            if (onSentenceEnd != null && !ChatReplyPacing.isExampleLabel(phrase) && ChatReplyPacing.endsSentence(phrase)) {
                onSentenceEnd(index)
            }
            prepareStandaloneReading(phrase)
        }

    /** Use the individually compared punctuation for short Japanese labels. */
    private fun prepareStandaloneReading(phrase: String): String {
        fun stripBrackets(text: String) = text.trim { it.isWhitespace() || it in "（()）「」『』【】［］[]" }
        val core = stripBrackets(stripBrackets(phrase).trimEnd('。', '.'))
        return when (core) {
            WRITING_READING, "ちしき", "れきし", "ざつだんあいて", "びょうしゃ", "よろしければ" -> core
            "ユウうつ", "ゆーうつ" -> "ユウうつ"
            "科学", "かがく", "カガク" -> "科学"
            "ようやく", "ヨウヤク", "ヨーヤク", "よーやく" -> "よーやく"
            "メール", "めえる", "めーる" -> "（めえる）"
            // Bare hiragana keeps the complete final syllable in both backends.
            "レキシ" -> "れきし"
            "きかく", "リョコウサキ", "短いものがたり" -> "（$core）"
            "じじつ" -> "（$core）"
            else -> phrase
        }
    }

    fun normalize(text: String): String = buildString {
        var cursor = 0
        for (match in protectedSpans.findAll(text)) {
            append(normalizeProse(text.substring(cursor, match.range.first)))
            append(match.value)
            cursor = match.range.last + 1
        }
        append(normalizeProse(text.substring(cursor)))
    }

    private fun normalizeProse(text: String): String {
        val dated = SpeechJapaneseDateTime.render(JisX0213SpeechText.normalize(text))
        val quantities = quantity.replace(dated) { match ->
            val (_, sign, whole, fraction, unit) = match.groupValues
            val amount = whole.ifEmpty { "0" }.filter { it != ',' && it != '，' }.map { it.digitToInt().digitToChar() }
                .joinToString("").toLongOrNull()?.takeIf { it < 1_000_000_000_000 } ?: return@replace match.value
            val signReading = when (sign) {
                "" -> ""
                "+", "＋" -> "プラス"
                else -> "マイナス"
            }
            val unitReading = when (unit) {
                "V", "Ｖ" -> "ボルト"
                "A", "Ａ" -> "アンペア"
                "W", "Ｗ" -> "ワット"
                "%", "％" -> "パーセント"
                "メートル", "キロメートル" -> unit
                "円" -> "えん"
                else -> if (kilometer.matches(unit)) "キロメートル" else "度"
            }
            val fractionReading = if (fraction.isEmpty()) "" else "点" + fraction.map { digits[it.digitToInt()] }.joinToString("")
            // Keeping the place values explicit also removes a grouping comma before phrase splitting.
            val amountReading = if (unitReading == "メートル" || unitReading == "キロメートル" || unitReading == "えん") {
                val cardinal = SpeechJapaneseDateTime.cardinal(amount)
                val wholeReading = when {
                    // Use the connected reading before /k/ for exact hundreds of kilometres.
                    unitReading == "キロメートル" && fraction.isEmpty() && amount % 100 == 0L && amount % 1000 != 0L ->
                        cardinal.dropLast(1) + "っ"
                    // A script boundary preserves the initial /h/ of 八 in a spoken amount.
                    unitReading == "えん" -> cardinal.replace("はち", "ハチ")
                    else -> cardinal
                }
                wholeReading + if (fraction.isEmpty()) "" else
                    "てん" + fraction.map { SpeechJapaneseDateTime.cardinal(it.digitToInt().toLong()) }.joinToString("")
            } else kanjiNumber(amount) + fractionReading
            "$signReading$amountReading$unitReading"
        }
        // A colon alone has no audible separation here; kana plus a Japanese comma keeps a short pause.
        val examples = exampleLabel.replace(quantities, "れい、")
        // This heading + aside context otherwise weakens the final ku. Keep the
        // independently checked hiragana reading in other search contexts.
        val search = searchAside.replace(examples) { "${it.groupValues[1]}ジョウホウケンサク" }
        // Attached headings such as 文章作成（メール、…） need the earlier
        // clear aside reading; ordinary connected mail phrases keep メール.
        val mail = mailAside.replace(search) { "${it.groupValues[1]}めえる" }
        val writing = writingLabel.replace(mail, WRITING_READING)
        val addresses = if ("足立区" in writing) LamiPostalPronunciation.scanIfPrepared(writing).places else emptyList()
        return LamiJapaneseLoanwords.render(readingWords.replace(writing) { word ->
            if (addresses.any { it.start <= word.range.first && it.end > word.range.last + 1 }) word.value
            else readings.getValue(word.value)
        })
    }

    private fun kanjiNumber(number: Long): String {
        if (number == 0L) return digits[0]
        val kanji = "〇一二三四五六七八九"
        val groups = listOf(100_000_000L to "億", 10_000L to "万", 1L to "")
        return buildString {
            for ((power, suffix) in groups) {
                val group = (number / power % 10_000).toInt()
                if (group == 0) continue
                for ((place, unit) in listOf(1000 to "千", 100 to "百", 10 to "十", 1 to "")) {
                    val digit = group / place % 10
                    if (digit == 0) continue
                    if (digit != 1 || place == 1) append(kanji[digit])
                    append(unit)
                }
                append(suffix)
            }
        }
    }
}
