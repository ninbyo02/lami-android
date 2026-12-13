package io.github.ninbyo02.lami.tts

import com.atilika.kuromoji.ipadic.Token

/** UniDic exact-form pronunciations, using the application's existing small morphological analyzer. */
internal object LamiUniDicPronunciation {
    data class Change(val start: Int, val end: Int, val surface: String, val reading: String, val accentTypes: String)
    data class Result(val text: String, val changes: List<Change>, val wordRanges: List<IntRange>, val pendingPrefix: IntRange?)
    private data class Word(val start: Int, val end: Int, val tokens: List<Token>)
    private data class Dictionaries(val base: UniDicPronunciationLexicon, val contemporary: UniDicPronunciationLexicon) {
        val entryCount: Int get() = base.entryCount + contemporary.entryCount
        fun lookup(surface: String) = base.lookup(surface) ?: contemporary.lookup(surface)
        fun hasLongerPrefix(surface: String) = base.hasLongerPrefix(surface) || contemporary.hasLongerPrefix(surface)
    }
    @Volatile private var dictionary: Dictionaries? = null
    private val cache = object : LinkedHashMap<Pair<String, Boolean>, Result>(128, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Boolean>, Result>?) = size > 128
    }
    val isPrepared: Boolean get() = dictionary != null
    val entryCount: Int get() = dictionary?.entryCount ?: 0

    /** Called on the TTS worker, never from the streaming text/UI callback. */
    @Synchronized fun prepare(): Int {
        dictionary?.let { return it.entryCount }
        val loaded = Dictionaries(load("ja-pronunciation.bin.gz"), load("ja-cwj-202512.bin.gz"))
        JapaneseMorphology.tokenize("音声")
        dictionary = loaded
        return loaded.entryCount
    }

    private fun load(name: String): UniDicPronunciationLexicon =
        UniDicPronunciationLexicon.read(checkNotNull(javaClass.getResourceAsStream("/lami/tts/unidic/$name")))

    fun render(text: String): String = analyze(text).text

    fun renderContemporary(text: String): String = analyze(text, contemporaryOnly = true).text

    /** Background inspection only: ambiguous spellings are absent from this lexicon. */
    internal fun unambiguousReading(surface: String): String? {
        prepare()
        return dictionary?.lookup(surface)?.modelSpelling
    }

    /** Worker-only word protection at the synthesis limit; no UniDic loading. */
    internal fun synthesisWordRanges(text: String): List<IntRange> {
        if (text.length > 512 || text.none(::isJapanese)) return emptyList()
        return words(JapaneseMorphology.tokenize(text))
            .filter { it.end - it.start <= 24 && it.tokens.all(Token::isKnown) }
            .map { it.start until it.end }
    }

    /** Called only while consuming speech on the worker, including a cold first reply. */
    internal fun pendingStreamWordStart(text: String): Int? {
        if (text.length > 512 || text.none(::isJapanese)) return null
        val last = words(JapaneseMorphology.tokenize(text)).lastOrNull() ?: return null
        if (last.end != text.length || last.end - last.start > 24 ||
            last.tokens.first().partOfSpeechLevel1 in listOf("助詞", "助動詞", "記号")) return null
        val surface = text.substring(last.start, last.end)
        if (surface.none(::isJapanese) && last.tokens.first().partOfSpeechLevel2 != "数") return null
        // UniDic is a short-unit lexicon: 人工知能 is not necessarily one entry.
        // Keep the last morphological content word until its following fragment,
        // independent of UniDic readiness. Numbers stay with unfinished units.
        return last.start
    }

    fun analyze(text: String): Result = analyze(text, contemporaryOnly = false)

    private fun analyze(text: String, contemporaryOnly: Boolean): Result {
        if (text.length > 512 || text.none(::isHan)) return Result(text, emptyList(), emptyList(), null)
        val key = text to contemporaryOnly
        synchronized(cache) { cache[key]?.let { return it } }
        prepare()
        val lexicon = checkNotNull(dictionary)
        val lookup = if (contemporaryOnly) lexicon.contemporary::lookup else lexicon::lookup
        val tokens = JapaneseMorphology.tokenize(text)
        val words = words(tokens)
        val protected = LamiSupertonicJapaneseText.pronunciationProtectedRanges(text)
        val changes = mutableListOf<Change>()
        var remaining = (VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS - text.codePointCount(0, text.length)).coerceAtLeast(0)
        for (word in words) {
            if (protected.any { it.first < word.end && it.last >= word.start }) continue
            if (word.tokens.any { !it.isKnown || it.partOfSpeechLevel2 == "固有名詞" }) continue
            // Keep lexical/accent context in the grapheme model. Converting
            // adjacent content words into uninterrupted kana raised the register
            // and repeated syllables in native comparisons. Exact inflected
            // verb/adjective forms still correct model reading errors.
            if (word.tokens.first().partOfSpeechLevel1 !in listOf("動詞", "形容詞")) continue
            val surface = text.substring(word.start, word.end)
            if (surface.none(::isHan)) continue
            // A short-unit dictionary must not invent rendaku or counter readings
            // by concatenating unrelated readings of a noun compound.
            val entry = lookup(surface)
            if (entry != null) {
                val reading = hiragana(entry.modelSpelling)
                val extra = reading.codePointCount(0, reading.length) - surface.codePointCount(0, surface.length)
                if (extra <= remaining) {
                    changes += Change(word.start, word.end, surface, reading, entry.accentTypes)
                    remaining -= extra
                }
            } else if (word.tokens.none { it.partOfSpeechLevel2 == "数" } &&
                word.tokens.first().partOfSpeechLevel1 in listOf("動詞", "形容詞")) {
                // Use each inflected written form, not its dictionary-form lemma.
                for (token in word.tokens) {
                    if (token.surface.none(::isHan)) continue
                    val value = lookup(token.surface) ?: continue
                    val reading = hiragana(value.modelSpelling)
                    val extra = reading.codePointCount(0, reading.length) - token.surface.codePointCount(0, token.surface.length)
                    if (extra <= remaining) {
                        changes += Change(token.position, token.position + token.surface.length, token.surface, reading, value.accentTypes)
                        remaining -= extra
                    }
                }
            }
        }
        val spoken = buildString {
            var cursor = 0
            for (change in changes) {
                append(text, cursor, change.start)
                append(change.reading)
                cursor = change.end
            }
            append(text, cursor, text.length)
        }
        val ranges = words.filter { it.end - it.start <= 24 && it.tokens.all(Token::isKnown) }
            .map { it.start until it.end }
        val last = words.lastOrNull()
        val pending = last?.takeIf { it.end == text.length && it.end - it.start <= 24 &&
            lexicon.hasLongerPrefix(text.substring(it.start, it.end)) }?.let { it.start..it.end }
        return Result(spoken, changes, ranges, pending).also { synchronized(cache) { cache[key] = it } }
    }

    /** No dictionary I/O or initialization is permitted on this path. */
    fun protectsBoundaryIfPrepared(text: String, boundary: Int): Boolean {
        if (!isPrepared || boundary <= 0 || boundary > text.length || text.length > 512 || text.none(::isHan)) return false
        val result = analyze(text)
        return result.wordRanges.any { boundary > it.first && boundary <= it.last } ||
            result.pendingPrefix?.let { boundary > it.first && boundary <= it.last } == true
    }

    private fun words(tokens: List<Token>): List<Word> {
        val result = mutableListOf<Word>()
        var index = 0
        while (index < tokens.size) {
            val start = index
            val first = tokens[index]
            index++
            while (index < tokens.size && tokens[index - 1].position + tokens[index - 1].surface.length == tokens[index].position) {
                val next = tokens[index]
                val noun = first.partOfSpeechLevel1 in listOf("名詞", "接頭詞") &&
                    next.partOfSpeechLevel1 in listOf("名詞", "接頭詞")
                val inflection = first.partOfSpeechLevel1 in listOf("動詞", "形容詞") &&
                    (next.partOfSpeechLevel1 == "助動詞" || next.surface in listOf("て", "で", "ば"))
                if (!noun && !inflection) break
                index++
            }
            val end = tokens[index - 1].position + tokens[index - 1].surface.length
            result += Word(first.position, end, tokens.subList(start, index))
        }
        return result
    }

    private fun isHan(char: Char) = Character.UnicodeScript.of(char.code) == Character.UnicodeScript.HAN
    private fun isJapanese(char: Char) = when (Character.UnicodeScript.of(char.code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        else -> false
    }
    private fun hiragana(text: String) = text.map { if (it in 'ァ'..'ヶ') (it.code - 0x60).toChar() else it }.joinToString("")
}
