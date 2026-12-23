package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.skills.calendar.AndroidGoogleCalendarStore
import io.github.ninbyo02.lami.skills.calendar.CalendarAgendaEntry
import io.github.ninbyo02.lami.skills.calendar.GoogleCalendar
import io.github.ninbyo02.lami.skills.calendar.hasCalendarReadPermission
import io.github.ninbyo02.lami.spaces.SpaceCalendarLink
import io.github.ninbyo02.lami.spaces.SpaceCalendarSnapshot
import io.github.ninbyo02.lami.spaces.SpaceStore
import io.github.ninbyo02.lami.spaces.observeSpaceCalendar
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal data class SpaceCalendarUi(val link: SpaceCalendarLink?, val message: String?, val connectionError: Boolean)

@Composable
internal fun rememberSpaceCalendar(store: SpaceStore, spaceId: String): SpaceCalendarUi {
    val links = remember(store, spaceId) { store.calendarLink(spaceId) }
    val link by links.collectAsStateWithLifecycle(initialValue = null)
    var connectionError by remember(store, spaceId) { mutableStateOf(false) }
    LaunchedEffect(store, spaceId, link) {
        try {
            store.loadCalendarLink(spaceId)
            connectionError = false
        } catch (_: IOException) {
            connectionError = true
        }
    }
    return SpaceCalendarUi(link, spaceCalendarMessage(link), connectionError && link == null)
}

@Composable
internal fun SpaceCalendarButton(store: SpaceStore, spaceId: String, calendar: SpaceCalendarUi, enabled: Boolean) {
    var open by rememberSaveable(spaceId) { mutableStateOf(false) }
    IconButton(
        onClick = { open = true },
        enabled = enabled,
        modifier = Modifier.testTag("space-calendar-open"),
    ) {
        Icon(
            Icons.Outlined.CalendarToday,
            stringResource(R.string.space_calendar_connect),
            tint = if (calendar.link == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
        )
    }
    if (open) SpaceCalendarLinkDialog(store, spaceId, calendar) { open = false }
}

@Composable
internal fun SpaceCalendarLinkDialog(
    store: SpaceStore,
    spaceId: String,
    calendar: SpaceCalendarUi,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val calendarStore = remember(context.applicationContext) { AndroidGoogleCalendarStore(context) }
    var allowed by remember { mutableStateOf(hasCalendarReadPermission(context)) }
    var calendars by remember { mutableStateOf<List<GoogleCalendar>?>(null) }
    var readFailed by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var permissionResult by remember { mutableStateOf(0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permissionResult++ }
    LaunchedEffect(lifecycle, calendarStore, permissionResult) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            allowed = hasCalendarReadPermission(context)
            readFailed = false
            calendars = null
            if (allowed) {
                try {
                    calendars = calendarStore.readableCalendars()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: RuntimeException) {
                    allowed = hasCalendarReadPermission(context)
                    readFailed = allowed
                }
            }
        }
    }

    fun select(link: SpaceCalendarLink?) {
        if (saving) return
        saving = true
        saveFailed = false
        scope.launch {
            try {
                store.setCalendarLink(spaceId, link)
                onClose()
            } catch (_: IOException) {
                saveFailed = true
            } finally {
                saving = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        title = { Text(stringResource(R.string.space_calendar_connect)) },
        text = {
            Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.space_calendar_choose))
                val choices = calendars
                when {
                    !allowed -> {
                        Text(stringResource(R.string.space_calendar_permission))
                        TextButton(onClick = { permission.launch(Manifest.permission.READ_CALENDAR) }) {
                            Text(stringResource(R.string.space_calendar_grant))
                        }
                    }
                    readFailed -> Text(stringResource(R.string.space_calendar_failed))
                    choices == null -> Text(stringResource(R.string.space_calendar_loading))
                    choices.isEmpty() -> Text(stringResource(R.string.space_calendar_no_sources))
                    else -> choices.forEach { choice ->
                        val link = SpaceCalendarLink(choice.id, choice.account)
                        val selected = link == calendar.link
                        ListItem(
                            headlineContent = { Text(choice.name.ifBlank { stringResource(R.string.space_calendar_heading) }) },
                            supportingContent = choice.account.takeIf(String::isNotBlank)?.let { account -> { Text(account) } },
                            leadingContent = { RadioButton(selected, onClick = null, enabled = !saving) },
                            modifier = Modifier.fillMaxWidth().testTag("space-calendar-choice-${choice.id}")
                                .selectable(selected, enabled = !saving, role = Role.RadioButton, onClick = { select(link) }),
                        )
                    }
                }
                if (saveFailed || calendar.connectionError) {
                    Text(stringResource(R.string.space_calendar_connection_failed), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose, enabled = !saving) { Text(stringResource(R.string.space_close)) }
        },
        dismissButton = {
            if (calendar.link != null) {
                TextButton(
                    onClick = { select(null) },
                    enabled = !saving,
                    modifier = Modifier.testTag("space-calendar-disconnect"),
                ) { Text(stringResource(R.string.space_calendar_disconnect)) }
            }
        },
    )
}

@Composable
private fun spaceCalendarMessage(link: SpaceCalendarLink?): String? {
    if (link == null) return null
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var snapshot by remember(link) { mutableStateOf<SpaceCalendarSnapshot>(SpaceCalendarSnapshot.Loading) }
    LaunchedEffect(context, lifecycle, link) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            observeSpaceCalendar(context, link).collect { snapshot = it }
        }
    }
    val agenda = (snapshot as? SpaceCalendarSnapshot.Ready)?.agenda
    val heading = stringResource(R.string.space_calendar_heading)
    val allDay = stringResource(R.string.space_calendar_all_day)
    val untitled = stringResource(R.string.space_calendar_untitled)
    val truncated = stringResource(R.string.space_calendar_truncated)
    val status = when (snapshot) {
        SpaceCalendarSnapshot.Loading -> stringResource(R.string.space_calendar_loading)
        SpaceCalendarSnapshot.PermissionRequired -> stringResource(R.string.space_calendar_permission)
        SpaceCalendarSnapshot.Unavailable -> stringResource(R.string.space_calendar_unavailable)
        SpaceCalendarSnapshot.Failed -> stringResource(R.string.space_calendar_failed)
        is SpaceCalendarSnapshot.Ready -> if (agenda?.entries.isNullOrEmpty()) stringResource(R.string.space_calendar_no_events) else ""
    }
    val locale = LocalConfiguration.current.locales.get(0) ?: Locale.getDefault()
    return remember(agenda, locale, heading, status, allDay, untitled, truncated) {
        val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
        val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
        JSONObject().apply {
            put("type", "lami-space-calendar")
            put("heading", heading)
            val range = agenda?.query?.let { date.format(it.start) + " – " + date.format(it.endExclusive.minusDays(1)) }
            put("status", listOfNotNull(range, status.takeIf(String::isNotBlank)).joinToString("\n"))
            put("note", truncated.takeIf { agenda?.truncated == true })
            put("events", JSONArray().apply {
                if (agenda != null) for (entry in agenda.entries) {
                    put(JSONObject()
                        .put("title", entry.title.ifBlank { untitled })
                        .put("time", calendarEventTime(entry, agenda.query.zone, date, time, allDay))
                        .put("location", entry.location))
                }
            })
        }.toString()
    }
}

private fun calendarEventTime(
    event: CalendarAgendaEntry,
    zone: ZoneId,
    date: DateTimeFormatter,
    time: DateTimeFormatter,
    allDay: String,
): String {
    val displayZone = if (event.allDay) ZoneOffset.UTC else zone
    val start = Instant.ofEpochMilli(event.beginMillis).atZone(displayZone)
    val end = Instant.ofEpochMilli(event.endMillis).atZone(displayZone)
    val firstDate = start.toLocalDate()
    if (event.allDay) {
        val lastDate = end.toLocalDate().minusDays(1)
        val range = if (lastDate > firstDate) "${date.format(firstDate)} – ${date.format(lastDate)}" else date.format(firstDate)
        return "$range · $allDay"
    }
    val endDate = date.format(end).takeIf { end.toLocalDate() != firstDate }?.plus(" ").orEmpty()
    return "${date.format(start)} ${time.format(start)} – $endDate${time.format(end)}"
}
