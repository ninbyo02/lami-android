package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.readCelsiusForJapaneseVoice
import io.github.ninbyo02.lami.tts.readLatexForJapaneseSpeech
import io.github.ninbyo02.lami.tts.readMarkdownLinkLabelsForSpeech
import io.github.ninbyo02.lami.tts.ChatReplyPacing
import io.github.ninbyo02.lami.tts.hasSpeechLettersOrDigits
import io.github.ninbyo02.lami.tts.prepareSpeechUnicode
import io.github.ninbyo02.lami.tts.withoutWebSearchSources
import io.github.ninbyo02.lami.tts.JapaneseCodeSpeechText
import io.github.ninbyo02.lami.tts.SpeechQualityRuntime
import io.github.ninbyo02.lami.tts.SpeechTextBuilder
import io.github.ninbyo02.lami.tts.SpeechInlineCode
import io.github.ninbyo02.lami.ui.text.isHtmlCode

private val standaloneTtsCall = Regex("[A-Za-z_][A-Za-z0-9_.]*\\([^\\n]*\\)\\s*;?")
private val standaloneTtsAssignment = Regex("(?:(?:val|var|let|const)\\s+)?[A-Za-z_][A-Za-z0-9_]*\\s*=(?!=)[^\\n]+")

/**
 * Normalizes assistant text for Text-to-Speech only.
 *
 * Display text intentionally keeps emoji/decorative symbols, but TTS should not read
 * sparkle/emoji artifacts such as "キラキラ" or emoji descriptions aloud.
 */
internal fun sanitizeAssistantTextForTts(
    text: String,
    preserveLayout: Boolean = false,
    normalizeOrderedLists: Boolean = true,
): String {
    // Summarize code before word matching sees embedded assets such as base64 images.
    val source = withoutWebSearchSources(text)
    val prose = when {
        source.trimStart().startsWith('<') && isHtmlCode(null, source) -> SpeechTextBuilder.describeCodeLanguage("html")
        "```" in source || "~~~" in source -> assistantStreamingProse(source, final = true, describeFence = {
            SpeechTextBuilder.describeCodeLanguage(it)
        })
        else -> source
    }
    val math = readLatexForJapaneseSpeech(if (normalizeOrderedLists) omitOrderedListMarkersForSpeech(prose) else prose)
    val normalized = prepareSpeechUnicode(readCelsiusForJapaneseVoice(readMarkdownLinkLabelsForSpeech(math)))
        .let { SpeechTextBuilder.prepareHeadingsForSpeech(it) }
        .replace("\r\n", "\n")
        .replace("\r", "\n")
        .replace("*", "")
        .lineSequence()
        .joinToString("\n") { line ->
            line.replace(Regex("[ \\t]+"), " ").trimEnd()
        }
        .replace(Regex("[ \\t]+([。、！？,.!?])"), "\$1")
        .replace(Regex(if (preserveLayout) "([。、！？,.!?])[ \\t]+" else "([。、！？,.!?])\\s+"), "\$1")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
    if (!normalized.hasSpeechLettersOrDigits()) return ""
    // Classify long inline commands before pronunciation expands their identifiers.
    // Both replay and streaming use this projection, so chunking cannot change meaning.
    return JapaneseCodeSpeechText.normalize(SpeechInlineCode.render(normalized, final = true,
        keepIsoDelimiters = true, keepShortDelimiters = true), SpeechQualityRuntime.chatPronunciationSnapshot())
}

internal fun sanitizeAssistantStreamingTextForTts(text: String, preserveLayout: Boolean = false): String =
    sanitizeAssistantStreamingProseForTts(assistantStreamingSpeechText(text, final = true), preserveLayout)

/** Fences were removed from the cumulative response before this fragment was split. */
internal fun sanitizeAssistantStreamingProseForTts(text: String, preserveLayout: Boolean = false): String {
    val prose = SpeechTextBuilder.prepareHeadingsForSpeech(readMarkdownLinkLabelsForSpeech(text))
        .lineSequence()
        .map(String::trim)
        .filterNot { line ->
            (!preserveLayout && line.isBlank()) || line == "コード生成中…" ||
                line.matches(Regex("^[`*_#>\\-\\s]+$")) ||
                line.matches(Regex("^[\\p{Punct}\\s]+$")) ||
                standaloneTtsCall.matches(line) || standaloneTtsAssignment.matches(line)
        }
        .joinToString(if (preserveLayout) "\n" else " ")
    // The cumulative stream already normalized lists, before a split could create a new line start.
    val speech = sanitizeAssistantTextForTts(prose, preserveLayout, normalizeOrderedLists = false)
    return if (preserveLayout) ChatReplyPacing.retainLayout(prose, speech) else speech
}
