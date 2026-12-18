package io.github.ninbyo02.lami.models

import io.github.ninbyo02.lami.tts.LamiSupertonicGpuBundle
import io.github.ninbyo02.lami.tts.LamiSupertonicNpuBundle
import java.io.File
import java.io.RandomAccessFile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PublicModelCatalogTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `all app pins and sizes match the distribution catalogue`() {
        val file = listOf(File("distribution/huggingface/catalog.json"), File("../distribution/huggingface/catalog.json"))
            .first { it.isFile }
        val catalogue = JSONObject(file.readText())
        for (bundle in PublicModelBundle.entries) {
            val group = if (bundle in listOf(PublicModelBundle.LIGHT5, PublicModelBundle.LAYA_SM8750)) "components" else "optional_addons"
            val entries = catalogue.getJSONObject(group).getJSONObject(bundle.id).getJSONArray("files")
            val recipe = PublicModelCatalog.recipe(bundle)
            assertEquals(entries.length(), recipe.files.size)
            repeat(entries.length()) { index ->
                val entry = entries.getJSONObject(index)
                val pinned = recipe.files.single { it.name == entry.getString("name") }
                assertEquals(entry.getLong("bytes"), pinned.bytes)
                assertEquals(entry.getString("sha256"), pinned.sha256)
                assertEquals(pinned.bytes, pinned.maximumBytes)
            }
        }
        assertEquals(145_295_768L, PublicModelBundle.LIGHT5.totalBytes)
        assertEquals(724_517_212L, PublicModelBundle.LIGHT5_GPU.totalBytes)
        assertEquals(270_061_568L, PublicModelBundle.LIGHT5_NPU.totalBytes)
        assertEquals(529_548_371L, PublicModelBundle.LAYA_SM8750.totalBytes)
    }

    @Test fun automaticGgufPackagePinsMatchDistributionCatalogue() {
        val file = listOf(File("distribution/huggingface/catalog.json"), File("../distribution/huggingface/catalog.json"))
            .first { it.isFile }
        val upstream = JSONObject(file.readText()).getJSONObject("upstream_models")
        for (pkg in ModelCenterCatalog.packages) {
            val row = upstream.getJSONObject(pkg.id)
            assertEquals(ModelRole.LLM, pkg.role)
            assertEquals(row.getString("repo_id"), pkg.repository)
            assertEquals(row.getString("revision"), pkg.revision)
            val files = row.getJSONArray("files")
            assertEquals(files.length(), pkg.files(true).size)
            repeat(files.length()) { index ->
                val expected = files.getJSONObject(index)
                val pin = pkg.files(true)[index]
                assertEquals(expected.getString("name"), pin.name)
                assertEquals(expected.getLong("bytes"), pin.bytes)
                assertEquals(expected.getString("sha256"), pin.sha256)
            }
        }
    }

    @Test fun `CPU legacy metadata accepts omitted options but rejects conflicts in any scope`() {
        val directory = temporary.newFolder().canonicalFile
        val recipe = PublicModelCatalog.recipe(PublicModelBundle.LIGHT5)
        assertTrue(recipe.validLayout(directory))
        for (json in listOf("{}", """{"profile":{"steps":5,"sid":0}}""", """{"recommended_runtime_options":{"steps":5,"sid":0}}""")) {
            directory.resolve("manifest.json").writeText(json)
            assertTrue(recipe.validLayout(directory))
        }
        for (json in listOf(
            """{"steps":10,"recommended_runtime_options":{"steps":5,"sid":0}}""",
            """{"profile":{"sid":1},"recommended_runtime_options":{"steps":5,"sid":0}}""",
            """{"recommended_runtime_options":{"steps":7}}""", "not json",
        )) {
            directory.resolve("manifest.json").writeText(json)
            assertFalse(recipe.validLayout(directory))
        }
    }

    @Test fun `generated GPU manifest obeys the existing runtime layout contract`() {
        val recipe = PublicModelCatalog.recipe(PublicModelBundle.LIGHT5_GPU)
        val directory = temporary.newFolder().canonicalFile
        // Sparse files check the actual fixed lengths without copying or loading model weights.
        writeSparsePayload(directory, recipe)
        recipe.generatedFiles(recipe.files.associate { it.name to it.bytes!! }).forEach { (name, bytes) -> directory.resolve(name).writeBytes(bytes) }
        assertTrue(recipe.validLayout(directory))
        assertEquals(directory, LamiSupertonicGpuBundle.read(directory).directory)
        assertEquals(setOf("runtime/libLiteRt.so", "runtime/libLiteRtClGlAccelerator.so"), recipe.files.filter { it.name.endsWith(".so") }.map { it.name }.toSet())
    }

    @Test fun `generated NPU manifest obeys the existing runtime layout contract`() {
        val recipe = PublicModelCatalog.recipe(PublicModelBundle.LIGHT5_NPU)
        val directory = temporary.newFolder().canonicalFile
        writeSparsePayload(directory, recipe)
        recipe.generatedFiles(recipe.files.associate { it.name to it.bytes!! }).forEach { (name, bytes) -> directory.resolve(name).writeBytes(bytes) }
        val nativeDirectory = temporary.newFolder().canonicalFile
        listOf("libQnnHtp.so", "libQnnSystem.so", "libQnnHtpV79Stub.so", "libQnnHtpV79Skel.so").forEach { nativeDirectory.resolve(it).writeBytes(byteArrayOf(1)) }
        val estimator = temporary.newFile("estimator.onnx")
        assertTrue(recipe.validLayout(directory))
        assertEquals(directory, LamiSupertonicNpuBundle.read(directory, nativeDirectory, estimator).directory)
    }

    @Test fun `Laya imports only models into the existing split layout`() {
        val recipe = PublicModelCatalog.recipe(PublicModelBundle.LAYA_SM8750)
        assertEquals("laya", recipe.relativeDirectory)
        assertEquals(setOf("tokenizer.json", "qairt-2.50.40.260831/router.bin", "qairt-2.50.40.260831/context-info.json"), recipe.files.map { it.destination }.toSet())
        assertFalse(recipe.files.any { it.name.endsWith(".so") })
        assertTrue(recipe.generatedFiles(emptyMap()).isEmpty())
    }

    private fun writeSparsePayload(directory: File, recipe: PublicModelRecipe) {
        for (file in recipe.files) {
            val destination = directory.resolve(file.destination)
            destination.parentFile!!.mkdirs()
            RandomAccessFile(destination, "rw").use { it.setLength(file.bytes!!) }
        }
    }
}
