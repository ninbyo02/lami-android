package io.github.ninbyo02.lami.ui.screens.home

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.util.ChatAttachmentAudioPreparer
import io.github.ninbyo02.lami.util.ChatAttachmentVideoPreparer
import io.github.ninbyo02.lami.util.LocalChatVideoFrame
import io.github.ninbyo02.lami.util.LocalChatVideoPreparer
import io.github.ninbyo02.lami.util.RemoteChatAttachments
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteChatAttachmentsInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val attachmentDirectory = context.filesDir.resolve("chat_attachments")

    @Test
    fun combinedAttachmentsSaveTheSameBytesSentToTheServer() = runBlocking {
        val image = createImage()
        val audio = File.createTempFile("remote_audio_", ".wav", context.cacheDir).apply { writeBytes(wav()) }
        var prepared: RemoteChatAttachments? = null
        try {
            val attachments = RemoteChatAttachments.prepare(context, listOf(Uri.fromFile(image)), Uri.fromFile(audio))
            prepared = attachments
            val (savedImage, savedAudio) = attachments.savedUriStrings.map { File(URI(it)) }
            assertEquals(attachmentDirectory, savedImage.parentFile)
            assertEquals(attachmentDirectory, savedAudio.parentFile)
            assertEquals(attachments.audioFile, savedAudio)
            assertEquals("jpg", savedImage.extension)
            assertArrayEquals(savedImage.readBytes(), Base64.decode(attachments.base64Images.single(), Base64.NO_WRAP))
            assertArrayEquals(savedAudio.readBytes(), Base64.decode(requireNotNull(attachments.base64Audio), Base64.NO_WRAP))
            attachments.delete()
            assertFalse(savedImage.exists())
            assertFalse(savedAudio.exists())
        } finally {
            prepared?.delete()
            image.delete()
            audio.delete()
        }
    }

    @Test
    fun invalidAudioRollsBackTheAlreadyPreparedImage() = runBlocking {
        val before = attachmentDirectory.listFiles()?.toSet().orEmpty()
        val image = createImage()
        val audio = File.createTempFile("invalid_audio_", ".wav", context.cacheDir).apply { writeText("not a WAV") }
        try {
            val failure = runCatching {
                RemoteChatAttachments.prepare(context, listOf(Uri.fromFile(image)), Uri.fromFile(audio))
            }.exceptionOrNull()
            assertTrue(failure is ChatAttachmentAudioPreparer.InvalidAttachmentException)
            assertEquals(before, attachmentDirectory.listFiles()?.toSet().orEmpty())
        } finally {
            image.delete()
            audio.delete()
        }
    }

    @Test
    fun mp4AttachmentSavesTheSameBytesSentToTheServer() = runBlocking {
        val source = File.createTempFile("remote_video_", ".mp4", context.cacheDir)
        val videoBytes = InstrumentationRegistry.getInstrumentation().context.assets
            .open("chat-video-test.mp4").use { it.readBytes() }
        source.writeBytes(videoBytes)
        var prepared: RemoteChatAttachments? = null
        try {
            val attachments = RemoteChatAttachments.prepare(
                context,
                imageUris = emptyList(),
                audioUri = null,
                videoUri = Uri.fromFile(source),
            )
            prepared = attachments
            val savedVideo = File(URI(attachments.savedUriStrings.single()))
            assertEquals(attachmentDirectory, savedVideo.parentFile)
            assertEquals(savedVideo, attachments.videoFile)
            assertEquals(source.name, ChatAttachmentVideoPreparer.displayName(savedVideo))
            assertTrue(isChatVideo(Uri.fromFile(savedVideo)))
            assertArrayEquals(videoBytes, savedVideo.readBytes())
            assertArrayEquals(videoBytes, Base64.decode(requireNotNull(attachments.base64Video), Base64.NO_WRAP))
            attachments.delete()
            assertFalse(savedVideo.exists())
        } finally {
            prepared?.delete()
            source.delete()
        }
    }

    @Test
    fun localVideoFramesFollowTheVideoTimelineAndCanBeDiscarded() = runBlocking {
        val source = File.createTempFile("local_video_", ".mp4", context.cacheDir)
        InstrumentationRegistry.getInstrumentation().context.assets.open("chat-video-test.mp4").use { input ->
            source.outputStream().use { output -> input.copyTo(output) }
        }
        var prepared: File? = null
        var frames = emptyList<LocalChatVideoFrame>()
        try {
            val video = ChatAttachmentVideoPreparer.prepare(context, Uri.fromFile(source))
            prepared = video
            frames = LocalChatVideoPreparer.prepare(context, video, maxFrames = 2)
            assertEquals(listOf(1_000L, 3_000L), frames.map { it.timestampMs })
            assertEquals(attachmentDirectory.canonicalFile, frames.first().file.parentFile)
            val (first, second) = frames.map { frame ->
                val bitmap = requireNotNull(BitmapFactory.decodeFile(frame.file.absolutePath))
                try {
                    bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                } finally {
                    bitmap.recycle()
                }
            }
            assertTrue(Color.red(first) > Color.blue(first))
            assertTrue(Color.blue(second) > Color.red(second))
            LocalChatVideoPreparer.deleteFrames(frames)
            assertTrue(frames.none { it.file.exists() })
            assertTrue(video.isFile)
        } finally {
            LocalChatVideoPreparer.deleteFrames(frames)
            prepared?.delete()
            source.delete()
        }
    }

    @Test
    fun invalidAndOversizedVideoDoNotLeaveAttachments() = runBlocking {
        val before = attachmentDirectory.listFiles()?.toSet().orEmpty()
        val image = createImage()
        val video = File.createTempFile("invalid_video_", ".mp4", context.cacheDir)
        try {
            video.writeText("renamed file")
            val invalid = runCatching {
                RemoteChatAttachments.prepare(context, listOf(Uri.fromFile(image)), null, Uri.fromFile(video))
            }.exceptionOrNull()
            assertTrue(invalid is ChatAttachmentVideoPreparer.InvalidAttachmentException)
            assertEquals(before, attachmentDirectory.listFiles()?.toSet().orEmpty())

            RandomAccessFile(video, "rw").use { it.setLength(ChatAttachmentVideoPreparer.MAX_BYTES + 1L) }
            val oversized = runCatching {
                ChatAttachmentVideoPreparer.prepare(context, Uri.fromFile(video))
            }.exceptionOrNull()
            assertTrue(oversized is ChatAttachmentVideoPreparer.InvalidAttachmentException)
            assertEquals(before, attachmentDirectory.listFiles()?.toSet().orEmpty())
        } finally {
            image.delete()
            video.delete()
        }
    }

    private fun createImage(): File {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        return try {
            File.createTempFile("remote_image_", ".png", context.cacheDir).apply {
                outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun wav(): ByteArray {
        val sampleRate = 16_000
        val frames = sampleRate / 10
        val size = frames * 2
        val bytes = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size)
            .put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2)
            .putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(size)
        repeat(frames) { bytes.putShort(2_000) }
        return bytes.array()
    }
}
