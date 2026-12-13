package io.github.ninbyo02.lami.ui.screens.home

// 実行コマンド: ./gradlew :app:connectedStandardDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=io.github.ninbyo02.lami.ui.screens.home.ChatThreadSwitchNoFlashTest

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.ui.screens.settings.MAX_CHAT_LAMI_AVATAR_SIZE_DP
import io.github.ninbyo02.lami.ui.screens.settings.MIN_CHAT_LAMI_AVATAR_SIZE_DP
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.util.RuntimeFlags
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatThreadSwitchNoFlashTest {

    private val composeTestRule = createAndroidComposeRule<MainActivity>()

    private val seedRule = object : ExternalResource() {
        override fun before() {
            RuntimeFlags.isUiTest = true
            seedChatsAndMessages()
        }

        override fun after() {
            RuntimeFlags.isUiTest = false
        }
    }

    @get:Rule
    val ruleChain: TestRule = RuleChain.outerRule(seedRule).around(composeTestRule)

    private val placeholders = listOf(
        "Preparing chat...",
        "Creating new chat...",
        "最初のメッセージを送信して会話を始めましょう",
    )

    private val chatATitle = "Thread A unique title"
    private val chatBTitle = "Thread B unique title"
    private val messageAUnique = "MSG_A_UNIQUE"
    private val messageBUnique = "MSG_B_UNIQUE"

    private fun seedChatsAndMessages() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val database = ChatDatabase.getDatabase(context)
        val settingsPreferences = SettingsPreferences(context)

        runBlocking {
            database.clearAllTables()
            settingsPreferences.clearAllPreferencesForTest()
            settingsPreferences.setChatLamiAvatarSizeDp(MIN_CHAT_LAMI_AVATAR_SIZE_DP)

            val chatAId = database.chatDao().insertChat(Chat(title = chatATitle)).toInt()
            val chatBId = database.chatDao().insertChat(Chat(title = chatBTitle)).toInt()

            database.messageDao().insertMessage(
                Message(chatId = chatAId, message = "hello $messageAUnique", isSendbyMe = true)
            )
            database.messageDao().insertMessage(
                Message(chatId = chatBId, message = "hello $messageBUnique", isSendbyMe = true)
            )
        }
    }

    @Test
    fun switchingExistingThreadFromDrawer_keepsSavedAvatarSizeAndSkipsPlaceholders() {
        val chatList = hasContentDescription("チャット一覧")
        composeTestRule.waitUntil(30_000) {
            composeTestRule.onAllNodes(chatList).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNode(chatList).performClick()
        composeTestRule.waitUntil(30_000) {
            composeTestRule.onAllNodes(hasText(chatATitle)).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(chatATitle).performClick()
        waitForMessage(messageAUnique)

        val avatar = composeTestRule.onNodeWithContentDescription("Lami コントロールを開く", useUnmergedTree = true)
        val initialSize = MIN_CHAT_LAMI_AVATAR_SIZE_DP.dp
        avatar.assertWidthIsEqualTo(initialSize).assertHeightIsEqualTo(initialSize)

        composeTestRule.onNodeWithContentDescription("設定").performClick()
        composeTestRule.onNode(hasScrollAction()).performScrollToNode(hasText("キャラクター表示サイズ"))
        composeTestRule.onNodeWithText("${MIN_CHAT_LAMI_AVATAR_SIZE_DP}dp").assertExists()
        val sizeRange = MIN_CHAT_LAMI_AVATAR_SIZE_DP.toFloat()..MAX_CHAT_LAMI_AVATAR_SIZE_DP.toFloat()
        val sizeSlider = SemanticsMatcher("avatar size slider") { node ->
            node.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.range == sizeRange
        }
        val newSizeDp = 56
        composeTestRule.onNode(sizeSlider).performSemanticsAction(SemanticsActions.SetProgress) { setProgress ->
            setProgress(newSizeDp.toFloat())
        }
        composeTestRule.onNodeWithText("${newSizeDp}dp").assertExists()
        composeTestRule.onNodeWithContentDescription("exit").performClick()

        val savedSize = newSizeDp.dp
        avatar.assertWidthIsEqualTo(savedSize).assertHeightIsEqualTo(savedSize)
        composeTestRule.onNode(chatList).performClick()
        composeTestRule.waitForIdle()
        val drawer = composeTestRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle),
            useUnmergedTree = true,
        )
        val clock = composeTestRule.mainClock
        clock.autoAdvance = false
        try {
            composeTestRule.onNodeWithText(chatBTitle).performClick()
            // The drawer stays composed while it slides away from the outgoing header.
            repeat(60) {
                clock.advanceTimeByFrame()
                if (drawer.fetchSemanticsNodes().isNotEmpty()) {
                    avatar.assertWidthIsEqualTo(savedSize).assertHeightIsEqualTo(savedSize)
                }
                placeholders.forEach { composeTestRule.onNodeWithText(it).assertDoesNotExist() }
            }
        } finally {
            clock.autoAdvance = true
        }

        waitForMessage(messageBUnique)
        avatar.assertWidthIsEqualTo(savedSize).assertHeightIsEqualTo(savedSize)
    }

    private fun waitForMessage(marker: String) {
        composeTestRule.waitUntil(30_000) {
            composeTestRule.onAllNodes(hasTestTag("userChatBubble")).fetchSemanticsNodes().isNotEmpty()
        }
        onView(withText("hello $marker")).check(matches(isDisplayed()))
    }
}
