package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.R
import java.util.Locale

/** A short gray-frame clip with a synthetic voice speaking the same two words twice. */
internal object VideoAudioProbeSample {
    val resourceId = R.raw.video_audio_probe
    const val prompt = "What two English words are spoken in the audio? Write those two words only."

    private val words = Regex("[\\p{L}\\p{N}]+")
    private val expected = listOf("copper", "lantern")

    fun matchesAnswer(answer: String): Boolean {
        val tokens = words.findAll(answer.lowercase(Locale.ROOT)).map { it.value }.toList()
        return tokens == expected || tokens == expected + expected
    }
}
