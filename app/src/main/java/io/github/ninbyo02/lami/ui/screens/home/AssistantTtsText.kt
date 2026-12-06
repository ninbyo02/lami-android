package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.tts.readCelsiusForJapaneseVoice
import io.github.ninbyo02.lami.tts.readMarkdownLinkLabelsForSpeech
import io.github.ninbyo02.lami.tts.ChatReplyPacing
import io.github.ninbyo02.lami.tts.hasSpeechLettersOrDigits
import io.github.ninbyo02.lami.tts.prepareSpeechUnicode
import io.github.ninbyo02.lami.tts.withoutWebSearchSources

/**
 * Normalizes assistant text for Text-to-Speech only.
 *
 * Display text intentionally keeps emoji/decorative symbols, but TTS should not read
 * sparkle/emoji artifacts such as "キラキラ" or emoji descriptions aloud.
 */
internal fun sanitizeAssistantTextForTts(text: String, preserveLayout: Boolean = false): String {
    val normalized = prepareSpeechUnicode(readCelsiusForJapaneseVoice(readMarkdownLinkLabelsForSpeech(withoutWebSearchSources(text))))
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
    return normalized
}

internal fun sanitizeAssistantStreamingTextForTts(text: String, preserveLayout: Boolean = false): String =
    sanitizeAssistantStreamingProseForTts(assistantStreamingSpeechText(text, final = true), preserveLayout)

/** Fences were removed from the cumulative response before this fragment was split. */
internal fun sanitizeAssistantStreamingProseForTts(text: String, preserveLayout: Boolean = false): String {
    val prose = readMarkdownLinkLabelsForSpeech(text)
        .lineSequence()
        .map(String::trim)
        .filterNot { line ->
            (!preserveLayout && line.isBlank()) || line == "コード生成中…" ||
                line.matches(Regex("^[`*_#>\\-\\s]+$")) ||
                line.matches(Regex("^[\\p{Punct}\\s]+$"))
        }
        .joinToString(if (preserveLayout) "\n" else " ")
    val speech = sanitizeAssistantTextForTts(prose, preserveLayout)
    return if (preserveLayout) ChatReplyPacing.retainLayout(prose, speech) else speech
}
