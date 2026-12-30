package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.AcLearningMode
import io.github.ninbyo02.lami.infrared.AcSettingLearningActivity
import io.github.ninbyo02.lami.infrared.AcSettingLearningJson
import io.github.ninbyo02.lami.infrared.AcSettingLearningSession
import io.github.ninbyo02.lami.infrared.AcSettingLearningStore
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.InfraredTransmitRouter
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettings
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.PhoneIrCapabilities
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.appendToshibaAcActions
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Native registration only. All collection samples are test vectors; no receiver or sender runs. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class AcCollectedSwingRegistrationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun explicitReviewAppendsAndBindsOncePreservingOldBadDataAndRetryReusesTheAction() = withFixture { f ->
        f.seedSwing()
        val activity = f.openLearning()
        val rawCollection = f.collectionPreferences.all.toMap()
        val otherPreferences = f.preferences.all - InfraredRemoteStore.STORAGE_KEY
        val before = f.store.load()
        val observed = CopyOnWriteArrayList<List<IrRemoteDevice>>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == InfraredRemoteStore.STORAGE_KEY) observed.add(f.store.load())
        }
        f.preferences.registerOnSharedPreferenceChangeListener(listener)
        try {
            onMain { assertTrue(button(activity, REGISTER_TAG).isEnabled); button(activity, REGISTER_TAG).performClick() }
            instrumentation.waitForIdleSync()
            assertEquals("確認前に操作を登録しました。", before, f.store.load())
            assertTrue(observed.isEmpty())
            clickDialogButton("登録")
            waitForRegistration(activity)
            instrumentation.waitForIdleSync()
            val registered = f.current()
            val action = registered.actions.single { it.id == registered.acSwingActionId }
            assertEquals(f.device.actions.size + 1, registered.actions.size)
            assertEquals(f.device.actions, registered.actions.dropLast(1))
            assertEquals(f.bad, registered.actions.single { it.id == f.bad.id })
            assertEquals(swingVector(), action.signal)
            assertEquals(IrPlaybackMode.ORIGINAL, action.playbackMode)
            assertEquals(IrSignalSource.LEARNED, action.signalSource)
            assertNull(action.transmitFrequencyKhz)
            assertEquals("追加と割り当てを別々に保存しました。", 1, observed.size)
            assertEquals(registered, observed.single().single { it.id == f.device.id })
            assertEquals(rawCollection, f.collectionPreferences.all)
            assertEquals(otherPreferences, f.preferences.all - InfraredRemoteStore.STORAGE_KEY)
            onMain { assertFalse("自身の登録で画面を閉じました。", activity.isFinishing); button(activity, REGISTER_TAG).performClick() }
            instrumentation.waitForIdleSync()
            clickDialogButton("登録")
            waitForRegistration(activity)
            assertEquals("再登録で同じ信号を増やしました。", registered, f.current())
            assertEquals("同一登録の再試行で不要な保存をしました。", 1, observed.size)
            assertEquals(rawCollection, f.collectionPreferences.all)
        } finally { f.preferences.unregisterOnSharedPreferenceChangeListener(listener) }
        f.finish()
        val operation = f.openOperation()
        onMain {
            val controls = views(operation.window.decorView).filterIsInstance<Button>()
            assertTrue("新しいスイングを操作できません。", controls.single { it.tag == "ac-operation:SWING" }.isEnabled)
            val badButton = controls.single { it.text.toString() == f.bad.name }
            assertFalse("元の不良波形の追加ボタンが有効です。", badButton.isEnabled)
            // Even a programmatic click must be stopped before a real transmitter is reached.
            badButton.performClick()
        }
        instrumentation.waitForIdleSync()
        assertEquals(0, f.infraredCalls.get())
        f.assertUnrelatedPreserved()
    }

    @Test
    fun cancellationAndAChangedSourceCollectionNeverCommitAnUnreviewedBinding() = withFixture { f ->
        f.seedSwing()
        val activity = f.openLearning()
        val before = f.store.load()
        onMain { button(activity, REGISTER_TAG).performClick() }
        instrumentation.waitForIdleSync()
        clickDialogButton("キャンセル")
        instrumentation.waitForIdleSync()
        assertEquals(before, f.store.load())
        onMain { button(activity, REGISTER_TAG).performClick() }
        waitUntil("登録確認が表示されません。") { onMain { dialogButton("登録") != null } }
        val source = f.session()
        val changed = f.sessions.selectStep(source, source.steps.first().id)
        clickDialogButton("登録")
        waitUntil("変更された収集資料を拒否しません。") { onMain {
            tagged<TextView>(activity, "ac-learning-status").text.contains("別の画面で変更されました")
        } }
        assertEquals("確認中に変わった収集資料を使って保存しました。", before, f.store.load())
        assertEquals(changed, f.session())
        assertNull(f.current().acSwingActionId)
        f.assertUnrelatedPreserved()
    }

    @Test
    fun registeringSwingPreservesAnotherDevicesEditDuringConfirmation() = withFixture { f ->
        val other = IrRemoteDevice(UUID.randomUUID().toString(), "別の機器", "その他")
        val baseline = f.store.load()
        f.store.save(baseline + other, expected = baseline)
        try {
            f.seedSwing()
            val activity = f.openLearning()
            onMain { button(activity, REGISTER_TAG).performClick() }
            waitUntil("登録確認が表示されません。") { onMain { dialogButton("登録") != null } }
            val before = f.store.load()
            val changed = other.copy(name = "別画面から変更した機器")
            f.store.save(before.map { if (it.id == changed.id) changed else it }, expected = before)

            clickDialogButton("登録")
            waitForRegistration(activity)
            assertEquals(changed, f.store.load().single { it.id == changed.id })
            assertEquals(0, f.infraredCalls.get())
        } finally {
            f.finish()
            val current = f.store.load()
            f.store.save(current.filterNot { it.id == other.id }, expected = current)
        }
        f.assertUnrelatedPreserved()
    }

    @Test
    fun incompleteAndUndecodableSamplesCannotRegisterAndExistingActionsStayIntact() {
        withFixture { f ->
            f.seedSwing(count = 1)
            val activity = f.openLearning()
            val before = f.store.load()
            onMain { assertFalse(button(activity, REGISTER_TAG).isEnabled); button(activity, REGISTER_TAG).performClick() }
            instrumentation.waitForIdleSync()
            assertEquals(before, f.store.load())
            assertNull(f.current().acSwingActionId)
            f.assertUnrelatedPreserved()
        }
        withFixture { f ->
            val wrongCommand = swingVector().let { it.copy(data = it.data.toMutableList().apply { this[3] = 500 }) }
            f.seedSwing(signal = wrongCommand)
            val activity = f.openLearning()
            val before = f.store.load()
            assertTrue("このfixtureは収集の形式確認を通る必要があります。", f.session().isComplete)
            onMain { assertFalse("デコードできない資料を登録できます。", button(activity, REGISTER_TAG).isEnabled); button(activity, REGISTER_TAG).performClick() }
            instrumentation.waitForIdleSync()
            assertEquals(before, f.store.load())
            assertNull(f.current().acSwingActionId)
            f.assertUnrelatedPreserved()
        }
    }

    private inner class Fixture(
        val context: Context, val device: IrRemoteDevice, val bad: IrRemoteAction, val baseline: List<IrRemoteDevice>,
        private val simulatedCapabilities: PhoneIrCapabilities?,
    ) {
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val collectionPreferences = context.getSharedPreferences(AcSettingLearningStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val sessions = AcSettingLearningStore(context)
        val infraredCalls = AtomicInteger()
        private val controlPreferences = context.getSharedPreferences(ToshibaAcStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        private val controlBefore = controlPreferences.all.toMap()
        private var active: Activity? = null
        fun current() = store.load().single { it.id == device.id }
        fun session() = checkNotNull(sessions.load(device.id, AcLearningMode.SWING))
        fun seedSwing(count: Int = 2, signal: RemoSignal = swingVector()) {
            var source = sessions.loadOrCreate(device.id, device.remoteModelId, AcLearningMode.SWING)
            repeat(count) {
                source = sessions.saveDraft(source, signal, "http://127.0.0.1:1/messages", "スイング")
                source = sessions.confirm(source, source.captures.last().id, acknowledgeSameSignal = true)
            }
        }
        fun openLearning(): AcSettingLearningActivity {
            val activity = instrumentation.startActivitySync(AcSettingLearningActivity.learningIntent(context, device.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as AcSettingLearningActivity
            active = activity
            instrumentation.waitForIdleSync()
            waitUntil("学習資料の読み込みが完了しません。") { onMain {
                activity.hasWindowFocus() && button(activity, "ac-learning-receive").isEnabled
            } }
            onMain {
                simulatedCapabilities?.let { capabilities ->
                    val readCapabilities: () -> PhoneIrCapabilities = { capabilities }
                    AcSettingLearningActivity::class.java.getDeclaredField("swingCapabilities")
                        .apply { isAccessible = true }.set(activity, readCapabilities)
                }
                tagged<Spinner>(activity, "ac-learning-mode").setSelection(1)
            }
            instrumentation.waitForIdleSync()
            waitUntil("収集したスイングの登録ボタンが表示されません。") { onMain {
                button(activity, REGISTER_TAG).isShown && button(activity, "ac-learning-receive").isEnabled
            } }
            return activity
        }
        fun openOperation(): InfraredRemotesActivity {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            val callback = ActivityLifecycleCallback { activity, stage ->
                if (activity is InfraredRemotesActivity && stage == Stage.CREATED) {
                    val forbidden: (RemoSignal) -> Unit = { infraredCalls.incrementAndGet(); error("Registration tests must never emit IR") }
                    InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true }.set(activity, forbidden)
                    simulatedCapabilities?.let { capabilities ->
                        val router = InfraredTransmitRouter(
                            loadSettings = { InfraredTransmitSettings() },
                            phoneCapabilities = { capabilities },
                            phoneTransmit = forbidden,
                            remoTransmit = { _, signal, _ -> forbidden(signal) },
                        )
                        InfraredRemotesActivity::class.java.getDeclaredField("transmitRouter\$delegate")
                            .apply { isAccessible = true }.set(activity, lazyOf(router))
                    }
                }
            }
            monitor.addLifecycleCallback(callback)
            return try {
                val activity = instrumentation.startActivitySync(InfraredRemotesActivity.operationIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity
                active = activity
                instrumentation.waitForIdleSync()
                waitUntil("操作画面が有効になりません。") { onMain { activity.hasWindowFocus() && views(activity.window.decorView).any { it.tag == "ac-operation:SWING" } } }
                activity
            } finally { monitor.removeLifecycleCallback(callback) }
        }
        fun finish() { active?.let { onMain { it.finish() } }; active = null; instrumentation.waitForIdleSync() }
        fun assertUnrelatedPreserved() {
            assertEquals(baseline, store.load().filterNot { it.id == device.id })
            assertEquals(device.actions, current().actions.take(device.actions.size))
            assertEquals(controlBefore, controlPreferences.all)
            assertEquals(0, infraredCalls.get())
        }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val context = instrumentation.targetContext
        // Registration and button eligibility are testable on an emulator using the existing
        // capability and sender injection points. Physical-device runs still check real hardware.
        val simulatedCapabilities = if (Build.HARDWARE in setOf("ranchu", "goldfish")) {
            PhoneIrCapabilities(true, listOf(38_000..38_000))
        } else null
        val capabilities = simulatedCapabilities ?: PhoneInfraredSender(context).capabilities()
        assertTrue("この試験端末には38kHzの赤外線機能が必要です。", capabilities.hasEmitter && capabilities.problem == null && capabilities.carrierRangesHz.any { 38_000 in it })
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val baseline = store.load()
        val hadSelection = preferences.contains(SELECTION_KEY)
        val selection = preferences.getString(SELECTION_KEY, null)
        val bad = IrRemoteAction(UUID.randomUUID().toString(), "以前の不良スイング（保持）", swingVector().let {
            it.copy(data = it.data.toMutableList().apply { this[0] = 65_535 })
        }, IrPlaybackMode.ORIGINAL)
        val device = IrRemoteDevice(UUID.randomUUID().toString(), "収集スイング登録テストAC", "エアコン",
            appendToshibaAcActions(emptyList()).actions + bad, RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val f = Fixture(context, device, bad, baseline, simulatedCapabilities)
        var primaryFailure: Throwable? = null
        try {
            store.save(baseline + device, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, device.id).commit())
            test(f)
        } catch (error: Throwable) { primaryFailure = error; throw error }
        finally {
            val cleanup = listOf<() -> Unit>(
                { f.finish() },
                { val current = store.load(); val remaining = current.filterNot { it.id == device.id }; if (remaining != current) store.save(remaining, expected = current) },
                {
                    val other = allSessions(context).filterNot { it.deviceId == device.id }
                    f.sessions.removeDeviceSessions(device.id)
                    assertEquals("他の機器の収集資料を変更しました。", other, allSessions(context))
                },
                {
                    if (preferences.getString(SELECTION_KEY, null) == device.id) {
                        val editor = preferences.edit()
                        if (hadSelection) editor.putString(SELECTION_KEY, selection) else editor.remove(SELECTION_KEY)
                        check(editor.commit())
                    }
                },
            )
            var cleanupFailure: Throwable? = null
            cleanup.forEach { action -> runCatching(action).exceptionOrNull()?.let { error ->
                if (cleanupFailure == null) cleanupFailure = error else cleanupFailure?.addSuppressed(error)
            } }
            cleanupFailure?.let { if (primaryFailure == null) throw it else primaryFailure?.addSuppressed(it) }
        }
    }

    /** Independent test-only representation of the two identical captured auxiliary frames. */
    private fun swingVector(): RemoSignal {
        val bytes = listOf(0xC2, 0x3D, 0x6B, 0x94, 0xE0, 0x1F)
        val frame = listOf(4_500, 4_500) + bytes.flatMap { value -> (7 downTo 0).flatMap { bit -> listOf(550, if (value and (1 shl bit) != 0) 1_650 else 550) } } + 550
        return RemoSignal("us", 38, frame + 5_500 + frame)
    }
    private fun allSessions(context: Context): List<AcSettingLearningSession> = context.getSharedPreferences(AcSettingLearningStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        .getString(AcSettingLearningStore.STORAGE_KEY, null)?.let(AcSettingLearningJson::decode) ?: emptyList()
    private fun dialogButton(text: String) = WindowInspector.getGlobalWindowViews().flatMap(::views).filterIsInstance<Button>()
        .singleOrNull { it.text.toString() == text && it.isShown && it.id in setOf(android.R.id.button1, android.R.id.button2, android.R.id.button3) }
    private fun clickDialogButton(text: String) = waitUntil("「$text」ボタンが表示されません。") {
        onMain { dialogButton(text)?.performClick() == true }
    }
    private fun waitForRegistration(activity: Activity) = waitUntil("スイングの登録が完了しません。") {
        onMain { tagged<TextView>(activity, "ac-learning-status").text.contains("を登録しました。") }
    }
    private fun button(activity: Activity, tag: String) = tagged<Button>(activity, tag)
    @Suppress("UNCHECKED_CAST")
    private fun <T : View> tagged(activity: Activity, tag: String) = views(activity.window.decorView).single { it.tag == tag } as T
    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
    private fun waitUntil(message: String, condition: () -> Boolean) { val end = SystemClock.elapsedRealtime() + 6_000; while (!condition()) { if (SystemClock.elapsedRealtime() >= end) fail(message); SystemClock.sleep(15) } }
    private fun <T> onMain(block: () -> T): T { if (Looper.myLooper() == Looper.getMainLooper()) return block(); var result: Result<T>? = null; instrumentation.runOnMainSync { result = runCatching(block) }; return checkNotNull(result).getOrThrow() }
    private companion object { const val SELECTION_KEY = "selected_device_id"; const val REGISTER_TAG = "ac-learning-register-swing" }
}
