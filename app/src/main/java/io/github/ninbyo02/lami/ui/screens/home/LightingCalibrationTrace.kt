package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation

internal data class LightingCalibrationEvent(
    val phase: String,
    val operation: PanasonicLightingOperation? = null,
    val reading: LightingLuxReading? = null,
    val steps: Int? = null,
    val sends: Int? = null,
    val sampleMs: Long? = null,
    val detail: String? = null,
)

internal fun interface LightingCalibrationTrace { fun record(event: LightingCalibrationEvent) }

/** Optional, local diagnostics must never interrupt an appliance operation or change its result. */
internal fun traceLightingCalibration(
    meter: LightingLuxMeter?, phase: String, operation: PanasonicLightingOperation? = null,
    reading: LightingLuxReading? = null, steps: Int? = null, sends: Int? = null, sampleMs: Long? = null, detail: String? = null,
) {
    runCatching { (meter as? LightingCalibrationTrace)?.record(LightingCalibrationEvent(phase, operation, reading, steps, sends, sampleMs, detail)) }
}
