package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.ninbyo02.lami.skills.calendar.CalendarReadIntent
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendarReader
import io.github.ninbyo02.lami.skills.calendar.calendarAgendaMessage
import io.github.ninbyo02.lami.skills.calendar.calendarAgendaSpeech
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal enum class CalendarReadingStage { READING, PERMISSION }
internal data class CalendarReadingSession(
    val id: String,
    val chatId: Int,
    val intent: CalendarReadIntent,
    val prompt: String,
    val stage: CalendarReadingStage = CalendarReadingStage.READING,
)

/** Calendar answers come from the provider, without giving calendar contents to a language model. */
internal class CalendarReadingConversation(
    private val scope: CoroutineScope,
    private val reader: GoogleCalendarReader,
    private val messages: CalendarMessagePorts,
    private val hasPermission: () -> Boolean,
) {
    var pending by mutableStateOf<CalendarReadingSession?>(null)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    val active: Boolean get() = pending != null || failure != null
    private var job: Job? = null
    private var closed = false

    fun submit(chatId: Int, prompt: String, intent: CalendarReadIntent): Boolean {
        if (closed || active) return false
        val owner = CalendarReadingSession(UUID.randomUUID().toString(), chatId, intent, prompt)
        pending = owner
        job = scope.launch {
            try {
                messages.user(chatId, prompt, emptyList())
                if (!owns(owner)) return@launch
                if (intent is CalendarReadIntent.Invalid) {
                    answer(owner, intent.message)
                } else if (!hasPermission()) pending = owner.copy(stage = CalendarReadingStage.PERMISSION)
                else obtain(owner)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (owns(owner)) { pending = null; failure = "予定の照会を開始できませんでした。もう一度送信してください。" } }
        }
        return true
    }

    fun permissionResult(id: String?, granted: Boolean) {
        val owner = pending?.takeIf { it.id == id && it.stage == CalendarReadingStage.PERMISSION && !closed } ?: return
        pending = owner.copy(stage = CalendarReadingStage.READING)
        job = scope.launch {
            if (granted && hasPermission()) obtain(owner)
            else answer(owner, permissionHelp)
        }
    }

    private suspend fun obtain(owner: CalendarReadingSession) {
        val request = (owner.intent as? CalendarReadIntent.Query)?.request ?: return
        val (text, speech, agenda) = try {
            val agenda = reader.read(request)
            check(agenda.query == request) { "The calendar response belongs to a different date" }
            Triple(calendarAgendaMessage(agenda), calendarAgendaSpeech(agenda), agenda.takeIf { it.calendarCount > 0 })
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: SecurityException) { Triple(permissionHelp, permissionHelp, null) }
        catch (_: Exception) {
            val text = if (!hasPermission()) permissionHelp else "カレンダーの予定を読み取れませんでした。端末のカレンダー同期状態を確認して、もう一度送信してください。予定がないことは確認できていません。"
            Triple(text, text, null)
        }
        if (!owns(owner)) return
        if (agenda != null) {
            try { messages.recordReadHistory?.invoke(owner.chatId, owner.prompt, agenda) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (owns(owner)) failure = "予定の照会結果を履歴に保存できませんでした。"
            }
        }
        answer(owner, text, speech)
    }

    private suspend fun answer(owner: CalendarReadingSession, text: String, speech: String = text) {
        if (!owns(owner)) return
        try { messages.assistantWithSpeech(owner.chatId, text, speech) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { if (owns(owner)) failure = "予定の照会結果をチャットに表示できませんでした。もう一度送信してください。" }
        finish(owner)
    }

    private fun owns(owner: CalendarReadingSession): Boolean = !closed && pending?.id == owner.id
    private fun finish(owner: CalendarReadingSession) { if (owns(owner)) pending = null }

    fun dismiss() { job?.cancel(); pending = null; failure = null }
    fun close() { closed = true; dismiss() }

    companion object {
        private const val permissionHelp = "カレンダーの読み取りを許可してください。Androidの設定 → アプリ → LAMI → 権限 → カレンダーで許可した後、もう一度予定を質問できます。予定はまだ確認できていません。"
    }
}
