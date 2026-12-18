package io.github.ninbyo02.lami.ui.screens.settings

import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXProjector
import io.github.ninbyo02.lami.models.ModelCenterCatalog
import io.github.ninbyo02.lami.models.ModelRole
import io.github.ninbyo02.lami.models.ModelPackage
import io.github.ninbyo02.lami.models.PinnedModelFile
import kotlinx.coroutines.runBlocking
import java.security.MessageDigest
import io.github.ninbyo02.lami.models.PublicModelBundle
import io.github.ninbyo02.lami.models.PublicModelCatalog
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelInventoryTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun put(file: File, bytes: Int): File = file.apply { parentFile!!.mkdirs(); writeBytes(ByteArray(bytes)) }
    private fun sparse(file: File, bytes: Long): File = file.apply {
        parentFile!!.mkdirs()
        RandomAccessFile(this, "rw").use { it.setLength(bytes) }
    }
    private fun empty() = ModelInventoryRegistry(emptyMap(), emptySet(), emptyMap())

    @Test fun reportsSelectedAndUnusedRegisteredPairsWithoutDoubleCounting() {
        val root = tmp.newFolder("files")
        val backup = tmp.newFolder("backup")
        val body = put(root.resolve("local_models/geniex/" + "a".repeat(64) + ".gguf"), 50)
        val projection = GenieXProjector("b".repeat(64), 20, true, false)
        put(projection.storageFile(body), 20)
        val model = GenieXModel("paired", body.absolutePath, false, "mmproj", projection)
        val selected = ModelInventoryRegistry(mapOf(model.path to model), setOf(model.path), emptyMap())
        val inventory = ModelInventory.read(root, backup, selected, true)
        val row = inventory.entries.single { it.id == "gguf:" + model.path }
        assertEquals(70L, row.bytes)
        assertEquals(InventoryState.REGISTERED, row.status)
        assertTrue(row.selected)
        assertNull(row.removable)
        assertEquals(70L, inventory.storedBytes)
        val unused = ModelInventory.read(root, backup, selected.copy(protectedPaths = emptySet()), true)
        assertEquals(model, unused.entries.first().removable)
    }

    @Test fun catalogIdentityIsBasedOnPinnedLocationAndSizeNotAnIntegrityClaim() {
        val root = tmp.newFolder("files")
        val backup = tmp.newFolder("backup")
        val pin = ModelCenterCatalog.packages.first()
        val body = sparse(installedModelArtifact(root, pin, pin.body), pin.body.bytes)
        val projector = requireNotNull(pin.projector)
        val mmproj = sparse(installedModelArtifact(root, pin, projector), projector.bytes)
        val model = GenieXModel("pinned", body.absolutePath, false, "paired",
            GenieXProjector(projector.sha256, projector.bytes, true, false))
        assertEquals(model.projectorStorageFile(), mmproj)
        val row = ModelInventory.read(root, backup,
            empty().copy(registered = mapOf(model.path to model)), false).entries.first()
        assertTrue(requireNotNull(row.version).contains(pin.revision.take(12)))
        assertTrue(requireNotNull(row.version).contains("内容未再検証"))
        assertEquals(pin.body.bytes + projector.bytes, row.bytes)
        assertEquals(InventoryState.REGISTERED, row.status)
    }

    @Test fun marksMissingProjectorAndUnregisteredPartialFiles() {
        val root = tmp.newFolder("files")
        val backup = tmp.newFolder("backup")
        val body = put(root.resolve("local_models/geniex/" + "a".repeat(64) + ".gguf"), 9)
        val orphan = put(root.resolve("local_models/geniex/" + "b".repeat(64) + ".gguf"), 7)
        val model = GenieXModel("incomplete", body.absolutePath, false, "mmproj",
            GenieXProjector("c".repeat(64), 20, true, false))
        val pin = ModelCenterCatalog.packages.first()
        put(backup.resolve("model-downloads/${pin.id}/${pin.revision}/${pin.body.name}.part"), 3)
        put(backup.resolve("model-downloads/${pin.id}/old/unknown.part"), 99)
        val inventory = ModelInventory.read(root, backup, empty().copy(registered = mapOf(model.path to model)), false)
        assertEquals(InventoryState.MISSING, inventory.entries.first().status)
        assertEquals(7L, inventory.entries.single { it.id == "orphan:" + orphan.name }.bytes)
        assertEquals(3L, inventory.partialBytes)
        assertEquals(19L, inventory.storedBytes)
        assertTrue(inventory.entries.none { it.id == "bundle:laya-sm8750" })
    }

    @Test fun externalAndSymbolicLinksAreNeverDeletableOrCounted() {
        val root = tmp.newFolder("files")
        val backup = tmp.newFolder("backup")
        val outside = put(tmp.newFolder("outside").resolve("external.gguf"), 17)
        val target = root.resolve("local_models/geniex/" + "a".repeat(64) + ".gguf")
        target.parentFile!!.mkdirs()
        Files.createSymbolicLink(target.toPath(), outside.toPath())
        val model = GenieXModel("linked", target.absolutePath, false)
        val inventory = ModelInventory.read(root, backup, empty().copy(registered = mapOf(model.path to model)), false)
        assertEquals(InventoryState.EXTERNAL, inventory.entries.first().status)
        assertEquals(0L, inventory.storedBytes)
        assertNull(inventory.entries.first().removable)
        assertNull(managedGgufFiles(root, model))
        assertTrue(outside.isFile)
    }

    @Test fun platformRootAliasIsAllowedButAProtectedAliasCannotBeDeleted() {
        val real = tmp.newFolder("actual")
        val alias = tmp.root.resolve("alias")
        Files.createSymbolicLink(alias.toPath(), real.toPath())
        val body = put(real.resolve("local_models/geniex/" + "d".repeat(64) + ".gguf"), 4)
        val aliasBody = alias.resolve("local_models/geniex/" + body.name)
        val model = GenieXModel("alias", aliasBody.absolutePath, false)
        val registry = empty().copy(registered = mapOf(model.path to model), protectedPaths = setOf(body.absolutePath))
        assertTrue(registry.isProtected(aliasBody.absolutePath))
        assertEquals(listOf(body), managedGgufFiles(alias, model))
        val row = ModelInventory.read(alias, tmp.newFolder("backup"), registry, false).entries.first()
        assertTrue(row.selected)
        assertEquals(4L, row.bytes)
        assertNull(row.removable)
    }

    @Test fun incompleteAuxiliaryPayloadAndAsrSlotsAreVisible() {
        val root = tmp.newFolder("files")
        val backup = tmp.newFolder("backup")
        val recipe = PublicModelCatalog.recipe(PublicModelBundle.LIGHT5)
        put(root.resolve(recipe.relativeDirectory).resolve(recipe.files.first().destination), 15)
        val inventory = ModelInventory.read(root, backup, empty(), true)
        val tts = inventory.entries.single { it.id == "bundle:" + recipe.id }
        assertEquals(InventoryState.MISSING, tts.status)
        assertEquals(15L, tts.bytes)
        assertTrue(inventory.entries.any { it.role == ModelRole.ASR })
        assertTrue(inventory.entries.any { it.role == ModelRole.VLA && it.status == InventoryState.NOT_AVAILABLE })
    }

    @Test fun matchingBodyAndProjectorAreBothReusableButCorruptionIsRejected() = runBlocking {
        val root = tmp.newFolder("files")
        fun pin(name: String, bytes: ByteArray) = PinnedModelFile(name, bytes.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        val bodyBytes = byteArrayOf(1, 2, 3)
        val projectorBytes = byteArrayOf(4, 5, 6)
        val body = pin("model.gguf", bodyBytes)
        val projector = pin("projector.gguf", projectorBytes)
        val model = ModelPackage("fake", "fake", "example/model", "a".repeat(40),
            "https://huggingface.co/example/model", body, projector)
        val bodyFile = installedModelArtifact(root, model, body).apply { parentFile!!.mkdirs(); writeBytes(bodyBytes) }
        val projectorFile = installedModelArtifact(root, model, projector).apply { writeBytes(projectorBytes) }
        assertEquals(mapOf(body to bodyFile, projector to projectorFile),
            verifiedInstalledArtifacts(root, model, model.files(true)))
        projectorFile.writeBytes(byteArrayOf(0, 0, 0))
        assertTrue(runCatching { verifiedInstalledArtifacts(root, model, model.files(true)) }.isFailure)
        assertArrayEquals(byteArrayOf(0, 0, 0), projectorFile.readBytes())
        assertEquals(mapOf(body to bodyFile), verifiedInstalledArtifacts(root, model, model.files(false)))
    }

    @Test fun rawMissingSelectedPathRemainsProtectedInInventory() {
        val root = tmp.newFolder("files")
        val backup = tmp.newFolder("backup")
        val selected = root.resolve("local_models/geniex/" + "a".repeat(64) + ".gguf")
        val row = ModelInventory.read(root, backup,
            empty().copy(protectedPaths = setOf(selected.absolutePath)), false)
            .entries.single { it.id.startsWith("protected:") }
        assertTrue(row.selected)
        assertEquals(InventoryState.MISSING, row.status)
        assertNull(row.removable)
    }

    @Test fun smallModelsDoNotAppearAsZeroGb() {
        assertEquals("0 B", formatInventorySize(0))
        assertEquals("512 B", formatInventorySize(512))
        assertEquals("1.50 KB", formatInventorySize(1500))
        assertEquals("2.00 MB", formatInventorySize(2_000_000))
    }

    @Test fun totalsDeduplicateSharedReferences() {
        val file = tmp.newFile()
        val a = ModelInventoryEntry("a", ModelRole.LLM, "a", null, InventoryState.REGISTERED, mapOf(file to 42L))
        val b = a.copy(id = "b")
        assertEquals(42L, ModelInventorySnapshot(listOf(a, b), 0).storedBytes)
    }
}
