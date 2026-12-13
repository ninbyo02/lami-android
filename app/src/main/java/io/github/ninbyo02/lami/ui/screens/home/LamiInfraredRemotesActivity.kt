package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.content.Intent
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import io.github.ninbyo02.lami.infrared.RemoteSpeechResult
import io.github.ninbyo02.lami.infrared.RemoteVoiceInput
import io.github.ninbyo02.lami.infrared.RemoteVoicePlan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class LamiInfraredRemotesActivity : InfraredRemotesActivity() {
    override val remoteVoiceInput: RemoteVoiceInput = object : RemoteVoiceInput {
        override fun listen(hints: List<String>, onStatus: (String) -> Unit, onResult: (RemoteSpeechResult) -> Unit): AutoCloseable {
            val job = CoroutineScope(Dispatchers.Main).launch {
                val result = ChatLiveSpeechRecognizer.recognize(
                    applicationContext,
                    onListening = { onStatus("話してください。") },
                    onSpeechStart = { onStatus("聞き取っています…") },
                    onSpeechEnd = { onStatus("音声を認識しています…") },
                    vocabulary = hints,
                )
                onResult(when (result) {
                    is ChatLiveSpeechResult.Recognized -> RemoteSpeechResult.Transcript(result.text)
                    is ChatLiveSpeechResult.Failed -> RemoteSpeechResult.Failed(result.message)
                    ChatLiveSpeechResult.NoSpeech -> RemoteSpeechResult.Failed("声を聞き取れませんでした。")
                    ChatLiveSpeechResult.Unavailable -> RemoteSpeechResult.Failed("端末内の日本語音声認識を利用できません。")
                })
            }
            return AutoCloseable { job.cancel() }
        }

        override fun resolve(text: String, target: RemoteControlDeviceInfo, devices: List<RemoteControlDeviceInfo>) =
            resolveLamiRemoteVoice(text, target, devices)
    }

    companion object {
        fun operationIntent(context: Context, offerChatPermission: Boolean = false, deviceId: String? = null): Intent =
            InfraredRemotesActivity.operationIntent(context, offerChatPermission, deviceId)
                .setClass(context, LamiInfraredRemotesActivity::class.java)
    }
}

internal fun resolveLamiRemoteVoice(
    text: String,
    target: RemoteControlDeviceInfo,
    devices: List<RemoteControlDeviceInfo>,
): RemoteVoicePlan? {
    val selected = RemoteControlConversationPolicy().routeSelectedVoice(text, target, devices) ?: return null
    val route = selected.route
    if (route is RemoteControlConversationRoute.Reply) return RemoteVoicePlan.Reply(route.message)
    if (route !is RemoteControlConversationRoute.Operation) return null
    route.directAcMode?.let { ac ->
        check(ac.deviceId == target.id && ac.revision == target.revision)
        return RemoteVoicePlan.Send("${target.name} / エアコン設定", selected.notice, execute = ac::execute)
    }
    val brightness = route.directLightingBrightness
    if (brightness != null && brightness.change.steps != 1)
        return RemoteVoicePlan.Reply("音声では明るさを1回ずつ調整します。")
    val tv = route.directTvButton
    val actionId = tv?.actionId ?: route.directLightingButton?.actionId ?: brightness?.actionId ?: return null
    val action = target.actions.singleOrNull { it.id == actionId && it.canSend && it.deviceRevision == target.revision }
        ?: return RemoteVoicePlan.Reply("送信するボタンを確認できませんでした。")
    val notice = listOfNotNull(selected.notice, tv?.powerRequest?.confirmationMessage()).joinToString("\n").ifBlank { null }
    return RemoteVoicePlan.Send("${target.name} / ${action.name}", notice) { api, requestId ->
        api.press(target.id, action.id, requestId, expectedRevision = target.revision)
    }
}
