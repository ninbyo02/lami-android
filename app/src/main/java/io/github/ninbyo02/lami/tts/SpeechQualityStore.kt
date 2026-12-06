package io.github.ninbyo02.lami.tts

import android.content.Context
import android.util.AtomicFile
import com.google.gson.Gson
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** Separate, bounded, private state. File locks cover commits, never synthesis/recognition. */
internal class SpeechQualityStore(val directory: File) {
    private val stateFile = AtomicFile(directory.resolve("state.json"))
    val audioDirectory = directory.resolve("audio")
    private val gson = Gson()
    private val localLock = locks.getOrPut(directory.canonicalPath) { Any() }

    private fun readLocked(): SpeechQualityState {
        if (!stateFile.baseFile.exists() && !File(stateFile.baseFile.path + ".bak").exists()) return SpeechQualityState()
        return try {
            check(maxOf(stateFile.baseFile.length(), File(stateFile.baseFile.path + ".bak").length()) <= SpeechQualityPolicy.MAX_STATE_BYTES)
            var state = gson.fromJson(stateFile.readFully().decodeToString(), SpeechQualityState::class.java)
            check(state.version in 1..2 && state.rules.size <= SpeechQualityPolicy.MAX_RULES && state.tasks.size <= SpeechQualityPolicy.MAX_TASKS)
            if (state.version == 1) {
                for (index in state.tasks.indices) state.tasks[index] = state.tasks[index].copy(confirmed = true,
                    evidenceFingerprint = state.tasks[index].fingerprint)
                state.version = 2
            }
            check(state.events.size <= 64 && state.seen.size <= 512)
            check(state.tasks.all { it.id.matches(Regex("[a-f0-9]{64}")) && it.source.length <= 256 &&
                it.nativeText.length <= 256 && (it.pcm == null || it.pcm == "${it.id}.pcm") && it.steps in 5..10 })
            check(state.rules.all { it.source.length in 1..80 && it.profile.nativeText.length in 1..96 &&
                it.profile.steps in listOf(5, 7) && it.origin in listOf("auto", "user") && it.aliases.size <= 8 && it.nativeAliases.size <= 8 })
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
            state
        } catch (_: Exception) {
            SpeechQualityState(enabled = false, lastError = "保存した検査情報を読み込めないため、自動改善を停止しました。")
        }
    }

    private fun <T> locked(block: () -> T): T = synchronized(localLock) {
        directory.mkdirs()
        RandomAccessFile(directory.resolve("state.lock"), "rw").use { stream -> stream.channel.lock().use { block() } }
    }

    fun read(): SpeechQualityState = locked { readLocked() }

    fun record(capture: SpeechQualityCapture) {
        for (part in capture.selected()) {
            val key = speechQualityHash(capture.snapshot.fingerprint + part.context)
            val manual = capture.snapshot.rules.any { it.id in part.ruleIds.orEmpty().ifEmpty { listOfNotNull(part.ruleId) } && it.origin == "user" }
            recordPart(SpeechQualityTask(key, capture.snapshot.fingerprint, part.source, part.nativeText,
                part.steps, part.cpu, if (manual) "manual" else null, "$key.pcm", part.context,
                System.currentTimeMillis(), part.ruleId, captureId = capture.id,
                evidenceFingerprint = capture.snapshot.fingerprint, speechSpeed = part.speechSpeed, voiceSeed = part.voiceSeed,
                appliedRuleIds = part.ruleIds), part.pcm)
        }
    }

    fun recordPart(task: SpeechQualityTask, pcm: ChatReplyPcm?) {
        val samples = pcm?.takeIf { it.size <= SpeechQualityPolicy.MAX_CLIP_FRAMES }?.qualitySamples()
        val prepared = task.copy(expected = if (task.expected == "manual")
            SpeechQualityReading.reading(task.nativeText, strict = false) else task.expected,
            clipped = samples?.let { SpeechQualityWave.inspect(it, pitch = false).clipped > 0 } == true)
        enqueue(prepared, samples)
    }

    fun finishCapture(captureId: String, valid: Boolean) = update { state ->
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
        prune(state)
    }

    fun discardUnfinishedCaptures() = update { state ->
        val removed = state.tasks.filter { !it.confirmed }.toSet()
        state.tasks.removeAll(removed); state.cancelled += removed.size
        prune(state)
    }

    private fun rollbackClipped(state: SpeechQualityState, task: SpeechQualityTask) {
        if (!task.clipped || task.appliedRule == null) return
        rollbackUserTuning(state, task, immediate = true)
        val index = state.rules.indexOfFirst { it.id == task.appliedRule && it.origin == "auto" && it.active }
        if (index >= 0) {
            state.rules[index] = state.rules[index].copy(active = false)
            state.rollbacks++
            event(state, "rollback", task.source, "再生済みの音声に飽和を確認したため補正を戻しました。")
        }
    }

    fun <T> update(block: (SpeechQualityState) -> T): T = locked {
        val state = readLocked()
        val result = block(state)
        val output = stateFile.startWrite()
        try {
            val bytes = gson.toJson(state).toByteArray()
            check(bytes.size <= SpeechQualityPolicy.MAX_STATE_BYTES)
            output.write(bytes)
            stateFile.finishWrite(output)
        } catch (failure: Throwable) {
            stateFile.failWrite(output); throw failure
        }
        result
    }

    fun event(state: SpeechQualityState, action: String, source: String, detail: String) {
        state.events.add(0, SpeechQualityEvent(System.currentTimeMillis(), action, source.take(96), detail.take(240)))
        while (state.events.size > 64) state.events.removeAt(state.events.lastIndex)
    }

    fun adoptFingerprint(fingerprint: String): SpeechQualityState = update { state ->
        if (state.fingerprint != fingerprint) {
            val previous = state.fingerprint
            state.fingerprint = fingerprint; state.seen.clear(); state.cursor = 0
            state.tasks.removeAll { it.userRuleId != null }
            state.userChecks.clear()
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
                    state.rules[index] = rule.copy(fingerprint = fingerprint, tuning = null, tuningFailures = 0)
                    continue
                }
                val source = pieces.single()
                val native = LamiSupertonicJapaneseText.nativeInput(source)
                val aliases = listOf(raw, LamiSupertonicJapaneseText.normalize(raw), source).distinct()
                state.rules[index] = rule.copy(fingerprint = fingerprint, source = source, baselineNative = native,
                    aliases = aliases, nativeAliases = nativeAliases(aliases, native), tuning = null, tuningFailures = 0)
            }
        }
        prune(state)
        state
    }

    fun addUserReading(word: String, kana: String) = update { state ->
        require(word.length in 1..24 && word.none { it in "`<>/\\" })
        require(kana.length in 1..64 && kana.all { it in 'ぁ'..'ゖ' || it in 'ァ'..'ヶ' || it == 'ー' })
        check(state.fingerprint.isNotBlank())
        val pieces = LamiSupertonicJapaneseText.split(word).filter { it.isNotBlank() && !ChatReplyPacing.isComma(it) }
        require(pieces.size == 1)
        val source = pieces.single(); val native = LamiSupertonicJapaneseText.nativeInput(source)
        val aliases = listOf(word, LamiSupertonicJapaneseText.normalize(word), source).distinct()
        val previous = state.rules.filter { it.origin == "user" && it.active && it.aliases.firstOrNull() == word }
        for (old in previous) state.rules[state.rules.indexOf(old)] = old.copy(active = false)
        state.userChecks.removeAll { check -> previous.any { it.id == check.ruleId } }
        state.tasks.removeAll { task -> previous.any { it.id == task.userRuleId } }
        check(makeRoomForRule(state)) { "補正は最大128件です。不要な補正を戻してください。" }
        val id = speechQualityHash(state.fingerprint + word + kana + System.nanoTime())
        state.rules += SpeechQualityRule(id, state.fingerprint, source, native, SpeechQualityProfile(kana, 7),
            "user", System.currentTimeMillis(), aliases, nativeAliases(aliases, native))
        event(state, "user", word, "指定した読みを保存しました。")
        id
    }

    fun requestUserAudit(force: Boolean = false, requestId: String = java.util.UUID.randomUUID().toString()) = update {
        it.userAuditRequested = true; it.forceUserAudit = force; it.userAuditRequestId = requestId
    }

    fun shouldResumeUserAudit(): Boolean = read().let { state -> state.enabled && state.userAuditRequested &&
        (state.userAuditRequestId != state.lastUserAuditRequest || state.userChecks.any { it.pending } ||
            state.rules.any { rule -> rule.active && rule.origin == "user" && rule.fingerprint == state.fingerprint &&
                state.userChecks.none { it.ruleId == rule.id } }) }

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
        if (status == "verified" || status == "improved") require(progress != null &&
            completeUserProof(state.userChecks[index], progress, if (status == "improved") tuning else null)) {
            "すべての条件で繰り返し確認した検査記録が必要です。"
        }
        if (status == "improved") {
            state.rules[ruleIndex] = rule.copy(tuning = tuning, tuningFailures = 0)
            state.improved++
        }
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
        val index = state.rules.indexOfFirst { it.id == task.appliedRule && it.origin == "user" && it.active && it.tuning != null }
        if (index < 0) return
        val rule = state.rules[index]; val profile = rule.tuning ?: return
        if (task.steps != profile.steps || !task.nativeText.contains(profile.nativeText) ||
            (task.speechSpeed ?: 1f) != profile.actualSpeed || (task.voiceSeed ?: 42) != profile.actualSeed) return
        val failures = rule.tuningFailures + 1
        state.rules[index] = rule.copy(tuning = if (immediate || failures >= 2) null else profile, tuningFailures = failures)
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

    fun enqueue(incoming: SpeechQualityTask, samples: FloatArray? = null): Boolean = update { state ->
        val task = if (incoming.fingerprint.isBlank()) incoming.copy(fingerprint = state.fingerprint,
            evidenceFingerprint = state.fingerprint.takeIf(String::isNotBlank)) else incoming
        if (!state.enabled || state.tasks.any { it.id == task.id }) return@update false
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
        prune(state)
        true
    }

    /** Expiring/evicting PCM never discards its pending text or marks it inspected. */
    fun prune(state: SpeechQualityState, now: Long = System.currentTimeMillis()) {
        while (state.seen.size > 512) state.seen.remove(state.seen.minBy { it.value }.key)
        val retained = state.tasks.mapNotNull { it.pcm }.toSet()
        for (name in retained) {
            val file = audioDirectory.resolve(name)
            if (!file.exists() && File(file.path + ".bak").exists()) runCatching { AtomicFile(file).openRead().close() }
        }
        audioDirectory.listFiles().orEmpty().filter {
            it.name.endsWith(".pcm.new") || it.name.endsWith(".pcm.bak") || it.extension == "pcm" && it.name !in retained
        }.forEach(File::delete)
        var bytes = audioDirectory.listFiles().orEmpty().sumOf(File::length)
        for (index in state.tasks.indices) {
            val task = state.tasks[index]
            if (task.pcm == null || task.leaseUntil > now) continue
            val file = audioDirectory.resolve(task.pcm)
            val expired = now - task.createdAt > SpeechQualityPolicy.RETENTION_MS
            if (!expired && bytes <= SpeechQualityPolicy.MAX_AUDIO_BYTES && file.isFile) continue
            bytes -= file.length(); file.delete()
            state.tasks[index] = task.copy(pcm = null, audioUnavailable = if (expired) "expired" else "storage",
                captureId = task.captureId ?: "legacy:${task.id}")
            if (task.confirmed && task.audioUnavailable == null) state.audioUnavailable++
        }
    }

    fun claim(owner: String, now: Long = System.currentTimeMillis(), dailyLimit: Int = Int.MAX_VALUE): SpeechQualityTask? = update { state ->
        if (!state.enabled) return@update null
        val day = java.time.LocalDate.now().toEpochDay()
        if (state.dailyDay != day) { state.dailyDay = day; state.dailyCount = 0 }
        if (state.dailyCount >= dailyLimit) return@update null
        prune(state, now)
        fun eligible(task: SpeechQualityTask) = task.confirmed && task.fingerprint == state.fingerprint && task.leaseUntil <= now
        val userIndex = state.tasks.indexOfFirst { it.userRuleId != null && eligible(it) }
        val index = if (userIndex >= 0) userIndex else state.tasks.indexOfFirst(::eligible)
        if (index < 0) return@update null
        state.tasks[index].copy(owner = owner, leaseUntil = now + 120_000).also {
            state.tasks[index] = it
            val checkIndex = state.userChecks.indexOfFirst { check -> check.ruleId == it.userRuleId && check.signature == it.userCheckSignature }
            if (checkIndex >= 0) state.userChecks[checkIndex] = state.userChecks[checkIndex].copy(status = "checking")
            if (dailyLimit < Int.MAX_VALUE) state.dailyCount++
        }
    }

    fun finish(task: SpeechQualityTask, result: String, transcript: String, rule: SpeechQualityRule? = null) = update { state ->
        val current = state.tasks.firstOrNull { it.id == task.id && it.owner == task.owner } ?: return@update
        if (!state.enabled || state.fingerprint != task.fingerprint) return@update
        if (result == "retry") {
            state.tasks.remove(current)
            state.tasks += current.copy(candidate = current.candidate + 1, owner = "", leaseUntil = 0)
            return@update
        }
        state.tasks.remove(current)
        task.pcm?.let { audioDirectory.resolve(it).delete() }
        state.seen[speechQualityHash(task.source)] = System.currentTimeMillis()
        when (result) {
            "verified" -> {
                state.checked++
                if (task.pcm != null) state.originalChecked++ else state.replayChecked++
            }
            "improved" -> {
                if (rule != null && state.rules.none { it.id == rule.id } && makeRoomForRule(state)) {
                    state.rules += rule; state.improved++
                }
            }
            else -> state.deferred++
        }
        if (task.appliedRule != null && result == "mismatch") {
            rollbackUserTuning(state, task, immediate = false)
            val index = state.rules.indexOfFirst { it.id == task.appliedRule && it.origin == "auto" && it.active }
            if (index >= 0) {
                val old = state.rules[index]; val failures = old.failures + 1
                state.rules[index] = old.copy(failures = failures, active = failures < 2)
                if (failures >= 2) { state.rollbacks++; event(state, "rollback", old.source, "再検査で一致しないため、元の設定へ戻しました。") }
            }
        }
        event(state, result, task.source, transcript)
        prune(state)
    }

    fun revoke(id: String) = update { state ->
        val index = state.rules.indexOfFirst { it.id == id && it.active }
        if (index >= 0) {
            state.rules[index] = state.rules[index].copy(active = false)
            state.rollbacks++; event(state, "undo", state.rules[index].source, "補正を元へ戻しました。")
            state.userChecks.removeAll { it.ruleId == id }
            state.tasks.removeAll { it.userRuleId == id }
        }
    }

    fun clearAudio() = update { state ->
        for (index in state.tasks.indices) {
            val task = state.tasks[index]
            if (task.pcm == null) continue
            audioDirectory.resolve(task.pcm).delete()
            state.tasks[index] = task.copy(pcm = null, audioUnavailable = "deleted", captureId = task.captureId ?: "legacy:${task.id}")
            if (task.confirmed && task.audioUnavailable == null) state.audioUnavailable++
        }
        prune(state)
    }

    fun clearPending() = update { state ->
        state.tasks.clear(); state.userChecks.removeAll { it.pending }; state.userAuditRequested = false
        state.lastError = ""; prune(state)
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
