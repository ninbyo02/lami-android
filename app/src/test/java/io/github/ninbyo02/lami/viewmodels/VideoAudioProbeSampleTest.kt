package io.github.ninbyo02.lami.viewmodels

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoAudioProbeSampleTest {
    @Test
    fun acceptsTranscribedWordsOnceOrTwiceWithPunctuation() {
        assertTrue(VideoAudioProbeSample.matchesAnswer("copper lantern"))
        assertTrue(VideoAudioProbeSample.matchesAnswer("  **Copper lantern.**\n\"Copper lantern!\"  "))
    }

    @Test
    fun rejectsWrongOrderPartialMatchesAndExtraWords() {
        assertFalse(VideoAudioProbeSample.matchesAnswer("lantern copper"))
        assertFalse(VideoAudioProbeSample.matchesAnswer("golden lantern"))
        assertFalse(VideoAudioProbeSample.matchesAnswer("copper"))
        assertFalse(VideoAudioProbeSample.matchesAnswer("I did not hear copper lantern"))
        assertFalse(VideoAudioProbeSample.matchesAnswer("銅のランタン copper lantern"))
        assertFalse(VideoAudioProbeSample.matchesAnswer("copper3 lantern"))
    }
}
