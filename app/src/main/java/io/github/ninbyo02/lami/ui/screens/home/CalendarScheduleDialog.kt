package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.ImageView
import androidx.compose.foundation.clickable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.ninbyo02.lami.skills.calendar.hasCalendarPermissions
import io.github.ninbyo02.lami.skills.calendar.CalendarEventView
import io.github.ninbyo02.lami.skills.calendar.CalendarEventOpenException
import io.github.ninbyo02.lami.skills.calendar.openSavedCalendarEvent
import io.github.ninbyo02.lami.skills.calendar.refreshGoogleCalendar
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun CalendarScheduleDialog(conversation: CalendarSchedulingConversation) {
    if (!conversation.active) return
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var opening by remember { mutableStateOf(false) }
    var openError by remember { mutableStateOf<String?>(null) }
    var openNotice by remember { mutableStateOf<String?>(null) }
    fun open(intent: Intent) {
        openError = null
        try { context.startActivity(intent) }
        catch (_: ActivityNotFoundException) { openError = "対応するアプリが見つかりませんでした。" }
        catch (_: SecurityException) { openError = "アプリを開けませんでした。" }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasCalendarPermissions(context)) conversation.loadCalendars() else conversation.permissionDenied()
    }
    val session = conversation.pending
    val receipt = conversation.receipt
    LaunchedEffect(session?.id) {
        if (session != null && hasCalendarPermissions(context)) conversation.loadCalendars()
    }
    if (session == null) {
        AlertDialog(
            onDismissRequest = { conversation.dismiss() },
            title = { Text(if (receipt != null) "カレンダーへの保存を確認しました" else if (conversation.preparing) "予定内容を読み取り中" else "カレンダー登録") },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (conversation.preparing) {
                        CircularProgressIndicator()
                        Text("予定の内容を確認しています。")
                    }
                    if (receipt != null) Text(calendarSavedMessage(receipt))
                    openNotice?.let { Text(it) }
                    (openError ?: conversation.failure)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                if (receipt != null) TextButton(onClick = {
                    if (!opening) {
                        opening = true
                        openError = null
                        openNotice = null
                        scope.launch {
                            try {
                                val view = openSavedCalendarEvent(context, receipt, awaitDeparture = {
                                    withTimeoutOrNull(800) {
                                        lifecycle.currentStateFlow.first { !it.isAtLeast(Lifecycle.State.RESUMED) }
                                    } != null
                                })
                                // A stopped calendar app can accept sync only after it has
                                // been opened. Refresh once more now that it is running.
                                withContext(NonCancellable + Dispatchers.IO) {
                                    refreshGoogleCalendar(context, receipt.uri, receipt.calendar)
                                }
                                if (view == CalendarEventView.DAY)
                                    openNotice = "予定の詳細を直接開けなかったため、予定日のカレンダーを開きました。"
                            } catch (_: ActivityNotFoundException) {
                                openError = "予定は保存されていますが、対応するカレンダーアプリが見つかりませんでした。"
                            } catch (_: SecurityException) {
                                openError = "予定は保存されていますが、カレンダーアプリを開けませんでした。"
                            } catch (_: CalendarEventOpenException) {
                                openError = "予定は保存されていますが、カレンダーアプリの画面を開けませんでした。"
                            } finally { opening = false }
                        }
                    }
                }, enabled = !opening, modifier = Modifier.testTag("calendar-open-event")) {
                    Text(if (opening) "予定を開いています…" else "予定を開く")
                }
                else TextButton(onClick = { conversation.dismiss() }) { Text(if (conversation.preparing) "キャンセル" else "閉じる") }
            },
            dismissButton = { if (receipt != null) TextButton(onClick = { conversation.dismiss() }) { Text("閉じる") } },
        )
        return
    }
    var draft by remember(session.id) { mutableStateOf(session.input.draft) }
    var showFacilityImage by remember(session.id) { mutableStateOf(false) }
    val facilityImages = remember(session.id) {
        (listOfNotNull(session.input.facilityPreviewUri) + session.input.imageUris).distinct().map(Uri::parse)
    }
    if (showFacilityImage) AttachmentFullscreenViewer(facilityImages, 0) { showFacilityImage = false }
    var selectedCalendar by remember(session.id) { mutableStateOf<Long?>(null) }
    LaunchedEffect(conversation.calendars) {
        if (selectedCalendar !in conversation.calendars.map { it.id }) selectedCalendar = conversation.calendars.singleOrNull()?.id
    }
    val enabled = !conversation.saving
    val facilityReviewed = !session.input.draft.facilityReviewRequired || (draft.facilityNameConfirmed && draft.facilityName.isNotBlank())
    AlertDialog(
        onDismissRequest = { conversation.dismiss() },
        modifier = Modifier.testTag("calendar-schedule-dialog"),
        title = { Text("Googleカレンダーに登録") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (draft.facilityCandidates.isNotEmpty() || draft.facilityName.isNotBlank())
                    "医療機関名・日時・保存先を確認して「登録」を押してください。" else "タイトル・日時・保存先を確認して「登録」を押してください。", style = MaterialTheme.typography.bodyMedium)
                draft.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (draft.facilityCandidates.isNotEmpty() || draft.facilityName.isNotBlank()) {
                    session.input.facilityPreviewUri?.let { preview ->
                        Text("元画像の医療機関名", style = MaterialTheme.typography.labelLarge)
                        AndroidView(factory = { ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER } },
                            update = { it.setImageURI(Uri.parse(preview)) }, modifier = Modifier.fillMaxWidth().height(72.dp)
                                .clickable { showFacilityImage = true }.testTag("calendar-facility-preview"))
                    }
                    if (facilityImages.isNotEmpty()) TextButton(onClick = { showFacilityImage = true }, enabled = enabled,
                        modifier = Modifier.testTag("calendar-facility-open-image")) { Text("元画像を拡大して確認") }
                    CalendarField("医療機関名", draft.facilityName, enabled, "calendar-facility-name") { draft = draft.withFacilityName(it) }
                    if (draft.facilityCandidates.size > 1) {
                        Text("読み取り候補（元画像と照合してください）", style = MaterialTheme.typography.bodySmall)
                        draft.facilityCandidates.forEach { name -> TextButton(enabled = enabled, onClick = { draft = draft.withFacilityName(name) }) { Text(name) } }
                    }
                    if (session.input.draft.facilityReviewRequired) Row(Modifier.fillMaxWidth()
                        .toggleable(value = draft.facilityNameConfirmed, enabled = enabled, role = Role.Checkbox,
                            onValueChange = { draft = draft.copy(facilityNameConfirmed = it) })
                        .testTag("calendar-facility-confirm"), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(draft.facilityNameConfirmed, onCheckedChange = null)
                        Text("医療機関名を元画像と照合しました", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                CalendarField("タイトル", draft.title, enabled, "calendar-title") {
                    draft = draft.copy(title = it, facilityTitleDerived = false, facilityNameConfirmed = !session.input.draft.facilityReviewRequired)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CalendarField("開始日", draft.startDate, enabled, "calendar-start-date", Modifier.weight(1f), ascii = true) { draft = draft.copy(startDate = it) }
                    CalendarField("開始時刻", draft.startTime, enabled, "calendar-start-time", Modifier.weight(0.7f), ascii = true) { draft = draft.copy(startTime = it) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CalendarField("終了日", draft.endDate, enabled, "calendar-end-date", Modifier.weight(1f), ascii = true) { draft = draft.copy(endDate = it) }
                    CalendarField("終了時刻", draft.endTime, enabled, "calendar-end-time", Modifier.weight(0.7f), ascii = true) { draft = draft.copy(endTime = it) }
                }
                Text("日付: YYYY-MM-DD ／ 時刻: HH:mm", style = MaterialTheme.typography.bodySmall)
                CalendarField("タイムゾーン", draft.timeZone, enabled, "calendar-time-zone", ascii = true) { draft = draft.copy(timeZone = it) }
                CalendarField("場所（任意）", draft.location, enabled, "calendar-location") {
                    draft = draft.copy(location = it, facilityLocationDerived = false, facilityNameConfirmed = !session.input.draft.facilityReviewRequired)
                }
                OutlinedTextField(draft.description, { draft = draft.copy(description = it) }, label = {
                    Text(if (draft.facilityName.isNotBlank() || draft.facilityCandidates.isNotEmpty()) "メモ（担当医・受付など）" else "メモ（任意）")
                },
                    modifier = Modifier.fillMaxWidth().testTag("calendar-description"), enabled = enabled, minLines = 2, maxLines = 6)
                if (session.input.source.isNotBlank()) {
                    Text("画像から読み取った内容", style = MaterialTheme.typography.labelLarge)
                    Text(session.input.source.take(2000), style = MaterialTheme.typography.bodySmall, maxLines = 12)
                }
                Text("保存先", style = MaterialTheme.typography.titleSmall)
                conversation.calendars.forEach { calendar ->
                    Row(Modifier.fillMaxWidth().selectable(selected = selectedCalendar == calendar.id, enabled = enabled,
                        role = Role.RadioButton, onClick = { selectedCalendar = calendar.id }), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selectedCalendar == calendar.id, onClick = null, enabled = enabled)
                        Column { Text(calendar.name); Text(calendar.account, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                if (conversation.loadingCalendars) CircularProgressIndicator()
                TextButton(enabled = enabled && !conversation.loadingCalendars, onClick = {
                    if (hasCalendarPermissions(context)) conversation.loadCalendars()
                    else permission.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
                }, modifier = Modifier.testTag("calendar-load-calendars")) {
                    Text(if (hasCalendarPermissions(context)) "保存先を再読み込み" else "カレンダーへのアクセスを許可")
                }
                if (conversation.calendars.isEmpty()) {
                    TextButton(enabled = enabled, onClick = { open(Intent(Settings.ACTION_SYNC_SETTINGS)) }) { Text("アカウントの同期設定を開く") }
                }
                if (conversation.failure != null && !hasCalendarPermissions(context)) {
                    TextButton(enabled = enabled, onClick = { open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }) { Text("LAMIの権限設定を開く") }
                }
                (openError ?: conversation.failure)?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("calendar-error")) }
                Text("登録後、Googleカレンダーへの同期と表示更新をすぐに要求します。通信状況により反映まで時間がかかる場合があります。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(enabled = enabled && facilityReviewed && !conversation.loadingCalendars && selectedCalendar != null, onClick = { conversation.save(draft, selectedCalendar) },
                modifier = Modifier.testTag("calendar-save")) { Text(if (conversation.saving) "保存を確認中…" else "登録") }
        },
        dismissButton = { TextButton(enabled = enabled, onClick = { conversation.dismiss() }) { Text("キャンセル") } },
    )
}

@Composable
private fun CalendarField(label: String, value: String, enabled: Boolean, tag: String, modifier: Modifier = Modifier, ascii: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(value, change, modifier = modifier.fillMaxWidth().testTag(tag), enabled = enabled,
        label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (ascii) KeyboardType.Ascii else KeyboardType.Text))
}
