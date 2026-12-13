package io.github.ninbyo02.lami.viewmodels

import io.github.ninbyo02.lami.ui.screens.home.assistantStreamingSpeechText
import io.github.ninbyo02.lami.ui.screens.home.splitQwenRealtimeStreamingText
import io.github.ninbyo02.lami.ui.screens.home.splitStreamingTtsText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexSpeechTranscriptTest {
    @Test
    fun `a complete progress message can be spoken before the next event`() {
        val speech = CodexSpeechTranscript()
        assertTrue(speech.append("ファイルを確認中"))
        assertFalse(speech.append("\n\n"))

        val text = assistantStreamingSpeechText(speech.text, final = false)
        assertEquals("ファイルを確認中", splitStreamingTtsText(text).texts.joinToString("").trim())
        val realtime = splitQwenRealtimeStreamingText(text, false, 0, null, shortPhrases = true)
        assertEquals("ファイルを確認中", realtime?.texts?.joinToString("")?.trim())
    }

    @Test
    fun `completion reads only the unspoken report and skips attached HTML`() {
        val speech = CodexSpeechTranscript()
        speech.append("先にファイルを確認します。")
        val partial = splitStreamingTtsText(assistantStreamingSpeechText(speech.text, final = false))
        speech.append("検証が完了しました。")
        val fence = "`".repeat(3)
        assertFalse(speech.append("\n\nダウンロード用HTML（PCの保存ファイル）: game.html\n\n${fence}html\n<p>HTML本文</p>\n$fence"))

        val finalText = assistantStreamingSpeechText(speech.finish("検証が完了しました。"), final = true)
        val rest = splitStreamingTtsText(finalText, final = true, consumedLength = partial.consumedLength)
        assertEquals("検証が完了しました。", rest.texts.joinToString("").trim())
    }

    @Test
    fun `a separate report is appended after progress and a missing report is harmless`() {
        val speech = CodexSpeechTranscript()
        speech.append("作業を続けます。")
        assertEquals("作業を続けます。\n\n", speech.finish(null))
        assertEquals("作業を続けます。\n\n保存できました。\n\n", speech.finish("保存できました。"))
    }
}
