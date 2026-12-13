package io.github.ninbyo02.lami.skills.web

/** A deliberate request; ordinary chat, device facts and appliance commands stay on their existing routes. */
internal data class WebSearchRequest(val query: String)

private val WEB_SCOPE = Regex("(?i)(?:インターネット|ネット|ウェブ|web|DuckDuckGo)(?:検索)?(?:で|を使って|を利用して)")
private val SEARCH_END = Regex("(?:を)?(?:検索して|調べて|探して)(?:ください|下さい|お願い(?:します)?|もらえますか|くれますか|くれませんか|ほしい)?[。．.!！?？\\s]*$")
private val SIMPLE_SEARCH_END = Regex("(?:を)?検索(?:して|してください|して下さい|してほしい|をお願い(?:します)?)[。．.!！?？\\s]*$")
private val SEARCH_PREFIX = Regex("^(?:検索して|調べて|探して)(?:ください|下さい)?[、,:：。\\s]*")
private val CAPABILITY_QUESTION = Regex("(?:検索|調べる)(?:は|が|を)?(?:でき|出来|可能)|検索機能")
private val SEARCH_OPTOUT = Regex("(?:検索(?:は|を)?(?:しない|しなく|せず|不要|をやめ)|(?:ネット|ウェブ|インターネット|web)(?:は|を)?(?:使わず|使わない|不要))", RegexOption.IGNORE_CASE)

/** Decide whether lookup was requested before examining any previous talk. */
internal fun webSearchSubject(text: String, selected: Boolean = false): String? {
    val draft = text.trim()
    if (SEARCH_OPTOUT.containsMatchIn(draft)) return null
    if (draft.isEmpty()) return null
    val scoped = WEB_SCOPE.containsMatchIn(draft)
    val suffix = SIMPLE_SEARCH_END.find(draft)
    if (!selected && !scoped && suffix == null) return null
    if (!selected && CAPABILITY_QUESTION.containsMatchIn(draft) && suffix == null) return null
    var query = WEB_SCOPE.replace(draft, "")
    if (!selected && scoped && !SEARCH_END.containsMatchIn(query) && !SEARCH_PREFIX.containsMatchIn(query.trimStart())) return null
    query = SIMPLE_SEARCH_END.replace(query, "")
    if (scoped || selected) query = SEARCH_END.replace(query, "")
    query = SEARCH_PREFIX.replace(query.trim(), "")
    return query.trim().trim('「', '」', '『', '』', '"', '。', '！', '？', ' ', '、', ':', '：')
        .removeSuffix("について").removeSuffix("に関して").removeSuffix("を").trim()
}

internal fun webSearchQueryProblem(request: WebSearchRequest): String? = when {
    request.query.isBlank() -> "検索したい内容を入力してください。例：光合成の仕組みをネットで調べて"
    request.query.codePointCount(0, request.query.length) > 240 -> "検索する内容を240文字以内にまとめてください。"
    else -> null
}
