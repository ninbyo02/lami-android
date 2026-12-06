package io.github.ninbyo02.lami.tts

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatReplyPcmTest {
    private fun audio(milliseconds: Int, sample: Float = 0f) =
        FloatArray(LamiPcmContract.SAMPLE_RATE * milliseconds / 1_000) { sample }

    @Test fun shortensLongPausesAcrossChunkBoundariesAndKeepsEveryVoicedSample() {
        val first = audio(300, .20f)
        val second = audio(400, -.30f)
        val pcm = ChatReplyPcm.prepare(listOf(audio(500), first, audio(510), audio(470), second, audio(500)))
        val result = pcm.blocks().flatMap { it.asSequence() }.toList().toFloatArray()
        assertEquals(audio(20 + 300 + 240 + 400 + 40).size, result.size)
        assertArrayEquals(first, result.copyOfRange(audio(20).size, audio(320).size), 0f)
        assertArrayEquals(second, result.copyOfRange(audio(560).size, audio(960).size), 0f)
        assertTrue(pcm.presentationFrame() >= audio(60).size)
    }

    @Test fun removesQuietStartupArtifactWithoutRemovingFirstWords() {
        val voice = audio(300, .20f)
        val pcm = ChatReplyPcm.prepare(listOf(audio(40, .02f), audio(440), voice, audio(150)))
        val result = pcm.blocks().flatMap { it.asSequence() }.toList().toFloatArray()
        assertEquals(audio(20 + 300 + 40).size, result.size)
        assertArrayEquals(voice, result.copyOfRange(audio(20).size, audio(320).size), 0f)
    }

    @Test fun retainsShortNaturalPauseAndFadesAtReplyEdges() {
        val pcm = ChatReplyPcm.prepare(listOf(audio(100, .2f), audio(150), audio(100, -.2f)))
        val result = pcm.blocks().single()
        assertEquals(audio(350).size, pcm.size)
        assertEquals(0f, result.first(), 0f)
        assertEquals(.2f, result[audio(100).size - 1], 0f)
        assertEquals(-.2f, result[audio(250).size], 0f)
        assertEquals(0f, result.last(), 0f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun doesNotPresentSilenceAsSpeech() {
        ChatReplyPcm.prepare(listOf(audio(500)))
    }

    @Test fun keepsANaturalBoundaryWhileShorteningIndividualPhrases() {
        val voice = audio(300, .2f)
        val first = ChatReplyPcm.prepare(listOf(audio(400), voice, audio(690)), trailingPauseMillis = 160)
        val result = first.blocks().flatMap { it.asSequence() }.toList().toFloatArray()
        assertEquals(audio(20 + 300 + 160).size, result.size)
        assertArrayEquals(voice, result.copyOfRange(audio(20).size, audio(320).size), 0f)
    }

    @Test fun removesResidualSoundFromTheMiddleOfALongRestWithoutChangingItsLength() {
        val voice = audio(300, .2f)
        val noise = audio(240, .0015f)
        val pcm = ChatReplyPcm.prepare(listOf(voice, noise, voice), trailingPauseMillis = 160)
        val result = pcm.blocks().flatMap { it.asSequence() }.toList().toFloatArray()
        assertEquals(audio(840).size, pcm.size)
        assertArrayEquals(noise.copyOfRange(0, audio(80).size), result.copyOfRange(audio(300).size, audio(380).size), 0f)
        assertTrue(result.copyOfRange(audio(390).size, audio(450).size).all { it == 0f })
        assertEquals(.2f, result[audio(540).size], 0f)
    }

    @Test fun preservesWeakFinalConsonantsBeforeSilencingTheRemainingTail() {
        val weakConsonant = audio(80, .0025f)
        val pcm = ChatReplyPcm.prepare(listOf(audio(300, .2f), weakConsonant, audio(200, .001f)), trailingPauseMillis = 160)
        val result = pcm.blocks().flatMap { it.asSequence() }.toList().toFloatArray()
        assertEquals(audio(460).size, pcm.size)
        assertArrayEquals(weakConsonant, result.copyOfRange(audio(300).size, audio(380).size), 0f)
        assertTrue(result.copyOfRange(audio(390).size, result.size).all { it == 0f })
    }

    @Test fun doesNotGateAShortDevoicedSyllableInsideAWord() {
        val weakSyllable = audio(150, .0018f)
        val pcm = ChatReplyPcm.prepare(listOf(audio(200, .2f), weakSyllable, audio(200, .15f)))
        val result = pcm.blocks().flatMap { it.asSequence() }.toList().toFloatArray()
        assertArrayEquals(weakSyllable, result.copyOfRange(audio(200).size, audio(350).size), 0f)
    }

    @Test fun quietCleanupIsIndependentOfNativeCallbackBoundaries() {
        val input = audio(300, .2f) + audio(240, .001f) + audio(200, .15f) + audio(160, .001f)
        fun render(parts: List<FloatArray>) = ChatReplyPcm.prepare(parts, trailingPauseMillis = 160)
            .blocks().flatMap { it.asSequence() }.toList().toFloatArray()
        val chunks = input.toList().chunked(137).map { it.toFloatArray() }
        assertArrayEquals(render(listOf(input)), render(chunks), 0f)
    }
}
