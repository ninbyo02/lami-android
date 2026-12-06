package io.github.ninbyo02.lami.skills.motion

import org.junit.Assert.*
import org.junit.Test

class DeviceLevelCenterTrackerTest {
    private fun reading(degrees: Double = 0.05) = DeviceMotionReading(
        60, 1_200, degrees, 0.0, degrees, true, 0.0, 9.81, DeviceStability.STILL,
    )
    private fun settle(tracker: DeviceLevelCenterTracker, start: Long = 0, degrees: Double = 0.05) {
        for (time in start..(start + 1_000) step 100) tracker.update(reading(degrees), time)
    }

    @Test fun centerRequiresOneContinuousSecondAndArrivalIsAcknowledgedOnlyOnce() {
        val tracker = DeviceLevelCenterTracker()
        for (time in 0L..900L step 100) {
            tracker.update(reading(), time)
            assertFalse(tracker.centered)
            assertFalse(tracker.arrivalPending)
        }
        tracker.update(reading(), 1_000)
        assertTrue(tracker.centered)
        assertTrue(tracker.arrivalPending)
        tracker.acknowledgeArrival()
        settle(tracker, 1_100)
        assertTrue(tracker.centered)
        assertFalse(tracker.arrivalPending)
    }

    @Test fun smallDriftKeepsTheCenterButAnObservedDepartureRearmsTheNextArrival() {
        val tracker = DeviceLevelCenterTracker()
        settle(tracker)
        tracker.acknowledgeArrival()
        settle(tracker, 1_100, 0.15)
        tracker.update(reading(0.2), 2_200)
        assertTrue(tracker.centered)
        assertFalse(tracker.arrivalPending)
        tracker.update(reading(0.201), 2_300)
        assertFalse(tracker.centered)
        settle(tracker, 2_400)
        assertTrue(tracker.centered)
        assertTrue(tracker.arrivalPending)
    }

    @Test fun missingAndUncertainReadingsCancelPendingSpeechAndDoNotInventANewArrival() {
        val bad = listOf(null, reading().copy(stability = DeviceStability.SLIGHT),
            reading().copy(screenUp = false), reading().copy(gravityMagnitude = 20.0),
            reading().copy(tiltDegrees = Double.NaN))
        for (invalid in bad) {
            val tracker = DeviceLevelCenterTracker()
            settle(tracker)
            tracker.update(invalid, 1_100)
            assertFalse(tracker.centered)
            assertFalse(tracker.arrivalPending)
            settle(tracker, 1_200)
            assertTrue(tracker.centered)
            assertFalse("Uncertain data must not masquerade as a new departure", tracker.arrivalPending)
        }
    }

    @Test fun briefPassThroughTheCenterAndInterruptedObservationNeverConfirmIt() {
        val tracker = DeviceLevelCenterTracker()
        for (time in 0L..800L step 100) tracker.update(reading(), time)
        tracker.update(reading(0.11), 900)
        for (time in 1_000L..1_900L step 100) tracker.update(reading(), time)
        assertFalse(tracker.centered)
        tracker.update(reading(), 2_800)
        assertFalse("A gap in observation cannot count toward the one second", tracker.centered)
        settle(tracker, 2_900)
        assertTrue(tracker.centered)
    }

    @Test fun shakingCannotConfirmCenterAndInvalidationDoesNotReplayAPreviousArrival() {
        val tracker = DeviceLevelCenterTracker()
        for (time in 0L..3_000L step 100) tracker.update(reading().copy(stability = DeviceStability.STRONG), time)
        assertFalse(tracker.centered)
        settle(tracker, 3_100)
        tracker.acknowledgeArrival()
        tracker.invalidate()
        settle(tracker, 4_200)
        assertTrue(tracker.centered)
        assertFalse(tracker.arrivalPending)
    }
}
