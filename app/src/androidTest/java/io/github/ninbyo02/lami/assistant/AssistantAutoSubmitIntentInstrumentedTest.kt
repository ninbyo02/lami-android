package io.github.ninbyo02.lami.assistant

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import android.os.Bundle
import org.junit.Assert.assertEquals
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
        try {
            for (explicit in listOf<Boolean?>(null, false, true)) {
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
                    cases.put(JSONObject().put("explicit", explicit ?: JSONObject.NULL).put("auto_submit", request.autoSubmit))
                    delay(500)
                } finally { next.cancel(); IntegratedAssistantRequests.cancelLatest() }
            }
        } finally {
            IntegratedAssistantRequests.cancelLatest()
            instrumentation.sendStatus(0, Bundle().apply { putString("assistant_auto_submit_intents", cases.toString()) })
        }
    }
}
