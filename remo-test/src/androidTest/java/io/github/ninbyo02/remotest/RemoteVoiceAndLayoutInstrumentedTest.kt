package io.github.ninbyo02.remotest

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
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
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.RemoteSpeechResult
import io.github.ninbyo02.lami.infrared.SONY_TV_OPERATIONS
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.panasonicLightingSignal
import io.github.ninbyo02.lami.infrared.phonePlaybackSignal
import io.github.ninbyo02.lami.infrared.sonyTvSignal
import io.github.ninbyo02.lami.infrared.atv.AtvConnection
import io.github.ninbyo02.lami.infrared.atv.AtvConnectionStore
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** No real recognizer, TV network write, or optical output is used in these UI checks. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class RemoteVoiceAndLayoutInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun assigningHandsetModelPersistsPhysicalLayoutAndPreservesSignals() = withFixture { fixture ->
        val learning = fixture.open(learning = true)
        onMain { button(learning, "選択した機器の名前・種類を変更").performClick() }
        instrumentation.waitForIdleSync()
        onMain {
            val model = popupViews(learning).filterIsInstance<Spinner>()
                .single { it.contentDescription?.toString() == "リモコンの型番" }
            model.setSelection((0 until model.count).single { model.getItemAtPosition(it).toString() == "SONY RMF-TX400J" })
        }
        instrumentation.waitForIdleSync()
        onMain { popupButton(learning, "保存").performClick() }
        waitUntil("リモコンの型番が保存されませんでした。") {
            fixture.currentTv().remoteModelId == RemoteModel.SONY_RMF_TX400J.id
        }
        fixture.expectedTv = fixture.television.copy(remoteModelId = RemoteModel.SONY_RMF_TX400J.id)
        assertEquals("型番の保存で信号や操作名が変わりました。", fixture.expectedTv, fixture.currentTv())
        fixture.finish()

        val operation = fixture.open()
        waitForMeasuredButtons(operation)
        onMain {
            val controls = sendButtons(operation)
            assertEquals(56, controls.size)
            assertEquals(56, controls.map { it.contentDescription.toString() }.toSet().size)
            assertEquals(1, voiceButtons(operation).size)
            assertTrue(views(operation.window.decorView).any {
                it.contentDescription?.toString() == "SONY RMF-TX400Jのリモコン配置"
            })
            val minimum = operation.resources.displayMetrics.density * 48 - 1
            (controls + voiceButtons(operation)).forEach {
                assertTrue("押す領域が48dpより狭いです：${it.contentDescription} ${it.width}x${it.height}",
                    it.width >= minimum && it.height >= minimum)
            }
            assertPhysicalOrder(operation, fixture)
        }
        screenshot(operation, fixture.key(operation, SonyTvOperation.INPUT), "remote-layout-sony-top.png")
        screenshot(operation, fixture.key(operation, SonyTvOperation.GUIDE), "remote-layout-sony-middle.png")
        screenshot(operation, fixture.key(operation, SonyTvOperation.AUDIO), "remote-layout-sony-bottom.png")

        selectDevice(operation, fixture.lighting)
        onMain {
            assertEquals(fixture.lighting.actions.size, sendButtons(operation).size)
            assertTrue(sendButtons(operation).all {
                it.contentDescription.toString().startsWith(fixture.lighting.name + "の")
            })
            assertFalse(views(operation.window.decorView).any {
                it.contentDescription?.toString() == "SONY RMF-TX400Jのリモコン配置"
            })
        }
        selectDevice(operation, fixture.expectedTv)
        fixture.finish()
        val reopened = fixture.open()
        waitForMeasuredButtons(reopened)
        onMain {
            assertEquals(56, sendButtons(reopened).size)
            assertEquals(1, voiceButtons(reopened).size)
        }
        fixture.assertDataPreserved()
        assertTrue("レイアウト確認中に送信が試みられました。", fixture.sent.isEmpty())
    }

    @Test
    fun tvMicrophoneStaysOnTheRemoteForModelAndGenericLayouts() = withFixture { fixture ->
        fixture.expectedTv = fixture.television.copy(remoteModelId = RemoteModel.SONY_RMF_TX400J.id)
        fixture.replaceTv(fixture.expectedTv)
        var activity = fixture.open()
        val launches = CopyOnWriteArrayList<Intent>()
        // Intercept every external Activity start, including a regressed recognizer/chooser path.
        // This check never opens the real TV voice Activity or a microphone.
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                launches.add(Intent(intent))
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            val modeled = FakeInlineTvTransport(holdConnect = true)
            fixture.inline.nextTransports.add(modeled)
            onMain { voiceButtons(activity).single().performClick() }
            assertTrue(modeled.connectEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            assertEquals(0, launches.size)
            assertEquals("取り消す", onMain { voiceButtons(activity).single().text.toString() })
            assertNoVoiceModeChoices(activity)
            assertTrue(fixture.sent.isEmpty())
            onMain { voiceButtons(activity).single().performClick() }
            waitUntil("型番リモコンの音声取消が終わりません。") {
                modeled.closed.get() && onMain { voiceButtons(activity).single().text.toString() != "取り消す" }
            }

            // A TV without a registered model has the same direct native-voice entry.
            instrumentation.removeMonitor(monitor)
            fixture.expectedTv = fixture.expectedTv.copy(remoteModelId = null)
            fixture.replaceTv(fixture.expectedTv)
            fixture.finish()
            activity = fixture.open()
            instrumentation.addMonitor(monitor)
            val generic = FakeInlineTvTransport(holdConnect = true)
            fixture.inline.nextTransports.add(generic)
            onMain {
                assertEquals("TVの音声入力", voiceButtons(activity).single().text.toString())
                voiceButtons(activity).single().performClick()
            }
            assertTrue(generic.connectEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            assertEquals(0, launches.size)
            assertEquals("取り消す", onMain { voiceButtons(activity).single().text.toString() })
            assertNoVoiceModeChoices(activity)
            onMain { voiceButtons(activity).single().performClick() }
            waitUntil("一覧リモコンの音声取消が終わりません。") {
                generic.closed.get() && onMain { voiceButtons(activity).single().text.toString() != "取り消す" }
            }

            assertTrue(fixture.sent.isEmpty())
            fixture.assertDataPreserved()
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test
    fun applianceCommandOffersTypedInputWhenOnDeviceSpeechIsUnavailable() = withFixture { fixture ->
        val activity = fixture.open()
        selectDevice(activity, fixture.lighting)
        withoutExternalActivity {
            onMain {
                // Exercise the real availability check where the emulator has no on-device service.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(activity)) {
                    setCommandSpeech(activity, "commandSpeechAvailable", { false })
                }
                voiceButtons(activity).single().performClick()
            }
            assertTypedVoiceFallback(activity, "端末内の日本語音声認識を利用できません。")
            assertTrue(fixture.sent.isEmpty())
            onMain {
                popupViews(activity).filterIsInstance<EditText>().single().setText("全灯にして")
                popupButton(activity, "操作する").performClick()
            }
            waitUntil("文字で指定した照明操作が送信されませんでした。") { fixture.sent.size == 1 }
            assertEquals(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38), fixture.sent.single())
            fixture.assertDataPreserved()
        }
    }

    @Test
    fun applianceCommandClosesOnDeviceCaptureAndDiscardsDuplicateOrCancelledResults() = withFixture { fixture ->
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName, Manifest.permission.RECORD_AUDIO,
        )
        val activity = fixture.open()
        selectDevice(activity, fixture.lighting)
        var result: ((RemoteSpeechResult) -> Unit)? = null
        var closed = 0
        val listen: ((String) -> Unit, (RemoteSpeechResult) -> Unit) -> AutoCloseable = { _, onResult ->
            result = onResult
            AutoCloseable { closed++ }
        }
        withoutExternalActivity {
            onMain {
                setCommandSpeech(activity, "commandSpeechAvailable", { true })
                setCommandSpeech(activity, "commandSpeechListen", listen)
                voiceButtons(activity).single().performClick()
                assertEquals("取り消す", voiceButtons(activity).single().text.toString())
                voiceButtons(activity).single().performClick()
                checkNotNull(result)(RemoteSpeechResult.Transcript("全灯にして"))
            }
            instrumentation.waitForIdleSync()
            assertEquals(1, closed)
            assertTrue(fixture.sent.isEmpty())

            onMain {
                voiceButtons(activity).single().performClick()
                val callback = checkNotNull(result)
                callback(RemoteSpeechResult.Transcript("全灯にして"))
                callback(RemoteSpeechResult.Transcript("全灯にして"))
            }
            waitUntil("音声で指定した照明操作が送信されませんでした。") { fixture.sent.size == 1 }
            waitUntil("音声操作が完了しませんでした。") { onMain { voiceButtons(activity).single().isEnabled } }
            assertEquals(2, closed)
            assertEquals(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38), fixture.sent.single())

            onMain {
                voiceButtons(activity).single().performClick()
                checkNotNull(result)(RemoteSpeechResult.Failed("声を聞き取れませんでした。"))
            }
            assertTypedVoiceFallback(activity, "声を聞き取れませんでした。")
            assertEquals(3, closed)
            assertEquals(1, fixture.sent.size)
            onMain { popupButton(activity, "閉じる").performClick() }
            fixture.assertDataPreserved()
        }
    }

    @Test
    fun inlineTvVoiceEntryRejectsBusyStorageAndStaleSelectionBeforeCaptureOrNavigation() = withFixture { fixture ->
        val activity = fixture.open()
        val launches = CopyOnWriteArrayList<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                launches.add(Intent(intent))
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        val preferences = instrumentation.targetContext.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        instrumentation.addMonitor(monitor)
        try {
            onMain {
                val busy = InfraredRemotesActivity::class.java.getDeclaredField("busy").apply { isAccessible = true }
                busy.setBoolean(activity, true)
                voiceButtons(activity).single().performClick()
                busy.setBoolean(activity, false)
                val storage = InfraredRemotesActivity::class.java.getDeclaredField("storageAvailable").apply { isAccessible = true }
                storage.setBoolean(activity, false)
                voiceButtons(activity).single().performClick()
                storage.setBoolean(activity, true)
                // The saved choice may change before this Activity has rendered the new choice.
                check(preferences.edit().putString(SELECTION_KEY, fixture.lighting.id).commit())
                voiceButtons(activity).single().performClick()
                check(preferences.edit().putString(SELECTION_KEY, fixture.television.id).commit())
            }
            instrumentation.waitForIdleSync()
            assertTrue("開始できない状態から別Activityを起動しました。", launches.isEmpty())
            assertEquals("開始できない状態からTV接続を始めました。", 0, fixture.inline.transportRequests.get())
            assertTrue(fixture.inline.sources.isEmpty())
            assertTrue(fixture.sent.isEmpty())
            fixture.assertDataPreserved()
        } finally {
            onMain {
                InfraredRemotesActivity::class.java.getDeclaredField("busy").apply { isAccessible = true }.setBoolean(activity, false)
                InfraredRemotesActivity::class.java.getDeclaredField("storageAvailable").apply { isAccessible = true }.setBoolean(activity, true)
                check(preferences.edit().putString(SELECTION_KEY, fixture.television.id).commit())
            }
            instrumentation.removeMonitor(monitor)
        }
    }

    /** The retained command parser is independent of the TV microphone's native-voice entry. */
    @Test
    fun independentVoiceDispatchIsSingleUseAndRejectsStaleOrAmbiguousRequests() = withFixture { fixture ->
        fixture.expectedTv = fixture.television.copy(remoteModelId = RemoteModel.SONY_RMF_TX400J.id)
        fixture.replaceTv(fixture.expectedTv)
        var activity = fixture.open()
        voice(activity, "音量を下げて", fixture.television.id)
        waitUntil("音声の音量ダウンが1回送信されませんでした。") { fixture.sent.size == 1 }
        SystemClock.sleep(250)
        assertEquals("声の短押しが長押し反復になりました。", 1, fixture.sent.size)
        assertEquals(sonyTvSignal(SonyTvOperation.VOLUME_DOWN), fixture.sent.single())

        listOf("音量を3回下げて", "電源を入れてから音量を下げて", "照明をつけて", "ずっとチャンネル上げて").forEach {
            voice(activity, it, fixture.television.id)
        }
        voice(activity, "音量を下げて", fixture.lighting.id)
        voice(activity, "音量を下げて", "missing-${UUID.randomUUID()}")
        SystemClock.sleep(150)
        assertEquals("解釈不能・他機器・古い対象の音声で送信されました。", 1, fixture.sent.size)

        voice(activity, "電源を切って", fixture.television.id)
        assertVoiceConfirmation(activity)
        onMain { popupButton(activity, "キャンセル").performClick() }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(100)
        assertEquals("電源の確認を取り消しても送信されました。", 1, fixture.sent.size)

        voice(activity, "電源を切って", fixture.television.id)
        assertVoiceConfirmation(activity)
        onMain { popupButton(activity, "1回送信").performClick() }
        waitUntil("電源の確認後に1回送信されませんでした。") { fixture.sent.size == 2 }
        SystemClock.sleep(200)
        assertEquals(2, fixture.sent.size)
        assertEquals(phonePlaybackSignal(fixture.power, fixture.capabilities), fixture.sent.last())

        val extra = fixture.expectedTv.actions.single { it.name == SonyTvOperation.VOLUME_UP.displayName }
            .copy(id = UUID.randomUUID().toString(), name = "予備の音量アップ ${UUID.randomUUID()}")
        fixture.expectedTv = fixture.expectedTv.copy(actions = fixture.expectedTv.actions + extra)
        fixture.replaceTv(fixture.expectedTv)
        fixture.finish()
        activity = fixture.open()
        voice(activity, "音量を上げて", fixture.television.id)
        onMain {
            val list = popupViews(activity).filterIsInstance<ListView>().single()
            assertEquals(2, list.count)
            val chosen = (0 until list.count).single { list.getItemAtPosition(it).toString().contains(extra.name) }
            assertEquals("曖昧な候補を選ぶ前に送信されました。", 2, fixture.sent.size)
            list.performItemClick(list.getChildAt(chosen), chosen, list.adapter.getItemId(chosen))
        }
        waitUntil("選択した候補が1回送信されませんでした。") { fixture.sent.size == 3 }
        SystemClock.sleep(200)
        assertEquals(3, fixture.sent.size)
        assertEquals(sonyTvSignal(SonyTvOperation.VOLUME_UP), fixture.sent.last())

        voice(activity, "電源を入れて", fixture.television.id)
        assertVoiceConfirmation(activity)
        selectDevice(activity, fixture.lighting)
        onMain { popupViews(activity).filterIsInstance<Button>().firstOrNull {
            it.isShown && it.text.toString() == "1回送信"
        }?.performClick() }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(200)
        assertEquals("確認中に対象機器が変わっても古い操作が送信されました。", 3, fixture.sent.size)
        fixture.assertDataPreserved()
    }

    private fun setCommandSpeech(activity: Activity, field: String, value: Any) {
        InfraredRemotesActivity::class.java.getDeclaredField(field).apply { isAccessible = true }.set(activity, value)
    }

    private fun assertTypedVoiceFallback(activity: Activity, message: String) {
        waitUntil("文字入力が表示されませんでした。") {
            onMain { popupViews(activity).filterIsInstance<TextView>().any { it.isShown && it.text.toString() == message } }
        }
        assertTrue(onMain { popupButton(activity, "操作する").isEnabled })
    }

    private fun withoutExternalActivity(block: () -> Unit) {
        val launches = CopyOnWriteArrayList<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                launches.add(Intent(intent))
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            block()
            instrumentation.waitForIdleSync()
            assertTrue("別のActivityが起動されました。", launches.isEmpty())
        } finally { instrumentation.removeMonitor(monitor) }
    }

    private fun assertNoVoiceModeChoices(activity: Activity) = onMain {
        val choices = setOf("家電を声で操作", "TVの音声入力と連携", "TVの検索欄に文字入力")
        assertFalse(popupViews(activity).filterIsInstance<TextView>().any { it.isShown && it.text.toString() in choices })
        assertFalse(popupViews(activity).filterIsInstance<ListView>().any { it.isShown })
    }

    private fun assertPhysicalOrder(activity: Activity, fixture: Fixture) {
        fun key(op: SonyTvOperation) = fixture.key(activity, op)
        fun sameRow(vararg operations: SonyTvOperation) {
            val boxes = operations.map { bounds(key(it)) }
            assertTrue("横並びのボタンが上下にずれています：${operations.toList()}", boxes.map { it.top }.maxOrNull()!! - boxes.map { it.top }.minOrNull()!! <= 2)
            assertTrue("ボタンの左右順が実物と異なります。", boxes.zipWithNext().all { (a, b) -> a.centerX < b.centerX })
        }
        sameRow(SonyTvOperation.HULU, SonyTvOperation.NETFLIX)
        sameRow(SonyTvOperation.U_NEXT, SonyTvOperation.ABEMA)
        sameRow(SonyTvOperation.YOUTUBE, SonyTvOperation.APPS)
        assertTrue(bounds(key(SonyTvOperation.HULU)).top < bounds(key(SonyTvOperation.U_NEXT)).top)
        assertTrue(bounds(key(SonyTvOperation.U_NEXT)).top < bounds(key(SonyTvOperation.YOUTUBE)).top)
        sameRow(SonyTvOperation.NUMBER_1, SonyTvOperation.NUMBER_2, SonyTvOperation.NUMBER_3)
        sameRow(SonyTvOperation.NUMBER_10, SonyTvOperation.NUMBER_11, SonyTvOperation.NUMBER_12)
        sameRow(SonyTvOperation.BLUE, SonyTvOperation.RED, SonyTvOperation.GREEN, SonyTvOperation.YELLOW)
        sameRow(SonyTvOperation.LEFT, SonyTvOperation.CONFIRM, SonyTvOperation.RIGHT)
        val center = bounds(key(SonyTvOperation.CONFIRM))
        assertTrue(bounds(key(SonyTvOperation.UP)).centerY < center.centerY)
        assertTrue(bounds(key(SonyTvOperation.DOWN)).centerY > center.centerY)
        assertTrue(kotlin.math.abs(bounds(key(SonyTvOperation.UP)).centerX - center.centerX) <= 2)
        assertTrue(kotlin.math.abs(bounds(key(SonyTvOperation.DOWN)).centerX - center.centerX) <= 2)
        assertTrue(bounds(key(SonyTvOperation.VOLUME_UP)).centerY < bounds(key(SonyTvOperation.VOLUME_DOWN)).centerY)
        assertTrue(bounds(key(SonyTvOperation.CHANNEL_UP)).centerY < bounds(key(SonyTvOperation.CHANNEL_DOWN)).centerY)
        assertTrue(bounds(key(SonyTvOperation.VOLUME_UP)).centerX < bounds(key(SonyTvOperation.MUTE)).centerX)
        assertTrue(bounds(key(SonyTvOperation.MUTE)).centerX < bounds(key(SonyTvOperation.CHANNEL_UP)).centerX)
        val voice = bounds(voiceButtons(activity).single())
        assertTrue(bounds(key(SonyTvOperation.RECORDER_HOME)).centerX < voice.centerX)
        assertTrue(voice.centerX < bounds(key(SonyTvOperation.DATA)).centerX)
        sameRow(SonyTvOperation.HELP, SonyTvOperation.STOP, SonyTvOperation.RECORDINGS)
    }

    private inner class Fixture(
        val store: InfraredRemoteStore,
        val baseline: List<IrRemoteDevice>,
        val television: IrRemoteDevice,
        val lighting: IrRemoteDevice,
        val power: IrRemoteAction,
    ) {
        val capabilities = PhoneIrCapabilities(true, listOf(38_000..40_000))
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val inline = InlineVoiceTestDoubles(television.id)
        val connections = AtvConnectionStore(instrumentation.targetContext)
        var expectedTv = television
        var activity: InfraredRemotesActivity? = null
        fun open(learning: Boolean = false): InfraredRemotesActivity {
            val context = instrumentation.targetContext
            val router = InfraredTransmitRouter(
                loadSettings = { InfraredTransmitSettings() },
                phoneCapabilities = { capabilities },
                phoneTransmit = { signal -> sent.add(signal.copy(data = signal.data.toList())) },
                remoTransmit = { _, _, _ -> error("Voice and layout tests must never send to Remo") },
            )
            val callback = ActivityLifecycleCallback { next, stage ->
                if (next is InfraredRemotesActivity && stage == Stage.CREATED) {
                    inline.install(next)
                    InfraredRemotesActivity::class.java.getDeclaredField("transmitRouter\$delegate")
                        .apply { isAccessible = true }.set(next, lazyOf(router))
                }
            }
            val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
            lifecycle.addLifecycleCallback(callback)
            val opened = try {
                instrumentation.startActivitySync((if (learning)
                    InfraredRemotesActivity.learningIntent(context) else InfraredRemotesActivity.operationIntent(context))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity
            } finally { lifecycle.removeLifecycleCallback(callback) }
            activity = opened
            instrumentation.waitForIdleSync()
            waitUntil("操作画面のフォーカスを取得できませんでした。") { onMain { opened.hasWindowFocus() } }
            return opened
        }
        fun key(activity: Activity, operation: SonyTvOperation): Button {
            val action = expectedTv.actions.first { it.name == operation.displayName || it.id == power.id && operation == SonyTvOperation.POWER }
            return onMain { sendButtons(activity).single { it.contentDescription.toString() == "${expectedTv.name}の${action.name}をスマホから送信" } }
        }
        fun currentTv() = store.load().single { it.id == television.id }
        fun replaceTv(tv: IrRemoteDevice) {
            val current = store.load()
            store.save(current.map { if (it.id == tv.id) tv else it }, expected = current)
        }
        fun assertDataPreserved() {
            val current = store.load()
            assertEquals(expectedTv, current.single { it.id == television.id })
            assertEquals(lighting, current.single { it.id == lighting.id })
            assertEquals(baseline, current.filterNot { it.id in setOf(television.id, lighting.id) })
        }
        fun finish() {
            activity?.let { current ->
                onMain {
                    popupViews(current).filterIsInstance<Button>().firstOrNull {
                        it.isShown && it.text.toString() in setOf("キャンセル", "閉じる")
                    }?.performClick()
                    current.finish()
                }
                instrumentation.waitForIdleSync()
            }
            activity = null
        }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val hadSelection = preferences.contains(SELECTION_KEY)
        val originalSelection = preferences.getString(SELECTION_KEY, null)
        val marker = UUID.randomUUID().toString()
        val power = IrRemoteAction(UUID.randomUUID().toString(), "学習した電源",
            sonyTvSignal(SonyTvOperation.POWER).copy(freq = 39), IrPlaybackMode.SHORT_PRESS)
        val tv = IrRemoteDevice(UUID.randomUUID().toString(), "配置確認TV ${marker.take(6)}", "テレビ",
            SONY_TV_OPERATIONS.map { op -> if (op == SonyTvOperation.POWER) power else IrRemoteAction(
                UUID.randomUUID().toString(), op.displayName, sonyTvSignal(op), IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.SONY_TV_COMPATIBLE,
            ) })
        val light = IrRemoteDevice(UUID.randomUUID().toString(), "配置確認照明 ${marker.take(6)}", "照明",
            listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.BRIGHTER).map { op ->
                IrRemoteAction(UUID.randomUUID().toString(), "${op.label} $marker", panasonicLightingSignal(op, 1, 38),
                    IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
            }, RemoteModel.PANASONIC_HK9488.id)
        val baseline = store.load()
        val fixture = Fixture(store, baseline, tv, light, power)
        val ids = setOf(tv.id, light.id)
        var primary: Throwable? = null
        try {
            store.save(baseline + tv + light, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, tv.id).commit())
            fixture.connections.save(tv.id, AtvConnection("127.0.0.1", "a".repeat(64)))
            test(fixture)
        } catch (error: Throwable) {
            primary = error; throw error
        } finally {
            val cleanup = listOf<() -> Unit>(
                { fixture.finish() },
                { fixture.connections.remove(tv.id) },
                { val current = store.load(); val remaining = current.filterNot { it.id in ids }; if (remaining.size != current.size) store.save(remaining, expected = current) },
                {
                    if (preferences.getString(SELECTION_KEY, null) in ids) {
                        val editor = preferences.edit()
                        if (hadSelection) editor.putString(SELECTION_KEY, originalSelection) else editor.remove(SELECTION_KEY)
                        check(editor.commit()) { "機器の選択を復元できませんでした。" }
                    }
                },
            )
            var cleanupFailure: Throwable? = null
            cleanup.forEach { action -> runCatching(action).exceptionOrNull()?.let {
                if (cleanupFailure == null) cleanupFailure = it else cleanupFailure!!.addSuppressed(it)
            } }
            cleanupFailure?.let { if (primary != null) primary!!.addSuppressed(it) else throw it }
        }
    }

    private fun voice(activity: Activity, text: String, deviceId: String) {
        onMain {
            InfraredRemotesActivity::class.java.getDeclaredMethod("handleVoiceText", String::class.java, String::class.java, String::class.java)
                .apply { isAccessible = true }.invoke(activity, text, deviceId, "command")
        }
        instrumentation.waitForIdleSync()
    }

    private fun assertVoiceConfirmation(activity: Activity) = onMain {
        assertTrue(popupViews(activity).filterIsInstance<TextView>().any { it.text.toString() == "音声で操作" })
        assertTrue(popupButton(activity, "1回送信").isEnabled)
    }

    private fun selectDevice(activity: Activity, device: IrRemoteDevice) {
        onMain {
            val choice = views(activity.window.decorView).filterIsInstance<Spinner>().single { it.contentDescription?.toString() == "操作する機器" }
            choice.setSelection((0 until choice.count).single { choice.getItemAtPosition(it).toString() == "${device.name}（${device.category}）" })
        }
        instrumentation.waitForIdleSync()
        waitUntil("機器の選択が切り替わりませんでした。") {
            onMain { views(activity.window.decorView).filterIsInstance<Spinner>()
                .single { it.contentDescription?.toString() == "操作する機器" }.selectedItem.toString() == "${device.name}（${device.category}）" }
        }
    }

    private fun screenshot(activity: Activity, key: View, filename: String) {
        onMain {
            val scroll = views(activity.window.decorView).filterIsInstance<ScrollView>().single()
            val keyPosition = IntArray(2).also(key::getLocationInWindow)
            val scrollPosition = IntArray(2).also(scroll::getLocationInWindow)
            scroll.scrollTo(0, (scroll.scrollY + keyPosition[1] - scrollPosition[1] - (24 * activity.resources.displayMetrics.density).toInt()).coerceAtLeast(0))
        }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(100)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        assertNotNull("リモコン画面の画像を取得できませんでした。", bitmap)
        try {
            File(instrumentation.targetContext.cacheDir, filename).outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private data class Box(val left: Int, val top: Int, val width: Int, val height: Int) {
        val centerX get() = left + width / 2
        val centerY get() = top + height / 2
    }
    private fun bounds(view: View): Box = IntArray(2).also(view::getLocationInWindow).let { Box(it[0], it[1], view.width, view.height) }
    private fun waitForMeasuredButtons(activity: Activity) = waitUntil("リモコンのボタン配置が測定されませんでした。") {
        onMain { sendButtons(activity).isNotEmpty() && sendButtons(activity).all { it.width > 0 && it.height > 0 } }
    }
    private fun button(activity: Activity, label: String) = views(activity.window.decorView).filterIsInstance<Button>().single { it.text.toString() == label }
    private fun popupButton(activity: Activity, label: String) = popupViews(activity).filterIsInstance<Button>().single { it.isShown && it.text.toString() == label }
    private fun sendButtons(activity: Activity) = views(activity.window.decorView).filterIsInstance<Button>()
        .filter { it.contentDescription?.toString()?.endsWith("をスマホから送信") == true }
    @Suppress("UNCHECKED_CAST")
    private fun voiceButtons(activity: Activity) = InfraredRemotesActivity::class.java.getDeclaredField("voiceButtons")
        .apply { isAccessible = true }.get(activity) as List<Button>
    private fun popupViews(activity: Activity) = WindowInspector.getGlobalWindowViews().filterNot { it === activity.window.decorView }.flatMap(::views)
    private fun views(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) repeat(view.childCount) { addAll(views(view.getChildAt(it))) }
    }
    private fun waitUntil(message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < deadline) { if (predicate()) return; SystemClock.sleep(25) }
        error(message)
    }
    private fun <T> onMain(action: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return action()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }
    private companion object { const val SELECTION_KEY = "selected_device_id" }
}
