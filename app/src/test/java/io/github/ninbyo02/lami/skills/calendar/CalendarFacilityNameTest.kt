package io.github.ninbyo02.lami.skills.calendar

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class CalendarFacilityNameTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"), ZoneId.of("Asia/Tokyo"))
    private val name = "お茶の水・井上眼科クリニック"
    private fun draft(ocr: String, enlarged: String = "") = calendarAppointmentDraft("カレンダーに登録して",
        "$ocr\n来院日:2026年12月19日\n来院時間:09:30〜10:30\n受付場所:19階総合受付", clock, enlarged)

    @Test fun reportedExtraCharacterAndDotVariantsUseTheExactSourceNameInBothSavedFields() {
        for (raw in listOf("お茶の水・井上眼科料クリニック", "お茶の水·井上眼科料クリニック",
            "お茶の水 井上眼科料クリニック", "お茶の水 ・ 井上眼科クリニック")) {
            val result = draft(raw, name)
            assertEquals(name, result.facilityName)
            assertEquals("診察（$name）", result.event().title)
            assertEquals(name, result.event().location)
            assertTrue(result.description.contains("19階総合受付"))
        }
    }

    @Test fun otherNamesAndSimilarSurnamesAreNotReplacedWithTheKnownHospital() {
        for (raw in listOf("お茶の水・村上眼科クリニック", "井上眼科クリニック", "山田眼科医院", "東京大学医学部附属病院")) {
            assertEquals(raw, draft(raw).facilityName)
            assertEquals(raw, draft(raw).location)
        }
        assertEquals("井上眼科料クリニック", canonicalCalendarFacilityName("井上眼科料クリニック"))
    }

    @Test fun disagreeingOcrViewsRequireAChoiceInsteadOfSavingTheFirstGuess() {
        val result = draft("山田眼科クリニック", "村上眼科クリニック")
        assertEquals("", result.facilityName)
        assertEquals("", result.location)
        assertEquals("診察", result.title)
        assertEquals(setOf("山田眼科クリニック", "村上眼科クリニック"), result.facilityCandidates.toSet())
        assertTrue(result.notes.any { "候補が一致しません" in it })
        val chosen = result.withFacilityName("村上眼科クリニック")
        assertEquals("診察（村上眼科クリニック）", chosen.title)
        assertEquals("村上眼科クリニック", chosen.location)
    }

    @Test fun explicitUserNameTakesPrecedenceOverBothOcrViews() {
        val result = calendarAppointmentDraft("病院名:山田眼科クリニック\nカレンダーに登録して", name, clock, "村上眼科クリニック")
        assertEquals("山田眼科クリニック", result.facilityName)
        assertEquals(listOf("山田眼科クリニック"), result.facilityCandidates)
        for (raw in listOf("さくら眼科", "中央診療所", "North Eye Center")) {
            val labelled = calendarAppointmentDraft("病院名:$raw\nカレンダーに登録して", "", clock)
            assertEquals(raw, labelled.facilityName)
            assertEquals(raw, labelled.location)
        }
    }

    @Test fun facilityEditsUpdateDerivedFieldsAndInvalidateTheImageConfirmation() {
        val original = draft(name).copy(facilityReviewRequired = true, facilityNameConfirmed = false)
        invalid(original)
        val confirmed = original.copy(facilityNameConfirmed = true)
        assertEquals(name, confirmed.event().location)
        val edited = confirmed.withFacilityName("山田眼科医院")
        assertEquals("診察（山田眼科医院）", edited.title)
        assertEquals("山田眼科医院", edited.location)
        assertFalse(edited.facilityNameConfirmed)
        invalid(edited)
        assertEquals("山田眼科医院", edited.copy(facilityNameConfirmed = true).event().location)
        val custom = confirmed.copy(title = "再検査", location = "本館", facilityTitleDerived = false, facilityLocationDerived = false)
        assertEquals("再検査", custom.withFacilityName("山田眼科医院").title)
        assertEquals("本館", custom.withFacilityName("山田眼科医院").location)
    }

    @Test fun aKnownWrongNameCannotBeReintroducedByEditingTheTitleAfterReview() {
        val result = draft(name).copy(facilityReviewRequired = true, facilityNameConfirmed = true)
        invalid(result.copy(title = "診察（お茶の水・井上眼科料クリニック）"))
        invalid(result.copy(location = "お茶の水·井上眼科料クリニック"))
    }

    private fun invalid(draft: CalendarAppointmentDraft) {
        try { draft.event(); fail("Unreviewed or known incorrect name must not be saved") } catch (_: IllegalArgumentException) { }
    }
}
