package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.skills.web.WebSearchRequest
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchSnapshot
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.skills.web.WebSearchPageReader
import io.github.ninbyo02.lami.skills.web.WebSearchPageClient

import io.github.ninbyo02.lami.skills.web.WebSearchSkill
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebSearchInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var state: WebSearchConversation
    private val owner = WebSearchOwner(45, "足立区 中央図書館 開館時間をネットで調べて", "/test/local-model.bin")

    private fun show(bindings: WebSearchHomeBindings? = null) {
        compose.runOnUiThread { compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        compose.setContent {
            MaterialTheme {
                val scope = rememberCoroutineScope()
                state = remember { WebSearchConversation(scope, bindings?.pageReader ?: WebSearchPageClient.shared) { WebSearchSkill.load(compose.activity) } }
                WebSearchPanel(state, bindings)
            }
        }
        compose.waitForIdle()
    }

    @Test fun cancellingTheVisibleSearchPanelNeverPreparesOrSubmitsAnAnswer() {
        val gate = CompletableDeferred<Unit>()
        val hit = WebSearchHit("公開資料", "https://example.org/reference", "説明文")
        val bindings = WebSearchHomeBindings(
            search = { request -> gate.await(); WebSearchSnapshot(request.query, listOf(hit)) },
            pageReader = WebSearchPageReader { page, _ -> error("Cancelled search must not fetch a page") },
        )
        show(bindings)
        compose.runOnIdle { state.start(owner, WebSearchRequest("図書館")) }
        compose.onNodeWithTag("web-search-cancel").performClick()
        gate.complete(Unit)
        compose.waitForIdle()
        compose.runOnIdle { assertFalse(state.busy); assertNull(state.ready); assertNull(state.failure) }
    }

    @Test fun changingTheSearchOwnerDropsLateResultsOnTheRealComposeLifecycle() {
        val gate = CompletableDeferred<Unit>()
        val hit = WebSearchHit("公開資料", "https://example.org/reference", "説明文")
        show(WebSearchHomeBindings(
            search = { request -> gate.await(); WebSearchSnapshot(request.query, listOf(hit)) },
            pageReader = WebSearchPageReader { page, _ -> WebSearchSource(page) },
        ))
        compose.runOnIdle { state.start(owner, WebSearchRequest("図書館")) }
        compose.waitForIdle()
        compose.runOnIdle { state.invalidateUnless(owner.copy(chatId = 99)) }
        gate.complete(Unit)
        compose.waitForIdle()
        compose.runOnIdle { assertFalse(state.busy); assertNull(state.ready) }
    }

    @Test fun liveDuckDuckGoWorksInTheCompactChatPanelAndReleasesTheBrowserBeforePreparingTheAnswer() {
        assumeTrue("Explicit opt-in for a real public query", InstrumentationRegistry.getArguments().getString("webSearchLive") == "true")
        show()
        val started = SystemClock.elapsedRealtime()
        compose.runOnIdle { state.start(owner, WebSearchRequest("足立区 中央図書館 開館時間")) }
        compose.waitUntil(40_000) { state.ready != null || state.failure != null || state.pending?.stage == WebSearchStage.CONFIRMING }
        val output = JSONObject().put("elapsed_ms", SystemClock.elapsedRealtime() - started)
        compose.runOnIdle {
            output.put("failure", state.failure?.message)
                .put("needs_confirmation", state.pending?.stage == WebSearchStage.CONFIRMING)
            state.ready?.context?.let { context ->
                output.put("skill_version", context.skill.version).put("query", context.snapshot.query)
                    .put("model_instructions", context.modelInstructions)
                    .put("external_evidence", context.evidenceBlock())
                    .put("sources", JSONArray(context.sources.map { source ->
                        JSONObject().put("title", source.hit.title).put("url", source.hit.url)
                            .put("body_status", source.bodyStatus.name).put("body", source.body)
                    }))
            }
        }
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        File(target.filesDir, "web-search-live-result.json").writeText(output.toString(2))
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { image ->
            File(target.filesDir, "web-search-live.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
        }
        compose.runOnIdle {
            assertNull(output.toString(), state.failure)
            assertNotEquals(output.toString(), WebSearchStage.CONFIRMING, state.pending?.stage)
            val context = requireNotNull(state.ready).context
            assertTrue(context.sources.isNotEmpty())
            assertTrue(context.sources.any { it.hit.url.startsWith("https://www.city.adachi.tokyo.jp/") })
            assertTrue("At least one real page body must be read: $output", context.sources.any { it.bodyStatus == WebSearchBodyStatus.READ })
            assertNull(state.pending)
            assertNotNull(state.takeReady(owner))
            assertNull(state.takeReady(owner))
        }
    }
}
