package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import org.junit.Assert.*
import org.junit.Test

class DeviceMotionContextTest {
    private fun record(id: Int = 1, chat: Int = 7, at: Long = 1_000, text: String = "左右 3.0°\n測定日時：2026/12/06 10:00:00 +09:00") =
        Message(messageID = id, chatId = chat, message = text, isSendbyMe = false, modelName = DEVICE_MOTION_MODEL_NAME, createdAtEpochMs = at)

    @Test fun followupReceivesOnlyDatedRecentNativeResultFromThisChat() {
        val prompt = "その結果ならスマホスタンドをどう調整する？"
        val actual = promptWithDeviceMotionContext(prompt, listOf(record(), record(id = 2, chat = 8, text = "別の会話")), 7, 2_000)
        assertTrue(actual.contains("左右 3.0°"))
        assertTrue(actual.contains("現在値ではありません"))
        assertFalse(actual.contains("別の会話"))
        assertEquals(prompt, promptWithDeviceMotionContext(prompt, listOf(record(at = -700_000)), 7, 2_000))
        assertEquals("今日の献立", promptWithDeviceMotionContext("今日の献立", listOf(record()), 7, 2_000))
    }

    @Test fun newestStoppedOrUnfinishedMeasurementDoesNotResurrectAnOlderSuccess() {
        val history = listOf(record(), record(id = 2, text = "測定を停止しました。\n測定日時：2026/12/06 10:00:01 +09:00"))
        val actual = promptWithDeviceMotionContext("その結果は？", history, 7, 2_000)
        assertTrue(actual.contains("停止しました"))
        assertFalse(actual.contains("左右 3.0°"))
        assertEquals("その結果は？", promptWithDeviceMotionContext("その結果は？", history + record(id = 3, text = "測定しています"), 7, 2_000))
    }
}
