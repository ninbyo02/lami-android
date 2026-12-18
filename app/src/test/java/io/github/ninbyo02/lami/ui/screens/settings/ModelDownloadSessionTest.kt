package io.github.ninbyo02.lami.ui.screens.settings

import io.github.ninbyo02.lami.models.ModelCenterCatalog
import io.github.ninbyo02.lami.models.ModelDownloadProgress
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ModelDownloadSessionTest {
    private val model = ModelCenterCatalog.packages.first()
    private fun id() = UUID.randomUUID().toString()

    @Test fun reservesOneTransferAndPreservesSelection() {
        val session = ModelDownloadSession()
        val token = id()
        assertTrue(session.reserve(token, model.id, true, false))
        assertFalse(session.reserve(id(), model.id))
        assertTrue(session.activate(token, model.id))
        assertFalse(session.activate(token, model.id))
        assertEquals(model.id, session.state.value.activeModelId)
        assertEquals(true, session.state.value.activeWithProjector)
        assertEquals(false, session.state.value.activeUnmeteredOnly)
    }

    @Test fun ignoresStaleProgressAndCompletion() {
        val session = ModelDownloadSession()
        val token = id()
        val stale = id()
        assertTrue(session.activate(token, model.id))
        val progress = ModelDownloadProgress(5, 10, "test")
        session.progress(stale, progress)
        assertNull(session.state.value.progress)
        session.progress(token, progress)
        session.finish(stale, ModelCenterState())
        assertEquals(progress, session.state.value.progress)
        assertTrue(session.state.value.running)
        session.finish(token, ModelCenterState(message = "done"))
        assertFalse(session.state.value.running)
        assertEquals("done", session.state.value.message)
    }

    @Test fun cancelQueuedRejectsLateActivationButAllowsNewRequest() {
        val session = ModelDownloadSession()
        val token = id()
        session.reserve(token, model.id)
        assertEquals(token, session.requestStop())
        session.finishQueued(token, ModelCenterState())
        assertFalse(session.activate(token, model.id))
        assertTrue(session.activate(id(), model.id))
    }

    @Test fun cancelRunningBlocksReplacementUntilWorkerFinishes() {
        val session = ModelDownloadSession()
        val token = id()
        session.activate(token, model.id)
        session.requestStop()
        session.finishQueued(token, ModelCenterState())
        session.progress(token, ModelDownloadProgress(3, 10, "late"))
        assertNull(session.state.value.progress)
        assertTrue(session.state.value.stopping)
        assertFalse(session.reserve(id(), model.id))
        session.finish(token, ModelCenterState())
        assertTrue(session.reserve(id(), model.id))
    }

    @Test fun reconcileRestoresQueuedJobAndClearsAbsentQueue() {
        val session = ModelDownloadSession()
        val request = ModelDownloadRequest(id(), model, false, true)
        session.reconcile(request)
        assertTrue(session.state.value.running)
        assertEquals(true, session.state.value.activeUnmeteredOnly)
        session.reconcile(null)
        assertFalse(session.state.value.running)
    }

    @Test fun reconcileDoesNotReleaseRunningWorker() {
        val session = ModelDownloadSession()
        val token = id()
        session.activate(token, model.id)
        session.reconcile(null)
        assertTrue(session.state.value.running)
    }
}
