package io.github.ninbyo02.lami.tts

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Offline place, person and term readings with context for ambiguous spellings. */
internal object LamiPostalPronunciation {
    data class Place(val start: Int, val end: Int, val reading: String, val prefectureLength: Int, val originalLength: Int) {
        val extraLength: Int get() = (maxOf(reading.length, supertonicSpelling[reading]?.length ?: 0) - originalLength).coerceAtLeast(0)
        fun splits(boundary: Int): Boolean = boundary > start && boundary < end
    }

    data class Scan(val places: List<Place> = emptyList(), val pendingStart: Int? = null)

    // These spellings retain the station's onset and the words immediately after the feature.
    private val supertonicSpelling = mapOf("きれうりわり駅" to "きれうりわりえき", "しまんとがわ" to "シマントガワ",
        "あだたらやま" to "アダタラ山")

    @Volatile private var dictionary: Lexicon? = null
    val isPrepared: Boolean get() = dictionary != null

    private fun load(resource: String, cacheDirectory: File?): SpeechReadingIndex? = try {
        javaClass.getResourceAsStream("/lami/tts/$resource")?.use { SpeechReadingIndex.read(it, cacheDirectory) }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Initialize on a worker so inference callbacks and platform speech never open the resource. */
    @Synchronized
    fun prepare(cacheDirectory: File? = null) {
        if (dictionary != null) return
        dictionary = Lexicon(load("postal/ja-address-reading.bin.gz", cacheDirectory), listOfNotNull(
            load("names/ja-sudachi-full.bin.gz", cacheDirectory), load("names/ja-jmnedict.bin.gz", cacheDirectory),
        ))
    }

    fun prepareInBackground(cacheDirectory: File, onPrepared: () -> Unit = {}) {
        if (isPrepared) onPrepared() else CoroutineScope(Dispatchers.IO).launch {
            prepare(cacheDirectory)
            onPrepared()
        }
    }

    fun scanIfPrepared(text: String, keepPending: Boolean = false): Scan =
        dictionary?.scan(text, keepPending) ?: Scan()

    fun renderIfPrepared(text: String, maximumCodePoints: Int = Int.MAX_VALUE, forSupertonic: Boolean = false): String {
        val places = scanIfPrepared(text).places
        if (places.isEmpty()) return text
        var remaining = maximumCodePoints - text.codePointCount(0, text.length)
        return buildString(text.length) {
            var cursor = 0
            for (place in places) {
                val reading = if (forSupertonic) supertonicSpelling[place.reading] ?: place.reading else place.reading
                val extra = reading.codePointCount(0, reading.length) - text.codePointCount(place.start, place.end)
                if (extra > remaining) continue
                append(text, cursor, place.start)
                val prefixLength = if (forSupertonic) place.prefectureLength else 0
                for (index in 0 until prefixLength) {
                    val kana = reading[index]
                    append(if (kana in 'ぁ'..'ゖ') (kana.code + 0x60).toChar() else kana)
                }
                append(reading, prefixLength, reading.length)
                remaining -= extra
                cursor = place.end
            }
            append(text, cursor, text.length)
        }
    }

    private data class Candidate(val end: Int, val kind: Char, val reading: String, val contextStart: Int? = null)
    private data class Lookup(val candidates: List<Candidate>, val pending: Boolean)

    private class Lexicon(private val geography: SpeechReadingIndex?, private val names: List<SpeechReadingIndex>) {
        fun scan(text: String, keepPending: Boolean): Scan {
            val literals = speechLiteralSpans.findAll(text).iterator()
            var literal = if (literals.hasNext()) literals.next().range else null
            val places = mutableListOf<Place>()
            var pending: Int? = null
            var start = 0
            while (start < text.length) {
                if (literal != null && start >= literal.first) {
                    start = maxOf(start, literal.last + 1)
                    literal = if (literals.hasNext()) literals.next().range else null
                    continue
                }
                val point = text.codePointAt(start)
                val wordBoundary = start == 0 || !isNamePart(text.codePointBefore(start)) ||
                    Character.UnicodeScript.of(text.codePointBefore(start)) == Character.UnicodeScript.HIRAGANA ||
                    companyCues.any { startsBefore(text, start, it) }
                if (!wordBoundary || !isNamePart(point)) {
                    start += Character.charCount(point)
                    continue
                }
                val limit = literal?.first ?: text.length
                val lookup = lookup(geography, text, start, limit)
                if (keepPending && lookup.pending && pending == null) pending = start
                var selected = lookup.candidates.lastOrNull { geographicContext(text, start, it) }
                // Most qualified spellings follow directly from a prefecture and
                // a municipality+town entry. Store their concatenation only when
                // the prefecture resolves a conflict in that latter entry.
                val prefecture = lookup.candidates.firstOrNull { it.kind == 'P' }
                val afterPrefecture = if (prefecture == null) null else {
                    val next = skipAddressSpace(text, prefecture.end, limit)
                    val local = lookup(geography, text, next, limit)
                    if (keepPending && pending == null && (local.pending || next == text.length)) pending = start
                    local.candidates.lastOrNull { it.kind in "AQS" && geographicContext(text, next, it) }
                        ?.let { Candidate(it.end, it.kind, if (it.reading.isEmpty()) "" else prefecture.reading + it.reading) }
                }
                if (afterPrefecture != null && afterPrefecture.end > (selected?.end ?: start)) selected = afterPrefecture
                for (index in names) {
                    val named = lookup(index, text, start, limit)
                    if (keepPending && pending == null && (named.pending || named.candidates.any { waitsForNameCue(text, it) })) {
                        pending = leftCue(text, start, openingNameCues) ?: start
                    }
                    val context = named.candidates.asReversed().firstNotNullOfOrNull { contextualName(text, start, it) }
                        ?: continue
                    if ((context.contextStart ?: start) < (places.lastOrNull()?.end ?: 0)) continue
                    val current = selected
                    if (current == null || context.end > current.end) {
                        selected = context
                    } else if (context.end == current.end && current.kind in "HFCWTG" && current.reading != context.reading) {
                        selected = current.copy(reading = "")
                    }
                }
                if (selected == null) {
                    start += Character.charCount(point)
                } else {
                    if (selected.reading.isNotEmpty()) {
                        val head = prefecture?.reading?.takeIf {
                            it.length < selected.reading.length && selected.reading.startsWith(it)
                        }
                        val from = selected.contextStart ?: start
                        val reading = if (selected.kind == 'S') {
                            selected.reading.removeSuffix("えき") + "駅"
                        } else selected.reading
                        places += Place(from, selected.end, reading, head?.length ?: 0, text.codePointCount(from, selected.end))
                    }
                    start = selected.end
                }
            }
            val openingCue = if (keepPending) pendingNameCueStart(text) else null
            return Scan(places, listOfNotNull(pending, openingCue).minOrNull())
        }

        /** Narrow the sorted records by one key character at a time. */
        private fun lookup(index: SpeechReadingIndex?, text: String, start: Int, limit: Int): Lookup {
            if (index == null) return Lookup(emptyList(), false)
            var low = 0
            var high = index.size
            var cursor = start
            var offset = 0
            var particleAfterReading: String? = null
            val candidates = mutableListOf<Candidate>()
            while (cursor < limit && offset < 64 && low < high) {
                val point = text.codePointAt(cursor)
                val folded = JisX0213SpeechText.placeKey(point)
                val supplementary = Character.isSupplementaryCodePoint(folded)
                val first = if (supplementary) Character.highSurrogate(folded).code else folded
                for (unit in 0 until (if (supplementary) 2 else 1)) {
                    val char = if (unit == 0) first else Character.lowSurrogate(folded).code
                    low = lowerBound(index, low, high, offset, char)
                    if (low == high || index.keyUnit(low, offset) != char) return Lookup(candidates, false)
                    high = lowerBound(index, low, high, offset, char + 1)
                    offset++
                }
                cursor += Character.charCount(point)
                if (index.keyUnit(low, offset) == '\t'.code) {
                    val kind = index.category(low)
                    val reading = index.reading(low)
                    val owner = particleAfterReading
                    val spoken = if (owner != null && reading.startsWith(owner)) {
                        owner + "の" + reading.substring(owner.length)
                    } else reading
                    candidates += Candidate(cursor, kind, spoken)
                    low++
                    if (kind in "PAQ" && low < high) {
                        cursor = skipAddressSpace(text, cursor, limit)
                        // Spoken addresses often use の between administrative
                        // levels. Match the registered name and retain that particle.
                        if (particleAfterReading == null && kind in "AQ" && reading.isNotEmpty() &&
                            cursor < limit && text[cursor] == 'の') {
                            val literal = lowerBound(index, low, high, offset, 'の'.code)
                            if (literal == high || index.keyUnit(literal, offset) != 'の'.code) {
                                particleAfterReading = reading
                                cursor = skipAddressSpace(text, cursor + 1, limit)
                            }
                        }
                    }
                }
            }
            return Lookup(candidates, offset > 0 && cursor == text.length && low < high)
        }

        private fun lowerBound(index: SpeechReadingIndex, first: Int, last: Int, offset: Int, character: Int): Int {
            var low = first
            var high = last
            while (low < high) {
                val middle = (low + high) ushr 1
                if (index.keyUnit(middle, offset) < character) low = middle + 1 else high = middle
            }
            return low
        }
    }

    private val locationSuffixes = listOf(
        "駅", "周辺", "付近", "地区", "方面", "市役所", "区役所", "町役場", "村役場", "行き", "郵便局", "公園",
        "の天気", "の予報", "の住所", "に行", "へ行", "を訪", "に住", "へ向か", "で待ち合わせ",
    )
    private val administrativeSuffixes = listOf("内", "外", "役所", "役場", "長", "北部", "南部", "東部", "西部")
    private val stationSuffixes = listOf("前", "東口", "西口", "南口", "北口", "中央口", "構内", "発", "着", "止まり")
    private val naturalEndings = listOf("山", "岳", "峠", "岬", "川", "湖", "島", "湾", "灘", "海", "峡", "高原", "山脈", "水道", "瀬戸", "カルデラ")
    private val naturalCues = listOf("登山口", "山頂", "河口", "流域", "沿い", "上流", "下流", "に登", "を登", "を渡")
    private val personCues = listOf("さん", "さま", "くん", "先生", "選手", "教授", "博士", "監督", "議員", "大臣", "社長", "様", "氏", "君", "殿")
    private val companyCues = listOf("株式会社", "合同会社", "有限会社", "一般社団法人", "一般財団法人")
    private val companyEndings = companyCues + "社"
    private val productCues = listOf("製品名：", "製品名:", "商品名：", "商品名:", "サービス名：", "サービス名:")
    private val termCues = listOf("用語：", "用語:", "新語：", "新語:")
    private val organizationCues = companyCues + productCues
    private val openingNameCues = organizationCues + termCues + listOf("「", "『")
    private val followingParticles = listOf("は", "が", "を", "に", "へ", "の", "と", "も", "で", "より", "から", "まで", "です", "でした")
    private val placeLabel = Regex("(?:住所|所在地|地名)[ \t　]*[:：][ \t　]*$")
    private val possibleAdministrativeName = Regex("[\\p{sc=Han}ぁ-ゖァ-ヺ][都道府県郡市区町村]")
    private val possiblePlaceLabel = Regex("[\\p{sc=Han}ぁ-ゖァ-ヺー々]{1,23}[\\p{sc=Han}ァ-ヺ]")
    private val possibleFullName = Regex("\\p{sc=Han}{4}|\\p{sc=Han}{2}[ァ-ヺ]{2}")
    private val addressSpaces = " \t　"
    private val labelPunctuation = " \t　\n。！？!?、，,：:（）()「」『』【】[]"

    fun mayContainPlace(text: String): Boolean = possibleAdministrativeName.containsMatchIn(text) ||
        locationSuffixes.any(text::contains) || text.contains("住所") || text.contains("地名") ||
        possiblePlaceLabel.matches(text.trim { it in labelPunctuation }) ||
        personCues.any(text::contains) || openingNameCues.any(text::contains) || naturalEndings.any(text::contains) ||
        possibleFullName.containsMatchIn(text)

    private fun geographicContext(text: String, start: Int, candidate: Candidate): Boolean {
        val end = candidate.end
        return when (candidate.kind) {
            'B' -> barePlace(text, start, end)
            'S' -> administrativeEnd(text, end) || stationSuffixes.any { text.startsWith(it, end) }
            'N' -> naturalCues.any { text.startsWith(it, end) } ||
                administrativeEnd(text, end) && (barePlace(text, start, end) ||
                    text.codePointCount(start, end) >= 3 && naturalEndings.any { startsBefore(text, end, it) })
            else -> administrativeEnd(text, end)
        }
    }

    private fun contextualName(text: String, start: Int, candidate: Candidate): Candidate? {
        val end = candidate.end
        val core = start until end
        val quoted = when (text.getOrNull(start - 1)) {
            '「' -> text.getOrNull(end) == '」'
            '『' -> text.getOrNull(end) == '』'
            else -> false
        }
        val range = when (candidate.kind) {
            'H', 'F' -> rightCue(text, end, personCues)?.let { start until it }
                ?: core.takeIf { candidate.kind == 'H' && end - start >= 4 && administrativeEnd(text, end) }
            'C', 'T' -> {
                val left = leftCue(text, start, organizationCues)
                val right = rightCue(text, end, companyEndings)
                when {
                    left != null && administrativeEnd(text, end) -> left until end
                    right != null -> start until right
                    companyCues.any { text.startsWith(it, start) || startsBefore(text, end, it) } && administrativeEnd(text, end) -> core
                    else -> null
                }
            }
            'W' -> (start - 1..end).takeIf { text.getOrNull(start - 1) == '『' && quoted }
            'G' -> if (quoted) start - 1..end else leftCue(text, start, termCues)
                ?.takeIf { administrativeEnd(text, end) }?.let { it until end }
            else -> null
        } ?: return null
        val reading = if (candidate.reading.isEmpty()) "" else
            text.substring(range.first, start) + candidate.reading + text.substring(end, range.last + 1)
        return Candidate(range.last + 1, candidate.kind, reading, range.first)
    }

    private fun startsBefore(text: String, end: Int, cue: String) = text.startsWith(cue, end - cue.length)

    private fun leftCue(text: String, start: Int, cues: List<String>): Int? {
        var end = start
        while (end > 0 && text[end - 1] in addressSpaces) end--
        return cues.firstOrNull { startsBefore(text, end, it) }?.let { end - it.length }
    }

    fun pendingNameCueStart(text: String): Int? = leftCue(text, text.length, openingNameCues)

    private fun rightCue(text: String, end: Int, cues: List<String>): Int? {
        val start = skipAddressSpace(text, end, text.length)
        for (cue in cues) {
            if (!text.startsWith(cue, start)) continue
            val after = start + cue.length
            if (after == text.length || !Character.isLetter(text.codePointAt(after)) ||
                followingParticles.any { text.startsWith(it, after) }) return after
        }
        return null
    }

    private fun waitsForNameCue(text: String, candidate: Candidate): Boolean {
        val cues = when (candidate.kind) {
            'F' -> personCues
            'C', 'T' -> companyEndings
            'W', 'G' -> listOf("」", "』")
            else -> return false
        }
        val next = skipAddressSpace(text, candidate.end, text.length)
        val remaining = text.length - next
        return cues.any { remaining <= it.length && text.regionMatches(next, it, 0, remaining) }
    }

    private fun barePlace(text: String, start: Int, end: Int): Boolean {
        val left = text.getOrNull(start - 1)
        val right = text.getOrNull(end)
        // A short isolated label can be a person's name, such as 佐藤.
        val standalone = text.codePointCount(start, end) >= 3 &&
            (left == null || left in labelPunctuation) && (right == null || right in labelPunctuation)
        return standalone || locationSuffixes.any { text.startsWith(it, end) } ||
            administrativeEnd(text, end) && placeLabel.containsMatchIn(text.substring(maxOf(0, start - 12), start))
    }

    private fun administrativeEnd(text: String, end: Int): Boolean {
        if (end == text.length) return true
        val point = text.codePointAt(end)
        return !Character.isLetter(point) || Character.UnicodeScript.of(point) == Character.UnicodeScript.HIRAGANA ||
            administrativeSuffixes.any { text.startsWith(it, end) } || locationSuffixes.any { text.startsWith(it, end) }
    }

    private fun isNamePart(point: Int): Boolean = when (Character.UnicodeScript.of(point)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        Character.UnicodeScript.LATIN -> true
        else -> point == 'ー'.code || point == '・'.code || Character.isDigit(point)
    }

    private fun skipAddressSpace(text: String, start: Int, limit: Int): Int {
        var end = start
        while (end < limit && text[end] in addressSpaces) end++
        return end
    }
}
