package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.viewmodels.VIDEO_PROBE_PROMPT
import io.github.ninbyo02.lami.viewmodels.VideoAudioProbeSample
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVideoCheckInstrumentedTest {
    private val context = IsolatedVideoCheckContext(InstrumentationRegistry.getInstrumentation().targetContext)
    private val attachmentDirectory = context.filesDir.resolve("chat_attachments")

    @After
    fun cleanUp() = context.cleanUp()

    @Test
    fun checksBothSequencesAndRemembersOnlyTheCheckedConfiguration() = runBlocking {
        val generator = LocalVideoCheck(context)
        val sequences = mutableListOf<Pair<String, String>>()
        assertFalse(generator.hasPassed("configured-model"))

        val result = generator.run("configured-model") { prompt, files ->
            assertTrue(prompt.startsWith(VIDEO_PROBE_PROMPT))
            assertTrue(prompt.contains("0.40秒"))
            assertTrue(prompt.contains("3.60秒"))
            assertEquals(5, files.size)
            assertTrue(files.all { it.parentFile == attachmentDirectory.canonicalFile && it.isFile && it.extension == "jpg" })
            val sequence = centerColor(files.first()) to centerColor(files.last())
            sequences += sequence
            if (sequence.first == "blue") "A" else "B"
        }

        assertEquals(LocalVideoCheckResult.Passed, result)
        assertEquals(listOf("blue" to "red", "red" to "blue"), sequences)
        assertTrue(LocalVideoCheck(context).hasPassed("configured-model"))
        assertFalse(LocalVideoCheck(context).hasPassed("different-model"))
        assertFalse(LocalVideoCheck(context).hasPassed(null))
        assertNoProbeAttachments()
    }

    @Test
    fun firstSampleAloneCannotEstablishVideoSupport() = runBlocking {
        var calls = 0
        val check = LocalVideoCheck(context)
        val result = check.run("unverified-model") { _, _ ->
            calls++
            "A"
        }

        assertEquals(2, calls)
        assertTrue(result is LocalVideoCheckResult.Failed)
        assertFalse(check.hasPassed("unverified-model"))
        assertNoProbeAttachments()
    }

    @Test
    fun audioCheckExtractsASoundtrackWithoutMarkingThePictureVerified() = runBlocking {
        val check = LocalVideoCheck(context)
        val config = LocalVideoCheckConfiguration("fixture", "CPU", File.createTempFile("model-", ".gguf", context.cacheDir),
            audioBackend = "CPU")
        val key = try {
            config.model.writeText("model")
            checkNotNull(config.audioStorageKey()).also { audioKey ->
                val result = check.runAudio(audioKey) { prompt, images, audio ->
                    assertTrue(prompt.startsWith(VideoAudioProbeSample.prompt))
                    assertTrue(prompt.contains("音声入力はこの動画の音声トラックです"))
                    assertTrue(images.isNotEmpty() && images.all { it.isFile })
                    assertEquals("RIFF", audio.inputStream().use { String(it.readNBytes(4), Charsets.US_ASCII) })
                    assertTrue(audio.length() > 44)
                    "Copper lantern."
                }
                assertEquals(LocalVideoCheckResult.Passed, result)
                assertFalse(check.hasPassed(config.storageKey()))
            }
        } finally {
            config.model.delete()
        }
        assertTrue(check.hasPassed(key))
        assertNoProbeAttachments()
    }

    @Test
    fun cancelledAndFailedGenerationBothRemoveProbeAttachments() = runBlocking {
        val check = LocalVideoCheck(context)
        val generatorStarted = CompletableDeferred<Unit>()
        val pending = launch {
            check.run("cancelled-model") { _, _ ->
                generatorStarted.complete(Unit)
                awaitCancellation()
            }
            error("Cancellation must reach the caller")
        }
        generatorStarted.await()
        pending.cancelAndJoin()
        assertFalse(check.hasPassed("cancelled-model"))
        assertNoProbeAttachments()

        val result = check.run("failed-model") { _, _ -> error("private path") }
        assertEquals(LocalVideoCheckResult.Failed("ローカル推論で動画を確認できませんでした"), result)
        assertFalse(check.hasPassed("failed-model"))
        assertNoProbeAttachments()
    }

    private fun assertNoProbeAttachments() {
        assertTrue(attachmentDirectory.listFiles().orEmpty().isEmpty())
    }

    private fun centerColor(file: File): String {
        val bitmap = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        return try {
            val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
            if (Color.red(pixel) > Color.blue(pixel)) "red" else "blue"
        } finally {
            bitmap.recycle()
        }
    }

    private class IsolatedVideoCheckContext(base: Context) : ContextWrapper(base) {
        private val namespace = "video_check_${UUID.randomUUID()}"
        private val files = File(base.cacheDir, namespace).apply { mkdirs() }
        private val preferenceNames = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val testName = "${namespace}_$name"
            preferenceNames += testName
            return baseContext.getSharedPreferences(testName, mode)
        }

        fun cleanUp() {
            preferenceNames.forEach { baseContext.deleteSharedPreferences(it) }
            files.deleteRecursively()
        }
    }
}
