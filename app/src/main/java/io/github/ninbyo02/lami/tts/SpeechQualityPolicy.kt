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
    val transfer: SpeechQualityTransfer? = null,
    val reviewConfirmed: Boolean = false, val pendingProof: Boolean = false, val scopeSources: List<String>? = null,
    val teacherIds: List<String>? = null, val proofSources: List<String>? = null,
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
    val transferRuleId: String? = null,
    val sampleKind: String? = null,
    val comparisonProfile: SpeechQualityProfile? = null,
    val generalizedRuleIds: List<String>? = null,
    val originalSource: String? = null, val originalContext: String? = null,
    val evidenceId: String? = null, val evidenceKey: String? = null,
    val assessmentKey: String? = null, val referenceKana: String? = null,
)

@Keep
internal data class SpeechQualityEvent(val at: Long, val action: String, val source: String, val detail: String)

@Keep
internal data class SpeechQualityState(
    var version: Int = 2, var enabled: Boolean = false, var fingerprint: String = "",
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
    var study: SpeechQualityStudy = SpeechQualityStudy(),
    var generationSignature: String = "", var evaluationSignature: String = "", var claimCursor: Int = 0,
    val evidence: MutableList<SpeechQualityEvidence> = mutableListOf(),
    val reviewSnoozed: MutableMap<String, Long> = linkedMapOf(),
    val automaticReadingContexts: MutableMap<String, List<String>> = linkedMapOf(),
    var collectionGeneration: Long = 0,
    // Availability describes this read, independently of the persisted enabled setting.
    @Transient val readFailed: Boolean = false,
) {
    val recordingGeneration: Long? get() = collectionGeneration.takeIf { enabled && !readFailed }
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
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC)
        // Use the contextual reading for the source reference. A written ASR
        // transcript cannot establish which reading was actually pronounced.
        return withContextualReadings(normalized, strict) { readPlain(it, strict) }
            ?.let(::canonical)?.takeIf(String::isNotEmpty)
    }

    private fun readPlain(text: String, strict: Boolean): String? {
        val result = StringBuilder()
        for (word in JapaneseMorphology.tokenize(text)) {
            if (word.surface.none(::japanese) && 'ー' !in word.surface) continue
            if (word.partOfSpeechLevel2 == "数" || strict && word.partOfSpeechLevel2 == "固有名詞") return null
            val value = word.pronunciation.takeUnless { it.isNullOrBlank() || it == "*" }
            if (word.isKnown && value != null) result.append(value)
            else if (word.surface.none { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN })
                result.append(word.surface)
            else return null
        }
        return result.toString()
    }

    fun kana(text: String): String? = kana(text, useContext = true)

    fun kana(text: String, useContext: Boolean): String? {
        if (!eligible(text)) return null
        return withContextualReadings(text, useContext) { plain ->
            JapaneseMorphology.tokenize(plain).joinToString("") { word ->
                if (word.surface.none(::japanese) && 'ー' !in word.surface) word.surface
                else word.reading.takeUnless { it.isNullOrBlank() || it == "*" } ?: word.surface
            }.takeIf { value -> value.none { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } }
        }
    }

    private fun withContextualReadings(text: String, useContext: Boolean, readPlain: (String) -> String?): String? {
        val readings = if (useContext) LamiContextualPronunciation.scan(text).readings else emptyList()
        if (readings.isEmpty()) return readPlain(text)
        return buildString {
            var start = 0
            for (reading in readings) {
                if (start < reading.word.first) append(readPlain(text.substring(start, reading.word.first)) ?: return null)
                append(reading.kana)
                start = reading.word.last + 1
            }
            if (start < text.length) append(readPlain(text.substring(start)) ?: return null)
        }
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
        val smallKana = "ァィゥェォャュョヮ"
        for ((index, char) in katakana.withIndex()) {
            if (char in smallKana && morae.isNotEmpty()) {
                morae[morae.lastIndex] += char
            } else if (char == 'ー') {
                vowel(morae.lastOrNull().orEmpty())?.let(morae::add)
            } else if (char in 'ァ'..'ヶ') {
                val before = vowel(morae.lastOrNull().orEmpty())
                val joinsSmallKana = katakana.getOrNull(index + 1)?.let { it in smallKana } == true
                morae += when {
                    char == 'ウ' && before == "オ" && !joinsSmallKana -> "オ"
                    char == 'イ' && before == "エ" && !joinsSmallKana -> "エ"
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
    const val TEXT_RETENTION_MS = 30L * 24 * 60 * 60 * 1000

    fun textExpired(task: SpeechQualityTask, now: Long): Boolean = task.createdAt <= now - TEXT_RETENTION_MS

    fun candidates(task: SpeechQualityTask): List<SpeechQualityProfile> {
        val kana = task.referenceKana ?: SpeechQualityReading.kana(task.source)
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
