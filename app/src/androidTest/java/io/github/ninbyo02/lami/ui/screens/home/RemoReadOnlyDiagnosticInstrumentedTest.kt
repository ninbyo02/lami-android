package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.remotest.RemoLocalClient
import java.io.File
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in GET only. Never changes the output selection, registrations or learned buffer. */
@RunWith(AndroidJUnit4::class)
class RemoReadOnlyDiagnosticInstrumentedTest {
    @Test fun diagnoseTheSavedLearningEndpointWithoutTransmitting() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realRemoReadOnly") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = JSONObject().put("method", "GET").put("physical_ir", false)
            .put("source_settings_changed", false).put("from_android_phone", true).put("connected", false)
        try {
            val host = context.getSharedPreferences("lami_infrared", Context.MODE_PRIVATE).getString("host", null)
            if (host.isNullOrBlank()) report.put("status", "NO_SAVED_ENDPOINT")
            else {
                val diagnostic = RemoLocalClient(host).diagnose()
                report.put("endpoint", diagnostic.endpoint).put("connected", diagnostic.connected)
                    .put("status", diagnostic.status.name).put("http_status", diagnostic.httpStatus)
                    .put("message", diagnostic.message)
            }
        } catch (error: Exception) {
            // External network availability is evidence, not a reason to pretend a request passed.
            report.put("status", "CONNECTION_NOT_CONFIRMED").put("error_type", error.javaClass.simpleName)
        } finally {
            File(context.getExternalFilesDir(null), "real-remo-read-only-from-phone.json").writeText(report.toString(2))
        }
    }
}
