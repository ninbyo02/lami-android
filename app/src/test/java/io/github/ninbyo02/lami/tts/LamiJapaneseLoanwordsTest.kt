package io.github.ninbyo02.lami.tts

import org.junit.Assert.*
import org.junit.Test

class LamiJapaneseLoanwordsTest {
    @Test fun commonEnglishNamesAndInitialismsStayInTheJapaneseVoice() {
        assertEquals("グーグルカレンダーとアイシーエル、エーアイのティーティーエス。",
            LamiJapaneseLoanwords.render("GoogleカレンダーとICL、AIのTTS。"))
        assertEquals("グーグル カレンダー、ユーチューブ、アンドロイド、ワイファイ、ブルートゥース。",
            LamiJapaneseLoanwords.render("gOoGlE Calendar、YouTube、Android、Wi-Fi、Bluetooth。"))
        assertEquals("アイシーエル、グーグル、ワイファイ", LamiJapaneseLoanwords.render("ＩＣＬ、Ｇｏｏｇｌｅ、Ｗｉ－Ｆｉ"))
    }

    @Test fun identifiersUnknownWordsAndProtectedSpansRetainTheirMeaning() {
        val text = "`Google ICL` https://example.test/Google/AI mailto:Google@example.test " +
            "Google2 myGoogle my_AI Google-123 AI-test2 said domain reliable UnknownWord"
        assertEquals(text, LamiJapaneseLoanwords.render(text))
        val once = LamiJapaneseLoanwords.render("GoogleカレンダーとChatGPTのAPI。")
        assertEquals(once, LamiJapaneseLoanwords.render(once))
        // Names are converted before the synthesis limit. A later hard cut of
        // an untouched identifier must not reinterpret its Latin prefix.
        val identifier = "あ".repeat(74) + "Google2"
        val pieces = LamiSupertonicJapaneseText.split(identifier)
        assertEquals(identifier, pieces.joinToString(""))
        assertTrue(pieces.map(LamiSupertonicJapaneseText::nativeInput).none { "グーグル" in it })
    }

    @Test fun streamingDoesNotQueueHalfAnEnglishNameOrItsJapaneseReading() {
        for (word in listOf("Google", "gOoGlE", "ＩＣＬ", "Wi-Fi", "アイシーエル", "グーグル")) {
            val prefix = "あ".repeat(31)
            for (end in 1 until word.length) {
                assertTrue(word, LamiSupertonicJapaneseText.splitsReading(prefix + word + "の予定", prefix.length + end))
                assertTrue(word, LamiSupertonicJapaneseText.splitsReading(prefix + word.take(end), prefix.length + end))
            }
        }
        val source = "あ".repeat(78) + "GoogleカレンダーでICLを確認します。"
        val pieces = LamiSupertonicJapaneseText.split(source)
        assertEquals(LamiSupertonicJapaneseText.normalize(source), pieces.joinToString(""))
        assertTrue(pieces.any { "グーグル" in it })
        assertTrue(pieces.any { "アイシーエル" in it })
    }

    @Test fun reportedClinicUsesItsCompleteJapaneseReadingInBothManualAndStreamedSpeech() {
        val source = "場所は、お茶の水・井上眼科クリニックだよ。"
        assertEquals("場所は、おちゃのみず、いのうえがんかクリニックだよ。", LamiSupertonicJapaneseText.normalize(source))
        assertEquals("たんとういしは、しんかんいし。うけつけばしょは、19階のそうごううけつけ。",
            LamiSupertonicJapaneseText.normalize("担当医師は、新患医師。受付場所は、19階の総合受付。"))
        val prefix = "あ".repeat(31)
        for (word in listOf("井上眼科", "お茶の水・井上眼科", "総合受付"))
            for (end in 1 until word.length)
                assertTrue(word, LamiSupertonicJapaneseText.splitsReading(prefix + word + "です", prefix.length + end))
        assertEquals("`井上眼科 Google` https://example.test/井上眼科/Google",
            LamiSupertonicJapaneseText.normalize("`井上眼科 Google` https://example.test/井上眼科/Google"))
    }
}
