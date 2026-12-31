package io.github.ninbyo02.lami.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IntegratedAssistantRequestsTest {
    @Test
    fun aRequestWithoutASettledDestinationCannotBeClaimed() {
        val queue = IntegratedAssistantRequestQueue()
        val request = queue.request(autoSubmit = false)

        assertNull(queue.claim(request.id, null))
        assertNull(queue.claim(request.id, "chat"))
        assertEquals(request, queue.state.value.pending)
        assertNull(queue.state.value.active)
    }

    @Test
    fun aRequestWithoutASettledDestinationCannotBeCancelledFromAScreen() {
        val queue = IntegratedAssistantRequestQueue()
        val request = queue.request(autoSubmit = false)
        val pendingState = queue.state.value

        assertFalse(queue.cancelForDestination(request.id, null))
        assertFalse(queue.cancelForDestination(request.id, "chat"))
        assertEquals(pendingState, queue.state.value)
    }

    @Test
    fun onlyTheSettledDestinationCanCancelAPendingRequest() {
        val queue = IntegratedAssistantRequestQueue()
        val request = queue.request(autoSubmit = false)
        assertTrue(queue.markDestinationReady(request.id, "chat"))

        assertFalse(queue.cancelForDestination(request.id, null))
        assertFalse(queue.cancelForDestination(request.id, "outgoing"))
        assertEquals(request, queue.state.value.pending)
        assertTrue(queue.cancelForDestination(request.id, "chat"))
        assertNull(queue.claim(request.id, "chat"))
        assertTrue(queue.state.value.latestRequestCancelled)
    }

    @Test
    fun onlyTheSettledDestinationCanClaimTheInvocation() {
        val queue = IntegratedAssistantRequestQueue()
        val request = queue.request(autoSubmit = false)
        assertNull(queue.claim(request.id, "outgoing"))
        assertTrue(queue.markDestinationReady(request.id, "chat"))
        assertNull(queue.claim(request.id, null))
        assertNull(queue.claim(request.id, "outgoing"))
        assertEquals(request, queue.claim(request.id, "chat"))
        assertFalse(queue.markDestinationReady(request.id, "other"))
        queue.updateStatus(request.id, "listening")
        assertEquals("chat", queue.state.value.captureDestinationId)
        assertTrue(queue.finish(request.id))
        assertNull(queue.state.value.captureDestinationId)
    }

    @Test
    fun aNewInvocationCannotBeDeliveredOrCancelledByTheOldDestination() {
        val queue = IntegratedAssistantRequestQueue()
        val old = queue.request(autoSubmit = false)
        queue.markDestinationReady(old.id, "old-chat")
        val next = queue.request(autoSubmit = true)
        assertFalse(queue.markDestinationReady(old.id, "old-chat"))
        assertNull(queue.claim(next.id, "old-chat"))
        assertFalse(queue.cancelIfInFlight(old.id))
        assertTrue(queue.markDestinationReady(next.id, "new-chat"))
        assertNull(queue.claim(next.id, "old-chat"))
        assertFalse(queue.cancelForDestination(old.id, "new-chat"))
        assertEquals(next, queue.claim(next.id, "new-chat"))
        assertFalse(queue.cancelForDestination(next.id, "old-chat"))
        assertTrue(queue.cancelForDestination(next.id, "new-chat"))
        assertNull(queue.state.value.captureDestinationId)
    }

    @Test
    fun pendingRequestClaimsExactlyOnceAndPreservesSubmitChoice() {
        val queue = IntegratedAssistantRequestQueue()
        val request = queue.request(autoSubmit = true)

        assertTrue(queue.state.value.isBusy)
        assertFalse(queue.state.value.isCapturing)
        assertTrue(queue.markDestinationReady(request.id, "chat"))
        assertEquals(request, queue.claim(request.id, "chat"))
        assertNull(queue.claim(request.id, "chat"))
        assertNull(queue.state.value.pending)
        assertTrue(queue.state.value.isCapturing)
        assertTrue(queue.state.value.active!!.autoSubmit)
    }

    @Test
    fun newInvocationInvalidatesOldCaptureWithoutLosingTheNewRequest() {
        val queue = IntegratedAssistantRequestQueue()
        val first = queue.request(autoSubmit = true)
        assertTrue(queue.markDestinationReady(first.id, "chat"))
        assertEquals(first, queue.claim(first.id, "chat"))
        val second = queue.request(autoSubmit = false)

        assertTrue(second.id > first.id)
        assertFalse(queue.isLatest(first.id))
        assertTrue(queue.isLatest(second.id))
        assertFalse(queue.finish(first.id))
        assertEquals(second, queue.state.value.pending)
        assertNull(queue.state.value.active)
        assertTrue(queue.markDestinationReady(second.id, "chat"))
        assertEquals(second, queue.claim(second.id, "chat"))
    }

    @Test
    fun oldPermissionOrRecognitionCallbackCannotAlterNewStatus() {
        val queue = IntegratedAssistantRequestQueue()
        val first = queue.request(autoSubmit = false)
        val second = queue.request(autoSubmit = false)
        queue.updateStatus(second.id, "new")

        queue.updateStatus(first.id, "old")
        assertFalse(queue.finish(first.id))

        assertEquals("new", queue.state.value.status)
        assertEquals(second, queue.state.value.pending)
    }

    @Test
    fun cancelPendingRequestPreventsLaterPermissionGrantFromStartingCapture() {
        val queue = IntegratedAssistantRequestQueue()
        val request = queue.request(autoSubmit = false)

        assertTrue(queue.cancel(request.id))
        assertFalse(queue.markDestinationReady(request.id, "chat"))
        assertNull(queue.claim(request.id, "chat"))
        assertFalse(queue.isLatest(request.id))
        assertFalse(queue.state.value.isBusy)
        assertNull(queue.state.value.status)
    }

    @Test
    fun completionCanDeliverOnlyOnceAndRetainsLatestInvocationIdentity() {
        val queue = IntegratedAssistantRequestQueue()
        val request = queue.request(autoSubmit = false)
        assertTrue(queue.markDestinationReady(request.id, "chat"))
        assertEquals(request, queue.claim(request.id, "chat"))

        assertTrue(queue.finish(request.id))
        assertFalse(queue.finish(request.id))
        assertTrue(queue.isLatest(request.id))
        assertFalse(queue.state.value.isBusy)
        assertFalse(queue.state.value.isCapturing)
        assertNull(queue.state.value.active)
    }

    @Test
    fun staleClaimDoesNotConsumeTheLatestPendingRequest() {
        val queue = IntegratedAssistantRequestQueue()
        val first = queue.request(autoSubmit = true)
        val second = queue.request(autoSubmit = false)

        assertTrue(queue.markDestinationReady(second.id, "chat"))
        assertNull(queue.claim(first.id, "chat"))
        assertEquals(second, queue.state.value.pending)
        assertEquals(second, queue.claim(second.id, "chat"))
    }

    @Test
    fun emptyQueueDoesNotOwnAnInvocation() {
        val queue = IntegratedAssistantRequestQueue()

        assertFalse(queue.isLatest(0L))
        assertFalse(queue.finish(0L))
        assertNull(queue.claim(0L, "chat"))
        assertFalse(queue.state.value.isBusy)
    }

    @Test
    fun manualCancelAfterCaptureFinishesInvalidatesPendingAutoSubmit() {
        val queue = IntegratedAssistantRequestQueue()
        val request = queue.request(autoSubmit = true)
        assertTrue(queue.markDestinationReady(request.id, "chat"))
        assertEquals(request, queue.claim(request.id, "chat"))
        assertTrue(queue.finish(request.id))

        assertTrue(queue.cancelLatest())
        assertFalse(queue.isLatest(request.id))
        assertTrue(queue.state.value.latestRequestCancelled)
        assertFalse(queue.cancelLatest())
    }

    @Test
    fun normalCaptureDisposalPreservesCompletedTranscriptOwnership() {
        val queue = IntegratedAssistantRequestQueue()
        val request = queue.request(autoSubmit = true)
        assertTrue(queue.markDestinationReady(request.id, "chat"))
        assertEquals(request, queue.claim(request.id, "chat"))
        assertTrue(queue.finish(request.id))

        assertFalse(queue.cancelForDestination(request.id, "chat"))
        assertTrue(queue.isLatest(request.id))
        assertFalse(queue.state.value.latestRequestCancelled)
    }

    @Test
    fun disposingAnActiveCaptureInvalidatesItsInvocation() {
        val queue = IntegratedAssistantRequestQueue()
        val request = queue.request(autoSubmit = true)
        assertTrue(queue.markDestinationReady(request.id, "chat"))
        assertEquals(request, queue.claim(request.id, "chat"))

        assertTrue(queue.cancelForDestination(request.id, "chat"))
        assertFalse(queue.isLatest(request.id))
        assertFalse(queue.state.value.isBusy)
        assertFalse(queue.finish(request.id))
    }

    @Test
    fun staleCancellationAndDisposalCannotInvalidateANewerInvocation() {
        val queue = IntegratedAssistantRequestQueue()
        val first = queue.request(autoSubmit = true)
        assertTrue(queue.markDestinationReady(first.id, "chat"))
        assertEquals(first, queue.claim(first.id, "chat"))
        val second = queue.request(autoSubmit = false)

        assertFalse(queue.cancel(first.id))
        assertFalse(queue.cancelIfInFlight(first.id))
        assertTrue(queue.isLatest(second.id))
        assertEquals(second, queue.state.value.pending)
    }

    @Test
    fun newRequestAfterCancellationGetsFreshValidIdentity() {
        val queue = IntegratedAssistantRequestQueue()
        val first = queue.request(autoSubmit = true)
        queue.cancelLatest()
        val second = queue.request(autoSubmit = true)

        assertTrue(second.id > first.id)
        assertFalse(queue.isLatest(first.id))
        assertTrue(queue.isLatest(second.id))
        assertFalse(queue.state.value.latestRequestCancelled)
    }
}
