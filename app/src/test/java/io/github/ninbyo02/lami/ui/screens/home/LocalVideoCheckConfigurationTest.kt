package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalVideoCheckConfigurationTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `the stored result follows the runtime backend model and projector`() {
        val model = folder.newFile("model.gguf").apply { writeText("model") }
        val projector = folder.newFile("projector.gguf").apply { writeText("projector") }
        val configuration = LocalVideoCheckConfiguration("GenieX", "NPU", model, projector)
        val key = configuration.storageKey()
        assertNotNull(key)
        assertEquals(key, configuration.copy().storageKey())
        assertNotEquals(key, configuration.copy(runtime = "LiteRT-LM").storageKey())
        assertNotEquals(key, configuration.copy(backend = "GPU").storageKey())
        assertNotEquals(key, configuration.copy(projector = null).storageKey())

        projector.appendText("replacement")
        assertNotEquals(key, configuration.storageKey())
        model.delete()
        assertNull(configuration.storageKey())
    }
}
