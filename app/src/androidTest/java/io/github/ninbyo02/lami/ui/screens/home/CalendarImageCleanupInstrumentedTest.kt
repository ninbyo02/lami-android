package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.skills.calendar.CalendarImageReader
import io.github.ninbyo02.lami.util.recognizeJapaneseTextOwned
import java.io.File
import java.net.URI
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CalendarImageCleanupInstrumentedTest {
    private lateinit var root: File
    private lateinit var context: Context
    private val sources get() = context.cacheDir.resolve("calendar-ocr-sources")
    private val previews get() = context.cacheDir.resolve("calendar-name-previews")
    private val history get() = context.filesDir.resolve("chat_attachments")

    @Before fun setUp() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        root = Files.createTempDirectory(target.cacheDir.toPath(), "calendar-image-cleanup-").toFile()
        val cache = root.resolve("cache").apply { mkdirs() }
        val files = root.resolve("files").apply { mkdirs() }
        context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = cache
            override fun getFilesDir(): File = files
        }
    }

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun receipt(facilityName: String? = null): File {
        val file = File.createTempFile("receipt_", ".png", root)
        val bitmap = createCalendarComposerTestBitmap(facilityName)
        try {
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private fun assertNoTemporaryImages() {
        assertTrue(sources.listFiles().orEmpty().isEmpty())
        assertTrue(previews.listFiles().orEmpty().isEmpty())
    }

    @Test fun multipleReceiptsKeepOnePreviewAndPromoteLosslessHistoryImages() = runBlocking {
        val originals = listOf(receipt("さくらクリニック"), receipt("みどりクリニック"))
        val input = CalendarImageReader(context).prepare("カレンダーに登録して", originals.map(Uri::fromFile))
        try {
            assertTrue(input.draft.facilityCandidates.toString(), input.draft.facilityReviewRequired)
            val preview = File(URI(requireNotNull(input.facilityPreviewUri)))
            assertEquals(listOf(preview), previews.listFiles().orEmpty().toList())
            assertEquals(2, sources.listFiles().orEmpty().size)
            assertTrue(history.listFiles().orEmpty().isEmpty())
            val sourceBytes = input.imageUris.map { File(URI(it)).readBytes() }

            input.prepareHistoryAttachments()
            assertTrue(sources.listFiles().orEmpty().isEmpty())
            val attachments = input.imageUris.map { File(URI(it)) }
            assertEquals(2, attachments.size)
            attachments.zip(sourceBytes).forEach { (file, bytes) ->
                assertEquals(history, file.parentFile)
                assertArrayEquals(bytes, file.readBytes())
            }
            input.markHistoryCommitted()
            input.releaseImages()
            assertNoTemporaryImages()
            assertTrue(attachments.all { it.isFile })
            assertTrue(originals.all { it.isFile })
        } finally {
            input.releaseImages()
        }
    }

    @Test fun receiptsWithoutFacilityNamesDiscardEveryCrop() = runBlocking {
        val original = receipt()
        val input = CalendarImageReader(context).prepare("カレンダーに登録して", listOf(Uri.fromFile(original)))
        try {
            assertTrue(input.draft.facilityCandidates.isEmpty())
            assertNull(input.facilityPreviewUri)
            assertTrue(previews.listFiles().orEmpty().isEmpty())
            assertEquals(1, sources.listFiles().orEmpty().size)
        } finally {
            input.releaseImages()
        }
        assertNoTemporaryImages()
        assertTrue(history.listFiles().orEmpty().isEmpty())
        assertTrue(original.isFile)
    }

    @Test fun invalidLaterImageRemovesPreviouslyPreparedCopies() = runBlocking {
        val valid = receipt("さくらクリニック")
        val invalid = root.resolve("invalid.png").apply { writeText("invalid image") }
        val result = runCatching {
            CalendarImageReader(context).prepare("カレンダーに登録して", listOf(Uri.fromFile(valid), Uri.fromFile(invalid)))
        }
        result.getOrNull()?.releaseImages()
        assertTrue(result.isFailure)
        assertNoTemporaryImages()
        assertTrue(history.listFiles().orEmpty().isEmpty())
        assertTrue(valid.isFile)
        assertTrue(invalid.isFile)
    }

    @Test fun cancellationDuringEnlargedOcrRemovesEveryOwnedFile() = runBlocking {
        val original = receipt("さくらクリニック")
        val entered = CompletableDeferred<Unit>()
        var recognitions = 0
        val reader = CalendarImageReader(context) { bitmap ->
            if (++recognitions == 2) {
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } finally {
                    bitmap.recycle()
                }
            }
            recognizeJapaneseTextOwned(bitmap)
        }
        val job = launch(Dispatchers.Default) {
            reader.prepare("カレンダーに登録して", listOf(Uri.fromFile(original))).releaseImages()
            fail("Cancelled OCR must not deliver a prepared input")
        }
        try {
            withTimeout(60_000) { entered.await() }
            assertEquals(1, sources.listFiles().orEmpty().size)
            assertEquals(1, previews.listFiles().orEmpty().size)
            assertTrue(history.listFiles().orEmpty().isEmpty())
        } finally {
            job.cancelAndJoin()
        }
        assertNoTemporaryImages()
        assertTrue(original.isFile)
    }

    @Test fun enlargedOcrFailureKeepsTheReviewableCropOnlyUntilRelease() = runBlocking {
        val original = receipt("さくらクリニック")
        var recognitions = 0
        val reader = CalendarImageReader(context) { bitmap ->
            if (++recognitions == 2) {
                bitmap.recycle()
                error("Simulated enlarged OCR failure")
            }
            recognizeJapaneseTextOwned(bitmap)
        }
        val input = reader.prepare("カレンダーに登録して", listOf(Uri.fromFile(original)))
        try {
            assertTrue(input.draft.notes.any { it.contains("拡大読み取りができませんでした") })
            assertTrue(File(URI(requireNotNull(input.facilityPreviewUri))).isFile)
        } finally {
            input.releaseImages()
        }
        assertNoTemporaryImages()
        assertTrue(history.listFiles().orEmpty().isEmpty())
    }

    @Test fun staleCacheImagesAreReclaimedWithoutRemovingActiveReviewFilesOrHistory() = runBlocking {
        val oldSource = sources.apply { mkdirs() }.resolve("old.png").apply { writeText("stale") }
        val oldPreview = previews.apply { mkdirs() }.resolve("old.png").apply { writeText("stale") }
        val oldHistory = history.apply { mkdirs() }.resolve("att_existing.png").apply { writeText("history") }
        val reader = CalendarImageReader(context)
        val first = reader.prepare("カレンダーに登録して", listOf(Uri.fromFile(receipt("さくらクリニック"))))
        try {
            assertFalse(oldSource.exists())
            assertFalse(oldPreview.exists())
            val activeSource = File(URI(first.imageUris.single()))
            val activePreview = File(URI(requireNotNull(first.facilityPreviewUri)))
            val second = reader.prepare("カレンダーに登録して", listOf(Uri.fromFile(receipt("みどりクリニック"))))
            try {
                assertTrue(activeSource.isFile)
                assertTrue(activePreview.isFile)
            } finally {
                second.releaseImages()
            }
            assertTrue(activeSource.isFile)
            assertTrue(activePreview.isFile)
        } finally {
            first.releaseImages()
        }
        assertNoTemporaryImages()
        assertEquals("history", oldHistory.readText())
    }
}
