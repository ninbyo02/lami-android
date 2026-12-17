package io.github.ninbyo02.lami.ui.screens.home

import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test

class ThreePhaseYReviewInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun composerSolvesAndSavesTheEditedAndVerifiedConditions() {
        val database = ChatDatabase.getDatabase(compose.activity.applicationContext)
        val chat = runBlocking {
            val seed = Chat(title = "Three-phase verification ${System.nanoTime()}")
            seed.copy(chatId = database.chatDao().insertChat(seed).toInt())
        }
        try {
            val list = compose.onNodeWithContentDescription("チャット一覧")
            compose.waitUntil(15_000) { list.isDisplayed() }
            list.performClick()
            val chatEntry = compose.onNodeWithText(chat.title)
            compose.waitUntil(15_000) { chatEntry.isDisplayed() }
            chatEntry.performClick()
            val question = "平衡三相Y結線。線間電圧200 V、R=6 Ω、X_L=8 Ω。相電圧、線電流、有効電力はそれぞれいくつですか？"
            compose.onNodeWithTag("chat-composer-input").performTextReplacement(question)
            val send = compose.onNodeWithTag("chat-composer-send")
            send.assertIsEnabled().performClick()
            compose.onNodeWithTag("three_phase_y_dialog").assertIsDisplayed()
            val app = compose.activity
            compose.onNodeWithText(app.getString(R.string.three_phase_y_result_power, "2400")).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("three_phase_y_resistance").performScrollTo().performTextReplacement("8")
            val updated = app.getString(R.string.three_phase_y_result_power, "2500")
            compose.onNodeWithText(updated).performScrollTo().assertIsDisplayed()
            val verified = app.getString(R.string.three_phase_y_verified)
            compose.onNodeWithText(verified).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("three_phase_y_save").performClick()
            compose.waitUntil(15_000) {
                runBlocking { database.messageDao().getAllMessages(chat.chatId).first().size == 2 }
            }
            val rows = runBlocking { database.messageDao().getAllMessages(chat.chatId).first() }
            assertEquals(question, rows[0].message)
            assertTrue(rows[1].message.contains(updated) && rows[1].message.contains(verified))
        } finally {
            runBlocking {
                val messages = database.messageDao()
                messages.getAllMessages(chat.chatId).first().forEach { messages.deleteMessage(it) }
                database.chatDao().deleteChat(chat)
            }
        }
    }

    @Test
    fun readsSuppliedProblemScreenshotAndSolvesAfterReview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val fixture = InstrumentationRegistry.getArguments().getString("threePhaseYImage")
        assumeNotNull(fixture)
        val context = instrumentation.targetContext
        val uri = Uri.fromFile(File(context.filesDir, requireNotNull(fixture)))
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                MaterialTheme {
                    ThreePhaseYReviewDialog(
                        request = ThreePhaseYReviewRequest("この問題を解いて下さい", uri.toString()),
                        onDismiss = {},
                        onSave = null,
                    )
                }
            }
        }
        val lineVoltage = compose.onNodeWithTag("three_phase_y_line_voltage")
        compose.waitUntil(25_000) { lineVoltage.isDisplayed() }
        compose.onNodeWithText("200").assertIsDisplayed()
        compose.onNodeWithTag("three_phase_y_resistance").performScrollTo().performTextReplacement("6")
        compose.onNodeWithTag("three_phase_y_reactance").performScrollTo().performTextReplacement("8")
        for ((label, value) in listOf(
            R.string.three_phase_y_result_phase_voltage to "115.47",
            R.string.three_phase_y_result_current to "11.55",
            R.string.three_phase_y_result_power to "2400",
        )) {
            compose.onNodeWithText(compose.activity.getString(label, value)).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithTag("three_phase_y_verification").performScrollTo().assertIsDisplayed()
    }
}
