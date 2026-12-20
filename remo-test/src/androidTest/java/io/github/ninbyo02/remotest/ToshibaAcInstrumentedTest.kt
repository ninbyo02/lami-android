package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.InfraredRemoteJson
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionMode
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionStore
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.ToshibaAcFan
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import io.github.ninbyo02.lami.infrared.ToshibaAcSavedState
import io.github.ninbyo02.lami.infrared.ToshibaAcState
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.appendToshibaAcActions
import io.github.ninbyo02.lami.infrared.createAndroidRemoteControlApi
import io.github.ninbyo02.lami.infrared.identifyToshibaAcState
import io.github.ninbyo02.lami.infrared.toshibaAcSignal
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject

/** Real native controls with a CREATED-stage fake IR sender. Never operates a physical AC. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ToshibaAcInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun firstManualOperationCanShareDailyPermissionOnlyAfterASuccessfulSend() = withFixture { f ->
        val permissions = RemoteChatPermissionStore(f.context)
        val deviceId = f.expected.id
        val revision = createAndroidRemoteControlApi(f.context) { false }.catalog().devices.single { it.id == deviceId }.revision
        val activity = f.open(offerChatPermission = true)
        val allowLabel = "操作してチャットも許可"
        fun allowButton() = popupViews(activity).filterIsInstance<Button>().firstOrNull { it.text.toString() == allowLabel }
        fun openOffer(keyId: String) {
            onMain { key(activity, keyId).performClick() }
            waitUntil("初回の許可を表示できません。") { onMain { allowButton() != null } }
        }
        try {
            assertNull(permissions.mode(deviceId, revision))
            openOffer("COOL")
            assertEquals(0, f.sender.attempts.get())
            f.sender.failNext.set(true)
            onMain { checkNotNull(allowButton()).performClick() }
            waitUntil("模擬送信の失敗を表示できません。") {
                f.sender.attempts.get() == 1 && onMain { activity.hasWindowFocus() && key(activity, "COOL").isEnabled }
            }
            assertNull(permissions.mode(deviceId, revision))
            openOffer("COOL")
            onMain { checkNotNull(allowButton()).performClick() }
            waitSent(activity, f, ToshibaAcState(power = true), 1)
            assertEquals(RemoteChatPermissionMode.DAILY, permissions.mode(deviceId, revision))
            assertEquals(2, f.sender.attempts.get())

            sendAndWait(activity, f, "HEAT", ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT))
            assertTrue(permissions.set(deviceId, revision, RemoteChatPermissionMode.OFF))
            sendAndWait(activity, f, "STOP", ToshibaAcState(power = false, mode = ToshibaAcMode.HEAT))
            assertEquals(RemoteChatPermissionMode.OFF, permissions.mode(deviceId, revision))
        } finally {
            f.finish()
            val key = MessageDigest.getInstance("SHA-256").digest(deviceId.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val directory = File(f.context.noBackupFilesDir, "remote-chat-permissions")
            listOf(key, "$key.bak", "$key.new").forEach { name ->
                val file = File(directory, name)
                check(!file.exists() || file.delete())
            }
        }
    }

    @Test
    fun photographedControlsAndCompatibilityLimitsAreVisibleWithoutAnyTransmission() = withFixture { f ->
        val activity = f.open()
        onMain {
            assertNotNull(panel(activity))
            val cool = bounds(key(activity, "COOL")); val dry = bounds(key(activity, "DRY")); val heat = bounds(key(activity, "HEAT"))
            val up = bounds(key(activity, "TEMP_UP")); val stop = bounds(key(activity, "STOP")); val down = bounds(key(activity, "TEMP_DOWN"))
            val fan = bounds(key(activity, "FAN")); val auto = bounds(key(activity, "AUTO"))
            assertTrue(cool.centerX < dry.centerX && dry.centerX < heat.centerX)
            assertTrue(cool.centerY < up.centerY && up.centerY < stop.centerY && stop.centerY < down.centerY)
            assertTrue(fan.centerX < stop.centerX && stop.centerX < auto.centerX)
            assertTrue(bounds(key(activity, "SWING")).centerX < bounds(key(activity, "DIRECTION")).centerX)
            assertTrue(bounds(key(activity, "DIRECTION")).centerX < bounds(key(activity, "FAN_SPEED")).centerX)
            val minimum = activity.resources.displayMetrics.density * 48 - 1
            allKeys(activity).forEach { assertTrue("48dp未満の操作領域です：${it.tag}", it.width >= minimum && it.height >= minimum) }
            UNSUPPORTED.forEach { assertFalse("未対応機能が有効です：$it", key(activity, it).isEnabled) }
            assertEquals("26.0℃", text(activity, "ac-settings-temperature"))
            assertTrue(text(activity, "ac-last-sent-settings").contains("受信未確認"))
            assertTrue(views(activity.window.decorView).filterIsInstance<TextView>().any {
                it.text.toString().contains("互換")
            })
            assertTrue(ACTIONABLE.all { !key(activity, it).isLongClickable })
        }
        assertTrue(f.sender.signals.isEmpty())
        screenshot(activity)
        f.assertPreserved()
    }

    @Test
    fun completeSettingsSendOnceWhileOffEditsBusyClicksAndFailedRequestsNeverSendAgain() = withFixture { f ->
        val activity = f.open()
        onMain { key(activity, "TEMP_UP").performClick() }
        assertEquals(ToshibaAcState(temperatureC = 26.5), f.states.get(f.expected.id).desired)
        onMain { assertEquals("26.5℃", text(activity, "ac-settings-temperature")); key(activity, "TEMP_UP").performClick() }
        assertEquals(ToshibaAcState(temperatureC = 27), f.states.get(f.expected.id).desired)
        onMain { key(activity, "TEMP_DOWN").performClick() }
        assertEquals(ToshibaAcState(temperatureC = 26.5), f.states.get(f.expected.id).desired)
        assertTrue("停止中の温度編集だけで送信しました。", f.sender.signals.isEmpty())
        assertEquals(0, f.sender.attempts.get())

        var state = ToshibaAcState(power = true, temperatureC = 26.5)
        sendAndWait(activity, f, "COOL", state)
        screenshot(activity, "toshiba-ac-half-degree.png")
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        f.sender.gate.set(gate); f.sender.entered.set(entered)
        val before = f.sender.signals.size
        onMain { key(activity, "TEMP_UP").performClick() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        onMain {
            assertTrue("送信中にエアコン操作が可能です。", ACTIONABLE.all { !key(activity, it).isEnabled })
            // performClick bypasses View's enabled-state check; the Activity must also reject it.
            key(activity, "HEAT").performClick()
        }
        assertEquals(before + 1, f.sender.attempts.get())
        gate.countDown()
        state = state.copy(temperatureC = 27.0)
        waitSent(activity, f, state, before + 1)
        assertEquals(toshibaAcSignal(state), f.sender.signals.last())
        f.sender.gate.set(null); f.sender.entered.set(null)

        state = state.copy(temperatureC = 26.5)
        sendAndWait(activity, f, "TEMP_DOWN", state)
        state = state.copy(temperatureC = 26.0)
        sendAndWait(activity, f, "TEMP_DOWN", state)
        state = state.copy(temperatureC = 26.5)
        sendAndWait(activity, f, "TEMP_UP", state)

        state = state.copy(fan = ToshibaAcFan.QUIET)
        sendAndWait(activity, f, "FAN_SPEED", state)
        state = state.copy(power = false)
        sendAndWait(activity, f, "STOP", state)
        val presetStop = f.expected.actions.single { it.signalSource == IrSignalSource.TOSHIBA_AC_COMPATIBLE &&
            identifyToshibaAcState(it.signal)?.power == false }
        val beforePreset = f.sender.signals.size
        onMain { sendButton(activity, f.expected, presetStop).performClick() }
        waitSent(activity, f, state, beforePreset + 1)
        assertEquals("固定の停止操作が編集中の設定を初期化しました。", state, f.states.get(f.expected.id).desired)
        assertEquals(toshibaAcSignal(state), f.sender.signals.last())
        assertEquals("26.5℃", onMain { text(activity, "ac-settings-temperature") })
        val stoppedCalls = f.sender.attempts.get()
        val stoppedSignals = f.sender.signals.size
        SystemClock.sleep(220)
        assertEquals("停止を自動で重ねて送信しました。", stoppedCalls, f.sender.attempts.get())
        assertEquals(stoppedSignals, f.sender.signals.size)

        f.sender.failNext.set(true)
        onMain { key(activity, "HEAT").performClick() }
        waitUntil("失敗後に操作が戻りません。") {
            f.sender.attempts.get() == stoppedCalls + 1 && onMain { key(activity, "STOP").isEnabled }
        }
        SystemClock.sleep(220)
        assertEquals("失敗時に自動再送しました。", stoppedCalls + 1, f.sender.attempts.get())
        assertEquals(stoppedSignals, f.sender.signals.size)
        assertEquals("失敗した送信を成功履歴にしました。", state, f.states.get(f.expected.id).lastSent)
        assertEquals(state.copy(power = true, mode = ToshibaAcMode.HEAT), f.states.get(f.expected.id).desired)
        assertEquals(1, f.sender.maxConcurrent.get())
        f.assertPreserved()
    }

    @Test
    fun savedRequestedAndLastSentSettingsSurviveRecreationAndStaleDeviceViewsCannotSend() = withFixture { f ->
        f.states.save(f.expected.id, ToshibaAcSavedState(ToshibaAcState(temperatureC = 22.5, fan = ToshibaAcFan.MEDIUM)))
        var activity = f.open()
        val requested = ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 22.5, fan = ToshibaAcFan.MEDIUM)
        sendAndWait(activity, f, "HEAT", requested)
        val saved = f.states.get(f.expected.id)
        val sentCount = f.sender.signals.size
        activity = f.recreate(activity)
        onMain {
            assertEquals("22.5℃", text(activity, "ac-settings-temperature"))
            assertTrue(text(activity, "ac-settings-mode").contains("暖房"))
            assertTrue(text(activity, "ac-last-sent-settings").contains("暖房"))
        }
        assertEquals(saved, f.states.get(f.expected.id))
        assertEquals("画面再作成で送信しました。", sentCount, f.sender.signals.size)

        val oldHeat = onMain { key(activity, "HEAT") }
        val preset = f.expected.actions.single { it.signalSource == IrSignalSource.TOSHIBA_AC_COMPATIBLE &&
            identifyToshibaAcState(it.signal) == ToshibaAcState(power = true) }
        val oldPreset = onMain { sendButton(activity, f.expected, preset) }
        select(activity, f.second)
        onMain { oldHeat.performClick(); oldPreset.performClick() }
        assertEquals("前の機器のViewから送信しました。", sentCount, f.sender.signals.size)
        assertEquals(saved, f.states.get(f.expected.id))
        assertEquals(ToshibaAcSavedState(ToshibaAcState()), f.states.get(f.second.id))
        onMain { key(activity, "TEMP_DOWN").performClick() }
        assertEquals(ToshibaAcState(temperatureC = 25.5), f.states.get(f.second.id).desired)
        assertEquals(saved, f.states.get(f.expected.id))
        val oldCool = onMain { key(activity, "COOL") }
        select(activity, f.light)
        onMain { oldCool.performClick(); assertNull(panel(activity)) }
        assertEquals(sentCount, f.sender.signals.size)
        assertFalse(f.states.get(f.second.id).desired.power)
        select(activity, f.expected)
        onMain { check(f.preferences.edit().putString(SELECTION_KEY, f.second.id).commit()); key(activity, "COOL").performClick() }
        assertEquals("外部の選択変更後に古い対象へ送信しました。", sentCount, f.sender.signals.size)
        assertEquals(saved, f.states.get(f.expected.id))
        onMain { check(f.preferences.edit().putString(SELECTION_KEY, f.expected.id).commit()) }
        val statePreferences = f.context.getSharedPreferences(ToshibaAcStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val raw = checkNotNull(statePreferences.getString(f.second.id, null))
        val secondSaved = f.states.get(f.second.id)
        try {
            listOf("temperatureHalfDegrees" to 53.5, "temperatureHalfDegrees" to "53", "power" to "true").forEach { (field, invalid) ->
                val value = JSONObject(raw).apply { getJSONObject("desired").put(field, invalid) }.toString()
                check(statePreferences.edit().putString(f.second.id, value).commit())
                assertThrows(IOException::class.java) { f.states.get(f.second.id) }
                assertEquals("不正な保存値を丸めたり修復して上書きしました。", value, statePreferences.getString(f.second.id, null))
            }
        } finally { check(statePreferences.edit().putString(f.second.id, raw).commit()) }
        assertEquals(secondSaved, f.states.get(f.second.id))
        f.assertPreserved()
    }

    @Test
    fun legacyDesiredAndLastSentReadWithoutWritesAndHalfDegreeSavesUseStrictFixedPointVersionTwo() = withFixture { f ->
        val preferences = f.context.getSharedPreferences(ToshibaAcStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val desired = ToshibaAcState(temperatureC = 26)
        val lastSent = ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 22, fan = ToshibaAcFan.MEDIUM)
        fun legacyState(state: ToshibaAcState) = JSONObject().put("power", state.power).put("mode", state.mode.name)
            .put("temperatureC", state.temperatureC.toInt()).put("fan", state.fan.name)
        val legacy = JSONObject().put("version", 1).put("model", RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
            .put("desired", legacyState(desired)).put("lastSent", legacyState(lastSent)).toString()
        check(preferences.edit().putString(f.expected.id, legacy).commit())
        assertEquals(ToshibaAcSavedState(desired, lastSent), f.states.get(f.expected.id))
        assertEquals("読取だけで旧形式を変更しました。", legacy, preferences.getString(f.expected.id, null))
        var activity = f.open()
        onMain { assertEquals("26.0℃", text(activity, "ac-settings-temperature")); assertTrue(text(activity, "ac-last-sent-settings").contains("22.0℃")) }
        assertEquals("画面表示だけで旧形式を変更しました。", legacy, preferences.getString(f.expected.id, null))
        assertEquals(0, f.sender.attempts.get())
        onMain { key(activity, "TEMP_UP").performClick() }
        val saved = ToshibaAcSavedState(desired.copy(temperatureC = 26.5), lastSent)
        assertEquals(saved, f.states.get(f.expected.id))
        assertEquals(0, f.sender.attempts.get())
        val raw = checkNotNull(preferences.getString(f.expected.id, null))
        val root = JSONObject(raw)
        assertEquals(2, root.getInt("version"))
        assertEquals(53, root.getJSONObject("desired").get("temperatureHalfDegrees"))
        assertEquals(44, root.getJSONObject("lastSent").get("temperatureHalfDegrees"))
        assertFalse(root.getJSONObject("desired").has("temperatureC"))
        assertFalse(root.getJSONObject("lastSent").has("temperatureC"))
        activity = f.recreate(activity)
        onMain { assertEquals("26.5℃", text(activity, "ac-settings-temperature")) }
        assertEquals(saved, f.states.get(f.expected.id))
        assertEquals(raw, preferences.getString(f.expected.id, null))
        assertEquals(0, f.sender.attempts.get())
        f.finish()
        val malformed = mutableListOf<String>()
        listOf("desired", "lastSent").forEach { side ->
            listOf<Any>(53.5, "53", 33, 61).forEach { invalid -> malformed += JSONObject(raw).apply {
                getJSONObject(side).put("temperatureHalfDegrees", invalid)
            }.toString() }
            malformed += JSONObject(raw).apply { getJSONObject(side).put("power", "true") }.toString()
            malformed += JSONObject(legacy).apply { getJSONObject(side).put("temperatureC", 26.5) }.toString()
        }
        malformed += raw.replace("\"temperatureHalfDegrees\":53", "\"temperatureHalfDegrees\":NaN")
        try {
            malformed.forEach { invalid ->
                check(preferences.edit().putString(f.expected.id, invalid).commit())
                assertThrows(IOException::class.java) { f.states.get(f.expected.id) }
                assertEquals("不正な温度を補正して保存しました。", invalid, preferences.getString(f.expected.id, null))
            }
        } finally { check(preferences.edit().putString(f.expected.id, raw).commit()) }
        listOf(Double.NaN, Double.POSITIVE_INFINITY, 26.25).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { f.states.save(f.expected.id, saved.copy(desired = desired.copy(temperatureC = invalid))) }
            assertEquals("保存できない値が元の設定を上書きしました。", raw, preferences.getString(f.expected.id, null))
        }
        assertEquals(saved, f.states.get(f.expected.id))
        f.assertPreserved()
    }

    @Test
    fun halfDegreeBoundariesAndFanModeDisableTemperatureAndNeverSendForOffEdits() = withFixture { f ->
        f.states.save(f.expected.id, ToshibaAcSavedState(ToshibaAcState(temperatureC = 17)))
        var activity = f.open()
        onMain {
            assertEquals("17.0℃", text(activity, "ac-settings-temperature"))
            assertFalse(key(activity, "TEMP_DOWN").isEnabled)
            key(activity, "TEMP_DOWN").performClick()
            key(activity, "TEMP_UP").performClick()
        }
        assertEquals(ToshibaAcState(temperatureC = 17.5), f.states.get(f.expected.id).desired)
        assertEquals(0, f.sender.attempts.get())
        f.finish()
        f.states.save(f.expected.id, ToshibaAcSavedState(ToshibaAcState(temperatureC = 30)))
        activity = f.open()
        onMain {
            assertEquals("30.0℃", text(activity, "ac-settings-temperature"))
            assertFalse(key(activity, "TEMP_UP").isEnabled)
            key(activity, "TEMP_UP").performClick()
            key(activity, "TEMP_DOWN").performClick()
        }
        assertEquals(ToshibaAcState(temperatureC = 29.5), f.states.get(f.expected.id).desired)
        assertEquals(0, f.sender.attempts.get())
        val fan = ToshibaAcState(power = true, mode = ToshibaAcMode.FAN)
        sendAndWait(activity, f, "FAN", fan)
        val count = f.sender.attempts.get()
        onMain {
            assertFalse(key(activity, "TEMP_UP").isEnabled)
            assertFalse(key(activity, "TEMP_DOWN").isEnabled)
            key(activity, "TEMP_UP").performClick(); key(activity, "TEMP_DOWN").performClick()
        }
        assertEquals(fan, f.states.get(f.expected.id).desired)
        assertEquals(count, f.sender.attempts.get())
        sendAndWait(activity, f, "STOP", fan.copy(power = false))
        f.assertPreserved()
    }

    @Test
    fun registrationAddsSixPresetsAndExplicitModelOnceWithoutReplacingLearnedSignalsOrSending() = withFixture { f ->
        f.replace(f.expected.copy(remoteModelId = null, actions = listOf(f.learned)))
        val activity = f.open(learning = true)
        onMain {
            val methods = views(activity.window.decorView).filterIsInstance<Spinner>()
                .single { it.contentDescription?.toString() == "ボタンの登録方法" }
            methods.setSelection((0 until methods.count).single { methods.getItemAtPosition(it).toString() == "対応リモコンから登録（Remo不要）" })
        }
        instrumentation.waitForIdleSync()
        register(activity)
        val registered = f.current()
        assertEquals(RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id, registered.remoteModelId)
        assertEquals(7, registered.actions.size)
        assertEquals(f.learned, registered.actions.single { it.id == f.learned.id })
        val generated = registered.actions.filter { it.signalSource == IrSignalSource.TOSHIBA_AC_COMPATIBLE }
        assertEquals(6, generated.size)
        assertTrue(generated.all { it.playbackMode == IrPlaybackMode.ORIGINAL && it.signal.freq == 38 })
        assertEquals(7, registered.actions.map { it.id }.distinct().size)
        assertEquals(7, registered.actions.map { it.name }.distinct().size)
        f.expected = registered
        register(activity)
        assertEquals("互換登録を繰り返して追加・変更しました。", registered, f.current())
        val all = f.store.load()
        assertEquals(all, InfraredRemoteJson.decode(InfraredRemoteJson.encode(all)))
        assertTrue("登録だけでIRを送信しました。", f.sender.signals.isEmpty())
        assertEquals(0, f.sender.attempts.get())
        assertNull(f.states.get(f.expected.id).lastSent)
        f.assertPreserved()
    }

    private class FakeSender {
        val signals = CopyOnWriteArrayList<RemoSignal>()
        val attempts = AtomicInteger(); val concurrent = AtomicInteger(); val maxConcurrent = AtomicInteger()
        val failNext = AtomicBoolean(false)
        val gate = AtomicReference<CountDownLatch?>(null); val entered = AtomicReference<CountDownLatch?>(null)
        fun send(signal: RemoSignal) {
            attempts.incrementAndGet()
            val active = concurrent.incrementAndGet()
            maxConcurrent.updateAndGet { maxOf(it, active) }
            try {
                entered.get()?.countDown()
                check(gate.get()?.await(4, TimeUnit.SECONDS) != false)
                if (failNext.getAndSet(false)) throw IOException("エアコン模擬送信の試験エラーです。")
                signals.add(signal.copy(data = signal.data.toList()))
            } finally { concurrent.decrementAndGet() }
        }
    }

    private inner class Fixture(
        val context: Context,
        val store: InfraredRemoteStore,
        val baseline: List<IrRemoteDevice>,
        var expected: IrRemoteDevice,
        val second: IrRemoteDevice,
        val light: IrRemoteDevice,
        val learned: IrRemoteAction,
    ) {
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val states = ToshibaAcStateStore(context)
        val sender = FakeSender()
        private var active: InfraredRemotesActivity? = null
        private fun created(onCreate: (InfraredRemotesActivity) -> Unit = {}) = ActivityLifecycleCallback { next, stage ->
            if (next is InfraredRemotesActivity && stage == Stage.CREATED) {
                val fake: (RemoSignal) -> Unit = { sender.send(it) }
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true }.set(next, fake)
                onCreate(next)
            }
        }
        fun open(learning: Boolean = false, offerChatPermission: Boolean = false): InfraredRemotesActivity {
            val callback = created()
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            val opened = try { instrumentation.startActivitySync((if (learning) InfraredRemotesActivity.learningIntent(context)
                else InfraredRemotesActivity.operationIntent(context, offerChatPermission)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity }
                finally { monitor.removeLifecycleCallback(callback) }
            active = opened
            instrumentation.waitForIdleSync()
            waitUntil("エアコン画面を表示できません。") { onMain {
                opened.hasWindowFocus() && (learning || key(opened, "STOP").width > 0)
            } }
            return opened
        }
        fun recreate(previous: InfraredRemotesActivity): InfraredRemotesActivity {
            val next = AtomicReference<InfraredRemotesActivity>()
            val callback = created { if (it !== previous) next.set(it) }
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            try {
                onMain { previous.recreate() }
                waitUntil("エアコン画面を再作成できません。") { onMain { next.get()?.hasWindowFocus() == true } }
                return checkNotNull(next.get()).also { active = it }
            } finally { monitor.removeLifecycleCallback(callback) }
        }
        fun finish() { active?.let { onMain { it.finish() } }; active = null; instrumentation.waitForIdleSync() }
        fun current() = store.load().single { it.id == expected.id }
        fun replace(device: IrRemoteDevice) {
            val current = store.load()
            store.save(current.map { if (it.id == device.id) device else it }, expected = current)
            expected = device
        }
        fun assertPreserved() {
            assertEquals(expected, current())
            assertEquals(second, store.load().single { it.id == second.id })
            assertEquals(light, store.load().single { it.id == light.id })
            assertEquals(baseline, store.load().filterNot { it.id in setOf(expected.id, second.id, light.id) })
        }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val baseline = store.load()
        val statePreferences = context.getSharedPreferences(ToshibaAcStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val priorStates = statePreferences.all
        val hadSelection = preferences.contains(SELECTION_KEY)
        val originalSelection = preferences.getString(SELECTION_KEY, null)
        val learned = IrRemoteAction(UUID.randomUUID().toString(), "停止", toshibaAcSignal(ToshibaAcState()), IrPlaybackMode.ORIGINAL)
        val primary = IrRemoteDevice(UUID.randomUUID().toString(), "エアコン試験1", "エアコン",
            appendToshibaAcActions(listOf(learned)).actions, RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val second = IrRemoteDevice(UUID.randomUUID().toString(), "エアコン試験2", "エアコン",
            appendToshibaAcActions(emptyList()).actions, RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val light = IrRemoteDevice(UUID.randomUUID().toString(), "エアコン試験の別照明", "照明", listOf(learned.copy(id = UUID.randomUUID().toString())))
        val f = Fixture(context, store, baseline, primary, second, light, learned)
        val capabilities = PhoneInfraredSender(context).capabilities()
        assertTrue("この端末では38kHz操作を検証できません。", capabilities.hasEmitter && capabilities.problem == null &&
            capabilities.carrierRangesHz.any { 38_000 in it })
        val ids = setOf(primary.id, second.id, light.id)
        var primaryFailure: Throwable? = null
        try {
            store.save(baseline + primary + second + light, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, primary.id).commit())
            test(f)
            priorStates.forEach { (key, value) -> assertEquals("他機器のエアコン設定を変更しました。", value, statePreferences.all[key]) }
        } catch (error: Throwable) { primaryFailure = error; throw error }
        finally {
            val cleanups = listOf<() -> Unit>(
                { f.sender.gate.get()?.countDown(); f.finish(); waitUntil("模擬送信が終了しません。") { f.sender.concurrent.get() == 0 } },
                { val current = store.load(); val remaining = current.filterNot { it.id in ids }; if (current != remaining) store.save(remaining, expected = current) },
                { if (preferences.getString(SELECTION_KEY, null) in ids) {
                    val editor = preferences.edit(); if (hadSelection) editor.putString(SELECTION_KEY, originalSelection) else editor.remove(SELECTION_KEY)
                    check(editor.commit())
                } },
                { val editor = statePreferences.edit(); ids.forEach { editor.remove(it) }; check(editor.commit()); assertEquals(priorStates, statePreferences.all) },
            )
            var cleanupFailure: Throwable? = null
            cleanups.forEach { cleanup -> runCatching(cleanup).exceptionOrNull()?.let {
                if (cleanupFailure == null) cleanupFailure = it else cleanupFailure?.addSuppressed(it)
            } }
            cleanupFailure?.let { if (primaryFailure == null) throw it else primaryFailure?.addSuppressed(it) }
        }
    }

    private fun sendAndWait(activity: Activity, f: Fixture, operation: String, state: ToshibaAcState) {
        val count = f.sender.signals.size
        onMain { key(activity, operation).performClick() }
        waitSent(activity, f, state, count + 1)
        assertEquals(toshibaAcSignal(state), f.sender.signals.last())
        SystemClock.sleep(100)
        assertEquals("1回の操作が複数回送られました。", count + 1, f.sender.signals.size)
    }
    private fun waitSent(activity: Activity, f: Fixture, state: ToshibaAcState, count: Int) = waitUntil("設定の単発送信が完了しません。") {
        f.sender.signals.size == count && f.states.get(f.expected.id).lastSent == state && onMain { key(activity, "STOP").isEnabled }
    }
    private fun register(activity: Activity) {
        onMain { button(activity, "東芝エアコンの互換リモコンを登録").let { assertTrue(it.isShown && it.isEnabled); it.performClick() } }
        instrumentation.waitForIdleSync()
        onMain { popupViews(activity).filterIsInstance<Button>().single { it.text.toString() == "登録" && it.isShown }.performClick() }
        instrumentation.waitForIdleSync()
    }
    private fun select(activity: Activity, device: IrRemoteDevice) {
        onMain { val choice = spinner(activity); choice.setSelection((0 until choice.count).single {
            choice.getItemAtPosition(it).toString() == "${device.name}（${device.category}）"
        }) }
        instrumentation.waitForIdleSync()
        waitUntil("機器の選択が変わりません。") { onMain { spinner(activity).selectedItem.toString() == "${device.name}（${device.category}）" } }
    }
    private fun screenshot(activity: Activity, requestedName: String? = null) {
        onMain {
            val lcd = views(activity.window.decorView).single { it.tag == "ac-settings-display" }
            val body = lcd.parent as View
            val scroll = views(activity.window.decorView).filterIsInstance<ScrollView>().single()
            val bodyPoint = IntArray(2).also(body::getLocationInWindow)
            val top = IntArray(2).also(scroll::getLocationInWindow)
            scroll.scrollTo(0, (scroll.scrollY + bodyPoint[1] - top[1] - 8 * activity.resources.displayMetrics.density.toInt()).coerceAtLeast(0))
        }
        val rendered = CountDownLatch(1)
        onMain { activity.window.decorView.postOnAnimation { activity.window.decorView.postOnAnimation { rendered.countDown() } } }
        assertTrue("画面の描画が完了しません。", rendered.await(2, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            (requestedName?.let(::listOf) ?: listOf("toshiba-ac-layout.png", "tosiba-ac-layout.png")).forEach { name ->
                File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        } finally { bitmap.recycle() }
    }
    private data class Bounds(val left: Int, val top: Int, val width: Int, val height: Int) {
        val centerX get() = left + width / 2
        val centerY get() = top + height / 2
    }
    private fun bounds(view: View) = IntArray(2).also(view::getLocationInWindow).let { Bounds(it[0], it[1], view.width, view.height) }
    private fun panel(activity: Activity) = views(activity.window.decorView).singleOrNull { it.tag == "toshiba-rg10j5-layout" }
    private fun allKeys(activity: Activity) = views(activity.window.decorView).filterIsInstance<Button>().filter { it.tag?.toString()?.startsWith("ac-operation:") == true }
    private fun key(activity: Activity, operation: String) = allKeys(activity).single { it.tag == "ac-operation:$operation" }
    private fun text(activity: Activity, tag: String) = views(activity.window.decorView).filterIsInstance<TextView>().single { it.tag == tag }.text.toString()
    private fun button(activity: Activity, label: String) = views(activity.window.decorView).filterIsInstance<Button>().single { it.text.toString() == label }
    private fun sendButton(activity: Activity, device: IrRemoteDevice, action: IrRemoteAction): Button {
        val control = views(activity.window.decorView).filterIsInstance<Button>().single {
            it.contentDescription?.toString() == "${device.name}の${action.name}をスマホから送信"
        }
        if (!control.isShown) views(activity.window.decorView).filterIsInstance<Button>()
            .single { it.tag == "remote-saved-actions-toggle" }.performClick()
        assertTrue("保存した操作を展開しても表示されません。", control.isShown)
        return control
    }
    private fun spinner(activity: Activity) = views(activity.window.decorView).filterIsInstance<Spinner>().single { it.contentDescription?.toString() == "操作する機器" }
    private fun popupViews(activity: Activity) = (WindowInspector.getGlobalWindowViews() + activity.window.decorView).flatMap(::views).distinct()
    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 6_000
        while (!condition()) { if (SystemClock.elapsedRealtime() >= deadline) fail(message); SystemClock.sleep(15) }
    }
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }
    private companion object {
        const val SELECTION_KEY = "selected_device_id"
        val ACTIONABLE = listOf("COOL", "DRY", "HEAT", "AUTO", "FAN", "STOP", "TEMP_UP", "TEMP_DOWN", "FAN_SPEED",
            "DIRECTION", "TIMER_ON", "TIMER_OFF")
        val UNSUPPORTED = listOf("SWING", "TIMER_CANCEL")
    }
}
