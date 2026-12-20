package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.net.Uri
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXModelPair
import io.github.ninbyo02.lami.geniex.isGenieXProjectorFor
import io.github.ninbyo02.lami.litert.LiteRtLmModelFixture
import io.github.ninbyo02.lami.npu.Qairt244ModelPathResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalModelImportTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val prefs by lazy { SettingsPreferences(context) }
    private val npuSlot = LocalModelSlot.NpuPreview
    private val genericSlot = LocalModelSlot.GenericFallback

    @Test
    fun switchingFormatsAndSlotsRetainsRegisteredGguf() = runBlocking {
        val liteRt = document(Qairt244ModelPathResolver.CANONICAL_MODEL_BASENAME, byteArrayOf(1))
        LocalModelImport.register(context, prefs, npuSlot, listOf(liteRt)) {}
        val oldPath = requireNotNull(prefs.getValidLocalBaseModelPathOrNull())
        assertTrue(Qairt244ModelPathResolver.isRequiredSm8750ModelPath(oldPath))

        LocalModelImport.register(context, prefs, npuSlot, listOf(document("model.GGUF", gguf()))) {}
        val path = requireNotNull(npuSlot.filePathFlow(prefs).first())
        val model = prefs.genieXModelsFlow.first().getValue(path)
        assertTrue(model.canRequestNpu)
        assertTrue(isValidSavedLocalModelInfo(model.displayName, model.path))
        assertNull(prefs.getValidLocalBaseModelPathOrNull())
        assertFalse(File(oldPath).exists())

        LocalModelImport.select(context, prefs, genericSlot, model)
        LocalModelImport.clear(context, prefs, npuSlot)
        assertNull(npuSlot.filePathFlow(prefs).first())
        assertEquals(path, genericSlot.filePathFlow(prefs).first())
        assertEquals(model, prefs.genieXModelsFlow.first().getValue(path))
        assertTrue(model.modelFile.isFile)
    }

    @Test
    fun sharedGenieXUsesItsOwnSelectionAndPreservesSeparateLiteRtFiles() = runBlocking {
        val npuBody = document(Qairt244ModelPathResolver.CANONICAL_MODEL_BASENAME, byteArrayOf(1))
        val genericBody = document("generic.litertlm", byteArrayOf(2))
        LocalModelImport.register(context, prefs, npuSlot, listOf(npuBody)) {}
        LocalModelImport.register(context, prefs, genericSlot, listOf(genericBody)) {}
        val liteRtBefore = prefs.localModelRoutingSettingsFlow.first()

        val sharedSlot = LocalModelSlot.GenieXShared
        val body = document("weights.gguf", gguf("gemma3n", embeddingLength = 1536))
        val projector = document("mmproj.gguf", gguf("clip", hasImage = true, embeddingLength = 1536))
        LocalModelImport.register(context, prefs, sharedSlot, listOf(body, projector)) {}
        val bothConfigured = prefs.localModelRoutingSettingsFlow.first()
        val sharedModel = requireNotNull(bothConfigured.genieX.shared)
        assertTrue(bothConfigured.genieX.sharedExplicit)
        assertTrue(sharedModel.imageInputSupported)
        assertEquals(liteRtBefore.npuModelPath, bothConfigured.npuModelPath)
        assertEquals(liteRtBefore.genericModelPath, bothConfigured.genericModelPath)
        assertTrue(runCatching { LocalModelImport.deleteGguf(prefs, sharedModel) }.isFailure)

        prefs.saveLocalModelEngine(LocalModelEngine.GENIEX)
        assertEquals(LocalModelEngine.GENIEX, prefs.localModelRoutingSettingsFlow.first().selectedEngine)
        LocalModelImport.clear(context, prefs, sharedSlot)
        val afterClear = prefs.localModelRoutingSettingsFlow.first()
        assertNull(afterClear.selectedEngine)
        assertNull(afterClear.genieX.shared)
        assertTrue(sharedModel.modelFile.isFile)
        assertTrue(requireNotNull(sharedModel.projectorFile()).isFile)
        assertTrue(File(requireNotNull(afterClear.npuModelPath)).isFile)
        assertTrue(File(requireNotNull(afterClear.genericModelPath)).isFile)
    }

    @Test
    fun legacySelectionsSurviveLiteRtImportUntilTheUserChoosesASharedModel() = runBlocking {
        val existingRegistrations = prefs.genieXModelsFlow.first().keys
        val first = document("first.gguf", gguf("gemma3n"))
        LocalModelImport.register(context, prefs, npuSlot, listOf(first)) {}
        val migrated = prefs.genieXModelSelectionFlow.first()
        val firstModel = requireNotNull(migrated.shared)
        assertEquals(firstModel, migrated.legacyNpu)
        assertFalse(migrated.sharedExplicit)

        val second = document("second.gguf", gguf("gemma4"))
        LocalModelImport.register(context, prefs, genericSlot, listOf(second)) {}
        val different = prefs.genieXModelSelectionFlow.first()
        val secondModel = requireNotNull(different.legacyGeneric)
        assertEquals(firstModel, different.legacyNpu)
        assertNull(different.shared)

        val liteRt = document(Qairt244ModelPathResolver.CANONICAL_MODEL_BASENAME, byteArrayOf(1))
        LocalModelImport.register(context, prefs, npuSlot, listOf(liteRt)) {}
        assertEquals(different, prefs.genieXModelSelectionFlow.first())

        LocalModelImport.select(context, prefs, LocalModelSlot.GenieXShared, secondModel)
        val selected = prefs.localModelRoutingSettingsFlow.first()
        assertEquals(GenieXModelSelection(shared = secondModel, sharedExplicit = true), selected.genieX)
        assertTrue(File(requireNotNull(selected.npuModelPath)).isFile)
        assertNull(prefs.localGenericModelFilePathFlow.first())
        assertTrue(firstModel.modelFile.isFile)
        assertEquals(existingRegistrations + setOf(firstModel.path, secondModel.path), prefs.genieXModelsFlow.first().keys)
    }

    @Test
    fun invalidAndCancelledImportsPreserveTheActiveModel() = runBlocking {
        val active = document("existing.litertlm", byteArrayOf(1))
        LocalModelImport.register(context, prefs, genericSlot, listOf(active)) {}
        val previousPath = genericSlot.filePathFlow(prefs).first()
        val registered = prefs.genieXModelsFlow.first()
        val managedDir = context.filesDir.resolve("local_models/geniex")
        val managedFiles = managedDir.list().orEmpty().toSet()
        val malformed = document("truncated.gguf", gguf().dropLast(1).toByteArray())
        val failure = runCatching { LocalModelImport.register(context, prefs, genericSlot, listOf(malformed)) {} }
        assertTrue(failure.isFailure)
        val valid = document("candidate.gguf", gguf())
        val cancelled = runCatching {
            LocalModelImport.register(context, prefs, genericSlot, listOf(valid)) { throw CancellationException("stop") }
        }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
        assertEquals(previousPath, genericSlot.filePathFlow(prefs).first())
        assertTrue(File(requireNotNull(previousPath)).isFile)
        assertEquals(registered, prefs.genieXModelsFlow.first())
        assertEquals(managedFiles, managedDir.list().orEmpty().toSet())
    }

    @Test
    fun truncatedNpuReplacementKeepsThePreviousCopy() = runBlocking {
        val name = Qairt244ModelPathResolver.CANONICAL_MODEL_BASENAME
        val completeModel = completeLiteRtModel()
        LocalModelImport.register(context, prefs, npuSlot, listOf(document(name, completeModel))) {}
        val previous = File(requireNotNull(npuSlot.filePathFlow(prefs).first()))

        val truncatedModel = completeModel.copyOf(completeModel.size - 1)
        LocalModelImport.register(context, prefs, npuSlot, listOf(document(name, truncatedModel))) {}
        val selected = File(requireNotNull(npuSlot.filePathFlow(prefs).first()))

        assertTrue(previous != selected)
        assertArrayEquals(truncatedModel, selected.readBytes())
        assertTrue(previous.isFile)
        val failure = runCatching {
            LocalModelImport.initializeNpuModel(context, selected.path) {
                error("A truncated model must be rejected before native initialization")
            }
        }
        assertEquals(Qairt244ModelPathResolver.REASON_MODEL_FILE_INVALID, failure.exceptionOrNull()?.message)
        assertArrayEquals(completeModel, previous.readBytes())
    }

    @Test
    fun successfulNpuLoadRemovesTheUnusedCopy() = runBlocking {
        val name = Qairt244ModelPathResolver.CANONICAL_MODEL_BASENAME
        val completeModel = completeLiteRtModel()
        val model = document(name, completeModel)
        LocalModelImport.register(context, prefs, npuSlot, listOf(model)) {}
        val previous = File(requireNotNull(npuSlot.filePathFlow(prefs).first()))

        LocalModelImport.register(context, prefs, npuSlot, listOf(model)) {}
        val selected = File(requireNotNull(npuSlot.filePathFlow(prefs).first()))
        LocalModelImport.initializeNpuModel(context, selected.path) {
            assertTrue(previous.isFile)
            assertArrayEquals(completeModel, selected.readBytes())
        }

        assertFalse(previous.exists())
        assertTrue(selected.isFile)
    }

    @Test
    fun wrongProjectorLeavesModelRegistrationIntact() = runBlocking {
        val root = context.filesDir.resolve("local_models/geniex").apply { mkdirs() }
        val bolt = GenieXModelPair.BOLT
        val path = root.resolve(bolt.modelSha256 + ".gguf").apply { writeBytes(gguf()) }.absolutePath
        val model = GenieXModel("Bolt.gguf", path, canRequestNpu = true)
        npuSlot.saveModelInfo(prefs, model.displayName, model.path, model)
        val wrong = document("mmproj.gguf", gguf("clip"))
        val result = runCatching { LocalModelImport.register(context, prefs, npuSlot, listOf(wrong), model) {} }
        assertTrue(result.isFailure)
        assertEquals(model, prefs.genieXModelsFlow.first().getValue(path))
        assertEquals(path, npuSlot.filePathFlow(prefs).first())
        assertFalse(bolt.projectorIn(root).exists())
    }

    @Test
    fun projectorRegistrationFollowsModelIdentityWhenSwitching() = runBlocking {
        val root = context.filesDir.resolve("local_models/geniex").apply { mkdirs() }
        fun model(pair: GenieXModelPair) = GenieXModel(
            pair.name + ".gguf",
            root.resolve(pair.modelSha256 + ".gguf").apply { writeBytes(gguf()) }.absolutePath,
            canRequestNpu = true,
            projectorName = pair.name + "-mmproj.gguf",
        )
        val first = model(GenieXModelPair.BOLT)
        val second = model(GenieXModelPair.UNCENSORED)
        npuSlot.saveModelInfo(prefs, first.displayName, first.path, first)
        npuSlot.saveModelInfo(prefs, second.displayName, second.path, second)
        LocalModelImport.select(context, prefs, npuSlot, first)
        val selectedPath = npuSlot.filePathFlow(prefs).first()
        assertEquals(first, prefs.genieXModelsFlow.first()[selectedPath])
        assertEquals(second, prefs.genieXModelsFlow.first()[second.path])
    }

    @Test
    fun unknownPairRegistersByContentAndOnlyEnablesItsSupportedModality() = runBlocking {
        val body = document("weights.gguf", gguf("gemma3n", embeddingLength = 1536))
        val audio = document("audio-encoder.gguf", gguf("clip", hasAudio = true, embeddingLength = 1536))
        LocalModelImport.register(context, prefs, genericSlot, listOf(audio, body)) {}
        val path = requireNotNull(genericSlot.filePathFlow(prefs).first())
        val registered = prefs.genieXModelsFlow.first().getValue(path)
        assertTrue(registered.audioInputSupported)
        assertFalse(registered.imageInputSupported)
        val oldProjector = requireNotNull(registered.projectorFile())
        assertTrue(oldProjector.isGenieXProjectorFor(registered.modelFile))

        val wrongWidth = document("incompatible.gguf", gguf("clip", hasImage = true, embeddingLength = 2048))
        val wrong = runCatching { LocalModelImport.register(context, prefs, genericSlot, listOf(wrongWidth), registered) {} }
        assertTrue(wrong.exceptionOrNull()?.message.orEmpty().contains("埋め込み次元"))
        assertEquals(registered, prefs.genieXModelsFlow.first().getValue(path))
        assertTrue(oldProjector.isFile)

        val image = document("vision-encoder.gguf", gguf("clip", hasImage = true, embeddingLength = 1536))
        LocalModelImport.register(context, prefs, genericSlot, listOf(image), registered) {}
        val updated = prefs.genieXModelsFlow.first().getValue(path)
        assertFalse(updated.audioInputSupported)
        assertTrue(updated.imageInputSupported)
        assertFalse(oldProjector.exists())
        val newProjector = requireNotNull(updated.projectorFile())
        LocalModelImport.removeProjector(prefs, updated)
        assertFalse(newProjector.exists())
        assertNull(prefs.genieXModelsFlow.first().getValue(path).projectorFile())
    }

    @Test
    fun savedLegacyProjectorRemainsAvailable() {
        val root = context.filesDir.resolve("local_models/geniex").apply { mkdirs() }
        val pair = GenieXModelPair.BOLT
        val model = GenieXModel("Bolt.gguf", root.resolve("${pair.modelSha256}.gguf").path, true, "mmproj.gguf")
        val legacyFile = pair.projectorIn(root)
        RandomAccessFile(legacyFile, "rw").use { it.setLength(pair.projectorBytes) }
        try {
            val restored = GenieXModel.fromJson(model.toJson())
            assertEquals(legacyFile, restored.projectorFile())
            assertTrue(legacyFile.isGenieXProjectorFor(restored.modelFile))
            assertTrue(restored.imageInputSupported)
            assertTrue(restored.audioInputSupported)
        } finally {
            legacyFile.delete()
        }
    }

    @Test
    fun spaceCheckReclaimsInterruptedCopies() = runBlocking {
        val root = context.filesDir.resolve("local_models/geniex").apply { mkdirs() }
        val interrupted = root.resolve(".import-interrupted").apply { mkdirs() }
        interrupted.resolve("0").writeBytes(gguf())
        assertTrue(LocalModelImport.availableBytes(context) > 0)
        assertFalse(interrupted.exists())
    }

    private fun completeLiteRtModel(): ByteArray = LiteRtLmModelFixture.writeModel(
        context.cacheDir.resolve("complete-model-fixture.litertlm"),
        LiteRtLmModelFixture.Section("tf_lite_prefill_decode"),
    ).readBytes()

    private fun document(name: String, bytes: ByteArray): LocalModelDocument {
        val file = context.cacheDir.resolve(name).apply { writeBytes(bytes) }
        return LocalModelDocument(Uri.fromFile(file), name, file.length())
    }

    private fun gguf(
        architecture: String = "gemma4",
        hasImage: Boolean = false,
        hasAudio: Boolean = false,
        embeddingLength: Int? = null,
    ): ByteArray = ByteArrayOutputStream().apply {
        fun int(value: Int) = write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
        fun long(value: Long) = write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array())
        fun string(value: String) {
            val bytes = value.toByteArray()
            long(bytes.size.toLong())
            write(bytes)
        }
        write("GGUF".toByteArray())
        int(3)
        long(1)
        val projectionKeys = buildList {
            if (hasImage) add("clip.vision.projection_dim")
            if (hasAudio) add("clip.audio.projection_dim")
            if (architecture != "clip") add("$architecture.embedding_length")
        }
        val modalityFlags = buildList {
            if (hasImage) add("clip.has_vision_encoder")
            if (hasAudio) add("clip.has_audio_encoder")
        }
        val isProjector = modalityFlags.isNotEmpty()
        val typeEntries = if (isProjector) 1 else 0
        val projectionEntries = if (embeddingLength == null) 0 else projectionKeys.size
        long(2L + typeEntries + modalityFlags.size + projectionEntries)
        string("general.architecture")
        int(8)
        string(architecture)
        string("general.file_type")
        int(4)
        int(2)
        if (isProjector) {
            string("general.type")
            int(8)
            string("mmproj")
        }
        modalityFlags.forEach { key ->
            string(key)
            int(7)
            write(1)
        }
        if (embeddingLength != null) projectionKeys.forEach { key ->
            string(key)
            int(4)
            int(embeddingLength)
        }
        string("weight")
        int(1)
        long(32)
        int(2)
        long(0)
        write(ByteArray((32 - size() % 32) % 32))
        write(ByteArray(18))
    }.toByteArray()
}
