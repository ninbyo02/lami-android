package io.github.ninbyo02.lami.laya

import org.junit.Assert.*
import org.junit.Test

class LayaPendingRequestsTest {
    @Test fun cancellingOneRequestDoesNotCancelAnotherAndDeadlineIsExclusive() {
        val pending = LayaPendingRequests()
        val first = checkNotNull(pending.admit(1, 1_000))
        val second = checkNotNull(pending.admit(2, 1_000))
        pending.cancel(1)
        assertFalse(first.isCurrent(100))
        assertTrue(second.isCurrent(999))
        assertFalse(second.isCurrent(1_000))
    }

    @Test fun boundsPendingWorkAndRejectsInvalidOrDuplicateIds() {
        val pending = LayaPendingRequests(2)
        assertNull(pending.admit(0, 100))
        val first = checkNotNull(pending.admit(1, 100))
        assertNull(pending.admit(1, 100))
        assertNotNull(pending.admit(2, 100))
        assertNull(pending.admit(3, 100))
        pending.finish(1, first)
        assertNotNull(pending.admit(3, 100))
    }

    @Test fun aLateFinishCannotRemoveAnotherTicketWithTheSameId() {
        val pending = LayaPendingRequests(1)
        val old = checkNotNull(pending.admit(1, 100))
        pending.finish(1, old)
        val current = checkNotNull(pending.admit(1, 200))
        pending.finish(1, old)
        assertNull(pending.admit(2, 200))
        pending.cancel(1)
        assertFalse(current.isCurrent(10))
    }

    @Test fun shutdownCancelsAllTicketsAndRejectsFurtherWork() {
        val pending = LayaPendingRequests()
        val first = checkNotNull(pending.admit(1, 100))
        val second = checkNotNull(pending.admit(2, 100))
        pending.close()
        pending.close()
        assertFalse(first.isCurrent(10))
        assertFalse(second.isCurrent(10))
        assertNull(pending.admit(3, 100))
    }

    @Test fun cancelledOrExpiredQueuedWorkNeverExecutesAndStillFreesItsSlot() {
        val pending = LayaPendingRequests(2)
        val cancelled = checkNotNull(pending.admit(1, 1_000))
        val expired = checkNotNull(pending.admit(2, 20))
        pending.cancel(1)
        var calls = 0
        for ((id, ticket) in listOf(1L to cancelled, 2L to expired)) {
            try { if (ticket.isCurrent(20)) calls++ } finally { pending.finish(id, ticket) }
        }
        assertEquals(0, calls)
        assertNotNull(pending.admit(3, 1_000))
        assertNotNull(pending.admit(4, 1_000))
    }
}
