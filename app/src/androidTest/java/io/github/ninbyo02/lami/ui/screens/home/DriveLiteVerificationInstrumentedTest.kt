package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DriveLiteVerificationInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun savedChatChecksEachCompletedAnswerIncludingRepeatedQuestions() {
        val database = ChatDatabase.getDatabase(compose.activity.applicationContext)
        val chat = runBlocking {
            val seed = Chat(title = "Drive Lite auto ${System.nanoTime()}")
            seed.copy(chatId = database.chatDao().insertChat(seed).toInt())
        }
        try {
            runBlocking {
                val messages = database.messageDao()
                messages.insertCompletedTurn(
                    Message(chatId = chat.chatId, message = "12 × 8 は？", isSendbyMe = true),
                    Message(chatId = chat.chatId, message = "95です。", isSendbyMe = false),
                )
                messages.insertCompletedTurn(
                    Message(chatId = chat.chatId, message = "平方根と累乗を計算してください。", isSendbyMe = true),
                    Message(
                        chatId = chat.chatId,
                        message = "(√81 + 2^3) × 2 = 34\n√2 ≈ 1.4142\n2^10 = 1000",
                        isSendbyMe = false,
                    ),
                )
                messages.insertCompletedTurn(
                    Message(chatId = chat.chatId, message = """\(2^3\) を使って計算してください。""", isSendbyMe = true),
                    Message(
                        chatId = chat.chatId,
                        message = """
                            $$
                            \frac{d}{dx}(x^2)=2x

                            $$\large f'(x)=2x$$

                            ### 定積分

                            $$\begin{aligned}
                            \int_0^2 f(x)\,dx &= F(2)-F(0) \\
                            &= (\sqrt{81} + 2^3) \times 2 \\
                            &= 33 \\
                            &= 34
                            \end{aligned}$$
                        """.trimIndent(),
                        isSendbyMe = false,
                    ),
                )
                for (question in listOf("4 x 5", "4 x 5 は？")) {
                    messages.insertCompletedTurn(
                        Message(chatId = chat.chatId, message = question, isSendbyMe = true),
                        Message(chatId = chat.chatId, message = "4 × 5 は 20 です。", isSendbyMe = false),
                    )
                }
                messages.insertMessage(
                    Message(
                        chatId = chat.chatId,
                        message = "1 + 2 = 4",
                        isSendbyMe = false,
                        status = MessageStatus.CANCELLED,
                    ),
                )
            }
            val chatList = compose.onNodeWithContentDescription("チャット一覧")
            compose.waitUntil(15_000) { chatList.isDisplayed() }
            chatList.performClick()
            compose.waitUntil(15_000) { compose.onAllNodes(hasText(chat.title)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(chat.title).performClick()

            val messages = compose.onNodeWithTag("chat-message-list")
            compose.waitUntil(15_000) { messages.isDisplayed() }
            val correction = compose.activity.getString(R.string.drive_lite_chat_corrected, "12 × 8 = 96")
            messages.performScrollToNode(hasText(correction))
            compose.onNodeWithText(correction).assertIsDisplayed()

            val expressions = listOf(
                R.string.drive_lite_chat_verified to "(√81 + 2^3) × 2 = 34",
                R.string.drive_lite_chat_verified to "√2 ≈ 1.4142",
                R.string.drive_lite_chat_corrected to "2^10 = 1024",
            )
            for ((label, equation) in expressions) {
                val status = compose.activity.getString(label, equation)
                messages.performScrollToNode(hasText(status))
                compose.onNodeWithText(status).assertIsDisplayed()
            }

            val latexCorrection = compose.activity.getString(R.string.drive_lite_chat_corrected, "(√{81} + 2^3) × 2 = 34")
            messages.performScrollToNode(hasText(latexCorrection))
            compose.onNodeWithText(latexCorrection).assertIsDisplayed()
            val latexVerified = compose.activity.getString(R.string.drive_lite_chat_verified, "(√{81} + 2^3) × 2 = 34")
            compose.onNodeWithText(latexVerified).assertIsDisplayed()
            compose.waitUntil(15_000) { hasRenderedMath(".math-block .katex .mtable") }
            compose.waitUntil(15_000) { hasRenderedMath("h3") }
            compose.waitUntil(15_000) { hasRenderedMath(".math-inline .katex .msupsub") }

            messages.performScrollToNode(hasText("Generation cancelled"))
            val verified = compose.activity.getString(R.string.drive_lite_chat_verified, "4 × 5 = 20")
            val repeatedChecks = compose.onAllNodes(hasText(verified))
            repeatedChecks.assertCountEquals(2)
            repeatedChecks[0].assertIsDisplayed()
            repeatedChecks[1].assertIsDisplayed()
            compose.onNodeWithText("Generation cancelled").assertIsDisplayed()
            val cancelled = compose.activity.getString(R.string.drive_lite_chat_corrected, "1 + 2 = 3")
            compose.onNodeWithText(cancelled).assertDoesNotExist()

            messages.performScrollToNode(hasText(latexCorrection))
            compose.waitUntil(15_000) { hasRenderedMath(".math-block .katex .mtable") }
            compose.onNodeWithText(latexVerified).assertIsDisplayed()
        } finally {
            runBlocking {
                val messages = database.messageDao()
                messages.getAllMessages(chat.chatId).first().forEach { messages.deleteMessage(it) }
                database.chatDao().deleteChat(chat)
            }
        }
    }

    @Test
    fun reusesTheRendererPreparedWhileTheAnswerWasStreaming() {
        val streaming = mutableStateOf(true)
        val prefix = "計算します。\n\n$$\n\\frac{6}{2}=3\n$$\n"
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                MaterialTheme {
                    PlainAssistantMessage(
                        message = if (streaming.value) prefix else prefix + "\n答えは3です。",
                        isStreaming = streaming.value,
                    )
                }
            }
        }

        val streamingUntil = SystemClock.elapsedRealtime() + 1_600
        compose.waitUntil(5_000) { SystemClock.elapsedRealtime() >= streamingUntil }
        var finishedAt = 0L
        compose.runOnUiThread {
            assertTrue(latexWebViews(compose.activity.window.decorView).none())
            finishedAt = System.currentTimeMillis()
            streaming.value = false
        }

        compose.waitUntil(15_000) { hasRenderedMath(".math-block .katex .mfrac") }
        assertTrue(latexDocumentMatches("performance.timeOrigin < $finishedAt"))
    }

    @Test
    fun reopensSavedMathWithTheSameRendererAndUpdatesItsContent() {
        val message = mutableStateOf<String?>("保存済み\n\n$$\\frac{6}{2}=3$$")
        val other = "別の回答\n\n$$\\sqrt{81}=9$$"
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                MaterialTheme {
                    message.value?.let { PlainAssistantMessage(it) }
                }
            }
        }
        compose.waitUntil(15_000) { hasRenderedMath(".math-block .katex .mfrac") }

        repeat(2) {
            compose.runOnUiThread { message.value = null }
            compose.waitForIdle()
            var reopenedAt = 0L
            compose.runOnUiThread {
                assertTrue(latexWebViews(compose.activity.window.decorView).none())
                reopenedAt = System.currentTimeMillis()
                message.value = other
            }
            compose.waitUntil(15_000) { hasRenderedMath(".math-block .katex .sqrt") }
            assertTrue(latexDocumentMatches("performance.timeOrigin < $reopenedAt"))
            assertFalse(hasRenderedMath(".math-block .katex .mfrac"))
        }
    }

    private fun hasRenderedMath(selector: String): Boolean =
        latexDocumentMatches("Boolean(document.querySelector('$selector'))")

    private fun latexDocumentMatches(predicate: String): Boolean {
        val found = AtomicBoolean()
        val completed = CountDownLatch(1)
        compose.runOnUiThread {
            val views = latexWebViews(compose.activity.window.decorView)
                .filter { it.isShown && it.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
                .toList()
            var remaining = views.size
            if (remaining == 0) completed.countDown()
            for (view in views) {
                view.evaluateJavascript(predicate) { result ->
                    if (result == "true") found.set(true)
                    if (--remaining == 0 || found.get()) completed.countDown()
                }
            }
        }
        return completed.await(2, TimeUnit.SECONDS) && found.get()
    }

    private fun latexWebViews(view: View): Sequence<WebView> = sequence {
        if (view is WebView && view.tag == "chat_latex_webview") yield(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) yieldAll(latexWebViews(view.getChildAt(index)))
        }
    }

    @Test
    fun calculusUsesJapaneseReadingsForLiveSpeechAndReplay() {
        val reply = """
            計算します。
            $$ f'(x)=3x^2-2 $$
            $$\int_0^2 x^3\,dx=\frac{16}{4}$$
        """.trimIndent()
        val replay = sanitizeAssistantTextForTts(reply)
        val live = assistantStreamingSpeechText(reply, final = true)
        for (speech in listOf(replay, live)) {
            assertTrue(speech, speech.contains("エフダッシュ"))
            assertTrue(speech, speech.contains("エックスの2乗"))
            assertTrue(speech, speech.contains("0から2まで"))
            assertTrue(speech, speech.contains("4分の16"))
            assertFalse(speech, speech.contains("$$") || speech.contains("\\int"))
        }
    }

    @Test
    fun chatToolsVerifiesAndCorrectsDecimalClaimsThenRejectsMalformedInput() {
        openFromChatTools()
        replace("drive_lite_left", "0.1")
        replace("drive_lite_right", "0.2")
        replace("drive_lite_claimed", "0.3")
        verify()
        assertStatus(R.string.drive_lite_verified)
        assertExpected("0.3")

        replace("drive_lite_claimed", "0.31")
        compose.onNodeWithTag("drive_lite_status").assertDoesNotExist()
        verify()
        assertStatus(R.string.drive_lite_corrected)
        assertExpected("0.3")

        replace("drive_lite_claimed", "?")
        verify()
        assertStatus(R.string.drive_lite_could_not_verify)
        compose.onNodeWithTag("drive_lite_expected").assertDoesNotExist()

        replace("drive_lite_claimed", "0.3" + " ".repeat(126))
        verify()
        assertStatus(R.string.drive_lite_could_not_verify)
        compose.onNodeWithTag("drive_lite_expected").assertDoesNotExist()
    }

    @Test
    fun chatToolsVerifiesUnitConversionAndThreshold() {
        openFromChatTools()
        selectKind("drive_lite_kind_conversion")
        replace("drive_lite_value", "150")
        replace("drive_lite_claimed", "1.5")
        verify()
        assertStatus(R.string.drive_lite_verified)
        assertExpected("1.5")

        selectKind("drive_lite_kind_threshold")
        replace("drive_lite_value", "1.49")
        replace("drive_lite_limit", "1.50")
        verify()
        assertStatus(R.string.drive_lite_verified)

        replace("drive_lite_value", "1.50")
        verify()
        assertStatus(R.string.drive_lite_corrected)
        assertExpected(compose.activity.getString(R.string.drive_lite_false))
    }

    private fun openFromChatTools() {
        val tools = compose.onNodeWithContentDescription("Tools")
        compose.waitUntil(timeoutMillis = 15_000) { tools.isDisplayed() }
        tools.performClick()
        visibleNode("drive_lite_open").performClick()
        visibleNode("drive_lite_dialog")
    }

    private fun replace(tag: String, value: String) {
        visibleNode(tag).performTextReplacement(value)
    }

    private fun selectKind(tag: String) {
        visibleNode("drive_lite_kind").performClick()
        visibleNode(tag).performClick()
    }

    private fun verify() {
        visibleNode("drive_lite_verify").performClick()
    }

    private fun assertStatus(resource: Int) {
        visibleNode("drive_lite_status").assertTextEquals(compose.activity.getString(resource))
    }

    private fun assertExpected(value: String) {
        visibleNode("drive_lite_expected")
            .assertTextEquals(compose.activity.getString(R.string.drive_lite_expected, value))
    }

    private fun visibleNode(tag: String) = compose.onNodeWithTag(tag).let { node ->
        if (!node.isDisplayed()) node.performScrollTo()
        node.assertIsDisplayed()
    }
}
