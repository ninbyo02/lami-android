package io.github.ninbyo02.lami.ui.screens.home

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal data class LightingLuxWindow(
    val reading: LightingLuxReading,
    val stable: Boolean,
    val spread: Double,
    val drift: Double,
)

/** Time-weight an on-change sensor's held values; event frequency must not bias the measurement. */
internal fun lightingLuxWindow(events: List<Pair<Long, Double>>, nowMs: Long, resolution: Double): LightingLuxWindow? {
    val start = nowMs - 1_200
    if (events.isEmpty() || events.first().first > start) return null
    val values = ArrayList<Double>(13)
    var index = 0
    for (at in start..nowMs step 100) {
        while (index + 1 < events.size && events[index + 1].first <= at) index++
        values += events[index].second
    }
    val median = lightingMedian(values)
    val spread = values.max() - values.min()
    val noise = lightingMedian(values.map { abs(it - median) }) * 1.4826
    val half = values.size / 2
    val drift = abs(lightingMedian(values.take(half)) - lightingMedian(values.takeLast(half)))
    val spreadLimit = max(0.30, max(min(resolution * 0.75, 0.50), median * 0.002))
    val driftLimit = max(0.10, max(min(resolution * 0.25, 0.20), median * 0.00075))
    return LightingLuxWindow(LightingLuxReading(median, noise, resolution), spread <= spreadLimit && drift <= driftLimit, spread, drift)
}

private fun lightingMedian(values: List<Double>): Double {
    val sorted = values.sorted()
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
}
