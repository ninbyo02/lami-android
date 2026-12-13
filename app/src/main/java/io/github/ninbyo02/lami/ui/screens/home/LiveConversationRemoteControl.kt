package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import java.text.Normalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** The camera is context, never authorization or evidence of a registered appliance's identity. */
internal fun RemoteControlConversationPolicy.routeLiveRemoteControl(
    transcript: String,
    devices: List<RemoteControlDeviceInfo>,
    nowMs: Long,
    address: LiveSpeechAddress = LiveSpeechAddress.NONE,
): RemoteControlConversationRoute {
    if (address == LiveSpeechAddress.FOLLOW_UP) return RemoteControlConversationRoute.Chat
    val route = route(transcript, devices, hasAttachments = false, nowMs = nowMs)
    return when (route) {
        is RemoteControlConversationRoute.Operation, is RemoteControlConversationRoute.Reply,
        is RemoteControlConversationRoute.ScheduleLightingOff -> route
        else -> {
            val phrase = Normalizer.normalize(transcript, Normalizer.Form.NFKC).trim()
                .replace(Regex("[\\s。.!！?？]+$"), "")
            if (LIVE_UNNAMED_OPERATION.matches(phrase)) RemoteControlConversationRoute.Reply(
                "操作する登録機器を教えてください。「照明をオンにして」のように機器名と操作を指定してください。まだ送信していません。",
            ) else RemoteControlConversationRoute.Chat
        }
    }
}

private val LIVE_UNNAMED_OPERATION = Regex(
    "(?i)(?:(?:これ|それ|この機器|この家電)(?:を|の電源を)?)?" +
        "(?:つけて|付けて|点けて|消して|入れて|切って|オンにして|オフにして|電源を入れて|電源を切って|明るくして|暗くして)" +
        "(?:ください|下さい|くれる|くれますか|もらえる|もらえますか)?",
)

/** Bridges one live utterance to the existing executor and its persisted, app-authored result. */
internal class LiveConversationRemoteControl {
    private class Request(val conversation: InlineRemoteControlConversation, val job: Job?) {
        var accepted = false
        var completed = false
        var cancelled = false
    }

    private var request: Request? = null
    private var continuation: InlineRemoteControlConversation? = null
    var active by mutableStateOf(false)
        private set
    var status by mutableStateOf<String?>(null)
        private set
    var result by mutableStateOf<InlineRemoteControlCardMetadata?>(null)
        private set

    fun clearResult() { result = null }

    suspend fun run(
        conversation: InlineRemoteControlConversation,
        route: RemoteControlConversationRoute,
        transcript: String,
        chatId: Int,
        isCurrent: () -> Boolean,
        operationBlockReason: suspend () -> String?,
        reply: (String) -> Unit,
    ): Boolean {
        if (active || route is RemoteControlConversationRoute.Chat) return false
        val current = Request(conversation, currentCoroutineContext()[Job])
        request = current
        active = true
        clearResult()
        status = "家電と操作を確認中…"
        suspend fun checkCurrent() {
            currentCoroutineContext().ensureActive()
            if (request !== current || current.cancelled || !isCurrent())
                throw CancellationException("ライブ会話の操作対象が変わりました。")
        }
        try {
            checkCurrent()
            val blockReason = operationBlockReason()
            checkCurrent()
            val checkedRoute = blockReason?.let {
                RemoteControlConversationRoute.Reply("$it 送信していません。")
            } ?: route
            current.accepted = conversation.submit(checkedRoute, transcript, chatId)
            if (!current.accepted) {
                reply("家電操作を開始できませんでした。前の操作の終了を待って、もう一度指示してください。送信していません。")
                return true
            }
            continuation = conversation
            val terminal = conversation.state.first { state ->
                checkCurrent()
                status = when {
                    state.remoteConfirmation != null || state.sparkConfirmation != null -> "画面で送信内容を確認してください。"
                    state.busy -> "${state.card?.target?.label ?: "家電操作"}：${state.card?.status ?: "確認中"}"
                    else -> null
                }
                !state.busy
            }
            checkCurrent()
            current.completed = true
            result = terminal.card?.takeIf { terminal.chatId == chatId && it.target != null }
            reply(terminal.message?.takeIf { terminal.chatId == chatId && it.isNotBlank() }
                ?: "家電操作の結果を確認できませんでした。自動では再送しません。")
            return true
        } finally {
            // Suppress ordinary chat speech until even a cancelled native operation has drained.
            if (current.accepted && !current.completed) withContext(NonCancellable) {
                conversation.cancel()
                conversation.state.first { !it.busy }
            }
            if (request === current) {
                request = null
                active = false
                status = null
            }
        }
    }

    fun cancel() {
        clearResult()
        val previous = continuation
        continuation = null
        val current = request
        current?.let {
            current.cancelled = true
            if (current.accepted) current.conversation.cancel()
            current.job?.cancel(CancellationException("ライブ会話を終了しました。"))
        }
        // A completed clarification still belongs to this live session, not a later chat's "yes".
        if (previous !== current?.conversation) previous?.cancel()
    }
}
