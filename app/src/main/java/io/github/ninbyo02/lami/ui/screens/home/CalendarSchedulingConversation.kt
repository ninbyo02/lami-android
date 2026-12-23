package io.github.ninbyo02.lami.ui.screens.home

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.ninbyo02.lami.skills.calendar.CalendarAgenda
import io.github.ninbyo02.lami.skills.calendar.CalendarAppointmentDraft
import io.github.ninbyo02.lami.skills.calendar.CalendarPreparedInput
import io.github.ninbyo02.lami.skills.calendar.CalendarSaveReceipt
import io.github.ninbyo02.lami.skills.calendar.CalendarSpeechContent
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendar
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendarStore
import io.github.ninbyo02.lami.skills.calendar.calendarSavedSpeechContent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class CalendarScheduleSession(val id: Long, val chatId: Int, val input: CalendarPreparedInput)
internal data class CalendarMessagePorts(
    val user: suspend (chatId: Int, prompt: String, imageUris: List<String>) -> Unit,
    val assistant: suspend (chatId: Int, text: String) -> Unit,
    val assistantWithSpeech: suspend (chatId: Int, text: String, speech: String) -> Unit = { id, text, _ -> assistant(id, text) },
    val recordReadHistory: (suspend (chatId: Int, prompt: String, agenda: CalendarAgenda) -> Unit)? = null,
    val assistantWithCalendarSpeech: suspend (chatId: Int, text: String, speech: CalendarSpeechContent, requestedDetails: Boolean) -> Unit =
        { id, text, speech, _ -> assistantWithSpeech(id, text, speech.basic) },
)

/** Preparing, permission requests, and calendar discovery cannot commit an event. */
internal class CalendarSchedulingConversation(
    private val scope: CoroutineScope,
    private val prepare: suspend (String, List<Uri>) -> CalendarPreparedInput,
    private val store: GoogleCalendarStore,
    private val messages: CalendarMessagePorts,
) {
    var pending by mutableStateOf<CalendarScheduleSession?>(null)
        private set
    var preparing by mutableStateOf(false)
        private set
    var loadingCalendars by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var calendars by mutableStateOf<List<GoogleCalendar>>(emptyList())
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    var receipt by mutableStateOf<CalendarSaveReceipt?>(null)
        private set
    val active: Boolean get() = preparing || pending != null || saving || receipt != null || failure != null
    private var serial = 0L
    private var preparation: Job? = null
    private var listing: Job? = null
    private var closed = false

    fun open(chatId: Int, prompt: String, images: List<Uri>): Boolean {
        if (closed || active) return false
        val id = ++serial
        preparing = true
        preparation = scope.launch {
            var unclaimedInput: CalendarPreparedInput? = null
            try {
                val input = prepare(prompt, images)
                unclaimedInput = input
                currentCoroutineContext().ensureActive()
                if (closed || serial != id) return@launch
                input.prepareHistoryAttachments()
                currentCoroutineContext().ensureActive()
                if (closed || serial != id) return@launch
                // A committed history row must keep its attachments if the UI is cancelled
                // while Room is delivering the insert result.
                withContext(NonCancellable) {
                    messages.user(chatId, prompt, input.imageUris)
                    input.markHistoryCommitted()
                }
                currentCoroutineContext().ensureActive()
                if (closed || serial != id) return@launch
                messages.assistant(chatId, "カレンダーへの登録内容を確認してください。確認画面で「登録」を押すと保存します。")
                currentCoroutineContext().ensureActive()
                if (!closed && serial == id) {
                    pending = CalendarScheduleSession(id, chatId, input)
                    unclaimedInput = null
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (!closed && serial == id) failure = "予約内容を開けませんでした。文章または画像を添えてもう一度送信してください。"
            } finally {
                unclaimedInput?.releaseImages()
                if (serial == id) preparing = false
            }
        }
        return true
    }

    fun loadCalendars() {
        val session = pending ?: return
        if (closed || loadingCalendars || saving) return
        loadingCalendars = true
        failure = null
        listing = scope.launch {
            try {
                val result = store.calendars()
                if (!closed && pending?.id == session.id) {
                    calendars = result
                    if (result.isEmpty()) failure = "保存できるGoogleカレンダーがありません。端末にGoogleアカウントを追加し、カレンダー同期を有効にしてから再読み込みしてください。"
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (!closed && pending?.id == session.id) {
                    calendars = emptyList()
                    failure = "カレンダー一覧を読み取れませんでした。読み書きの許可と端末のGoogleアカウントを確認してください。"
                }
            } finally { if (pending?.id == session.id) loadingCalendars = false }
        }
    }

    fun permissionDenied() {
        calendars = emptyList()
        failure = "カレンダーの読み取りと書き込みの許可が必要です。許可してから保存先を再読み込みしてください。予定は保存していません。"
    }

    /** Called only by the explicit Register button with the currently reviewed field values. */
    fun save(draft: CalendarAppointmentDraft, calendarId: Long?) {
        val session = pending ?: return
        if (closed || saving || loadingCalendars) return
        val calendar = calendars.singleOrNull { it.id == calendarId }
        if (calendar == null) { failure = "保存先のGoogleカレンダーを選択してください。"; return }
        val event = try { draft.copy(facilityReviewRequired = session.input.draft.facilityReviewRequired).event() } catch (invalid: IllegalArgumentException) {
            failure = invalid.message
            return
        }
        saving = true
        failure = null
        scope.launch {
            try {
                // Once a provider write starts, finish verification and record its result in its
                // original chat even if navigation disposes this controller's UI/scope.
                val result = withContext(NonCancellable) {
                    val saved = store.save(calendar.id, event)
                    try { messages.assistantWithCalendarSpeech(session.chatId, calendarSavedMessage(saved), calendarSavedSpeechContent(saved), false) }
                    catch (_: Exception) {
                        if (!closed) failure = "予定は保存しましたが、チャット履歴へ結果を記録できませんでした。"
                    }
                    saved
                }
                if (!closed) {
                    receipt = result
                    clearPending()
                }
            } catch (_: Exception) {
                if (!closed) failure = "登録処理の結果を確認できませんでした。権限とカレンダーを確認してください。再試行時は同じ予定の重複を確認します。"
            } finally { saving = false }
        }
    }

    fun dismiss() {
        if (saving) return
        resetReview()
    }

    private fun clearPending() {
        pending?.input?.releaseImages()
        pending = null
    }

    private fun resetReview() {
        serial++
        preparation?.cancel()
        listing?.cancel()
        preparing = false
        loadingCalendars = false
        clearPending()
        receipt = null
        failure = null
        calendars = emptyList()
    }

    fun close() {
        closed = true
        // Navigation can close the UI while a verified calendar write is still finishing.
        resetReview()
    }
}

internal fun calendarSavedMessage(receipt: CalendarSaveReceipt): String {
    val event = receipt.event
    val zone = runCatching { ZoneId.of(event.timeZone) }.getOrDefault(ZoneId.systemDefault())
    val format = DateTimeFormatter.ofPattern("uuuu年M月d日（E） HH:mm", Locale.JAPAN).withZone(zone)
    return buildString {
        appendLine(if (receipt.alreadyExists) "同じ予定が保存先のGoogleカレンダーに登録されています。重複登録はしていません。" else "端末のGoogleカレンダーに予定を保存しました。")
        appendLine()
        appendLine(event.title)
        appendLine("${format.format(Instant.ofEpochMilli(event.startMillis))} 〜 ${format.format(Instant.ofEpochMilli(event.endMillis))}")
        appendLine("タイムゾーン: ${zone.id}")
        if (event.location.isNotBlank()) appendLine("場所: ${event.location}")
        if (event.description.isNotBlank()) appendLine(event.description)
        appendLine("保存先: ${receipt.calendar.name}（${receipt.calendar.account}）")
        append(if (receipt.syncRequested) "Googleカレンダーへの同期と表示更新を要求しました。通信状況により反映まで時間がかかる場合があります。"
            else "Googleへの同期は端末の同期設定に従います。")
    }
}
