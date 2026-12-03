package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.withTimeoutOrNull

// Allow the entire supported range plus two unchanged presses that establish the minimum.
internal const val MAX_INITIAL_LIGHTING_NO_CHANGE = 6
internal const val MAX_AUTO_LIGHTING_DIM_ATTEMPTS = MAX_LIGHTING_CALIBRATION_STEPS + 2 + MAX_INITIAL_LIGHTING_NO_CHANGE
internal const val MAX_AUTO_LIGHTING_SENDS = MAX_AUTO_LIGHTING_DIM_ATTEMPTS + 5
internal const val AUTO_LIGHTING_CALIBRATION_TIMEOUT_MS = 15 * 60_000L

internal data class LightingLuxReading(val lux: Double, val noise: Double = 0.0, val resolution: Double = 0.1) {
    init { require(lux.isFinite() && lux in 0.0..200_000.0 && noise.isFinite() && noise >= 0 && resolution.isFinite() && resolution > 0) }
}

internal interface LightingLuxMeter : AutoCloseable {
    suspend fun prepare() {}
    suspend fun readStable(): LightingLuxReading
}

internal class LightingAutoCalibrationException(val explanation: String) : IllegalStateException(explanation)
internal data class LightingAutoCalibrationResult(val steps: Int, val fullLux: Double, val minimumLux: Double)

/** Measures changes; never treats HTTP success, elapsed time, or a fixed press count as the minimum. */
internal class LightingAutoCalibration(
    private val meter: LightingLuxMeter,
    private val send: suspend (PanasonicLightingOperation) -> Unit,
    private val progress: (Int, LightingLuxReading) -> Unit = { _, _ -> },
) {
    suspend fun run(): LightingAutoCalibrationResult = withTimeoutOrNull(AUTO_LIGHTING_CALIBRATION_TIMEOUT_MS) {
        measureRange()
    } ?: throw LightingAutoCalibrationException("測定時間の上限（15分）に達しました。調整幅は登録していません。")

    private suspend fun measureRange(): LightingAutoCalibrationResult {
        traceLightingCalibration(meter, "calibration.start")
        meter.prepare()
        readMeasurement() // Verify a working, stationary sensor before the first IR write.
        send(PanasonicLightingOperation.FULL_ON)
        val full = readMeasurement()
        traceLightingCalibration(meter, "range.full", reading = full, steps = 0)
        requireMeasurement(full.lux >= 3.0, "全灯信号の後も照度が低い値のままです。全灯になったか、測定値が更新されているか確認してください。")
        val levels = mutableListOf(full)
        var previous = full
        var flat = 0
        for (attempt in 1..MAX_AUTO_LIGHTING_DIM_ATTEMPTS) {
            send(PanasonicLightingOperation.DIMMER)
            var measured = readMeasurement()
            if (measured.lux - previous.lux > increaseTolerance(previous, measured)) {
                traceLightingCalibration(meter, "range.recheck", reading = measured, steps = levels.lastIndex)
                measured = readMeasurement() // Settle a delayed full-on/IR response without issuing another command.
            }
            val tolerance = tolerance(previous, measured)
            val drop = previous.lux - measured.lux
            requireMeasurement(drop >= -increaseTolerance(previous, measured), "照度の上昇が続き、暗くする操作との対応を確認できませんでした。測定記録を保存して停止しました。")
            if (drop > tolerance) {
                levels += measured
                requireMeasurement(levels.lastIndex <= MAX_LIGHTING_CALIBRATION_STEPS, "調整幅が対応範囲を超えました。調整幅は登録していません。")
                flat = 0
            } else flat++
            previous = measured
            progress(levels.lastIndex, measured)
            traceLightingCalibration(meter, "range.dim", reading = measured, steps = levels.lastIndex)
            if (flat < 2) continue

            val steps = levels.lastIndex
            val floor = measured
            if (steps < 2 || full.lux - floor.lux < max(full.lux * 0.15, max(tolerance(full, floor) * 8, 3.0))) {
                // Early quiet readings can be entry into dimming mode or a delayed response, not the minimum.
                if (flat < MAX_INITIAL_LIGHTING_NO_CHANGE) continue
                throw LightingAutoCalibrationException("暗くする操作に対応する照度の変化を続けて確認できませんでした。照明の反応と測定値の更新を確認できず、登録せず停止しました。")
            }
            // A stale/frozen sensor cannot pass this reversible response check at the candidate minimum.
            send(PanasonicLightingOperation.BRIGHTER)
            val raised = readMeasurement()
            traceLightingCalibration(meter, "verify.brighter", reading = raised, steps = steps)
            val expectedRaised = levels[steps - 1]
            requireMeasurement(raised.lux - floor.lux > tolerance(floor, raised) &&
                abs(raised.lux - expectedRaised.lux) <= tolerance(raised, expectedRaised) * 2,
                "最小付近の明暗の反応を確認できません。調整幅は登録していません。")
            send(PanasonicLightingOperation.DIMMER)
            val returned = readMeasurement()
            traceLightingCalibration(meter, "verify.returned", reading = returned, steps = steps)
            requireMeasurement(abs(returned.lux - floor.lux) <= tolerance(returned, floor) * 2,
                "明るさが測定した最小値へ戻りませんでした。調整幅は登録していません。")
            send(PanasonicLightingOperation.DIMMER)
            val minimum = readMeasurement()
            traceLightingCalibration(meter, "verify.minimum", reading = minimum, steps = steps)
            if (floor.lux - minimum.lux > tolerance(minimum, floor)) {
                // The response resumed: this was a pause, not the minimum. Keep measuring it.
                levels += minimum
                requireMeasurement(levels.lastIndex <= MAX_LIGHTING_CALIBRATION_STEPS, "調整幅が対応範囲を超えました。調整幅は登録していません。")
                previous = minimum
                flat = 0
                progress(levels.lastIndex, minimum)
                traceLightingCalibration(meter, "range.continued", reading = minimum, steps = levels.lastIndex)
                continue
            }
            requireMeasurement(abs(minimum.lux - floor.lux) <= tolerance(minimum, floor),
                "最小の明るさを確定できませんでした。調整幅は登録していません。")
            send(PanasonicLightingOperation.FULL_ON)
            val restored = readMeasurement()
            traceLightingCalibration(meter, "verify.full", reading = restored, steps = steps)
            requireMeasurement(abs(restored.lux - full.lux) <= max(full.lux * 0.05, tolerance(restored, full) * 3),
                "測定前後の明るさが一致しません。スマホの位置や周囲の光を確認してやり直してください。")
            return LightingAutoCalibrationResult(steps, full.lux, floor.lux)
        }
        throw LightingAutoCalibrationException("調整回数が測定の上限に達しました。最小を確認できず、調整幅は登録していません。")
    }

    private fun tolerance(a: LightingLuxReading, b: LightingLuxReading): Double =
        max(0.15, max(min(max(a.resolution, b.resolution) * 0.5, 0.25),
            max(max(a.noise, b.noise) * 4, max(a.lux, b.lux) * 0.001)))

    private fun increaseTolerance(a: LightingLuxReading, b: LightingLuxReading): Double =
        max(tolerance(a, b), max(a.lux, b.lux) * 0.003)

    private suspend fun readMeasurement(): LightingLuxReading {
        repeat(5) {
            val reading = meter.readStable()
            val noiseLimit = max(0.12, max(min(reading.resolution * 0.5, 0.25), reading.lux * 0.001))
            if (reading.noise <= noiseLimit) return reading
            traceLightingCalibration(meter, "measurement.retry", reading = reading, detail = "noiseLimit=$noiseLimit")
        }
        throw LightingAutoCalibrationException("照度の揺れが大きく、減光と区別できる測定値を取得できませんでした。追加送信を止めて測定記録を保存しました。")
    }

    private fun requireMeasurement(condition: Boolean, message: String) {
        if (!condition) throw LightingAutoCalibrationException(message)
    }
}

/** Early readings require a new, meaningful lux change; a quiet on-change sensor still gets a full observation window. */
internal fun lightingLuxSettlingDelayMs(previous: LightingLuxReading?, previousEventMs: Long, latestLux: Double, latestEventMs: Long): Long {
    if (previous == null || latestEventMs <= previousEventMs) return 2_000L
    val changeThreshold = max(0.15, max(min(previous.resolution * 0.5, 0.25), max(previous.noise * 4, previous.lux * 0.001)))
    return if (abs(latestLux - previous.lux) > changeThreshold) 700L else 2_000L
}
