package io.github.ninbyo02.lami.tts

import android.content.Context
import android.util.AtomicFile
import com.google.gson.Gson
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

internal class SpeechQualityStateReadException : IllegalStateException(MESSAGE) {
    fun disabledState() = SpeechQualityState(enabled = false, lastError = MESSAGE, readFailed = true)

    private companion object {
        const val MESSAGE = "保存した検査情報を読み込めないため、自動改善を停止しました。保存済みの読みと検査記録は保持しています。"
    }
}

/** Separate, bounded, private state. File locks cover commits, never synthesis/recognition. */
internal class SpeechQualityStore(val directory: File) {
    private val stateFile = directory.resolve("state.json")
    private val stateBackup = directory.resolve("state.json.bak")
    private val pendingState = directory.resolve("state.json.new")
    val audioDirectory = directory.resolve("audio")
    private val gson = Gson()
    private val localLock = locks.getOrPut(directory.canonicalPath) { Any() }

    private data class StoredState(
        val state: SpeechQualityState,
        val audioReferences: Set<String> = emptySet(),
        val usesLegacyBackup: Boolean = false,
    )

    private fun readLocked(): StoredState {
        return readStorage {
            // A legacy backup is authoritative, but inspecting it must not replace the
            // base file until the backup has been read and validated.
            val backup = readStateFile(stateBackup)
            val bytes = backup ?: readStateFile(stateFile) ?: return@readStorage StoredState(SpeechQualityState())
            var state = gson.fromJson(bytes.decodeToString(throwOnInvalidSequence = true), SpeechQualityState::class.java)
            check(state.version in 1..2 && state.rules.size <= SpeechQualityPolicy.MAX_RULES && state.tasks.size <= SpeechQualityPolicy.MAX_TASKS)
            if (state.version == 1) {
                for (index in state.tasks.indices) state.tasks[index] = state.tasks[index].copy(confirmed = true,
                    evidenceFingerprint = state.tasks[index].fingerprint)
                state.version = 2
            }
            check(state.events.size <= 64 && state.seen.size <= 512)
            check(state.tasks.all { it.id.matches(Regex("[a-f0-9]{64}")) && it.source.length <= 256 &&
                it.nativeText.length <= 256 && (it.pcm == null || it.pcm == "${it.id}.pcm") && it.steps in 5..10 })
            // Repairs below are only in memory until the next state commit.
            val audioReferences = audioReferences(state)
            check(state.rules.all { it.source.length in 1..80 && it.profile.nativeText.length in 1..96 &&
                (it.scopeSources == null || it.scopeSources.size in 1..6 && it.scopeSources.all { source -> source.length in 1..256 }) &&
                it.profile.steps in listOf(5, 7) && it.origin in listOf("auto", "user") && it.aliases.size <= 8 && it.nativeAliases.size <= 8 })
            for (index in state.rules.indices) {
                val rule = state.rules[index]
                if (rule.reviewConfirmed && !rule.pendingProof && (rule.proofSources.isNullOrEmpty() ||
                    rule.proofSources.size > 6 || rule.proofSources.any { !it.matches(Regex("[a-f0-9]{64}")) }))
                    state.rules[index] = rule.copy(pendingProof = true, proofSources = null)
                if (rule.transfer != null && !SpeechQualityTransfers.valid(rule.transfer)) {
                    state.rules[index] = rule.copy(transfer = null)
                    state.tasks.removeAll { it.transferRuleId == rule.id }
                    state.lastError = "別文への補正の検証情報をリセットしました。元の補正は保持しています。"
                }
            }
            if (state.evidence.size > SpeechQualityEvidencePolicy.MAX_ITEMS || state.evidence.any { item ->
                item.id != item.task.id || !item.id.matches(Regex("[a-f0-9]{64}")) ||
                    item.task.source.length > 256 || item.task.originalSource?.length?.let { it > 512 } == true ||
                    item.task.originalContext?.length?.let { it > 512 } == true ||
                    item.task.pcm?.let { it != "${item.id}.pcm" } == true || item.reason !in SpeechQualityEvidencePolicy.reasons
            }) {
                state.evidence.clear(); state.tasks.removeAll { it.evidenceId != null }
                state.lastError = "保留の再検査情報をリセットしました。保存した読みは保持しています。"
            }
            if (!state.study.valid()) state.study = SpeechQualityStudy(fingerprint = state.fingerprint)
            val validUserChecks = runCatching { state.userChecks.size <= SpeechQualityPolicy.MAX_RULES && state.userChecks.all {
                it.word.length in 1..24 && it.reading.length in 1..64 && it.cases.size <= 6 &&
                    it.status in listOf("pending", "checking", "verified", "improved", "deferred") &&
                    it.cases.all { case -> case.source.length <= 256 && case.input(SpeechQualityProfile(it.reading, 7)).length <= 80 } &&
                    (it.progress == null || SpeechQualityUserAssessment.valid(it.progress, it.cases.size) &&
                        (it.progress.candidate == null || SpeechQualityUserReadings.validTuning(it.reading, it.progress.candidate)) &&
                        it.progress.baseline.distinctBy { row -> row.caseIndex to row.round }.size == it.progress.baseline.size &&
                        it.progress.passed.distinctBy { row -> row.caseIndex to row.round }.size == it.progress.passed.size)
            } }.getOrDefault(false)
            if (!validUserChecks) {
                // Disposable inspection metadata must never invalidate the authoritative dictionary.
                state = state.copy(userChecks = mutableListOf(), userAuditRequested = false, forceUserAudit = false,
                    lastError = "登録語の検査情報をリセットしました。保存した単語・読みと、発話の記録は保持しています。")
                state.tasks.removeAll { it.userRuleId != null }
            }
            StoredState(state, audioReferences, usesLegacyBackup = backup != null)
        }
    }

    private fun readStateFile(file: File): ByteArray? {
        val path = file.toPath()
        val attributes = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        }
        val limit = SpeechQualityPolicy.MAX_STATE_BYTES
        check(attributes.isRegularFile && attributes.size() <= limit)
        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            input.readNBytes(limit + 1).also { check(it.size <= limit) }
        }
    }

    private inline fun <T> readStorage(block: () -> T): T = try {
        block()
    } catch (_: Exception) {
        // Parser errors can include stored content. Report the failure without logging it.
        throw SpeechQualityStateReadException()
    }

    private fun <T> locked(block: () -> T): T = synchronized(localLock) {
        val stream = readStorage {
            directory.mkdirs()
            RandomAccessFile(directory.resolve("state.lock"), "rw")
        }
        stream.use { readStorage { it.channel.lock() }.use { block() } }
    }

    fun read(): SpeechQualityState = try {
        readRequired()
    } catch (failure: SpeechQualityStateReadException) {
        failure.disabledState()
    }

    fun readRequired(): SpeechQualityState = locked {
        val stored = readLocked()
        removeUnreferencedAudio(stored.audioReferences)
        stored.state
    }

    fun readWithRetention(now: Long = System.currentTimeMillis()): SpeechQualityState = locked {
        val stored = readLocked()
        val state = stored.state
        val expiredTask = state.tasks.any {
            SpeechQualityPolicy.textExpired(it, now) || audioExpired(it, now) && it.leaseUntil <= now
        }
        val expiredEvidence = state.evidence.any { evidence ->
            SpeechQualityPolicy.textExpired(evidence.task, now) || audioExpired(evidence.task, now) &&
                state.tasks.none { it.id == evidence.id && it.leaseUntil > now }
        }
        if (expiredTask || expiredEvidence) {
            prune(state, now)
            commitLocked(stored)
        } else {
            removeUnreferencedAudio(stored.audioReferences)
        }
        state
    }

    fun writeStudyReport(): File = locked {
        val bytes = readLocked().state.study.report().toString(2).toByteArray()
        val file = AtomicFile(directory.resolve("measurement-summary.json"))
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (failure: Throwable) { file.failWrite(output); throw failure }
        file.baseFile
    }

    fun record(capture: SpeechQualityCapture) {
        for (part in capture.selected()) {
            val key = speechQualityHash(capture.snapshot.fingerprint + part.context)
            val manual = capture.snapshot.rules.any { it.id in part.ruleIds.orEmpty().ifEmpty { listOfNotNull(part.ruleId) } && it.origin == "user" }
            recordPart(SpeechQualityTask(key, capture.snapshot.fingerprint, part.source, part.nativeText,
                part.steps, part.cpu, if (manual) "manual" else null, "$key.pcm", part.context,
                System.currentTimeMillis(), part.ruleId, captureId = capture.id,
                evidenceFingerprint = capture.snapshot.fingerprint, speechSpeed = part.speechSpeed, voiceSeed = part.voiceSeed,
                appliedRuleIds = part.ruleIds, sampleKind = if (SpeechQualityRuntime.testRuntime()) "test_playback" else "live_playback",
                comparisonProfile = part.comparisonProfile, generalizedRuleIds = part.generalizedRuleIds, originalContext = part.originalContext), part.pcm)
        }
    }

    fun recordPart(task: SpeechQualityTask, pcm: ChatReplyPcm?, recordingGeneration: Long? = null) {
        val samples = pcm?.takeIf { it.size <= SpeechQualityPolicy.MAX_CLIP_FRAMES }?.qualitySamples()
        val prepared = task.copy(originalSource = task.originalSource ?: SpeechQualityOrigins.source(task.originalContext, task.source),
            originalContext = task.originalContext?.takeIf { it.length <= 512 }, expected = if (task.expected == "manual")
            SpeechQualityReading.reading(task.nativeText, strict = false) else task.expected,
            clipped = samples?.let { SpeechQualityWave.inspect(it, pitch = false).clipped > 0 } == true)
        enqueue(prepared, samples, recordingGeneration)
    }

    fun finishCapture(captureId: String, valid: Boolean, recordingGeneration: Long? = null) = update { state ->
        if (!state.enabled || recordingGeneration != null && state.recordingGeneration != recordingGeneration) return@update
        val now = System.currentTimeMillis()
        state.tasks.removeAll { SpeechQualityPolicy.textExpired(it, now) }
        val indices = state.tasks.indices.filter { state.tasks[it].captureId == captureId && !state.tasks[it].confirmed }
        if (valid) {
            for (index in indices) {
                val task = state.tasks[index]
                state.tasks[index] = task.copy(confirmed = true)
                if (task.audioUnavailable != null) state.audioUnavailable++
                rollbackClipped(state, task)
            }
            state.recorded += indices.size
        } else {
            val removed = indices.map { state.tasks[it] }.toSet()
            state.tasks.removeAll(removed); state.cancelled += removed.size
        }
        prune(state, now)
    }

    fun discardUnfinishedCaptures() = update { state ->
        discardUnfinishedCaptures(state)
        prune(state)
    }

    fun setCollectionEnabled(enabled: Boolean): SpeechQualityState = update { state ->
        if (state.enabled && !enabled) {
            state.collectionGeneration++
            discardUnfinishedCaptures(state)
        }
        state.enabled = enabled
        prune(state)
        state
    }

    private fun discardUnfinishedCaptures(state: SpeechQualityState) {
        val before = state.tasks.size
        state.tasks.removeAll { !it.confirmed }
        state.cancelled += before - state.tasks.size
    }

    private fun rollbackClipped(state: SpeechQualityState, task: SpeechQualityTask) {
        if (!task.clipped || task.appliedRule == null) return
        rollbackUserTuning(state, task, immediate = true)
        val index = state.rules.indexOfFirst { it.id == task.appliedRule && it.origin == "auto" && it.active }
        if (index >= 0) {
            val old = state.rules[index]
            state.rules[index] = if (old.id in task.generalizedRuleIds.orEmpty() && old.transfer != null)
                old.copy(transfer = old.transfer.copy(status = "deferred", detail = "実再生の音割れを確認したため、別文への適用を戻しました。"))
            else old.copy(active = false)
            state.rollbacks++
            event(state, "rollback", task.source, "再生済みの音声に飽和を確認したため補正を戻しました。")
        }
    }

    fun <T> update(block: (SpeechQualityState) -> T): T = locked {
        val stored = readLocked()
        val result = block(stored.state)
        commitLocked(stored)
        result
    }

    private fun commitLocked(stored: StoredState) {
        val bytes = gson.toJson(stored.state).toByteArray()
        check(bytes.size <= SpeechQualityPolicy.MAX_STATE_BYTES)
        val pending = pendingState.toPath()
        FileChannel.open(pending, StandardOpenOption.WRITE, StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        val target = stateFile.toPath()
        if (stored.usesLegacyBackup) Files.move(stateBackup.toPath(), target, ATOMIC_MOVE)
        Files.move(pending, target, ATOMIC_MOVE)
        removeUnreferencedAudio(audioReferences(stored.state))
    }

    private fun audioReferences(state: SpeechQualityState): Set<String> = buildSet {
        state.tasks.mapNotNullTo(this) { it.pcm }
        // Gson may load incomplete evidence that readLocked will discard.
        val evidence: List<SpeechQualityEvidence?> = state.evidence
        evidence.mapNotNullTo(this) { it?.task?.pcm }
    }

    private fun removeUnreferencedAudio(references: Set<String>) {
        val obsolete = audioDirectory.listFiles().orEmpty().filter { file ->
            when {
                file.name.endsWith(".pcm.new") -> true
                file.name.endsWith(".pcm.bak") -> file.name.removeSuffix(".bak") !in references
                file.extension == "pcm" -> file.name !in references
                else -> false
            }
        }
        if (obsolete.isEmpty()) return
        // Persist the state rename before any unlink, including after reopening mid-commit.
        try {
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: IOException) {
            return
        }
        // The directory itself records unfinished cleanup. Failed removals will be retried.
        obsolete.forEach(File::delete)
    }

    fun <T> updateIfReadable(block: (SpeechQualityState) -> T): T? = try {
        update(block)
    } catch (_: SpeechQualityStateReadException) {
        null
    }

    fun event(state: SpeechQualityState, action: String, source: String, detail: String) {
        state.events.add(0, SpeechQualityEvent(System.currentTimeMillis(), action, source.take(96), detail.take(240)))
        while (state.events.size > 64) state.events.removeAt(state.events.lastIndex)
    }

    fun adoptFingerprint(fingerprint: String): SpeechQualityState = update { state -> adoptFingerprint(state, fingerprint) }

    fun adoptGeneration(signature: String, compatibleLegacy: String? = null, evaluator: String? = null): String = update { state ->
        val epoch = if (state.fingerprint.isNotBlank() && (state.generationSignature == signature ||
            state.generationSignature.isBlank() && state.fingerprint == compatibleLegacy)) state.fingerprint else signature
        adoptFingerprint(state, epoch)
        state.generationSignature = signature
        if (evaluator != null) state.evaluationSignature = evaluator
        epoch
    }

    private fun adoptFingerprint(state: SpeechQualityState, fingerprint: String): SpeechQualityState {
        if (state.fingerprint != fingerprint) {
            val previous = state.fingerprint
            state.fingerprint = fingerprint; state.seen.clear(); state.cursor = 0
            state.tasks.removeAll { it.userRuleId != null || it.transferRuleId != null }
            state.userChecks.clear()
            state.study = state.study.forModel(fingerprint)
            for (index in state.tasks.indices) {
                val task = state.tasks[index]
                state.tasks[index] = task.copy(fingerprint = fingerprint,
                    evidenceFingerprint = task.evidenceFingerprint ?: previous,
                    owner = "", leaseUntil = 0)
            }
            for (index in state.rules.indices) {
                val rule = state.rules[index]
                if (rule.origin != "user" || !rule.active) continue
                val raw = rule.aliases.firstOrNull() ?: rule.source
                val pieces = LamiSupertonicJapaneseText.split(raw).filter { it.isNotBlank() && !ChatReplyPacing.isComma(it) }
                if (pieces.size != 1) {
                    state.rules[index] = rule.copy(fingerprint = fingerprint, tuning = null, tuningFailures = 0, pendingProof = rule.reviewConfirmed)
                    continue
                }
                val source = pieces.single()
                val native = LamiSupertonicJapaneseText.nativeInput(source)
                val aliases = listOf(raw, LamiSupertonicJapaneseText.normalize(raw), source).distinct()
                state.rules[index] = rule.copy(fingerprint = fingerprint, source = source, baselineNative = native,
                    aliases = aliases, nativeAliases = nativeAliases(aliases, native), tuning = null, tuningFailures = 0, pendingProof = rule.reviewConfirmed)
            }
        }
        prune(state)
        return state
    }

    fun addUserReading(word: String, kana: String) = update { state -> addReading(state, word, kana) }

    fun confirmReview(id: String, evidenceId: String, kana: String) = update { state ->
        require(SpeechQualityEvidencePolicy.kana(kana)) { "読みをかなで入力してください。" }
        val review = SpeechQualityEvidencePolicy.reviewFromEvidence(state, id, evidenceId)
            ?: error("確認対象の保存期限が切れました。画面を開き直してください。")
        val expected = SpeechQualityReading.canonical(kana)
        restrictConflictingAutomaticReadings(state, review.word, expected, review.scopeSource)
        val generalize = SpeechQualityReadingScope.canGeneralize(review.word, kana,
            state.rules.filter { it.fingerprint == state.fingerprint })
        val knownContexts = (listOf(review.scopeSource) + state.rules.filter { it.active && it.origin == "user" &&
            it.aliases.firstOrNull() == review.word && SpeechQualityReading.canonical(it.profile.nativeText) == expected }
            .flatMap { state.automaticReadingContexts[it.id].orEmpty() }).distinct()
            .take(SpeechQualityReadingScope.MAX_CONFIRMED_CONTEXTS)
        val rule = addReading(state, review.word, kana,
            scopeSources = if (generalize) null else listOf(review.scopeSource), pendingProof = true)
        state.automaticReadingContexts[rule] = if (generalize) knownContexts else listOf(review.scopeSource)
        trimReadingContexts(state)
        val index = state.evidence.indexOfFirst { it.id == evidenceId }
        if (index >= 0 && state.evidence[index].outcome != "uncertain")
            state.evidence[index] = state.evidence[index].copy(outcome = "uncertain", reason = "expected_unknown")
        state.reviewSnoozed[id] = System.currentTimeMillis() + SpeechQualityEvidencePolicy.SNOOZE_MS
        rule
    }

    /** A new conflicting reading narrows earlier automatic defaults to the contexts actually
     * confirmed by the user. Previously explicit dictionary choices remain authoritative. */
    private fun restrictConflictingAutomaticReadings(state: SpeechQualityState, word: String, reading: String, source: String) {
        val changed = mutableSetOf<String>()
        for (index in state.rules.indices) {
            val old = state.rules[index]
            if (!old.active || old.origin != "user" || old.fingerprint != state.fingerprint ||
                old.aliases.firstOrNull() != word || old.id !in state.automaticReadingContexts ||
                SpeechQualityReading.canonical(old.profile.nativeText) == reading) continue
            val contexts = state.automaticReadingContexts[old.id].orEmpty().filter { it != source }
            if (old.scopeSources == contexts && contexts.isNotEmpty()) continue
            changed += old.id
            state.rules[index] = if (contexts.isEmpty()) old.copy(active = false)
                else old.copy(scopeSources = contexts, pendingProof = true, proofSources = null, tuning = null)
            if (contexts.isEmpty()) state.automaticReadingContexts.remove(old.id)
            else state.automaticReadingContexts[old.id] = contexts
        }
        if (changed.isNotEmpty()) {
            state.userChecks.removeAll { it.ruleId in changed }
            state.tasks.removeAll { it.userRuleId in changed }
            // Derived phrase rules must not retain a formerly global reading after its scope changed.
            for (index in state.rules.indices) {
                val rule = state.rules[index]
                if (rule.origin == "auto" && rule.teacherIds.orEmpty().any(changed::contains))
                    state.rules[index] = rule.copy(active = false)
            }
        }
    }

    private fun trimReadingContexts(state: SpeechQualityState) {
        val active = state.rules.filter { it.active && it.origin == "user" }.map { it.id }.toSet()
        state.automaticReadingContexts.keys.retainAll(active)
    }

    fun postponeReview(id: String) = update { state ->
        require(id.matches(Regex("[a-f0-9]{64}")))
        state.reviewSnoozed[id] = System.currentTimeMillis() + SpeechQualityEvidencePolicy.SNOOZE_MS
        trimEvidence(state)
    }

    fun previewReading(fingerprint: String, word: String, kana: String): SpeechQualitySnapshot {
        val id = speechQualityHash(listOf("preview", fingerprint, word, kana).joinToString("\u0000"))
        return SpeechQualitySnapshot(fingerprint, listOf(prepareUserReading(fingerprint, word, kana, id)))
    }

    private fun prepareUserReading(fingerprint: String, word: String, kana: String, id: String): SpeechQualityRule {
        require(word.length in 1..24 && word.none { it in "`<>/\\" })
        require(kana.length in 1..64 && kana.all { it in 'ぁ'..'ゖ' || it in 'ァ'..'ヶ' || it == 'ー' })
        check(fingerprint.isNotBlank())
        val pieces = LamiSupertonicJapaneseText.split(word).filter { it.isNotBlank() && !ChatReplyPacing.isComma(it) }
        require(pieces.size == 1)
        val source = pieces.single(); val native = LamiSupertonicJapaneseText.nativeInput(source)
        val aliases = listOf(word, LamiSupertonicJapaneseText.normalize(word), source).distinct()
        return SpeechQualityRule(id, fingerprint, source, native, SpeechQualityProfile(kana, 7),
            "user", System.currentTimeMillis(), aliases, nativeAliases(aliases, native))
    }

    private fun addReading(state: SpeechQualityState, word: String, kana: String,
        scopeSources: List<String>? = null, pendingProof: Boolean = false): String {
        val id = speechQualityHash(state.fingerprint + word + kana + System.nanoTime())
        val rule = prepareUserReading(state.fingerprint, word, kana, id)
        val previous = state.rules.filter { it.origin == "user" && it.active && it.aliases.firstOrNull() == word && (scopeSources == null || it.scopeSources == scopeSources) }
        for (old in previous) state.rules[state.rules.indexOf(old)] = old.copy(active = false)
        state.userChecks.removeAll { check -> previous.any { it.id == check.ruleId } }
        state.tasks.removeAll { task -> previous.any { it.id == task.userRuleId } }
        check(makeRoomForRule(state)) { "補正は最大128件です。不要な補正を戻してください。" }
        state.rules += rule.copy(pendingProof = pendingProof, scopeSources = scopeSources, reviewConfirmed = pendingProof)
        event(state, "user", word, "指定した読みを保存しました。")
        return id
    }

    fun requestUserAudit(force: Boolean = false, requestId: String = java.util.UUID.randomUUID().toString()) = update {
        it.userAuditRequested = true; it.forceUserAudit = force; it.userAuditRequestId = requestId
    }

    fun shouldResumeUserAudit(): Boolean = read().let { state -> state.enabled && state.userAuditRequested &&
        (state.userAuditRequestId != state.lastUserAuditRequest || state.userChecks.any { it.pending } ||
            state.rules.any { rule -> rule.active && rule.origin == "user" && rule.fingerprint == state.fingerprint &&
                state.userChecks.none { it.ruleId == rule.id } }) }

    fun hasPendingTransfers(): Boolean = read().let { state -> state.enabled && state.rules.any {
        it.active && it.fingerprint == state.fingerprint && it.transfer?.pending == true } }

    private fun transferTaskId(rule: SpeechQualityRule): String = speechQualityHash(
        "transfer-v1:${rule.fingerprint}:${rule.id}:${rule.transfer?.word}:${rule.transfer?.profile?.key}:${rule.transfer?.cases}")

    fun syncTransfers() = update { state ->
        state.tasks.removeAll { task -> task.transferRuleId != null && state.rules.none {
            it.id == task.transferRuleId && it.active && it.fingerprint == state.fingerprint && it.transfer?.pending == true && transferTaskId(it) == task.id } }
        for (rule in state.rules.filter { it.active && it.fingerprint == state.fingerprint && it.transfer?.pending == true }.take(8)) {
            if (state.tasks.size >= SpeechQualityPolicy.MAX_TASKS) break
            if (state.tasks.any { it.transferRuleId == rule.id }) continue
            val transfer = rule.transfer!!
            state.tasks += SpeechQualityTask(transferTaskId(rule), state.fingerprint, rule.source, transfer.profile.nativeText,
                transfer.profile.steps, true, transfer.reading, null, "transfer:${rule.id}", System.currentTimeMillis(), transferRuleId = rule.id)
        }
    }

    fun finishTransfer(task: SpeechQualityTask, next: SpeechQualityTransfer) = update { state ->
        val current = state.tasks.firstOrNull { it.id == task.id && it.owner == task.owner } ?: return@update
        val index = state.rules.indexOfFirst { it.id == task.transferRuleId && it.active && it.fingerprint == state.fingerprint }
        if (index < 0 || task.fingerprint != state.fingerprint || !state.enabled) return@update
        val old = state.rules[index]
        if (transferTaskId(old) != task.id || old.transfer?.pending != true) return@update
        require(SpeechQualityTransfers.valid(next))
        require(next.word == old.transfer.word && next.reading == old.transfer.reading && next.nativeWord == old.transfer.nativeWord &&
            next.profile == old.transfer.profile && next.cases == old.transfer.cases)
        if (next.status == "verified") require(SpeechQualityTransfers.complete(next))
        state.rules[index] = old.copy(transfer = next)
        state.tasks.remove(current)
        if (next.pending) state.tasks += current.copy(owner = "", leaseUntil = 0)
        else {
            if (next.status == "verified") state.improved++ else state.deferred++
            event(state, "transfer-${next.status}", next.word, next.detail)
        }
    }

    /** Rebuild targets, retaining matching results; never delete manual dictionary entries or recordings. */
    fun syncUserChecks(fingerprint: String, plans: List<SpeechQualityUserCheck>) = update { state ->
        if (!state.enabled || state.fingerprint != fingerprint) return@update
        val rules = state.rules.filter { it.active && it.origin == "user" && it.fingerprint == fingerprint }
        if (rules.map { it.id }.toSet() != plans.map { it.ruleId }.toSet() || plans.any { plan ->
                rules.none { it.id == plan.ruleId && it.profile.nativeText == plan.reading } }) return@update
        val freshRequest = state.userAuditRequestId != state.lastUserAuditRequest
        val reset = freshRequest && state.forceUserAudit && state.userAuditRequested
        val old = state.userChecks.associateBy { it.signature }
        state.userChecks.clear()
        state.userChecks += plans.map { if (reset) it else old[it.signature] ?: it }
        state.lastUserAuditRequest = state.userAuditRequestId; state.forceUserAudit = false
        state.tasks.removeAll { task -> task.userRuleId != null && (reset ||
            state.userChecks.none { it.ruleId == task.userRuleId && it.signature == task.userCheckSignature && it.pending }) }
        for (check in state.userChecks.filter { it.pending }) {
            if (state.tasks.size >= SpeechQualityPolicy.MAX_TASKS) break
            if (state.tasks.any { it.userRuleId == check.ruleId && it.userCheckSignature == check.signature }) continue
            val profile = SpeechQualityUserReadings.profile(rules.single { it.id == check.ruleId })
            val id = speechQualityHash(check.signature + profile + "user-audit")
            state.tasks += SpeechQualityTask(id, fingerprint, rules.single { it.id == check.ruleId }.source,
                profile.nativeText, profile.steps, true, SpeechQualityReading.canonical(check.reading), null,
                "user-reading:${check.ruleId}", System.currentTimeMillis(), appliedRule = check.ruleId,
                userRuleId = check.ruleId, userCheckSignature = check.signature, userBaseline = profile,
                speechSpeed = profile.speed, voiceSeed = profile.seed)
        }
        if (state.userChecks.none { it.pending }) state.userAuditRequested = false
    }

    fun finishUserCheck(task: SpeechQualityTask, status: String, detail: String, tuning: SpeechQualityProfile? = null,
        progress: SpeechQualityUserProgress? = null) = update { state ->
        val current = state.tasks.firstOrNull { it.id == task.id && it.owner == task.owner } ?: return@update
        if (!state.enabled || state.fingerprint != task.fingerprint) return@update
        val index = state.userChecks.indexOfFirst { it.ruleId == task.userRuleId && it.signature == task.userCheckSignature }
        val ruleIndex = state.rules.indexOfFirst { it.id == task.userRuleId && it.active && it.origin == "user" && it.fingerprint == task.fingerprint }
        if (index < 0 || ruleIndex < 0) { state.tasks.remove(current); return@update }
        val rule = state.rules[ruleIndex]
        val profile = SpeechQualityUserReadings.profile(rule)
        val claimedProfile = task.userBaseline ?: SpeechQualityProfile(task.nativeText, task.steps,
            speed = task.speechSpeed, seed = task.voiceSeed)
        if (profile.key != claimedProfile.key) {
            state.tasks.remove(current)
            state.userChecks[index] = state.userChecks[index].copy(status = "pending", detail = "発話設定の変更を反映して再検査します。",
                progress = null, checkedAt = 0)
            return@update
        }
        if (progress != null) require(SpeechQualityUserAssessment.valid(progress, state.userChecks[index].cases.size))
        if (status == "retry" || status == "continue") {
            state.tasks.remove(current)
            state.tasks += current.copy(candidate = if (status == "retry") current.candidate + 1 else current.candidate,
                owner = "", leaseUntil = 0)
            state.userChecks[index] = state.userChecks[index].copy(status = "pending", detail = detail.take(240),
                progress = progress ?: state.userChecks[index].progress)
            return@update
        }
        require(status in listOf("verified", "improved", "deferred"))
        if (status == "improved") {
            require(tuning != null && SpeechQualityUserReadings.validTuning(rule.profile.nativeText, tuning))
        }
        if (status == "verified" || status == "improved") require((rule.scopeSources == null ||
            rule.scopeSources.all { source -> state.userChecks[index].cases.any { it.source == source } }) && progress != null &&
            completeUserProof(state.userChecks[index], progress, if (status == "improved") tuning else null)) {
            "すべての条件で繰り返し確認した検査記録が必要です。"
        }
        if (status == "improved") {
            state.rules[ruleIndex] = rule.copy(tuning = tuning, tuningFailures = 0, pendingProof = false)
            state.improved++
        }
        if (status == "verified" || status == "improved") state.rules[ruleIndex] = state.rules[ruleIndex].copy(pendingProof = false,
            proofSources = if (rule.reviewConfirmed) state.userChecks[index].cases.map { SpeechQualityTransfers.contextKey(it.source) }.distinct() else rule.proofSources)
        state.tasks.remove(current)
        state.userChecks[index] = state.userChecks[index].copy(status = status, detail = detail.take(240),
            checkedAt = System.currentTimeMillis(), progress = progress ?: state.userChecks[index].progress)
        if (status == "verified") { state.checked += state.userChecks[index].cases.size; state.replayChecked += state.userChecks[index].cases.size }
        if (status == "deferred") state.deferred++
        if (state.userAuditRequestId == state.lastUserAuditRequest && state.userChecks.none { it.pending } &&
            state.rules.none { active -> active.active && active.origin == "user" &&
                active.fingerprint == state.fingerprint && state.userChecks.none { it.ruleId == active.id } })
            state.userAuditRequested = false
        event(state, "user-$status", state.userChecks[index].word, detail)
    }

    /** Commits cannot bypass the repeated-case checks, even if a worker's control flow regresses. */
    private fun completeUserProof(check: SpeechQualityUserCheck, progress: SpeechQualityUserProgress,
        tuning: SpeechQualityProfile?): Boolean {
        val rows = if (tuning == null) progress.baseline else progress.passed
        val required = check.cases.indices.flatMap { index -> (0 until SpeechQualityUserReadings.REPEATS).map { index to it } }.toSet()
        if (required.isEmpty() || rows.size != required.size || rows.map { it.caseIndex to it.round }.toSet() != required ||
            progress.baseline.size != required.size || progress.baseline.map { it.caseIndex to it.round }.toSet() != required ||
            tuning != null && progress.candidate?.key != tuning.key) return false
        for (row in rows) {
            if (!row.passed || row.expectedPhones != check.cases[row.caseIndex].phoneReference(check.reading)) return false
            val reference = if (tuning == null) null else {
                val sameCase = progress.baseline.filter { it.caseIndex == row.caseIndex }
                val original = sameCase.firstOrNull() ?: return false
                sameCase.firstOrNull { it.wave.pitch > 0 && (it.wave.pitchJumps ?: 0) == 0 } ?: run {
                    val pitch = progress.baseline.filter { it.wave.pitch > 0 && (it.wave.pitchJumps ?: 0) == 0 }
                        .map { it.wave.pitch }.sorted().let { it.getOrNull(it.size / 2) }
                    if (pitch == null) original else original.copy(wave = original.wave.copy(pitch = pitch))
                }
            }
            val inspected = SpeechQualityUserAssessment.inspect(row.caseIndex, row.round,
                check.cases[row.caseIndex].expected(check.reading), row.transcript, row.transcriptReading, row.phones,
                SpeechQualityAuditor.Render(floatArrayOf(), row.wave, row.synthesisMillis, row.firstAudioMillis), reference,
                check.cases[row.caseIndex].phoneReference(check.reading))
            if (!inspected.passed) return false
            if (row.round > 0 && !SpeechQualityUserAssessment.stable(rows.single { it.caseIndex == row.caseIndex && it.round == 0 }, row)) return false
        }
        return true
    }

    private fun rollbackUserTuning(state: SpeechQualityState, task: SpeechQualityTask, immediate: Boolean) {
        val index = state.rules.indexOfFirst { it.id == task.appliedRule && it.origin == "user" && it.active && (it.tuning != null || it.reviewConfirmed && !it.pendingProof) }
        if (index < 0) return
        val rule = state.rules[index]; val profile = rule.tuning ?: rule.profile
        if (task.steps != profile.steps || !task.nativeText.contains(profile.nativeText) ||
            (task.speechSpeed ?: 1f) != profile.actualSpeed || (task.voiceSeed ?: 42) != profile.actualSeed) return
        val failures = rule.tuningFailures + 1
        state.rules[index] = rule.copy(tuning = if (immediate || failures >= 2) null else profile, tuningFailures = failures,
            pendingProof = rule.pendingProof || rule.reviewConfirmed && (immediate || failures >= 2),
            proofSources = if (rule.reviewConfirmed && (immediate || failures >= 2)) null else rule.proofSources)
        if (immediate || failures >= 2) {
            state.rollbacks++
            val check = state.userChecks.indexOfFirst { it.ruleId == rule.id }
            if (check >= 0) state.userChecks[check] = state.userChecks[check].copy(status = "deferred",
                detail = "実際の発話で不一致または音割れを確認したため、読みを保持して音声の調整だけ戻しました。")
            event(state, "user-rollback", rule.aliases.firstOrNull() ?: rule.source, "保存した読みを保持し、音声の調整を戻しました。")
        }
    }

    private fun nativeAliases(aliases: List<String>, native: String) =
        (aliases + native + native.trim { it in "（()）「」『』【】［］[]。.!！?？" }).filter(String::isNotBlank).distinct()

    private fun makeRoomForRule(state: SpeechQualityState): Boolean {
        while (state.rules.size >= SpeechQualityPolicy.MAX_RULES) {
            val old = state.rules.filter { !it.active }.minByOrNull { it.createdAt } ?: return false
            state.rules.remove(old)
        }
        return true
    }

    fun enqueue(incoming: SpeechQualityTask, samples: FloatArray? = null, recordingGeneration: Long? = null): Boolean = update { state ->
        val now = System.currentTimeMillis()
        if (!state.enabled || recordingGeneration != null && state.recordingGeneration != recordingGeneration ||
            SpeechQualityPolicy.textExpired(incoming, now)) return@update false
        val task = if (incoming.fingerprint.isBlank()) incoming.copy(fingerprint = state.fingerprint,
            evidenceFingerprint = state.fingerprint.takeIf(String::isNotBlank)) else incoming
        if (state.tasks.size >= SpeechQualityPolicy.MAX_TASKS) prune(state, now)
        if (state.tasks.any { it.id == task.id }) return@update false
        if (state.fingerprint != task.fingerprint || state.tasks.size >= SpeechQualityPolicy.MAX_TASKS ||
            task.source.length > 256 || task.nativeText.length > 256) {
            state.notRecorded++
            state.lastError = "検査記録を追加できませんでした。記録できなかった区間: ${state.notRecorded}件。検査待ちの件数と空き容量を確認してください。"
            return@update false
        }
        val retained = if (samples != null && samples.size <= SpeechQualityPolicy.MAX_CLIP_FRAMES) {
            require(samples.all(Float::isFinite))
            audioDirectory.mkdirs()
            SpeechQualityAudio.write(audioDirectory.resolve("${task.id}.pcm"), samples)
            task.copy(pcm = "${task.id}.pcm")
        } else task.copy(pcm = null, audioUnavailable = task.audioUnavailable ?: if (task.captureId != null) "length" else null)
        state.tasks += retained
        if (retained.confirmed && retained.captureId != null) {
            state.recorded++
            if (retained.audioUnavailable != null) state.audioUnavailable++
            rollbackClipped(state, retained)
        }
        prune(state, now)
        true
    }

    private fun rememberEvidence(state: SpeechQualityState, current: SpeechQualityTask, assessed: SpeechQualityTask,
        result: String, reason: String?) {
        if (!SpeechQualityEvidencePolicy.retainable(current)) return
        val id = current.evidenceId ?: current.id
        val index = state.evidence.indexOfFirst { it.id == id }
        val old = state.evidence.getOrNull(index)
        if (result !in listOf("uncertain", "deferred") && old == null) return
        val keep = result in listOf("uncertain", "deferred")
        val original = old?.task ?: current.copy(owner = "", leaseUntil = 0, candidate = 0,
            evidenceId = null, evidenceKey = null, assessmentKey = null, referenceKana = null)
        val item = SpeechQualityEvidence(id, original.copy(pcm = if (keep) current.pcm else null),
            reason?.takeIf { it in SpeechQualityEvidencePolicy.reasons } ?: old?.reason ?: "manual_uncertain",
            System.currentTimeMillis(), assessed.assessmentKey ?: SpeechQualityEvidencePolicy.key(state, original),
            outcome = if (keep) "uncertain" else result, rechecks = (old?.rechecks ?: 0) + if (current.evidenceId != null) 1 else 0,
            assessmentKind = if (current.pcm != null) "recorded_pcm" else if (assessed.referenceKana != null || assessed.expected != null) "regenerated" else "text_only",
            evaluatedFingerprint = assessed.fingerprint,
            evaluatedProfile = if (current.pcm == null && (assessed.referenceKana != null || assessed.expected != null))
                SpeechQualityProfile(assessed.nativeText, assessed.steps, true, assessed.speechSpeed, assessed.voiceSeed) else null)
        if (index >= 0) state.evidence[index] = item else state.evidence += item
        trimEvidence(state)
    }

    private fun trimEvidence(state: SpeechQualityState, now: Long = System.currentTimeMillis()) {
        val leased = state.tasks.filter { it.evidenceId != null && it.leaseUntil > now }.map { it.evidenceId }.toSet()
        state.evidence.removeAll { SpeechQualityPolicy.textExpired(it.task, now) }
        val excess = state.evidence.groupBy { it.task.source }.values.flatMap { items ->
            items.sortedByDescending { it.task.createdAt }.drop(SpeechQualityEvidencePolicy.MAX_PER_SOURCE)
        }.map { it.id }.filter { it !in leased }.toSet()
        state.evidence.removeAll { it.id in excess }
        while (state.evidence.size > SpeechQualityEvidencePolicy.MAX_ITEMS) {
            val old = state.evidence.filter { it.id !in leased }.minByOrNull { it.task.createdAt } ?: break
            state.evidence.remove(old)
        }
        state.reviewSnoozed.entries.removeAll { it.value <= now }
        while (state.reviewSnoozed.size > 128) state.reviewSnoozed.remove(state.reviewSnoozed.minBy { it.value }.key)
        val ids = state.evidence.map { it.id }.toSet()
        state.tasks.removeAll { it.evidenceId != null && it.evidenceId !in ids }
    }

    fun syncEvidence() = update { state ->
        if (!state.enabled) return@update
        prune(state)
        for (item in state.evidence.filter { it.outcome == "uncertain" }) {
            if (state.tasks.size >= SpeechQualityPolicy.MAX_TASKS) break
            if (state.tasks.any { it.id == item.id }) continue
            val key = SpeechQualityEvidencePolicy.key(state, item.task)
            if (key == item.evaluationKey) continue
            state.tasks += item.task.copy(fingerprint = state.fingerprint, sampleKind = "evidence_recheck",
                evidenceId = item.id, evidenceKey = key, owner = "", leaseUntil = 0, candidate = 0)
        }
    }

    private fun audioExpired(task: SpeechQualityTask, now: Long) =
        task.pcm != null && task.createdAt <= now - SpeechQualityPolicy.RETENTION_MS

    fun prune(state: SpeechQualityState, now: Long = System.currentTimeMillis()) {
        state.tasks.removeAll { SpeechQualityPolicy.textExpired(it, now) }
        while (state.seen.size > 512) state.seen.remove(state.seen.minBy { it.value }.key)
        trimEvidence(state, now)
        trimReadingContexts(state)
        val recordings = (state.tasks + state.evidence.map { it.task }).mapNotNull { task ->
            val name = task.pcm ?: return@mapNotNull null
            val backup = audioDirectory.resolve("$name.bak")
            task to if (backup.isFile) backup else audioDirectory.resolve(name)
        }.distinctBy { (task, _) -> task.pcm }.sortedBy { (task, _) -> task.createdAt }
        var bytes = recordings.sumOf { (_, file) -> file.length() }
        for ((task, file) in recordings) {
            if (state.tasks.any { it.id == task.id && it.leaseUntil > now }) continue
            val expired = audioExpired(task, now)
            if (!expired && bytes <= SpeechQualityPolicy.MAX_AUDIO_BYTES && file.isFile) continue
            bytes -= file.length()
            val why = if (expired) "expired" else "storage"
            for (index in state.tasks.indices) if (state.tasks[index].pcm == task.pcm) {
                val old = state.tasks[index]
                state.tasks[index] = old.copy(pcm = null, audioUnavailable = why,
                    captureId = old.captureId ?: "legacy:${old.id}")
                if (old.evidenceId == null && old.confirmed && old.audioUnavailable == null) state.audioUnavailable++
            }
            for (index in state.evidence.indices) if (state.evidence[index].task.pcm == task.pcm) {
                val old = state.evidence[index]
                state.evidence[index] = old.copy(task = old.task.copy(pcm = null, audioUnavailable = why))
            }
        }
    }

    fun claim(owner: String, now: Long = System.currentTimeMillis(), dailyLimit: Int = Int.MAX_VALUE): SpeechQualityTask? = updateIfReadable { state ->
        if (!state.enabled) return@updateIfReadable null
        val day = java.time.LocalDate.now().toEpochDay()
        if (state.dailyDay != day) { state.dailyDay = day; state.dailyCount = 0 }
        if (state.dailyCount >= dailyLimit) return@updateIfReadable null
        prune(state, now)
        fun eligible(task: SpeechQualityTask) = task.confirmed && task.fingerprint == state.fingerprint && task.leaseUntil <= now
        fun lane(task: SpeechQualityTask): Int = when {
            task.userRuleId != null -> 0
            task.evidenceId != null -> 2
            task.transferRuleId != null -> 3
            SpeechQualityMeasurement.isLive(task, state.fingerprint) -> 1
            else -> 4
        }
        val lanes = listOf(0, 1, 2, 3, 1, 4)
        val competing = state.tasks.filter(::eligible).map(::lane).distinct().size > 1
        var index = -1
        for (offset in lanes.indices) {
            val slot = (state.claimCursor.coerceAtLeast(0) + offset) % lanes.size
            val candidates = state.tasks.indices.filter { eligible(state.tasks[it]) && lane(state.tasks[it]) == lanes[slot] }
            index = if (lanes[slot] == 0) candidates.firstOrNull { candidate ->
                state.rules.any { it.id == state.tasks[candidate].userRuleId && it.pendingProof }
            } ?: candidates.firstOrNull() ?: -1 else candidates.firstOrNull() ?: -1
            if (index >= 0) { if (competing) state.claimCursor = (slot + 1) % lanes.size; break }
        }
        if (index < 0) return@updateIfReadable null
        state.tasks[index].copy(owner = owner, leaseUntil = now + 120_000).also {
            state.tasks[index] = it
            val checkIndex = state.userChecks.indexOfFirst { check -> check.ruleId == it.userRuleId && check.signature == it.userCheckSignature }
            if (checkIndex >= 0) state.userChecks[checkIndex] = state.userChecks[checkIndex].copy(status = "checking")
            if (dailyLimit < Int.MAX_VALUE) state.dailyCount++
        }
    }

    fun finish(task: SpeechQualityTask, result: String, transcript: String, rule: SpeechQualityRule? = null,
        observation: SpeechQualityObservation? = null, reason: String? = null) = update { state ->
        val current = state.tasks.firstOrNull { it.id == task.id && it.owner == task.owner } ?: return@update
        if (!state.enabled || state.fingerprint != task.fingerprint) return@update
        val now = System.currentTimeMillis()
        if (SpeechQualityPolicy.textExpired(current, now)) {
            prune(state, now)
            return@update
        }
        if (task.assessmentKey != null && task.assessmentKey != SpeechQualityEvidencePolicy.key(state, current)) {
            val index = state.tasks.indexOf(current)
            state.tasks[index] = current.copy(owner = "", leaseUntil = 0, candidate = 0)
            return@update
        }
        if (result == "retry") {
            state.tasks.remove(current)
            state.tasks += current.copy(candidate = current.candidate + 1, owner = "", leaseUntil = 0)
            return@update
        }
        if (observation != null && SpeechQualityMeasurement.isLive(current, state.fingerprint)) {
            state.study = state.study.forModel(state.fingerprint)
            state.study.record(observation)
        }
        state.tasks.remove(current)
        rememberEvidence(state, current, task, result, reason)
        state.seen[speechQualityHash(task.source)] = System.currentTimeMillis()
        when (result) {
            "verified" -> if (task.evidenceId == null) {
                state.checked++
                if (task.pcm != null) state.originalChecked++ else state.replayChecked++
            }
            "improved" -> {
                if (rule != null && state.rules.none { it.id == rule.id } && makeRoomForRule(state)) {
                    state.rules += rule; state.improved++
                }
            }
            else -> if (task.evidenceId == null) state.deferred++
        }
        if (task.evidenceId == null && task.appliedRule != null && result == "mismatch") {
            rollbackUserTuning(state, task, immediate = false)
            val index = state.rules.indexOfFirst { it.id == task.appliedRule && it.origin == "auto" && it.active }
            if (index >= 0) {
                val old = state.rules[index]; val failures = old.failures + 1
                if (old.id in task.generalizedRuleIds.orEmpty() && old.transfer != null) {
                    val transferFailures = old.transfer.failures + 1
                    state.rules[index] = old.copy(transfer = old.transfer.copy(failures = transferFailures,
                        status = if (transferFailures >= 2) "deferred" else old.transfer.status,
                        detail = if (transferFailures >= 2) "再検査の不一致が続いたため、別文への適用を戻しました。" else old.transfer.detail))
                    if (transferFailures >= 2) { state.rollbacks++; event(state, "transfer-rollback", old.transfer.word, "元の句の補正を保持し、別文への適用を戻しました。") }
                } else {
                    state.rules[index] = old.copy(failures = failures, active = failures < 2)
                    if (failures >= 2) { state.rollbacks++; event(state, "rollback", old.source, "再検査で一致しないため、元の設定へ戻しました。") }
                }
            }
        }
        event(state, if (task.evidenceId == null) result else "recheck-$result", task.source, transcript)
        prune(state)
    }

    fun revoke(id: String) = update { state ->
        val index = state.rules.indexOfFirst { it.id == id && it.active }
        if (index >= 0) {
            state.rules[index] = state.rules[index].copy(active = false)
            state.rollbacks++; event(state, "undo", state.rules[index].source, "補正を元へ戻しました。")
            state.userChecks.removeAll { it.ruleId == id }
            state.tasks.removeAll { it.userRuleId == id || it.transferRuleId == id }
        }
    }

    fun clearAudio() = update { state ->
        for (index in state.evidence.indices) {
            val old = state.evidence[index]
            state.evidence[index] = old.copy(task = old.task.copy(pcm = null, audioUnavailable = "deleted"))
        }
        for (index in state.tasks.indices) {
            val task = state.tasks[index]
            if (task.pcm == null) continue
            state.tasks[index] = task.copy(pcm = null, audioUnavailable = "deleted", captureId = task.captureId ?: "legacy:${task.id}")
            if (task.confirmed && task.audioUnavailable == null) state.audioUnavailable++
        }
        prune(state)
    }

    fun clearPending() = update { state ->
        state.collectionGeneration++
        state.tasks.clear(); state.evidence.clear(); state.reviewSnoozed.clear(); state.userChecks.removeAll { it.pending }; state.userAuditRequested = false
        state.lastError = ""; prune(state)
        state
    }

    companion object {
        private val locks = ConcurrentHashMap<String, Any>()
        fun production(context: Context) = SpeechQualityStore(context.noBackupFilesDir.resolve("speech_quality"))
    }
}

internal fun ChatReplyPcm.qualitySamples(): FloatArray = FloatArray(size).also { result ->
    var offset = 0
    for (block in blocks()) { block.copyInto(result, offset); offset += block.size }
}

internal object SpeechQualityAudio {
    fun write(file: File, samples: FloatArray) {
        val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) bytes.putShort((sample.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try { output.write(bytes.array()); atomic.finishWrite(output) }
        catch (failure: Throwable) { atomic.failWrite(output); throw failure }
    }

    fun read(file: File): FloatArray {
        val data = AtomicFile(file).openRead().use { input ->
            val size = input.channel.size()
            require(size in 2..SpeechQualityPolicy.MAX_CLIP_FRAMES * 2L && size % 2 == 0L)
            input.readBytes()
        }
        val bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.remaining() / 2) { bytes.short / 32768f }
    }

    /** Low-pass resampling of the fixed 24 kHz playback contract to ASR's 16 kHz. */
    fun forRecognition(input: FloatArray): FloatArray {
        val output = FloatArray(input.size * 2 / 3 + 16_000)
        val radius = 12
        for (i in 0 until input.size * 2 / 3) {
            val at = i * 1.5; val center = at.toInt()
            var sum = 0.0; var weight = 0.0
            for (j in center - radius..center + radius) {
                val distance = at - j
                if (abs(distance) > radius) continue
                val x = Math.PI * distance * .62
                val sinc = if (abs(x) < 1e-10) 1.0 else kotlin.math.sin(x) / x
                val window = .5 + .5 * kotlin.math.cos(Math.PI * distance / radius)
                val coefficient = sinc * window
                if (j in input.indices) sum += input[j] * coefficient
                weight += coefficient
            }
            output[i + 8_000] = (sum / weight).toFloat()
        }
        return output
    }
}
