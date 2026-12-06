package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import java.io.File
import org.json.JSONObject

/** Keeps only two local runs, with no conversation text, credentials, endpoint or raw IR data. */
internal class AndroidLightingCalibrationTrace(private val root: File) : LightingCalibrationTrace {
    private var active = false
    private var startedMs = 0L
    private var events = 0

    @Synchronized override fun record(event: LightingCalibrationEvent) {
        val directory = File(root, "lighting_calibration")
        val latest = File(directory, "latest.jsonl")
        if (event.phase == "calibration.start") {
            check(directory.mkdirs() || directory.isDirectory)
            val previous = File(directory, "previous.jsonl")
            if (latest.isFile) { check(!previous.exists() || previous.delete()); check(latest.renameTo(previous)) }
            startedMs = SystemClock.elapsedRealtime()
            events = 0
            active = true
        }
        if (!active || events >= 2_048 || latest.length() > 512_000) return
        val json = JSONObject().apply {
            put("version", 1); put("phase", event.phase); put("elapsedMs", SystemClock.elapsedRealtime() - startedMs)
            if (events == 0) put("startedAtEpochMs", System.currentTimeMillis())
            event.operation?.let { put("operation", it.name) }
            event.reading?.let { put("lux", it.lux); put("noise", it.noise); put("resolution", it.resolution) }
            event.steps?.let { put("steps", it) }; event.sends?.let { put("confirmedSends", it) }
            event.sampleMs?.let { put("sampleMs", it) }; event.detail?.let { put("detail", it.take(250)) }
        }
        latest.appendText(json.toString() + "\n", Charsets.UTF_8)
        events++
        if (event.phase.startsWith("result.")) active = false
    }
}
