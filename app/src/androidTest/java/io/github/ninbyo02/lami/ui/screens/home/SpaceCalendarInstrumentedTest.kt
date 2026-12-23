package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.CalendarContract.Events
import android.webkit.WebView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.RootMatchers.withDecorView
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed as isAndroidViewDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.spaces.SpaceDocument
import io.github.ninbyo02.lami.spaces.SpaceRequest
import io.github.ninbyo02.lami.spaces.SpaceStore
import io.github.ninbyo02.lami.spaces.compileSpaceTypeScript
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.allOf
import org.json.JSONArray
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpaceCalendarInstrumentedTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val permissions = GrantPermissionRule.grant(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

    @get:Rule val rules = RuleChain.outerRule(permissions).around(compose)

    @Test fun updatesOnlyTheConnectedCalendarWithoutReloadingTheSpace() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("calendarProviderSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = compose.activity.applicationContext
        val store = SpaceStore.get(context)
        val id = UUID.randomUUID().toString()
        val calendars = mutableListOf<CalendarProviderTestSandbox>()
        try {
            val selected = runBlocking { CalendarProviderTestSandbox.create(context) }.also { calendars += it }
            val other = runBlocking { CalendarProviderTestSandbox.create(context) }.also { calendars += it }
            val event = insertEvent(context, selected.id, INITIAL_TITLE, daysFromToday = 1)
            insertEvent(context, other.id, "Other calendar’s event", daysFromToday = 1)
            insertEvent(context, selected.id, "Later than the seven-day range", daysFromToday = 8)
            runBlocking {
                val document = SpaceDocument.fromReply(SPACE_REPLY)
                val javaScript = compileSpaceTypeScript(context, document.typeScript)
                store.save(SpaceRequest(id, 0, SPACE_TITLE), 1, document, javaScript)
            }

            openSpace()
            waitForTitles()
            clickEnabled("space-calendar-open")
            val choiceTag = "space-calendar-choice-${selected.id}"
            clickEnabled(choiceTag)
            compose.waitUntil(10_000) { !compose.onNodeWithTag(choiceTag).isDisplayed() }
            waitForTitles(INITIAL_TITLE)
            assertEquals("true", evaluate("document.querySelector('#agenda > .lami-calendar-list') !== null"))
            assertEquals("false", evaluate("document.querySelector('#agenda b') !== null"))
            assertEquals("Test meeting room", JSONTokener(evaluate("document.querySelector('.lami-calendar-event-location').textContent")).nextValue())
            assertEquals("false", evaluate("document.querySelector('#agenda').textContent.includes('Provider-only meeting notes')"))
            evaluate("document.querySelector('#note').value = 'Keep this note'")

            assertEquals(1, context.contentResolver.update(event, ContentValues().apply {
                put(Events.TITLE, "Updated agenda item")
            }, null, null))
            waitForTitles("Updated agenda item")
            assertEquals("Keep this note", JSONTokener(evaluate("document.querySelector('#note').value")).nextValue())

            insertEvent(context, selected.id, "Added agenda item", daysFromToday = 2)
            waitForTitles("Updated agenda item", "Added agenda item")
            assertEquals(1, context.contentResolver.delete(event, null, null))
            waitForTitles("Added agenda item")

            val reopenedStore = SpaceStore(context.filesDir.resolve("spaces"))
            assertEquals(selected.id, runBlocking {
                reopenedStore.loadCalendarLink(id)
                reopenedStore.calendarLink(id).first()?.calendarId
            })
            runBlocking {
                val saved = requireNotNull(store.read(id))
                val withoutCalendarSlot = SpaceDocument.fromReply(SPACE_REPLY.replace(CALENDAR_SLOT, ""))
                store.save(SpaceRequest(id, 1, SPACE_TITLE), 2, withoutCalendarSlot, saved.javaScript)
            }
            compose.activityRule.scenario.recreate()
            openSpace()
            compose.waitUntil(10_000) { compose.onNodeWithTag("space-web-view").isDisplayed() }
            compose.waitUntil(10_000) { evaluate("document.querySelector('#note') !== null") == "true" }
            waitForTitles()
            assertEquals("false", evaluate("document.querySelector('[data-lami-calendar]') !== null"))
            compose.onNodeWithTag("space-calendar-open").assertDoesNotExist()
            // The connection remains manageable from the library after a revision removes its display slot.
            clickEnabled("space-close-viewer")
            clickEnabled("space-connections-$id")
            clickEnabled("space-settings-calendar")
            val disconnect = compose.onNode(hasTestTag("space-calendar-disconnect") and isEnabled())
            compose.waitUntil(10_000) { disconnect.isDisplayed() }
            disconnect.performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(10_000) { !compose.onNodeWithTag("space-calendar-disconnect").isDisplayed() }
            assertNull(runBlocking { store.calendarLink(id).first() })
        } finally {
            runBlocking {
                store.setCalendarLink(id, null)
                context.filesDir.resolve("spaces").resolve(id).deleteRecursively()
                store.refresh()
            }
            calendars.forEach(CalendarProviderTestSandbox::close)
        }
    }

    private fun openSpace() {
        val drawer = compose.onNodeWithContentDescription("チャット一覧")
        compose.waitUntil(20_000) { drawer.isDisplayed() }
        drawer.performClick()
        clickEnabled("open-spaces")
        val title = hasText(SPACE_TITLE)
        val item = compose.onNode(hasTestTag("space-library-item") and (title or hasAnyDescendant(title)))
        compose.waitUntil(10_000) { item.isDisplayed() }
        item.performClick()
    }

    private fun clickEnabled(tag: String) {
        val node = compose.onNode(hasTestTag(tag) and isEnabled())
        compose.waitUntil(10_000) { node.isDisplayed() }
        node.performClick()
    }

    private fun insertEvent(context: Context, id: Long, title: String, daysFromToday: Long): Uri {
        val zone = ZoneId.systemDefault()
        val start = LocalDate.now(zone).plusDays(daysFromToday).atTime(10, 0).atZone(zone).toInstant()
        return requireNotNull(context.contentResolver.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, id)
            put(Events.TITLE, title)
            put(Events.EVENT_LOCATION, "Test meeting room")
            put(Events.DESCRIPTION, "Provider-only meeting notes")
            put(Events.DTSTART, start.toEpochMilli())
            put(Events.DTEND, start.plusSeconds(3600).toEpochMilli())
            put(Events.EVENT_TIMEZONE, zone.id)
            put(Events.ALL_DAY, 0)
        }))
    }

    private fun waitForTitles(vararg expected: String) {
        compose.waitUntil(10_000) { compose.onNodeWithTag("space-web-view").isDisplayed() }
        val titles = expected.toList()
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            if (eventTitles() == titles) return
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        assertEquals(titles, eventTitles())
    }

    private fun eventTitles(): List<String> {
        val result = evaluate("Array.from(document.querySelectorAll('.lami-calendar-event-title'), node => node.textContent)")
        val titles = JSONArray(result)
        return List(titles.length()) { titles.getString(it) }
    }

    private fun evaluate(script: String): String {
        val result = CompletableFuture<String>()
        val page = allOf(isAssignableFrom(WebView::class.java), isAndroidViewDisplayed())
        onView(page).inRoot(withDecorView(hasDescendant(page))).check { view, missing ->
            if (missing != null) throw missing
            (view as WebView).evaluateJavascript(script) { result.complete(it) }
        }
        return result.get(5, TimeUnit.SECONDS)
    }

    companion object {
        private const val SPACE_TITLE = "Agenda space fixture"
        private const val INITIAL_TITLE = "Team <b>meeting</b>"
        private const val CALENDAR_SLOT = "<section id=\"agenda\" data-lami-calendar></section>"
        private const val FENCE = "\u0060\u0060\u0060"
        private val SPACE_REPLY = """
            ${FENCE}html
            <!doctype html><html><head><title>$SPACE_TITLE</title></head>
            <body><input id="note">$CALENDAR_SLOT
            <script type="text/typescript">
            const note = document.querySelector<HTMLInputElement>("#note");
            if (note) note.value = "Personal note";
            </script></body></html>
            $FENCE
        """.trimIndent()
    }
}
