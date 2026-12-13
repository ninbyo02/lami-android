package io.github.ninbyo02.lami.ui.screens.home

import java.text.Normalizer
import java.util.Locale

internal data class LiveCameraVoiceCommand(val enabled: Boolean?, val continueTalking: Boolean = false)

internal fun liveCameraControlWords(text: String): String {
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).trim()
    val address = LIVE_SPEECH_ADDRESS.find(normalized)
    return (address?.let { normalized.drop(it.value.length) } ?: normalized).lowercase(Locale.ROOT)
        .trim().trimEnd('。', '、', '.', '!', '！').replace(Regex("\\s+"), "")
}

/** Deliberately bounded commands: quotations, questions and mixed appliance instructions are not controls. */
internal fun liveCameraVoiceCommand(text: String): LiveCameraVoiceCommand? {
    val words = liveCameraControlWords(text).replaceFirst(Regex("^(?:ちょっと|いったん|一旦|今は)"), "")
    val parts = words.split(Regex("[、,。]"), limit = 2)
    val tail = parts.getOrNull(1)
    if (tail != null && !Regex("(?:説明|話|会話)(?:は|を)?続けて(?:ください)?").matches(tail)) return null
    val phrase = parts[0].removeSuffix("ください").removeSuffix("下さい")
    val on = Regex("(?:カメラ(?:の映像)?を?(?:つけて|付けて|(?:オン|on)(?:にして|して)?|起動して|再開して)|映像を?オンにして)")
    val off = Regex("(?:カメラ(?:の映像)?を?(?:切って|止めて|消して|(?:オフ|off)(?:にして|して)?)|映さないで|(?:音声|声)だけ(?:にして|で続けて)|カメラはつけないで)")
    return when {
        on.matches(phrase) -> LiveCameraVoiceCommand(true, tail != null)
        off.matches(phrase) -> LiveCameraVoiceCommand(false, tail != null || phrase.endsWith("で続けて"))
        tail == null && Regex("(?:(?:ちょっと)?これを?見て|(?:これ|それ)は?(?:何|なに)(?:ですか)?)[?]?").matches(phrase) ->
            LiveCameraVoiceCommand(null)
        else -> null
    }
}
