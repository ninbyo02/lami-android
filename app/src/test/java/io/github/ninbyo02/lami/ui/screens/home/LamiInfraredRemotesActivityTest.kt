package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.InfraredTransmitRouter
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettings
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.PhoneIrCapabilities
import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.RemoteSpeechResult
import io.github.ninbyo02.lami.infrared.RemoteVoiceInput
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.ToshibaAcState
import io.github.ninbyo02.lami.infrared.appendSonyTvActions
import io.github.ninbyo02.lami.infrared.identifyToshibaAcState
import io.github.ninbyo02.lami.infrared.panasonicLightingSignal
import io.github.ninbyo02.lami.infrared.sonyTvSignal
import io.github.ninbyo02.remotest.RemoSignal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LamiInfraredRemotesActivityTest {
    private val light = IrRemoteDevice("light", "リビング照明", "照明",
        listOf(PanasonicLightingOperation.OFF, PanasonicLightingOperation.BRIGHTER, PanasonicLightingOperation.DIMMER).map { operation ->
            IrRemoteAction(operation.name, operation.label, panasonicLightingSignal(operation, 1, 38),
                IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        },
        RemoteModel.PANASONIC_HK9488.id)
    private val tv = IrRemoteDevice("tv", "リビングテレビ", "テレビ",
        appendSonyTvActions(emptyList(), listOf(
            SonyTvOperation.POWER, SonyTvOperation.GUIDE, SonyTvOperation.YOUTUBE, SonyTvOperation.U_NEXT,
        )).actions,
        RemoteModel.SONY_RMF_TX400J.id)
    private val ac = IrRemoteDevice("ac", "寝室エアコン", "エアコン", remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)

    @Test fun commonTopBarUsesTheSelectedRemoteAndSendsOneOperation() {
        for ((device, phrase) in listOf(light to "消して", ac to "冷房26.5度にして", tv to "YouTubeを開いて")) {
            withRemote(device) { activity, input, sent ->
                val root = activity.window.decorView
                val voice = activity.voiceButton()
                assertSame(voice, root.findViewWithTag<View>("remote-ui-top-bar").findViewWithTag<View>("remote-lami-voice"))
                assertEquals("LAMIに話す", voice.text.toString())
                if (device == light) {
                    val matches = ArrayList<View>()
                    root.findViewsWithText(matches, "音声で操作", View.FIND_VIEWS_WITH_TEXT)
                    assertTrue(matches.isEmpty())
                }
                if (device == tv) assertEquals("テレビに話す",
                    root.findViewWithTag<Button>("remote-voice-input").contentDescription.toString())
                assertTrue(voice.performClick())
                val result = checkNotNull(input.result)
                result(RemoteSpeechResult.Transcript(phrase))
                result(RemoteSpeechResult.Transcript(phrase))
                activity.drainOperations()
                val signal = sent.single()
                when (device) {
                    light -> assertEquals(panasonicLightingSignal(PanasonicLightingOperation.OFF, 1, 38), signal)
                    tv -> assertEquals(sonyTvSignal(SonyTvOperation.YOUTUBE), signal)
                    ac -> assertEquals(ToshibaAcState(power = true, temperatureC = 26.5), identifyToshibaAcState(signal))
                }
                assertEquals("LAMIに話す", voice.text.toString())
                assertNull(shadowOf(activity).nextStartedActivity)
            }
        }
    }

    @Test fun aChangedSelectionCancelsCaptureAndDiscardsItsLateResult() {
        withRemote(light) { activity, input, sent ->
            assertTrue(activity.voiceButton().performClick())
            val result = checkNotNull(input.result)
            activity.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
                .edit().putString("selected_device_id", tv.id).commit()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(input.closed)
            result(RemoteSpeechResult.Transcript("YouTubeを開いて"))
            activity.drainOperations()
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun tvRecognitionUsesRegisteredAppHintsAndDisplaysTheUtteranceItSent() {
        withRemote(tv) { activity, input, sent ->
            assertTrue(activity.voiceButton().performClick())
            assertTrue(input.hints.containsAll(listOf("U-NEXT", "ユーネクスト")))
            val utterance = "U NEXTを開いて"
            checkNotNull(input.result)(RemoteSpeechResult.Transcript(utterance))
            activity.drainOperations()
            assertEquals(sonyTvSignal(SonyTvOperation.U_NEXT), sent.single())
            assertTrue(activity.window.decorView.findViewWithTag<TextView>("remote-ui-status")
                .text.toString().contains("聞き取り「$utterance」"))
        }
    }

    @Test fun conversationalRequestsUseTheNormalOperationForAllThreeRemotes() {
        for ((device, phrase) in listOf(tv to "えっと、テレビでユーネクストが見たい",
            light to "照明を少し落としてくれる？", ac to "冷房26.5度くらいで運転して")) {
            withRemote(device) { activity, input, sent ->
                assertTrue(activity.voiceButton().performClick())
                checkNotNull(input.result)(RemoteSpeechResult.Transcript(phrase))
                activity.drainOperations()
                assertEquals(phrase, 1, sent.size)
                val signal = sent.single()
                when (device) {
                    tv -> assertEquals(sonyTvSignal(SonyTvOperation.U_NEXT), signal)
                    light -> assertEquals(panasonicLightingSignal(PanasonicLightingOperation.DIMMER, 1, 38), signal)
                    ac -> assertEquals(ToshibaAcState(power = true, temperatureC = 26.5), identifyToshibaAcState(signal))
                }
            }
        }
    }

    @Test fun inferredAppAndRoomSettingsRequireConfirmationBeforeSending() {
        for ((device, phrase, notice) in listOf(Triple(tv, "ユネクストを開いて", "U-NEXT」を開きますか"),
            Triple(light, "部屋が暗い", "照明を1段階明るくしますか"), Triple(ac, "部屋が暑い", "冷房に切り替えますか"))) {
            withRemote(device) { activity, input, sent ->
                assertTrue(activity.voiceButton().performClick())
                checkNotNull(input.result)(RemoteSpeechResult.Transcript(phrase))
                activity.drainOperations()
                assertTrue(sent.isEmpty())
                val confirmation = checkNotNull(ShadowAlertDialog.getLatestAlertDialog()) { "No confirmation for $phrase" }
                assertTrue(confirmation.isShowing)
                val message = shadowOf(confirmation).message.toString()
                assertTrue(message.contains("聞き取り「$phrase」"))
                assertTrue(message.contains(notice))
                confirmation.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
                activity.drainOperations()
                val signal = sent.single()
                when (device) {
                    tv -> assertEquals(sonyTvSignal(SonyTvOperation.U_NEXT), signal)
                    light -> assertEquals(panasonicLightingSignal(PanasonicLightingOperation.BRIGHTER, 1, 38), signal)
                    ac -> assertEquals(ToshibaAcState(power = true), identifyToshibaAcState(signal))
                }
            }
        }
    }

    @Test fun incompleteOrExcludedRequestsMakeNoSuggestionAndCancelDiscardsAnInference() {
        withRemote(tv) { activity, input, sent ->
            for (phrase in listOf("寝室エアコンを少し涼しくして", "ユーネクスト以外を開いて", "ユネクストを開かないで",
                "明日ユネクストが見たい", "ユーネクストとYouTubeが見たい", "ユーネクストを開いてから消して", "映画が見たい")) {
                assertTrue(activity.voiceButton().performClick())
                checkNotNull(input.result)(RemoteSpeechResult.Transcript(phrase))
                activity.drainOperations()
                assertTrue(sent.isEmpty())
                assertEquals("LAMIに話す", activity.voiceButton().text.toString())
            }
            assertTrue(activity.voiceButton().performClick())
            checkNotNull(input.result)(RemoteSpeechResult.Transcript("ユネクストが見たい"))
            activity.drainOperations()
            val confirmation = ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(confirmation.isShowing)
            confirmation.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            activity.drainOperations()
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun anotherDeviceAndAnUnregisteredAppAreRejectedAndTvPowerWaitsForConfirmation() {
        withRemote(tv) { activity, input, sent ->
            for (phrase in listOf("リビング照明を消して", "Netflixを開いて", "テレビを消して")) {
                assertTrue(activity.voiceButton().performClick())
                checkNotNull(input.result)(RemoteSpeechResult.Transcript(phrase))
                activity.drainOperations()
                assertTrue(sent.isEmpty())
                if (phrase == "Netflixを開いて") {
                    assertTrue(activity.window.decorView.findViewWithTag<TextView>("remote-ui-status")
                        .text.toString().contains("聞き取り「$phrase」"))
                }
            }
            val confirmation = ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(confirmation.isShowing)
            confirmation.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            activity.drainOperations()
            assertEquals(sonyTvSignal(SonyTvOperation.POWER), sent.single())
        }
    }

    private fun withRemote(
        selected: IrRemoteDevice,
        block: (LamiInfraredRemotesActivity, TestVoiceInput, List<RemoSignal>) -> Unit,
    ) {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val preferences = app.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val remotes = InfraredRemoteStore(preferences)
        remotes.save(listOf(light, tv, ac), expected = remotes.load())
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val input = TestVoiceInput()
        val intent = LamiInfraredRemotesActivity.operationIntent(app, deviceId = selected.id)
        Robolectric.buildActivity(LamiInfraredRemotesActivity::class.java, intent).use { controller ->
            val activity = controller.get()
            LamiInfraredRemotesActivity::class.java.getDeclaredField("remoteVoiceInput")
                .apply { isAccessible = true }.set(activity, input)
            InfraredRemotesActivity::class.java.getDeclaredField("transmitRouter\$delegate")
                .apply { isAccessible = true }.set(activity, lazyOf(InfraredTransmitRouter(
                    loadSettings = { InfraredTransmitSettings() },
                    phoneCapabilities = { PhoneIrCapabilities(true, listOf(38_000..40_000)) },
                    phoneTransmit = { sent.add(it) },
                )))
            controller.setup().windowFocusChanged(true)
            shadowOf(Looper.getMainLooper()).idle()
            block(activity, input, sent)
        }
    }

    private fun LamiInfraredRemotesActivity.voiceButton(): Button = window.decorView.findViewWithTag("remote-lami-voice")

    private fun LamiInfraredRemotesActivity.drainOperations() {
        val worker = InfraredRemotesActivity::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(this) as ExecutorService
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        repeat(2) {
            worker.submit {}.get(5, TimeUnit.SECONDS)
            main.idle()
        }
    }

    private class TestVoiceInput : RemoteVoiceInput {
        var result: ((RemoteSpeechResult) -> Unit)? = null
        var hints = emptyList<String>()
        var closed = false
        override fun listen(hints: List<String>, onStatus: (String) -> Unit, onResult: (RemoteSpeechResult) -> Unit): AutoCloseable {
            this.hints = hints
            result = onResult
            closed = false
            return AutoCloseable { closed = true }
        }

        override fun resolve(text: String, target: RemoteControlDeviceInfo, devices: List<RemoteControlDeviceInfo>) =
            resolveLamiRemoteVoice(text, target, devices)
    }
}
