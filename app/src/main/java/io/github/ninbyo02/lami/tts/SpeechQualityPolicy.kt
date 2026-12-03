package io.github.ninbyo02.lami.tts

import androidx.annotation.Keep
import java.security.MessageDigest
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.sqrt

@Keep
internal data class SpeechQualityProfile(val nativeText: String, val steps: Int, val cpu: Boolean = true,
    val speed: Float? = null, val seed: Int? = null) {
    val actualSpeed: Float get() = speed ?: 1f
    val actualSeed: Int get() = seed ?: 42
    val key: String get() = speechQualityHash("$nativeText\u0000$steps\u0000$cpu\u0000$actualSpeed\u0000$actualSeed")
}

@Keep
internal data class SpeechQualityRule(
    val id: String, val fingerprint: String, val source: String, val baselineNative: String,
    val profile: SpeechQualityProfile, val origin: String, val createdAt: Long,
    val aliases: List<String> = listOf(source), val nativeAliases: List<String> = listOf(baselineNative),
    val active: Boolean = true, val failures: Int = 0,
    val tuning: SpeechQualityProfile? = null, val tuningFailures: Int = 0,
)

@Keep
internal data class SpeechQualityTask(
    val id: String, val fingerprint: String, val source: String, val nativeText: String,
    val steps: Int, val cpu: Boolean, val expected: String?, val pcm: String?,
    val context: String, val createdAt: Long, val appliedRule: String? = null,
    val candidate: Int = 0, val owner: String = "", val leaseUntil: Long = 0,
    val captureId: String? = null, val confirmed: Boolean = true,
    val evidenceFingerprint: String? = null, val audioUnavailable: String? = null,
    val clipped: Boolean = false,
    val userRuleId: String? = null, val userCheckSignature: String? = null,
    val userBaseline: SpeechQualityProfile? = null,
    val speechSpeed: Float? = null, val voiceSeed: Int? = null,
    val appliedRuleIds: List<String>? = null,
)

@Keep
internal data class SpeechQualityEvent(val at: Long, val action: String, val source: String, val detail: String)

@Keep
internal data class SpeechQualityState(
    var version: Int = 2, var enabled: Boolean = true, var fingerprint: String = "",
    var supportedVoice: Boolean = false, var dailyDay: Long = 0, var dailyCount: Int = 0,
    var checked: Int = 0, var deferred: Int = 0, var improved: Int = 0, var rollbacks: Int = 0,
    var cursor: Int = 0, var corpusFingerprint: String = "", var lastError: String = "",
    var runningUntil: Long = 0, var lastRun: Long = 0,
    var recorded: Int = 0, var originalChecked: Int = 0, var replayChecked: Int = 0,
    var audioUnavailable: Int = 0, var notRecorded: Int = 0, var cancelled: Int = 0,
    val rules: MutableList<SpeechQualityRule> = mutableListOf(),
    val tasks: MutableList<SpeechQualityTask> = mutableListOf(),
    val events: MutableList<SpeechQualityEvent> = mutableListOf(),
    val seen: MutableMap<String, Long> = linkedMapOf(),
    val userChecks: MutableList<SpeechQualityUserCheck> = mutableListOf(),
    var userAuditRequested: Boolean = false, var userAuditRequestId: String = "",
    var lastUserAuditRequest: String = "", var forceUserAudit: Boolean = false,
)

internal data class SpeechQualityDecision(val nativeText: String, val steps: Int, val cpu: Boolean, val ids: List<String>,
    val speed: Float? = null, val seed: Int? = null) {
    val cacheSuffix: String get() = speechQualityHash(ids.joinToString("|") + nativeText + steps + cpu + speed + seed).take(16)
}

/** Immutable for one reply. Only an already loaded snapshot is consulted on the speech path. */
internal class SpeechQualitySnapshot(val fingerprint: String, rules: List<SpeechQualityRule>) {
    val rules = rules.filter { it.active && it.fingerprint == fingerprint }.toList()
    private val boundaryWords = this.rules.flatMap { rule ->
        if (rule.origin == "user") rule.aliases + rule.nativeAliases
        else if (rule.source.length in 2..24 && LamiUniDicPronunciation.synthesisWordRanges(rule.source)
                .any { it.first == 0 && it.last == rule.source.lastIndex }) listOf(rule.source)
        else emptyList()
    }.filter { it.length in 2..24 }.distinct()
    private val boundary = ProtectedReadingBoundary(boundaryWords)

    fun splits(text: String, end: Int): Boolean = boundary.splits(text, end)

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
            val standalone = raw.length == 1 || raw.any(Char::isDigit)
            rule.origin == "user" && rule.aliases.any { alias ->
                if (standalone) label(source) == label(alias) else matches(source, alias).isNotEmpty()
            }
        }
            .sortedByDescending { it.createdAt }
        if (manual.isNotEmpty()) {
            data class Span(val start: Int, val end: Int, val replacement: String, val id: String, val profile: SpeechQualityProfile)
            val spans = mutableListOf<Span>()
            for (rule in manual) {
                for (alias in rule.nativeAliases.flatMap { listOf(it, SpeechJapaneseDateTime.nativeClockInput(it)) }
                    .distinct().filter(String::isNotBlank).sortedByDescending(String::length)) {
                    for (at in matches(baseline, alias)) {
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
                        speeds.singleOrNull()?.takeUnless { it == 1f }, seeds.singleOrNull()?.takeUnless { it == 42 })
                }
            }
        }
        return rules.firstOrNull { it.origin == "auto" && it.source == source && it.baselineNative == baseline }
            ?.let { SpeechQualityDecision(it.profile.nativeText, it.profile.steps, it.profile.cpu, listOf(it.id), it.profile.speed, it.profile.seed) }
    }

    companion object {
        val EMPTY = SpeechQualitySnapshot("", emptyList())

        private fun label(text: String): String = text.trim { it.isWhitespace() || it in "。、，,！!？?（）()「」『』【】" }

        private fun matches(text: String, alias: String): List<Int> {
            if (alias.isBlank()) return emptyList()
            // A one-character correction must not change every compound containing it.
            if (alias.length == 1 && label(text) != alias)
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

internal fun speechQualityHash(text: String): String = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

internal object SpeechQualityReading {
    private fun japanese(c: Char): Boolean = Character.UnicodeScript.of(c.code) in listOf(
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)

    fun eligible(text: String): Boolean = text.length in 1..512 && text.any(::japanese) &&
        text.all { japanese(it) || it in "ー・。！？!?、，,（）()「」『』【】 　\n" }

    /** Unknown names and number readings cannot be inferred safely from ASR's written result. */
    fun reading(text: String, strict: Boolean = true): String? {
        if (!eligible(text)) return null
        val words = JapaneseMorphology.tokenize(Normalizer.normalize(text, Normalizer.Form.NFC))
        val result = StringBuilder()
        for (word in words) {
            if (word.surface.none(::japanese) && 'ー' !in word.surface) continue
            if (word.partOfSpeechLevel2 == "数" || strict && word.partOfSpeechLevel2 == "固有名詞") return null
            val value = word.pronunciation.takeUnless { it.isNullOrBlank() || it == "*" }
            if (word.isKnown && value != null) result.append(value)
            else if (word.surface.none { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN })
                result.append(word.surface)
            else return null
        }
        return canonical(result.toString()).takeIf(String::isNotEmpty)
    }

    fun kana(text: String): String? {
        if (!eligible(text)) return null
        return JapaneseMorphology.tokenize(text).joinToString("") { word ->
            if (word.surface.none(::japanese) && 'ー' !in word.surface) word.surface
            else word.reading.takeUnless { it.isNullOrBlank() || it == "*" } ?: word.surface
        }.takeIf { value -> value.none { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } }
    }

    fun hiragana(text: String): String = text.map { if (it in 'ァ'..'ヶ') (it.code - 0x60).toChar() else it }.joinToString("")

    fun canonical(text: String): String {
        val katakana = Normalizer.normalize(text, Normalizer.Form.NFKC).map {
            if (it in 'ぁ'..'ゖ') (it.code + 0x60).toChar() else it
        }.joinToString("")
        val morae = mutableListOf<String>()
        fun vowel(mora: String): String? { val last = mora.lastOrNull() ?: return null; return when (last) {
            in "アカガサザタダナハバパマヤラワァャヮ" -> "ア"
            in "イキギシジチヂニヒビピミリィ" -> "イ"
            in "ウクグスズツヅヌフブプムユルヴゥュ" -> "ウ"
            in "エケゲセゼテデネヘベペメレェ" -> "エ"
            in "オコゴソゾトドノホボポモヨロヲォョ" -> "オ"
            else -> null
        } }
        for (char in katakana) {
            if (char in "ァィゥェォャュョヮ" && morae.isNotEmpty()) {
                morae[morae.lastIndex] += char
            } else if (char == 'ー') {
                vowel(morae.lastOrNull().orEmpty())?.let(morae::add)
            } else if (char in 'ァ'..'ヶ') {
                val before = vowel(morae.lastOrNull().orEmpty())
                morae += when {
                    char == 'ウ' && before == "オ" -> "オ"
                    char == 'イ' && before == "エ" -> "エ"
                    else -> char.toString()
                }
            }
        }
        return morae.joinToString("|")
    }
}

@Keep
internal data class SpeechQualityWave(
    val frames: Int, val peak: Float, val rms: Float, val clipped: Int,
    val internalQuietMs: Int, val pitch: Float,
    val pitchJumps: Int? = null, val pitchLow: Float? = null, val pitchHigh: Float? = null,
) {
    val healthy: Boolean get() = frames > 2_400 && peak > .001f && clipped == 0 && internalQuietMs <= 300

    companion object {
        fun inspect(pcm: FloatArray, pitch: Boolean = true): SpeechQualityWave {
            var peak = 0f; var power = 0.0; var clipped = 0
            val quiet = mutableListOf<Boolean>()
            for (offset in pcm.indices step 240) {
                var framePower = 0.0
                for (i in offset until minOf(offset + 240, pcm.size)) {
                    val value = pcm[i]
                    if (!value.isFinite()) return SpeechQualityWave(pcm.size, 1f, 0f, 1, 0, 0f)
                    peak = maxOf(peak, abs(value)); if (abs(value) >= 32767f / 32768f) clipped++
                    framePower += value * value
                }
                power += framePower; quiet += framePower / 240 < .00001
            }
            val first = quiet.indexOfFirst { !it }; val last = quiet.indexOfLast { !it }
            var run = 0; var longest = 0
            if (first >= 0) for (i in first..last) {
                run = if (quiet[i]) run + 1 else 0; longest = maxOf(longest, run)
            }
            val pitches = mutableListOf<Float>()
            val pitchTrack = mutableListOf<Pair<Int, Float>>()
            // YIN cumulative mean normalized difference, with the first reliable trough.
            // Taking the largest autocorrelation peak confuses F0 with its multiples.
            // Analysis only: this never modifies playback PCM.
            if (pitch) for (offset in 0 until (pcm.size - 1_280).coerceAtLeast(0) step 240) {
                val frame = DoubleArray(320) { j -> (0..3).sumOf { k -> pcm[offset + j * 4 + k].toDouble() } / 4 }
                val mean = frame.average(); for (j in frame.indices) frame[j] -= mean
                if (frame.sumOf { it * it } / frame.size < .0001) continue
                val normalized = DoubleArray(76) { 1.0 }
                var cumulative = 0.0
                for (lag in 1..75) {
                    var difference = 0.0
                    for (j in 0 until 240) {
                        val delta = frame[j] - frame[j + lag]; difference += delta * delta
                    }
                    cumulative += difference
                    normalized[lag] = if (cumulative > 1e-12) difference * lag / cumulative else 1.0
                }
                var lag = 8
                while (lag < 75) {
                    if (normalized[lag] < .15) {
                        while (lag < 75 && normalized[lag + 1] < normalized[lag]) lag++
                        if (lag < 75) {
                            val left = normalized[lag - 1]; val center = normalized[lag]; val right = normalized[lag + 1]
                            val curvature = left - 2 * center + right
                            val shift = if (abs(curvature) > 1e-12) (.5 * (left - right) / curvature).coerceIn(-.5, .5) else 0.0
                            val value = (6_000 / (lag + shift)).toFloat()
                            pitches += value; pitchTrack += offset to value
                        }
                        break
                    }
                    lag++
                }
            }
            val sorted = pitches.sorted()
            // Require stable voiced samples on both sides, rather than counting a single F0 tracking error.
            var jumps = 0
            for (index in 3 until pitchTrack.size - 2) {
                val before = pitchTrack.subList(index - 3, index)
                val after = pitchTrack.subList(index, index + 3)
                if (after.last().first - before.first().first > 2_400) continue
                val left = before.map { it.second }.sorted()[1]; val right = after.map { it.second }.sorted()[1]
                if (before.all { it.second / left in .9f..1.1f } && after.all { it.second / right in .9f..1.1f } &&
                    maxOf(left, right) / minOf(left, right) > 1.65f) jumps++
            }
            return SpeechQualityWave(pcm.size, peak, sqrt(power / pcm.size.coerceAtLeast(1)).toFloat(), clipped,
                longest * 10, if (sorted.size < 3) 0f else sorted[sorted.size / 2], jumps,
                sorted.getOrNull(sorted.size / 10), sorted.getOrNull(sorted.size * 9 / 10))
        }
    }
}

internal object SpeechQualityPolicy {
    const val REVISION = 1
    const val MAX_TASKS = 8_192
    const val MAX_RULES = 128
    const val MAX_AUDIO_BYTES = 128 * 1024 * 1024
    const val MAX_CLIP_FRAMES = 24_000 * 60
    const val MAX_STATE_BYTES = 24 * 1024 * 1024
    const val DAILY_TRIALS = 512
    const val RETENTION_MS = 3 * 24 * 60 * 60 * 1000L

    fun candidates(task: SpeechQualityTask): List<SpeechQualityProfile> {
        val kana = SpeechQualityReading.kana(task.source)
        val forms = listOfNotNull(task.nativeText, kana?.let(SpeechQualityReading::hiragana), kana)
            .distinct().filter { SpeechQualityReading.eligible(it) &&
                it.codePointCount(0, it.length) <= VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS }
        return forms.flatMap { text -> listOf(7, 5).map { SpeechQualityProfile(text, it) } }
            .filterNot { it.nativeText == task.nativeText && it.steps == task.steps && task.cpu }
            .distinct().take(6)
    }

    fun comparable(baseline: SpeechQualityWave, candidate: SpeechQualityWave, expectedDurationFactor: Float = 1f): Boolean {
        if (!candidate.healthy || baseline.pitch <= 0 || candidate.pitch <= 0) return false
        val duration = candidate.frames.toFloat() / baseline.frames.coerceAtLeast(1) / expectedDurationFactor
        if (duration !in .8f..1.3f) return false
        if (baseline.rms > .001f && candidate.rms / baseline.rms !in .65f..1.4f) return false
        if (baseline.pitch > 0 && candidate.pitch > 0 && candidate.pitch / baseline.pitch !in .85f..1.15f) return false
        return true
    }
}
