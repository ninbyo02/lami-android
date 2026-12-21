package io.github.ninbyo02.lami.geniex

import java.io.Closeable
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GenieXSessionCleanupTest {
    @Test
    fun `idle and destroy cleanup detach a throwing session before attempting close`() {
        for (failure in listOf(IOException("close"), UnsatisfiedLinkError("close"))) {
            var session: Closeable? = null
            var calls = 0
            val reported = mutableListOf<Throwable>()
            session = Closeable {
                assertNull(session)
                calls++
                throw failure
            }
            assertFalse(closeGenieXSession(checkNotNull(session), null, { session = null }, reported::add))
            assertEquals(1, calls)
            assertNull(session)
            assertSame(failure, reported.single())

            session = Closeable { calls++ }
            assertTrue(closeGenieXSession(checkNotNull(session), null, { session = null }, reported::add))
            assertEquals(2, calls)
        }
    }

    @Test
    fun `cleanup failure is suppressed without replacing the original request failure`() {
        val inferenceFailure = IllegalStateException("generation failed")
        val closeFailure = IOException("cleanup failed")
        val reported = mutableListOf<Throwable>()
        assertFalse(closeGenieXSession(Closeable { throw closeFailure }, inferenceFailure, {}, reported::add))
        assertSame(closeFailure, inferenceFailure.suppressed.single())
        assertSame(closeFailure, reported.single())
    }
}
