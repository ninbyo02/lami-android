package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelToolCheckConfigurationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun serverResultsAreScopedToEndpointModelAndConfiguration() {
        val identity = listOf("lemonade", "http://server/api/v1/chat/completions", "gemma", "config-a")
        val original = ModelToolCheckConfiguration(identity).storageKey()
        assertNotNull(original)
        assertEquals(original, ModelToolCheckConfiguration(identity.toList()).storageKey())
        for (index in identity.indices) {
            val changed = identity.toMutableList().also { it[index] += "-changed" }
            assertNotEquals(original, ModelToolCheckConfiguration(changed).storageKey())
        }
    }

    @Test
    fun localResultsAreScopedToTheModelFileAndBackend() {
        val file = folder.newFile("model.litertlm").apply { writeText("model") }
        val local = ModelToolCheckConfiguration(listOf("LiteRT-LM"), file, LiteRtMediaBackend.CPU)
        val original = local.storageKey()
        assertNotNull(original)
        assertNotEquals(original, local.copy(liteRtBackend = LiteRtMediaBackend.GPU).storageKey())
        file.appendText("changed")
        assertNotEquals(original, local.storageKey())
        file.delete()
        assertNull(local.storageKey())
    }
}
