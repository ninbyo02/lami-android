package io.github.ninbyo02.lami.models

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicModelInstallerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `zip with a wrapper installs verified files and trusted manifest atomically`() {
        val fixture = Fixture()
        val root = root()
        val entries = fixture.files.map { "release/${it.key}" to it.value } + listOf(
            "release/manifest.json" to "untrusted metadata".toByteArray(),
            "release/LICENSE" to "license text".toByteArray(),
        )
        var moves = 0
        val installer = PublicModelInstaller(root, atomicMove = { staged, target ->
            assertFalse(Files.exists(target))
            fixture.files.forEach { (name, bytes) -> assertArrayEquals(bytes, Files.readAllBytes(staged.resolve(name))) }
            assertEquals("trusted", staged.resolve("manifest.json").toFile().readText())
            moves++
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE)
        })
        val progress = mutableListOf<PublicModelImportProgress>()
        val result = installer.install(fixture.recipe, zip(entries), onProgress = progress::add)

        assertEquals(root.resolve("models/light5").toFile(), result)
        assertEquals(1, moves)
        assertEquals("license text", result.resolve("LICENSE").readText())
        assertEquals(fixture.recipe.totalBytes, progress.last().copiedBytes)
        assertNoStages(root)
    }

    @Test fun `existing exact data is rehashed and reused without reading the selected source`() {
        val fixture = Fixture()
        val root = root()
        val installer = PublicModelInstaller(root)
        val installed = installer.install(fixture.recipe, fixture.source())
        installed.resolve("keep-user-notes.txt").writeText("keep")
        val before = snapshot(installed.toPath())

        assertEquals(installed, installer.install(fixture.recipe, PublicModelSource { error("source must not be read") }))
        assertEquals(before, snapshot(installed.toPath()))
    }

    @Test fun `different learned voice and incomplete destinations are never overwritten`() {
        for (incomplete in listOf(false, true)) {
            val fixture = Fixture()
            val root = root()
            val target = root.resolve(fixture.recipe.relativeDirectory)
            Files.createDirectories(target)
            fixture.files.forEach { (name, bytes) ->
                if (!incomplete || name == "voice.bin") {
                    Files.createDirectories(target.resolve(name).parent)
                    Files.write(target.resolve(name), if (name == "voice.bin") ByteArray(bytes.size) { 7 } else bytes)
                }
            }
            val before = snapshot(target)
            val failure = assertThrows(PublicModelImportException::class.java) {
                PublicModelInstaller(root).install(fixture.recipe, PublicModelSource { error("source must not be read") })
            }
            assertTrue(failure.message.orEmpty().contains("上書き"))
            assertEquals(before, snapshot(target))
            assertNoStages(root)
        }
    }

    @Test fun `a same sized corruption is detected even though status only checks saved layout`() {
        val fixture = Fixture()
        val root = root()
        val installer = PublicModelInstaller(root)
        val installed = installer.install(fixture.recipe, fixture.source())
        installed.resolve("voice.bin").writeBytes(ByteArray(fixture.files.getValue("voice.bin").size))

        assertEquals(installed, installer.installedDirectory(fixture.recipe))
        assertThrows(PublicModelImportException::class.java) { installer.install(fixture.recipe, fixture.source()) }
    }

    @Test fun `valid legacy bundle is reused and different legacy voice cannot be shadowed`() {
        for (different in listOf(false, true)) {
            val fixture = Fixture()
            val root = root()
            val installer = PublicModelInstaller(root)
            val legacyRecipe = fixture.recipe.copy(relativeDirectory = "legacy-light5")
            val legacy = installer.install(legacyRecipe, fixture.source())
            if (different) legacy.resolve("voice.bin").writeBytes(ByteArray(fixture.files.getValue("voice.bin").size))
            val recipe = fixture.recipe.copy(legacyDirectories = listOf("legacy-light5"))
            val before = snapshot(legacy.toPath())
            if (different) {
                assertThrows(PublicModelImportException::class.java) { installer.install(recipe, fixture.source()) }
            } else {
                assertEquals(legacy, installer.install(recipe, PublicModelSource { error("source must not be read") }))
            }
            assertFalse(Files.exists(root.resolve(recipe.relativeDirectory)))
            assertEquals(before, snapshot(legacy.toPath()))
        }
    }

    @Test fun `bad hash short stream and excess bytes leave no partial installation`() {
        val fixture = Fixture()
        val original = fixture.files.getValue("model.bin")
        for (replacement in listOf(ByteArray(original.size), original.copyOf(original.size - 1), original + byteArrayOf(1))) {
            val root = root()
            assertThrows(PublicModelImportException::class.java) {
                PublicModelInstaller(root).install(fixture.recipe, fixture.source(mapOf("model.bin" to replacement), unknownSizes = true))
            }
            assertFalse(Files.exists(root.resolve(fixture.recipe.relativeDirectory)))
            assertNoStages(root)
        }
    }

    @Test fun `missing required file and repeated file are rejected`() {
        val fixture = Fixture()
        for (entries in listOf(fixture.files.entries.toList().dropLast(1), fixture.files.entries.toList() + fixture.files.entries.first())) {
            val root = root()
            val source = PublicModelSource { visitor -> entries.forEach { (name, bytes) -> visitor(PublicModelSourceEntry(name, null) { bytes.inputStream() }) } }
            assertThrows(PublicModelImportException::class.java) { PublicModelInstaller(root).install(fixture.recipe, source) }
            assertFalse(Files.exists(root.resolve(fixture.recipe.relativeDirectory)))
            assertNoStages(root)
        }
    }

    @Test fun `unsafe zip paths and mixed root directories cannot escape staging`() {
        val fixture = Fixture()
        for (path in listOf("../model.bin", "/model.bin", "release/../model.bin", "release\\model.bin", "C:/model.bin")) {
            val root = root()
            assertThrows(PublicModelImportException::class.java) {
                PublicModelInstaller(root).install(fixture.recipe, zip(listOf(path to fixture.files.getValue("model.bin"))))
            }
            assertFalse(Files.exists(root.resolve("model.bin")))
            assertNoStages(root)
        }
        val root = root()
        val mixed = fixture.files.map { (name, bytes) -> (if (name == "voice.bin") "other/$name" else "release/$name") to bytes }
        assertThrows(PublicModelImportException::class.java) { PublicModelInstaller(root).install(fixture.recipe, zip(mixed)) }
        assertNoStages(root)
    }

    @Test fun `duplicate zip members are detected even when each has a valid checksum`() {
        val fixture = Fixture()
        val bytes = zipBytes(fixture.files.map { it.key to it.value } + ("voicz.bin" to fixture.files.getValue("voice.bin")))
        replaceAscii(bytes, "voicz.bin", "voice.bin")
        val root = root()
        assertThrows(PublicModelImportException::class.java) {
            PublicModelInstaller(root).install(fixture.recipe, PublicModelZipSource { bytes.inputStream() })
        }
        assertNoStages(root)
    }

    @Test fun `unknown files are rejected without opening them and metadata is bounded`() {
        val fixture = Fixture()
        val root = root()
        val source = PublicModelSource { visitor ->
            visitor(PublicModelSourceEntry("runtime/untrusted.so", Long.MAX_VALUE) { error("unknown file must not be opened") })
        }
        assertThrows(PublicModelImportException::class.java) { PublicModelInstaller(root).install(fixture.recipe, source) }
        val oversized = zip(listOf("README.md" to ByteArray(256 * 1024 + 1)))
        assertThrows(PublicModelImportException::class.java) { PublicModelInstaller(root).install(fixture.recipe, oversized) }
        assertNoStages(root)
    }

    @Test fun `zip directory payload and truncated archive payload are rejected`() {
        val fixture = Fixture()
        val root = root()
        assertThrows(PublicModelImportException::class.java) {
            PublicModelInstaller(root).install(fixture.recipe, zip(listOf("release/" to ByteArray(1024 * 1024))))
        }
        val packed = zipBytes(fixture.files.map { it.key to it.value })
        assertThrows(IOException::class.java) {
            PublicModelInstaller(root).install(fixture.recipe, PublicModelZipSource { ByteArrayInputStream(packed.copyOf(45)) })
        }
        assertNoStages(root)
    }

    @Test fun `cancellation during a copy preserves other voices and removes staging`() {
        val fixture = Fixture(model = ByteArray(256 * 1024) { (it % 127).toByte() })
        val root = root()
        val unrelated = root.resolve("models/learned/voice.bin")
        Files.createDirectories(unrelated.parent)
        unrelated.toFile().writeText("learned voice")
        var checks = 0
        assertThrows(CancellationException::class.java) {
            PublicModelInstaller(root).install(fixture.recipe, fixture.source(), checkCancellation = {
                if (++checks == 6) throw CancellationException("cancel")
            })
        }
        assertTrue(checks >= 6)
        assertEquals("learned voice", unrelated.toFile().readText())
        assertFalse(Files.exists(root.resolve(fixture.recipe.relativeDirectory)))
        assertNoStages(root)
    }

    @Test fun `cancellation immediately before publishing exposes no model`() {
        val fixture = Fixture()
        val root = root()
        var cancelled = false
        assertThrows(CancellationException::class.java) {
            PublicModelInstaller(root).install(fixture.recipe, fixture.source(),
                checkCancellation = { if (cancelled) throw CancellationException("cancel") },
                onProgress = { if (it.phase == "保存中") cancelled = true })
        }
        assertFalse(Files.exists(root.resolve(fixture.recipe.relativeDirectory)))
        assertNoStages(root)
    }

    @Test fun `insufficient space before or during a copy never publishes partial files`() {
        val fixture = Fixture(model = ByteArray(2 * 1024 * 1024) { 4 })
        for (during in listOf(false, true)) {
            val root = root()
            var checks = 0
            val installer = PublicModelInstaller(root, availableBytes = { if (during && checks++ == 0) Long.MAX_VALUE else 0L })
            assertThrows(PublicModelImportException::class.java) { installer.install(fixture.recipe, fixture.source()) }
            assertFalse(Files.exists(root.resolve(fixture.recipe.relativeDirectory)))
            assertNoStages(root)
        }
    }

    @Test fun `failed commit restores an existing empty target and removes staging`() {
        val fixture = Fixture()
        val root = root()
        val target = root.resolve(fixture.recipe.relativeDirectory)
        Files.createDirectories(target)
        val installer = PublicModelInstaller(root, atomicMove = { _, _ -> throw IOException("commit failed") })
        assertThrows(IOException::class.java) { installer.install(fixture.recipe, fixture.source()) }
        assertTrue(Files.isDirectory(target))
        assertTrue(snapshot(target).isEmpty())
        assertNoStages(root)
    }

    @Test fun `abandoned staging is cleaned without following links or touching unrelated data`() {
        val fixture = Fixture()
        val root = root()
        val work = root.resolve(".public-model-import")
        val stale = work.resolve("stage-00000000-0000-0000-0000-000000000000")
        Files.createDirectories(stale)
        stale.resolve("partial.bin").toFile().writeText("partial")
        val unrelated = work.resolve("stage-user-data")
        Files.createDirectory(unrelated)
        unrelated.resolve("keep.txt").toFile().writeText("keep")
        PublicModelInstaller(root).install(fixture.recipe, fixture.source())
        assertFalse(Files.exists(stale))
        assertEquals("keep", unrelated.resolve("keep.txt").toFile().readText())
    }

    @Test fun `destination links cannot write outside the app model directory`() {
        val fixture = Fixture()
        val root = root()
        val outside = temporary.newFolder().toPath()
        Files.createSymbolicLink(root.resolve("models"), outside)
        assertThrows(PublicModelImportException::class.java) { PublicModelInstaller(root).install(fixture.recipe, fixture.source()) }
        assertFalse(Files.exists(outside.resolve("light5")))
    }

    private fun root(): Path = temporary.newFolder().toPath().toRealPath()

    private fun assertNoStages(root: Path) {
        val work = root.resolve(".public-model-import")
        if (Files.exists(work)) Files.list(work).use { paths -> assertFalse(paths.anyMatch { it.fileName.toString().startsWith("stage-") }) }
    }

    private fun snapshot(root: Path): Map<String, String> = Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) }.toList().associate { root.relativize(it).toString() to sha(Files.readAllBytes(it)) }
    }

    private fun zip(entries: List<Pair<String, ByteArray>>) = PublicModelZipSource { zipBytes(entries).inputStream() }

    private fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip -> entries.forEach { (name, content) ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(content)
            zip.closeEntry()
        } }
    }.toByteArray()

    private fun replaceAscii(bytes: ByteArray, from: String, to: String) {
        require(from.length == to.length)
        val pattern = from.toByteArray()
        for (index in 0..bytes.size - pattern.size) {
            if (pattern.indices.all { bytes[index + it] == pattern[it] }) to.toByteArray().copyInto(bytes, index)
        }
    }

    private class Fixture(model: ByteArray = "model weights".toByteArray()) {
        val files = linkedMapOf("model.bin" to model, "voice.bin" to "learned voice".toByteArray(), "runtime/libknown.so" to "pinned runtime".toByteArray())
        val recipe = PublicModelRecipe("fixture", "models/light5", files.map { (name, bytes) -> PublicModelFile(name, bytes.size.toLong(), sha(bytes)) },
            generatedFiles = { mapOf("manifest.json" to "trusted".toByteArray()) },
            validLayout = { it.resolve("manifest.json").readText() == "trusted" })

        fun source(overrides: Map<String, ByteArray> = emptyMap(), unknownSizes: Boolean = false) = PublicModelSource { visitor ->
            (files + overrides).forEach { (name, bytes) -> visitor(PublicModelSourceEntry(name, if (unknownSizes) null else bytes.size.toLong()) { bytes.inputStream() }) }
        }
    }

    private companion object {
        fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
