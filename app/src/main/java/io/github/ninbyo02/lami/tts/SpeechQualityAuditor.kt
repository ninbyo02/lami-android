package io.github.ninbyo02.lami.tts

import android.content.Context
import android.os.SystemClock
import io.github.ninbyo02.lami.BuildConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** File-only recognition. This class has no microphone or Android recognition-service path. */
internal class SpeechQualityRecognizer(private val context: Context, private val keepGoing: () -> Boolean) : AutoCloseable {
    private var engine: OfflineRecognizer? = null

    fun recognize(samples: FloatArray): String {
        check(keepGoing())
        val active = engine ?: OfflineRecognizer(config = configuration(prepareModels())).also { engine = it }
        val stream = active.createStream()
        try {
            stream.acceptWaveform(SpeechQualityAudio.forRecognition(samples), 16_000)
            active.decode(stream)
            check(keepGoing())
            return active.getResult(stream).text.trim().take(512)
        } finally { stream.release() }
    }

    private fun configuration(directory: File) = OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
        modelConfig = OfflineModelConfig(
            transducer = OfflineTransducerModelConfig(
                encoder = directory.resolve("encoder-epoch-99-avg-1.int8.onnx").path,
                decoder = directory.resolve("decoder-epoch-99-avg-1.onnx").path,
                joiner = directory.resolve("joiner-epoch-99-avg-1.int8.onnx").path,
            ),
            tokens = directory.resolve("tokens.txt").path,
            numThreads = 1, provider = "cpu", modelingUnit = "cjkchar",
        ),
        decodingMethod = "greedy_search",
    )

    private fun prepareModels(): File {
        val root = "speech_quality/asr"
        val manifestText = context.assets.open("$root/manifest.json").bufferedReader().use { it.readText() }
        val manifest = JSONObject(manifestText)
        val signature = speechQualityHash(manifestText)
        val directory = context.noBackupFilesDir.resolve("speech_quality/asr/$signature")
        val ready = directory.resolve("ready")
        if (ready.isFile && ready.readText() == signature) return directory
        directory.mkdirs()
        val entries = manifest.getJSONArray("files")
        check(entries.length() == 4)
        for (index in 0 until entries.length()) {
            check(keepGoing())
            val row = entries.getJSONObject(index)
            val name = row.getString("name")
            check(name.matches(Regex("[a-zA-Z0-9_.-]+")) && !name.startsWith('.'))
            val destination = directory.resolve(name)
            val temporary = directory.resolve("$name.part")
            val digest = MessageDigest.getInstance("SHA-256")
            context.assets.open("$root/$name").use { input -> temporary.outputStream().use { output ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    check(keepGoing())
                    val count = input.read(buffer); if (count < 0) break
                    digest.update(buffer, 0, count); output.write(buffer, 0, count)
                }
            } }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            check(temporary.length() == row.getLong("bytes") && actual == row.getString("sha256"))
            check(temporary.renameTo(destination))
        }
        ready.writeText(signature)
        return directory
    }

    override fun close() { engine?.release(); engine = null }
}

internal class SpeechQualityAuditor(
    private val context: Context,
    private val store: SpeechQualityStore,
    private val keepGoing: () -> Boolean,
    private val renderOverride: (suspend (String, SpeechQualityProfile, Boolean) -> Render)? = null,
    private val recognizeOverride: ((FloatArray) -> Pair<String, String?>)? = null,
    private val phonemeOverride: ((FloatArray) -> SpeechQualityPhones?)? = null,
) {
    private var transcriptTeachers: List<SpeechQualityRule> = emptyList()
    private var voice: LamiResidentPcmSession? = null
    private var voiceSteps = 0
    private var voiceUsesUserSettings = false
    private var voiceSpeed = 1f
    private var voiceSeed = 42
    private val recognizer = SpeechQualityRecognizer(context, keepGoing)
    private val phonemeRecognizer = SpeechQualityPhonemeRecognizer(context, keepGoing)

    private suspend fun ensureAllowed() {
        currentCoroutineContext().ensureActive()
        if (!keepGoing()) throw CancellationException("Live work takes priority")
    }

    internal data class Render(val pcm: FloatArray, val wave: SpeechQualityWave, val millis: Long, val firstAudioMillis: Long? = null)

    private suspend fun render(source: String, profile: SpeechQualityProfile, userSettings: Boolean = false): Render {
        ensureAllowed()
        renderOverride?.let { return it(source, profile, userSettings) }
        if (voice == null || voiceSteps != profile.steps || voiceUsesUserSettings != userSettings ||
            voiceSpeed != profile.actualSpeed || voiceSeed != profile.actualSeed) {
            voice?.close()
            val model = supertonicAuditionModels(context, normalChatPlayback = true, numThreads = 1,
                preparedPhraseCacheEnabled = false, generationStepsOverride = profile.steps,
                speechProsodyOverride = SupertonicPhraseProsody(profile.actualSpeed, 1f, profile.steps),
                useUniDic = false, generationSeedOverride = profile.actualSeed)
                .single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
            check(model.unavailableReason == null)
            voice = model.open(); voiceSteps = profile.steps; voiceUsesUserSettings = userSettings
            voiceSpeed = profile.actualSpeed; voiceSeed = profile.actualSeed
            // Serving changes steps on a resident engine. Do not penalize a candidate for
            // the audit's lazy model initialization while comparing it with a warm baseline.
            val preparing = SystemClock.elapsedRealtime()
            voice!!.prewarm()
            ensureAllowed()
            if (BuildConfig.DEBUG) android.util.Log.i("LamiSpeechQuality",
                "voice_ready steps=${profile.steps} preparation_ms=${SystemClock.elapsedRealtime() - preparing}")
        }
        val blocks = mutableListOf<FloatArray>()
        val started = SystemClock.elapsedRealtime()
        var firstAudio: Long? = null
        voice!!.stream(profile.nativeText) { ensureAllowed(); if (firstAudio == null) firstAudio = SystemClock.elapsedRealtime() - started; blocks += it.copyOf() }
        val elapsed = SystemClock.elapsedRealtime() - started
        val pcm = ChatReplyPacing.prepare(source, blocks).qualitySamples()
        ensureAllowed()
        return Render(pcm, SpeechQualityWave.inspect(pcm), elapsed, firstAudio)
    }

    private fun recognized(samples: FloatArray): Pair<String, String?> {
        val raw = recognizeOverride?.invoke(samples) ?: recognizer.recognize(samples).let { it to SpeechQualityReading.reading(it, strict = false) }
        val taught = SpeechQualityEvidencePolicy.reference(raw.first, transcriptTeachers, strict = false)
            ?.takeIf { it.teacherIds.isNotEmpty() }?.canonical
        return raw.first to (taught ?: raw.second)
    }

    private fun recognizePhones(samples: FloatArray): SpeechQualityPhones? = when {
        phonemeOverride != null -> phonemeOverride.invoke(samples)
        samples.size !in 1..24_000 * 16 -> null
        else -> phonemeRecognizer.recognize(samples)
    }

    /** null is insufficient evidence, including a low-confidence disagreement. */
    private fun matchesPhones(source: String, expected: String, samples: FloatArray): Boolean? {
        return matchesPhones(source, expected, recognizePhones(samples))
    }

    private fun matchesPhones(source: String, expected: String, phones: SpeechQualityPhones?): Boolean? {
        val kana = SpeechQualityEvidencePolicy.reference(source, transcriptTeachers)?.kana ?: SpeechQualityReading.kana(source)
        val reference = SpeechQualityPhonemes.expected(expected, kana) ?: return null
        if (phones == null) return null
        if (!phones.confidence.isFinite() || !phones.weakest.isFinite() ||
            phones.confidence < SpeechQualityUserAssessment.MIN_CONFIDENCE ||
            phones.weakest < SpeechQualityUserAssessment.MIN_PHONE_CONFIDENCE) return null
        return SpeechQualityPhonemes.matches(reference, phones.phones)
    }

    private fun resolveReplay(claimed: SpeechQualityTask): SpeechQualityTask {
        return if (claimed.pcm == null && claimed.captureId != null) {
            val state = store.read()
            val native = LamiSupertonicJapaneseText.nativeInput(claimed.source)
            val snapshot = SpeechQualitySnapshot(state.fingerprint, state.rules)
            val decision = snapshot.decision(claimed.source, native)
            val manual = snapshot.rules.any { it.id in decision?.ids.orEmpty() && it.origin == "user" }
            claimed.copy(nativeText = decision?.nativeText ?: native,
                steps = decision?.steps ?: LamiSupertonicProsody.forText(claimed.source).denoiseSteps ?: 5,
                cpu = true, appliedRule = decision?.ids?.singleOrNull(), appliedRuleIds = decision?.ids,
                speechSpeed = decision?.speed, voiceSeed = decision?.seed,
                generalizedRuleIds = decision?.ids?.takeIf { decision.generalized }, comparisonProfile = null,
                expected = if (manual) SpeechQualityReading.reading(decision!!.nativeText, strict = false) else null)
        } else claimed
    }

    private suspend fun inspect(claimed: SpeechQualityTask) {
        ensureAllowed()
        val state = store.read()
        transcriptTeachers = SpeechQualityEvidencePolicy.teachers(state, claimed)
        if (claimed.userRuleId != null) { inspectUserReading(claimed); return }
        if (claimed.transferRuleId != null) { inspectTransfer(claimed); return }
        val replay = resolveReplay(claimed)
        val reference = SpeechQualityEvidencePolicy.reference(state, replay)
        val task = replay.copy(assessmentKey = SpeechQualityEvidencePolicy.key(state, claimed),
            referenceKana = reference?.kana.takeIf { replay.expected == null })
        val expected = task.expected ?: reference?.canonical ?: SpeechQualityReading.reading(task.source)
        val captured = task.pcm?.let { SpeechQualityAudio.read(store.audioDirectory.resolve(it)) }
        if (expected == null && captured == null) {
            store.finish(task, "uncertain", "読みを確定するための判断材料を待っています。", reason = "expected_unknown"); return
        }
        val appliedIds = task.appliedRuleIds.orEmpty().ifEmpty { listOfNotNull(task.appliedRule) }
        val manual = store.read().rules.any { it.id in appliedIds && it.origin == "user" }
        val baseline = if (captured == null) render(task.source, SpeechQualityProfile(task.nativeText, task.steps,
            speed = task.speechSpeed, seed = task.voiceSeed), userSettings = manual) else
            Render(captured, SpeechQualityWave.inspect(captured), 0)
        val (beforeText, beforeReading) = recognized(baseline.pcm)
        var observedPhones: SpeechQualityPhones? = null
        var phonesInspected = false
        fun actualPhones(): SpeechQualityPhones? {
            if (!phonesInspected && expected != null) { observedPhones = recognizePhones(baseline.pcm); phonesInspected = true }
            return observedPhones
        }
        suspend fun complete(result: String, detail: String, rule: SpeechQualityRule? = null, reason: String? = null) {
            var observation: SpeechQualityObservation? = null
            if (result != "retry" && SpeechQualityMeasurement.isLive(task, task.fingerprint)) {
                val reference = expected?.let { SpeechQualityPhonemes.expected(it, task.referenceKana ?: SpeechQualityReading.kana(if (manual) task.nativeText else task.source)) }
                val actual = SpeechQualityMeasurement.reading(expected, beforeReading, actualPhones(), baseline.wave, reference)
                val ids = task.generalizedRuleIds.orEmpty()
                val sourceHash = SpeechQualityTransfers.contextKey(task.source)
                val rules = store.read().rules.filter { it.id in ids }
                val heldOut = ids.isNotEmpty() && rules.size == ids.size && rules.all {
                    if (it.reviewConfirmed && it.origin == "user") !it.pendingProof && it.scopeSources == null &&
                        !it.proofSources.isNullOrEmpty() && sourceHash !in it.proofSources
                    else it.transfer != null && SpeechQualityTransfers.complete(it.transfer) && sourceHash !in it.transfer.proofSources }
                var before: String? = null
                if (heldOut && task.comparisonProfile?.cpu == true && expected != null) {
                    val shadow = render(task.source, task.comparisonProfile)
                    val (_, shadowReading) = recognized(shadow.pcm)
                    before = SpeechQualityMeasurement.reading(expected, shadowReading, recognizePhones(shadow.pcm), shadow.wave, reference)
                }
                observation = SpeechQualityObservation(actual, ids.isNotEmpty(), heldOut, before, sourceHash)
                ensureAllowed()
            }
            store.finish(task, result, detail, rule, observation, reason)
        }
        if (expected == null) {
            complete("uncertain", "読みの確定を保留: $beforeText ／ 飽和${baseline.wave.clipped} ／ 語中無音${baseline.wave.internalQuietMs}ms", reason = "expected_unknown")
            return
        }
        if (manual && appliedIds.isNotEmpty() && (task.evidenceFingerprint == null || task.evidenceFingerprint == task.fingerprint)) {
            ensureAllowed()
            val phones = actualPhones()
            val result = SpeechQualityUserAssessment.inspect(0, 0, expected, beforeText, beforeReading, phones, baseline,
                phoneReference = SpeechQualityPhonemes.expected(expected, SpeechQualityReading.kana(task.nativeText)))
            ensureAllowed()
            if (result.passed) complete("verified", beforeText)
            else if (result.issues.any { it in listOf("phone_unknown", "phone_uncertain", "pitch_unknown", "unsupported") })
                complete("uncertain", result.issues.joinToString("・", transform = SpeechQualityUserAssessment::label), reason = "manual_uncertain")
            else complete("mismatch", result.issues.joinToString("・", transform = SpeechQualityUserAssessment::label))
            return
        }
        // A recognizer's unsupported output is uncertainty, not evidence to change a reading.
        if (beforeReading == null) { complete("uncertain", beforeText, reason = "transcript_unknown"); return }
        // Written ASR can silently repair a missing sound. Require independent acoustic evidence
        // for ordinary recordings as well as user readings, before verifying or changing a rule.
        val phoneMatch = matchesPhones(task.source, expected, actualPhones())
        ensureAllowed()
        if (phoneMatch == null) {
            complete("uncertain", "音素検査の確信度・対応範囲が不足するため読みの判定を保留しました。$beforeText", reason = if (SpeechQualityPhonemes.expected(expected, task.referenceKana ?: SpeechQualityReading.kana(task.source)) == null) "phone_unsupported" else "phone_uncertain")
            return
        }
        if (phoneMatch && beforeReading != expected) {
            complete("uncertain", "文字起こしと音素検査が一致しないため読みの変更を保留しました。$beforeText", reason = "recognizer_disagreement")
            return
        }
        if (beforeReading == expected && phoneMatch && baseline.wave.healthy) {
            complete("verified", beforeText); return
        }
        if (captured != null && task.evidenceFingerprint != null && task.evidenceFingerprint != task.fingerprint) {
            complete("deferred", "モデル更新前の記録を確認しました。以前の音声から現在の補正を自動変更しません。$beforeText", reason = "old_generation")
            return
        }
        if (task.appliedRule != null) { complete("mismatch", beforeText); return }
        val candidates = SpeechQualityPolicy.candidates(task)
        val candidate = candidates.getOrNull(task.candidate)
        if (candidate == null) { complete("deferred", beforeText, reason = "candidate_exhausted"); return }
        if (SpeechQualityReading.reading(candidate.nativeText, strict = false) != expected) {
            complete("retry", beforeText); return
        }
        val durationFactor = (expected.split('|').size.toFloat() / beforeReading.split('|').size).coerceIn(.6f, 2f)
        val ruleId = speechQualityHash(task.fingerprint + task.source + candidate.nativeText + candidate.steps)
        if (store.read().rules.any { it.id == ruleId && !it.active }) {
            complete("retry", beforeText); return
        }
        val baselineProfile = SpeechQualityProfile(task.nativeText, task.steps, speed = task.speechSpeed, seed = task.voiceSeed)
        val fairBaseline = if (baseline.millis > 0) baseline else render(task.source, baselineProfile)
        if (validateCandidate(task.source, candidate, expected, fairBaseline, durationFactor, baselineProfile)) {
            ensureAllowed()
            val rule = SpeechQualityRule(ruleId, task.fingerprint, task.source, task.nativeText,
                candidate, "auto", System.currentTimeMillis(), transfer = if (reference?.teacherIds.orEmpty().isEmpty()) SpeechQualityTransfers.propose(task.source, candidate, observedPhones) else null,
                teacherIds = reference?.teacherIds?.takeIf { it.isNotEmpty() })
            complete("improved", "3種類の入力で読み・波形・話速を確認しました。", rule)
        } else complete("retry", beforeText)
    }

    private suspend fun inspectTransfer(task: SpeechQualityTask) {
        val rule = store.read().rules.firstOrNull { it.id == task.transferRuleId && it.active && it.fingerprint == task.fingerprint } ?: return
        val transfer = rule.transfer?.takeIf { it.pending } ?: return
        val index = transfer.checked.size
        if (index >= 6) return
        val caseIndex = index % 3; val round = index / 3
        val source = transfer.cases[caseIndex]
        val expected = SpeechQualityReading.reading(source) ?: return
        val reference = SpeechQualityTransfers.reference(source) ?: return
        val native = LamiSupertonicJapaneseText.nativeInput(source)
        val original = LamiSupertonicProsody.forText(source)
        val beforeProfile = SpeechQualityProfile(native, original.denoiseSteps ?: 5, speed = original.speed)
        val checkingBaseline = transfer.baseline.size == transfer.checked.size
        val profile = if (checkingBaseline) beforeProfile else SpeechQualityTransfers.apply(source, native, transfer)
            ?.copy(speed = original.speed) ?: run {
                store.finishTransfer(task, transfer.copy(status = "deferred", detail = "現在の文章へ単語の補正を適用できないため保留しました。")); return
            }
        val audio = render(source, profile)
        val (text, reading) = recognized(audio.pcm)
        val phones = recognizePhones(audio.pcm)
        ensureAllowed()
        val before = if (checkingBaseline) null else transfer.baseline[index]
        var row = SpeechQualityUserAssessment.inspect(caseIndex, round, expected, text, reading, phones, audio, before, reference)
        if (!checkingBaseline) {
            if (reading != expected) row = row.copy(issues = (row.issues + "transcript").distinct())
            if (before!!.wave.pitch <= 0 || before.wave.clipped != 0) row = row.copy(issues = (row.issues + "reference_uncertain").distinct())
            val previous = transfer.checked.firstOrNull { it.caseIndex == caseIndex && it.round == 0 }
            if (round > 0 && previous != null && !SpeechQualityUserAssessment.stable(previous, row))
                row = row.copy(issues = (row.issues + "unstable").distinct())
        }
        var next = if (checkingBaseline) transfer.copy(baseline = transfer.baseline + row)
            else transfer.copy(checked = transfer.checked + row)
        if (!checkingBaseline && !row.passed) next = next.copy(status = "deferred", detail = "別文への補正は保留しました。" + row.issues.joinToString("・", transform = SpeechQualityUserAssessment::label))
        else if (!checkingBaseline && next.checked.size == 6) next = next.copy(status = "verified", detail = "元の文と別の2文を各2回検査し、単語の補正を別文にも適用します。")
        store.finishTransfer(task, next)
        SpeechQualityRuntime.updated(context)
    }

    private suspend fun inspectUserReading(task: SpeechQualityTask) {
        val state = store.read()
        val check = state.userChecks.firstOrNull { it.ruleId == task.userRuleId && it.signature == task.userCheckSignature } ?: return
        val rule = state.rules.firstOrNull { it.id == task.userRuleId && it.active && it.fingerprint == task.fingerprint } ?: return
        val progress = check.progress ?: SpeechQualityUserProgress()
        if (check.cases.isEmpty() || check.cases.any { it.phoneReference(check.reading) == null }) {
            store.finishUserCheck(task, "deferred", "保存した読みの音素変換に未対応です。読みは保持しています。", progress = progress)
            return
        }
        val total = check.cases.size * SpeechQualityUserReadings.REPEATS
        suspend fun sample(profile: SpeechQualityProfile, index: Int, round: Int,
            reference: SpeechQualityUserEvidence? = null): SpeechQualityUserEvidence {
            val case = check.cases[index]
            transcriptTeachers = SpeechQualityEvidencePolicy.teachers(state, task.copy(source = case.source))
            val audio = render(case.source, profile.copy(nativeText = case.input(profile)), userSettings = true)
            val (text, reading) = recognized(audio.pcm)
            ensureAllowed()
            val phones = recognizePhones(audio.pcm)
            ensureAllowed()
            return SpeechQualityUserAssessment.inspect(index, round, case.expected(check.reading), text, reading, phones, audio, reference,
                case.phoneReference(check.reading))
        }
        fun failed(next: SpeechQualityUserProgress, evidence: SpeechQualityUserEvidence) = next.copy(last = evidence,
            failures = next.failures.toMutableMap().also { counts -> evidence.issues.forEach { counts[it] = (counts[it] ?: 0) + 1 } })
        fun repeated(evidence: SpeechQualityUserEvidence, earlier: List<SpeechQualityUserEvidence>): SpeechQualityUserEvidence {
            val previous = earlier.firstOrNull { it.caseIndex == evidence.caseIndex && it.round == 0 }
            return if (evidence.passed && evidence.round > 0 && previous?.passed == true && !SpeechQualityUserAssessment.stable(previous, evidence))
                evidence.copy(issues = listOf("unstable")) else evidence
        }
        fun complete(status: String, next: SpeechQualityUserProgress, tuning: SpeechQualityProfile? = null) {
            store.finishUserCheck(task, status, "${check.cases.size}条件を各${SpeechQualityUserReadings.REPEATS}回、音素・音割れ・無音・話速・高さで確認しました。" +
                if (status == "improved") "読みを保持して自動反映しました。" else "保存した読みを保持しています。", tuning, next)
            SpeechQualityRuntime.updated(context)
        }
        if (progress.baseline.size < total) {
            val index = progress.baseline.size % check.cases.size
            val round = progress.baseline.size / check.cases.size
            val profile = task.userBaseline ?: SpeechQualityProfile(task.nativeText, task.steps, speed = task.speechSpeed, seed = task.voiceSeed)
            val evidence = repeated(sample(profile, index, round), progress.baseline)
            var next = progress.copy(baseline = progress.baseline + evidence, rendered = progress.rendered + 1)
            if (!evidence.passed) next = failed(next, evidence)
            if (next.baseline.size == total && next.baseline.all { it.passed }) complete("verified", next)
            else store.finishUserCheck(task, "continue", if (evidence.passed)
                "${check.cases[index].label}・${round + 1}回目を確認。基準音声 ${next.baseline.size}/$total 条件を検査済み。"
                else SpeechQualityUserAssessment.detail(check, evidence) + "。原因に応じた候補を検査します。", progress = next)
            return
        }
        val candidate = progress.candidate ?: SpeechQualityUserReadings.candidates(rule, progress.failures.keys)
            .firstOrNull { it.key !in progress.tried }.takeUnless { progress.tried.size >= SpeechQualityUserReadings.MAX_CANDIDATES }
        if (candidate == null) {
            val reason = progress.last?.let { SpeechQualityUserAssessment.detail(check, it) } ?: "判定できない条件があります。"
            store.finishUserCheck(task, "deferred", "${progress.tried.size}候補を検査。$reason。読みを保持し、モデルや調整方法の更新後に再検査します。", progress = progress)
            return
        }
        val order = (progress.baseline.filterNot { it.passed }.map { it.caseIndex } + check.cases.indices).distinct()
        val index = order[progress.passed.size % check.cases.size]
        val round = progress.passed.size / check.cases.size
        val sameCase = progress.baseline.filter { it.caseIndex == index }
        val reference = sameCase.firstOrNull { it.wave.pitch > 0 && (it.wave.pitchJumps ?: 0) == 0 } ?: sameCase.first().let { original ->
            val healthyPitch = progress.baseline.filter { it.wave.pitch > 0 && (it.wave.pitchJumps ?: 0) == 0 }
                .map { it.wave.pitch }.sorted().let { it.getOrNull(it.size / 2) }
            if (healthyPitch == null) original else original.copy(wave = original.wave.copy(pitch = healthyPitch))
        }
        val evidence = repeated(sample(candidate, index, round, reference), progress.passed)
        val next = progress.copy(candidate = candidate, rendered = progress.rendered + 1)
        if (!evidence.passed) {
            val rejected = failed(next.copy(candidate = null, passed = emptyList(), tried = progress.tried + candidate.key), evidence)
            store.finishUserCheck(task, "continue", SpeechQualityUserAssessment.detail(check, evidence) +
                "。別の候補へ進みます（${rejected.tried.size}/${SpeechQualityUserReadings.MAX_CANDIDATES}）。", progress = rejected)
        } else {
            val passed = next.copy(passed = progress.passed + evidence)
            if (passed.passed.size == total) complete("improved", passed, candidate)
            else store.finishUserCheck(task, "continue", "調整候補 ${passed.passed.size}/$total 条件が一致。繰り返し確認を続けます。", progress = passed)
        }
    }

    private fun syncUserReadings() {
        val state = store.read()
        store.syncUserChecks(state.fingerprint, SpeechQualityUserReadings.plans(state))
    }

    private suspend fun validateCandidate(source: String, candidate: SpeechQualityProfile, expected: String,
        fairBaseline: Render, durationFactor: Float, baselineProfile: SpeechQualityProfile): Boolean {
        val candidateCore = candidate.nativeText.trimEnd('。', '.', '！', '!', '？', '?')
        val baselineCore = baselineProfile.nativeText.trimEnd('。', '.', '！', '!', '？', '?')
        val variants = listOf(candidate.nativeText to baselineProfile.nativeText,
            "$candidateCore。" to "$baselineCore。",
            "「$candidateCore」" to "「$baselineCore」",
            "（$candidateCore）" to "（$baselineCore）").distinctBy { it.first }.take(3)
        if (variants.size < 3) return false
        // Punctuation changes natural prosody. Compare each candidate with the original voice
        // in the SAME context; an unquoted reference must not reject a naturally higher quote.
        val references = variants.map { (input, baselineInput) ->
            input to if (baselineInput == baselineProfile.nativeText) fairBaseline else
                render(source, baselineProfile.copy(nativeText = baselineInput))
        }
        for ((input, reference) in references) {
            ensureAllowed()
            if (!SpeechQualityReading.eligible(input)) return false
            val result = render(source, candidate.copy(nativeText = input))
            val (_, reading) = recognized(result.pcm)
            val phoneMatch = if (reading == expected) matchesPhones(source, expected, result.pcm) else null
            val comparable = SpeechQualityPolicy.comparable(reference.wave, result.wave, durationFactor)
            val timely = result.millis <= maxOf(1_200L, reference.millis * 3 / 2 + 200)
            if (BuildConfig.DEBUG) android.util.Log.i("LamiSpeechQuality",
                "candidate_check source_hash=${speechQualityHash(source).take(8)} input_hash=${speechQualityHash(input).take(8)} " +
                    "steps=${candidate.steps} reading_ok=${reading == expected} phones_ok=$phoneMatch wave_ok=$comparable " +
                    "latency_ok=$timely synthesis_ms=${result.millis} reference_ms=${reference.millis} duration_factor=$durationFactor " +
                    "pitch_ratio=${result.wave.pitch / reference.wave.pitch} rms_ratio=${result.wave.rms / reference.wave.rms}")
            if (reading != expected || phoneMatch != true || !comparable || !timely) return false
        }
        return true
    }

    suspend fun run(maxTasks: Int = 12, millis: Long = 60_000, seed: Boolean = true,
        dailyLimit: Int = SpeechQualityPolicy.DAILY_TRIALS, importUserReadings: Boolean = seed, includeEvidence: Boolean = true) {
        val started = SystemClock.elapsedRealtime()
        val owner = UUID.randomUUID().toString()
        try {
            ensureAllowed()
            LamiPostalPronunciation.prepare(context.cacheDir)
            if (importUserReadings) { ensureAllowed(); syncUserReadings() }
            if (includeEvidence) { store.syncTransfers(); store.syncEvidence() }
            if (seed) seedCorpus()
            repeat(maxTasks) {
                ensureAllowed()
                if (SystemClock.elapsedRealtime() - started >= millis) return
                val task = store.claim(owner, dailyLimit = dailyLimit) ?: return
                try { inspect(task) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    android.util.Log.w("LamiSpeechQuality", "audit_deferred", failure)
                    store.update { state ->
                        val index = state.tasks.indexOfFirst { it.id == task.id && it.owner == owner }
                        if (index >= 0) state.tasks[index] = state.tasks[index].copy(owner = "", leaseUntil = System.currentTimeMillis() + 900_000)
                        state.lastError = "検査を保留しました。通常の会話には影響しません。"
                    }
                }
                if (includeEvidence) { store.syncTransfers(); store.syncEvidence() }
                if (seed) seedCorpus()
                if (importUserReadings) { ensureAllowed(); syncUserReadings() }
            }
        } finally {
            withContext(NonCancellable) {
                try { voice?.close() } finally { voice = null; recognizer.close(); phonemeRecognizer.close() }
                runCatching { store.writeStudyReport() }
            }
        }
    }

    private suspend fun seedCorpus() {
        ensureAllowed()
        val state = store.read()
        if (!state.enabled || state.fingerprint.isBlank() || state.tasks.size >= 4) return
        val lines = context.assets.open("speech_quality/corpus.tsv").bufferedReader().use { it.readLines() }.drop(1)
        val plans = lines.flatMap { line ->
            val fields = line.split('\t', limit = 2)
            val text = fields[1].replace("\\n", "\n")
            val clean = io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts(text, preserveLayout = true)
            val spoken = ChatReplyPacing.retainLayout(clean, SpeechTextBuilder.build(clean))
            LamiSupertonicJapaneseText.split(spoken).filter(SpeechQualityReading::eligible).map { fields[0] to it }
        }.distinctBy { it.second }
        if (plans.isEmpty()) return
        val snapshot = SpeechQualitySnapshot(state.fingerprint, state.rules)
        for (offset in plans.indices) {
            val index = (state.cursor + offset) % plans.size
            val (case, source) = plans[index]
            if ((state.seen[speechQualityHash(source)] ?: 0L) > System.currentTimeMillis() - 7 * 86_400_000L) continue
            val baseline = LamiSupertonicJapaneseText.nativeInput(source)
            val decision = snapshot.decision(source, baseline)
            val id = speechQualityHash(state.fingerprint + source + "corpus")
            if (state.tasks.any { it.id == id }) continue
            val steps = decision?.steps ?: LamiSupertonicProsody.forText(source).denoiseSteps ?: 5
            val manual = snapshot.rules.any { it.id in decision?.ids.orEmpty() && it.origin == "user" }
            val task = SpeechQualityTask(id, state.fingerprint, source, decision?.nativeText ?: baseline,
                steps, true, if (manual) SpeechQualityReading.reading(decision!!.nativeText, strict = false) else null,
                null, "corpus:$case", System.currentTimeMillis(), decision?.ids?.singleOrNull(),
                appliedRuleIds = decision?.ids, speechSpeed = decision?.speed, voiceSeed = decision?.seed,
                generalizedRuleIds = decision?.ids?.takeIf { decision.generalized })
            store.enqueue(task)
            store.update { it.cursor = (index + 1) % plans.size }
            return
        }
    }
}
