package io.github.ninbyo02.lami.ui.screens.home

import androidx.datastore.preferences.PreferencesProto
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.ui.screens.settings.GenieXModelSelection
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelRoutingSettings
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real selected vision model and an explicitly supplied existing image; no chat/settings writes. */
@RunWith(AndroidJUnit4::class)
class LiveConversationGreetingInstrumentedTest {
    @Test(timeout = 300_000)
    fun greetingsAnswerTheUserWithoutRecitingStyleRulesEvenAfterAnOldEcho(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Opt in with -e liveGreeting true", args.getString("liveGreeting") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = File(requireNotNull(args.getString("liveGreetingImage")))
        assertTrue(image.isFile)
        val preferences = File(context.filesDir, "datastore/ollama_settings.preferences_pb").inputStream().use {
            PreferencesProto.PreferenceMap.parseFrom(it)
        }
        val path = preferences.getPreferencesOrThrow("geniex_selected_model_path").string
        val model = GenieXModel.fromJson(JSONObject(preferences.getPreferencesOrThrow("geniex_models").string).getJSONObject(path))
        val settings = LocalModelRoutingSettings(genieX = GenieXModelSelection(shared = model, sharedExplicit = true),
            preferredBackend = PreferredBackendDryRunSetting.fromStorage(preferences.preferencesMap["lami_dev_preferred_backend_dry_run"]?.string))
        val route = requireNotNull(resolveConfiguredGenieXRoute(settings, readGenieXDeviceCapabilities(context), false))
        val client = GenieXClient(context)
        val report = JSONObject().put("model", model.displayName).put("compute", route.compute.value)
        val cases = JSONArray()
        report.put("cases", cases)
        val oldEcho = "はい、承知しました。今後は質問への回答を話し言葉の短い一文で始め、最初の一文は句点で終えます。見出しや箇条書き、文字の装飾は一切使用しません。"
        try {
            for (withEcho in listOf(false, true)) {
                val question = "こんにちは。いや"
                val current = GenieXTurn("user", question, image.path)
                val history = if (withEcho) listOf(GenieXTurn("user", "こんにちは"), GenieXTurn("assistant", oldEcho)) else emptyList()
                val turns = liveConversationGenieXTurns(history + current)
                assertEquals("system", turns.first().role)
                assertTrue(turns.all { it.orderedImagePaths.isEmpty() })
                val raw = withTimeout(100_000) { client.generateReplyTraced(route, turns, {}, {}).text }
                val candidate = LocalInferenceOutputPolicy.evaluateLocalCandidate(question, raw)
                val answer = candidate.acceptedText
                cases.put(JSONObject().put("prior_echo", withEcho).put("question", question).put("answer", answer))
                assertEquals(report.toString(), LocalInferenceOutputDisposition.ACCEPT, candidate.disposition)
                assertTrue(report.toString(), answer.contains("こんにちは"))
                assertFalse(report.toString(), isLiveConversationGuidanceEcho(answer))
                for (marker in listOf("話し言葉の短い一文", "文字の装飾", "返答方法への了承", "システムやアプリの指示", "今後は", "あなたはラミィ", "画像", "写真")) {
                    assertFalse("Unexpected style acknowledgment: $answer", answer.contains(marker))
                }
            }
            val visualQuestion = "こんにちは。この画像には何が写っていますか？"
            val visualTurns = liveConversationGenieXTurns(listOf(GenieXTurn("user", visualQuestion, image.path)))
            assertEquals(1, visualTurns.sumOf { it.orderedImagePaths.size })
            val visualRaw = withTimeout(100_000) { client.generateReplyTraced(route, visualTurns, {}, {}).text }
            val visual = LocalInferenceOutputPolicy.evaluateLocalCandidate(visualQuestion, visualRaw)
            cases.put(JSONObject().put("question", visualQuestion).put("answer", visual.acceptedText).put("image_inputs", 1))
            assertEquals(report.toString(), LocalInferenceOutputDisposition.ACCEPT, visual.disposition)
            assertFalse(isLiveConversationGuidanceEcho(visual.acceptedText))
            assertTrue(visual.acceptedText.contains("白") || visual.acceptedText.contains("丸") || visual.acceptedText.contains("照明"))
            report.put("passed", true)
        } catch (failure: Throwable) {
            report.put("failure", failure.toString())
            throw failure
        } finally {
            File(context.filesDir, "live-greeting-result.json").writeText(report.toString(2))
        }
    }
}
