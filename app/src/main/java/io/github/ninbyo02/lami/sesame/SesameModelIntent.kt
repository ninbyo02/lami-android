package io.github.ninbyo02.lami.sesame

internal data class SesameModelIntentCandidate(
    val intent: SesameConversationIntentKind,
    val targetName: String? = null,
    val evidence: String? = null,
)

internal const val SESAME_CONVERSATION_INTENT_SCHEMA: String = """
{"type":"object","additionalProperties":false,"required":["intent","target_name","evidence"],"properties":{"intent":{"type":"string","enum":["UNKNOWN","STATUS","LOCK","UNLOCK","OPEN","CLARIFY"]},"target_name":{"type":["string","null"],"maxLength":80},"evidence":{"type":["string","null"],"maxLength":240}}}
"""

/** Never send a routine command, prior history, secret-looking text, or vetoed text to a model. */
internal fun shouldClassifySesameIntent(
    latestUserText: String,
    target: SesameConversationTarget?,
): Boolean {
    val safe = safeSesameUtterance(latestUserText) ?: return false
    if (!safeSesameModelTarget(target) || !sesameHasTargetCue(safe, target)) return false
    if (Regex("電気|照明|エアコン|テレビ|音楽|カーテン|窓|車|鍵盤|キーボード")
            .containsMatchIn(safe)
    ) return false
    if (sesameConversationIntent(latestUserText, target).kind != SesameConversationIntentKind.UNKNOWN) return false
    return Regex("開け|あけ|閉め|締め|施錠|解錠|かけ|状態|電池|バッテリー|お願い|頼む|設定")
        .containsMatchIn(safe)
}

private fun safeSesameModelTarget(target: SesameConversationTarget?): Boolean =
    target == null || (target.name.length in 1..80 &&
        !sesameContainsSensitiveText(target.name) &&
        target.aliases.all { it.length in 1..80 && !sesameContainsSensitiveText(it) })

/** Only the latest utterance and public display names are serialized; never a device id or key. */
internal fun sesameModelIntentPrompt(
    latestUserText: String,
    target: SesameConversationTarget?,
): String {
    val safe = safeSesameUtterance(latestUserText) != null && safeSesameModelTarget(target)
    val input = if (safe) latestUserText else ""
    val name = if (safe) target?.name else null
    val aliases = if (safe) target?.aliases.orEmpty().sorted() else emptyList()
    return """
あなたは鍵の操作候補だけを分類します。操作は実行しません。
次の JSON にある latest_user_text だけを読み、履歴や想像で対象・操作・許可を補わないでください。
引用、否定、説明、仮定、未来、予約、複数操作は UNKNOWN。意図が不明なら CLARIFY。
施錠は LOCK、解錠は UNLOCK、状態・電池確認は STATUS、設定画面は OPEN。
LOCK/UNLOCK には現在の明示的な依頼が必要です。「出かけるからお願い」から施錠を推測してはいけません。
target_name は登録名か明示された alias のみ。違う鍵を登録済みの鍵に読み替えないでください。
evidence は latest_user_text 内の依頼をそのまま抜き出してください。証拠が無ければ UNKNOWN。
確信度や説明、マークダウンは出力せず、次の schema に合う JSON オブジェクトだけを返してください。
""".trimIndent() + "\n" + SESAME_CONVERSATION_INTENT_SCHEMA.trim() +
        "\nINPUT={\"latest_user_text\":" + sesameJsonString(input) +
        ",\"registered_name\":" + sesameNullableJsonString(name) +
        ",\"aliases\":[" + aliases.joinToString(",") { sesameJsonString(it) } + "]}"
}

/** Strict flat JSON: duplicate/extra fields, prose, markdown, numbers, and nested values fail. */
internal fun decodeSesameModelIntent(raw: String): SesameModelIntentCandidate? {
    if (raw.length > 4096) return null
    return try {
        val values = SesameCandidateJsonReader(raw).read()
        if (values.keys != setOf("intent", "target_name", "evidence")) return null
        val intent = values["intent"]?.let { SesameConversationIntentKind.valueOf(it) } ?: return null
        val target = values["target_name"]
        val evidence = values["evidence"]
        if (target != null && (target.isBlank() || target.length > 80)) return null
        if (evidence != null && (evidence.isBlank() || evidence.length > 240)) return null
        SesameModelIntentCandidate(intent, target, evidence)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/**
 * Model output has no execution authority. A valid mutating candidate becomes an app-written
 * question and only a new user answer can settle it. Confidence is intentionally absent.
 */
internal fun validateSesameModelIntent(
    latestUserText: String,
    target: SesameConversationTarget?,
    candidate: SesameModelIntentCandidate,
): SesameConversationIntent {
    if (safeSesameUtterance(latestUserText) == null || !safeSesameModelTarget(target)) return unknownSesameIntent()
    if (candidate.intent == SesameConversationIntentKind.UNKNOWN) return unknownSesameIntent()
    val direct = sesameConversationIntent(latestUserText, target)
    val evidence = candidate.evidence
    if (candidate.intent == SesameConversationIntentKind.CLARIFY) {
        if (candidate.targetName != null && registeredSesameName(candidate.targetName, target) == null) {
            return unknownSesameIntent()
        }
        if (direct.kind == SesameConversationIntentKind.CLARIFY) return direct
        // An unrecognized sentence cannot gain a model-invented action or target.
        if (target != null && registeredSesameName(candidate.targetName, target) == target.name &&
            evidence != null && latestUserText.contains(evidence) &&
            sesameConversationIntent(evidence, target).targetName == target.name &&
            sesameModelEvidenceFitsUtterance(latestUserText, evidence, target, target.name)
        ) return sesameClarification(target.name, evidence = evidence, forceConfirmation = true)
        return unknownSesameIntent()
    }
    if (evidence.isNullOrBlank() || !latestUserText.contains(evidence)) return unknownSesameIntent()
    val canonical = registeredSesameName(candidate.targetName, target)
    if (candidate.intent == SesameConversationIntentKind.LOCK || candidate.intent == SesameConversationIntentKind.UNLOCK) {
        if (target == null || canonical != target.name) return unknownSesameIntent()
        val action = sesameModelEvidenceAction(latestUserText, evidence, target) ?: return unknownSesameIntent()
        if (action.toConversationKind() != candidate.intent ||
            !sesameModelEvidenceFitsUtterance(latestUserText, evidence, target, canonical)
        ) return unknownSesameIntent()
        if (direct.kind != SesameConversationIntentKind.UNKNOWN &&
            (direct.kind != candidate.intent || direct.targetName != canonical)
        ) return unknownSesameIntent()
        return sesameClarification(canonical, action, evidence, forceConfirmation = true)
    }
    // Read-only candidates still need a locally verifiable, current user request.
    if (candidate.intent != direct.kind) return unknownSesameIntent()
    if (target != null && direct.targetName != null && canonical != direct.targetName) return unknownSesameIntent()
    if (candidate.targetName != null && canonical == null) return unknownSesameIntent()
    val evidenceIntent = sesameConversationIntent(evidence, target)
    if (evidenceIntent.kind != candidate.intent ||
        !sesameModelEvidenceFitsUtterance(latestUserText, evidence, target, direct.targetName)
    ) return unknownSesameIntent()
    return direct.copy(confirmedInConversation = false)
}

private fun sesameNullableJsonString(value: String?): String = value?.let(::sesameJsonString) ?: "null"

private fun sesameJsonString(value: String): String = buildString {
    append('"')
    value.forEach { character ->
        when (character) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (character.code < 32) {
                append("\\u").append(character.code.toString(16).padStart(4, '0'))
            } else append(character)
        }
    }
    append('"')
}

private class SesameCandidateJsonReader(private val raw: String) {
    private var index = 0

    fun read(): Map<String, String?> {
        val result = linkedMapOf<String, String?>()
        whitespace()
        expect('{')
        whitespace()
        if (take('}')) {
            whitespace()
            require(index == raw.length)
            return result
        }
        while (true) {
            whitespace()
            val key = string()
            require(key in setOf("intent", "target_name", "evidence") && !result.containsKey(key))
            whitespace()
            expect(':')
            whitespace()
            val value = if (raw.startsWith("null", index)) {
                index += 4
                null
            } else string()
            result[key] = value
            whitespace()
            if (take('}')) break
            expect(',')
        }
        whitespace()
        require(index == raw.length)
        return result
    }

    private fun string(): String {
        expect('"')
        val result = StringBuilder()
        while (index < raw.length) {
            val character = raw[index++]
            when {
                character == '"' -> return result.toString().also(::validUnicode)
                character == '\\' -> {
                    require(index < raw.length)
                    when (val escape = raw[index++]) {
                        '"', '\\', '/' -> result.append(escape)
                        'b' -> result.append('\b')
                        'f' -> result.append('\u000c')
                        'n' -> result.append('\n')
                        'r' -> result.append('\r')
                        't' -> result.append('\t')
                        'u' -> {
                            require(index + 4 <= raw.length)
                            val digits = raw.substring(index, index + 4)
                            require(digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
                            result.append(digits.toInt(16).toChar())
                            index += 4
                        }
                        else -> throw IllegalArgumentException("Invalid JSON escape")
                    }
                }
                character.code < 32 -> throw IllegalArgumentException("Invalid JSON string")
                else -> result.append(character)
            }
        }
        throw IllegalArgumentException("Incomplete JSON string")
    }

    private fun validUnicode(value: String) {
        var position = 0
        while (position < value.length) {
            val character = value[position++]
            if (character.isHighSurrogate()) {
                require(position < value.length && value[position++].isLowSurrogate())
            } else require(!character.isLowSurrogate())
        }
    }

    private fun whitespace() {
        while (index < raw.length && raw[index] in " \t\r\n") index++
    }

    private fun take(character: Char): Boolean {
        if (index < raw.length && raw[index] == character) {
            index++
            return true
        }
        return false
    }

    private fun expect(character: Char) {
        require(take(character))
    }
}
