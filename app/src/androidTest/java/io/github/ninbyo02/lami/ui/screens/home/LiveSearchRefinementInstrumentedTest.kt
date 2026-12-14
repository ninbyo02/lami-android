package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.skills.web.*
import io.github.ninbyo02.lami.tts.LiveConversationSpeech
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Actual Compose ASR/search wiring with supplied image observations and offline web responses. */
@RunWith(AndroidJUnit4::class)
class LiveSearchRefinementInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permission = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    @Before fun showTestActivity() {
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
            compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private class Capture(val callbacks: ChatLiveSpeechCallbacks) {
        val final = CompletableDeferred<ChatLiveSpeechResult>()
        @Volatile var closed = false
        fun begin() = runBlocking {
            callbacks.audioFeedback.onEchoCancellationReady(true)
            callbacks.onSpeechStart()
        }
        fun finish(text: String) {
            callbacks.onPartialTranscript(text)
            callbacks.onSpeechEnd()
            final.complete(ChatLiveSpeechResult.Recognized(text))
        }
    }
    private inner class Recognition : ChatLiveSpeechRecognition {
        val captures = Channel<Capture>(Channel.UNLIMITED)
        override suspend fun recognize(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult {
            val capture = Capture(callbacks)
            callbacks.onListening()
            callbacks.audioFeedback.onEchoCancellationReady(true)
            captures.send(capture)
            return try { capture.final.await() } finally { capture.closed = true }
        }
        fun next(): Capture {
            var capture: Capture? = null
            compose.waitUntil(8_000) {
                while (true) {
                    val candidate = captures.tryReceive().getOrNull() ?: break
                    if (!candidate.closed) { capture = candidate; break }
                }
                capture != null
            }
            return checkNotNull(capture)
        }
    }
    private class Query(val request: WebSearchRequest) {
        val result = CompletableDeferred<WebSearchSnapshot>()
        fun complete(title: String) = result.complete(WebSearchSnapshot(request.query,
            listOf(WebSearchHit(title, "https://example.org/product", "候補資料"))))
    }

    private inner class Fixture(private val pcmGate: CompletableDeferred<Unit>? = null, private val holdProgress: Boolean = false) {
        val recognition = Recognition()
        val queries = mutableListOf<Query>()
        val questions = mutableListOf<String>()
        val progressLines = CopyOnWriteArrayList<String>()
        val progressPlays = AtomicInteger()
        private val voice = object : LiveConversationSpeech {
            override val isSpeaking = MutableStateFlow(false)
            override val offlineVoiceAvailable = MutableStateFlow<Boolean?>(true)
            override fun speak(text: String) = error("A progress reply must use its own track")
            override fun stop() = Unit
            override fun shutdown() = Unit
            override suspend fun prepareSearchProgress(text: String): FloatArray {
                progressLines += text
                pcmGate?.await()
                return floatArrayOf(0.1f)
            }
            override suspend fun playBackchannel(samples: FloatArray) {
                progressPlays.incrementAndGet()
                if (holdProgress) awaitCancellation()
            }
        }
        var stops = 0
        var enabled by mutableStateOf(true)
        var extraBusy by mutableStateOf(false)
        var answer by mutableStateOf<String?>(null)
        lateinit var state: LiveVisualSearch
        lateinit var scope: CoroutineScope
        var job: Job? = null
        val owner = WebSearchOwner(7, "写真に似た照明の候補をネットで探して", "live-test:7")
        fun show() {
            compose.setContent {
                MaterialTheme {
                    scope = rememberCoroutineScope()
                    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
                    val reader = remember { WebSearchPageReader { hit, _ -> WebSearchSource(hit, "候補資料", WebSearchBodyStatus.READ) } }
                    state = remember { LiveVisualSearch(WebSearchConversation(scope, reader) { WebSearchSkill.load(context) }) }
                    val bindings = remember { WebSearchHomeBindings({ request -> Query(request).also { queries += it }.result.await() }, reader) }
                    CompositionLocalProvider(LocalWebSearchHomeBindings provides bindings) {
                        ChatLiveConversationControls(ChatLiveConversationConfig(
                            enabled, state.stage != null || extraBusy, LiveConversationMicPreference.AUTO,
                            onQuestion = { _, text, _ -> questions += text; extraBusy = true; true },
                            answer = answer, visualSearch = state, backchannelVoice = voice,
                            continuation = { state.beginContinuation() },
                            onInterrupt = { stops++; state.clear(); job?.cancel(); true },
                        ), cameraReady = true,
                            framesAt = { _, _ -> listOf(ChatLiveCameraFrame(byteArrayOf(1), SystemClock.elapsedRealtime())) },
                            recognition = recognition)
                    }
                }
            }
            compose.runOnIdle {
                job = scope.launch {
                    try {
                        val result = state.answer(owner, owner.draft, { enabled },
                            { """{"category":"シーリングライト","features":["丸型"],"visible_text":[]}""" }) { lookup, _ ->
                            lookup.evidence.sources.single().hit.title
                        }
                        answer = result.value
                    } finally { state.finish(owner) }
                }
            }
        }
        fun query(index: Int): Query {
            compose.waitUntil(8_000) { queries.size > index }
            return queries[index]
        }
        fun askProgress() {
            val speech = recognition.next()
            compose.runOnIdle {
                speech.begin()
                speech.finish("ラミィ、いま何を調べてる？")
            }
        }
        fun close() = compose.runOnIdle { enabled = false; state.clear(); job?.cancel() }
    }

    @Test fun spokenConditionsUpdateTheSameImageSearchAndOnlyLatestCandidatesArePublished() {
        val f = Fixture()
        f.show()
        try {
            val old = f.query(0)
            f.askProgress()
            compose.waitUntil(5_000) { f.progressPlays.get() == 1 }
            compose.runOnIdle {
                assertEquals(listOf("候補を探しています。"), f.progressLines.toList())
                assertEquals(listOf(old), f.queries)
                assertEquals(0, f.stops)
                assertTrue(f.questions.isEmpty())
            }
            val budget = f.recognition.next()
            compose.runOnIdle { budget.begin(); budget.callbacks.onPartialTranscript("ラミィ、予算は") }
            compose.runOnIdle { assertEquals(0, f.stops); budget.finish("ラミィ、予算は1万円まで") }
            val withBudget = f.query(1)
            assertTrue(withBudget.request.query.contains("1万円以下"))
            val origin = f.recognition.next()
            compose.runOnIdle { origin.begin(); origin.finish("ラミィ、日本製を優先") }
            val latest = f.query(2)
            assertTrue(latest.request.query.contains("1万円以下 日本製"))
            compose.onNodeWithTag("live-search-conditions").assertIsDisplayed().assertTextEquals("更新した検索条件：1万円以下・日本製")
            compose.onNodeWithTag("live-search-refinement-hint").assertIsDisplayed()
            File(compose.activity.filesDir, "live-search-refinement.png").outputStream().use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            compose.runOnIdle { old.complete("古い候補"); withBudget.complete("途中の候補") }
            compose.runOnIdle { assertNull(f.answer); assertEquals(0, f.stops); assertTrue(f.questions.isEmpty()) }
            compose.runOnIdle { latest.complete("最新条件の候補") }
            compose.waitUntil(8_000) { f.answer != null }
            compose.runOnIdle { assertEquals("最新条件の候補", f.answer); assertEquals(0, f.stops) }
        } finally { f.close() }
    }

    @Test fun aFinalResultCancelsProgressThatIsStillWaitingForAudio() {
        val pcmGate = CompletableDeferred<Unit>()
        val f = Fixture(pcmGate = pcmGate)
        f.show()
        try {
            val query = f.query(0)
            f.askProgress()
            compose.waitUntil(5_000) { f.progressLines.isNotEmpty() }
            compose.runOnIdle { query.complete("照明の候補") }
            compose.waitUntil(5_000) { f.answer != null }
            pcmGate.complete(Unit)
            compose.runOnIdle {
                assertEquals("照明の候補", f.answer)
                assertEquals(0, f.progressPlays.get())
                assertEquals(0, f.stops)
                assertTrue(f.questions.isEmpty())
            }
        } finally { f.close() }
    }

    @Test fun hearingTheProgressReplyDoesNotCancelTheSearchOrIssueAQuestion() {
        val f = Fixture(holdProgress = true)
        f.show()
        try {
            val query = f.query(0)
            f.askProgress()
            compose.waitUntil(5_000) { f.progressPlays.get() == 1 }
            val echo = f.recognition.next()
            compose.runOnIdle { echo.begin(); echo.finish("候補を探しています。") }
            f.recognition.next()
            compose.runOnIdle {
                assertEquals(listOf(query), f.queries)
                assertEquals(0, f.stops)
                assertTrue(f.questions.isEmpty())
                assertNull(f.state.spokenProgress)
            }
        } finally { f.close() }
    }

    @Test fun searchStopRemainsImmediate() = assertInterrupt("検索をやめて")

    @Test fun anApplianceRequestKeepsItsNormalRoute() = assertInterrupt("ラミィ、エアコンを25度にして")

    private fun assertInterrupt(text: String) {
            val f = Fixture()
            f.show()
            try {
                f.query(0)
                val speech = f.recognition.next()
                compose.runOnIdle { speech.begin(); speech.callbacks.onPartialTranscript(text) }
                compose.runOnIdle { assertEquals(if (text == "検索をやめて") 1 else 0, f.stops); speech.finish(text) }
                compose.waitUntil(8_000) { f.stops == 1 }
                f.recognition.next()
                compose.runOnIdle {
                    assertNull(f.state.stage)
                    assertEquals(if (text == "検索をやめて") emptyList<String>() else listOf("エアコンを25度にして"), f.questions)
                    assertNull(f.answer)
                }
            } finally { f.close() }
    }
}
