package io.github.ninbyo02.lami.tts

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** Test-only foreground control. It does not launch ChatScreen or change ordinary preferences. */
internal class QwenBenchmarkForeground private constructor(
    private val scenario: ActivityScenario<Activity>,
) : AutoCloseable {
    fun snapshot(): JSONObject {
        var focused = false
        var finishing = false
        scenario.onActivity { activity ->
            focused = activity.hasWindowFocus()
            finishing = activity.isFinishing
        }
        return JSONObject().put("class", ACTIVITY)
            .put("resumed", scenario.state == Lifecycle.State.RESUMED)
            .put("window_focused", focused).put("finishing", finishing)
    }

    fun requireVisible(): JSONObject = snapshot().also {
        check(it.getBoolean("resumed") && it.getBoolean("window_focused") &&
            !it.getBoolean("finishing")) {
            "Synthetic benchmark Activity is not resumed and focused: $it"
        }
    }

    override fun close() {
        try {
            scenario.close()
        } catch (failure: Throwable) {
            runCatching { finishBenchmarkActivities() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    companion object {
        const val ACTIVITY = "io.github.ninbyo02.lami.tts.LamiQwenForegroundBenchmarkActivity"
        const val SCOPE = "Synthetic plain debug Activity only; the Activity does not load chat UI, history, settings or models"

        fun requested(arguments: Bundle, key: String): Boolean =
            arguments.getString(key)?.let {
                require(it == "true" || it == "false") { "$key must be true or false" }
                it == "true"
            } ?: false

        suspend fun launch(context: Context): QwenBenchmarkForeground {
            var created: QwenBenchmarkForeground? = null
            try {
                val scenario = ActivityScenario.launch<Activity>(Intent().apply {
                    setClassName(context.packageName, ACTIVITY)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                })
                val active = QwenBenchmarkForeground(scenario)
                created = active
                withTimeout(10_000) {
                    while (true) {
                        val state = active.snapshot()
                        if (state.getBoolean("resumed") && state.getBoolean("window_focused") &&
                            !state.getBoolean("finishing")) break
                        delay(50)
                    }
                }
                return active
            } catch (failure: Throwable) {
                runCatching { created?.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                // Also handle launch throwing before it returns its ActivityScenario.
                runCatching { finishBenchmarkActivities() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }

        fun schedulerSnapshot(): JSONObject {
            val tid = Process.myTid()
            fun bounded(path: String): Any = runCatching {
                File(path).reader().use { reader ->
                    val chars = CharArray(256)
                    val count = reader.read(chars)
                    if (count < 0) "" else String(chars, 0, count).trim()
                }
            }.getOrNull() ?: JSONObject.NULL
            val cpus = runCatching {
                File("/proc/self/task/$tid/status").useLines { lines ->
                    lines.firstOrNull { it.startsWith("Cpus_allowed_list:") }
                        ?.substringAfter(':')?.trim()?.take(256)
                }
            }.getOrNull()
            return JSONObject().put("thread_id", tid)
                .put("process_cpuset", bounded("/proc/self/cpuset"))
                .put("thread_cpuset", bounded("/proc/self/task/$tid/cpuset"))
                .put("cpus_allowed_list", cpus ?: JSONObject.NULL)
        }

        private fun finishBenchmarkActivities() {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                val ours = Stage.values().flatMap { monitor.getActivitiesInStage(it) }
                    .filter { it.javaClass.name == ACTIVITY }.distinct()
                ours.forEach { it.finishAndRemoveTask() }
            }
        }
    }
}
