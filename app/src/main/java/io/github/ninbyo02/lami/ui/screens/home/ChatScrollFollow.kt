package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.flow.collectLatest

internal val ChatReplyComposerGap = 8.dp
private val MaxChatFollowStep = 32.dp

internal data class ChatScrollTarget(
    val messageKey: String?,
    val messageIndex: Int,
    val followReplyBody: Boolean,
    val coveredBottomPx: Int,
    val readAlong: ChatReadAlongRequest?,
    val listTopPx: Float?,
    val readingTopPx: Float?,
)

@Composable
internal fun rememberChatScrollFollow(
    listState: LazyListState,
    latestMessageKey: String?,
    latestMessageIndex: Int,
    isStreamingReply: Boolean,
    bottomBarHeight: Dp,
    readAlong: ChatReadAlongRequest? = null,
    listTopPx: Float? = null,
    readingTopPx: Float? = null,
): ChatScrollFollow {
    val enabled = rememberSaveable { mutableStateOf(true) }
    // Keep following the same body through its final render, when in-flight UI is removed.
    var streamedReplyKey by remember { mutableStateOf<String?>(null) }
    SideEffect {
        if (isStreamingReply || latestMessageKey != streamedReplyKey) {
            streamedReplyKey = latestMessageKey.takeIf { isStreamingReply }
        }
    }
    val density = LocalDensity.current
    val target = rememberUpdatedState(
        ChatScrollTarget(
            messageKey = latestMessageKey,
            messageIndex = latestMessageIndex,
            followReplyBody = isStreamingReply || latestMessageKey != null && latestMessageKey == streamedReplyKey,
            coveredBottomPx = with(density) { (bottomBarHeight + ChatReplyComposerGap).roundToPx() },
            readAlong = readAlong,
            listTopPx = listTopPx,
            readingTopPx = readingTopPx,
        ),
    )
    val follow = remember(listState) { ChatScrollFollow(listState, target, enabled) }
    SideEffect { follow.onReadAlongChanged(readAlong != null) }

    val maxStepPx = with(density) { MaxChatFollowStep.roundToPx().coerceAtLeast(1) }
    LaunchedEffect(follow, maxStepPx) {
        snapshotFlow { follow.pendingScrollPx() != 0 }.collectLatest { needsScroll ->
            if (!needsScroll) return@collectLatest
            // Remeasure between frames so a burst of text does not queue animations.
            while (true) {
                withFrameNanos { }
                val remaining = follow.pendingScrollPx()
                if (remaining == 0) break
                val limit = if (follow.isReadingAlong) maxOf(maxStepPx, abs(remaining) / 3) else maxStepPx
                val step = if (remaining > 0) (remaining / 2).coerceIn(1, limit)
                    else (remaining / 2).coerceIn(-limit, -1)
                if (listState.scrollBy(step.toFloat()) == 0f) break
            }
        }
    }
    return follow
}

internal class ChatScrollFollow(
    private val listState: LazyListState,
    private val targetState: State<ChatScrollTarget>,
    private val enabled: MutableState<Boolean>,
) : NestedScrollConnection {
    private var measuredBodyBottom by mutableStateOf<Pair<String, Int>?>(null)
    private var wasReadingAlong = false

    val isEnabled: Boolean get() = enabled.value
    val isReadingAlong: Boolean get() = targetState.value.readAlong != null
    val tracksReplyBody: Boolean get() = targetState.value.followReplyBody
    val showLatestButton by derivedStateOf {
        val target = targetState.value
        target.readAlong?.scrollPaused ?: (target.messageKey != null &&
            (!isEnabled || !target.followReplyBody && !isAtLatest(target.messageKey)))
    }

    suspend fun scrollToLatest(readAlongMessageIndex: Int = -1) {
        val readAlong = targetState.value.readAlong
        if (readAlong != null) {
            if (readAlongMessageIndex < 0) return
            if (listState.layoutInfo.visibleItemsInfo.none { it.index == readAlongMessageIndex }) {
                listState.scrollToItem(readAlongMessageIndex)
            }
            readAlong.scrollPaused = false
            return
        }
        val spacerIndex = listState.layoutInfo.totalItemsCount - 1
        if (spacerIndex < 0) return
        enabled.value = true
        listState.animateScrollToItem(spacerIndex)
    }

    fun onBodyMeasured(messageKey: String, bottomPx: Int) {
        measuredBodyBottom = messageKey to bottomPx
    }

    fun onReadAlongChanged(reading: Boolean) {
        if (wasReadingAlong && !reading && !isAtLatest(targetState.value.messageKey)) {
            enabled.value = false
        }
        wasReadingAlong = reading
    }

    fun isAtLatest(messageKey: String?): Boolean =
        messageKey == null || overlapPx(listState.layoutInfo, messageKey)?.let { it <= 0 } == true

    fun pendingScrollPx(): Int {
        if (listState.isScrollInProgress) return 0
        val target = targetState.value
        target.readAlong?.let { return readAlongScrollPx(target, it) }
        if (!isEnabled || !listState.canScrollForward || !target.followReplyBody) return 0
        val layout = listState.layoutInfo
        val key = target.messageKey ?: return 0
        val lastReadableOffset = layout.viewportEndOffset - target.coveredBottomPx
        if (lastReadableOffset <= layout.viewportStartOffset) return 0

        val item = layout.visibleItemsInfo.firstOrNull { it.key == key }
        if (item != null) {
            val bodyBottom = measuredBodyBottom?.takeIf { it.first == key }?.second ?: return 0
            return (item.offset + bodyBottom.coerceAtMost(item.size) - lastReadableOffset).coerceAtLeast(0)
        }

        // A long question can fill the viewport before the first part of the reply is measured.
        val lastVisible = layout.visibleItemsInfo.lastOrNull() ?: return 0
        if (target.messageIndex <= lastVisible.index || target.messageIndex >= layout.totalItemsCount) return 0
        return (lastVisible.offset + lastVisible.size - lastReadableOffset).coerceAtLeast(0)
    }

    private fun readAlongScrollPx(target: ChatScrollTarget, request: ChatReadAlongRequest): Int {
        if (request.scrollPaused) return 0
        val bounds = request.bounds ?: return 0
        val listTop = target.listTopPx ?: return 0
        val viewTop = maxOf(listTop, target.readingTopPx ?: listTop)
        val viewBottom = listTop + listState.layoutInfo.viewportSize.height - target.coveredBottomPx
        val delta = bounds.scrollToFit(viewTop, viewBottom)
        if (delta < 0 && !listState.canScrollBackward || delta > 0 && !listState.canScrollForward) return 0
        return delta
    }

    private fun overlapPx(layout: LazyListLayoutInfo, key: String): Int? {
        val item = layout.visibleItemsInfo.firstOrNull { it.key == key } ?: return null
        val bodyBottom = measuredBodyBottom?.takeIf { it.first == key }?.second
        val bottom = bodyBottom?.coerceAtMost(item.size) ?: item.size
        return item.offset + bottom - (layout.viewportEndOffset - targetState.value.coveredBottomPx)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source == NestedScrollSource.UserInput) {
            val readAlong = targetState.value.readAlong
            if (readAlong != null) {
                if (consumed.y != 0f) readAlong.scrollPaused = true
            } else if (consumed.y > 0f) {
                enabled.value = false
            } else if (consumed.y + available.y < 0f) {
                resumeAtLatest()
            }
        }
        return Offset.Zero
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        if (targetState.value.readAlong == null && consumed.y + available.y < 0f) resumeAtLatest()
        return Velocity.Zero
    }

    private fun resumeAtLatest() {
        if (!isEnabled && isAtLatest(targetState.value.messageKey)) enabled.value = true
    }
}
