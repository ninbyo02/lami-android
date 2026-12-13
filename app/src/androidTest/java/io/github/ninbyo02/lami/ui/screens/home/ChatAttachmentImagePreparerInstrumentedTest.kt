package io.github.ninbyo02.lami.ui.screens.home

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.util.ChatAttachmentImagePreparer
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAttachmentImagePreparerInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun audioOnlyLiveTurnNeedsNoCapturedImagesOrAttachmentFiles() = runBlocking {
        val directory = File(context.filesDir, "chat_attachments")
        val existed = directory.exists()
        val before = directory.listFiles()?.toSet().orEmpty()

        assertTrue(ChatAttachmentImagePreparer.saveCapturedJpegs(context, emptyList()).isEmpty())

        assertEquals(existed, directory.exists())
        assertEquals(before, directory.listFiles()?.toSet().orEmpty())
    }

    @Test
    fun capturedImageFailureStillRejectsEmptyBytesAndRemovesPartialFiles() = runBlocking {
        val directory = File(context.filesDir, "chat_attachments")
        val before = directory.listFiles()?.toSet().orEmpty()
        val failure = runCatching {
            ChatAttachmentImagePreparer.saveCapturedJpegs(context, listOf(byteArrayOf(1, 2, 3), byteArrayOf()))
        }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
        assertEquals(before, directory.listFiles()?.toSet().orEmpty())
        val tooMany = runCatching {
            ChatAttachmentImagePreparer.saveCapturedJpegs(context,
                List(ChatAttachmentImagePreparer.MAX_ATTACHMENTS + 1) { byteArrayOf(1) })
        }
        assertTrue(tooMany.exceptionOrNull() is IllegalArgumentException)
        assertEquals(before, directory.listFiles()?.toSet().orEmpty())
    }

    @Test
    fun imageIsNormalizedAndSavedOutsideEvictableCache() = runBlocking {
        val source = File.createTempFile("image_source_", ".png", context.cacheDir)
        val bitmap = Bitmap.createBitmap(2048, 1024, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.RED)
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        var prepared = emptyList<File>()
        try {
            prepared = ChatAttachmentImagePreparer.prepare(context, listOf(Uri.fromFile(source)), persistent = true)
            val file = prepared.single()
            assertEquals(File(context.filesDir, "chat_attachments"), file.parentFile)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            assertEquals(1280, bounds.outWidth)
            assertEquals(640, bounds.outHeight)
            assertEquals("image/jpeg", bounds.outMimeType)
            assertEquals(file.absolutePath, (NpuImageInputPolicy.contents("look", listOf(file.absolutePath)).contents[1]
                as com.google.ai.edge.litertlm.Content.ImageFile).absolutePath)
        } finally {
            prepared.forEach(File::delete)
            source.delete()
        }
    }

    @Test
    fun partialAttachmentFailureLeavesNoNewSavedFiles() = runBlocking {
        val directory = File(context.filesDir, "chat_attachments")
        val before = directory.listFiles()?.toSet().orEmpty()
        val source = File.createTempFile("valid_source_", ".png", context.cacheDir)
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        try {
            val failure = runCatching {
                ChatAttachmentImagePreparer.prepare(
                    context,
                    listOf(Uri.fromFile(source), Uri.fromFile(File(context.cacheDir, "missing_image"))),
                    persistent = true,
                )
            }
            assertTrue(failure.isFailure)
            assertEquals(before, directory.listFiles()?.toSet().orEmpty())
            assertFalse(File(context.cacheDir, "missing_image").exists())
        } finally {
            source.delete()
        }
    }
}
