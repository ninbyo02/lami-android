package io.github.ninbyo02.lami.tts

private const val LINK_PREFIX = "(?:https?://|www\\.)"
private const val LABEL = "[^\\[\\]\\r\\n]{1,160}"
private val markupStart = Regex(
    """(`{3,}|~{3,})[\s\S]*?(?:\1|\z)|(`{1,2})[^\r\n]*?(?:\2|(?=[\r\n]|\z))|(?<![\\!])\[""",
)
private val namedLink = Regex(
    """\[($LABEL)\]\([ \t]*(?:<$LINK_PREFIX[^<>\s]+>|$LINK_PREFIX(?:[^\s()<>]|\([^()\s]*\))+)""" +
        """(?:[ \t]+(?:"[^"\r\n]*"|'[^'\r\n]*'))?[ \t]*\)""",
    RegexOption.IGNORE_CASE,
)
private val pendingLink = Regex("""\[[^\[\]\r\n]{0,160}(?:\](?:\([ \t]*([^\r\n]{0,2048}))?)?\z""")
private val urlPrefixes = listOf("https://", "http://", "www.")

internal fun readMarkdownLinkLabelsForSpeech(text: String, holdPendingLink: Boolean = false): String = buildString {
    var cursor = 0
    while (cursor < text.length) {
        val markup = markupStart.find(text, cursor) ?: break
        append(text, cursor, markup.range.first)
        if (markup.value == "[") {
            val link = namedLink.matchAt(text, markup.range.first)
            if (link != null) {
                append(link.groupValues[1])
                cursor = link.range.last + 1
                continue
            }
            if (holdPendingLink && isPendingNamedLink(text, markup.range.first)) return@buildString
        }
        append(markup.value)
        cursor = markup.range.last + 1
    }
    append(text, cursor, text.length)
}

private fun isPendingNamedLink(text: String, start: Int): Boolean {
    val candidate = pendingLink.matchAt(text, start) ?: return false
    val destination = candidate.groups[1]?.value?.trimStart()?.removePrefix("<") ?: return true
    if (urlPrefixes.none { it.startsWith(destination, ignoreCase = true) || destination.startsWith(it, ignoreCase = true) }) {
        return false
    }
    var depth = 1
    for (char in destination) {
        if (char == '(') depth++
        if (char == ')' && --depth == 0) return false
    }
    return true
}
