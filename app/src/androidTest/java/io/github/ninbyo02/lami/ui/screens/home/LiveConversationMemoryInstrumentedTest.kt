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
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Production memory, search coordinator and conversation controls; supplied ASR, image and web fixtures. */
@RunWith(AndroidJUnit4::class)
class LiveConversationMemoryInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val permission = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)
    @Before fun showActivity() = compose.activity.runOnUiThread {
        compose.activity.setShowWhenLocked(true)
        compose.activity.setTurnScreenOn(true)
        compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private class Capture(val callbacks: ChatLiveSpeechCallbacks) {
        val final = CompletableDeferred<ChatLiveSpeechResult>()
        @Volatile var closed = false
        fun say(text: String) = runBlocking {
            callbacks.audioFeedback.onEchoCancellationReady(true)
            callbacks.onSpeechStart(); callbacks.onPartialTranscript(text); callbacks.onSpeechEnd()
            final.complete(ChatLiveSpeechResult.Recognized(text))
        }
    }
    private inner class Recognition : ChatLiveSpeechRecognition {
        val captures = Channel<Capture>(Channel.UNLIMITED)
        override suspend fun recognize(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult {
            val capture = Capture(callbacks); captures.send(capture)
            return try { capture.final.await() } finally { capture.closed = true }
        }
        fun next(): Capture {
            var result: Capture? = null
            compose.waitUntil(8_000) {
                while (true) {
                    val candidate = captures.tryReceive().getOrNull() ?: break
                    if (!candidate.closed) { result = candidate; break }
                }
                result != null
            }
            return checkNotNull(result)
        }
    }
    private class Query(val request: WebSearchRequest) {
        val result = CompletableDeferred<WebSearchSnapshot>()
        fun finish(title: String) = result.complete(WebSearchSnapshot(request.query,
            listOf(WebSearchHit(title, "https://example.org/product", title))))
    }
    private inner class Fixture(private val audioOnly: Boolean = false) {
        val recognition = Recognition()
        val memory = LiveConversationMemory(SystemClock::elapsedRealtime)
        val camera = if (audioOnly) LiveConversationCamera() else null
        val scopeKey = LiveMemoryScope(7, 13, "mock-model")
        val original = listOf(ChatLiveCameraFrame(byteArrayOf(1), 100))
        val queries = mutableListOf<Query>()
        val delivered = mutableListOf<LiveMemoryRequest>()
        var descriptions = 0
        var enabled by mutableStateOf(true)
        var busy by mutableStateOf(false)
        var answer by mutableStateOf<String?>(null)
        var summary by mutableStateOf<String?>(null)
        lateinit var search: LiveVisualSearch
        lateinit var scope: CoroutineScope
        var token: LiveMemoryTurn? = null
        var job: Job? = null
        var serial = 0
        fun start(text: String, frames: List<ChatLiveCameraFrame>): Boolean {
            val plan = memory.prepare(scopeKey, text, frames, allowImages = !audioOnly)
            delivered += plan
            answer = null; summary = memory.summary()
            if (plan.clarification != null) { answer = plan.clarification; return true }
            if (plan.search == null) {
                answer = "説明の続きです。"; memory.complete(plan.turn, answer!!); summary = memory.summary()
                return true
            }
            token = plan.turn; busy = true
            val owner = WebSearchOwner(7, text, "memory-test:${++serial}")
            job = scope.launch {
                try {
                    val reply = search.answer(owner, text, { enabled && token === plan.turn },
                        { descriptions++; """{"category":"照明器具","features":["丸型"],"visible_text":[]}""" }, plan.search) { result, _ ->
                        result.evidence.sources.single().hit.title
                    }
                    search.snapshot()?.let { memory.rememberSearch(plan.turn, it, plan.frames) }
                    memory.complete(plan.turn, reply.value)
                    answer = reply.value
                } finally {
                    search.finish(owner)
                    if (token === plan.turn) { token = null; busy = false; summary = memory.summary() }
                }
            }
            return true
        }
        fun show() {
            compose.setContent {
                MaterialTheme {
                    scope = rememberCoroutineScope()
                    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
                    val reader = remember { WebSearchPageReader { hit, _ -> WebSearchSource(hit, hit.snippet, WebSearchBodyStatus.READ) } }
                    search = remember { LiveVisualSearch(WebSearchConversation(scope, reader) { WebSearchSkill.load(context) }) }
                    val bindings = remember { WebSearchHomeBindings({ request -> Query(request).also { queries += it }.result.await() }, reader) }
                    CompositionLocalProvider(LocalWebSearchHomeBindings provides bindings) {
                        ChatLiveConversationControls(ChatLiveConversationConfig(enabled, busy, LiveConversationMicPreference.AUTO,
                            onQuestion = { frames, text, _ -> start(text, frames) }, answer = answer, visualSearch = search,
                            continuation = { search.beginContinuation {
                                search.snapshot()?.let { memory.rememberSearch(token, it, delivered.last().frames) }
                                summary = memory.summary()
                            } }, memorySummary = summary,
                            onClearMemory = { memory.clear(); summary = null; search.clear() },
                            onInterrupt = {
                                search.snapshot()?.let { memory.rememberSearch(token, it, delivered.last().frames) }
                                memory.interrupt(token, delivered.lastOrNull()?.frames.orEmpty())
                                token = null; busy = false; job?.cancel(); search.clear(); summary = memory.summary(); true
                            }, camera = camera), cameraReady = true,
                            framesAt = { _, _ -> listOf(ChatLiveCameraFrame(byteArrayOf(9), SystemClock.elapsedRealtime())) },
                            recognition = recognition)
                    }
                }
            }
            compose.waitForIdle()
        }
        fun query(index: Int): Query { compose.waitUntil(8_000) { queries.size > index }; return queries[index] }
        fun say(text: String): LiveMemoryRequest {
            val count = compose.runOnIdle { delivered.size }
            val capture = recognition.next()
            compose.runOnIdle { capture.say("ラミィ、$text") }
            compose.waitUntil(8_000) { delivered.size > count }
            return compose.runOnIdle { delivered.last() }
        }
        fun close() = compose.runOnIdle { enabled = false; token = null; job?.cancel(); search.clear(); memory.clear() }
    }

    @Test fun aSpokenFollowUpAfterTheAnswerKeepsTheOriginalImageAndClearRevokesThatReference() {
        val f = Fixture(); f.show()
        try {
            compose.runOnIdle { f.start("予算1万円以下で日本製の照明の候補を探して", f.original) }
            val first = f.query(0)
            compose.runOnIdle { first.finish("最初の候補") }
            compose.waitUntil(8_000) { f.answer == "最初の候補" && !f.busy }
            val followUp = f.recognition.next()
            compose.runOnIdle { followUp.say("ラミィ、もう少し安い候補を探して") }
            val second = f.query(1)
            assertTrue(second.request.query.contains("1万円以下 日本製 価格の安い順"))
            compose.runOnIdle {
                assertEquals(1, f.descriptions)
                assertArrayEquals(byteArrayOf(1), f.delivered.last().frames.single().jpeg)
                second.finish("安い候補")
            }
            compose.waitUntil(8_000) { f.answer == "安い候補" && !f.busy }
            compose.onNodeWithTag("live-conversation-memory").assertIsDisplayed()
            compose.onNodeWithTag("live-conversation-memory-clear").assertIsDisplayed()
            File(compose.activity.filesDir, "live-conversation-memory.png").outputStream().use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            compose.onNodeWithTag("live-conversation-memory-clear").performClick()
            compose.onNodeWithTag("live-conversation-memory").assertDoesNotExist()
            val expired = f.recognition.next()
            compose.runOnIdle { expired.say("ラミィ、もっと安い候補を探して") }
            compose.waitUntil(8_000) { f.answer?.contains("検索対象が残っていません") == true }
            compose.runOnIdle { assertEquals(2, f.queries.size); assertEquals(1, f.descriptions) }
        } finally { f.close() }
    }

    @Test fun aSpokenContinuationUsesTheInterruptedRequestAndItsImage() {
        val f = Fixture(); f.show()
        try {
            compose.runOnIdle {
                val old = f.memory.prepare(f.scopeKey, "この機械の仕組みを説明して", f.original)
                f.memory.interrupt(old.turn, f.original)
                f.summary = f.memory.summary()
            }
            compose.onNodeWithTag("live-conversation-memory").assertIsDisplayed()
            val resume = f.recognition.next()
            compose.runOnIdle { resume.say("ラミィ、さっきの説明の続きをお願い") }
            compose.waitUntil(8_000) { f.delivered.isNotEmpty() }
            compose.runOnIdle {
                val request = f.delivered.last()
                assertNull(request.clarification)
                assertTrue(request.turn!!.context.contains("中断した未完了の依頼"))
                assertTrue(request.turn.context.contains("この機械の仕組み"))
                assertArrayEquals(byteArrayOf(1), request.frames.single().jpeg)
                assertTrue(f.queries.isEmpty())
                assertEquals("説明の続きです。", f.answer)
            }
        } finally { f.close() }
    }

    @Test fun audioOnlyConversationRecallsCorrectsAndClearsAnEarlyCondition() {
        val f = Fixture(audioOnly = true); f.show()
        try {
            f.say("朝の支度は7時まで")
            repeat(10) { f.say("別の話題その${it + 1}を教えて") }
            val recall = f.say("最初の条件で予定をまとめて")
            assertTrue(recall.frames.isEmpty())
            assertTrue(recall.turn!!.context.contains("\"朝の支度は7時まで\""))

            f.say("7時半に変更")
            compose.onNodeWithText("会話メモ：朝の支度は7時半まで", substring = true).assertIsDisplayed()
            compose.runOnIdle {
                val stopped = f.memory.prepare(f.scopeKey, "朝の支度は6時までに変更", emptyList(), allowImages = false)
                f.memory.interrupt(stopped.turn)
                f.memory.complete(stopped.turn, "6時までに変更しました。")
                f.summary = f.memory.summary()
            }
            val afterStop = f.say("最初の条件をもう一度教えて").turn!!.context
            assertTrue(afterStop.contains("\"朝の支度は7時半まで\""))
            assertFalse(afterStop.contains("6時まで"))

            compose.onNodeWithTag("live-conversation-memory-clear").performClick()
            compose.onNodeWithTag("live-conversation-memory").assertDoesNotExist()
            assertEquals("", f.say("最初の条件を教えて").turn!!.context)
        } finally { f.close() }
    }
}
