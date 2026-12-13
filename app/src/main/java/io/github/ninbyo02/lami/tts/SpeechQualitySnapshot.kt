package io.github.ninbyo02.lami.tts

internal data class SpeechQualityDecision(val nativeText: String, val steps: Int, val cpu: Boolean, val ids: List<String>,
    val speed: Float? = null, val seed: Int? = null, val generalized: Boolean = false) {
    val cacheSuffix: String get() = speechQualityHash(ids.joinToString("|") + nativeText + steps + cpu + speed + seed).take(16)
}

/** Immutable for one reply. Only an already loaded snapshot is consulted on the speech path. */
internal class SpeechQualitySnapshot(val fingerprint: String, rules: List<SpeechQualityRule>, forValidation: Boolean = false) {
    private val availableTeachers = rules.filter { it.active && (forValidation || !it.pendingProof) && it.fingerprint == fingerprint &&
        (forValidation || !it.reviewConfirmed || !it.proofSources.isNullOrEmpty()) && it.origin == "user" }.map { it.id }.toSet()
    val rules = rules.filter { it.active && (forValidation || !it.pendingProof) && (forValidation || !it.reviewConfirmed || !it.proofSources.isNullOrEmpty()) && it.fingerprint == fingerprint &&
        it.teacherIds.orEmpty().all(availableTeachers::contains) }.toList()
    private val boundaryWords = this.rules.flatMap { rule ->
        if (rule.origin == "user") rule.aliases + rule.nativeAliases
        else if (rule.transfer?.status == "verified") listOf(rule.transfer.word)
        else if (rule.source.length in 2..24 && LamiUniDicPronunciation.synthesisWordRanges(rule.source)
                .any { it.first == 0 && it.last == rule.source.lastIndex }) listOf(rule.source)
        else emptyList()
    }.filter { it.length in 2..24 }.distinct()
    private val boundary = ProtectedReadingBoundary(boundaryWords)
    private val registeredLatinPattern = this.rules.asSequence()
        .filter { it.origin == "user" && !it.reviewConfirmed && it.scopeSources == null }
        .mapNotNull { it.aliases.firstOrNull() }
        .filter { it.length > 1 && latinWords.matches(it) }
        .distinct().sortedByDescending(String::length).toList()
        .takeIf { it.isNotEmpty() }?.let { words ->
            val names = words.joinToString("|", transform = Regex::escape)
            Regex("(?<![A-Za-z0-9_.-])(?:$names)(?![A-Za-z0-9_-]|\\.[A-Za-z0-9])")
        }

    fun splits(text: String, end: Int): Boolean = boundary.splits(text, end)

    fun registeredLatinSpans(text: String): List<IntRange> =
        registeredLatinPattern?.findAll(text)?.map { it.range }?.toList().orEmpty()

    fun pendingStart(text: String): Int? = boundaryWords.asSequence().flatMap { word ->
        (1..minOf(word.length, text.length)).asSequence().mapNotNull { size ->
            val start = text.length - size
            start.takeIf { text.regionMatches(start, word, 0, size) }
        }
    }.minOrNull()

    fun decision(source: String, baseline: String): SpeechQualityDecision? {
        if ('`' in source || "://" in source || "www." in source) return null
        val manual = rules.filter { rule ->
            val raw = rule.aliases.firstOrNull() ?: rule.source
            val standalone = rule.scopeSources == null && SpeechQualityWordBoundary.standalone(raw, rule.reviewConfirmed)
            rule.origin == "user" && (rule.scopeSources == null || source in rule.scopeSources) && rule.aliases.any { alias ->
                if (standalone) label(source) == label(alias) else if (rule.reviewConfirmed)
                    SpeechQualityWordBoundary.ranges(source, alias).isNotEmpty() else matches(source, alias).isNotEmpty()
            }
        }
            .sortedByDescending { it.createdAt }
        if (manual.isNotEmpty()) {
            data class Span(val start: Int, val end: Int, val replacement: String, val id: String, val profile: SpeechQualityProfile)
            val spans = mutableListOf<Span>()
            for (rule in manual) {
                val expectedCount = if (rule.reviewConfirmed) rule.aliases.map { SpeechQualityWordBoundary.ranges(source, it).size }.maxOrNull() ?: 0 else 0
                val aliases = rule.nativeAliases.flatMap { listOf(it, SpeechJapaneseDateTime.nativeClockInput(it)) }
                    .distinct().filter(String::isNotBlank).sortedByDescending(String::length)
                val selected = if (rule.reviewConfirmed) aliases.firstOrNull {
                    expectedCount > 0 && matches(baseline, it, allowSingle = true).size == expectedCount
                }?.let(::listOf).orEmpty() else aliases
                for (alias in selected) {
                    for (at in matches(baseline, alias, allowSingle = rule.reviewConfirmed)) {
                        val end = at + alias.length
                        if (spans.none { at < it.end && end > it.start })
                            SpeechQualityUserReadings.profile(rule).let { profile ->
                                spans += Span(at, end, profile.nativeText, rule.id, profile)
                            }
                    }
                }
            }
            if (spans.isNotEmpty()) {
                val text = buildString {
                    var cursor = 0
                    for (span in spans.sortedBy { it.start }) {
                        append(baseline, cursor, span.start); append(span.replacement); cursor = span.end
                    }
                    append(baseline, cursor, baseline.length)
                }
                if (text.codePointCount(0, text.length) <= VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS) {
                    // Independent word settings must not impose contradictory phrase-wide controls.
                    val speeds = spans.map { it.profile.actualSpeed }.distinct()
                    val seeds = spans.map { it.profile.actualSeed }.distinct()
                    return SpeechQualityDecision(text, spans.maxOf { it.profile.steps }, true, spans.map { it.id }.distinct(),
                        speeds.singleOrNull()?.takeUnless { it == 1f }, seeds.singleOrNull()?.takeUnless { it == 42 },
                        generalized = spans.any { span -> rules.any { it.id == span.id && it.reviewConfirmed && it.scopeSources == null } })
                }
            }
        }
        // If a saved manual reading cannot be mapped into this frontend's input,
        // defer the correction instead of letting an automatic rule contradict it.
        if (manual.isNotEmpty()) return null
        rules.firstOrNull { it.origin == "auto" && it.source == source && it.baselineNative == baseline }
            ?.let { return SpeechQualityDecision(it.profile.nativeText, it.profile.steps, it.profile.cpu, listOf(it.id), it.profile.speed, it.profile.seed) }
        val transfers = rules.filter { it.origin == "auto" && it.transfer?.status == "verified" }
            .sortedByDescending { it.createdAt }
        // One independently validated word per phrase. Never combine phrase-wide settings whose
        // interaction has not been inspected, and never override an authoritative user reading.
        for (rule in transfers) SpeechQualityTransfers.apply(source, baseline, rule.transfer!!)?.let {
            return SpeechQualityDecision(it.nativeText, it.steps, true, listOf(rule.id), generalized = true)
        }
        return null
    }

    companion object {
        private val latinWords = Regex("[A-Za-z]+(?:[ -][A-Za-z]+)*")
        val EMPTY = SpeechQualitySnapshot("", emptyList())

        private fun label(text: String): String = text.trim { it.isWhitespace() || it in "。、，,！!？?（）()「」『』【】" }

        private fun matches(text: String, alias: String, allowSingle: Boolean = false): List<Int> {
            if (alias.isBlank()) return emptyList()
            // A one-character correction must not change every compound containing it.
            if (!allowSingle && alias.length == 1 && label(text) != alias)
                return emptyList()
            val positions = mutableListOf<Int>()
            var at = text.indexOf(alias)
            while (at >= 0) {
                val end = at + alias.length
                val leftNumber = alias.first().isDigit() && text.getOrNull(at - 1)?.isDigit() == true
                val rightNumber = alias.last().isDigit() && text.getOrNull(end)?.isDigit() == true
                if (!leftNumber && !rightNumber) positions += at
                at = text.indexOf(alias, end)
            }
            return positions
        }
    }
}

