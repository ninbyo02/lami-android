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
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidLocalModelStoreInstrumentedTest {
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
                withTimeout(5_000) {
                    while (models.listFiles().orEmpty().none { directory ->
                            directory.name.startsWith(".tmp-") && directory.resolve(encoder).length() > 0
                        }
                    ) {
                        delay(10)
                    }
                }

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

    private fun importContext(app: Context, root: File, descriptor: ParcelFileDescriptor): Context {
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

            override fun openAssetFile(uri: Uri, mode: String, signal: CancellationSignal?): AssetFileDescriptor {
                assertEquals(
                    ReazonSpeechModel.manifest.filesByRole.getValue(ModelFileRole.ENCODER).relativePath,
                    uri.lastPathSegment,
                )
                return AssetFileDescriptor(descriptor, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            }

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
