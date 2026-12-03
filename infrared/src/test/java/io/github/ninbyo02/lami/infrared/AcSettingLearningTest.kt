package io.github.ninbyo02.lami.infrared

import io.github.ninbyo02.remotest.RemoSignal
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.UUID

class AcSettingLearningTest {
    private val endpoint = "http://192.168.52.85:80/messages"
    private val signal = RemoSignal("us", 35, listOf(4500, 4500, 550, 1600, 550, 550, 550))

    @Test fun temperaturePlanUsesHalfDegreeIntegersAndTwoCompletePasses() {
        val steps = acLearningSteps(AcLearningMode.TEMPERATURE)
        assertEquals(listOf(52, 53, 54, 52, 53, 54), steps.map { it.temperatureHalfDegrees })
        assertEquals(listOf(1, 1, 1, 2, 2, 2), steps.map { it.repeatIndex })
        assertEquals(6, steps.map { it.id }.distinct().size)
        assertTrue(steps[0].label.contains("26.0℃"))
        assertTrue(steps[1].label.contains("26.5℃"))
        assertTrue(steps.all { it.label.contains("冷房") && it.label.contains("風量自動") && it.label.contains("タイマーなし") })
        assertEquals(2, acLearningSteps(AcLearningMode.SWING).size)
        assertTrue(acLearningSteps(AcLearningMode.SWING).all { it.temperatureHalfDegrees == null && it.pressedButton == "スイング" })
    }

    @Test fun draftsPreserveRawFrequencyMetadataAndDoNotBecomeCollected() {
        val data = signal.data.toMutableList()
        val original = signal.copy(data = data)
        val draft = appendAcLearningDraft(session(), original, endpoint, "温度▲", nowEpochMillis = 101, captureId = id(2))
        data[0] = 99
        val saved = draft.captures.single()
        assertEquals(signal, saved.signal)
        assertEquals(35, saved.signal.freq)
        assertEquals(endpoint, saved.endpoint)
        assertEquals("温度▲", saved.pressedButton)
        assertEquals(101L, saved.receivedAtEpochMillis)
        assertEquals(id(2), saved.id)
        assertFalse(saved.confirmed)
        assertNull(saved.confirmedAtEpochMillis)
        assertTrue(draft.acceptedCaptureIds.isEmpty())
        assertEquals(session().currentStepId, draft.currentStepId)
        assertFalse(draft.isComplete)
    }

    @Test fun explicitConfirmCollectsOnlyCurrentLatestDraftAndAdvancesAtomically() {
        val draft = appendAcLearningDraft(session(), signal, endpoint, "温度▲", nowEpochMillis = 101, captureId = id(2))
        val confirmed = confirmAcLearningCapture(draft, id(2), nowEpochMillis = 102)
        assertTrue(confirmed.captures.single().confirmed)
        assertEquals(102L, confirmed.captures.single().confirmedAtEpochMillis)
        assertEquals(id(2), confirmed.acceptedCaptureIds[draft.currentStepId])
        assertEquals(draft.steps[1].id, confirmed.currentStepId)
        assertEquals(2, confirmed.revision)
        assertThrows(IllegalArgumentException::class.java) { confirmAcLearningCapture(confirmed, id(2), nowEpochMillis = 103) }
    }

    @Test fun retakeKeepsOldRawAndConfirmedHistoryButRequiresItsOwnReview() {
        val draft = appendAcLearningDraft(session(), signal, endpoint, "冷房", nowEpochMillis = 101, captureId = id(2))
        val accepted = confirmAcLearningCapture(draft, id(2), nowEpochMillis = 102)
        val back = selectAcLearningStep(accepted, draft.currentStepId, nowEpochMillis = 103)
        val broken = signal.copy(data = listOf(65_535, 100, 500))
        val retake = appendAcLearningDraft(back, broken, endpoint, "温度▼", nowEpochMillis = 104, captureId = id(3))
        assertEquals(2, retake.captures.size)
        assertEquals(signal, retake.captures.first().signal)
        assertTrue(retake.captures.first().confirmed)
        assertEquals(broken, retake.captureForStep(back.currentStepId)?.signal)
        assertNull(retake.acceptedCaptureForStep(back.currentStepId))
        assertThrows(IllegalArgumentException::class.java) { confirmAcLearningCapture(retake, id(2), nowEpochMillis = 105) }
        assertThrows(IllegalArgumentException::class.java) { confirmAcLearningCapture(retake, id(3), nowEpochMillis = 105) }
        assertEquals(retake, AcSettingLearningJson.decode(AcSettingLearningJson.encode(listOf(retake))).single())
    }

    @Test fun identicalBufferedResponseNeedsSeparateAcknowledgementAndNeverProvesFreshness() {
        val draft = appendAcLearningDraft(session(), signal, endpoint, "冷房", previousSignal = signal,
            nowEpochMillis = 101, captureId = id(2))
        assertTrue(draft.captures.single().quality.sameAsPreviousResponse)
        assertTrue(draft.captures.single().quality.canConfirm)
        assertTrue(draft.captures.single().quality.warnings.single().contains("新しく受信した証明はありません"))
        assertThrows(IllegalArgumentException::class.java) { confirmAcLearningCapture(draft, id(2), nowEpochMillis = 102) }
        val confirmed = confirmAcLearningCapture(draft, id(2), acknowledgeSameSignal = true, nowEpochMillis = 102)
        assertTrue(confirmed.captures.single().sameSignalAcknowledged)
        assertEquals(confirmed, AcSettingLearningJson.decode(AcSettingLearningJson.encode(listOf(confirmed))).single())
        assertFalse(inspectAcLearningCapture(signal.copy(freq = 36), acLearningRawFingerprint(signal)).sameAsPreviousResponse)
        assertFalse(inspectAcLearningCapture(signal.copy(data = signal.data + 100), acLearningRawFingerprint(signal)).sameAsPreviousResponse)
    }

    @Test fun previousSessionCaptureIsComparedWhenAnExplicitBaselineIsUnavailable() {
        val draft = appendAcLearningDraft(session(), signal, endpoint, "温度▲", nowEpochMillis = 101, captureId = id(2))
        val next = confirmAcLearningCapture(draft, id(2), nowEpochMillis = 102)
        val repeated = appendAcLearningDraft(next, signal, endpoint, "温度▲", nowEpochMillis = 103, captureId = id(3))
        assertTrue(repeated.captures.last().quality.sameAsPreviousResponse)
    }

    @Test fun qualityRejectsZeroLongOnAndDurationWithoutMutatingRaw() {
        val cases = listOf(listOf(550, 0, 550), listOf(20_000, 550, 550), listOf(65_535, 550, 550),
            listOf(550, 2_000_000, 550), listOf(550, Int.MAX_VALUE, 550, Int.MAX_VALUE, 550))
        cases.forEach { raw ->
            val sample = signal.copy(data = raw)
            assertFalse(raw.toString(), inspectAcLearningCapture(sample).canConfirm)
            assertEquals(raw, sample.data)
            val session = appendAcLearningDraft(session(), sample, endpoint, "温度▲", nowEpochMillis = 101, captureId = id(2))
            // Bad raw is still an immediately durable draft, with no correction or filtering.
            assertEquals(sample, AcSettingLearningJson.decode(AcSettingLearningJson.encode(listOf(session))).single().captures.single().signal)
            assertThrows(IllegalArgumentException::class.java) { confirmAcLearningCapture(session, id(2), true, nowEpochMillis = 102) }
        }
        val offGap = signal.copy(data = listOf(550, 65_535, 550))
        assertTrue(inspectAcLearningCapture(offGap).canConfirm)
        assertTrue(inspectAcLearningCapture(offGap).warnings.single().contains("OFF"))
        assertEquals(listOf(550, 65_535, 550), offGap.data)
        assertTrue(inspectAcLearningCapture(signal.copy(data = listOf(19_999, 1_979_999, 1))).canConfirm)
        assertFalse(inspectAcLearningCapture(signal.copy(data = listOf(19_999, 1_980_000, 1))).canConfirm)
    }

    @Test fun completePlanCanResumeAndCollectEveryStepWithoutCreatingAnyPlaybackAction() {
        var current = session()
        var now = 100L
        current.steps.forEachIndexed { index, step ->
            assertEquals(step.id, current.currentStepId)
            val changed = signal.copy(data = signal.data + (index + 1))
            current = appendAcLearningDraft(current, changed, endpoint, "温度▲", nowEpochMillis = ++now, captureId = id(index + 2L))
            current = AcSettingLearningJson.decode(AcSettingLearningJson.encode(listOf(current))).single()
            current = confirmAcLearningCapture(current, current.captures.last().id, nowEpochMillis = ++now)
        }
        assertTrue(current.isComplete)
        assertEquals(6, current.acceptedCaptureIds.size)
        assertEquals(6, current.captures.count { it.confirmed })
        assertEquals("device-a", current.deviceId)
        assertEquals("toshiba-rg10j5-b3h-bgj", current.remoteModelId)
    }

    @Test fun codecRejectsMalformedTypedUnknownDuplicateAndSemanticallyInconsistentDocuments() {
        val draft = appendAcLearningDraft(session(), signal, endpoint, "温度▲", nowEpochMillis = 101, captureId = id(2))
        val json = AcSettingLearningJson.encode(listOf(draft))
        val invalid = listOf(
            "$json {}", json.replaceFirst("\"version\":2", "\"version\":2.0"),
            json.replaceFirst("\"version\":2", "\"version\":\"2\""),
            json.replaceFirst("\"version\":2", "\"version\":2,\"version\":2"),
            json.replaceFirst("\"version\":2", "\"version\":2,\"\\u0076ersion\":2"),
            "{'version':1,'sessions':[]}", "{\"version\":1,\"sessions\":[],}",
            "{\"version\":01,\"sessions\":[]}", "{\"version\":1,\"sessions\":[]/*comment*/}",
            mutate(json) { it.put("unknown", true) },
            mutateSession(json) { it.put("currentStepId", "invented") },
            mutateSession(json) { it.put("revision", -1) },
            mutateSession(json) { it.put("createdAtEpochMillis", 102) },
            mutateCapture(json) { it.put("confirmed", true).put("confirmedAtEpochMillis", 101) },
            mutateCapture(json) { it.put("endpoint", "http://secret:password@host/messages") },
            mutateCapture(json) { it.put("endpoint", "https://host/messages") },
            mutateCapture(json) { it.put("endpoint", "http://host/messages?token=secret") },
            mutateCapture(json) { it.put("previousResponseFingerprint", "not-a-sha256") },
            mutateCapture(json) { it.getJSONObject("signal").put("freq", 35.5) },
            mutateSession(json) { it.getJSONObject("acceptedCaptureIds").put(draft.currentStepId, id(2)) },
        )
        invalid.forEach { bad -> assertThrows(bad.take(120), IOException::class.java) { AcSettingLearningJson.decode(bad) } }
    }

    @Test fun codecPreservesUnsetModelAndRejectsLimitsBeforeReplacingAnything() {
        val unknown = session().copy(remoteModelId = null)
        assertEquals(unknown, AcSettingLearningJson.decode(AcSettingLearningJson.encode(listOf(unknown))).single())
        assertThrows(IOException::class.java) { AcSettingLearningJson.decode(" ".repeat(AcSettingLearningJson.MAX_JSON_BYTES + 1)) }
        val huge = signal.copy(data = List(AcSettingLearningJson.MAX_INTERVALS_PER_CAPTURE + 1) { 550 })
        assertThrows(IllegalArgumentException::class.java) { appendAcLearningDraft(session(), huge, endpoint, "温度▲", nowEpochMillis = 101, captureId = id(2)) }
        val duplicate = session().copy(id = id(9))
        assertThrows(IOException::class.java) { AcSettingLearningJson.encode(listOf(session(), duplicate)) }
    }

    @Test fun directionAndTimerPlansRecordDistinctPrerequisitesAndExplicitButtonMetadata() {
        assertEquals(listOf(AcLearningMode.TEMPERATURE, AcLearningMode.SWING), AcLearningMode.values().take(2))
        val direction = acLearningSteps(AcLearningMode.DIRECTION)
        assertEquals(2, direction.size)
        assertTrue(direction.all { it.prerequisite == AcLearningPrerequisite.OPERATING && it.pressedButton == "風向" && it.guide.contains("スイングを停止") })
        assertTrue(direction.all { it.label.contains("26.0℃") && it.label.contains("風量自動") && it.label.contains("タイマーなし") })
        val on = acLearningSteps(AcLearningMode.TIMER_ON, 90)
        val off = acLearningSteps(AcLearningMode.TIMER_OFF, 90)
        assertEquals(2, on.size)
        assertEquals(2, off.size)
        assertTrue(on.all { it.prerequisite == AcLearningPrerequisite.STOPPED && it.pressedButton == "入タイマー" })
        assertTrue(off.all { it.prerequisite == AcLearningPrerequisite.OPERATING && it.pressedButton == "切タイマー" })
        assertTrue((on + off).all { it.timerMinutes == 90 && it.label.contains("1.5時間") && it.guide.contains("約3秒") && it.guide.contains("点滅から点灯") && it.guide.contains("毎回") })
        val cancel = acLearningSteps(AcLearningMode.TIMER_CANCEL, 90)
        assertEquals(4, cancel.size)
        assertEquals(4, cancel.map { it.id }.distinct().size)
        assertEquals(listOf(AcLearningPrerequisite.ON_TIMER_SET, AcLearningPrerequisite.ON_TIMER_SET,
            AcLearningPrerequisite.OFF_TIMER_SET, AcLearningPrerequisite.OFF_TIMER_SET), cancel.map { it.prerequisite })
        assertTrue(cancel.all { it.pressedButton == "とりけし" && it.timerMinutes == 90 && it.guide.contains("毎回この前提を作り直し") })
    }

    @Test fun timerRangeFollowsOfficialHalfHoursThenWholeHoursWithoutRoundingOrZeroReservation() {
        assertEquals(34, AC_LEARNING_TIMER_MINUTES.size)
        assertEquals((30..600 step 30).toList() + (660..1440 step 60).toList(), AC_LEARNING_TIMER_MINUTES)
        listOf(AcLearningMode.TIMER_ON, AcLearningMode.TIMER_OFF, AcLearningMode.TIMER_CANCEL).forEach { mode ->
            AC_LEARNING_TIMER_MINUTES.forEach { minutes ->
                val session = newAcSettingLearningSession("timer-device", null, mode, timerMinutes = minutes)
                assertEquals(minutes, session.timerMinutes)
                assertTrue(session.steps.all { it.timerMinutes == minutes })
            }
            listOf(Int.MIN_VALUE, -30, 0, 15, 31, 610, 630, 1450, Int.MAX_VALUE).forEach { minutes ->
                assertThrows(IllegalArgumentException::class.java) { newAcSettingLearningSession("timer-device", null, mode, timerMinutes = minutes) }
            }
            assertEquals(60, newAcSettingLearningSession("timer-device", null, mode).timerMinutes)
        }
        listOf(AcLearningMode.TEMPERATURE, AcLearningMode.SWING, AcLearningMode.DIRECTION).forEach { mode ->
            assertThrows(IllegalArgumentException::class.java) { acLearningSteps(mode, 60) }
        }
        assertEquals("0.5時間", acLearningTimerLabel(30))
        assertEquals("10時間", acLearningTimerLabel(600))
        assertEquals("11時間", acLearningTimerLabel(660))
        assertEquals("24時間", acLearningTimerLabel(1440))
    }

    @Test fun everyNewCaptureStoresImmutableConditionSnapshotAndCompletePlansResumeInVersionTwo() {
        listOf(AcLearningMode.DIRECTION, AcLearningMode.TIMER_ON, AcLearningMode.TIMER_OFF, AcLearningMode.TIMER_CANCEL).forEach { mode ->
            var current = newAcSettingLearningSession("new-device", null, mode, 100, id(10), if (mode.requiresTimerMinutes) 90 else null)
            var now = 100L
            current.steps.forEachIndexed { index, step ->
                current = appendAcLearningDraft(current, signal, endpoint, step.pressedButton, nowEpochMillis = ++now, captureId = id(index + 20L))
                val capture = current.captures.last()
                assertEquals(step.conditionSnapshot, capture.condition)
                current = confirmAcLearningCapture(current, capture.id, acknowledgeSameSignal = true, nowEpochMillis = ++now)
            }
            val encoded = AcSettingLearningJson.encode(listOf(current))
            assertEquals(2, JSONObject(encoded).getInt("version"))
            assertTrue(current.isComplete)
            assertEquals(current, AcSettingLearningJson.decode(encoded).single())
        }
    }

    @Test fun conditionTamperingMissingMetadataAndDurationRelabelAreStrictlyRejected() {
        var current = newAcSettingLearningSession("timer-device", null, AcLearningMode.TIMER_CANCEL, 100, id(10), 60)
        current = appendAcLearningDraft(current, signal, endpoint, "とりけし", nowEpochMillis = 101, captureId = id(20))
        val capture = current.captures.single()
        val condition = capture.condition!!
        listOf<AcLearningConditionSnapshot?>(null, condition.copy(label = ""), condition.copy(label = "a".repeat(301)), condition.copy(timerMinutes = 90),
            condition.copy(prerequisite = AcLearningPrerequisite.OFF_TIMER_SET)).forEach { badCondition ->
            assertThrows(IOException::class.java) { AcSettingLearningJson.encode(listOf(current.copy(captures = listOf(capture.copy(condition = badCondition))))) }
        }
        val historicalWording = current.copy(captures = listOf(capture.copy(condition = condition.copy(label = "取得当時の案内文"))))
        assertEquals(historicalWording, AcSettingLearningJson.decode(AcSettingLearningJson.encode(listOf(historicalWording))).single())
        assertThrows(IOException::class.java) { AcSettingLearningJson.encode(listOf(current.copy(timerMinutes = 90))) }
        val json = AcSettingLearningJson.encode(listOf(current))
        listOf(mutateSession(json) { it.put("timerMinutes", "60") }, mutateSession(json) { it.put("timerMinutes", 60.5) },
            mutateSession(json) { it.put("timerMinutes", 630) }, mutateSession(json) { it.put("mode", "UNKNOWN_TIMER") },
            mutateCapture(json) { it.getJSONObject("condition").put("prerequisite", "UNKNOWN") },
            mutateCapture(json) { it.getJSONObject("condition").put("extra", true) }).forEach { invalid ->
            assertThrows(IOException::class.java) { AcSettingLearningJson.decode(invalid) }
        }
    }

    @Test fun legacyVersionOneRetainsIdsRawAcceptedAndCurrentStepDuringExplicitVersionTwoMigration() {
        val legacy = legacySwingDocument()
        val old = AcSettingLearningJson.decode(legacy).single()
        assertEquals(id(1), old.id)
        assertEquals(id(2), old.captures.single().id)
        assertEquals(signal, old.captures.single().signal)
        assertEquals("swing-2", old.currentStepId)
        assertEquals(mapOf("swing-1" to id(2)), old.acceptedCaptureIds)
        assertNull(old.timerMinutes)
        assertNull(old.captures.single().condition)
        val migrated = AcSettingLearningJson.encode(listOf(old))
        assertEquals(2, JSONObject(migrated).getInt("version"))
        assertEquals(old, AcSettingLearningJson.decode(migrated).single())
        assertThrows(IOException::class.java) { AcSettingLearningJson.decode(legacy.replace("\"SWING\"", "\"DIRECTION\"")) }
    }

    private fun legacySwingDocument(): String = """{"version":1,"sessions":[{"id":"${id(1)}","deviceId":"device-a","remoteModelId":null,"mode":"SWING","currentStepId":"swing-2","createdAtEpochMillis":100,"updatedAtEpochMillis":102,"revision":2,"captures":[{"id":"${id(2)}","stepId":"swing-1","signal":${signal.toJson()},"endpoint":"$endpoint","receivedAtEpochMillis":101,"pressedButton":"スイング","previousResponseFingerprint":null,"confirmed":true,"confirmedAtEpochMillis":102,"sameSignalAcknowledged":false}],"acceptedCaptureIds":{"swing-1":"${id(2)}"}}]}"""

    private fun session() = newAcSettingLearningSession("device-a", "toshiba-rg10j5-b3h-bgj", AcLearningMode.TEMPERATURE,
        nowEpochMillis = 100, sessionId = id(1))
    private fun id(number: Long) = UUID(0, number).toString()
    private fun mutate(json: String, block: (JSONObject) -> Unit): String = JSONObject(json).also(block).toString()
    private fun mutateSession(json: String, block: (JSONObject) -> Unit): String = mutate(json) { block(it.getJSONArray("sessions").getJSONObject(0)) }
    private fun mutateCapture(json: String, block: (JSONObject) -> Unit): String = mutateSession(json) { block(it.getJSONArray("captures").getJSONObject(0)) }
}
