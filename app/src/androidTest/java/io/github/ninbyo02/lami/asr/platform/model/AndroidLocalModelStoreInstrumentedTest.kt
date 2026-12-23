package io.github.ninbyo02.lami.asr.platform.model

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
import android.provider.OpenableColumns
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.asr.PrivacyLocalAsrController
import io.github.ninbyo02.lami.asr.foundation.asr.AsrEngine
import io.github.ninbyo02.lami.asr.foundation.asr.AsrSession
import io.github.ninbyo02.lami.asr.foundation.asr.VerifiedModel
import io.github.ninbyo02.lami.asr.foundation.model.ModelFileRole
import io.github.ninbyo02.lami.asr.platform.sherpa.BUNDLED_REAZON_ASSETS
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidLocalModelStoreInstrumentedTest {
    @Test
    fun reimportRepairsInstalledModelUsingBundledVerifiedFiles() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "asr-model-reimport-").toFile()
        try {
            val selected = root.resolve("selected").apply { check(mkdir()) }
            val manifest = ReazonSpeechModel.manifest
            val uris = ReazonSpeechModel.requiredFileNames.map { name ->
                app.assets.open("$BUNDLED_REAZON_ASSETS/$name").use { input ->
                    selected.resolve(name).outputStream().use { output -> input.copyTo(output) }
                }
                Uri.parse("content://asr-model-test/$name")
            }
            val context = importContext(app, root) { uri ->
                val file = selected.resolve(checkNotNull(uri.lastPathSegment))
                AssetFileDescriptor(
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
                    0,
                    file.length(),
                )
            }
            val store = AndroidLocalModelStore(context)
            val model = store.importSelected(uris)
            val encoder = model.fileFor(ModelFileRole.ENCODER).toFile()
            RandomAccessFile(encoder, "rw").use { file ->
                val original = file.readUnsignedByte()
                file.seek(0)
                file.write(original xor 0xff)
            }
            assertFalse(store.isInstalledAndVerified())

            val repaired = store.importSelected(uris)

            assertEquals(manifest.contentFingerprint, repaired.contentFingerprint)
            assertEquals(encoder.toPath(), repaired.fileFor(ModelFileRole.ENCODER))
            assertTrue(store.isInstalledAndVerified())
            val versionDirectory = repaired.fileFor(ModelFileRole.ENCODER).parent.parent.toFile()
            assertEquals(listOf(manifest.contentFingerprint), versionDirectory.list().orEmpty().toList())
            store.removeInstalledModel()
            assertFalse(encoder.exists())
            assertFalse(store.isInstalledAndVerified())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun closingControllerCancelsBlockedModelImportAndRollsBackBeforeReturning() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "asr-model-import-").toFile()
        val (read, write) = ParcelFileDescriptor.createPipe()
        val context = importContext(app, root, read)
        val models = context.noBackupFilesDir.resolve("asr-models")
        val encoder = ReazonSpeechModel.manifest.filesByRole.getValue(ModelFileRole.ENCODER).relativePath
        val uris = ReazonSpeechModel.requiredFileNames.map { name ->
            Uri.parse("content://asr-model-test/$name")
        }
        var openCount = 0
        var closeCount = 0
        val engine = object : AsrEngine {
            override suspend fun open(model: VerifiedModel): AsrSession {
                openCount++
                error("Cancelled import must not open an ASR session")
            }

            override fun close() {
                closeCount++
            }
        }
        val controller = PrivacyLocalAsrController(context, engine = engine)
        val importing = launch(Dispatchers.IO) { controller.importModel(uris) }
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { producer ->
                producer.write(ByteArray(1024))
                awaitTempCopy(models, encoder)

                // Keep the provider's pipe open with no further bytes or EOF. Closing the
                // controller must wake the read and wait for the installer to remove the temp.
                val closing = launch { controller.close() }
                withTimeout(5_000) { closing.join() }

                assertFalse(read.fileDescriptor.valid())
                assertEquals(listOf(".installer.lock"), models.list().orEmpty().toList())
                withTimeout(5_000) { importing.join() }
                assertTrue(importing.isCancelled)
                assertEquals(0, openCount)
                assertEquals(1, closeCount)
            }
        } finally {
            write.close()
            read.close()
            importing.cancelAndJoin()
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun removalWaitsForCancelledRepairOfCorruptModel() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "asr-model-repair-").toFile()
        val (read, write) = ParcelFileDescriptor.createPipe()
        val context = importContext(app, root, read)
        val manifest = ReazonSpeechModel.manifest
        val models = context.noBackupFilesDir.resolve("asr-models")
        val target = models.resolve(manifest.id).resolve(manifest.version).resolve(manifest.contentFingerprint)
        val encoder = manifest.filesByRole.getValue(ModelFileRole.ENCODER).relativePath
        check(target.mkdirs())
        val corrupt = target.resolve(encoder).apply { writeText("corrupt") }
        val store = AndroidLocalModelStore(context)
        val remover = AndroidLocalModelStore(context)
        val staging = File(store.stagingPath).apply { check(mkdirs()) }
        val staged = staging.resolve(encoder).apply { writeText("staged") }
        val uris = ReazonSpeechModel.requiredFileNames.map { name -> Uri.parse("content://asr-model-test/$name") }
        val importing = launch(Dispatchers.IO) { store.importSelected(uris) }
        var removing: Job? = null
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { producer ->
                producer.write(ByteArray(1024))
                awaitTempCopy(models, encoder)
                assertEquals("corrupt", corrupt.readText())

                val started = CompletableDeferred<Unit>()
                val removal = launch(Dispatchers.IO) {
                    started.complete(Unit)
                    remover.removeInstalledModel()
                }
                removing = removal
                withTimeout(5_000) { started.await() }
                assertNull(withTimeoutOrNull(250) { removal.join() })
                assertEquals("corrupt", corrupt.readText())
                assertEquals("staged", staged.readText())

                withTimeout(5_000) {
                    importing.cancelAndJoin()
                    removal.join()
                }
                assertFalse(read.fileDescriptor.valid())
                assertTrue(importing.isCancelled)
                assertFalse(target.exists())
                assertFalse(staging.exists())
                assertEquals(listOf(".installer.lock"), models.list().orEmpty().toList())
            }
        } finally {
            write.close()
            read.close()
            importing.cancelAndJoin()
            removing?.join()
            root.deleteRecursively()
        }
    }

    private suspend fun awaitTempCopy(models: File, encoder: String) {
        withTimeout(5_000) {
            while (models.listFiles().orEmpty().none { directory ->
                    directory.name.startsWith(".tmp-") && directory.resolve(encoder).length() > 0
                }
            ) {
                delay(10)
            }
        }
    }

    private fun importContext(app: Context, root: File, descriptor: ParcelFileDescriptor): Context =
        importContext(app, root) { uri ->
            assertEquals(
                ReazonSpeechModel.manifest.filesByRole.getValue(ModelFileRole.ENCODER).relativePath,
                uri.lastPathSegment,
            )
            AssetFileDescriptor(descriptor, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        }

    private fun importContext(
        app: Context,
        root: File,
        openDocument: (Uri) -> AssetFileDescriptor,
    ): Context {
        val provider = object : ContentProvider() {
            override fun onCreate(): Boolean = true

            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?,
            ): Cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
                addRow(arrayOf(uri.lastPathSegment))
            }

            override fun openAssetFile(uri: Uri, mode: String, signal: CancellationSignal?): AssetFileDescriptor =
                openDocument(uri)

            override fun getType(uri: Uri): String = "application/octet-stream"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
                error("Read only")
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Read only")
        }
        val resolver = ContentResolver.wrap(provider)
        val files = root.resolve("files").apply { check(mkdir()) }
        val noBackup = root.resolve("no-backup").apply { check(mkdir()) }
        return object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getContentResolver(): ContentResolver = resolver
            override fun getDataDir(): File = root
            override fun getFilesDir(): File = files
            override fun getNoBackupFilesDir(): File = noBackup
        }
    }
}
