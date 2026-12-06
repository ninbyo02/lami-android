package io.github.ninbyo02.lami.skills.motion

const val LEVEL_CENTER_ARRIVAL = "バッチリ合いました！そのままキープしてね"
const val LEVEL_CENTER_HOLD = "いい感じ！その位置をキープ"

/** Confirm a quiet center for one second; rearm only after an observed departure. */
internal class DeviceLevelCenterTracker {
    var centered: Boolean = false
        private set
    var arrivalPending: Boolean = false
        private set
    private var armed = true
    private var nearSince: Long? = null
    private var lastUpdatedAt: Long? = null

    fun update(reading: DeviceMotionReading?, nowMs: Long) {
        lastUpdatedAt?.let { if (nowMs < it || nowMs - it > 750) invalidate() }
        lastUpdatedAt = nowMs
        if (reading == null || !reading.reliableTilt || !reading.screenUp ||
            !reading.tiltDegrees.isFinite() || reading.tiltDegrees < 0) {
            invalidate()
            return
        }
        if (reading.tiltDegrees > 0.2) {
            invalidate()
            armed = true
            return
        }
        if (reading.stability != DeviceStability.STILL) {
            invalidate()
            return
        }
        if (centered) return
        if (reading.tiltDegrees > 0.1) { nearSince = null; return }
        val since = nearSince ?: nowMs.also { nearSince = it }
        if (nowMs - since >= 1_000) {
            centered = true
            if (armed) { arrivalPending = true; armed = false }
        }
    }

    /** Missing/uncertain data clears the display and pending speech, without inventing a departure. */
    fun invalidate() { centered = false; arrivalPending = false; nearSince = null }
    fun acknowledgeArrival() { arrivalPending = false }
}
