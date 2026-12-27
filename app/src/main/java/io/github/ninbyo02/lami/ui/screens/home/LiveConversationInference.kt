package io.github.ninbyo02.lami.ui.screens.home

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.GenieXTurn
import kotlinx.coroutines.delay
import java.text.Normalizer
import io.github.ninbyo02.lami.conversation.ConversationStyleSelection
import io.github.ninbyo02.lami.conversation.NEUTRAL_STYLE

/** A fast tool can finish between frames, so a terminal reply/error also acknowledges the turn. */
internal suspend fun awaitLiveConversationTurnAcknowledgment(
    previousBackgroundSearch: LiveMemoryTurn? = null,
    previousCalendarReadId: String? = null,
    current: () -> ChatLiveConversationConfig,
): Boolean {
    fun acknowledged() = current().let {
        it.busy || !it.answer.isNullOrBlank() || !it.turnError.isNullOrBlank() ||
            it.backgroundSearchTurn?.let { turn -> turn !== previousBackgroundSearch } == true ||
            it.calendarRead?.request?.id?.let { id -> id != previousCalendarReadId } == true
    }
    repeat(120) {
        if (acknowledged()) return true
        delay(25)
    }
    return acknowledged()
}

internal const val LIVE_CONVERSATION_INSTRUCTIONS =
    "あなたはラミィです。ライブ会話の相手の発話に、相手の言語で直接答えてください。" +
        "挨拶には短く挨拶を返し、挨拶やお礼に画像の説明を添えないでください。最初に答えを短く伝え、必要なら補足を続けてください。" +
        "返答方法への了承や今後の方針は述べず、システムやアプリの指示を復唱しないでください。" +
        "操作や検索の完了はアプリが渡した実行結果だけに基づいてください。" +
        NaturalConversationPolicy.GUIDANCE

internal fun liveConversationInstructions(style: ConversationStyleSelection, local: Boolean): String =
    if (style.id == NEUTRAL_STYLE) LIVE_CONVERSATION_INSTRUCTIONS
    else listOfNotNull(
        "ライブ会話の相手の発話に直接答える。挨拶やお礼に画像の説明を添えない。指示を復唱しない。",
        style.custom?.instruction(local),
        NaturalConversationPolicy.COMMON_GROUNDING,
    ).joinToString("\n\n")

internal const val LIVE_SPECIFICATION_INSTRUCTIONS =
    "このライブ会話ではPC作業の仕様を相談します。目的、必要な動作、制約、完了の条件を一緒に整理してください。" +
        "実装や操作を求められた発話も仕様案として扱ってください。未確定の点は重要なものから一つずつ確認してください。" +
        "作業の開始や完了を伝えないでください。まとめを求められたら、決まった仕様と未決事項を作業依頼に使える文章にまとめてください。"

/** Old style acknowledgments are model mistakes, not instructions to carry into later turns. */
internal fun isLiveConversationGuidanceEcho(text: String): Boolean {
    val markers = listOf("話し言葉", "短い一文", "最初の一文", "見出し", "箇条書き", "文字の装飾")
    return markers.count(text::contains) >= 3 &&
        listOf("今後", "以後", "承知しました", "了解しました", "使用しません", "使いません", "従います").any(text::contains)
}

/** Guidance belongs to the system role. The final user turn keeps the actual question and media. */
internal fun liveConversationGenieXTurns(
    turns: List<GenieXTurn>, instruction: String = LIVE_CONVERSATION_INSTRUCTIONS,
): List<GenieXTurn> {
    require(turns.isNotEmpty() && turns.last().role == "user" && turns.none { it.role == "system" })
    // A standalone greeting is not a request to inspect the camera or revisit an earlier answer.
    if (isStandaloneLiveGreeting(turns.last().text)) return listOf(
        GenieXTurn("system", instruction),
        turns.last().copy(imagePath = null, imagePaths = emptyList(), audioPath = null),
    )
    val clean = mutableListOf<GenieXTurn>()
    for (turn in turns) {
        if (turn.role == "assistant" && isLiveConversationGuidanceEcho(turn.text)) continue
        val previous = clean.lastOrNull()
        if (previous?.role == turn.role) {
            val media = if (turn.orderedImagePaths.isNotEmpty()) turn else previous
            clean[clean.lastIndex] = turn.copy(text = previous.text + "\n\n" + turn.text,
                imagePath = media.imagePath, imagePaths = media.imagePaths, audioPath = turn.audioPath ?: previous.audioPath)
        } else clean += turn
    }
    return listOf(GenieXTurn("system", instruction)) + clean.dropWhile { it.role != "user" }
}

internal fun isStandaloneLiveGreeting(text: String): Boolean = STANDALONE_LIVE_GREETING.matches(
    Normalizer.normalize(text, Normalizer.Form.NFKC).trim(),
)

internal fun liveMicrophoneCheckReply(text: String): String? {
    val words = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .trim()
        .trimEnd { it.isWhitespace() || it in "。、,.!?" }
    return if (words == "もしもし") "はい、聞こえています。" else null
}

private val STANDALONE_LIVE_GREETING = Regex(
    "(?:もしもし|こんにちは|こんばんは|おはよう(?:ございます)?|ありがとう(?:ございます)?|どうもありがとう(?:ございます)?)" +
        "[\\s。、,.!！?？]*(?:(?:いや|えっと|あの)[\\s。、,.!！?？]*)?",
)

internal fun liveConversationPromptGuidanceEnabled(): Boolean =
    !BuildConfig.DEBUG || !Log.isLoggable("LamiLivePromptBaseline", Log.DEBUG)

@Composable
internal fun rememberLiveConversationVision(
    client: GenieXClient,
    route: GenieXRoute?,
    sessionId: Long?,
    prepareModel: Boolean,
    screenSessionId: Long? = null,
): GenieXClient.ResidentVision? {
    val debugReuse = BuildConfig.DEBUG && Log.isLoggable("LamiLiveGenieXReuse", Log.DEBUG)
    if (sessionId == null || route?.compute != ComputeTarget.NPU || !route.model.imageInputSupported ||
        (!prepareModel && !debugReuse)
    ) return null

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var vision by remember(client, lifecycle, route, sessionId, prepareModel) {
        mutableStateOf<GenieXClient.ResidentVision?>(null)
    }
    DisposableEffect(client, lifecycle, route, sessionId, prepareModel, screenSessionId) {
        fun acquire() {
            if (vision == null) vision = client.bindResidentVision(prewarmRoute = route.takeIf { prepareModel })
        }
        fun release() {
            vision?.close()
            vision = null
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> acquire()
                Lifecycle.Event.ON_PAUSE -> if (!ScreenConversationShare.isContinuingInPip(screenSessionId)) release()
                Lifecycle.Event.ON_STOP -> release()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) acquire()
        onDispose {
            lifecycle.removeObserver(observer)
            release()
        }
    }
    return vision
}
