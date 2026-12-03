package io.github.ninbyo02.lami.ui.screens.home

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LightingCalibrationTraceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun standaloneSensorReadsCreateNoJournalAndOnlyTheLastTwoExplicitRunsAreKept() {
        val root = temporary.root
        val trace = AndroidLightingCalibrationTrace(root)
        trace.record(LightingCalibrationEvent("sensor.stable", reading = LightingLuxReading(100.0)))
        assertFalse(File(root, "lighting_calibration").exists())
        for (run in 1..3) {
            trace.record(LightingCalibrationEvent("calibration.start"))
            trace.record(LightingCalibrationEvent("sensor.stable", reading = LightingLuxReading(100.0 - run), sampleMs = 900))
            trace.record(LightingCalibrationEvent("result.failed", sends = 53, detail = "test failure $run"))
        }
        val directory = File(root, "lighting_calibration")
        assertEquals(setOf("latest.jsonl", "previous.jsonl"), directory.listFiles()!!.map { it.name }.toSet())
        val latest = File(directory, "latest.jsonl").readLines().map(::JSONObject)
        assertEquals(3, latest.size)
        assertEquals(53, latest.last().getInt("confirmedSends"))
        assertEquals("test failure 3", latest.last().getString("detail"))
        assertEquals(900, latest[1].getInt("sampleMs"))
        assertEquals("test failure 2", File(directory, "previous.jsonl").readLines().map(::JSONObject).last().getString("detail"))
    }

    @Test fun theJournalIsBoundedAndOptionalLoggingFailuresCannotBreakMeasurement() {
        val trace = AndroidLightingCalibrationTrace(temporary.root)
        trace.record(LightingCalibrationEvent("calibration.start"))
        repeat(3_000) { trace.record(LightingCalibrationEvent("sensor.stable", reading = LightingLuxReading(100.0))) }
        val file = File(temporary.root, "lighting_calibration/latest.jsonl")
        assertTrue(file.readLines().size <= 2_048)
        assertTrue(file.length() < 513_000)
        val broken = object : LightingLuxMeter, LightingCalibrationTrace {
            override suspend fun readStable() = LightingLuxReading(100.0)
            override fun close() = Unit
            override fun record(event: LightingCalibrationEvent) { error("storage unavailable") }
        }
        traceLightingCalibration(broken, "calibration.start")
        traceLightingCalibration(broken, "result.failed", sends = 53)
    }
}
