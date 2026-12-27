package io.github.ninbyo02.lami.ui.screens.home

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatScrollFollowInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun growingReplyFollowsOnlyWhenNeededAndCanResumeAfterReadingHistory() {
        val replyHeight = mutableStateOf(40.dp)
        val streaming = mutableStateOf(true)
        val listState = LazyListState(firstVisibleItemIndex = 1)
        val composerHeight = 72.dp
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(width = 260.dp, height = 300.dp)) {
                    val follow = rememberChatScrollFollow(listState, "reply", 2, streaming.value, composerHeight)
                    val scope = rememberCoroutineScope()
                    LazyColumn(Modifier.fillMaxSize().nestedScroll(follow).testTag("messages"), state = listState) {
                        item { Spacer(Modifier.height(600.dp)) }
                        item { Spacer(Modifier.height(48.dp)) }
                        item(key = "reply") {
                            PlainAssistantMessage(
                                message = "",
                                isStreaming = streaming.value,
                                showMessageActions = true,
                                onReplyBodyMeasured = { follow.onBodyMeasured("reply", it) },
                                messageContent = {
                                    Spacer(Modifier.fillMaxWidth().height(replyHeight.value).testTag("reply-body"))
                                },
                            )
                        }
                        item { Spacer(Modifier.height(composerHeight + ChatReplyComposerGap)) }
                    }
                    Spacer(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(composerHeight).testTag("composer"))
                    if (follow.showLatestButton) {
                        TextButton(
                            onClick = { scope.launch { follow.scrollToLatest() } },
                            modifier = Modifier.align(Alignment.BottomEnd).padding(bottom = composerHeight),
                        ) { Text("最新へ") }
                    }
                }
            }
        }

        fun scrollPosition() = compose.runOnIdle {
            listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        }

        fun assertReplyFits() {
            val bottom = compose.onNodeWithTag("reply-body", useUnmergedTree = true).getUnclippedBoundsInRoot().bottom
            val composerTop = compose.onNodeWithTag("composer").getUnclippedBoundsInRoot().top
            assertTrue("Reply bottom $bottom must stay above the composer at $composerTop", bottom <= composerTop)
        }

        val startingPosition = scrollPosition()
        compose.runOnIdle { replyHeight.value = 48.dp }
        assertReplyFits()
        assertEquals(startingPosition, scrollPosition())

        compose.runOnIdle { replyHeight.value = 340.dp }
        assertReplyFits()
        assertTrue(scrollPosition() != startingPosition)

        dragMessages(fromFraction = 0.40f, toFraction = 0.64f)
        compose.onNodeWithText("最新へ").assertIsDisplayed()
        val readingPosition = scrollPosition()
        compose.runOnIdle { replyHeight.value = 392.dp }
        assertEquals(readingPosition, scrollPosition())

        dragMessages(fromFraction = 0.70f, toFraction = 0.08f)
        compose.onNodeWithText("最新へ").assertDoesNotExist()
        compose.runOnIdle { replyHeight.value = 480.dp }
        assertReplyFits()

        dragMessages(fromFraction = 0.40f, toFraction = 0.64f)
        compose.onNodeWithText("最新へ").performClick()
        assertReplyFits()
        compose.runOnIdle { replyHeight.value = 580.dp }
        assertReplyFits()

        compose.runOnIdle {
            streaming.value = false
            replyHeight.value = 628.dp
        }
        assertReplyFits()
    }

    private fun dragMessages(fromFraction: Float, toFraction: Float) {
        compose.onNodeWithTag("messages").performTouchInput {
            swipe(Offset(centerX, height * fromFraction), Offset(centerX, height * toFraction), durationMillis = 700)
        }
    }
}
