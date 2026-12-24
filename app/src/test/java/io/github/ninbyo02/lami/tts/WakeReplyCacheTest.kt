package io.github.ninbyo02.lami.tts

import com.google.gson.JsonParser
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WakeReplyCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun repliesAreIsolatedByVoiceRevisionAndSurviveReopening() {
        val directory = temporary.newFolder()
        val cache = WakeReplyCache(directory)
        val phrase = WAKE_REPLY_PHRASES.first()
        val original = floatArrayOf(0.12f, -0.34f, 0.56f)
        cache.store("voice-a:1", phrase, original)

        assertNull(cache.take("voice-b:1"))
        assertNull(cache.take("voice-a:2"))
        val reply = requireNotNull(WakeReplyCache(directory).take("voice-a:1"))
        assertEquals(phrase, reply.phrase)
        assertArrayEquals(original, reply.samples, 0f)
        reply.samples.fill(0f)
        assertArrayEquals(original, cache.take("voice-a:1")?.samples, 0f)
    }

    @Test
    fun preparedVariantsDoNotRepeatAcrossCacheInstances() {
        val directory = temporary.newFolder()
        val key = "selected-voice"
        val cache = WakeReplyCache(directory)
        val phrases = WAKE_REPLY_PHRASES
        for ((index, phrase) in phrases.withIndex()) {
            cache.store(key, phrase, floatArrayOf((index + 1) / 10f), played = index == 0)
        }
        var previous = phrases.first()
        val seen = mutableSetOf<String>()
        repeat(100) { iteration ->
            val reply = requireNotNull(WakeReplyCache(directory, Random(iteration)).take(key))
            assertNotEquals(previous, reply.phrase)
            assertArrayEquals(floatArrayOf((phrases.indexOf(reply.phrase) + 1) / 10f), reply.samples, 0f)
            seen += reply.phrase
            previous = reply.phrase
        }
        assertEquals(phrases.toSet(), seen)
    }

    @Test
    fun damagedClipsCanBeRegeneratedAndNeverPlay() {
        val directory = temporary.newFolder()
        val key = "selected-voice"
        val cache = WakeReplyCache(directory)
        val phrase = WAKE_REPLY_PHRASES.first()
        cache.store(key, phrase, floatArrayOf(0.3f))
        val clip = directory.resolve(wakeReplyHash(key)).resolve("reply-0.f32le")
        clip.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(Float.NaN).array())
        assertFalse(cache.contains(key, phrase))
        assertNull(cache.take(key))
        cache.store(key, phrase, floatArrayOf(0.4f))
        assertTrue(cache.contains(key, phrase))
        assertArrayEquals(floatArrayOf(0.4f), cache.take(key)?.samples, 0f)
    }

    @Test
    fun quietAndLoudRepliesAreBroughtToTheSameLevelWithoutClipping() {
        val quiet = floatArrayOf(0.1f, -0.1f, 0.05f, -0.05f)
        val loud = FloatArray(quiet.size) { quiet[it] * 4f }
        val quietGain = requireNotNull(wakeReplyPlaybackGain(quiet))
        val loudGain = requireNotNull(wakeReplyPlaybackGain(loud))
        assertTrue(quietGain > 1f)
        assertTrue(loudGain < 1f)
        assertArrayEquals(FloatArray(quiet.size) { quiet[it] * quietGain },
            FloatArray(loud.size) { loud[it] * loudGain }, 0.00001f)

        val highPeak = FloatArray(100) { if (it == 0) 0.98f else 0.04f }
        val gain = requireNotNull(wakeReplyPlaybackGain(highPeak))
        assertTrue(highPeak.maxOf { abs(it * gain) } <= 0.900001f)
    }

    @Test
    fun wiredBundledRepliesStaySlightlyBelowTheMeasuredChatLevel() {
        val directory = File("src/main/assets/wake_word/lami_replies")
        val referenceLevels = mapOf(
            LamiSupertonicNpuBundle.CPU_MODEL_ID to 0.09f,
            QWEN_LAMI_REALTIME_VOICE_MODEL_ID to 0.056f,
            "irodori-tts:pdd2-hybrid" to 0.13f,
        )
        for (index in WAKE_REPLY_PHRASES.indices) {
            val samples = requireNotNull(decodeWakeReplyPcm(directory.resolve("reply-$index.f32le").readBytes()))
            val rms = sqrt(samples.sumOf { it.toDouble() * it } / samples.size).toFloat()
            val regularGain = requireNotNull(wakeReplyPlaybackGain(samples))
            for ((modelId, expectedRms) in referenceLevels) {
                val wiredGain = requireNotNull(wakeReplyPlaybackGain(samples, wiredVoiceModelId = modelId))

                assertEquals(expectedRms, rms * wiredGain, 0.00001f)
                assertTrue(wiredGain < regularGain)
                assertTrue(samples.maxOf { abs(it * wiredGain) } <= 0.900001f)
            }
        }
    }

    @Test
    fun nearlySilentPreviouslyCachedReplyIsTreatedAsMissing() {
        val directory = temporary.newFolder()
        val cache = WakeReplyCache(directory)
        val key = "selected-voice"
        val phrase = WAKE_REPLY_PHRASES.first()
        cache.store(key, phrase, floatArrayOf(0.1f))
        val clip = directory.resolve(wakeReplyHash(key)).resolve("reply-0.f32le")
        clip.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.0001f).array())

        assertNull(wakeReplyPlaybackGain(floatArrayOf(0.0001f)))
        assertFalse(cache.contains(key, phrase))
        assertNull(cache.take(key))
    }

    @Test
    fun originalLamiVoiceHasAValidatedClipForEveryWakeReply() {
        val directory = File("src/main/assets/wake_word/lami_replies")
        val manifest = JsonParser.parseString(directory.resolve("manifest.json").readText()).asJsonObject
        assertEquals("lami_cute", manifest.get("speaker").asString)
        assertEquals("clear-high-20261124", manifest.get("reference_revision").asString)
        assertEquals("supertonic3-light5", manifest.getAsJsonObject("generation").get("model_id").asString)
        assertEquals(LamiPcmContract.SAMPLE_RATE, manifest.get("sample_rate").asInt)
        val clips = manifest.getAsJsonArray("clips")
        assertEquals(WAKE_REPLY_PHRASES.size, clips.size())
        for ((index, phrase) in WAKE_REPLY_PHRASES.withIndex()) {
            val entry = clips.get(index).asJsonObject
            assertEquals(phrase, entry.get("text").asString)
            assertEquals("reply-$index.f32le", entry.get("file").asString)
            val bytes = directory.resolve(entry.get("file").asString).readBytes()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(entry.get("pcm_sha256").asString, digest)
            val samples = requireNotNull(decodeWakeReplyPcm(bytes))
            assertEquals(entry.get("samples").asInt, samples.size)
            assertTrue(samples.size <= LamiPcmContract.SAMPLE_RATE * WAKE_REPLY_MAX_MS / 1_000)
            if (index == 0 || index == 2) assertTrue(entry.get("archived_pcm_correlation").asDouble > 0.9999)
        }
    }
}
