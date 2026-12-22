package io.github.ninbyo02.lami.util

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChatAttachmentAudioSourceInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val uri = Uri.parse("content://audio-source-test/source.wav")
    private lateinit var root: File
    private lateinit var cacheDirectory: File
    private lateinit var filesDirectory: File
    private var wakeLock: PowerManager.WakeLock? = null

    @Before
    fun setUp() {
        root = File.createTempFile("audio-attachment-test-", null, context.cacheDir)
        check(root.delete() && root.mkdir())
        cacheDirectory = root.resolve("cache").apply { check(mkdir()) }
        filesDirectory = root.resolve("files").apply { check(mkdir()) }
        // Instrumentation can run with the screen off. Keep the CPU awake while
        // exercising cancellation deadlines on a physical device.
        wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LAMI:AudioSourceTest")
            .apply { acquire(60_000L) }
    }

    @After
    fun tearDown() {
        try {
            if (::root.isInitialized) root.deleteRecursively()
        } finally {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        }
    }

    @Test
    fun unknownLengthPipeProducesAValidAttachmentAndDeletesItsCache() = runBlocking {
        val wave = monoWav()
        val (read, write) = ParcelFileDescriptor.createPipe()
        val source = contentContext { AssetFileDescriptor(read, 0, AssetFileDescriptor.UNKNOWN_LENGTH) }
        val producer = launch(Dispatchers.IO) {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(wave) }
        }
        try {
            val prepared = ChatAttachmentAudioPreparer.prepare(source, uri)

            assertArrayEquals(wave, prepared.readBytes())
            assertEquals("source.wav", ChatAttachmentAudioPreparer.displayName(prepared))
            assertTrue(cacheDirectory.listFiles().orEmpty().isEmpty())
            assertFalse(read.fileDescriptor.valid())
        } finally {
            read.close()
            write.close()
            producer.join()
        }
    }

    @Test
    fun seekableAssetWithAnOffsetStillProducesAValidAttachment() = runBlocking {
        val wave = monoWav()
        val sourceFile = root.resolve("asset")
        val prefix = ByteArray(127)
        sourceFile.writeBytes(prefix + wave)
        val source = contentContext {
            AssetFileDescriptor(
                ParcelFileDescriptor.open(sourceFile, ParcelFileDescriptor.MODE_READ_ONLY),
                prefix.size.toLong(),
                wave.size.toLong(),
            )
        }

        val prepared = ChatAttachmentAudioPreparer.prepare(source, uri)

        assertArrayEquals(wave, prepared.readBytes())
        assertTrue(cacheDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun oversizedPipeDeletesThePartialCacheAndCreatesNoAttachment() = runBlocking {
        val (read, write) = ParcelFileDescriptor.createPipe()
        val source = contentContext { AssetFileDescriptor(read, 0, AssetFileDescriptor.UNKNOWN_LENGTH) }
        val producer = launch(Dispatchers.IO) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { output ->
                    val chunk = ByteArray(64 * 1024)
                    repeat(ChatAttachmentAudioPreparer.MAX_CACHED_SOURCE_BYTES / chunk.size + 1) {
                        output.write(chunk)
                    }
                }
            } catch (_: IOException) {
                // The consumer closes the pipe as soon as the byte limit is exceeded.
            }
        }
        try {
            val failure = runCatching { ChatAttachmentAudioPreparer.prepare(source, uri) }.exceptionOrNull()

            assertTrue(failure is ChatAttachmentAudioPreparer.InvalidAttachmentException)
            assertEquals("音声の一時読み込みは 64 MB 以下にしてください", failure?.message)
            assertNoFiles()
            assertFalse(read.fileDescriptor.valid())
        } finally {
            read.close()
            write.close()
            producer.join()
        }
    }

    @Test
    fun cancellationWhileThePipeIsBlockedClosesTheDescriptorAndDeletesTheCache() = runBlocking {
        val (read, write) = ParcelFileDescriptor.createPipe()
        val source = contentContext { AssetFileDescriptor(read, 0, AssetFileDescriptor.UNKNOWN_LENGTH) }
        val request = async { ChatAttachmentAudioPreparer.prepare(source, uri) }
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { output ->
                output.write(ByteArray(1024))
                awaitPartialCache()
                // Keep the producer open without sending more bytes or EOF.
                request.cancel()
                withTimeout(5_000) { request.join() }

                assertTrue(request.isCancelled)
                assertFalse(read.fileDescriptor.valid())
                assertNoFiles()
            }
        } finally {
            read.close()
            write.close()
        }
    }

    @Test
    fun sourceTimeoutInterruptsABlockedPipeAndDeletesTheCache() = runBlocking {
        val (read, write) = ParcelFileDescriptor.createPipe()
        val source = contentContext { AssetFileDescriptor(read, 0, AssetFileDescriptor.UNKNOWN_LENGTH) }
        val request = async { runCatching { ChatAttachmentAudioPreparer.prepare(source, uri) } }
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { output ->
                output.write(ByteArray(1024))
                awaitPartialCache()
                val failure = withTimeout(45_000) { request.await().exceptionOrNull() }

                assertTrue(failure is ChatAttachmentAudioPreparer.InvalidAttachmentException)
                assertEquals("音声の読み込みがタイムアウトしました", failure?.message)
                assertFalse(read.fileDescriptor.valid())
                assertNoFiles()
            }
        } finally {
            read.close()
            write.close()
        }
    }

    @Test
    fun cancellationSignalsTheProviderAndClosesADescriptorReturnedAfterCancellation() = runBlocking {
        val openStarted = CountDownLatch(1)
        val openReleased = CountDownLatch(1)
        val signalReceived = CountDownLatch(1)
        val file = root.resolve("late.wav").apply { writeBytes(monoWav()) }
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val source = contentContext { signal ->
            requireNotNull(signal).setOnCancelListener { signalReceived.countDown() }
            openStarted.countDown()
            // Deliberately ignore the cancellation signal until the test releases us.
            check(openReleased.await(10, TimeUnit.SECONDS))
            AssetFileDescriptor(descriptor, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        }
        val request = async { ChatAttachmentAudioPreparer.prepare(source, uri) }
        try {
            withTimeout(5_000) { while (openStarted.count != 0L) delay(10) }
            request.cancel()
            withTimeout(5_000) { request.join() }

            assertTrue(request.isCancelled)
            assertTrue(signalReceived.await(1, TimeUnit.SECONDS))
            assertNoFiles()

            openReleased.countDown()
            withTimeout(5_000) { while (descriptor.fileDescriptor.valid()) delay(10) }
            assertNoFiles()
        } finally {
            openReleased.countDown()
            descriptor.close()
        }
    }

    private suspend fun awaitPartialCache() {
        withTimeout(5_000) {
            while (cacheDirectory.listFiles().orEmpty().none { it.length() > 0 }) delay(10)
        }
    }

    private fun assertNoFiles() {
        assertTrue(cacheDirectory.listFiles().orEmpty().isEmpty())
        assertTrue(filesDirectory.resolve("chat_attachments").listFiles().orEmpty().isEmpty())
    }

    private fun contentContext(open: (CancellationSignal?) -> AssetFileDescriptor): Context {
        val provider = object : ContentProvider() {
            override fun onCreate(): Boolean = true

            override fun openAssetFile(uri: Uri, mode: String, signal: CancellationSignal?): AssetFileDescriptor =
                open(signal)

            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?,
            ): Cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
                addRow(arrayOf("source.wav"))
            }

            override fun getType(uri: Uri): String = "audio/wav"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(
                uri: Uri,
                values: ContentValues?,
                selection: String?,
                selectionArgs: Array<out String>?,
            ): Int = error("Read only")

            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
                error("Read only")
        }
        val resolver = ContentResolver.wrap(provider)
        return object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver = resolver
            override fun getCacheDir(): File = cacheDirectory
            override fun getFilesDir(): File = filesDirectory
        }
    }

    private fun monoWav(): ByteArray {
        val size = 16_000 * 2
        val wav = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size)
            .put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(16_000).putInt(32_000)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(size)
        repeat(16_000) { wav.putShort(2_000) }
        return wav.array()
    }
}
