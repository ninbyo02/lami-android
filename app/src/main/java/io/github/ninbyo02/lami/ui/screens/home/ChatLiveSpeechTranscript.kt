package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.correctLightingCommandHomophones
import io.github.ninbyo02.lami.infrared.correctAcFanCommandHomophones

/** Partial hypotheses replace one another; they are never appended or shared with another capture. */
internal class ChatLiveSpeechTranscript {
    private val segments = mutableListOf<String>()
    private var partial: String? = null
    private var published: String? = null

    fun update(alternatives: List<String>?): String? {
        val text = firstText(alternatives) ?: return null
        partial = text
        return publish()
    }

    fun commit(alternatives: List<String>?): String? {
        val text = firstText(alternatives) ?: return null
        segments += text
        partial = null
        return publish()
    }

    // Some on-device implementations emit all words in partials, followed by an empty final bundle.
    fun finish(alternatives: List<String>?): String? = (firstText(alternatives) ?: combined())
        ?.let { correctAcFanCommandHomophones(correctLightingCommandHomophones(it)) }

    private fun combined(): String? = buildString {
        for (text in segments + listOfNotNull(partial)) {
            // Japanese formatted sentences already carry their boundary. Preserve
            // spaces for unformatted/English segments, without adding one after 。 or 、.
            if (isNotEmpty() && last() !in "。！？、" && text.first() !in "。！？、") append(' ')
            append(text)
        }
    }.takeIf(String::isNotBlank)

    private fun publish(): String? {
        val text = combined()
        if (text == published) return null
        published = text
        return text
    }

    private fun firstText(alternatives: List<String>?): String? =
        alternatives?.firstNotNullOfOrNull { it.trim().takeIf(String::isNotEmpty) }
}
