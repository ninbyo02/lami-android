package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

private const val UNLOCK_HOLD_MILLIS = 2_000L

/** Lock only input. The listening, speech and camera content stays mounted in the same slot. */
@Composable
internal fun LiveConversationDialogFrame(
    isLiveConversation: Boolean,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    var locked by rememberSaveable(isLiveConversation) { mutableStateOf(false) }
    var confirmEnd by rememberSaveable(isLiveConversation) { mutableStateOf(false) }
    val requestClose: () -> Unit = {
        if (!locked) {
            if (isLiveConversation) confirmEnd = true else onDismiss()
        }
    }
    Dialog(
        onDismissRequest = requestClose,
        properties = DialogProperties(dismissOnBackPress = !locked, dismissOnClickOutside = !isLiveConversation),
    ) {
        val view = LocalView.current
        DisposableEffect(view, isLiveConversation) {
            val previous = view.keepScreenOn
            if (isLiveConversation) view.keepScreenOn = true
            onDispose { if (isLiveConversation) view.keepScreenOn = previous }
        }
        Surface(Modifier.fillMaxWidth().fillMaxHeight(0.85f), shape = MaterialTheme.shapes.extraLarge) {
            Box(Modifier.fillMaxSize().testTag(if (isLiveConversation) "chat-live-conversation-panel" else "chat-live-camera-panel")) {
                Column(
                    // Also hide the inactive controls from accessibility and keyboard activation.
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)
                        .then(if (locked) Modifier.clearAndSetSemantics {}.onPreviewKeyEvent { true } else Modifier),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (isLiveConversation) "ライブ会話" else "ライブカメラ",
                            modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        if (isLiveConversation) {
                            IconButton(onClick = { locked = true }, enabled = !locked,
                                modifier = Modifier.testTag("live-conversation-lock")) {
                                Icon(
                                    imageVector = if (locked) Icons.Default.Lock else Icons.Default.LockOpen,
                                    contentDescription = if (locked) "タッチロック中" else "タッチロックをかける",
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        }
                        TextButton(onClick = requestClose, enabled = !locked,
                            modifier = Modifier.testTag(if (isLiveConversation) "chat-live-conversation-end" else "chat-live-camera-close")) {
                            Text(if (isLiveConversation) "会話を終了" else "閉じる")
                        }
                    }
                    content()
                }
                if (locked) {
                    LiveConversationTouchLockOverlay(onUnlock = { locked = false })
                }
            }
        }
    }
    if (confirmEnd && isLiveConversation) {
        AlertDialog(
            onDismissRequest = { confirmEnd = false },
            modifier = Modifier.testTag("live-conversation-end-confirmation"),
            title = { Text("ライブ会話を終了しますか？") },
            confirmButton = {
                TextButton(onClick = { confirmEnd = false; onDismiss() },
                    modifier = Modifier.testTag("live-conversation-end-confirm")) { Text("終了する") }
            },
            dismissButton = { TextButton(onClick = { confirmEnd = false }) { Text("会話を続ける") } },
        )
    }
}

@Composable
private fun LiveConversationTouchLockOverlay(onUnlock: () -> Unit) {
    Box(Modifier.fillMaxSize().testTag("live-conversation-touch-lock")) {
        // A sibling below the unlock control absorbs touches without cancelling its hold gesture.
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface.copy(alpha = 0.45f))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent().changes.forEach { it.consume() }
                }
            })
        Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp),
            shape = MaterialTheme.shapes.large, tonalElevation = 6.dp, shadowElevation = 4.dp) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Lock, contentDescription = null)
                    Text("タッチロック中", style = MaterialTheme.typography.titleMedium)
                }
                Text("音声会話は続いています。", style = MaterialTheme.typography.bodyMedium)
                LiveConversationUnlockButton(onUnlock)
            }
        }
    }
}

@Composable
private fun LiveConversationUnlockButton(onUnlock: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestUnlock by rememberUpdatedState(onUnlock)
    val focusRequester = remember { FocusRequester() }
    var serial by remember { mutableStateOf(0L) }
    var hold by remember { mutableStateOf<Long?>(null) }
    var heldKey by remember { mutableStateOf<Key?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                hold = null
                heldKey = null
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    LaunchedEffect(hold) {
        progress = 0f
        val owner = hold ?: return@LaunchedEffect
        val started = SystemClock.uptimeMillis()
        // Use real elapsed time, independently of Android's animation duration scale.
        while (hold == owner && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            val elapsed = SystemClock.uptimeMillis() - started
            progress = (elapsed.toFloat() / UNLOCK_HOLD_MILLIS).coerceIn(0f, 1f)
            if (elapsed >= UNLOCK_HOLD_MILLIS) {
                hold = null
                heldKey = null
                latestUnlock()
                return@LaunchedEffect
            }
            delay(minOf(16L, UNLOCK_HOLD_MILLIS - elapsed))
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("live-conversation-unlock")
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "2秒長押しでロック解除"
                stateDescription = if (hold == null) "ロック中" else "解除中"
                // Assistive services provide an explicit action rather than raw pointer events.
                onLongClick(label = "2秒後にロック解除") { hold = ++serial; true }
            }
            .focusRequester(focusRequester)
            .onFocusChanged { if (!it.isFocused) { hold = null; heldKey = null } }
            .onKeyEvent { event ->
                if (event.key !in listOf(Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.DirectionCenter)) false
                else {
                    if (event.type == KeyEventType.KeyDown && heldKey == null) {
                        heldKey = event.key
                        hold = ++serial
                    } else if (event.type == KeyEventType.KeyUp && heldKey == event.key) {
                        heldKey = null
                        hold = null
                    }
                    true
                }
            }
            .focusable()
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    val owner = ++serial
                    hold = owner
                    try { tryAwaitRelease() }
                    finally { if (hold == owner) hold = null }
                })
            },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text("2秒長押しでロック解除", style = MaterialTheme.typography.labelLarge)
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().testTag("live-conversation-unlock-progress"))
        }
    }
}
