package io.github.ninbyo02.lami.memory

import java.text.Normalizer
import java.util.UUID

/** The first Personal Memory subtype. No tool arguments, credentials, raw audio or permission. */
internal enum class IntentMemoryKind { PC_ALIAS, VOICE_CORRECTION }
internal enum class IntentMemoryTarget(val command: String, val targetId: String) {
    PC_WAKE("PCを起動して", "registered-pc"),
    PHONE_LED_ON("スマホのLEDライトを点灯して", "this-device"),
    PHONE_LED_OFF("スマホのLEDライトを消灯して", "this-device"),
}

internal const val INTENT_MEMORY_LOCAL_PROFILE = "local"
internal const val INTENT_MEMORY_PHONE_REVISION = "android-torch/v1"
internal const val INTENT_MEMORY_MAX = 64
internal const val INTENT_MEMORY_TTL_MS = 90L * 24 * 60 * 60 * 1000

/** Working candidate. Only explicit user confirmation in settings or the composer dialog may produce an approved record. */
internal data class IntentMemoryCandidate(
    val kind: IntentMemoryKind,
    val expression: String,
    val target: IntentMemoryTarget,
    val targetRevision: String,
)

internal data class IntentMemoryRecord(
    val id: String,
    val profileId: String,
    val candidate: IntentMemoryCandidate,
    val createdAt: Long,
    val expiresAt: Long,
    val version: Int = 1,
) {
    // Independent memory state axes. This slice only persists manually approved Personal
    // Growing Knowledge; no automatic promotion to Crystallized Knowledge or policy.
    val domain = "PERSONAL"
    val layer = "GROWING"
    val approvalState = "APPROVED"
    val lifecycleState = "ACTIVE"
    val qualityState = "OBSERVED"
    val source = "USER_DIRECT"
    val evidence = "USER_CONFIRMATION"
    val sensitivity = "PERSONAL"
}

internal fun normalizedIntentExpression(raw: String): String? {
    if (raw.length !in 1..100 || raw.any(Char::isISOControl)) return null
    return Normalizer.normalize(raw, Normalizer.Form.NFKC).trim()
        .trimEnd('。', '!', '！').replace(Regex("\\s+"), "").lowercase()
        .takeIf { it.length in 2..80 }
}

private val aliasPattern = Regex("[\\p{L}\\p{N}ー]{2,24}")
private val reservedAlias = setOf("pc", "パソコン", "スマホ", "携帯", "端末", "テレビ", "照明", "電気",
    "ライト", "セサミ", "sesame", "玄関", "鍵", "ラミ", "lami", "それ", "これ", "あれ")
private val forbiddenText = listOf("ない", "なく", "禁止", "するな", "ではなく", "だったら", "たら", "なら",
    "場合", "明日", "後で", "あとで", "予約", "方法", "教えて", "とは", "と言", "って言", "引用",
    "そして", "それから", "と一緒", "と同時", "もお願い", "パスワード", "暗証", "秘密", "token", "apikey")
private val operationEnding = Regex("(?:を)?(?:起動して|起こして|立ち上げて|電源を入れて)(?:ください|下さい|お願いします|お願い)?")

internal fun validateIntentCandidate(candidate: IntentMemoryCandidate): Boolean {
    val text = normalizedIntentExpression(candidate.expression) ?: return false
    if (candidate.expression != text || candidate.targetRevision.isBlank() ||
        candidate.targetRevision.length > 128 || forbiddenText.any(text::contains)) return false
    return when (candidate.kind) {
        IntentMemoryKind.PC_ALIAS -> candidate.target == IntentMemoryTarget.PC_WAKE &&
            aliasPattern.matches(text) && text.any(Char::isLetter) && text !in reservedAlias &&
            reservedAlias.none { it != "pc" && text.contains(it) }
        IntentMemoryKind.VOICE_CORRECTION -> text.length <= 60 &&
            text.all { it.isLetterOrDigit() || it == 'ー' } &&
            text != normalizedIntentExpression(candidate.target.command) &&
            listOf("セサミ", "sesame", "玄関", "鍵", "テレビ", "照明", "パスワード").none(text::contains) &&
            (if (candidate.target == IntentMemoryTarget.PC_WAKE) listOf("スマホ", "携帯", "ライト", "懐中電灯").none(text::contains)
            else listOf("パソコン", "pc").none(text::contains)) &&
            // Only a complete, affirmative request with an explicit command ending.
            // Recognition mistakes may affect spelling, not action/negation.
            (if (candidate.target == IntentMemoryTarget.PC_WAKE)
                Regex(".{2,40}(?:起動して|起こして|立ち上げて|電源を入れて)(?:ください|お願いします)?").matches(text)
            else if (candidate.target == IntentMemoryTarget.PHONE_LED_ON) Regex(".{2,40}(?:点灯して|つけて)(?:ください|お願いします)?").matches(text)
            else Regex(".{2,40}(?:消灯して|消して)(?:ください|お願いします)?").matches(text))
    }
}

internal fun intentCandidate(kind: IntentMemoryKind, expression: String, target: IntentMemoryTarget,
    revision: String): IntentMemoryCandidate? =
    normalizedIntentExpression(expression)?.let { IntentMemoryCandidate(kind, it, target, revision) }
        ?.takeIf(::validateIntentCandidate)

internal sealed interface IntentMemoryReview {
    data class Suggest(val record: IntentMemoryRecord) : IntentMemoryReview
    data object AmbiguousOrStale : IntentMemoryReview
}

/** Exact bounded matching, never a canonical tool call. Voice corrections are never used for typing. */
internal fun reviewIntentMemory(
    records: List<IntentMemoryRecord>, raw: String, voice: Boolean, profile: String,
    now: Long, currentRevision: (IntentMemoryTarget) -> String?,
): IntentMemoryReview? {
    val text = normalizedIntentExpression(raw) ?: return null
    if (forbiddenText.any(text::contains)) return null
    val matched = records.filter { record ->
        record.profileId == profile && when (record.candidate.kind) {
            IntentMemoryKind.PC_ALIAS -> text.startsWith(record.candidate.expression) &&
                operationEnding.matches(text.removePrefix(record.candidate.expression))
            IntentMemoryKind.VOICE_CORRECTION -> voice && text == record.candidate.expression
        }
    }
    if (matched.isEmpty()) return null
    val record = matched.singleOrNull() ?: return IntentMemoryReview.AmbiguousOrStale
    if (!validateIntentCandidate(record.candidate) || record.version != 1 ||
        now < record.createdAt || now >= record.expiresAt ||
        currentRevision(record.candidate.target) != record.candidate.targetRevision
    ) return IntentMemoryReview.AmbiguousOrStale
    return IntentMemoryReview.Suggest(record)
}

internal fun newApprovedIntentMemory(candidate: IntentMemoryCandidate, profile: String, now: Long): IntentMemoryRecord? {
    if (profile != INTENT_MEMORY_LOCAL_PROFILE || !validateIntentCandidate(candidate) ||
        now <= 0 || now > Long.MAX_VALUE - INTENT_MEMORY_TTL_MS) return null
    return IntentMemoryRecord(UUID.randomUUID().toString(), profile, candidate, now, now + INTENT_MEMORY_TTL_MS)
}

internal fun IntentMemoryReview.reply(): String = when (this) {
    is IntentMemoryReview.Suggest -> "登録した表現から「${record.candidate.target.command}」の意味と考えました。機器操作はしていません。実行する場合はその指示を改めて入力してください。"
    IntentMemoryReview.AmbiguousOrStale -> "登録した表現の対象が曖昧、変更済み、または期限切れです。記憶設定を確認してください。機器操作はしていません。"
}
