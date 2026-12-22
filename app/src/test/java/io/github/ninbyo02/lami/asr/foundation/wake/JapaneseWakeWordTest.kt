package io.github.ninbyo02.lami.asr.foundation.wake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JapaneseWakeWordTest {
    @Test fun defaultPhraseContainsJapanesePhoneSequence() {
        val word = JapaneseWakeWord.compile(DEFAULT_WAKE_WORD)
        assertTrue(word.keywordGraph().contains("o cl k e e r a m i i @wake"))
        assertNotNull(word.confirm("オッケーラミー"))
        assertNotNull(word.confirm("OK、ラミィ。"))
        assertNotNull(word.confirm("おっけー、らみ"))
    }

    @Test fun customKanjiPhraseAndKanaOverride() {
        val word = JapaneseWakeWord.compile("おはよう博士")
        assertTrue(word.keywordGraph().contains("o h a y o o h a k a s e @wake"))
        assertNotNull(word.confirm("おはようはかせ。"))
        val custom = JapaneseWakeWord.compile("音声起動", "ぽよぽよ")
        assertTrue(custom.keywordGraph().contains("p o y o p o y o @wake"))
        assertNotNull(custom.confirm("ポヨポヨ"))
        assertNull(custom.confirm("普通の会話"))
        assertTrue(JapaneseWakeWord.compile("猫", "ねこ").keywordGraph().contains("n e k o @wake"))
    }

    @Test fun onlyInitialCompleteWordMaySendFollowingCommand() {
        val word = JapaneseWakeWord.compile(DEFAULT_WAKE_WORD)
        assertEquals("テレビつけて", word.confirm("オッケーラミィ、テレビつけて")?.command)
        assertEquals("テレビつけて", word.confirm("オッケーラミーテレビつけて")?.command)
        assertEquals("明日の天気を教えて", word.confirm("オッケーラミ明日の天気を教えて")?.command)
        assertNull(word.confirm("今日はオッケーラミィと言った"))
        assertNull(word.confirm("オッケーラミネート加工をお願いします"))
        assertNull(word.confirm("電気をつけて"))
    }

    @Test fun wakeWordAfterLeadingSpeechCanOpenFreshInput() {
        val word = JapaneseWakeWord.compile(DEFAULT_WAKE_WORD)
        assertTrue(word.confirmTrailingWakeWord("はい、オッケー、ラミィ。"))
        assertTrue(word.confirmTrailingWakeWord("オッケー、ラミィ"))
        assertFalse(word.confirmTrailingWakeWord("今日はオッケーラミィと言った"))
        assertFalse(word.confirmTrailingWakeWord("オッケーラミネート加工"))
        assertNull(word.confirm("はい、オッケーラミィ"))
    }
}
