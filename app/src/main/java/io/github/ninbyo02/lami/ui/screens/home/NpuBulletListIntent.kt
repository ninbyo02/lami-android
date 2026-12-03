package io.github.ninbyo02.lami.ui.screens.home

private val npuBulletListMention = Regex("箇条書き")
private val npuNegatedBulletListSuffix = Regex(
    """^\s*(?:の形式\s*)?(?:(?:を|は)?\s*(?:使わ(?:ず|ない)|使用(?:しない|しません|せず)|用い(?:ず|ない)|避け|禁止|不要)|(?:に|には)\s*しない|(?:で|では)\s*なく|(?:は|を)?\s*(?:なし|無し))""",
)

/**
 * An explicit prohibition such as "箇条書きを使わず" does not request a bullet list.
 * Unrecognized mentions and any separate positive request retain the existing requirement.
 */
internal fun npuPromptRequiresBulletList(inputPrompt: String): Boolean =
    npuBulletListMention.findAll(inputPrompt).any { mention ->
        !npuNegatedBulletListSuffix.containsMatchIn(inputPrompt.substring(mention.range.last + 1))
    }
