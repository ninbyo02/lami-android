package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.infrared.NatureRemoRoomTemperature
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RoomTemperatureTest {
    private val now = Instant.parse("2026-11-28T12:42:00Z")
    private val zone = ZoneId.of("Asia/Tokyo")

    @Test fun recognizesTheScreenshotQuestionAndOrdinarySensorQueriesWithoutAModel() {
        val policy = RemoteControlConversationPolicy()
        for (text in listOf("今の室温は何度ですか", "室温を教えて。", "現在の部屋の温度は何度？", "室内の温度を教えてください", 
            "Nature Remoの室温を教えて", "ネイチャーリモの温度は何度", "ラミィ、室温を教えて", "室温", "今の室温は？", "室温は何℃ですか")) {
            assertTrue(text, isRoomTemperatureRequest(text))
            assertTrue(policy.canRouteWithoutChatModel(text, emptyList()))
            assertEquals(RemoteControlConversationRoute.RoomTemperature, policy.route(text, emptyList(), nowMs = 1))
            assertEquals(RemoteControlConversationRoute.Chat, policy.route(text, emptyList(), hasAttachments = true, nowMs = 1))
        }
    }

    @Test fun doesNotTurnSetpointsWeatherQuotationsOrCompoundRequestsIntoSensorReads() {
        for (text in listOf("エアコンを27.5℃にして", "エアコンの設定温度は何度", "外の気温は何度", "今何度ですか", "室温を25度にして", 
            "『室温を教えて』を翻訳して", "室温を教えて、照明を消して", "室温を教えないで", "室温のセンサーを実装して")) {
            assertFalse(text, isRoomTemperatureRequest(text))
        }
    }

    @Test fun reportsSensorTimeAndMarksOldRecordsWithoutInventingCurrentMeasurements() {
        val fresh = roomTemperatureReply(listOf(NatureRemoRoomTemperature("寝室", 24.7, now.minusSeconds(120))), now, zone)
        assertTrue(fresh.success); assertTrue(fresh.message.contains("室温は24.7℃"))
        assertTrue(fresh.message.contains("2026年11月28日 21時40分")); assertFalse(fresh.message.contains("古い"))
        assertTrue(fresh.message.contains("取得時刻：2026年11月28日 21時42分0秒"))
        assertTrue(fresh.message.contains("センサー記録：2026年11月28日 21時40分0秒"))
        val old = roomTemperatureReply(listOf(NatureRemoRoomTemperature("寝室", 21.0, now.minusSeconds(3600))), now, zone)
        assertTrue(old.message.contains("現在の室温とは異なる可能性"))
        assertFalse(roomTemperatureReply(emptyList(), now, zone).success)
        assertFalse(roomTemperatureReply(listOf(NatureRemoRoomTemperature("寝室", Double.NaN, now)), now, zone).success)
        assertFalse(roomTemperatureReply(listOf(NatureRemoRoomTemperature("寝室", 25.0, now.plusSeconds(600))), now, zone).success)
    }

    @Test fun multipleRoomsAreNamedAndNeverAveraged() {
        val reply = roomTemperatureReply(listOf(NatureRemoRoomTemperature("寝室", 24.7, now), NatureRemoRoomTemperature("居間", 20.0, now)), now, zone)
        assertTrue(reply.message.contains("寝室") && reply.message.contains("居間"))
        assertTrue(reply.message.contains("24.7℃") && reply.message.contains("20.0℃"))
    }

    @Test fun sensorMetadataAndSpeechAreReadOnlyAndHistoricalWorkDoesNotResume() {
        val card = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "取得済み", roomTemperature = true)
        val encoded = inlineRemoteControlSourceSummary(card)
        assertEquals(card, parseInlineRemoteControlCardMetadata(encoded))
        assertNull(parseInlineRemoteControlCardMetadata(encoded.replace("\"emitted\":false", "\"emitted\":true")))
        val text = "室温は24.7℃です。"
        assertEquals("室温は24.7度です。", remoteControlResultSpeech(InlineRemoteControlPhase.WORKING, card, text))
        assertNull(remoteControlResultSpeech(InlineRemoteControlPhase.COMPLETED, card, text))
        val working = card.copy(phase = InlineRemoteControlPhase.WORKING, status = "室温を取得中")
        val row = Message(chatId = 1, message = "取得中", isSendbyMe = false, localSourceSummary = inlineRemoteControlSourceSummary(working))
        val presentation = inlineRemoteControlCardPresentation(row, InlineRemoteControlState())
        assertEquals(InlineRemoteControlPhase.INTERRUPTED, presentation.metadata.phase)
        assertTrue(presentation.metadata.roomTemperature); assertFalse(presentation.canCancel || presentation.showProgress)
        assertFalse(presentation.message.contains("家電の反応"))
    }
}
