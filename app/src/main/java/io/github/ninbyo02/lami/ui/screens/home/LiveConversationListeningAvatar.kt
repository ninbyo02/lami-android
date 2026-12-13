package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.MicNone
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.tts.LiveVoiceMouth
import io.github.ninbyo02.lami.tts.LiveVoiceOutput
import io.github.ninbyo02.lami.tts.LiveVoicePlaybackState
import io.github.ninbyo02.lami.ui.components.LamiSpriteStatus
import io.github.ninbyo02.lami.ui.components.LamiStatusSprite
import io.github.ninbyo02.lami.ui.components.LamiStatusSpriteLayout
import io.github.ninbyo02.lami.ui.components.LamiStatusSpriteOptions
import io.github.ninbyo02.lami.ui.components.LamiStatusSpriteFrameOverrides
import io.github.ninbyo02.lami.ui.components.spriteFrameIndex
import io.github.ninbyo02.lami.ui.screens.settings.ErrorCause
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

/** State changes use existing sprites and a small tilt; only a speech boundary produces a nod. */
@Composable
internal fun LiveConversationListeningAvatar(
    reactionSerial: Long,
    phrase: String?,
    phase: LiveConversationAvatarPhase,
    modifier: Modifier = Modifier,
    backchannelEnabled: Boolean = true,
    animationsEnabled: Boolean = true,
    playback: StateFlow<LiveVoicePlaybackState>? = null,
    output: LiveVoiceOutput? = null,
    preparingVoice: Boolean = false,
    defaultSprite: Boolean = true,
) {
    val animate = animationsEnabled && phase != LiveConversationAvatarPhase.PAUSED
    val nod = remember { Animatable(0f) }
    var lastAnimated by remember { mutableStateOf(reactionSerial) }
    var reacting by remember { mutableStateOf(false) }
    val canReact = backchannelEnabled && phase.acceptsBackchannel
    LaunchedEffect(reactionSerial, canReact, animate) {
        reacting = false
        nod.snapTo(0f)
        if (!canReact || reactionSerial == lastAnimated) {
            lastAnimated = reactionSerial
            return@LaunchedEffect
        }
        lastAnimated = reactionSerial
        reacting = true
        if (animate) {
            nod.animateTo(0f, keyframes {
                durationMillis = 480
                0f at 0 using FastOutSlowInEasing
                1f at 150 using FastOutSlowInEasing
                0f at 480
            })
            delay(350)
        } else delay(830)
        reacting = false
    }
    val showReaction = reacting && canReact
    val calmCue = showReaction && phrase in listOf("そっか。", "大変だね。")
    val playbackState = playback?.collectAsState()
    val showSpeechPose = playbackState != null && phase != LiveConversationAvatarPhase.PAUSED &&
        phase != LiveConversationAvatarPhase.ERROR && phase != LiveConversationAvatarPhase.THINKING &&
        (output != null || preparingVoice || showReaction && phrase != null || phase == LiveConversationAvatarPhase.TRANSCRIBING)
    val usePlaybackFrame = showSpeechPose && defaultSprite && output != LiveVoiceOutput.ANDROID_REPLY
    val speechFrame = if (usePlaybackFrame) remember(playbackState, animate) {
        {
            (if (animate) playbackState.value.mouth else LiveVoiceMouth.CLOSED).spriteFrameIndex
        }
    } else null
    val still = showSpeechPose && (output == null || !defaultSprite && playbackState.value.mouth == LiveVoiceMouth.CLOSED)
    val tilt by animateFloatAsState(
        targetValue = if (!animate) 0f else when (phase) {
            LiveConversationAvatarPhase.HEARING -> -4f
            LiveConversationAvatarPhase.THINKING -> 3f
            else -> 0f
        },
        animationSpec = if (animate) tween(180) else snap(),
        label = "live-avatar-attention",
    )
    val sprite = when {
        still && (phase.acceptsBackchannel || output != null) -> LamiSpriteStatus.Ready
        showReaction && phrase != null -> if (calmCue) LamiSpriteStatus.TalkCalm else LamiSpriteStatus.TalkShort
        output == LiveVoiceOutput.CUE && phase.acceptsBackchannel -> LamiSpriteStatus.TalkShort
        else -> when (phase) {
            LiveConversationAvatarPhase.PAUSED -> LamiSpriteStatus.Idle
            LiveConversationAvatarPhase.PREPARING, LiveConversationAvatarPhase.THINKING -> LamiSpriteStatus.Thinking
            LiveConversationAvatarPhase.WAITING, LiveConversationAvatarPhase.HEARING -> LamiSpriteStatus.Ready
            LiveConversationAvatarPhase.TRANSCRIBING -> LamiSpriteStatus.TalkCalm
            LiveConversationAvatarPhase.SPEAKING -> LamiSpriteStatus.Speaking
            LiveConversationAvatarPhase.ERROR -> LamiSpriteStatus.ErrorLight
        }
    }
    val badge = when (phase) {
        LiveConversationAvatarPhase.PAUSED -> Icons.Default.Pause
        LiveConversationAvatarPhase.PREPARING -> Icons.Default.HourglassEmpty
        LiveConversationAvatarPhase.WAITING -> Icons.Default.MicNone
        LiveConversationAvatarPhase.HEARING -> Icons.Default.Hearing
        LiveConversationAvatarPhase.TRANSCRIBING, LiveConversationAvatarPhase.THINKING -> Icons.Default.MoreHoriz
        LiveConversationAvatarPhase.SPEAKING -> Icons.AutoMirrored.Filled.VolumeUp
        LiveConversationAvatarPhase.ERROR -> Icons.Default.ErrorOutline
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(48.dp).testTag("live-conversation-listening-avatar")
            .semantics {
                contentDescription = if (showReaction) "ラミィが相槌を返しています" else "ラミィ"
                stateDescription = phase.description
            }) {
            LamiStatusSprite(
                status = sprite,
                layout = LamiStatusSpriteLayout(sizeDp = 48.dp),
                options = LamiStatusSpriteOptions(animationsEnabled = animate && !still && speechFrame == null,
                    debugOverlayEnabled = false),
                frameOverrides = LamiStatusSpriteFrameOverrides(frameIndexProvider = speechFrame),
                errorCause = ErrorCause.LIGHT,
                modifier = Modifier.graphicsLayer {
                    rotationZ = if (animate) tilt else 0f
                    rotationX = if (animate && showReaction) nod.value * (if (calmCue) 9f else 14f) else 0f
                    translationY = if (animate && showReaction) nod.value * 3.dp.toPx() else 0f
                },
            )
            Icon(badge, contentDescription = null,
                tint = if (phase == LiveConversationAvatarPhase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.align(Alignment.BottomEnd).background(MaterialTheme.colorScheme.surface, CircleShape)
                    .padding(2.dp).size(14.dp))
        }
        Text(if (showReaction) phrase?.trimEnd('。').orEmpty() else "",
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.heightIn(min = 16.dp).testTag("live-conversation-backchannel-phrase"))
    }
}
