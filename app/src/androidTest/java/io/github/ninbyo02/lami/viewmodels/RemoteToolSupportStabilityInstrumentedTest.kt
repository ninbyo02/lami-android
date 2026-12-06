package io.github.ninbyo02.lami.viewmodels

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.ui.screens.home.ModelToolCheckConfiguration
import io.github.ninbyo02.lami.ui.screens.home.ModelCheckFeature
import io.github.ninbyo02.lami.ui.screens.home.ModelCheckHistoryEntry
import io.github.ninbyo02.lami.ui.screens.home.ModelCheckHistoryStore
import io.github.ninbyo02.lami.ui.screens.home.ModelCheckOutcome
import io.github.ninbyo02.lami.ui.screens.home.ModelCheckSubject
import io.github.ninbyo02.lami.ui.screens.home.failureMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in live checks using synthetic function calls; never runs device tools. */
@RunWith(AndroidJUnit4::class)
class RemoteToolSupportStabilityInstrumentedTest {
    @Test
    fun functionRoundTripsSurviveIdleConnectionsAndModelChanges() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("liveToolStability") == "true")
        val baseUrl = requireNotNull(arguments.getString("liveToolBaseUrl"))
        val names = arguments.getString("liveToolModels")?.split(',')?.filter(String::isNotBlank)
            ?: listOf("Gemma-4-12B-it-GGUF", "Gemma-4-12B-it-MTP-GGUF")
        val runs = arguments.getString("liveToolRuns")?.toIntOrNull()?.coerceIn(2, 50) ?: 10
        val idleMs = arguments.getString("liveToolIdleMs")?.toLongOrNull()?.coerceIn(0L, 15_000L) ?: 8_000L
        val warmVideoAudio = arguments.getString("liveToolWarmVideoAudio") == "true"
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val provider = RemoteProvider.LEMONADE
        val models = fetchAvailableModelsFromServer(baseUrl, provider).filter { it.name in names }
        assertEquals(names.toSet(), models.map { it.name }.toSet())
        val records = JSONArray()
        val failures = mutableListOf<String>()
        fun record(name: String, feature: String, detail: Any, passed: Boolean, elapsedMs: Long) {
            val timestamp = System.currentTimeMillis()
            records.put(JSONObject().put("model", name).put("feature", feature).put("passed", passed)
                .put("detail", detail.toString()).put("elapsedMs", elapsedMs).put("timestamp", timestamp))
            val model = models.single { it.name == name }
            val subject = ModelCheckSubject.remote(provider, requireNotNull(remoteToolProbeUrl(provider, baseUrl)).toString(),
                name, model.videoConfigurationKey)
            val kind = when (feature) {
                "picture" -> ModelCheckFeature.VIDEO
                "videoAudio" -> ModelCheckFeature.VIDEO_AUDIO
                else -> ModelCheckFeature.TOOLS
            }
            val unsupported = (detail as? RemoteToolProbeResult)?.support == RemoteToolSupport.UNSUPPORTED ||
                (detail as? RemoteVideoProbeResult)?.support == RemoteVideoSupport.UNSUPPORTED
            val reason = when (detail) {
                is RemoteVideoProbeResult -> detail.failureMessage(feature == "videoAudio")
                is RemoteToolProbeResult -> if (detail.failure == RemoteToolProbeFailure.NETWORK) "サーバーとの通信が途切れました。"
                    else "関数チェックを完了できませんでした。".takeUnless { passed }
                else -> null
            }
            assertTrue(ModelCheckHistoryStore(context).record(subject, ModelCheckHistoryEntry(
                feature = kind, outcome = if (passed) ModelCheckOutcome.PASSED else if (unsupported)
                    ModelCheckOutcome.UNSUPPORTED else ModelCheckOutcome.FAILED,
                checkedAtMs = timestamp, detail = reason, source = "実機テスト",
                resultCode = if (kind == ModelCheckFeature.TOOLS) (if (passed) "VERIFIED" else "ERROR") else null,
            )))
            context.filesDir.resolve("remote_tool_stability.json").writeText(records.toString(2))
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putString("stream", "$name $feature passed=$passed $detail\n")
            })
            if (!passed) failures += "$name $feature: $detail"
        }
        for (name in names) {
            val model = models.single { it.name == name }
            if (warmVideoAudio) {
                val start = SystemClock.elapsedRealtime()
                val picture = probeRemoteVideoSupport(context, provider, baseUrl, name, manual = true)
                record(name, "picture", picture, picture.support == RemoteVideoSupport.SUPPORTED,
                    SystemClock.elapsedRealtime() - start)
                val audioStart = SystemClock.elapsedRealtime()
                val audio = probeRemoteVideoAudioSupport(context, provider, baseUrl, name, model.transcribesVideoAudioSeparately)
                record(name, "videoAudio", audio, audio.support == RemoteVideoSupport.SUPPORTED,
                    SystemClock.elapsedRealtime() - audioStart)
            }
            var allPassed = true
            repeat(runs) { index ->
                if (index == runs / 2) delay(idleMs)
                val start = SystemClock.elapsedRealtime()
                val result = probeRemoteToolSupport(provider, baseUrl, name)
                val passed = result.support == RemoteToolSupport.SUPPORTED
                record(name, "functions-${index + 1}", result, passed, SystemClock.elapsedRealtime() - start)
                allPassed = allPassed && passed
            }
            if (allPassed) {
                val key = requireNotNull(ModelToolCheckConfiguration(listOf(
                    provider.storageValue, requireNotNull(remoteToolProbeUrl(provider, baseUrl)).toString(),
                    name, model.videoConfigurationKey.orEmpty(),
                )).storageKey())
                assertTrue(context.getSharedPreferences("model_tool_checks", Context.MODE_PRIVATE).edit()
                    .putString(key, ToolProbeResult.VERIFIED.name).commit())
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
