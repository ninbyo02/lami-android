package io.github.ninbyo02.lami.viewmodels

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteRequestOwnerTest {
    @Test
    fun `cancel in progress retains ownership of only the detached call and job`() {
        val owner = RemoteRequestOwner()
        val oldJob = Job()
        val nextJob = Job()
        val cancelling = CountDownLatch(1)
        val finishCancellation = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        var displayed: String? = "old"
        var nextCallCancelled = false
        try {
            val old = owner.begin(oldJob) {}
            owner.registerCall(old) {
                cancelling.countDown()
                assertTrue(finishCancellation.await(5, TimeUnit.SECONDS))
            }

            val cancellation = executor.submit { owner.cancel { displayed = null } }
            assertTrue(cancelling.await(5, TimeUnit.SECONDS))
            val next = owner.begin(nextJob) { displayed = "next" }
            owner.registerCall(next) { nextCallCancelled = true }
            finishCancellation.countDown()
            cancellation.get(5, TimeUnit.SECONDS)

            assertTrue(oldJob.isCancelled)
            assertTrue(nextJob.isActive)
            assertTrue(owner.isActive(next))
            assertFalse(nextCallCancelled)
            assertEquals("next", displayed)

            owner.cancel {}
            assertTrue(nextCallCancelled)
            assertTrue(nextJob.isCancelled)
        } finally {
            finishCancellation.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `attempt to register a call after supersession cancels only that call`() {
        val owner = RemoteRequestOwner()
        val old = owner.begin(Job()) {}
        val next = owner.begin(Job()) {}
        var nextCallCancelled = false
        var oldCallCancelled = false
        owner.registerCall(next) { nextCallCancelled = true }

        assertThrows(CancellationException::class.java) {
            owner.registerCall(old) { oldCallCancelled = true }
        }
        assertTrue(oldCallCancelled)
        assertFalse(nextCallCancelled)
        assertTrue(owner.isActive(next))

        owner.cancel {}
        assertTrue(nextCallCancelled)
    }

    @Test
    fun `old call and request completion cannot clear a replacement sharing the same job`() {
        val owner = RemoteRequestOwner()
        val job = Job()
        var oldCallCancelled = false
        val cancelOldCall = { oldCallCancelled = true }
        val old = owner.begin(job) {}
        owner.registerCall(old, cancelOldCall)

        val next = owner.begin(job) {}
        var nextCallCancelled = false
        owner.registerCall(next) { nextCallCancelled = true }
        assertTrue(oldCallCancelled)
        assertTrue(job.isActive)

        owner.releaseCall(old, cancelOldCall)
        owner.cancelCall(old)
        assertFalse(owner.publishIfActive(old) { error("Old request published") })
        assertFalse(owner.finish(old) { error("Old request finished the replacement") })
        assertFalse(nextCallCancelled)
        assertTrue(owner.isActive(next))

        owner.cancelCall(next)
        assertTrue(nextCallCancelled)
        assertTrue(job.isActive)
        owner.cancel {}
    }

    @Test
    fun `finishing a request keeps its generation valid only until the next transition`() {
        val owner = RemoteRequestOwner()
        val generation = owner.begin(Job()) {}
        assertFalse(owner.isIdleAt(generation))

        assertTrue(owner.finish(generation) {})
        assertFalse(owner.isActive(generation))
        assertTrue(owner.publishIfIdle(generation) { true })

        owner.cancel {}
        assertFalse(owner.isIdleAt(generation))
        assertFalse(owner.publishIfIdle(generation) { error("Invalidated generation published") })
    }
}
