package io.github.ninbyo02.lami.spaces

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpaceStoreRestorationInstrumentedTest {
    @Test
    fun concurrentRestoresOfTheSameHeadOnlyCreateOneVersion() = withSavedVersions { store, id ->
        val outcomes = coroutineScope {
            val first = async { runCatching { store.restore(id, fromVersion = 1, expectedLatest = 2) } }
            val second = async { runCatching { store.restore(id, fromVersion = 1, expectedLatest = 2) } }
            listOf(first.await(), second.await())
        }
        assertEquals(3, outcomes.single { it.isSuccess }.getOrThrow().number)
        assertTrue(outcomes.single { it.isFailure }.exceptionOrNull() is SpaceVersionChangedException)
        assertEquals(listOf(3, 2, 1), store.versions(id).map { it.number })
    }

    @Test
    fun restorePreservesTheNumberOfAnUnreadableVersion() = withSavedVersions { store, id ->
        val unreadable = directory.resolve(id).resolve("3.json")
        unreadable.writeText("Incomplete record")
        val restored = store.restore(id, fromVersion = 1, expectedLatest = 2)
        assertEquals(4, restored.number)
        assertEquals("Incomplete record", unreadable.readText())
        assertEquals(listOf(4, 2, 1), store.versions(id).map { it.number })
    }

    @Test
    fun deletionCleanupCanResumeAfterTheStoreIsReopened() = withSavedVersions { store, id ->
        store.setPinned(id, SpaceLocation.SIDEBAR, true)
        assertTrue(store.delete(id))
        val reopened = SpaceStore(directory)
        reopened.loadCatalog()
        assertEquals(listOf(id), reopened.pendingDeletions())
        assertNull(reopened.read(id))
        assertNull(reopened.catalog.value?.get(id))
        assertEquals(emptyList<String>(), reopened.catalog.value?.placements?.sidebar)
        assertTrue(reopened.delete(id))
        assertTrue(reopened.completeDeletion(id))
        assertEquals(emptyList<String>(), reopened.pendingDeletions())
        assertTrue(reopened.isDeleted(id))
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val directory = Files.createTempDirectory(context.cacheDir.toPath(), "space-restoration-").toFile()

    private fun withSavedVersions(test: suspend (SpaceStore, String) -> Unit) = runBlocking {
        try {
            val store = SpaceStore(directory)
            val id = UUID.randomUUID().toString()
            for (revision in 1..2) {
                store.save(
                    SpaceRequest(id, revision - 1, "Set the counter to $revision"),
                    messageId = revision,
                    document = SpaceDocument(
                        title = "Counter $revision",
                        source = "<html><body><script type=\"text/typescript\">const count: number = $revision;</script></body></html>",
                        page = "<html><body><script type=\"module\" src=\"/space.js\"></script></body></html>",
                        typeScript = "const count: number = $revision;",
                    ),
                    javaScript = "const count = $revision;",
                )
            }
            test(store, id)
        } finally {
            directory.deleteRecursively()
        }
    }
}
