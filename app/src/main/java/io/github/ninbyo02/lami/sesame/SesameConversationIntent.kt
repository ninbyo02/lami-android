package io.github.ninbyo02.lami.sesame

import java.text.Normalizer
import java.util.Locale

internal enum class SesameConversationIntentKind { UNKNOWN, STATUS, LOCK, UNLOCK, OPEN, CLARIFY }

internal data class SesameConversationTarget(
    val name: String,
    val aliases: Set<String> = emptySet(),
    val revision: String = "",
)

internal data class SesameConversationIntent(
    val kind: SesameConversationIntentKind,
    val targetName: String? = null,
    val evidence: String? = null,
    val clarification: String? = null,
    val clarificationRequest: SesameChatRequest? = null,
    val forceConfirmation: Boolean = false,
    val confirmedInConversation: Boolean = false,
) {
    fun toChatEntry(): SesameChatEntry? {
        val request = when (kind) {
            SesameConversationIntentKind.OPEN -> SesameChatRequest.OPEN
            SesameConversationIntentKind.STATUS -> SesameChatRequest.STATUS
            SesameConversationIntentKind.LOCK -> SesameChatRequest.LOCK
            SesameConversationIntentKind.UNLOCK -> SesameChatRequest.UNLOCK
            else -> return null
        }
        return SesameChatEntry(request, targetName, forceConfirmation, confirmedInConversation)
    }
}

internal fun SesameChatRequest.toConversationKind(): SesameConversationIntentKind = when (this) {
    SesameChatRequest.OPEN -> SesameConversationIntentKind.OPEN
    SesameChatRequest.STATUS -> SesameConversationIntentKind.STATUS
    SesameChatRequest.LOCK -> SesameConversationIntentKind.LOCK
    SesameChatRequest.UNLOCK -> SesameConversationIntentKind.UNLOCK
}

internal fun unknownSesameIntent(): SesameConversationIntent =
    SesameConversationIntent(SesameConversationIntentKind.UNKNOWN)

internal fun normalizeSesameToken(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), "")
        .replace("、", "").replace(",", "")
        .trimEnd('。', '！', '!', '？', '?')

internal fun sesameContainsSensitiveText(text: String): Boolean {
    val value = normalizeSesameToken(text)
    return Regex("api.?key|apiキー|シークレット|secret|パスワード|password|トークン|token|uuid|qrコード|秘密鍵")
        .containsMatchIn(value) ||
        Regex("[0-9a-f]{24,}").containsMatchIn(value) ||
        Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
            .containsMatchIn(value)
}

/**
 * A shared, conservative veto before both the local grammar and model validation.
 * It operates on the complete current utterance, not on a model-selected substring.
 */
internal fun safeSesameUtterance(text: String): String? {
    if (text.isBlank() || text.length > 240 ||
        text.any { it.code < 32 || it.code == 96 || it in "「」『』\"'“”‘’〈〉《》【】[]{}()" } ||
        sesameContainsSensitiveText(text)
    ) return null
    val value = normalizeSesameToken(text)
    if (value.any { it in "。!?！？;；" }) return null
    if (Regex(
            "明日|明後日|今夜|来週|来月|毎朝|毎晩|毎日|後で|あとで|後ほど|の後|後に|予約|" +
                "たら|なら|れば|場合|とき|時に|いつか|そのうち|[0-9]+(?:時|分後|秒後|時間後)"
        ).containsMatchIn(value)
    ) return null
    if (Regex(
            "方法|やり方|手順|説明|例文|翻訳|英訳|和訳|意味|という|と言|って言|と聞|って聞|" +
                "と頼|って頼|と伝|って伝|と思|って思|べき|相談|か迷|か悩|必要か|ほうがいい|方がいい|" +
                "どうすれば|どうなる|かどうか"
        ).containsMatchIn(value)
    ) return null
    if (Regex(
            "キャンセル|取消|取り消|とりけし|中止|ストップ|やめ|止めて|不要|しない|しなく|" +
                "ないで|なくていい|なくてもいい|ほしくない|" +
                "(?:開け|あけ|閉め|締め|かけ|掛け)(?:ない|なく|ず)"
        ).containsMatchIn(value)
    ) return null
    if (Regex("それから|ついでに|同時に|してから|してその後|開け閉め|施錠と解錠|解錠と施錠")
            .containsMatchIn(value)
    ) return null
    val commandText = stripSesameDiscoursePrefixes(value)
    if (Regex("ロックを解除|解錠|開錠|施錠|開け|あけ|閉め|締め|かけ|掛け|ロック")
            .findAll(commandText).count() > 1
    ) return null
    return value
}

private val sesamePrefixes = listOf(
    "出かけるから", "出かけるので", "外出するから", "外出するので",
    "寝るから", "寝るので", "帰ってきたから", "帰ってきたので",
    "お願いします", "お願い", "すみません", "すみませんが", "ちょっと",
    "ラミィ", "ラミー", "らみぃ", "lami", "ねえ", "ねぇ",
    "今すぐ", "今", "もう", "念のため", "さっきの", "先ほどの",
).sortedByDescending { it.length }

internal fun stripSesameDiscoursePrefixes(text: String): String {
    var rest = text
    repeat(4) {
        val prefix = sesamePrefixes.firstOrNull { rest.startsWith(it) } ?: return rest
        rest = rest.removePrefix(prefix)
    }
    return rest
}

internal fun registeredSesameName(value: String?, target: SesameConversationTarget?): String? {
    if (value.isNullOrBlank() || target == null || target.name.isBlank()) return null
    val normalized = normalizeSesameToken(value)
    return if ((target.aliases + target.name).any { normalizeSesameToken(it) == normalized }) target.name else null
}

internal fun SesameConversationTarget.frozen(): SesameConversationTarget = copy(aliases = aliases.toSet())

private data class SesameTargetPrefix(val surface: String, val name: String?)

private fun targetPrefixes(target: SesameConversationTarget?): List<SesameTargetPrefix> {
    val result = mutableListOf<SesameTargetPrefix>()
    val named = if (target == null) setOf("玄関") else target.aliases + target.name
    named.filter { it.isNotBlank() }.forEach { label ->
        val normalized = normalizeSesameToken(label)
        result += SesameTargetPrefix(normalized, target?.name ?: label)
        if (!normalized.endsWith("鍵") && !normalized.endsWith("かぎ") && !normalized.endsWith("カギ")) {
            result += SesameTargetPrefix(normalized + "の鍵", target?.name ?: label)
            result += SesameTargetPrefix(normalized + "のかぎ", target?.name ?: label)
            result += SesameTargetPrefix(normalized + "のカギ", target?.name ?: label)
            result += SesameTargetPrefix(normalized + "のセサミ", target?.name ?: label)
        }
    }
    listOf("鍵", "かぎ", "カギ", "セサミ", "sesame").forEach {
        result += SesameTargetPrefix(it, target?.name)
    }
    return result.distinctBy { it.surface }.sortedByDescending { it.surface.length }
}

private val sesameRequestEnding =
    "(?:て(?:ね|よ|ください|下さい|お願い(?:します)?|おくれ|" +
        "くれ(?:る(?:かな|か)?|ますか|ませんか|ない(?:かな|か)?|ないでしょうか)|" +
        "もら(?:える(?:かな|か)?|えますか|えませんか|えない(?:かな|か)?|" +
        "って(?:も)?いい(?:かな|ですか|でしょうか)?)|" +
        "いただけ(?:ますか|ませんか)|いただいて(?:も)?いい(?:ですか|でしょうか)?|" +
        "ほしい(?:です)?|おいて(?:ね|よ|ください|下さい|もらえる|くれる)?|" +
        "おいてもらって(?:も)?いい(?:ですか|かな)?)?|" +
        "といて(?:ね|よ|ください)?|ちゃって(?:ね|よ|ください)?)"

private val sesameLockRequest = Regex(
    "^(?:(?:施錠し|ロックし|閉め|締め|かけ|掛け)" + sesameRequestEnding +
        "|(?:施錠|ロック)(?:を)?お願い(?:します|できる|できますか)?)$"
)
private val sesameUnlockRequest = Regex(
    "^(?:(?:解錠し|開錠し|開け|あけ|ロックを解除し)" + sesameRequestEnding +
        "|(?:解錠|開錠)(?:を)?お願い(?:します|できる|できますか)?)$"
)

internal fun sesameExplicitActionPhrase(value: String): SesameChatRequest? = when {
    sesameLockRequest.matches(value) -> SesameChatRequest.LOCK
    sesameUnlockRequest.matches(value) -> SesameChatRequest.UNLOCK
    else -> null
}

private fun stripTargetParticles(value: String): String =
    value.replace(Regex("^(?:を|は|が|の|って)?(?:ちゃんと|今すぐ|今|もう|きちんと|念のため)?"), "")

private fun statusPhrase(value: String): Boolean {
    val property = Regex(
        "^(?:状態|施錠状態|電池|電池残量|バッテリー|バッテリー残量)" +
            "(?:は|どう|どうなってる|を(?:確認して|確認して(?:ください|下さい)|教えて|教えて(?:ください|下さい)|見て|見て(?:ください|下さい)))?$"
    )
    val state = Regex(
        "^(?:閉まって(?:る|いる|ます|います)|かかって(?:る|いる|ます|います)|" +
            "掛かって(?:る|いる|ます|います)|施錠されて(?:る|いる|ます|います)|" +
            "開いて(?:る|いる|ます|います)|解錠されて(?:る|いる|ます|います)|" +
            "閉まった|かかった|掛かった|閉めた|施錠した|開けた|解錠した)" +
            "(?:か|かな|っけ|か確認して|か確認して(?:ください|下さい))?$"
    )
    return property.matches(value) || state.matches(value) ||
        Regex("^(?:かかってない|閉まってない|開いてない)(?:かな|か)?$").matches(value)
}

internal fun sesameClarification(
    targetName: String?,
    proposed: SesameChatRequest? = null,
    evidence: String? = null,
    forceConfirmation: Boolean = false,
): SesameConversationIntent {
    val label = targetName?.let { "「" + it + "」" } ?: "登録した鍵"
    val question = when (proposed) {
        SesameChatRequest.LOCK -> label + "を施錠しますか？"
        SesameChatRequest.UNLOCK -> label + "を解錠しますか？"
        SesameChatRequest.STATUS -> label + "の状態を確認しますか？"
        SesameChatRequest.OPEN -> label + "の操作画面を開きますか？"
        null -> label + "は、施錠・解錠・状態確認のどれですか？"
    }
    return SesameConversationIntent(
        SesameConversationIntentKind.CLARIFY, targetName, evidence, question, proposed, forceConfirmation
    )
}

/** Only the caller's current user utterance belongs here; never history or assistant text. */
internal fun sesameConversationIntent(
    latestUserText: String,
    target: SesameConversationTarget? = null,
): SesameConversationIntent {
    val safe = safeSesameUtterance(latestUserText) ?: return unknownSesameIntent()
    val text = stripSesameDiscoursePrefixes(safe)
    if (text in setOf("セサミ", "sesame", "セサミ設定", "sesame設定", "セサミの設定", "sesameの設定")) {
        return SesameConversationIntent(SesameConversationIntentKind.OPEN, evidence = latestUserText)
    }
    for (prefix in targetPrefixes(target)) {
        if (!text.startsWith(prefix.surface)) continue
        val afterTarget = text.removePrefix(prefix.surface)
        val rest = stripTargetParticles(afterTarget)
        if (Regex("^(?:設定|画面|操作画面)(?:を)?(?:開いて(?:ください)?|見せて(?:ください)?)$")
                .matches(rest)
        ) return SesameConversationIntent(SesameConversationIntentKind.OPEN, prefix.name, latestUserText)
        val action = sesameExplicitActionPhrase(rest)
        if (action != null) {
            return SesameConversationIntent(action.toConversationKind(), prefix.name, latestUserText)
        }
        if (statusPhrase(rest)) {
            return SesameConversationIntent(SesameConversationIntentKind.STATUS, prefix.name, latestUserText)
        }
        if (rest in setOf("お願い", "お願いします", "お願いできる", "お願いできますか", "頼む", "頼みます")) {
            return sesameClarification(prefix.name, evidence = latestUserText)
        }
        val proposed = when (rest) {
            "閉める", "閉めたい", "施錠する", "施錠したい", "かける", "かけたい" -> SesameChatRequest.LOCK
            "開ける", "開けたい", "解錠する", "解錠したい" -> SesameChatRequest.UNLOCK
            else -> null
        }
        if (proposed != null) return sesameClarification(prefix.name, proposed, latestUserText)
    }
    // A named but unregistered door must not fall through to the one registered device.
    val namedSurface = Regex("^(.+?)(?:の鍵|のセサミ)(?:を|は|が)?")
        .find(text)?.groupValues?.get(1)
    val namedTargetKnown = namedSurface != null && targetPrefixes(target).any {
        it.name != null && it.surface in setOf(namedSurface, namedSurface + "の鍵", namedSurface + "のセサミ")
    }
    // In "開けて、玄関の鍵を", the leading verb is not part of an unregistered name.
    // Leave only an explicit action followed by an exact known target to model clarification.
    val hasPostposedKnownTarget = targetPrefixes(target).any { prefix ->
        listOf(prefix.surface + "を", prefix.surface).any { suffix ->
            text.endsWith(suffix) && sesameExplicitActionPhrase(text.removeSuffix(suffix)) != null
        }
    }
    if (target != null && namedSurface != null && !namedTargetKnown && !hasPostposedKnownTarget &&
        Regex("開け|閉め|施錠|解錠|かけ|状態|お願い").containsMatchIn(text)
    ) {
        return SesameConversationIntent(
            SesameConversationIntentKind.CLARIFY,
            evidence = latestUserText,
            clarification = "登録されているのは「" + target.name + "」です。操作したい鍵の登録名を教えてください。",
        )
    }
    return unknownSesameIntent()
}

/** A target cue is lexical evidence only. It never grants permission to operate a lock. */
internal fun sesameHasTargetCue(text: String, target: SesameConversationTarget?): Boolean {
    val value = normalizeSesameToken(text)
    if (Regex("鍵盤|キーボード|暗号鍵|公開鍵|秘密鍵").containsMatchIn(value)) return false
    return targetPrefixes(target).any { value.contains(it.surface) }
}

/** An explicit action evidence span, used only to ask a new confirmation after model fallback. */
internal fun sesameModelEvidenceAction(
    text: String,
    evidence: String,
    target: SesameConversationTarget?,
): SesameChatRequest? {
    if (evidence.isBlank() || evidence.length > 240 || !text.contains(evidence)) return null
    val direct = sesameConversationIntent(evidence, target)
    if (direct.kind == SesameConversationIntentKind.LOCK) return SesameChatRequest.LOCK
    if (direct.kind == SesameConversationIntentKind.UNLOCK) return SesameChatRequest.UNLOCK
    return sesameExplicitActionPhrase(stripSesameDiscoursePrefixes(normalizeSesameToken(evidence)))
}

/**
 * Model evidence may omit the target, but everything outside the evidence must still be a
 * recognized target and discourse marker. Unknown semantic material fails closed.
 */
internal fun sesameModelEvidenceFitsUtterance(
    text: String,
    evidence: String,
    target: SesameConversationTarget?,
    targetName: String?,
): Boolean {
    val safe = safeSesameUtterance(text) ?: return false
    val span = normalizeSesameToken(evidence)
    if (span.isBlank()) return false
    val start = safe.indexOf(span)
    if (start < 0 || safe.indexOf(span, start + span.length) >= 0) return false
    var outside = safe.removeRange(start, start + span.length)
    outside = stripSesameDiscoursePrefixes(outside)
    outside = outside.removeSuffix("お願いします").removeSuffix("お願い")
    if (outside.isBlank()) {
        val entry = sesameConversationIntent(evidence, target).toChatEntry() ?: return false
        return entry.targetName == targetName
    }
    return targetPrefixes(target).any { prefix ->
        prefix.name == targetName &&
            outside in setOf(prefix.surface, prefix.surface + "を", prefix.surface + "は", prefix.surface + "の")
    }
}
