package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.HeldEngineLifecycleBridge
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
@Config(manifest = Config.NONE, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class LocalInferenceEngineHolderLifecycleTest {
    @Test
    fun `last stopped owner releases the process-held engine once after the grace period`() = runTest {
        val holder = LocalInferenceEngineHolder(RuntimeEnvironment.getApplication())
        val npu = RecordingNpuLifecycle()
        val bridge = HeldEngineLifecycleBridge(holder, this, npu)
        val owner = Any()
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })

        bridge.onStart(owner)
        bridge.onStart(owner)
        bridge.onStop(owner)
        bridge.onStop(owner)
        advanceTimeBy(2_999L)

        assertEquals(listOf("foreground", "background"), npu.events)
        assertTrue(holder.getDevDiagnosticSnapshot().appInForeground)
        assertEquals(0, closeCount)

        advanceTimeBy(1L)
        runCurrent()

        assertFalse(holder.getDevDiagnosticSnapshot().appInForeground)
        assertNull(holder.getDevDiagnosticSnapshot().heldEngineHash)
        assertEquals(1, closeCount)
    }

    @Test
    fun `replacement owner cancels pending release and NPU receives visibility events in order`() = runTest {
        val holder = LocalInferenceEngineHolder(RuntimeEnvironment.getApplication())
        val backgroundDelivered = CompletableDeferred<Unit>()
        val npu = RecordingNpuLifecycle(backgroundDelivered)
        val bridge = HeldEngineLifecycleBridge(holder, this, npu)
        val oldOwner = Any()
        val replacement = Any()
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })

        bridge.onStart(oldOwner)
        bridge.onStop(oldOwner)
        advanceTimeBy(2_999L)
        bridge.onStart(replacement)
        bridge.onStop(oldOwner)
        advanceTimeBy(3_000L)

        assertEquals(listOf("foreground"), npu.events)
        assertTrue(holder.getDevDiagnosticSnapshot().appInForeground)
        assertEquals(0, closeCount)

        backgroundDelivered.complete(Unit)
        runCurrent()

        assertEquals(listOf("foreground", "background", "foreground"), npu.events)
    }

    @Test
    fun `stopping an old owner does not release the engine while another owner is visible`() = runTest {
        val holder = LocalInferenceEngineHolder(RuntimeEnvironment.getApplication())
        val npu = RecordingNpuLifecycle()
        val bridge = HeldEngineLifecycleBridge(holder, this, npu)
        val oldOwner = Any()
        val replacement = Any()
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })

        bridge.onStart(oldOwner)
        bridge.onStart(replacement)
        bridge.onStop(oldOwner)
        advanceTimeBy(3_001L)

        assertEquals(listOf("foreground"), npu.events)
        assertTrue(holder.getDevDiagnosticSnapshot().appInForeground)
        assertEquals(0, closeCount)

        bridge.onStop(replacement)
        advanceTimeBy(3_001L)

        assertEquals(listOf("foreground", "background"), npu.events)
        assertFalse(holder.getDevDiagnosticSnapshot().appInForeground)
        assertEquals(1, closeCount)
    }

    @Test
    fun `background releases held engine`() = runTest {
        val holder = LocalInferenceEngineHolder(RuntimeEnvironment.getApplication())
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })
        holder.recordGpuGenerationStartedForDiagnostics(nowElapsedMs = 1_500L)
        holder.recordGpuUiAppendFinishedForDiagnostics(nowElapsedMs = 1_800L)
        holder.recordGpuGenerationFinishedForDiagnostics(success = true, nowElapsedMs = 1_900L)

        holder.notifyAppBackgrounded(nowElapsedMs = 2_000L)

        val snapshot = holder.getDevDiagnosticSnapshot()
        assertNull(snapshot.heldEngineHash)
        assertFalse(snapshot.appInForeground)
        assertEquals("app-backgrounded", snapshot.lastLifecycleEventReason)
        assertEquals("CLOSE_AND_RECREATE", snapshot.lastLifecycleDecisionAction)
        assertEquals(1, closeCount)
        assertEquals("clear_after_success", snapshot.gpuHolderLifecycleEventAfterSuccess)
        assertEquals("background", snapshot.gpuHolderLifecycleLastActivityState)
        assertEquals("app-backgrounded", snapshot.gpuHolderLifecycleClearReasonDetail)
        assertEquals(100L, snapshot.gpuHolderLifecycleClearAfterSuccessMs)
        assertEquals(false, snapshot.gpuHolderLifecycleClearDuringActiveGenerate)
        assertEquals(true, snapshot.gpuHolderLifecycleClearAfterUiAppend)
        assertEquals("HeldEngineLifecycleBridge.onStop", snapshot.gpuHolderLifecycleBackgroundDetectionSource)
    }

    @Test
    fun `transient onStop after GPU success keeps held engine for next turn`() = runTest {
        val holder = LocalInferenceEngineHolder(
            appContext = RuntimeEnvironment.getApplication(),
            gpuTransientOnStopProtectionOverrideForTest = true,
        )
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })
        holder.recordGpuGenerationStartedForDiagnostics(nowElapsedMs = 1_000L)
        holder.recordGpuUiAppendFinishedForDiagnostics(nowElapsedMs = 1_200L)
        holder.recordGpuGenerationFinishedForDiagnostics(success = true, nowElapsedMs = 1_300L)

        holder.notifyAppBackgrounded(nowElapsedMs = 2_000L)

        val snapshot = holder.getDevDiagnosticSnapshot()
        assertTrue(snapshot.heldEngineHash != null)
        assertFalse(snapshot.appInForeground)
        assertEquals("app-backgrounded", snapshot.lastLifecycleEventReason)
        assertEquals("KEEP_HELD", snapshot.lastLifecycleDecisionAction)
        assertEquals(0, closeCount)
        assertEquals(true, snapshot.gpuHolderLifecycleOnStopDeferred)
        assertEquals("transient_onstop_after_success_ui_append", snapshot.gpuHolderLifecycleOnStopDeferReason)
        assertEquals(true, snapshot.gpuHolderLifecycleClearSuppressedAfterSuccess)
        assertEquals(false, snapshot.gpuHolderLifecycleActualBackgroundConfirmed)
        assertEquals(true, snapshot.gpuHolderLifecycleReuseExpectedNextTurn)
    }

    @Test
    fun `confirmed background after suppress window releases held engine`() = runTest {
        val holder = LocalInferenceEngineHolder(
            appContext = RuntimeEnvironment.getApplication(),
            gpuTransientOnStopProtectionOverrideForTest = true,
        )
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })
        holder.recordGpuGenerationStartedForDiagnostics(nowElapsedMs = 1_000L)
        holder.recordGpuUiAppendFinishedForDiagnostics(nowElapsedMs = 1_200L)
        holder.recordGpuGenerationFinishedForDiagnostics(success = true, nowElapsedMs = 1_300L)

        holder.notifyAppBackgrounded(nowElapsedMs = 7_000L)

        val snapshot = holder.getDevDiagnosticSnapshot()
        assertNull(snapshot.heldEngineHash)
        assertEquals(1, closeCount)
        assertEquals(false, snapshot.gpuHolderLifecycleOnStopDeferred)
        assertEquals(false, snapshot.gpuHolderLifecycleClearSuppressedAfterSuccess)
        assertEquals(true, snapshot.gpuHolderLifecycleActualBackgroundConfirmed)
        assertEquals(false, snapshot.gpuHolderLifecycleReuseExpectedNextTurn)
    }

    @Test
    fun `active GPU generate defers onStop close`() = runTest {
        val holder = LocalInferenceEngineHolder(
            appContext = RuntimeEnvironment.getApplication(),
            gpuTransientOnStopProtectionOverrideForTest = true,
        )
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })
        holder.recordGpuGenerationStartedForDiagnostics(nowElapsedMs = 1_000L)

        holder.notifyAppBackgrounded(nowElapsedMs = 2_000L)

        val snapshot = holder.getDevDiagnosticSnapshot()
        assertTrue(snapshot.heldEngineHash != null)
        assertEquals(0, closeCount)
        assertEquals(true, snapshot.gpuHolderLifecycleOnStopDeferred)
        assertEquals("active_generate", snapshot.gpuHolderLifecycleOnStopDeferReason)
        assertEquals(true, snapshot.gpuHolderLifecycleClearDuringActiveGenerate)
    }

    @Test
    fun `failed GPU completion after deferred onStop releases held engine exactly once`() = runTest {
        val holder = LocalInferenceEngineHolder(
            appContext = RuntimeEnvironment.getApplication(),
            gpuTransientOnStopProtectionOverrideForTest = true,
        )
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })
        holder.recordGpuGenerationStartedForDiagnostics(nowElapsedMs = 1_000L)
        holder.notifyAppBackgrounded(nowElapsedMs = 2_000L)

        assertTrue(holder.getDevDiagnosticSnapshot().heldEngineHash != null)
        assertEquals(0, closeCount)

        holder.recordGpuGenerationFinishedForDiagnostics(success = false, nowElapsedMs = 2_100L)
        holder.recordGpuGenerationFinishedForDiagnostics(success = false, nowElapsedMs = 2_200L)

        assertNull(holder.getDevDiagnosticSnapshot().heldEngineHash)
        assertEquals(1, closeCount)
    }

    @Test
    fun `tts playback releases held engine`() = runTest {
        val holder = LocalInferenceEngineHolder(RuntimeEnvironment.getApplication())
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })

        holder.notifyLifecycleEvent(reason = "tts-playback")

        val snapshot = holder.getDevDiagnosticSnapshot()
        assertNull(snapshot.heldEngineHash)
        assertEquals("tts-playback", snapshot.lastLifecycleEventReason)
        assertEquals("CLOSE_AND_RECREATE", snapshot.lastLifecycleDecisionAction)
        assertEquals(1, closeCount)
    }

    @Test
    fun `model switch invalidates held engine safely`() = runTest {
        val holder = LocalInferenceEngineHolder(RuntimeEnvironment.getApplication())
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })

        holder.clearIfModelChanged("/models/gemma-next.litertlm")

        val snapshot = holder.getDevDiagnosticSnapshot()
        assertNull(snapshot.heldEngineHash)
        assertEquals("clear-model-changed", snapshot.heldEngineDestroyReason)
        assertEquals(1, closeCount)
    }

    @Test
    fun `backend switch invalidates held engine safely`() = runTest {
        val holder = LocalInferenceEngineHolder(RuntimeEnvironment.getApplication())
        var closeCount = 0
        holder.setHeldForTest(createHeldEngineForTest { closeCount += 1 })

        holder.notifyLifecycleEvent(reason = "backend-changed")

        val snapshot = holder.getDevDiagnosticSnapshot()
        assertNull(snapshot.heldEngineHash)
        assertEquals("backend-changed", snapshot.lastLifecycleEventReason)
        assertEquals("CLOSE_AND_RECREATE", snapshot.lastLifecycleDecisionAction)
        assertEquals(1, closeCount)
    }

    @Test
    fun `ab6 clear closes owned conversation before engine exactly once`() = runTest {
        val closeEvents = mutableListOf<String>()
        val holder = LocalInferenceEngineHolder(RuntimeEnvironment.getApplication())
        val conversation = CloseRecordingConversation {
            closeEvents += "conversation-close"
        }
        holder.setHeldForTest(
            createHeldEngineForTest {
                closeEvents += "engine-close"
            },
        )
        holder.setHeldConversationForTest(chatId = 7, conversation = conversation)

        holder.clear(reason = "gpu-first-token-timeout")
        holder.clear(reason = "duplicate-cleanup")

        assertEquals(listOf("conversation-close", "engine-close"), closeEvents)
        assertEquals(1, conversation.closeCount)
        assertNull(holder.getDevDiagnosticSnapshot().heldEngineHash)
    }

    @Test
    fun `CPU acquire key does not match existing GPU held engine`() = runTest {
        val holder = LocalInferenceEngineHolder(RuntimeEnvironment.getApplication())
        holder.setHeldForTest(createHeldEngineForTest {})

        assertTrue(
            holder.hasReusableHeldEngineForKey(
                HeldEngineKey(
                    modelPath = "/models/gemma.litertlm",
                    backendKey = "gpu",
                    cacheDirPath = "/cache",
                ),
            ),
        )
        assertFalse(
            holder.hasReusableHeldEngineForKey(
                HeldEngineKey(
                    modelPath = "/models/gemma.litertlm",
                    backendKey = "cpu",
                    cacheDirPath = "/cache",
                ),
            ),
        )
    }

    private fun LocalInferenceEngineHolder.setHeldForTest(engine: HeldLocalEngine) {
        val field = LocalInferenceEngineHolder::class.java.getDeclaredField("held")
        field.isAccessible = true
        field.set(this, engine)
    }

    @Suppress("UNCHECKED_CAST")
    private fun LocalInferenceEngineHolder.setHeldConversationForTest(
        chatId: Int,
        conversation: Any,
    ) {
        val heldConversationClass = Class.forName(
            "io.github.ninbyo02.lami.ui.screens.home.LocalInferenceEngineHolder\$HeldConversation",
        )
        val constructor = heldConversationClass.declaredConstructors.single()
        constructor.isAccessible = true
        val heldConversation = constructor.newInstance(
            chatId,
            "/models/gemma.litertlm",
            0L,
            conversation,
            null,
        )
        val field = LocalInferenceEngineHolder::class.java.getDeclaredField("heldConversationsByChatId")
        field.isAccessible = true
        val conversations = field.get(this) as MutableMap<Int, Any>
        conversations[chatId] = heldConversation
    }

    private class RecordingNpuLifecycle(
        private val readyToHandleBackground: CompletableDeferred<Unit>? = null,
    ) : NpuConversationLifecycle {
        val events = mutableListOf<String>()

        override suspend fun notifyAppForegrounded(nowElapsedMs: Long) {
            events += "foreground"
        }

        override suspend fun notifyAppBackgrounded(nowElapsedMs: Long) {
            readyToHandleBackground?.await()
            events += "background"
        }

        override suspend fun notifyLowMemory() = Unit
    }

    private class CloseRecordingConversation(
        private val onClose: () -> Unit,
    ) : AutoCloseable {
        var closeCount: Int = 0
            private set

        override fun close() {
            closeCount += 1
            onClose()
        }
    }

    private fun createHeldEngineForTest(onClose: () -> Unit): HeldLocalEngine {
        return HeldLocalEngine(
            engineKey = HeldEngineKey(
                modelPath = "/models/gemma.litertlm",
                backendKey = "gpu",
                cacheDirPath = "/cache",
            ),
            modelPath = "/models/gemma.litertlm",
            engineInstance = Any(),
            namespace = null,
            createdAtElapsedMs = 1_000L,
            lastUsedAtElapsedMs = 1_000L,
            useCount = 1,
            preferredBackendDryRunSetting = PreferredBackendDryRunSetting.GPU,
            closeEngine = { onClose() },
        )
    }
}
