package io.github.ninbyo02.lami.memory

import java.text.Normalizer

/** Explicit user-direct management requests only. No inferred preference or model-created record. */
internal sealed interface IntentMemoryDraft {
    data class Save(val candidate: IntentMemoryCandidate) : IntentMemoryDraft
    data class Forget(val record: IntentMemoryRecord) : IntentMemoryDraft
    data object Rejected : IntentMemoryDraft
}

private val aliasRequest = Regex("「([^「」]{1,100})」を(?:pc|パソコン)の(?:別名|呼び方)として覚えて(?:ください|お願いします)?", RegexOption.IGNORE_CASE)
private val correctionRequest = Regex("音声の「([^「」]{1,100})」を「([^「」]{1,100})」として覚えて(?:ください|お願いします)?")
private val forgetRequest = Regex("「([^「」]{1,100})」の個人記憶を忘れて(?:ください|お願いします)?")

/** Null is not a management request; Rejected is a recognized request that must not reach a model. */
internal fun intentMemoryDraft(raw: String, records: List<IntentMemoryRecord>?, profile: String,
    revision: (IntentMemoryTarget) -> String?): IntentMemoryDraft? {
    if (raw.length !in 1..300 || raw.any(Char::isISOControl)) return null
    val text = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim().trimEnd('。', '!', '！').trim()
    val alias = aliasRequest.matchEntire(text)
    val correction = correctionRequest.matchEntire(text)
    val forget = forgetRequest.matchEntire(text)
    if (alias == null && correction == null && forget == null) return null
    if (records == null || profile != INTENT_MEMORY_LOCAL_PROFILE) return IntentMemoryDraft.Rejected
    if (forget != null) {
        val expression = normalizedIntentExpression(forget.groupValues[1])
        val matched = records.singleOrNull { it.profileId == profile && it.candidate.expression == expression }
        return matched?.let { IntentMemoryDraft.Forget(it) } ?: IntentMemoryDraft.Rejected
    }
    val target = if (alias != null) IntentMemoryTarget.PC_WAKE else {
        val desired = normalizedIntentExpression(checkNotNull(correction).groupValues[2])
        IntentMemoryTarget.entries.singleOrNull { normalizedIntentExpression(it.command) == desired }
            ?: return IntentMemoryDraft.Rejected
    }
    val expression = (alias ?: checkNotNull(correction)).groupValues[1]
    val candidate = revision(target)?.let {
        intentCandidate(if (alias != null) IntentMemoryKind.PC_ALIAS else IntentMemoryKind.VOICE_CORRECTION,
            expression, target, it)
    } ?: return IntentMemoryDraft.Rejected
    if (records.size >= INTENT_MEMORY_MAX || records.any {
            it.profileId == profile && it.candidate.kind == candidate.kind && it.candidate.expression == candidate.expression
        }) return IntentMemoryDraft.Rejected // edit/re-confirm via existing settings, never silently replace
    return IntentMemoryDraft.Save(candidate)
}

/** A bounded ephemeral result, not a durable Personal/Project record, permission or operation plan. */
internal data class PhoneLedObservation(val enabled: Boolean, val revision: String = INTENT_MEMORY_PHONE_REVISION)
internal data class IntentWorkingScope(val chatId: Int, val profile: String = INTENT_MEMORY_LOCAL_PROFILE)

/** One adjacent composer turn, one verified OS result; no copies into Chat/Live/Vector stores. */
internal class IntentWorkingContext(private val clock: () -> Long) {
    internal class Turn internal constructor(val scope: IntentWorkingScope, internal val prior: PhoneLedObservation?, internal val priorAt: Long?)
    private data class Observed(val owner: Turn, val value: PhoneLedObservation, val at: Long)
    private var current: Turn? = null
    private var observed: Observed? = null

    @Synchronized fun begin(scope: IntentWorkingScope?): Turn? {
        val now = clock()
        val previous = observed?.takeIf {
            it.owner === current && it.owner.scope == scope && now >= it.at && now - it.at <= 30_000
        }
        observed = null
        return scope?.takeIf { it.profile == INTENT_MEMORY_LOCAL_PROFILE }?.let { Turn(it, previous?.value, previous?.at) }
            .also { current = it }
    }
    @Synchronized fun isCurrent(turn: Turn): Boolean = current === turn
    @Synchronized fun clear() { current = null; observed = null }
    @Synchronized fun observed(turn: Turn, result: PhoneLedObservation, observedAt: Long = clock()) {
        val now = clock()
        if (current === turn && result.revision == INTENT_MEMORY_PHONE_REVISION &&
            observedAt >= 0 && now >= observedAt && now - observedAt <= 30_000L)
            observed = Observed(turn, result, observedAt)
    }
    @Synchronized fun contextualReview(turn: Turn?, raw: String,
        revision: (IntentMemoryTarget) -> String?): String? {
        // Whole affirmative command only. No arbitrary pronoun resolution or previous assistant text.
        val request = normalizedIntentExpression(raw) ?: return null
        val enabled = when {
            Regex("(?:それ|さっきの)を(?:つけて|点灯して)(?:ください|お願いします)?").matches(request) -> true
            Regex("(?:それ|さっきの)を(?:消して|消灯して)(?:ください|お願いします)?").matches(request) -> false
            else -> return null
        }
        val target = if (enabled) IntentMemoryTarget.PHONE_LED_ON else IntentMemoryTarget.PHONE_LED_OFF
        val now = clock()
        val prior = turn?.takeIf { it === current && it.priorAt?.let { at -> now >= at && now - at <= 30_000L } == true }?.prior
        if (prior == null || revision(target) != prior.revision)
            return "直前の確認済み機器を特定できません。機器名と操作を明示してください。機器操作はしていません。"
        return "直前に端末から状態を確認したスマホのLEDライトのことですか？ 機器操作はしていません。実行する場合は「${target.command}」と改めて指示してください。"
    }
}

/** Exact context syntax can be recognized even without a composer turn (live: no context sharing). */
internal fun unsupportedIntentContext(raw: String): String? =
    IntentWorkingContext { 0L }.contextualReview(null, raw) { null }
