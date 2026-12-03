package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class LightingAutoCalibrationTest {
    @Test fun measuresTheEntireRangeAndVerifiesTheMinimumBeforeReturningToFullOn() = runBlocking {
        for (steps in listOf(3, 10, 19, 40, 64, 100, MAX_LIGHTING_CALIBRATION_STEPS)) {
            val lamp = Lamp(steps)
            val result = LightingAutoCalibration(lamp, lamp::send).run()
            assertEquals(steps, result.steps)
            assertEquals(0, lamp.level)
            assertEquals(listOf(PanasonicLightingOperation.FULL_ON) + List(steps + 2) { PanasonicLightingOperation.DIMMER } +
                listOf(PanasonicLightingOperation.BRIGHTER, PanasonicLightingOperation.DIMMER, PanasonicLightingOperation.DIMMER, PanasonicLightingOperation.FULL_ON), lamp.sent)
        }
    }

    @Test fun unchangedOrFrozenSensorCannotCreateACalibration() = runBlocking {
        val constant = Lamp(19).apply { reading = { 200.0 } }
        assertFails { LightingAutoCalibration(constant, constant::send).run() }
        assertEquals(1 + MAX_INITIAL_LIGHTING_NO_CHANGE, constant.sent.size)
        val frozenAfterDimming = Lamp(19)
        frozenAfterDimming.reading = { if (frozenAfterDimming.sent.lastOrNull() == PanasonicLightingOperation.BRIGHTER) 10.0 else frozenAfterDimming.actualLux() }
        assertFails { LightingAutoCalibration(frozenAfterDimming, frozenAfterDimming::send).run() }
        assertNotEquals(PanasonicLightingOperation.FULL_ON, frozenAfterDimming.sent.last())
    }

    @Test fun ignoresAnUnobservedEarlyPressAndRejectsAnUnstableFinalReference() = runBlocking {
        val missed = Lamp(19).apply { ignoreFirstDim = true }
        assertEquals(19, LightingAutoCalibration(missed, missed::send).run().steps)
        val drifted = Lamp(19)
        drifted.reading = { drifted.actualLux() + if (drifted.sent.count { it == PanasonicLightingOperation.FULL_ON } >= 2) 30.0 else 0.0 }
        assertFails { LightingAutoCalibration(drifted, drifted::send).run() }
    }

    @Test fun preflightFailureSendsNothingAndALargeRangeStopsAtTheBound() = runBlocking {
        val failed = Lamp(19).apply { reading = { throw LightingAutoCalibrationException("unstable placement") } }
        assertFails { LightingAutoCalibration(failed, failed::send).run() }
        assertTrue(failed.sent.isEmpty())
        val huge = Lamp(MAX_LIGHTING_CALIBRATION_STEPS + 50)
        assertFails { LightingAutoCalibration(huge, huge::send).run() }
        assertEquals(MAX_LIGHTING_CALIBRATION_STEPS + 2, huge.sent.size)
    }

    @Test fun aWrongDirectionOrTooLittleLightNeverBecomesASavedStepCount() = runBlocking {
        val brightening = Lamp(19).apply { reading = { 200.0 + level } }
        assertFails { LightingAutoCalibration(brightening, brightening::send).run() }
        val dark = Lamp(19).apply { reading = { 0.1 } }
        assertFails { LightingAutoCalibration(dark, dark::send).run() }
        assertEquals(listOf(PanasonicLightingOperation.FULL_ON), dark.sent)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aSlowRealisticRangeContinuesPastTheReportedFiftyThreePressTimeout() = runTest {
        for (steps in listOf(64, 100, MAX_LIGHTING_CALIBRATION_STEPS)) {
            val lamp = Lamp(steps).apply { sendMs = 1_300; readMs = 2_000 }
            val started = testScheduler.currentTime
            val result = LightingAutoCalibration(lamp, lamp::send).run()
            assertEquals(steps, result.steps)
            assertEquals(steps + 7, lamp.sent.size)
            assertTrue(testScheduler.currentTime - started > 180_000)
            assertTrue(testScheduler.currentTime - started < AUTO_LIGHTING_CALIBRATION_TIMEOUT_MS)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aStalledPreparationStillStopsAtTheOverallDeadlineWithoutSending() = runTest {
        val sent = mutableListOf<PanasonicLightingOperation>()
        val meter = object : LightingLuxMeter {
            override suspend fun prepare() { delay(AUTO_LIGHTING_CALIBRATION_TIMEOUT_MS + 1) }
            override suspend fun readStable() = LightingLuxReading(200.0)
            override fun close() = Unit
        }
        assertFails { LightingAutoCalibration(meter, { sent += it }).run() }
        assertTrue(sent.isEmpty())
        assertEquals(AUTO_LIGHTING_CALIBRATION_TIMEOUT_MS, testScheduler.currentTime)
    }

    @Test fun onlyAFreshMeaningfulLuxChangeGetsTheShorterSettlingWindow() {
        val previous = LightingLuxReading(100.0, 0.05, 0.1)
        assertEquals(700L, lightingLuxSettlingDelayMs(previous, 100, 90.0, 101))
        assertEquals(2_000L, lightingLuxSettlingDelayMs(null, -1, 90.0, 101))
        assertEquals(2_000L, lightingLuxSettlingDelayMs(previous, 100, 90.0, 100))
        assertEquals(2_000L, lightingLuxSettlingDelayMs(previous, 100, 99.95, 101))
        assertEquals(2_000L, lightingLuxSettlingDelayMs(previous, 100, 100.0, 101))
    }

    @Test fun recordedHighLuxTransientsAreRereadBeforeTheyCanHideTheActualFourLuxDimming() = runBlocking {
        val lamp = Lamp(112, fullLux = 486.0, minimumLux = 25.0).apply { level = 112; ignoreFirstDim = true }
        var noisyFullSent = false
        var noisyDimSent = false
        var fullSettled = false
        val retries = mutableListOf<LightingCalibrationEvent>()
        val meter = object : LightingLuxMeter, LightingCalibrationTrace {
            override suspend fun readStable(): LightingLuxReading {
                val last = lamp.sent.lastOrNull()
                if (last == PanasonicLightingOperation.FULL_ON && !noisyFullSent) {
                    noisyFullSent = true
                    // Exact recorded sample from the user's failed run.
                    return LightingLuxReading(484.9875183105469, 4.589996337890625, 0.5400000214576721)
                }
                if (last == PanasonicLightingOperation.FULL_ON) fullSettled = true
                if (last == PanasonicLightingOperation.DIMMER && lamp.level > 0 && !noisyDimSent) {
                    noisyDimSent = true
                    return LightingLuxReading(482.01751708984375, 2.868743896484375, 0.5400000214576721)
                }
                // Synthetic quiet continuation, with a similar 4.1 lx change per actual step.
                return LightingLuxReading(lamp.actualLux(), 0.05, 0.54)
            }
            override fun record(event: LightingCalibrationEvent) { retries += event }
            override fun close() = Unit
        }
        val result = LightingAutoCalibration(meter, { operation ->
            if (operation == PanasonicLightingOperation.DIMMER) assertTrue(fullSettled)
            lamp.send(operation)
        }).run()
        assertEquals(112, result.steps)
        assertEquals(120, lamp.sent.size)
        assertEquals(2, retries.count { it.phase == "measurement.retry" })
        assertEquals(0, lamp.level)
    }

    @Test fun aShortUnchangedStartIsNotMisidentifiedAsTheMinimumOrAPositionProblem() = runBlocking {
        val lamp = Lamp(19).apply { ignoreDims = 3 }
        assertEquals(19, LightingAutoCalibration(lamp, lamp::send).run().steps)
        assertEquals(29, lamp.sent.size)
    }

    @Test fun aTemporaryPauseDuringDimmingContinuesWhenTheMinimumProbeShowsAnotherDrop() = runBlocking {
        val lamp = Lamp(112, fullLux = 486.0, minimumLux = 25.0).apply { ignoredDimCalls = setOf(20, 21) }
        assertEquals(112, LightingAutoCalibration(lamp, lamp::send).run().steps)
        assertEquals(123, lamp.sent.size)
        assertEquals(0, lamp.level)
    }

    @Test fun aNoisyPreflightDoesNotCauseAnyInfraredWrite() = runBlocking {
        var reads = 0
        val sent = mutableListOf<PanasonicLightingOperation>()
        val meter = object : LightingLuxMeter {
            override suspend fun readStable(): LightingLuxReading { reads++; return LightingLuxReading(485.0, 4.6, 0.54) }
            override fun close() = Unit
        }
        assertFails { LightingAutoCalibration(meter, { sent += it }).run() }
        assertEquals(5, reads)
        assertTrue(sent.isEmpty())
    }

    private suspend fun assertFails(block: suspend () -> Unit) {
        try { block(); fail("An uncertain measurement must not be accepted") }
        catch (_: LightingAutoCalibrationException) { }
    }

    private class Lamp(private val steps: Int, private val fullLux: Double = 200.0, private val minimumLux: Double = 10.0) : LightingLuxMeter {
        var level = 0
        var ignoreFirstDim = false
        var ignoreDims = 0
        var ignoredDimCalls = emptySet<Int>()
        private var dimCalls = 0
        var readMs = 0L
        var sendMs = 0L
        val sent = mutableListOf<PanasonicLightingOperation>()
        var reading: () -> Double = { actualLux() }
        fun actualLux() = fullLux - (fullLux - minimumLux) * level / steps
        suspend fun send(operation: PanasonicLightingOperation) {
            if (sendMs > 0) delay(sendMs)
            sent += operation
            level = when (operation) {
                PanasonicLightingOperation.FULL_ON -> 0
                PanasonicLightingOperation.DIMMER -> {
                    dimCalls++
                    when {
                        ignoreFirstDim -> { ignoreFirstDim = false; level }
                        ignoreDims > 0 -> { ignoreDims--; level }
                        dimCalls in ignoredDimCalls -> level
                        else -> (level + 1).coerceAtMost(steps)
                    }
                }
                PanasonicLightingOperation.BRIGHTER -> (level - 1).coerceAtLeast(0)
                else -> error("Unsupported operation")
            }
        }
        override suspend fun readStable(): LightingLuxReading {
            if (readMs > 0) delay(readMs)
            return LightingLuxReading(reading())
        }
        override fun close() = Unit
    }
}
