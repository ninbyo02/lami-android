package io.github.ninbyo02.lami.ui.screens.home

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import com.google.common.collect.ImmutableList
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.skills.calendar.CalendarSpeechContent
import io.github.ninbyo02.lami.skills.calendar.isCalendarSpeechFollowUp
import io.github.ninbyo02.lami.skills.calendar.requestsCalendarSpeechDetails
import io.github.ninbyo02.lami.tts.LamiPcmOutputRouteTest
import io.github.ninbyo02.lami.tts.RoutedSpeechOutput
import io.github.ninbyo02.lami.tts.calendarHeadsetKey
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.AudioDeviceInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [LamiPcmOutputRouteTest.Device::class])
class CalendarSpeechInteractionTest {
    private val content = CalendarSpeechContent("9時から予定が1件あるよ。", "9時から診察（医院名）。", "9時から診察（医院名）。場所は医院名。担当医師は医師名。")
    private val result = CalendarSpeechResult(1, 2, null, content)
    private val context get() = RuntimeEnvironment.getApplication()
    private val audio get() = context.getSystemService(AudioManager::class.java)

    @Test fun publicOrUnknownOutputUsesOnlyPermittedFields() {
        val interaction = CalendarSpeechInteraction()
        val speaker = route(device(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertEquals(content.basic, interaction.automatic(result, speaker, false, null).text)
        val titles = interaction.automatic(result, speaker, true, null)
        assertEquals(content.titles, titles.text)
        assertNotNull(titles.authorization)
        val unknown = interaction.automatic(result, null, true, "any headset")
        assertEquals(content.basic, unknown.text)
        assertNull(unknown.authorization)
        assertFalse(titles.authorization!!.isCurrent())
    }

    @Test fun onlyAnExplicitlyDesignatedPersonalOutputAutomaticallyGetsDetails() {
        val interaction = CalendarSpeechInteraction()
        val headset = route(device(3, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "12:34:56:78:90:AB"))
        assertEquals(content.basic, interaction.automatic(result, headset, false, null).text)
        assertEquals(content.basic, interaction.automatic(result, headset, false, "bluetooth:other").text)
        val full = interaction.automatic(result, headset, false, headset.headsetKey)
        assertEquals(content.details, full.text)
        assertNotNull(full.authorization)
        assertNull(calendarHeadsetKey(AudioDeviceInfo.TYPE_BLE_SPEAKER, "12:34", "Speaker"))
        assertNull(calendarHeadsetKey(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "", "Unknown"))
        assertNull(calendarHeadsetKey(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "00:00:00:00:00:00", "Unknown"))
        assertNull(calendarHeadsetKey(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "02:00:00:00:00:00", "Unknown"))
    }

    @Test fun ambiguousOutputsAndReconnectedAnalogHeadphonesRequireFreshPermission() {
        val wired = device(3, AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        val speaker = device(4, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val key = checkNotNull(route(wired).headsetKey)
        shadowOf(audio).setAudioDevicesForAttributes(RoutedSpeechOutput.attributes(AudioAttributes.USAGE_MEDIA), ImmutableList.of(wired, speaker))
        assertNull(RoutedSpeechOutput.current(context, AudioAttributes.USAGE_MEDIA))
        shadowOf(audio).removeOutputDevice(wired, true)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotEquals(key, route(wired).headsetKey)
    }

    @Test fun detailConfirmationIsSingleUseAndRequiresTheSameOutput() {
        val interaction = CalendarSpeechInteraction()
        val speaker = route(device(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        val prompt = interaction.requestDetails(result, speaker, null)
        assertFalse(prompt.text.contains("医師名"))
        assertNull(prompt.authorization)
        val confirmation = checkNotNull(interaction.confirmation)

        val approved = checkNotNull(interaction.approve(confirmation, speaker))
        assertEquals(content.details, approved.text)
        assertNotNull(approved.authorization)
        assertNull(interaction.approve(confirmation, speaker))
        interaction.clear()
        assertFalse(approved.authorization!!.isCurrent())

        interaction.requestDetails(result, speaker, null)
        val different = route(device(4, AudioDeviceInfo.TYPE_WIRED_HEADSET))
        val denied = checkNotNull(interaction.approve(checkNotNull(interaction.confirmation), different))
        assertNull(denied.authorization)
        assertFalse(denied.text.contains("医師名"))
    }

    @Test fun olderResultsAndOtherLiveSessionsCannotInheritAConfirmation() {
        val interaction = CalendarSpeechInteraction()
        val speaker = route(device(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        interaction.requestDetails(result.copy(liveSessionId = 5L), speaker, null)
        val previous = checkNotNull(interaction.confirmation)
        assertFalse(interaction.acceptsCommand("はい", 6L))
        assertFalse(interaction.acceptsCommand("はい", null))
        interaction.requestDetails(result.copy(liveSessionId = 6L), speaker, null)
        assertNull(interaction.approve(previous, speaker))
        assertTrue(interaction.acceptsCommand("はい", 6L))
        val cancelled = checkNotNull(interaction.handleCommand("いいえ", 6L, speaker, null))
        assertNull(cancelled.authorization)
        assertNull(interaction.confirmation)
        assertFalse(interaction.acceptsCommand("はい", 6L))
    }

    @Test fun historyAndDetailCommandsRequireAnExplicitCalendarAction() {
        val stored = Message(chatId = 1, message = content.details, isSendbyMe = false, localSourceSummary = content.toCalendarSpeechMetadata())
        assertEquals(content, stored.calendarSpeechContent())
        assertNull(stored.copy(localSourceSummary = null).calendarSpeechContent())
        val ordinary = Message(chatId = 1, message = "通常の回答", isSendbyMe = false)
        val modelHistory = listOf(ordinary, stored).modelChatHistory()
        assertEquals(ordinary, modelHistory.first())
        assertEquals(content.basic, modelHistory.last().message)
        assertNull(modelHistory.last().localSourceSummary)
        val legacy = stored.copy(message = "端末のGoogleカレンダーに予定を保存しました。\n診察（医院名）\n場所: 医院名\n保存先: 私用（private@example.invalid）", localSourceSummary = null)
        assertFalse(checkNotNull(legacy.calendarSpeechContent()).details.contains("private@example.invalid"))
        assertTrue(isCalendarSpeechFollowUp("場所とメモも読み上げて"))
        assertTrue(requestsCalendarSpeechDetails("明日の予定を場所とメモまで読み上げて"))
        assertFalse(requestsCalendarSpeechDetails("明日の予定を教えて"))
        assertFalse(requestsCalendarSpeechDetails("明日の予定のメモは読み上げないで"))
    }

    private fun route(device: AudioDeviceInfo): RoutedSpeechOutput {
        shadowOf(audio).setOutputDevices(listOf(device))
        shadowOf(audio).setAudioDevicesForAttributes(RoutedSpeechOutput.attributes(AudioAttributes.USAGE_MEDIA), ImmutableList.of(device))
        return checkNotNull(RoutedSpeechOutput.current(context, AudioAttributes.USAGE_MEDIA))
    }

    private fun device(id: Int, type: Int, address: String = ""): AudioDeviceInfo =
        AudioDeviceInfoBuilder.newBuilder().setType(type).build().also {
            Shadow.extract<LamiPcmOutputRouteTest.Device>(it).apply {
                deviceId = id
                deviceType = type
                label = "Test device"
                deviceAddress = address
            }
        }
}
