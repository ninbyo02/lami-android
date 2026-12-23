package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.ninbyo02.lami.db.entity.CALENDAR_HISTORY_SOURCE_PREFIX
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.isCalendarReadHistory
import io.github.ninbyo02.lami.skills.calendar.CalendarSpeechContent
import io.github.ninbyo02.lami.skills.calendar.CalendarSpeechConfirmationAnswer
import io.github.ninbyo02.lami.skills.calendar.calendarSpeechConfirmationAnswer
import io.github.ninbyo02.lami.skills.calendar.isCalendarSpeechFollowUp
import io.github.ninbyo02.lami.tts.RoutedSpeechOutput
import io.github.ninbyo02.lami.tts.SpeechOutputAuthorization
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import org.json.JSONObject

internal data class CalendarSpeechResult(
    val chatId: Int,
    val messageId: Int?,
    val liveSessionId: Long?,
    val content: CalendarSpeechContent,
)

internal data class CalendarSpeechPlayback(
    val result: CalendarSpeechResult,
    val text: String,
    val authorization: SpeechOutputAuthorization? = null,
)

internal data class CalendarSpeechConfirmation(
    val result: CalendarSpeechResult,
    val output: RoutedSpeechOutput,
    val requestedAt: Long = SystemClock.elapsedRealtime(),
)

/** A confirmation belongs to one result and one output; changing the question discards it. */
internal class CalendarSpeechInteraction {
    var latest by mutableStateOf<CalendarSpeechResult?>(null, referentialEqualityPolicy())
        private set
    var confirmation by mutableStateOf<CalendarSpeechConfirmation?>(null, referentialEqualityPolicy())
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    private var authorization: SpeechOutputAuthorization? = null

    fun rememberResult(result: CalendarSpeechResult) {
        cancel()
        latest = result
    }

    fun automatic(result: CalendarSpeechResult, output: RoutedSpeechOutput?, readTitles: Boolean, trustedHeadset: String?): CalendarSpeechPlayback {
        rememberResult(result)
        return when {
            output == null || !result.content.hasDetails -> CalendarSpeechPlayback(result, result.content.basic)
            isTrustedHeadset(output.headsetKey, trustedHeadset) -> routed(result, result.content.details, output)
            readTitles -> routed(result, result.content.titles, output)
            else -> CalendarSpeechPlayback(result, result.content.basic)
        }
    }

    fun requestDetails(result: CalendarSpeechResult, output: RoutedSpeechOutput?, trustedHeadset: String?): CalendarSpeechPlayback {
        rememberResult(result)
        if (!result.content.hasDetails) return CalendarSpeechPlayback(result, result.content.basic)
        if (output == null) return CalendarSpeechPlayback(result, "音声の出力先を確認できなかったよ。詳細は画面で確認してね。")
        if (isTrustedHeadset(output.headsetKey, trustedHeadset)) return routed(result, result.content.details, output)
        confirmation = CalendarSpeechConfirmation(result, output)
        return CalendarSpeechPlayback(result, "${output.label}から予定の詳細を読み上げてもいい？")
    }

    fun approve(request: CalendarSpeechConfirmation, output: RoutedSpeechOutput?): CalendarSpeechPlayback? {
        if (confirmation !== request) return null
        confirmation = null
        if (SystemClock.elapsedRealtime() - request.requestedAt !in 0L..60_000L) {
            return CalendarSpeechPlayback(request.result, "確認の時間が過ぎたよ。もう一度詳細の読み上げを頼んでね。")
        }
        if (output == null || !output.sameDevice(request.output) || !output.isCurrent()) {
            return CalendarSpeechPlayback(request.result, "音声の出力先が変わったよ。もう一度詳細の読み上げを頼んでね。")
        }
        return routed(request.result, request.result.content.details, output)
    }

    fun acceptsCommand(text: String, liveSessionId: Long?): Boolean {
        val result = latest?.takeIf { it.liveSessionId == liveSessionId } ?: return false
        return isCalendarSpeechFollowUp(text) && result.content.hasDetails ||
            confirmation?.result === result && calendarSpeechConfirmationAnswer(text) != CalendarSpeechConfirmationAnswer.OTHER
    }

    fun handleCommand(text: String, liveSessionId: Long?, output: RoutedSpeechOutput?, trustedHeadset: String?): CalendarSpeechPlayback? {
        val result = latest?.takeIf { it.liveSessionId == liveSessionId } ?: return null
        val pending = confirmation?.takeIf { it.result === result }
        if (pending != null) when (calendarSpeechConfirmationAnswer(text)) {
            CalendarSpeechConfirmationAnswer.ALLOW -> return approve(pending, output)
            CalendarSpeechConfirmationAnswer.CANCEL -> {
                cancel()
                return CalendarSpeechPlayback(result, "詳細の読み上げを取り消したよ。")
            }
            CalendarSpeechConfirmationAnswer.OTHER -> Unit
        }
        if (isCalendarSpeechFollowUp(text) && result.content.hasDetails) return requestDetails(result, output, trustedHeadset)
        clear()
        return null
    }

    private fun routed(result: CalendarSpeechResult, text: String, output: RoutedSpeechOutput): CalendarSpeechPlayback {
        authorization?.revoke()
        var pendingPermit: SpeechOutputAuthorization? = null
        val permit = SpeechOutputAuthorization(output, onFailure = {
            Handler(Looper.getMainLooper()).post {
                if (pendingPermit != null && authorization === pendingPermit) notice = "予定の詳細の読み上げを停止しました。音声出力先を確認してください。"
            }
        })
        pendingPermit = permit
        if (!permit.isCurrent()) {
            permit.revoke()
            authorization = null
            notice = "予定の詳細を読み上げる音声出力先を確認できませんでした。"
            return CalendarSpeechPlayback(result, result.content.basic)
        }
        authorization = permit
        return CalendarSpeechPlayback(result, text, permit)
    }

    fun cancel() {
        confirmation = null
        notice = null
        authorization?.revoke()
        authorization = null
    }

    fun clear() {
        cancel()
        latest = null
    }

    fun clearNotice() { notice = null }
}

internal fun isTrustedHeadset(actual: String?, trusted: String?): Boolean = actual != null && actual == trusted

internal fun calendarSpeechOutput(context: Context, microphone: LiveConversationMicPreference?): RoutedSpeechOutput? {
    val usage = if (microphone == null) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION
    val output = RoutedSpeechOutput.current(context, usage) ?: return null
    if (microphone == null) return output
    val audio = context.getSystemService(AudioManager::class.java)
    val target = runCatching {
        selectLiveConversationOutput(audio.availableCommunicationDevices, audio.communicationDevice, microphone)
    }.getOrNull()
    return output.takeIf { target != null && it.matches(target) || target == null && microphone == LiveConversationMicPreference.AUTO }
}

private const val CALENDAR_SPEECH_SOURCE_PREFIX = "lami_calendar_speech_v1:"

internal fun CalendarSpeechContent.toCalendarSpeechMetadata(): String = CALENDAR_SPEECH_SOURCE_PREFIX + JSONObject()
    .put("basic", basic).put("titles", titles).put("details", details)

/** Recognize earlier calendar replies as well as the new, explicitly tagged results. */
internal fun Message.calendarSpeechContent(): CalendarSpeechContent? {
    if (isSendbyMe) return null
    val source = localSourceSummary.orEmpty()
    if (source.startsWith(CALENDAR_SPEECH_SOURCE_PREFIX)) {
        runCatching {
            val json = JSONObject(source.removePrefix(CALENDAR_SPEECH_SOURCE_PREFIX))
            CalendarSpeechContent(json.getString("basic"), json.getString("titles"), json.getString("details"))
        }.getOrNull()?.let { return it }
        return legacyCalendarSpeech(message)
    }
    if (isCalendarReadHistory()) return runCatching {
        val json = JSONObject(source.removePrefix(CALENDAR_HISTORY_SOURCE_PREFIX))
        val task = json.optString("taskResult")
        if (task.isNotBlank()) return legacyCalendarSpeech(task)
        val entries = json.optJSONArray("entries") ?: return null
        val details = buildString {
            append("${json.optString("period")}の予定を${entries.length()}件確認したよ。")
            for (index in 0 until entries.length()) {
                val entry = entries.getJSONObject(index)
                append(" ${entry.optString("day")}、${entry.optString("time")}、${entry.optString("title")}。")
            }
        }
        val basic = "予定を${entries.length()}件確認したよ。"
        CalendarSpeechContent(basic, details, details)
    }.getOrNull()
    val priorReceipt = message.startsWith("端末のGoogleカレンダーに予定を保存しました。") ||
        message.startsWith("同じ予定が保存先のGoogleカレンダーに登録されています。")
    val priorRead = message.contains("端末に同期されているGoogleカレンダーを確認しました（")
    return if (priorReceipt || priorRead) legacyCalendarSpeech(message) else null
}

private fun legacyCalendarSpeech(text: String): CalendarSpeechContent {
    val details = text.lineSequence().filterNot { line ->
        val trimmed = line.trimStart()
        trimmed.startsWith("保存先:") || trimmed.startsWith("カレンダー:") || trimmed.startsWith("タイムゾーン:") ||
            trimmed.startsWith("端末に同期されているGoogleカレンダー") || trimmed.startsWith("Googleカレンダーへの同期") ||
            trimmed.startsWith("Googleへの同期")
    }.joinToString("\n")
    val basic = "カレンダーの予定を確認したよ。詳細の読み上げを頼んでね。"
    return CalendarSpeechContent(basic, basic, details)
}
