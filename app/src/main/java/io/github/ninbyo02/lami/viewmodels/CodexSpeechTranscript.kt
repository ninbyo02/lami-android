package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.ui.text.isPcHtmlAttachment

/** The PC bridge emits completed messages as individual content events. */
internal class CodexSpeechTranscript {
    private val messages = mutableListOf<String>()

    val text: String
        get() = messages.joinToString(separator = "", transform = { "$it\n\n" })

    fun append(content: String): Boolean {
        if (content.isBlank() || isPcHtmlAttachment(content)) return false
        return messages.add(content.trim())
    }

    fun finish(report: String?): String {
        val summary = report?.trim().orEmpty()
        if (summary !in messages) append(summary)
        return text
    }
}
