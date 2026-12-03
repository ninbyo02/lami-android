package io.github.ninbyo02.lami.ui.screens.home

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.util.ChatAttachmentAudioPreparer
import io.github.ninbyo02.lami.util.ChatAttachmentVideoPreparer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAttachmentAudioPreparerInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun stereoWavIsDownmixedResampledAndSavedWithItsDisplayName() = runBlocking {
        val source = File.createTempFile("録音_", ".wav", context.cacheDir)
        source.writeBytes(stereoWav(sampleRate = 44_100, seconds = 1))
        var prepared: File? = null
        try {
            val file = ChatAttachmentAudioPreparer.prepare(context, Uri.fromFile(source))
            prepared = file
            assertEquals(context.filesDir.resolve("chat_attachments"), file.parentFile)
            assertTrue(ChatAttachmentAudioPreparer.isPreparedFile(file))
            assertEquals(source.name, ChatAttachmentAudioPreparer.displayName(file))

            val wav = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(1, wav.getShort(20).toInt())
            assertEquals(1, wav.getShort(22).toInt())
            assertEquals(16_000, wav.getInt(24))
            assertEquals(16, wav.getShort(34).toInt())
            assertEquals(32_000, wav.getInt(40))
            assertEquals(32_044, wav.capacity())
            assertEquals(8_000, wav.getShort(44).toInt())
            assertEquals(8_000, wav.getShort(wav.capacity() - 2).toInt())
        } finally {
            prepared?.delete()
            source.delete()
        }
    }

    @Test
    fun overlongAudioDoesNotLeaveAnAttachment() = runBlocking {
        val directory = context.filesDir.resolve("chat_attachments")
        val before = directory.listFiles()?.toSet().orEmpty()
        val source = File.createTempFile("overlong_audio_", ".wav", context.cacheDir)
        source.writeBytes(stereoWav(sampleRate = 8_000, seconds = ChatAttachmentAudioPreparer.MAX_DURATION_SECONDS + 1))
        try {
            val failure = runCatching { ChatAttachmentAudioPreparer.prepare(context, Uri.fromFile(source)) }
                .exceptionOrNull()
            assertTrue(failure is ChatAttachmentAudioPreparer.InvalidAttachmentException)
            assertEquals(before, directory.listFiles()?.toSet().orEmpty())
        } finally {
            source.delete()
        }
    }

    @Test
    fun mp4AacIsDecodedAndKeptInTimeOrderInThePreparedWav() = runBlocking {
        withPreparedMp4("chat-video-audio-test.mp4") { video ->
            val file = requireNotNull(ChatAttachmentAudioPreparer.prepareVideoAudio(context, video))
            try {
                assertEquals(video.parentFile, file.parentFile)
                assertTrue(ChatAttachmentAudioPreparer.isPreparedFile(file))
                val wav = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(1, wav.getShort(20).toInt())
                assertEquals(1, wav.getShort(22).toInt())
                assertEquals(16_000, wav.getInt(24))
                assertEquals(16, wav.getShort(34).toInt())
                assertEquals(wav.capacity() - 44, wav.getInt(40))
                assertTrue(wav.getInt(40) in 120_000..132_000)

                assertTrue(meanAmplitude(wav, 200, 300) < 100)
                assertTrue(meanAmplitude(wav, 900, 1_100) > 2_000)
                assertTrue(meanAmplitude(wav, 1_900, 2_100) < 100)
                assertTrue(meanAmplitude(wav, 2_900, 3_100) > 2_000)
            } finally {
                file.delete()
            }
            assertTrue(video.isFile)
        }
    }

    @Test
    fun mp4WithoutAnAudioTrackProducesNoWav() = runBlocking {
        withPreparedMp4("chat-video-test.mp4") { video ->
            val before = video.parentFile?.listFiles()?.toSet().orEmpty()
            assertNull(ChatAttachmentAudioPreparer.prepareVideoAudio(context, video))
            assertEquals(before, video.parentFile?.listFiles()?.toSet().orEmpty())
        }
    }

    private suspend fun withPreparedMp4(asset: String, test: suspend (File) -> Unit) {
        val source = File.createTempFile("video_audio_test_", ".mp4", context.cacheDir)
        try {
            InstrumentationRegistry.getInstrumentation().context.assets.open(asset).use { input ->
                source.outputStream().use { output -> input.copyTo(output) }
            }
            val video = ChatAttachmentVideoPreparer.prepare(context, Uri.fromFile(source))
            try {
                test(video)
            } finally {
                video.delete()
            }
        } finally {
            source.delete()
        }
    }

    private fun meanAmplitude(wav: ByteBuffer, startMs: Int, endMs: Int): Int {
        val frames = startMs * 16 until endMs * 16
        return frames.sumOf { index -> abs(wav.getShort(44 + index * 2).toInt()) } / frames.count()
    }

    private fun stereoWav(sampleRate: Int, seconds: Int): ByteArray {
        val frames = sampleRate * seconds
        val size = frames * 4
        val wav = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size)
            .put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(2).putInt(sampleRate).putInt(sampleRate * 4)
            .putShort(4).putShort(16)
            .put("data".toByteArray()).putInt(size)
        repeat(frames) {
            wav.putShort(12_000).putShort(4_000)
        }
        return wav.array()
    }
}
