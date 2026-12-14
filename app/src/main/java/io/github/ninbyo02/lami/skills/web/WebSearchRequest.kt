package io.github.ninbyo02.lami.skills.web

internal data class WebSearchRequest(val query: String, val requiresApproval: Boolean = false)

private const val WEB = "(?:インターネット|ネット|ウェブ|web|DuckDuckGo)"
private const val SCOPE = "$WEB(?:検索)?(?:で|を使って|を利用して)"
private const val ACTION = "(検索して|調べて|探して)"
private const val POLITE = "(?:ください|下さい|お願い(?:します)?|もらえますか|くれますか|くれませんか|ほしい|欲しい)?"
private val WEB_SCOPE = Regex(SCOPE, RegexOption.IGNORE_CASE)
private val SEARCH_ACTION = Regex(ACTION)
private val SEARCH_END = Regex("(?:を)?$ACTION$POLITE[。．.!！?？\\s]*$")
private val SEARCH_PREFIX = Regex("^(?:$SCOPE\\s*)?$ACTION$POLITE\\s*[、,:：]\\s*", RegexOption.IGNORE_CASE)
private val SENTENCE_BREAK = Regex("[。！？!?\\r\\n]|\\.\\s+")
private val CAPABILITY_QUESTION = Regex(
    "検索(?:は|が|を)?(?:でき|出来|可能)|検索(?:の)?(?:機能|方法|仕方|手順|やり方)|" +
        "調べ(?:られ|ること(?:が|は)?でき|方)|探す方法",
)
private val MENTIONED_SEARCH = Regex(
    "$ACTION$POLITE[、,。\\s]*(?:とは|って|という|と(?:言|いわれ|書|聞|依頼|指示|発言)|の意味|の例)",
)
private val SEARCH_OPTOUT = Regex(
    "(?:検索(?:は|を)?(?:しない|しなく|しません|せず|するな|不要|やめ|止め|中止|停止)|" +
        "(?:調べな[いく]|調べず|調べるな|探さな[いく]|探さず|探すな)|" +
        "$ACTION(?:ほしくない|欲しくない|はいけない)|" +
        "$WEB(?:は|を)?(?:使わな[いく]|使わず|利用しな[いく]|不要)|" +
        "画像だけで|写真だけで|" +
        "\\b(?:do not|don't|never)\\s+(?:search|look\\s+up|browse|google|use\\s+the\\s+web)\\b)",
    RegexOption.IGNORE_CASE,
)
private val QUOTED = Regex(
    """(?m)^[ \t]*>[^\r\n]*|「[^」]*(?:」|\z)|『[^』]*(?:』|\z)|“[^”]*(?:”|\z)|"[^"]*(?:"|\z)|""" +
        """‘[^’]*(?:’|\z)|(?<![\p{L}\p{N}])'[^']*(?:'|\z)|\x60{3}[\s\S]*?(?:\x60{3}|\z)|\x60[^\x60]*(?:\x60|\z)""",
)
private val POSSIBLE_SECRET = Regex(
    "(?:\\b(?:api[ _-]?key|access[ _-]?token|secret[ _-]?key|password|authorization)|" +
        "APIキー|(?:アクセス|認証)?トークン|パスワード|暗証番号|秘密鍵)\\s*(?:[:：=]|は)\\s*[^\\s、。]+|" +
        "\\bBearer\\s+[A-Za-z0-9._~+/-]{8,}|" +
        "\\b(?:sk[-_]|gh[pousr]_|github_pat_|xox[baprs]-)[A-Za-z0-9_-]{12,}|-----BEGIN [A-Z ]*PRIVATE KEY-----",
    RegexOption.IGNORE_CASE,
)

internal fun webSearchLooksSensitive(text: String): Boolean = POSSIBLE_SECRET.containsMatchIn(text)

/** Only the words outside quotations can authorize a lookup or a change to one. */
internal fun webSearchRoutingText(text: String): String? {
    if (SEARCH_OPTOUT.containsMatchIn(text)) return null
    if (QUOTED.findAll(text).any { SEARCH_ACTION.containsMatchIn(it.value) }) return null
    val syntax = QUOTED.replace(text) { "\uFFFC".repeat(it.value.length) }
    if (syntax.none(Char::isLetterOrDigit) || MENTIONED_SEARCH.containsMatchIn(syntax)) return null
    return syntax.takeUnless { CAPABILITY_QUESTION.containsMatchIn(it) && affirmativeSubject(text, it) == null }
}

/** Decide whether lookup was requested before examining any previous talk. */
internal fun webSearchSubject(text: String, selected: Boolean = false): String? {
    val draft = text.trim()
    val syntax = webSearchRoutingText(draft) ?: return null
    return affirmativeSubject(draft, syntax) ?: if (selected) cleanSubject(draft) else null
}

private fun affirmativeSubject(text: String, syntax: String): String? {
    val prefix = SEARCH_PREFIX.find(syntax)
    if (prefix != null && (prefix.groupValues[1] == "検索して" || WEB_SCOPE.containsMatchIn(prefix.value))) {
        return cleanSubject(text.substring(prefix.range.last + 1))
    }
    val ending = SEARCH_END.find(syntax) ?: return null
    val commandStart = ending.range.first
    val sentenceStart = SENTENCE_BREAK.findAll(syntax.substring(0, commandStart)).lastOrNull()?.range?.last?.plus(1) ?: 0
    val scope = WEB_SCOPE.find(syntax, sentenceStart)?.takeIf { it.range.last < commandStart }
    if (scope == null && ending.groupValues[1] != "検索して") return null
    val subject = text.substring(sentenceStart, commandStart)
    return cleanSubject(if (scope == null) subject else
        subject.removeRange(scope.range.first - sentenceStart, scope.range.last + 1 - sentenceStart))
}

private fun cleanSubject(text: String): String =
    text.trim().trimEnd('。', '！', '？', ' ', '、', ':', '：')
        .removeSuffix("について").removeSuffix("に関して").removeSuffix("を").trim()
        .removeSurrounding("「", "」").removeSurrounding("『", "』").removeSurrounding("\"")

internal fun webSearchQueryProblem(request: WebSearchRequest): String? = when {
    request.query.isBlank() -> "検索したい内容を入力してください。例：光合成の仕組みをネットで調べて"
    request.query.codePointCount(0, request.query.length) > 240 -> "検索する内容を240文字以内にまとめてください。"
    else -> null
}
