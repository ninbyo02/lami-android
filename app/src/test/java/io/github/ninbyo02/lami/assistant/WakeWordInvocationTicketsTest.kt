package io.github.ninbyo02.lami.assistant

import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeWordInvocationTicketsTest {
    @Test fun commandCanOnlyBeConsumedOnceAndCannotBeInjected() {
        val tickets = WakeWordInvocationTickets { 10L }
        val detection = WakeWordDetection("こんにちは")
        val ticket = tickets.issue(detection)
        assertNull(tickets.consume("external intent"))
        assertEquals(detection, tickets.consume(ticket))
        assertNull(tickets.consume(ticket))
    }

    @Test fun replacementTimeoutAndDisableInvalidateTickets() {
        var now = 0L
        val tickets = WakeWordInvocationTickets { now }
        val old = tickets.issue(WakeWordDetection("a"))
        val latest = tickets.issue(WakeWordDetection("b"))
        assertNull(tickets.consume(old))
        tickets.discard(old)
        now = 15_000L
        assertNull(tickets.consume(latest))
        val stopped = tickets.issue(WakeWordDetection())
        tickets.discard()
        assertNull(tickets.consume(stopped))
    }
}
