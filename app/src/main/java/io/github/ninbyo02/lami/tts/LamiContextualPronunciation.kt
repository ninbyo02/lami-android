package io.github.ninbyo02.lami.tts

/** Alternate readings selected by nearby words in the same phrase. */
internal object LamiContextualPronunciation {
    data class Reading(val word: IntRange, val context: IntRange, val kana: String) {
        val extraLength: Int get() = kana.length - (word.last - word.first + 1)
    }

    data class Scan(val readings: List<Reading>, val pendingStart: Int?)

    private class Rule(
        val word: String,
        val kana: String,
        before: List<String> = emptyList(),
        after: List<String>,
        val allowPhraseEnd: Boolean = false,
        val requireRightBoundary: Boolean = false,
    ) {
        val before = before.sortedByDescending(String::length)
        val after = after.sortedByDescending(String::length)
    }

    private fun withEndings(words: List<String>, vararg endings: String): List<String> =
        words.flatMap { word -> endings.map { word + it } }

    private val stage = withEndings(listOf("舞台", "ステージ", "花道"), "の", "")
    private val stageDirections = listOf("側", "袖", "奥", "寄り", "から", "へ", "まで", "に立", "に移", "にある", "に置", "に設", "に座", "に照明", "で待")
    private val food = withEndings(listOf("刺身", "刺し身", "寿司", "食材", "食品", "生鮮品", "魚介類"), "の", "などの", "と", "や", "は") +
        listOf("食品としての", "食中毒を防ぐため", "食中毒予防のため")
    private val chilledFood = listOf("を冷蔵", "を冷凍", "は冷蔵", "は冷凍", "は傷み", "が傷み")
    private val emptyPlaces = withEndings(listOf("深夜", "夜", "真夜中", "夜更け"), "の").flatMap { prefix ->
        listOf("公園", "路地", "通り", "広場", "駅前", "住宅街").map { prefix + it }
    } + listOf("夜道", "暗い路地", "廃墟", "廃屋", "廃駅", "無人の通り")
    private val writing = withEndings(listOf("文章", "原稿", "台本", "本文", "コード", "テキスト", "メモ", "字幕", "文書", "文字列"), "の", "を", "に")

    private val rules = listOf(
        Rule("上手", "かみて", stage + withEndings(stage, "下手から", "下手と", "下手・"),
            stageDirections + listOf("と下手", "・下手"), allowPhraseEnd = true),
        Rule("下手", "しもて", stage + withEndings(stage, "上手から", "上手と", "上手・"),
            stageDirections + listOf("と上手", "・上手"), allowPhraseEnd = true),
        Rule("最中", "もなか", withEndings(listOf("お茶", "抹茶", "緑茶", "紅茶", "コーヒー"), "と", "や") +
            listOf("おやつに", "茶請けに", "和菓子の", "餡入りの", "あん入りの"),
            listOf("を", "も", "が", "は", "と", "や", "です", "の皮", "の餡"), allowPhraseEnd = true),
        Rule("最中", "もなか", after = listOf("を食べ", "を買", "を頬張", "を味わ", "の皮", "の餡", "のあん") +
            withEndings(listOf("を配"), "る", "っ", "り", "ら", "れ")),
        Rule("生物", "なまもの", food, chilledFood + listOf("を食べ", "を調理", "を加熱", "に火を通")),
        Rule("生物", "なまもの", listOf("夏は", "夏場は", "暑い日は", "暑い時期は", "気温が高い日は"), chilledFood),
        Rule("人気", "ひとけ", withEndings(emptyPlaces, "には", "では", "に", "は"), listOf("がない", "がなく", "がなかった", "が消え")),
        Rule("人気", "ひとけ", listOf("周囲に", "周囲には", "辺りに", "辺りには", "あたりに", "あたりには"),
            listOf("がなく静か", "がなくて静か", "がなくひっそり", "がなく誰も")),
        Rule("人気", "ひとけ", after = listOf("のない夜道", "のない暗い路地", "のない廃墟")),
        Rule("人気", "ひとけ", after = listOf("のない道"), requireRightBoundary = true),
        Rule("一行", "いちぎょう", writing, listOf("だけ", "ずつ", "目", "分", "に書", "にまと", "を削除"), allowPhraseEnd = true),
        Rule("一行", "いちぎょう", listOf("第"), listOf("目")),
        Rule("一行", "いちぎょう", after = listOf("目", "だけ書", "ずつ入力", "ずつ読", "にまとめ", "に収め", "を削除", "を挿入")),
    ).groupBy(Rule::word)
    private val words = Regex(rules.keys.joinToString("|"))
    private val leftCueBoundary = ProtectedReadingBoundary(rules.values.flatten().flatMap { rule ->
        rule.before.ifEmpty { listOf("") }.map { it + rule.word }
    })
    private const val spaces = " \t　"
    private const val phraseEnd = "。！？!?、，,；;．.）)」』】］]\n\r"

    fun scan(text: String, keepPending: Boolean = false): Scan {
        val candidates = words.findAll(text).iterator()
        var pending = if (keepPending) leftCueBoundary.pendingStart(text, beforeSpace(text, text.length)) else null
        if (!candidates.hasNext()) return Scan(emptyList(), pending)
        val literals = speechLiteralSpans.findAll(text).map { it.range }.toList()
        val readings = mutableListOf<Reading>()
        for (candidate in candidates) {
            val word = candidate.range
            if (literals.any { it.overlaps(word) }) continue
            val start = word.first
            val end = word.last + 1
            val before = beforeSpace(text, start)
            val after = afterSpace(text, end)
            for (rule in rules.getValue(candidate.value)) {
                val left = rule.before.firstOrNull { text.startsWith(it, before - it.length) }
                if (rule.before.isNotEmpty() && left == null) continue
                if (left == null && before == start &&
                    (continuesCompound(text, start) || text.startsWith("真っ", start - 2))) continue
                val contextStart = if (left == null) start else before - left.length
                val right = rule.after.firstOrNull { cue ->
                    val boundary = after + cue.length
                    text.startsWith(cue, after) && (!rule.requireRightBoundary || boundary == text.length ||
                        !compoundCodePoint(text.codePointAt(boundary)))
                }
                val contextEnd = if (right == null) end else after + right.length
                val context = contextStart until contextEnd
                if (literals.any { it.overlaps(context) }) continue
                if (keepPending && (rule.requireRightBoundary && right != null && contextEnd == text.length ||
                        rule.after.any { text.length - after < it.length &&
                            text.regionMatches(after, it, 0, text.length - after) })) {
                    pending = minOf(pending ?: contextStart, contextStart)
                }
                val isPhraseEnd = after == text.length || text[after] in phraseEnd
                if (right == null && !(rule.allowPhraseEnd && isPhraseEnd)) continue
                readings += Reading(word, context, rule.kana)
                break
            }
        }
        return Scan(readings, pending)
    }

    fun render(text: String, maximumCodePoints: Int = Int.MAX_VALUE): String {
        val readings = scan(text).readings
        if (readings.isEmpty()) return text
        var remaining = maximumCodePoints - text.codePointCount(0, text.length)
        return buildString {
            var start = 0
            for (reading in readings) {
                if (reading.extraLength > remaining) continue
                append(text, start, reading.word.first)
                append(reading.kana)
                start = reading.word.last + 1
                remaining -= reading.extraLength
            }
            append(text, start, text.length)
        }
    }

    private fun beforeSpace(text: String, at: Int): Int {
        var index = at
        while (index > 0 && text[index - 1] in spaces) index--
        return index
    }

    private fun afterSpace(text: String, at: Int): Int {
        var index = at
        while (index < text.length && text[index] in spaces) index++
        return index
    }

    private fun continuesCompound(text: String, index: Int): Boolean {
        return index > 0 && compoundCodePoint(text.codePointBefore(index))
    }

    private fun compoundCodePoint(point: Int): Boolean =
        Character.isDigit(point) || Character.UnicodeScript.of(point) in listOf(
            Character.UnicodeScript.HAN, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.LATIN,
        )

    private fun IntRange.overlaps(other: IntRange) = first <= other.last && last >= other.first
}
