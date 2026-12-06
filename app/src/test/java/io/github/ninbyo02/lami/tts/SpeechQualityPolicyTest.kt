package io.github.ninbyo02.lami.tts

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechQualityPolicyTest {
    private val fingerprint = "f".repeat(64)
    @Test fun savedClockReadingsStillOverrideTheNewNativeCounterBoundaries() {
        val raw = "17時37分"
        val source = SpeechTextBuilder.build(raw)
        val saved = SpeechQualityRule("clock", fingerprint, source, source,
            SpeechQualityProfile("ごごごじさんじゅうななふん", 7), "user", 1,
            aliases = listOf(raw, source), nativeAliases = listOf(source))
        val snapshot = SpeechQualitySnapshot(fingerprint, listOf(saved))
        assertEquals(saved.profile.nativeText,
            snapshot.decision(source, SpeechJapaneseDateTime.nativeClockInput(source))?.nativeText)
        assertEquals(listOf(source), saved.nativeAliases)
        assertEquals(source, saved.baselineNative)
    }

    private fun rule(source: String = "描写", baseline: String = source, origin: String = "auto", text: String = "びょうしゃ") =
        SpeechQualityRule("rule", fingerprint, source, baseline, SpeechQualityProfile(text, 7), origin, 1)

    @Test fun rulesAreScopedToModelSourceAndBaselineAndSnapshotsStayImmutable() {
        val saved = mutableListOf(rule())
        val snapshot = SpeechQualitySnapshot(fingerprint, saved)
        assertEquals("びょうしゃ", snapshot.decision("描写", "描写")?.nativeText)
        assertNull(snapshot.decision("人物の描写", "人物の描写"))
        assertNull(snapshot.decision("描写", "別の入力"))
        assertNull(SpeechQualitySnapshot("new-model", saved).decision("描写", "描写"))
        saved.clear()
        assertNotNull(snapshot.decision("描写", "描写"))
        assertNull(SpeechQualitySnapshot(fingerprint, listOf(rule().copy(active = false))).decision("描写", "描写"))
    }

    @Test fun manualReadingsWinAndMultipleReplacementsAreNotChained() {
        val first = rule("甲語", "甲語", "user", "おつご").copy(aliases = listOf("甲語"), nativeAliases = listOf("甲語"))
        val second = rule("乙語", "乙語", "user", "べつご").copy(id = "second", aliases = listOf("乙語"), nativeAliases = listOf("乙語", "おつご"))
        val snapshot = SpeechQualitySnapshot(fingerprint, listOf(first, second, rule("甲語と乙語", text = "じどう")))
        assertEquals("おつごとべつご", snapshot.decision("甲語と乙語", "甲語と乙語")?.nativeText)
        assertNull(snapshot.decision("`甲語`", "`甲語`"))
        assertNull(snapshot.decision("https://example.test/甲語", "https://example.test/甲語"))
    }

    @Test fun learnedWordBoundariesIncludePartialPrefixes() {
        val snapshot = SpeechQualitySnapshot(fingerprint, listOf(rule("描写", origin = "user")))
        assertTrue(snapshot.splits("あ".repeat(31) + "描写をします。", 32))
        assertEquals(31, snapshot.pendingStart("あ".repeat(31) + "描"))
        assertNull(snapshot.pendingStart("読み終わり。"))
    }

    @Test fun manualNumericAndSingleCharacterReadingsCannotCorruptOtherWords() {
        val number = rule("17日", "17日", "user", "じゅうしちにち").copy(aliases = listOf("17日", "じゅうしちにち"))
        val single = rule("生", "生", "user", "なま").copy(id = "single", aliases = listOf("生", "せい"))
        val snapshot = SpeechQualitySnapshot(fingerprint, listOf(number, single))
        assertEquals("じゅうしちにち。", snapshot.decision("17日。", "17日。")?.nativeText)
        assertNull(snapshot.decision("117日です。", "117日です。"))
        assertNull(snapshot.decision("ひゃくじゅうしちにち", "ひゃくじゅうしちにち"))
        assertNull(snapshot.decision("生徒です。", "生徒です。"))
        assertNull(snapshot.decision("せいとです。", "せいとです。"))
        assertEquals("「なま」。", snapshot.decision("「生」。", "「生」。")?.nativeText)
    }

    @Test fun canonicalReadingsKeepTheExtraMoraAndVoicedConsonants() {
        assertEquals(SpeechQualityReading.canonical("ビョーシャ"), SpeechQualityReading.canonical("びょうしゃ"))
        assertNotEquals(SpeechQualityReading.canonical("ビョーシャ"), SpeechQualityReading.canonical("ギョーシャ"))
        assertEquals(SpeechQualityReading.canonical("ユーウツ"), SpeechQualityReading.canonical("ゆーうつ"))
        assertNotEquals(SpeechQualityReading.canonical("ユーウツ"), SpeechQualityReading.canonical("ユーツ"))
        assertNotEquals(SpeechQualityReading.canonical("よろしければ"), SpeechQualityReading.canonical("よろしけれ"))
        assertNull(SpeechQualityReading.reading("17日"))
        assertFalse(SpeechQualityReading.eligible("https://example.test/描写"))
        assertFalse(SpeechQualityReading.eligible("hello"))
        assertEquals(SpeechQualityReading.reading("描写"), SpeechQualityReading.reading("病者", strict = false))
    }

    @Test fun changedCorrectionsInvalidateOnlyTheirOwnPreparedPcm() {
        val first = SpeechQualitySnapshot(fingerprint, listOf(rule()))
        val revised = SpeechQualitySnapshot(fingerprint, listOf(rule().copy(id = "new", profile = SpeechQualityProfile("ビョウシャ", 7))))
        val a = SpeechQualityCapture(first, false, {})
        val b = SpeechQualityCapture(revised, false, {})
        assertNotEquals(a.cacheKey("描写", "描写"), b.cacheKey("描写", "描写"))
        assertEquals("こんにちは。", a.cacheKey("こんにちは。", "こんにちは。"))
        assertEquals("こんにちは。", b.cacheKey("こんにちは。", "こんにちは。"))
    }

    @Test fun cancelledUndrainedOrUnderrunAudioCannotTrainTheDictionary() {
        val pcm = ChatReplyPacing.prepare("描写", listOf(FloatArray(12_000) { if (it in 500..10_000) .1f else 0f }))
        var accepted = 0
        fun capture() = SpeechQualityCapture(SpeechQualitySnapshot.EMPTY, true, { accepted++ }).also {
            it.offer("描写", "描写", 5, true, pcm)
        }
        capture().finish()
        capture().also { it.markComplete() }.finish()
        capture().also { it.playbackDrained(0) }.finish()
        capture().also { it.markComplete(); it.playbackDrained(1) }.finish()
        assertEquals(0, accepted)
        capture().also { it.markComplete(); it.playbackDrained(0) }.finish()
        assertEquals(1, accepted)
    }

    @Test fun candidatePolicyKeepsPitchSpeedAndWaveformBounds() {
        val baseline = SpeechQualityWave(48_000, .5f, .15f, 0, 0, 360f)
        assertTrue(SpeechQualityPolicy.comparable(baseline, baseline.copy(frames = 50_000)))
        assertFalse(SpeechQualityPolicy.comparable(baseline, baseline.copy(pitch = 600f)))
        assertFalse(SpeechQualityPolicy.comparable(baseline, baseline.copy(frames = 20_000)))
        assertFalse(SpeechQualityPolicy.comparable(baseline, baseline.copy(clipped = 1)))
        assertFalse(SpeechQualityPolicy.comparable(baseline, baseline.copy(pitch = 0f)))
        assertTrue(SpeechQualityPolicy.comparable(baseline, baseline.copy(frames = 72_000), 1.5f))
        val wave = FloatArray(24_000) { .2f * kotlin.math.sin(it * 2 * Math.PI / 80).toFloat() }
        assertEquals(0, SpeechQualityWave.inspect(wave).clipped)
        wave[12_000] = 1f
        assertEquals(1, SpeechQualityWave.inspect(wave).clipped)
    }

    @Test fun pitchAnalysisDoesNotChooseDoubleOrTriplePeriodsForHighJapaneseVoices() {
        for (frequency in listOf(280f, 317f, 340f, 365f, 420f)) {
            val pcm = FloatArray(24_000) {
                val phase = it * 2 * Math.PI * frequency / 24_000
                (.2 * kotlin.math.sin(phase) + .1 * kotlin.math.sin(phase * 2)).toFloat()
            }
            assertEquals("Fundamental $frequency Hz", frequency, SpeechQualityWave.inspect(pcm).pitch, frequency * .03f)
        }
    }
}
