package io.github.ninbyo02.lami.tts

import java.text.Normalizer

/** Retain pronunciation marks and supplementary letters while removing speech decorations. */
internal fun prepareSpeechUnicode(text: String): String = buildString {
    val canonical = Normalizer.normalize(SpeechUnits.render(text), Normalizer.Form.NFC)
    var index = 0
    while (index < canonical.length) {
        val point = canonical.codePointAt(index)
        val type = Character.getType(point)
        val unit = point in 0x3300..0x33FF || point == 0x00B0 || point == 0x2103 || point == 0x2109
        val decoration = type == Character.OTHER_SYMBOL.toInt() && !unit || type == Character.SURROGATE.toInt() ||
            point in 0xFE00..0xFE0F || point in 0xE0100..0xE01EF ||
            point in 0x1F3FB..0x1F3FF || point in 0xE0020..0xE007F || point == 0x200D || point == 0x20E3
        if (!decoration) appendCodePoint(point)
        index += Character.charCount(point)
    }
}

internal fun String.hasSpeechLettersOrDigits(): Boolean = codePoints().anyMatch { Character.isLetterOrDigit(it) }
