package io.github.ninbyo02.lami.ui.screens.home

import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matchers.containsString
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatReadAlongInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun highlightsTheRenderedSentenceAndRevealsOnlyClippedLines() {
        val repeated = "同じ文です。"
        val reply = (0..23).joinToString("\n\n") { index ->
            if (index == 0 || index == 22) "**$repeated**" else "第${index}段落を表示します。"
        }
        val listState = LazyListState(firstVisibleItemIndex = 2)
        var request by mutableStateOf<ChatReadAlongRequest?>(null)
        var sentences by mutableStateOf(emptyList<ChatReadAlongSentence>())
        var topPx by mutableFloatStateOf(0f)
        var bottomPx by mutableFloatStateOf(0f)
        val composerHeight = 68.dp
        val listHeight = 300.dp
        compose.setContent {
            MaterialTheme {
                val viewportHeight = with(LocalDensity.current) {
                    (listHeight - composerHeight - ChatReplyComposerGap).toPx()
                }
                Box(Modifier.size(270.dp, listHeight).onGloballyPositioned { position ->
                    topPx = position.positionInRoot().y
                    bottomPx = topPx + viewportHeight
                }) {
                    val follow = rememberChatScrollFollow(
                        listState, "reply", 1, false, composerHeight, request, topPx, topPx,
                    )
                    LazyColumn(Modifier.fillMaxSize().nestedScroll(follow), state = listState) {
                        item { Spacer(Modifier.height(450.dp)) }
                        item(key = "reply") {
                            PlainAssistantMessage(
                                message = reply,
                                showMessageActions = true,
                                isReplaying = request != null,
                                onReplayClick = {},
                                onStopReplayClick = { request = null },
                                readAlong = request,
                                onReadAlongClick = { request = ChatReadAlongRequest(1, it) },
                            )
                        }
                        item { Spacer(Modifier.height(composerHeight + ChatReplyComposerGap)) }
                    }
                }
                LaunchedEffect(request) {
                    request?.let { sentences = chatReadAlongSentences(it.renderedParts(), preserveLayout = false) }
                }
            }
        }

        fun position() = compose.runOnIdle { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
        fun highlightedRange(): IntRange? {
            var result: IntRange? = null
            onView(withText(containsString(repeated))).check { view, error ->
                if (error != null) throw error
                val text = (view as TextView).text as Spanned
                result = text.getSpans(0, text.length, BackgroundColorSpan::class.java).singleOrNull()?.let {
                    text.getSpanStart(it) until text.getSpanEnd(it)
                }
            }
            return result
        }
        fun waitForVisibleSentence() {
            compose.waitUntil(5_000) {
                request?.bounds?.let { it.top >= topPx - 1 && it.bottom <= bottomPx + 1 } == true
            }
        }

        assertEquals(null, highlightedRange())
        val waitingPosition = position()
        compose.onNodeWithText("読みながら再生").performClick()
        compose.waitUntil(5_000) { sentences.size == 24 }
        assertEquals(null, highlightedRange())
        assertEquals(waitingPosition, position())

        val first = sentences.first()
        compose.runOnIdle { request?.showSentence(first) }
        waitForVisibleSentence()
        assertEquals(first.start until first.end, highlightedRange())
        val firstPosition = position()

        val second = sentences[1]
        compose.runOnIdle { request?.showSentence(second) }
        waitForVisibleSentence()
        assertEquals(firstPosition, position())

        val later = sentences[22]
        compose.runOnIdle { request?.showSentence(later) }
        waitForVisibleSentence()
        assertEquals(later.start until later.end, highlightedRange())
        compose.runOnIdle { request = null }
        assertEquals(null, highlightedRange())
    }
}
