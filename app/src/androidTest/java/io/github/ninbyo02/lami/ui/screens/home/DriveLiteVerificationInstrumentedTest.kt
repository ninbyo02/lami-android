package io.github.ninbyo02.lami.ui.screens.home

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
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
import org.json.JSONObject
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
            val correction = compose.activity.getString(R.string.drive_lite_chat_final_corrected, "12 × 8 = 96")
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
            val latexVerified = compose.activity.getString(R.string.drive_lite_chat_verified, "(√{81} + 2^3) × 2 = 34")
            messages.performScrollToNode(hasTestTag("chat_latex"))
            compose.waitUntil(15_000) { hasMathNote(latexCorrection) && hasMathNote(latexVerified) }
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

            messages.performScrollToNode(hasTestTag("chat_latex"))
            compose.waitUntil(15_000) { hasRenderedMath(".math-block .katex .mtable") }
            assertTrue(hasMathNote(latexVerified))
        } finally {
            runBlocking {
                val messages = database.messageDao()
                messages.getAllMessages(chat.chatId).first().forEach { messages.deleteMessage(it) }
                database.chatDao().deleteChat(chat)
            }
        }
    }

    @Test
    fun usesTheOriginalResponseForCompletedVerification() {
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                MaterialTheme {
                    PlainAssistantMessage(
                        message = "0. 1 + 0.2 は **0.3** です。",
                        verifyNumbers = true,
                        verificationQuestion = "0.1＋0.2はいくつですか？",
                        verificationResponse = "0.1 + 0.2 は **0.3** です。",
                    )
                }
            }
        }
        val app = compose.activity
        val verified = app.getString(R.string.drive_lite_chat_verified, "0.1 + 0.2 = 0.3")
        val corrected = app.getString(R.string.drive_lite_chat_corrected, "1 + 0.2 = 1.2")
        compose.waitUntil(15_000) { compose.onNodeWithText(verified).isDisplayed() }
        compose.onNodeWithText(corrected).assertDoesNotExist()
    }

    @Test
    fun showsFinalMismatchesLateStepErrorsAndUnverifiedAnswers() {
        val question = mutableStateOf<String?>("6×6はいくつですか？")
        val reply = mutableStateOf("6×5=30\n6×6=36\n答えは37です。")
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                MaterialTheme {
                    PlainAssistantMessage(message = reply.value, verifyNumbers = true, verificationQuestion = question.value)
                }
            }
        }
        val app = compose.activity
        val finalCorrection = app.getString(R.string.drive_lite_chat_final_corrected, "6 × 6 = 36")
        val correctStep = app.getString(R.string.drive_lite_chat_verified, "6 × 5 = 30")
        compose.waitUntil(15_000) { compose.onNodeWithText(finalCorrection).isDisplayed() }
        compose.onNodeWithText(correctStep).assertIsDisplayed()

        compose.runOnUiThread {
            question.value = null
            reply.value = (1..9).joinToString("\n") { n ->
                "$n + 1 = " + if (n == 9) "99" else (n + 1).toString()
            }
        }
        val ninthCorrection = app.getString(R.string.drive_lite_chat_corrected, "9 + 1 = 10")
        compose.waitUntil(15_000) { compose.onNodeWithText(ninthCorrection).isDisplayed() }
        compose.onNodeWithText(app.getString(R.string.drive_lite_chat_step_summary, 8, 1, 0, 8)).assertIsDisplayed()
        compose.onNodeWithText(finalCorrection).assertDoesNotExist()

        compose.runOnUiThread {
            question.value = "6×6はいくつですか？"
            reply.value = "6×6=36\n答えは36または37です。"
        }
        val unverified = app.getString(
            R.string.drive_lite_chat_final_unavailable, app.getString(R.string.drive_lite_chat_answer_unrecognized),
        )
        compose.waitUntil(15_000) { compose.onNodeWithText(unverified).isDisplayed() }
        compose.onNodeWithText(ninthCorrection).assertDoesNotExist()
    }

    @Test
    fun verifiesClosedFormulasDuringStreamingAndKeepsThemAsTextArrives() {
        val streaming = mutableStateOf(true)
        val pending = "計算します。\n\n$$\n\\frac{6}{2}=3"
        val completed = pending + "\n$$"
        val continued = completed + "\n周期は \\(2^3\\) です。"
        val incorrectUnit = "\n\n次の例です。\n\\[I=\\frac{12V}{6\\Omega}=2V"
        val reply = mutableStateOf(pending)
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                MaterialTheme {
                    PlainAssistantMessage(
                        message = reply.value,
                        isStreaming = streaming.value,
                        verifyNumbers = true,
                    )
                }
            }
        }

        assertFalse(hasRenderedMath(".math-block .katex"))
        compose.runOnUiThread { reply.value = completed }
        compose.waitUntil(15_000) { hasRenderedMath(".math-block .katex .mfrac") }
        assertTrue(latexDocumentMatches("Boolean(window.firstMath = document.querySelector('.math-block .katex'))"))
        assertFalse(hasRenderedMath(".math-check"))

        val verified = compose.activity.getString(R.string.drive_lite_chat_verified, "6 ÷ 2 = 3")
        compose.runOnUiThread { reply.value = completed + "\n" }
        compose.waitUntil(15_000) { hasMathNote(verified) }
        compose.runOnUiThread { reply.value = continued }
        compose.waitUntil(15_000) { hasRenderedMath(".math-inline .katex .msupsub") }
        assertTrue(latexDocumentMatches("window.firstMath === document.querySelector('.math-block .katex')"))

        compose.runOnUiThread { reply.value = continued + incorrectUnit }
        compose.waitUntil(15_000) { latexDocumentMatches("document.body.textContent.includes('次の例です。')") }
        val correction = compose.activity.getString(R.string.drive_lite_chat_corrected, "(12V/6Ω) = 2 A")
        assertFalse(hasMathNote(correction))
        compose.runOnUiThread { reply.value = continued + incorrectUnit + "\\]" }
        compose.waitUntil(15_000) {
            hasMathNote(correction) && latexDocumentMatches("document.querySelectorAll('.math-block .katex .mfrac').length === 2")
        }
        assertTrue(hasMathNote(verified))
        compose.runOnUiThread {
            assertTrue(streaming.value)
            streaming.value = false
        }

        compose.waitUntil(15_000) { hasMathNote(correction) }
        assertTrue(latexDocumentMatches("window.firstMath === document.querySelector('.math-block .katex')"))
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

    private fun hasMathNote(text: String): Boolean = latexDocumentMatches(
        "Array.from(document.querySelectorAll('.math-check-block')).some(note => note.textContent === " +
            JSONObject.quote(text) + ")",
    )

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
    fun electricalMathUsesJapaneseUnitReadingsForLiveSpeechAndReplay() {
        val reply = """
            抵抗を求めます。
            \[R=\frac{3\,\mathrm{V}}{0.5\,\mathrm{A}}=6\,\Omega\]
        """.trimIndent()
        val readings = listOf(sanitizeAssistantTextForTts(reply), assistantStreamingSpeechText(reply, final = false))
        for (speech in readings) {
            assertTrue(speech, speech.contains("3ボルト わる 0.5アンペア イコール 6オーム"))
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
