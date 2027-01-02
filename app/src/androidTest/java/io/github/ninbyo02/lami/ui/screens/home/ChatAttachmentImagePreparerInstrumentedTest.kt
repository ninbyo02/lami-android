package io.github.ninbyo02.lami.ui.screens.home

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.util.ChatAttachmentImagePreparer
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    @Test
    fun cancellationWhilePreparingSecondImageRemovesFirstSavedImage() = runBlocking {
        withIsolatedImage { imageContext, source, directory ->
            val savedBeforeCancellation = CompletableDeferred<Int>()
            val preparation = async {
                val job = coroutineContext.job
                val cancellingContext = object : ContextWrapper(imageContext) {
                    private var decodeRequests = 0

                    override fun getContentResolver(): ContentResolver {
                        if (++decodeRequests == 2) {
                            savedBeforeCancellation.complete(directory.listFiles().orEmpty().count { it.length() > 0 })
                            job.cancel()
                        }
                        return super.getContentResolver()
                    }
                }
                ChatAttachmentImagePreparer.prepare(cancellingContext, listOf(source, source), persistent = true)
            }

            val failure = runCatching { preparation.await() }.exceptionOrNull()
            assertTrue("Expected cancellation, got $failure", failure is CancellationException)
            assertEquals(1, withTimeout(10_000) { savedBeforeCancellation.await() })
            assertEquals(emptyList<File>(), directory.listFiles().orEmpty().toList())
        }
    }

    @Test
    fun cancellationOnReturnToCallerRemovesSavedImage() = runBlocking {
        withIsolatedImage { imageContext, source, directory ->
            val allowDecode = CountDownLatch(1)
            val gatedContext = object : ContextWrapper(imageContext) {
                override fun getContentResolver(): ContentResolver {
                    check(allowDecode.await(10, TimeUnit.SECONDS)) { "Image preparation did not suspend" }
                    return super.getContentResolver()
                }
            }
            val savedBeforeCancellation = CompletableDeferred<Int>()
            val callerDispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    // UNDISPATCHED starts the caller inline, so the first dispatch returns the IO result.
                    if (savedBeforeCancellation.complete(directory.listFiles().orEmpty().count { it.length() > 0 })) {
                        context.job.cancel()
                    }
                    Dispatchers.Default.dispatch(context, block)
                }
            }
            var delivered = false
            val preparation = async(callerDispatcher, start = CoroutineStart.UNDISPATCHED) {
                ChatAttachmentImagePreparer.prepare(gatedContext, listOf(source), persistent = true)
                delivered = true
            }
            allowDecode.countDown()

            val failure = runCatching { preparation.await() }.exceptionOrNull()
            assertTrue("Expected cancellation, got $failure", failure is CancellationException)
            assertEquals(1, withTimeout(10_000) { savedBeforeCancellation.await() })
            assertFalse(delivered)
            assertEquals(emptyList<File>(), directory.listFiles().orEmpty().toList())
        }
    }

    private suspend fun withIsolatedImage(
        test: suspend CoroutineScope.(Context, Uri, File) -> Unit,
    ) {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "attachment-cancellation-").toFile()
        try {
            val imageContext = object : ContextWrapper(context) {
                override fun getFilesDir(): File = root
            }
            val source = File(root, "source.png")
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            try {
                source.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
            coroutineScope { test(imageContext, Uri.fromFile(source), File(root, "chat_attachments")) }
        } finally {
            root.deleteRecursively()
        }
    }
}
