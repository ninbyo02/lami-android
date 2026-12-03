package io.github.ninbyo02.lami.assistant

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechRecognizer
import io.github.ninbyo02.lami.ui.screens.home.ChatLiveSpeechResult
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/** Opt-in diagnosis only: no auto-submit, model changes or recorded audio files. */
class AssistantVoiceDiagnosticInstrumentedTest {
    @Test(timeout = 150_000)
    fun reportsRecognizerAndAssistantRequestLifetime() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("assistantVoiceDiagnostic") == "true")
        val context = instrumentation.targetContext
        val verify = InstrumentationRegistry.getArguments().getString("assistantVerifyReadiness") == "true"
        val began = SystemClock.elapsedRealtime()
        val events = CopyOnWriteArrayList<JSONObject>()
        fun event(kind: String, detail: String) {
            events += JSONObject().put("ms", SystemClock.elapsedRealtime() - began)
                .put("kind", kind).put("detail", detail)
        }
        fun shell(command: String) {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .use { it.readBytes() }
        }
        fun findSettings(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.contentDescription?.toString() == "設定") return node
            for (index in 0 until node.childCount) findSettings(node.getChild(index))?.let { return it }
            return null
        }
        val application = context.applicationContext as Application
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            fun mark(activity: Activity, stage: String) = event("activity", "${activity.javaClass.simpleName}:$stage")
            override fun onActivityCreated(a: Activity, state: Bundle?) = mark(a, "created")
            override fun onActivityStarted(a: Activity) = mark(a, "started")
            override fun onActivityResumed(a: Activity) = mark(a, "resumed")
            override fun onActivityPaused(a: Activity) = mark(a, "paused")
            override fun onActivityStopped(a: Activity) = mark(a, "stopped")
            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = mark(a, "destroyed")
        }
        application.registerActivityLifecycleCallbacks(lifecycle)
        val observer = launch(Dispatchers.Default) {
            IntegratedAssistantRequests.state.collect { state ->
                event("request", "id=${state.latestId} cancelled=${state.latestRequestCancelled} " +
                    "pending=${state.pending?.id} active=${state.active?.id} destination=${state.captureDestinationId} status=${state.status}")
            }
        }
        val report = JSONObject()
            .put("on_device_available", SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
        try {
            val foreground = QwenBenchmarkForeground.launch(context)
            try {
                event("phase", "standalone-recognizer")
                val result = withTimeoutOrNull(6_000) {
                    ChatLiveSpeechRecognizer.recognize(context,
                        onListening = { event("recognizer", "ready") },
                        onSpeechStart = { event("recognizer", "speech-start") },
                        onSpeechEnd = { event("recognizer", "speech-end") })
                }
                report.put("standalone_result", when (result) {
                    is ChatLiveSpeechResult.Recognized -> "recognized-length=${result.text.length}"
                    is ChatLiveSpeechResult.Failed -> "failed:${result.message}"
                    else -> result?.toString() ?: "still-listening-at-six-seconds"
                })
                event("recognizer", report.getString("standalone_result"))
            } finally { foreground.close() }

            val extended = InstrumentationRegistry.getArguments().getString("assistantExtendedPaths") == "true"
            val backgroundOnly = InstrumentationRegistry.getArguments().getString("assistantBackgroundOnly") == "true"
            val phases = if (backgroundOnly) emptyList() else listOf("cold-main", "direct-main", "assist-entry") +
                if (extended) listOf("system-assist-key", "from-settings", "rapid-reinvoke") else emptyList()
            for (phase in phases) {
                val phaseStart = SystemClock.elapsedRealtime() - began
                event("phase", phase)
                if (phase == "from-settings") {
                    val settings = findSettings(instrumentation.uiAutomation.rootInActiveWindow)
                    assertTrue("The chat settings control must be available", settings != null)
                    assertTrue("Settings must open", settings!!.performAction(AccessibilityNodeInfo.ACTION_CLICK) ||
                        settings.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
                    delay(600)
                }
                suspend fun invoke(entry: Boolean) = withContext(Dispatchers.Main) {
                    val intent = if (entry) Intent(Intent.ACTION_ASSIST).setPackage(context.packageName)
                    else Intent(context, MainActivity::class.java).putExtra(EXTRA_ASSISTANT_START_LISTENING, true)
                    context.startActivity(intent.putExtra(EXTRA_ASSISTANT_AUTO_SUBMIT, false).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }
                if (phase == "system-assist-key") shell("input keyevent 219")
                else {
                    invoke(phase in listOf("assist-entry", "from-settings"))
                    if (phase == "rapid-reinvoke") { delay(60); invoke(true) }
                }
                delay(if (phase == "cold-main") 16_000 else 8_000)
                val latestId = IntegratedAssistantRequests.state.value.latestId
                if (verify) assertTrue("$phase must reach microphone readiness rather than silently cancel", events.any {
                    it.getLong("ms") >= phaseStart && it.getString("kind") == "request" &&
                        it.getString("detail").startsWith("id=$latestId ") &&
                        it.getString("detail").contains("status=話しかけてください")
                })
                event("test-cancel", phase)
                IntegratedAssistantRequests.cancelLatest()
                assertFalse("Cancellation must remove the active request", IntegratedAssistantRequests.state.value.isBusy)
                delay(1_500)
            }
            if (extended) {
                val backgroundStart = SystemClock.elapsedRealtime() - began
                event("phase", "background-stop")
                withContext(Dispatchers.Main) {
                    context.startActivity(Intent(context, MainActivity::class.java)
                        .putExtra(EXTRA_ASSISTANT_START_LISTENING, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }
                assertTrue("Capture must start before testing background stop", withTimeoutOrNull(10_000) {
                    IntegratedAssistantRequests.state.first { it.active != null && it.status?.startsWith("話しかけてください") == true }
                } != null)
                shell("input keyevent 3")
                assertTrue("Leaving the app must cancel capture", withTimeoutOrNull(5_000) {
                    IntegratedAssistantRequests.state.first { !it.isBusy && it.latestRequestCancelled }
                } != null)
                val stoppedId = IntegratedAssistantRequests.state.value.latestId
                delay(2_000)
                assertTrue("The app must really stop before testing an ordinary return", events.any {
                    it.getLong("ms") >= backgroundStart && it.getString("kind") == "activity" &&
                        it.getString("detail") == "MainActivity:stopped"
                })
                assertFalse("The request must stay inactive while the app is stopped", IntegratedAssistantRequests.state.value.isBusy)
                report.put("inactive_while_stopped", true)
                withContext(Dispatchers.Main) {
                    context.startActivity(Intent(context, MainActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }
                delay(1_500)
                assertTrue("Ordinary return must not restart an old microphone request",
                    IntegratedAssistantRequests.state.value.let { it.latestId == stoppedId && !it.isBusy })
                report.put("background_cancelled_without_restart", true)
            }
        } finally {
            withContext(NonCancellable) {
                IntegratedAssistantRequests.cancelLatest()
                observer.cancel()
                application.unregisterActivityLifecycleCallbacks(lifecycle)
                report.put("events", JSONArray(events.toList()))
                instrumentation.sendStatus(0, Bundle().apply { putString("assistant_voice_diagnostic", report.toString()) })
            }
        }
    }
}
