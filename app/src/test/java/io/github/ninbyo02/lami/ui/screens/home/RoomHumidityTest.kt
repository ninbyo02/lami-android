package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.infrared.NatureRemoRoomHumidity
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RoomHumidityTest {
    private val now = Instant.parse("2026-11-28T12:42:00Z")
    private val zone = ZoneId.of("Asia/Tokyo")

    @Test fun routesCommonCurrentHumidityRequestsWithoutAChatModel() {
        val policy = RemoteControlConversationPolicy()
        for (text in listOf("湿度を教えて", "今の湿度は何パーセントですか", "部屋の湿度は何％？", "現在の室内の湿度を教えてください", 
            "Nature Remoから湿度を教えて", "ネイチャーリモの湿度はどのくらい", "湿度", "ラミィ、湿度を教えて")) {
            assertTrue(text, isRoomHumidityRequest(text)); assertFalse(isRoomTemperatureRequest(text))
            assertTrue(policy.canRouteWithoutChatModel(text, emptyList()))
            assertEquals(RemoteControlConversationRoute.RoomHumidity, policy.route(text, emptyList(), nowMs = 1))
            assertEquals(RemoteControlConversationRoute.Chat, policy.route(text, emptyList(), hasAttachments = true, nowMs = 1))
        }
    }

    @Test fun doesNotReadHumidityForSetpointRequestsDefinitionsQuotationsOrMixedCommands() {
        for (text in listOf("湿度を50％にして", "湿度とは何ですか", "外の湿度を教えて", "『湿度を教えて』を英訳して", 
            "湿度を教えないで", "湿度を教えて照明を消して", "今の室温は何度ですか")) assertFalse(text, isRoomHumidityRequest(text))
    }

    @Test fun keepsHumidityAndRetrievalTimesSeparateAndFormatsPercentHonestly() {
        val reply = roomHumidityReply(listOf(NatureRemoRoomHumidity("寝室", 54.0, now.minusSeconds(420))), now, zone)
        assertTrue(reply.success); assertTrue(reply.message.contains("湿度は54％"))
        assertTrue(reply.message.contains("取得時刻：2026年11月28日 21時42分0秒"))
        assertTrue(reply.message.contains("センサー記録：2026年11月28日 21時35分0秒"))
        assertTrue(roomHumidityReply(listOf(NatureRemoRoomHumidity("寝室", 54.5, now)), now, zone).message.contains("54.5％"))
        assertTrue(roomHumidityReply(listOf(NatureRemoRoomHumidity("寝室", 54.0, now.minusSeconds(3600))), now, zone).message.contains("現在の湿度とは異なる可能性"))
    }

    @Test fun rejectsMissingOrInvalidHumidityInsteadOfInventingValues() {
        assertFalse(roomHumidityReply(emptyList(), now, zone).success)
        for (value in listOf(-1.0, 101.0, Double.NaN, Double.POSITIVE_INFINITY))
            assertFalse(roomHumidityReply(listOf(NatureRemoRoomHumidity("寝室", value, now)), now, zone).success)
        for (value in listOf(0.0, 100.0)) assertTrue(roomHumidityReply(listOf(NatureRemoRoomHumidity("寝室", value, now)), now, zone).success)
        assertFalse(roomHumidityReply(listOf(NatureRemoRoomHumidity("寝室", 54.0, now.plusSeconds(600))), now, zone).success)
    }

    @Test fun humidityMetadataCannotClaimAnActuatorSendAndHistoricalReadsNeverResume() {
        val card = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "取得済み", roomHumidity = true)
        val encoded = inlineRemoteControlSourceSummary(card)
        assertEquals(card, parseInlineRemoteControlCardMetadata(encoded)); assertEquals("湿度", card.roomSensorLabel)
        assertNull(parseInlineRemoteControlCardMetadata(encoded.replace("\"emitted\":false", "\"emitted\":true")))
        assertNull(parseInlineRemoteControlCardMetadata(encoded.replace("\"roomHumidity\":true", "\"roomHumidity\":true,\"roomTemperature\":true")))
        assertNotNull(remoteControlResultSpeech(InlineRemoteControlPhase.WORKING, card, "湿度は54％です。"))
        assertNull(remoteControlResultSpeech(InlineRemoteControlPhase.COMPLETED, card, "湿度は54％です。"))
        val row = Message(chatId = 1, message = "取得中", isSendbyMe = false,
            localSourceSummary = inlineRemoteControlSourceSummary(card.copy(phase = InlineRemoteControlPhase.WORKING)))
        val shown = inlineRemoteControlCardPresentation(row, InlineRemoteControlState())
        assertEquals(InlineRemoteControlPhase.INTERRUPTED, shown.metadata.phase)
        assertTrue(shown.message.contains("湿度")); assertFalse(shown.message.contains("家電の反応"))
        assertFalse(shown.canCancel || shown.showProgress)
    }
}
