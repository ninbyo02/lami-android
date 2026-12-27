package io.github.ninbyo02.lami.ui.screens.home

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.skills.web.WebSearchPageClient
import io.github.ninbyo02.lami.skills.web.WebSearchSkill
import io.github.ninbyo02.lami.tts.withoutWebSearchSources
import io.github.ninbyo02.lami.ui.screens.settings.GenieXModelSelection
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelRoutingSettings
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in check: explicitly supplied model metadata/image, real DDG, grounded answer. No settings writes. */
@RunWith(AndroidJUnit4::class)
class LiveVisualSearchInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun aPhotographedObjectCanBeDescribedSearchedAndAnsweredWithSources() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e liveVisualSearch true", args.getString("liveVisualSearch") == "true")
        val context = instrumentation.targetContext
        val image = File(requireNotNull(args.getString("liveVisualSearchImage")))
        assertTrue("A supplied test image is required", image.isFile)
        // Instrumentation uses isolated preferences. Supply a snapshot of the selected model, without
        // copying or changing production settings (which may also contain account credentials).
        val model = GenieXModel.fromJson(JSONObject(requireNotNull(args.getString("liveVisualSearchModel"))))
        val routing = LocalModelRoutingSettings(
            genieX = GenieXModelSelection(shared = model, sharedExplicit = true),
            preferredBackend = PreferredBackendDryRunSetting.fromStorage(args.getString("liveVisualSearchBackend")),
        )
        val route = requireNotNull(resolveConfiguredGenieXRoute(routing, readGenieXDeviceCapabilities(context), false))
        assertTrue("The selected local model must support images", route.model.imageInputSupported)
        val question = args.getString("liveVisualSearchQuestion") ?: "この照明のメーカーの候補をインターネットで探して"
        val owner = WebSearchOwner(0, question, "live-instrumented:${route.model.path}")
        val client = GenieXClient(context)
        lateinit var scope: CoroutineScope
        lateinit var state: LiveVisualSearch
        compose.runOnUiThread { compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        compose.setContent {
            MaterialTheme {
                scope = rememberCoroutineScope()
                state = remember {
                    LiveVisualSearch(WebSearchConversation(scope, WebSearchPageClient.shared) { WebSearchSkill.load(context) })
                }
                Column {
                    Text(state.statusTitle.orEmpty())
                    WebSearchPanel(state.web)
                    if (state.stage == null) LiveVisualSearchSources(state.sources)
                }
            }
        }
        compose.waitForIdle()
        val complete = AtomicBoolean()
        val failure = AtomicReference<Throwable?>()
        val report = JSONObject().put("model", route.model.displayName).put("compute", route.compute.value)
        var job: Job? = null
        compose.runOnIdle {
            job = scope.launch {
                try {
                    val result = state.lookup(owner, question, { true }) { prompt ->
                        client.generateReplyTraced(route, listOf(GenieXTurn("user", prompt, image.path)), {}, {}).text
                            .also { report.put("observation", it) }
                    }
                    report.put("query", result.evidence.snapshot.query)
                    report.put("sources", JSONArray(result.evidence.sources.map { source ->
                        JSONObject().put("title", source.hit.title).put("url", source.hit.url)
                            .put("body_status", source.bodyStatus.name)
                    }))
                    val replyContext = LocalReplyContext.create(webSearch = result.evidence)
                    val prompt = replyContext.withReplyContextAndDeviceTime(result.prompt)
                    val answer = client.generateReplyTraced(route, listOf(GenieXTurn("user", prompt, image.path)), {}, {}).text
                    val candidate = LocalInferenceOutputPolicy.evaluateLocalCandidate(question, answer)
                    assertEquals("The actual chat output policy must accept the answer", LocalInferenceOutputDisposition.ACCEPT, candidate.disposition)
                    report.put("answer", result.evidence.finalReply(candidate.acceptedText))
                    assertTrue(candidate.acceptedText.isNotBlank())
                    assertFalse("Candidate answer must not just send the user away to search", withoutWebSearchSources(candidate.acceptedText)
                        .contains("インターネットで検索してみてください"))
                    assertTrue(result.evidence.sources.isNotEmpty())
                } catch (problem: Throwable) {
                    report.put("failure", problem.toString())
                    failure.set(problem)
                } finally {
                    state.finish(owner)
                    File(context.filesDir, "live-visual-search-result.json").writeText(report.toString(2))
                    complete.set(true)
                }
            }
        }
        try {
            compose.waitUntil(180_000) { complete.get() || state.web.pending?.stage == WebSearchStage.CONFIRMING }
            assertNotEquals("Public search requires a human confirmation", WebSearchStage.CONFIRMING, state.web.pending?.stage)
            assertNull(report.toString(), failure.get())
            assertTrue(report.toString(), complete.get())
            instrumentation.sendStatus(0, Bundle().apply { putString("live_visual_search", report.toString()) })
        } finally {
            compose.runOnIdle { state.clear(); job?.cancel() }
        }
    }
}
