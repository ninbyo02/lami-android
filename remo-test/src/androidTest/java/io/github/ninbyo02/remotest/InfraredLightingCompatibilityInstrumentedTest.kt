package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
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
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.PhoneIrCapabilities
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.panasonicLightingFullOnSignal
import io.github.ninbyo02.lami.infrared.phonePlaybackSignal
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Registration only: no network calls, infrared send clicks, or automatic channel changes. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class InfraredLightingCompatibilityInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun dailyBatchReusesExistingSettingsAndPreservesRenamedFullOnWithoutDuplicates() = withFixtures { fixture ->
        val learning = fixture.open(learning = true)
        instrumentation.waitForIdleSync()
        assertSelectedDevice(learning, fixture.television)
        onMain {
            assertFalse("照明以外の機器に互換登録が表示されています。", visibleText(learning, CARD_TITLE))
            assertEquals(2, methodSpinner(learning).count)
            assertEquals(LEARN_METHOD, methodSpinner(learning).selectedItem.toString())
            assertLearningPreparationVisible(learning)
            assertTrue("登録画面に送信ボタンがあります。", sendButtons(learning).isEmpty())
        }

        selectDevice(learning, fixture.lighting)
        onMain {
            assertEquals(COMPAT_METHOD, methodSpinner(learning).selectedItem.toString())
            assertTrue("照明の互換登録が表示されません。", visibleText(learning, CARD_TITLE))
            assertFalse("互換登録とRemo学習が同時に表示されています。", button(learning, "信号を取得").isShown)
        }
        selectMethod(learning, LEARN_METHOD)
        onMain {
            assertFalse("Remo学習へ切り替えても互換登録が残っています。", visibleText(learning, CARD_TITLE))
            assertLearningPreparationVisible(learning)
        }
        selectMethod(learning, COMPAT_METHOD)
        openRegistrationDialog(learning)
        onMain {
            // The existing full-on action was renamed and has a carrier override. Defaults must
            // use its actual settings rather than its label or the original captured carrier.
            assertEquals("CH2", popupSpinner(learning, "互換信号のチャンネル").selectedItem.toString())
            assertEquals("36 kHz", popupSpinner(learning, "互換信号の送信周波数").selectedItem.toString())
            assertEquals(DAILY_BATCH, popupSpinner(learning, "登録する照明の操作").selectedItem.toString())
        }
        // Model an edit made elsewhere while this dialog is open. Registration must reload
        // the store and append only to the selected lighting, rather than saving its old snapshot.
        val concurrentTvAction = IrRemoteAction(UUID.randomUUID().toString(), "別画面で追加したTVボタン ${UUID.randomUUID()}",
            fixture.television.actions.first().signal)
        val latest = fixture.store.load()
        fixture.expectedTelevision = latest.single { it.id == fixture.television.id }.let { television ->
            television.copy(actions = television.actions + concurrentTvAction)
        }
        fixture.store.save(latest.map { if (it.id == fixture.television.id) fixture.expectedTelevision else it }, expected = latest)
        commitRegistration(learning)
        waitUntil("日常7操作の不足分が登録されませんでした。") {
            fixture.currentLighting().actions.size == 8 // One learned action plus seven compatible operations.
        }
        val afterFirstRegistration = fixture.currentLighting()
        assertEquals(RemoteModel.PANASONIC_HK9488.id, afterFirstRegistration.remoteModelId)
        assertEquals(fixture.learned, afterFirstRegistration.actions.single { it.id == fixture.learned.id })
        assertEquals("確認済みの全灯が置き換えられました。", fixture.fullOn,
            afterFirstRegistration.actions.single { it.id == fixture.fullOn.id })
        fixture.assertOtherDevicesPreserved()
        val generated = afterFirstRegistration.actions.filter {
            it.signalSource == IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE
        }
        assertEquals(7, generated.size)
        assertEquals("同じ全灯が名前違いで重複登録されました。", 1,
            generated.count { lightingBytes(it.signal) == listOf(0x2c, 0x52, 0x09, 0x34, 0x3d) })
        val commandPairs = generated.map { lightingBytes(it.signal).let { bytes -> bytes[2] to bytes[3] } }.toSet()
        assertEquals(setOf(0x09 to 0x34, 0x09 to 0x35, 0x09 to 0x37, 0x09 to 0x36,
            0x09 to 0x32, 0x09 to 0x33, 0x39 to 0xaa), commandPairs)
        assertFalse("設定用のチャンネル確定が通常セットに混ざっています。", commandPairs.any {
            it.first == 0x39 && it.second in 0xda..0xdc
        })
        generated.forEach { action ->
            assertEquals(IrPlaybackMode.ORIGINAL, action.playbackMode)
            assertEquals(36, action.transmitFrequencyKhz ?: action.signal.frequencyKhz)
            assertTrue(action.signal.data.all { it > 0 })
            assertEquals(83, action.signal.data.size)
            val bytes = lightingBytes(action.signal)
            assertEquals(bytes[2] xor bytes[3], bytes[4])
            // Pure preparation validates Android inputs; this never calls transmit().
            val playback = phonePlaybackSignal(action, fixture.capabilities)
            assertEquals(36, playback.frequencyKhz)
            assertEquals(bytes, lightingBytes(playback))
        }
        val existingIds = (fixture.baseline + fixture.lighting + fixture.expectedTelevision)
            .flatMap { it.actions }.mapTo(HashSet()) { it.id }
        val added = generated.filterNot { it.id == fixture.fullOn.id }
        assertEquals(6, added.size)
        assertEquals(6, added.map { it.id }.toSet().size)
        assertTrue(added.none { it.id in existingIds })

        openRegistrationDialog(learning)
        commitRegistration(learning)
        instrumentation.waitForIdleSync()
        assertEquals("同じ一括登録を繰り返すとボタンが増えました。", afterFirstRegistration,
            fixture.currentLighting())
        closeRegistrationDialogIfOpen(learning)

        fixture.finish()
        val operation = fixture.open(learning = false)
        instrumentation.waitForIdleSync()
        assertSelectedDevice(operation, fixture.lighting)
        onMain {
            val sends = sendButtons(operation)
            // HK9488 displays daily commands in handset order and retains learned commands in
            // the additional-buttons area. Every saved action must still have exactly one control.
            val expectedDescriptions = afterFirstRegistration.actions.map { "${fixture.lighting.name}の${it.name}をスマホから送信" }
            assertEquals(expectedDescriptions.size, sends.size)
            assertEquals(expectedDescriptions.toSet(), sends.map { it.contentDescription.toString() }.toSet())
            assertTrue("登録したHK9488の配置が表示されません。", views(operation.window.decorView)
                .any { it.tag == "panasonic-hk9488-layout" })
            assertTrue(sends.all { it.isEnabled })
            assertFalse("操作画面に登録方法の選択があります。", views(operation.window.decorView)
                .filterIsInstance<Spinner>().any { it.contentDescription?.toString() == "ボタンの登録方法" })
            assertFalse("操作画面に互換登録カードがあります。", views(operation.window.decorView)
                .filterIsInstance<TextView>().any { it.text.toString() == CARD_TITLE || it.text.toString() == ADD_BUTTON })
            assertFalse("非選択のTVボタンが表示されています。", sends.any {
                send -> fixture.expectedTelevision.actions.any { it.name == send.text.toString() }
            })
            // Deliberately do not click any send control.
        }
    }

    @Test
    fun channelConfirmationCanBeRegisteredOnlyByExplicitIndividualSelection() = withFixtures { fixture ->
        val learning = fixture.open(learning = true)
        instrumentation.waitForIdleSync()
        selectDevice(learning, fixture.lighting)
        openRegistrationDialog(learning)
        onMain {
            val operation = popupSpinner(learning, "登録する照明の操作")
            operation.setSelection((0 until operation.count).single {
                operation.getItemAtPosition(it).toString() == "チャンネル確定（設定用）"
            })
        }
        instrumentation.waitForIdleSync()
        onMain {
            val labels = popupViews(learning).filterIsInstance<TextView>().filter { it.isShown }
                .map { it.text.toString() }
            assertTrue("設定用の操作で照明本体のチャンネルが変わる説明がありません。", labels.any {
                it.contains("チャンネル確定") && (it.contains("変更") || it.contains("設定")) &&
                    (it.contains("本体") || it.contains("器具"))
            })
        }
        commitRegistration(learning)
        waitUntil("明示した設定用ボタンが登録されませんでした。") {
            fixture.currentLighting().actions.size == 3
        }
        val current = fixture.currentLighting()
        assertEquals(fixture.learned, current.actions.single { it.id == fixture.learned.id })
        assertEquals(fixture.fullOn, current.actions.single { it.id == fixture.fullOn.id })
        val added = current.actions.single { it.id !in setOf(fixture.learned.id, fixture.fullOn.id) }
        assertTrue(added.name.contains("チャンネル確定"))
        assertEquals(IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE, added.signalSource)
        assertEquals(listOf(0x2c, 0x52, 0x39, 0xdb, 0xe2), lightingBytes(added.signal))
        fixture.assertOtherDevicesPreserved()
        // Registration alone never emits this receiver-configuration command.
    }

    private inner class Fixture(
        val store: InfraredRemoteStore,
        val baseline: List<IrRemoteDevice>,
        val lighting: IrRemoteDevice,
        val television: IrRemoteDevice,
        val learned: IrRemoteAction,
        val fullOn: IrRemoteAction,
        val capabilities: PhoneIrCapabilities,
    ) {
        var activity: InfraredRemotesActivity? = null
        var expectedTelevision: IrRemoteDevice = television
        fun open(learning: Boolean): InfraredRemotesActivity = openActivity(learning).also { activity = it }
        fun finish() { activity?.let { onMain { it.finish() } }; activity = null; instrumentation.waitForIdleSync() }
        fun currentLighting() = store.load().single { it.id == lighting.id }
        fun assertOtherDevicesPreserved() {
            val current = store.load()
            assertEquals("登録中に別画面で追加したTVボタンが失われました。", expectedTelevision,
                current.single { it.id == television.id })
            baseline.forEach { previous -> assertEquals(previous, current.single { it.id == previous.id }) }
        }
    }

    private fun withFixtures(test: (Fixture) -> Unit) {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val hadSelection = preferences.contains(SELECTION_KEY)
        val originalSelection = preferences.getString(SELECTION_KEY, null)
        val marker = UUID.randomUUID().toString()
        val raw = RemoSignal("us", 38, listOf(9000, 4500, 560, 560, 560, 1690, 560))
        val learned = IrRemoteAction(UUID.randomUUID().toString(), "元の学習ボタン $marker", raw)
        val fullOn = IrRemoteAction(UUID.randomUUID().toString(), "確認済みの全灯 $marker",
            panasonicLightingFullOnSignal(2, 38), IrPlaybackMode.ORIGINAL, transmitFrequencyKhz = 36,
            signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        val lighting = IrRemoteDevice(UUID.randomUUID().toString(), "互換登録の照明 $marker", "照明", listOf(learned, fullOn))
        val television = IrRemoteDevice(UUID.randomUUID().toString(), "互換登録のTV $marker", "テレビ",
            listOf(IrRemoteAction(UUID.randomUUID().toString(), "TV専用 $marker", raw)))
        val fixtures = listOf(lighting, television)
        val fixtureIds = fixtures.mapTo(HashSet()) { it.id }
        val baseline = store.load()
        val capabilities = PhoneInfraredSender(target).capabilities()
        assertTrue("この端末で36/38 kHzの互換信号を検証できません。", capabilities.hasEmitter &&
            capabilities.problem == null && capabilities.carrierRangesHz.any { 36_000 in it } &&
            capabilities.carrierRangesHz.any { 38_000 in it })
        val fixture = Fixture(store, baseline, lighting, television, learned, fullOn, capabilities)
        var primaryFailure: Throwable? = null
        try {
            store.save(baseline + fixtures, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, television.id).commit())
            test(fixture)
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            val cleanup = listOf<() -> Unit>(
                { fixture.finish() },
                {
                    val current = store.load()
                    val remaining = current.filterNot { it.id in fixtureIds }
                    if (remaining.size != current.size) store.save(remaining, expected = current)
                },
                {
                    if (preferences.getString(SELECTION_KEY, null) in fixtureIds) {
                        val editor = preferences.edit()
                        if (hadSelection) editor.putString(SELECTION_KEY, originalSelection) else editor.remove(SELECTION_KEY)
                        check(editor.commit()) { "機器の選択を復元できませんでした。" }
                    }
                },
            )
            var cleanupFailure: Throwable? = null
            cleanup.forEach { action -> runCatching(action).exceptionOrNull()?.let { error ->
                if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
            } }
            cleanupFailure?.let { error -> if (primaryFailure == null) throw error else primaryFailure!!.addSuppressed(error) }
        }
    }

    private fun openActivity(learning: Boolean): InfraredRemotesActivity {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is InfraredRemotesActivity && stage == Stage.CREATED) {
                val forbidden: (RemoSignal) -> Unit = { error("Compatibility registration tests must never transmit infrared") }
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal")
                    .apply { isAccessible = true }.set(activity, forbidden)
            }
        }
        monitor.addLifecycleCallback(callback)
        return try {
            instrumentation.startActivitySync(
                (if (learning) InfraredRemotesActivity.learningIntent(instrumentation.targetContext)
                else InfraredRemotesActivity.operationIntent(instrumentation.targetContext))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as InfraredRemotesActivity
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    private fun assertLearningPreparationVisible(activity: Activity) {
        assertTrue("学習するボタン名の入力欄が表示されません。", views(activity.window.decorView)
            .filterIsInstance<EditText>().single {
                it.contentDescription?.toString() == "登録するボタン名"
            }.isShown)
        assertTrue("学習準備から次へ進むボタンが表示されません。", views(activity.window.decorView)
            .filterIsInstance<Button>().single { it.tag == "remote-learning-next" }.isShown)
        assertFalse("準備中に信号取得が表示されています。", button(activity, "信号を取得").isShown)
    }

    private fun selectDevice(activity: Activity, expected: IrRemoteDevice) {
        onMain {
            val choice = deviceSpinner(activity)
            choice.setSelection((0 until choice.count).single {
                choice.getItemAtPosition(it).toString() == "${expected.name}（${expected.category}）"
            })
        }
        instrumentation.waitForIdleSync()
        waitUntil("選択した機器へ表示が切り替わりませんでした。") {
            onMain { deviceSpinner(activity).selectedItem.toString() == "${expected.name}（${expected.category}）" &&
                methodSpinner(activity).selectedItem.toString() == (if (expected.category == "照明") COMPAT_METHOD else LEARN_METHOD) }
        }
    }

    private fun selectMethod(activity: Activity, label: String) {
        onMain {
            val choice = methodSpinner(activity)
            choice.setSelection((0 until choice.count).single { choice.getItemAtPosition(it).toString() == label })
        }
        instrumentation.waitForIdleSync()
        waitUntil("ボタンの登録方法が切り替わりませんでした。") {
            onMain { methodSpinner(activity).selectedItem.toString() == label }
        }
    }

    private fun openRegistrationDialog(activity: Activity) {
        onMain { val add = button(activity, ADD_BUTTON); assertTrue(add.isEnabled && add.isShown); add.performClick() }
        instrumentation.waitForIdleSync()
    }
    private fun commitRegistration(activity: Activity) {
        onMain { popupViews(activity).filterIsInstance<Button>().single { it.text.toString() == "登録" }.performClick() }
        instrumentation.waitForIdleSync()
    }
    private fun closeRegistrationDialogIfOpen(activity: Activity) {
        onMain { popupViews(activity).filterIsInstance<Button>().firstOrNull { it.text.toString() == "キャンセル" && it.isShown }?.performClick() }
        instrumentation.waitForIdleSync()
    }
    private fun popupSpinner(activity: Activity, description: String) = popupViews(activity).filterIsInstance<Spinner>()
        .single { it.contentDescription?.toString() == description }
    private fun assertSelectedDevice(activity: Activity, expected: IrRemoteDevice) = onMain {
        assertEquals("${expected.name}（${expected.category}）", deviceSpinner(activity).selectedItem.toString())
    }
    private fun deviceSpinner(activity: Activity) = views(activity.window.decorView).filterIsInstance<Spinner>()
        .single { it.contentDescription?.toString() == "操作する機器" }
    private fun methodSpinner(activity: Activity) = views(activity.window.decorView).filterIsInstance<Spinner>()
        .single { it.contentDescription?.toString() == "ボタンの登録方法" }
    private fun button(activity: Activity, label: String) = views(activity.window.decorView).filterIsInstance<Button>()
        .single { it.text.toString() == label }
    private fun sendButtons(activity: Activity) = views(activity.window.decorView).filterIsInstance<Button>()
        .filter { it.contentDescription?.toString()?.endsWith("をスマホから送信") == true }
    private fun visibleText(activity: Activity, value: String) = views(activity.window.decorView).filterIsInstance<TextView>()
        .any { it.isShown && it.text.toString() == value }
    private fun popupViews(activity: Activity) = WindowInspector.getGlobalWindowViews()
        .filterNot { it === activity.window.decorView }.flatMap(::views)

    private fun lightingBytes(signal: RemoSignal): List<Int> {
        assertEquals(83, signal.data.size)
        assertTrue(signal.data[0] in 3_000..3_800 && signal.data[1] in 1_400..2_100)
        assertTrue(signal.data.last() in 200..650)
        return List(5) { byte -> (0 until 8).fold(0) { value, bit ->
            val index = 2 + (byte * 8 + bit) * 2
            val mark = signal.data[index]
            val space = signal.data[index + 1]
            assertTrue(mark in 200..650 && space in 200..1_750)
            val decoded = when (mark + space) {
                in 650..1_100 -> 0
                in 1_400..2_000 -> 1
                else -> error("互換信号のbit区間が不正です。")
            }
            value or (decoded shl bit)
        } }
    }
    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < deadline) { if (condition()) return; SystemClock.sleep(25) }
        error(message)
    }
    private fun views(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) repeat(root.childCount) { addAll(views(root.getChildAt(it))) }
    }
    private fun <T> onMain(action: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }
    private companion object {
        const val SELECTION_KEY = "selected_device_id"
        const val CARD_TITLE = "Panasonic照明（HK9488系）のボタンを登録"
        const val ADD_BUTTON = "互換ボタンを登録"
        const val COMPAT_METHOD = "対応リモコンから登録（Remo不要）"
        const val LEARN_METHOD = "Remoで学習して登録"
        const val DAILY_BATCH = "日常操作をまとめて登録（7種類）"
    }
}
