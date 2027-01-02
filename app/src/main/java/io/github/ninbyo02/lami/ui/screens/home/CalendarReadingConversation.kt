package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.ninbyo02.lami.skills.calendar.CalendarAgenda
import io.github.ninbyo02.lami.skills.calendar.CalendarReadIntent
import io.github.ninbyo02.lami.skills.calendar.CalendarSpeechContent
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendarReader
import io.github.ninbyo02.lami.skills.calendar.calendarAgendaMessage
import io.github.ninbyo02.lami.skills.calendar.calendarAgendaSpeechContent
import io.github.ninbyo02.lami.skills.calendar.requestsCalendarSpeechDetails
import io.github.ninbyo02.lami.laya.LayaIntentResolver
import io.github.ninbyo02.lami.task.TaskPlan
import io.github.ninbyo02.lami.task.currentWeekCalendarTask
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal enum class CalendarReadingStage { READING, PERMISSION, READY, SUBMITTING_TASK }
internal data class CalendarReadingSession(
    val id: String,
    val chatId: Int,
    val intent: CalendarReadIntent,
    val prompt: String,
    val stage: CalendarReadingStage = CalendarReadingStage.READING,
    val deferReply: Boolean = false,
)

internal data class CalendarReadingReply(val text: String, val speech: String, val calendarSpeech: CalendarSpeechContent? = null)

/** Calendar answers come from the provider, without giving calendar contents to a language model. */
internal class CalendarReadingConversation(
    private val scope: CoroutineScope,
    private val reader: GoogleCalendarReader,
    private val messages: CalendarMessagePorts,
    private val hasPermission: () -> Boolean,
    private val submitWeekTask: (suspend (String, Int, TaskPlan) -> Unit)? = null,
) {
    var pending by mutableStateOf<CalendarReadingSession?>(null)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    val active: Boolean get() = pending != null || failure != null
    private var job: Job? = null
    private var closed = false
    private var latestId: String? = null
    private data class ReadyReply(val reply: CalendarReadingReply, val agenda: CalendarAgenda?)
    private var readyReply: ReadyReply? = null

    fun submit(chatId: Int, prompt: String, intent: CalendarReadIntent, deferReply: Boolean = false): Boolean {
        if (closed || active) return false
        val submitter = submitWeekTask?.takeUnless { deferReply }
        val task = submitter?.let { currentWeekCalendarTask(prompt, intent) }
        val stage = if (task != null) CalendarReadingStage.SUBMITTING_TASK else CalendarReadingStage.READING
        val effectiveIntent = if (task == null && LayaIntentResolver.compoundReadOrder(prompt) != null) {
            CalendarReadIntent.Invalid("複数の確認を行うには通常チャットのタスク機能を使用してください。まだ確認していません。")
        } else intent
        val owner = CalendarReadingSession(UUID.randomUUID().toString(), chatId, effectiveIntent, prompt, stage, deferReply)
        latestId = owner.id
        pending = owner
        job = scope.launch {
            try {
                if (task != null && submitter != null) {
                    submitter(owner.id, chatId, task)
                    finish(owner)
                    return@launch
                }
                messages.user(chatId, prompt, emptyList())
                if (!owns(owner)) return@launch
                if (effectiveIntent is CalendarReadIntent.Invalid) {
                    answer(owner, effectiveIntent.message)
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
        val (reply, agenda) = try {
            val agenda = reader.read(request)
            check(agenda.query == request) { "The calendar response belongs to a different date" }
            val speech = calendarAgendaSpeechContent(agenda)
            CalendarReadingReply(calendarAgendaMessage(agenda), speech.basic, speech) to agenda.takeIf { it.calendarCount > 0 }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: SecurityException) { CalendarReadingReply(permissionHelp, permissionHelp) to null }
        catch (_: Exception) {
            val text = if (!hasPermission()) permissionHelp else "カレンダーの予定を読み取れませんでした。端末のカレンダー同期状態を確認して、もう一度送信してください。予定がないことは確認できていません。"
            CalendarReadingReply(text, text) to null
        }
        answer(owner, reply.text, reply.speech, agenda, reply.calendarSpeech)
    }

    private suspend fun answer(owner: CalendarReadingSession, text: String, speech: String = text, agenda: CalendarAgenda? = null, calendarSpeech: CalendarSpeechContent? = null) {
        if (!owns(owner)) return
        if (owner.deferReply) {
            readyReply = ReadyReply(CalendarReadingReply(text, speech, calendarSpeech), agenda)
            pending = owner.copy(stage = CalendarReadingStage.READY)
            return
        }
        if (agenda != null) recordHistory(owner, agenda)
        if (!owns(owner)) return
        try {
            if (calendarSpeech == null) messages.assistantWithSpeech(owner.chatId, text, speech)
            else messages.assistantWithCalendarSpeech(owner.chatId, text, calendarSpeech, requestsCalendarSpeechDetails(owner.prompt))
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { if (owns(owner)) failure = "予定の照会結果をチャットに表示できませんでした。もう一度送信してください。" }
        finish(owner)
    }

    /** The conversation claims a ready reply on Main before starting any output. */
    fun takeReadyReply(id: String): CalendarReadingReply? {
        val owner = pending?.takeIf { it.id == id && it.stage == CalendarReadingStage.READY } ?: return null
        val result = readyReply ?: return null
        readyReply = null
        finish(owner)
        result.agenda?.let { agenda -> scope.launch { recordHistory(owner, agenda) } }
        return result.reply
    }

    private suspend fun recordHistory(owner: CalendarReadingSession, agenda: CalendarAgenda) {
        try { messages.recordReadHistory?.invoke(owner.chatId, owner.prompt, agenda) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            if (latestId == owner.id) failure = "予定の照会結果を履歴に保存できませんでした。"
        }
    }

    private fun owns(owner: CalendarReadingSession): Boolean = !closed && pending?.id == owner.id
    private fun finish(owner: CalendarReadingSession) { if (owns(owner)) pending = null }

    fun cancel(id: String): Boolean {
        if (pending?.id != id) return false
        dismiss()
        return true
    }

    fun dismiss() {
        pending = null
        readyReply = null
        latestId = null
        failure = null
        job?.cancel()
        job = null
    }
    fun close() { closed = true; dismiss() }

    companion object {
        private const val permissionHelp = "カレンダーの読み取りを許可してください。Androidの設定 → アプリ → LAMI → 権限 → カレンダーで許可した後、もう一度予定を質問できます。予定はまだ確認できていません。"
    }
}
