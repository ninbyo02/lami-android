package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.keyframes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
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
import io.github.ninbyo02.lami.tts.LiveReplyExpression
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

private suspend fun Animatable<Float, AnimationVector1D>.nodOnce() {
    animateTo(0f, keyframes {
        durationMillis = 480
        0f at 0 using FastOutSlowInEasing
        1f at 150 using FastOutSlowInEasing
        0f at 480
    })
}

/** Speech boundaries can trigger backchannel nods. Played reply sentences can also carry an expression. */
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
    syncSupertonicMouth: Boolean = false,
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
            nod.nodOnce()
            delay(350)
        } else delay(830)
        reacting = false
    }
    val showReaction = reacting && canReact
    val calmCue = showReaction && phrase in listOf("そっか。", "大変だね。")
    val speaking = phase == LiveConversationAvatarPhase.SPEAKING
    val playbackState = playback?.collectAsState()
    val presentedCue by remember(playbackState) {
        derivedStateOf { playbackState?.value?.takeIf { it.output == LiveVoiceOutput.PCM_REPLY }?.replyExpression }
    }
    val replyCue = presentedCue.takeIf { animate && speaking }
    val replyNod = remember(replyCue) { Animatable(0f) }
    LaunchedEffect(replyCue) {
        if (replyCue != null) replyNod.nodOnce()
    }
    val showSpeechPose = playbackState != null && phase != LiveConversationAvatarPhase.PAUSED &&
        phase != LiveConversationAvatarPhase.ERROR && phase != LiveConversationAvatarPhase.THINKING &&
        (output != null || preparingVoice || showReaction && phrase != null || phase == LiveConversationAvatarPhase.TRANSCRIBING)
    val sentencePause by remember(playbackState) {
        derivedStateOf { playbackState?.value?.isSentencePause == true }
    }
    val replyExpression = replyCue?.expression
    val syncSpeakingMouth = syncSupertonicMouth && defaultSprite && speaking &&
        output == LiveVoiceOutput.PCM_REPLY
    val usePlaybackFrame = showSpeechPose && defaultSprite && output != LiveVoiceOutput.ANDROID_REPLY &&
        (syncSpeakingMouth || !sentencePause && (!speaking || !animate))
    val speechFrame = if (usePlaybackFrame) remember(playbackState, animate, syncSpeakingMouth) {
        {
            val state = playbackState.value
            val mouth = when {
                !animate -> LiveVoiceMouth.CLOSED
                syncSpeakingMouth && (state.output != LiveVoiceOutput.PCM_REPLY || state.isSentencePause) ->
                    LiveVoiceMouth.CLOSED
                else -> state.mouth
            }
            mouth.spriteFrameIndex
        }
    } else null
    val still = showSpeechPose && !syncSpeakingMouth &&
        (sentencePause || output == null || !speaking && !defaultSprite && playbackState.value.mouth == LiveVoiceMouth.CLOSED)
    val sprite = when {
        still && (phase.acceptsBackchannel || output != null) -> LamiSpriteStatus.Ready
        showReaction && phrase != null -> if (calmCue) LamiSpriteStatus.TalkCalm else LamiSpriteStatus.TalkShort
        output == LiveVoiceOutput.CUE && phase.acceptsBackchannel -> LamiSpriteStatus.TalkShort
        else -> when (phase) {
            LiveConversationAvatarPhase.PAUSED -> LamiSpriteStatus.Idle
            LiveConversationAvatarPhase.PREPARING, LiveConversationAvatarPhase.THINKING -> LamiSpriteStatus.Thinking
            LiveConversationAvatarPhase.WAITING -> LamiSpriteStatus.Ready
            LiveConversationAvatarPhase.HEARING -> LamiSpriteStatus.Listening
            LiveConversationAvatarPhase.TRANSCRIBING -> LamiSpriteStatus.TalkCalm
            LiveConversationAvatarPhase.SPEAKING -> LamiSpriteStatus.Speaking
            LiveConversationAvatarPhase.ERROR -> LamiSpriteStatus.ErrorLight
        }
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
                    val reactionNod = if (animate && showReaction) nod.value else 0f
                    val spokenNod = if (replyCue != null) replyNod.value else 0f
                    rotationX = reactionNod * (if (calmCue) 9f else 14f) +
                        spokenNod * (if (replyExpression == LiveReplyExpression.GENTLE) 9f else 14f)
                    translationY = reactionNod * 3.dp.toPx() +
                        spokenNod * (if (replyExpression == LiveReplyExpression.GENTLE) 2.dp else 3.dp).toPx()
                },
            )
        }
        Text(if (showReaction) phrase?.trimEnd('。').orEmpty() else "",
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.heightIn(min = 16.dp).testTag("live-conversation-backchannel-phrase"))
    }
}
