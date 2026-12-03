package io.github.ninbyo02.lami.ui.startup

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StartupBackendCheckSequenceTest {
    @Test
    fun `GenieX reveals the engine then CPU GPU NPU in order`() = runTest {
        val states = mutableListOf<StartupBackendCheckSequence>()
        var finishedAt = -1L

        runStartupBackendChecks(
            timeoutMillis = 500,
            resolvedDisplayMillis = 100,
            stepPacingMillis = 40,
            loadPlan = { StartupCheckPlan.local("GenieX", true, false, true) },
            onSequenceChanged = states::add,
            onFinished = { finishedAt = currentTime },
        )

        assertEquals("GenieX", states.first().title)
        assertEquals(0, states.first().visibleCount)
        assertEquals(
            listOf(StartupBackend.CPU, StartupBackend.GPU, StartupBackend.NPU),
            states.first().items.map { it.backend },
        )
        assertEquals(listOf(0, 1, 1, 2, 2, 3, 3), states.map { it.visibleCount })
        assertEquals(
            listOf(StartupBackendStatus.AVAILABLE, StartupBackendStatus.UNAVAILABLE, StartupBackendStatus.AVAILABLE),
            states.last().items.map { it.status },
        )
        assertEquals(260L, finishedAt)
    }

    @Test
    fun `LiteRT-LM can show configured CPU and GPU with NPU unavailable`() = runTest {
        lateinit var state: StartupBackendCheckSequence

        runStartupBackendChecks(
            timeoutMillis = 500,
            resolvedDisplayMillis = 0,
            stepPacingMillis = 0,
            loadPlan = { StartupCheckPlan.local("LiteRT-LM", true, true, false) },
            onSequenceChanged = { state = it },
            onFinished = {},
        )

        assertEquals("LiteRT-LM", state.title)
        assertEquals(
            listOf(StartupBackendStatus.AVAILABLE, StartupBackendStatus.AVAILABLE, StartupBackendStatus.UNAVAILABLE),
            state.items.map { it.status },
        )
    }

    @Test
    fun `server shows provider and only SET with the confirmed configuration result`() = runTest {
        for (configured in listOf(true, false)) {
            lateinit var state: StartupBackendCheckSequence
            runStartupBackendChecks(
                timeoutMillis = 500,
                resolvedDisplayMillis = 0,
                stepPacingMillis = 0,
                loadPlan = { StartupCheckPlan.server("Lemonade", configured) },
                onSequenceChanged = { state = it },
                onFinished = {},
            )

            assertEquals("Lemonade", state.title)
            assertEquals(1, state.visibleCount)
            assertEquals(
                StartupBackendCheckItem(
                    StartupBackend.SET,
                    if (configured) StartupBackendStatus.AVAILABLE else StartupBackendStatus.UNAVAILABLE,
                ),
                state.items.single(),
            )
        }
    }

    @Test
    fun `timeout continues without publishing unavailable rows or waiting for a result hold`() = runTest {
        var state = StartupBackendCheckSequence()
        var finishedAt = -1L

        runStartupBackendChecks(
            timeoutMillis = 500,
            resolvedDisplayMillis = 450,
            loadPlan = { awaitCancellation() },
            onSequenceChanged = { state = it },
            onFinished = { finishedAt = currentTime },
        )

        assertEquals(StartupBackendCheckSequence(), state)
        assertEquals(500L, finishedAt)
    }

    @Test
    fun `unexpected check error still continues without publishing a failure mark`() = runTest {
        var published = false
        var finished = false

        runStartupBackendChecks(
            timeoutMillis = 500,
            resolvedDisplayMillis = 450,
            loadPlan = {
                delay(40)
                error("settings read failed")
            },
            onSequenceChanged = { published = true },
            onFinished = { finished = true },
        )

        assertFalse(published)
        assertTrue(finished)
        assertEquals(40L, currentTime)
    }
}
