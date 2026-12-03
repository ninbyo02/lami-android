package io.github.ninbyo02.lami.ui.screens.home

import java.io.Closeable
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class GenieXTextResidencyTest {
    @Test fun aBriefBackgroundIntervalKeepsTheExistingBinding() = runTest {
        var opened = 0
        var closed = 0
        val owner = GenieXTextResidency(this) { opened++; Closeable { closed++ } }
        owner.started()
        owner.stopped()
        runCurrent()
        advanceTimeBy(700)
        owner.started()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, opened)
        assertEquals(0, closed)
        owner.close()
        assertEquals(1, closed)
    }

    @Test fun backgroundExpiryReleasesWeightsAndTheNextVisitCanPrepareAgain() = runTest {
        var opened = 0
        var closed = 0
        val owner = GenieXTextResidency(this) { opened++; Closeable { closed++ } }
        owner.started()
        owner.stopped()
        runCurrent()
        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(0, closed)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, closed)
        owner.started()
        assertEquals(2, opened)
        owner.close()
        assertEquals(2, closed)
    }

    @Test fun disposalCancelsTheGraceAndLateEventsCannotReopenTheModel() = runTest {
        var opened = 0
        var closed = 0
        val owner = GenieXTextResidency(this) { opened++; Closeable { closed++ } }
        owner.started()
        owner.stopped()
        owner.close()
        owner.close()
        owner.started()
        owner.stopped()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, opened)
        assertEquals(1, closed)
    }
}
