package io.github.ninbyo02.lami.assistant

import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.MainActivity
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in real Activity hand-off; every request is cancelled before speech can be submitted. */
class AssistantAutoSubmitIntentInstrumentedTest {
    @Test(timeout = 60_000)
    fun standardAssistDefaultsToSendingAndExplicitOptOutSurvives(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("assistantAutoSubmitIntentAudit") == "true")
        val context = instrumentation.targetContext
        val cases = JSONArray()
        val foreground = MutableStateFlow<MainActivity?>(null)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity) {
                if (stage == Stage.RESUMED) foreground.value = activity
                else if (foreground.value === activity) foreground.value = null
            }
        }
        var originalActivity: MainActivity? = null
        try {
            withContext(Dispatchers.Main.immediate) { monitor.addLifecycleCallback(listener) }
            val beforeForgery = IntegratedAssistantRequests.state.value.latestId
            withContext(Dispatchers.Main.immediate) {
                context.startActivity(Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra("io.github.ninbyo02.lami.assistant.START_LISTENING", true)
                    putExtra("io.github.ninbyo02.lami.assistant.AUTO_SUBMIT", true)
                    putExtra("io.github.ninbyo02.lami.assistant.SHOW_WHEN_LOCKED", true)
                    identifier = "unissued"
                })
            }
            originalActivity = withTimeout(15_000) { foreground.filterNotNull().first() }
            delay(300)
            assertEquals("Forged launcher extras must not start voice input", beforeForgery,
                IntegratedAssistantRequests.state.value.latestId)
            for (explicit in listOf<Boolean?>(null, false, true)) {
                if (explicit == true) {
                    val activity = checkNotNull(originalActivity)
                    withContext(Dispatchers.Main.immediate) { assertTrue(activity.moveTaskToBack(true)) }
                    withTimeout(5_000) { activity.lifecycle.currentStateFlow.first { it == Lifecycle.State.CREATED } }
                }
                val before = IntegratedAssistantRequests.state.value.latestId
                val next = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(15_000) {
                        IntegratedAssistantRequests.state.first {
                            it.latestId > before && (it.active ?: it.pending) != null
                        }
                    }
                }
                try {
                    withContext(Dispatchers.Main.immediate) {
                        if (explicit == null) {
                            context.startActivity(
                                Intent(context, AssistantEntryActivity::class.java)
                                    .setAction(Intent.ACTION_ASSIST)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        } else {
                            AssistantLauncher.launchAssist(context, autoSubmit = explicit)
                        }
                    }
                    val state = next.await()
                    val request = checkNotNull(state.active ?: state.pending)
                    IntegratedAssistantRequests.cancel(request.id)
                    assertEquals("The launch must retain its automatic-send choice", explicit ?: true, request.autoSubmit)
                    val activity = withTimeout(15_000) { foreground.filterNotNull().first() }
                    if (originalActivity == null) originalActivity = activity
                    assertSame("Foreground and background assist must reuse MainActivity", originalActivity, activity)
                    cases.put(JSONObject().put("explicit", explicit ?: JSONObject.NULL).put("auto_submit", request.autoSubmit))
                    delay(500)
                } finally { next.cancel(); IntegratedAssistantRequests.cancelLatest() }
            }
        } finally {
            IntegratedAssistantRequests.cancelLatest()
            withContext(NonCancellable + Dispatchers.Main.immediate) { monitor.removeLifecycleCallback(listener) }
            instrumentation.sendStatus(0, Bundle().apply { putString("assistant_auto_submit_intents", cases.toString()) })
        }
    }
}
