package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatLiveSpeechTranscriptTest {
    @Test fun theReportedFanTranscriptCorrectsDaiWithoutChangingThePartialOrOtherUsesOfDai() {
        val transcript = ChatLiveSpeechTranscript()
        assertEquals("エアコン風量台にして。", transcript.update(listOf("エアコン風量台にして。")))
        assertEquals("エアコン風量大にして。", transcript.finish(null))
        for (text in listOf("台所でエアコンを使います。", "エアコン風量台にしないで", "「エアコン風量台にして」と言った"))
            assertEquals(text, ChatLiveSpeechTranscript().finish(listOf(text)))
    }

    @Test fun finalLightingCommandCorrectsZentoWithoutRewritingOrdinaryProse() {
        val transcript = ChatLiveSpeechTranscript()
        transcript.update(listOf("照明を全頭にして"))
        assertEquals("照明を全灯にして", transcript.finish(null))
        assertEquals("照明を全灯にしてください。", transcript.finish(listOf("照明を全頭にしてください。")))
        for (text in listOf("馬を全頭検査してください。", "照明を全頭にしないで", "「照明を全頭にして」を翻訳して")) {
            assertEquals(text, ChatLiveSpeechTranscript().finish(listOf(text)))
        }
    }

    @Test
    fun emptyFinalRetainsTheLastCompleteHypothesis() {
        val transcript = ChatLiveSpeechTranscript()
        transcript.update(listOf("身近な科"))
        transcript.update(listOf("身近な科学について調べます"))
        transcript.update(listOf(" "))
        assertEquals("身近な科学について調べます", transcript.finish(emptyList()))
    }

    @Test
    fun authoritativeFinalCanCorrectAndShortenPartial() {
        val transcript = ChatLiveSpeechTranscript()
        transcript.update(listOf("こんにちわ音声入力です"))
        assertEquals("こんにちは", transcript.finish(listOf("", " こんにちは ")))
    }

    @Test
    fun revisedPartialsReplaceEarlierWordsAndNotifyOnlyChanges() {
        val transcript = ChatLiveSpeechTranscript()
        assertEquals("音声認識", transcript.update(listOf("音声認識")))
        assertNull(transcript.update(listOf("音声認識")))
        assertEquals("音声入力", transcript.update(listOf("音声入力")))
        assertEquals("音声入力", transcript.finish(null))
    }

    @Test
    fun anotherSessionAndSilenceDoNotReuseOldWords() {
        ChatLiveSpeechTranscript().update(listOf("古い入力"))
        val next = ChatLiveSpeechTranscript()
        assertNull(next.update(null))
        assertNull(next.finish(listOf("", " ")))
    }

    @Test
    fun finalizedSegmentsAreRetainedWhileTheNextWordsAreRecognized() {
        val transcript = ChatLiveSpeechTranscript()
        transcript.update(listOf("こんにちは"))
        assertNull(transcript.commit(listOf("こんにちは")))
        assertEquals("こんにちは 音声入力", transcript.update(listOf("音声入力")))
        assertEquals("こんにちは 音声入力のテストです", transcript.update(listOf("音声入力のテストです")))
        transcript.commit(listOf("音声入力のテストです"))
        assertEquals("こんにちは 音声入力のテストです", transcript.finish(null))
    }

    @Test
    fun repeatedSpokenWordsArePreservedAcrossSegments() {
        val transcript = ChatLiveSpeechTranscript()
        transcript.commit(listOf("はい"))
        transcript.commit(listOf("はい"))
        assertEquals("はい はい", transcript.finish(emptyList()))
    }

    @Test
    fun formattedHypothesisIsPreferredOverTheRawAlternative() {
        val transcript = ChatLiveSpeechTranscript()
        assertEquals("こんにちは。", transcript.finish(listOf("こんにちは。", "こんにちは")))
    }

    @Test
    fun japanesePunctuationJoinsSentencesAndPartialContinuationWithoutExtraSpaces() {
        val transcript = ChatLiveSpeechTranscript()
        transcript.commit(listOf("こんにちは。", "こんにちは"))
        assertEquals("こんにちは。音声入力", transcript.update(listOf("音声入力")))
        transcript.commit(listOf("音声入力のテストです。", "音声入力のテストです"))
        assertEquals("こんにちは。音声入力のテストです。", transcript.finish(null))
    }

    @Test
    fun japaneseCommasAndAlreadyRecognizedQuestionMarksArePreserved() {
        val transcript = ChatLiveSpeechTranscript()
        transcript.commit(listOf("明日は晴れますが、"))
        transcript.commit(listOf("午後は雨ですか？"))
        assertEquals("明日は晴れますが、午後は雨ですか？", transcript.finish(emptyList()))
    }

    @Test
    fun englishSentenceSpacingAndNumericContentAreNotRewritten() {
        val transcript = ChatLiveSpeechTranscript()
        transcript.commit(listOf("Hello."))
        transcript.commit(listOf("Version 1.2 costs 1,000 yen."))
        assertEquals("Hello. Version 1.2 costs 1,000 yen.", transcript.finish(null))
    }
}
