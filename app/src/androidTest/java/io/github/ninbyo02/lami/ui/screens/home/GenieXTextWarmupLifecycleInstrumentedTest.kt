package io.github.ninbyo02.lami.ui.screens.home

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.PreferencesProto
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** A real app switch keeps warm weights; disposing chat still releases its native model. */
class GenieXTextWarmupLifecycleInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun briefBackgroundKeepsWeightsAndClosingChatReleasesThem() = runBlocking {
        assumeTrue("Pass -e genieXTextLifecycle true",
            InstrumentationRegistry.getArguments().getString("genieXTextLifecycle") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val stored = context.filesDir.resolve("datastore/ollama_settings.preferences_pb").inputStream()
            .use { PreferencesProto.PreferenceMap.parseFrom(it) }
        val path = stored.getPreferencesOrThrow("geniex_selected_model_path").string
        val model = GenieXModel.fromJson(JSONObject(stored.getPreferencesOrThrow("geniex_models").string).getJSONObject(path))
        val client = GenieXClient(context)
        val began = SystemClock.elapsedRealtime()
        val shown = mutableStateOf(true)
        fun trace(): String {
            val fd = instrumentation.uiAutomation.executeShellCommand("logcat -d -t 300 -v brief -s LamiLiveTiming:D")
            return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
        }
        compose.setContent {
            if (shown.value) GenieXChatWarmupEffects(client, GenieXRoute(model, ComputeTarget.NPU), enabled = true)
            Text("モデル準備試験")
        }
        val readyPattern = Regex("geniex_text_session_prepared request_id=([0-9]+) elapsed_ms=([0-9]+)")
        val prepared = withTimeout(25_000) {
            var found: MatchResult? = null
            while (found == null) {
                found = readyPattern.findAll(trace()).firstOrNull { it.groupValues[2].toLong() >= began }
                if (found == null) delay(40)
            }
            found
        }
        val owner = prepared.groupValues[1]
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        delay(700)
        assertFalse("A brief app switch must not discard the model", "geniex_session_released request_id=$owner " in trace())
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val requestedAt = SystemClock.elapsedRealtime()
        var request = 0L
        var firstToken = 0L
        val reply = client.generateTraced(GenieXRoute(model, ComputeTarget.NPU),
            listOf(io.github.ninbyo02.lami.geniex.GenieXTurn("user", "「はい」の一語だけを出力してください。")),
            onRequestSubmitted = { request = it }, onToken = { if (firstToken == 0L) firstToken = SystemClock.elapsedRealtime() })
        assertTrue("The resumed request must finish normally", "はい" in reply)
        assertTrue("Resuming must avoid a model reload", firstToken - requestedAt < 1_500)
        assertTrue("The same prepared weights must be used", "geniex_session_prepared_used request_id=$request " in trace())
        val closedAt = SystemClock.elapsedRealtime()
        compose.runOnUiThread { shown.value = false }
        compose.waitForIdle()
        val released = Regex("geniex_session_released request_id=$request elapsed_ms=([0-9]+)")
        val releaseAt = withTimeout(10_000) {
            var found: MatchResult? = null
            while (found == null) {
                found = released.findAll(trace()).firstOrNull { it.groupValues[1].toLong() >= closedAt }
                if (found == null) delay(40)
            }
            found.groupValues[1].toLong()
        }
        assertTrue(releaseAt >= closedAt)
        instrumentation.sendStatus(0, android.os.Bundle().apply {
            putString("geniex_text_lifecycle", JSONObject().put("kept_during_brief_background", true)
                .put("request_to_first_token_after_resume_ms", firstToken - requestedAt)
                .put("released_on_dispose", true).put("dispose_to_release_ms", releaseAt - closedAt).toString())
        })
    }
}
