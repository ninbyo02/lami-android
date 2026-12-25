package io.github.ninbyo02.lami.task

import io.github.ninbyo02.lami.skills.calendar.calendarReadIntent
import io.github.ninbyo02.lami.skills.calendar.isCalendarSkillRequest
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LayaCalendarIntentTaskTest {
    @Test fun recoveredWeekReadUsesTheExistingTaskPlanAndKeepsRawPrompt() {
        val clock = Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneId.of("Asia/Tokyo"))
        val raw = "今週の予程を確認して"
        assertTrue(isCalendarSkillRequest(raw, false))
        assertFalse(isCalendarSkillRequest(raw, true))
        val plan = currentWeekCalendarTask(raw, checkNotNull(calendarReadIntent(raw, clock)))!!
        assertEquals(listOf(TaskCapability.CALENDAR_WEEK), plan.steps)
        assertEquals(raw, plan.calendarRequest?.prompt)
        assertEquals(LocalDate.of(2026, 12, 21), plan.calendarRequest?.query?.start)
        assertEquals(LocalDate.of(2026, 12, 28), plan.calendarRequest?.query?.endExclusive)
        assertEquals(plan.descriptors(TaskPolicy()).single().effect, EffectKind.READ_ONLY)
        assertNull(calendarReadIntent("今週の予定を各人しないで", clock))
    }
    @Test fun compoundPlanIsBoundToExactReadOnlyOrderedCapabilitiesAndFixedWeek() {
        val clock = Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneId.of("Asia/Tokyo"))
        val raw = "LAMIの推論状態と今週の予程を確認して"
        val intent = requireNotNull(calendarReadIntent(raw, clock))
        val plan = requireNotNull(currentWeekCalendarTask(raw, intent))
        assertEquals(listOf(TaskCapability.RUNTIME_STATUS, TaskCapability.CALENDAR_WEEK), plan.steps)
        assertEquals(raw, plan.calendarRequest?.prompt)
        assertEquals(LocalDate.of(2026, 12, 21), plan.calendarRequest?.query?.start)
        assertTrue(plan.descriptors(TaskPolicy()).all { it.effect == EffectKind.READ_ONLY })
        assertTrue(plan.descriptors(TaskPolicy(requireStatusApproval = true)).first().requiresApproval)
        assertTrue(runCatching { TaskPlan("bad", plan.steps.reversed(), plan.calendarRequest) }.isFailure)
        assertTrue(runCatching { TaskPlan("bad", listOf(TaskCapability.CONFIRMED_NOOP, TaskCapability.CALENDAR_WEEK), plan.calendarRequest) }.isFailure)
    }

    @Test fun sequentialReadOnlyPlanAndUnsupportedCompoundNeverSubmitHalf() {
        val clock = Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneId.of("Asia/Tokyo"))
        val raw = "今週の予定を確認して、それからLAMIの推論状態を確認して"
        val reverse = "LAMIの推論状態を確認して、次に今週の予定をチェックして"
        for ((request, order) in listOf(
            raw to listOf(TaskCapability.CALENDAR_WEEK, TaskCapability.RUNTIME_STATUS),
            reverse to listOf(TaskCapability.RUNTIME_STATUS, TaskCapability.CALENDAR_WEEK))) {
            val plan = requireNotNull(currentWeekCalendarTask(request, requireNotNull(calendarReadIntent(request, clock))))
            assertEquals(order, plan.steps)
            assertEquals(request, plan.calendarRequest?.prompt)
            assertTrue(plan.descriptors(TaskPolicy()).all { it.effect == EffectKind.READ_ONLY })
        }
        for (request in listOf(raw + "、鍵を開けて", "今週の予定とLAMIの推論状態を確認しないで", "『" + raw + "』",
            "明日" + raw, raw + "、PCを起動して")) {
            val invalid = requireNotNull(calendarReadIntent(request, clock))
            assertTrue(request, invalid is io.github.ninbyo02.lami.skills.calendar.CalendarReadIntent.Invalid)
            assertNull(currentWeekCalendarTask(request, invalid))
        }
    }
}
