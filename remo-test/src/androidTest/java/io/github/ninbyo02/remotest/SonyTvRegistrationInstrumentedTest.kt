package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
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
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PhoneInfraredSender
import io.github.ninbyo02.lami.infrared.PhoneIrCapabilities
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.SONY_TV_OPERATIONS
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.identifySonyTvAction
import io.github.ninbyo02.lami.infrared.phonePlaybackSignal
import io.github.ninbyo02.lami.infrared.sonyTvSignal
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Only registers fixture data. Every Activity also uses a fake transmitter as a final safeguard. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SonyTvRegistrationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun allInfraredButtonsRegisterOnceAndKeepLearnedPowerAndOtherDevices() = withFixtures { fixture ->
        val learning = fixture.open(learning = true)
        instrumentation.waitForIdleSync()
        onMain {
            assertEquals(LEARN_METHOD, methodSpinner(learning).selectedItem.toString())
            assertEquals(2, methodSpinner(learning).count)
            assertFalse("SONY以外のTVにも適合すると誤認させる初期表示です。", visibleText(learning, CARD_TITLE))
            assertTrue(views(learning.window.decorView).single { it.tag == "remote-learning-next" }.isShown)
            assertFalse("登録内容の確認前に取得操作を表示しています。", button(learning, "信号を取得").isShown)
            assertTrue(sendButtons(learning).isEmpty())
        }
        selectMethod(learning, COMPAT_METHOD)
        onMain {
            assertTrue(visibleText(learning, CARD_TITLE))
            assertFalse(button(learning, "信号を取得").isShown)
            assertFalse(views(learning.window.decorView).single { it.tag == "remote-learning-next" }.isShown)
            val labels = views(learning.window.decorView).filterIsInstance<TextView>()
                .filter { it.isShown }.map { it.text.toString() }
            assertTrue("Bluetoothの音声検索を登録できない説明がありません。", labels.any {
                it.contains("音声") && it.contains("Bluetooth")
            })
        }
        openRegistrationDialog(learning)
        onMain {
            val choice = popupSpinner(learning, OPERATION_DESCRIPTION)
            assertEquals(BATCH, choice.selectedItem.toString())
            assertEquals(57, choice.count) // Batch plus 56 infrared operations; no microphone.
            assertTrue((1 until choice.count).map { choice.getItemAtPosition(it).toString() }.none {
                it.contains("音声検索") || it.contains("マイク")
            })
        }
        // A change made elsewhere while the dialog is open must survive registration.
        val latest = fixture.store.load()
        fixture.expectedLighting = latest.single { it.id == fixture.lighting.id }.let { lighting ->
            lighting.copy(actions = lighting.actions + IrRemoteAction(UUID.randomUUID().toString(),
                "別画面で登録した照明 ${UUID.randomUUID()}", lighting.actions.first().signal))
        }
        fixture.store.save(latest.map { if (it.id == fixture.lighting.id) fixture.expectedLighting else it }, expected = latest)
        commitRegistration(learning)
        waitUntil("56種類の赤外線ボタンが登録されませんでした。") {
            fixture.currentTv().actions.size == 56
        }
        val registered = fixture.currentTv()
        assertEquals("TVの型番レイアウトが登録されませんでした。", RemoteModel.SONY_RMF_TX400J.id,
            registered.remoteModelId)
        assertEquals("動作確認済みの学習電源が置き換えられました。", fixture.power,
            registered.actions.single { it.id == fixture.power.id })
        assertEquals(SONY_TV_OPERATIONS.toSet(), registered.actions.map(::identifySonyTvAction).toSet())
        assertEquals(56, registered.actions.map(::identifySonyTvAction).distinct().size)
        assertEquals(1, registered.actions.count { identifySonyTvAction(it) == SonyTvOperation.POWER })
        val added = registered.actions.filterNot { it.id == fixture.power.id }
        assertEquals(55, added.size)
        assertTrue(added.all { it.signalSource == IrSignalSource.SONY_TV_COMPATIBLE })
        assertTrue(added.map { it.id }.toSet().size == 55)
        assertTrue(added.none { new -> (fixture.baseline + fixture.television + fixture.expectedLighting)
            .flatMap { it.actions }.any { it.id == new.id } })
        registered.actions.forEach { action ->
            // Preparation is pure; the optical transmitter is never called.
            assertEquals(40, phonePlaybackSignal(action, fixture.capabilities).frequencyKhz)
        }
        fixture.assertOtherDevicesPreserved()

        openRegistrationDialog(learning)
        commitRegistration(learning)
        instrumentation.waitForIdleSync()
        assertEquals("同じ登録を繰り返すと重複しました。", registered, fixture.currentTv())
        fixture.assertOtherDevicesPreserved()

        fixture.finish()
        val operation = fixture.open(learning = false)
        instrumentation.waitForIdleSync()
        assertOnlyDeviceButtons(operation, registered)
        onMain {
            assertFalse("操作画面に登録方法があります。", views(operation.window.decorView)
                .filterIsInstance<Spinner>().any { it.contentDescription?.toString() == "ボタンの登録方法" })
            assertFalse("操作画面に登録カードがあります。", visibleText(operation, CARD_TITLE))
            assertTrue("音声検索が赤外線ボタンとして表示されています。", sendButtons(operation).none {
                it.text.toString().contains("音声検索") || it.text.toString().contains("マイク")
            })
        }
        selectDevice(operation, fixture.expectedLighting)
        assertOnlyDeviceButtons(operation, fixture.expectedLighting)
        selectDevice(operation, registered)
        assertOnlyDeviceButtons(operation, registered)
        assertEquals(0, fixture.sendAttempts.get())
    }

    @Test
    fun cancelAndChangingSelectedDeviceCannotRegisterIntoAnotherDevice() = withFixtures { fixture ->
        val learning = fixture.open(learning = true)
        instrumentation.waitForIdleSync()
        val baseline = fixture.store.load()
        selectMethod(learning, COMPAT_METHOD)
        openRegistrationDialog(learning)
        onMain {
            val operation = popupSpinner(learning, OPERATION_DESCRIPTION)
            operation.setSelection(1)
        }
        closeRegistrationDialog(learning)
        assertEquals("ダイアログを取り消すとデータが変わりました。", baseline, fixture.store.load())
        selectMethod(learning, LEARN_METHOD)
        onMain {
            assertFalse(visibleText(learning, CARD_TITLE))
            assertTrue(views(learning.window.decorView).single { it.tag == "remote-learning-next" }.isShown)
            assertFalse("登録方式の切替後は登録内容の確認から再開します。", button(learning, "信号を取得").isShown)
        }
        assertEquals("登録方式の切替だけでデータが変わりました。", baseline, fixture.store.load())

        selectMethod(learning, COMPAT_METHOD)
        openRegistrationDialog(learning)
        // Simulate a delayed dialog callback after the underlying device selection changed.
        selectDevice(learning, fixture.lighting)
        commitRegistration(learning)
        assertEquals("古いダイアログから別の機器へ登録されました。", baseline, fixture.store.load())
        closeRegistrationDialog(learning)
        onMain {
            assertFalse("照明へ切り替えてもSONY登録カードが残っています。", visibleText(learning, CARD_TITLE))
        }
        fixture.assertOtherDevicesPreserved()
        assertEquals(0, fixture.sendAttempts.get())
    }

    private inner class Fixture(
        val store: InfraredRemoteStore,
        val baseline: List<IrRemoteDevice>,
        val television: IrRemoteDevice,
        val lighting: IrRemoteDevice,
        val power: IrRemoteAction,
        val capabilities: PhoneIrCapabilities,
    ) {
        var activity: InfraredRemotesActivity? = null
        var expectedLighting = lighting
        val sendAttempts = AtomicInteger()
        fun open(learning: Boolean): InfraredRemotesActivity = openActivity(learning).also { opened ->
            activity = opened
            onMain {
                val fake: (RemoSignal) -> Unit = {
                    sendAttempts.incrementAndGet()
                    throw AssertionError("Registration tests must not attempt infrared transmission.")
                }
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply {
                    isAccessible = true
                    set(opened, fake)
                }
            }
        }
        fun finish() {
            activity?.let { onMain { closeRegistrationDialogOnMain(it); it.finish() } }
            activity = null
            instrumentation.waitForIdleSync()
        }
        fun currentTv() = store.load().single { it.id == television.id }
        fun assertOtherDevicesPreserved() {
            val current = store.load()
            assertEquals(expectedLighting, current.single { it.id == lighting.id })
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
        val power = IrRemoteAction(UUID.randomUUID().toString(), "確認済み学習電源 $marker",
            sonyTvSignal(SonyTvOperation.POWER).copy(freq = 39), IrPlaybackMode.SHORT_PRESS)
        assertEquals(SonyTvOperation.POWER, identifySonyTvAction(power))
        val television = IrRemoteDevice(UUID.randomUUID().toString(), "SONY登録TV $marker", "テレビ", listOf(power))
        val lighting = IrRemoteDevice(UUID.randomUUID().toString(), "別機器の照明 $marker", "照明",
            listOf(IrRemoteAction(UUID.randomUUID().toString(), "照明だけの操作 $marker",
                RemoSignal("us", 38, listOf(9000, 4500, 560, 560, 560, 1690, 560)))))
        val fixtures = listOf(television, lighting)
        val fixtureIds = fixtures.mapTo(HashSet()) { it.id }
        val baseline = store.load()
        val capabilities = PhoneInfraredSender(target).capabilities()
        assertTrue("この端末で40 kHzの互換信号を検証できません。", capabilities.hasEmitter &&
            capabilities.problem == null && capabilities.carrierRangesHz.any { 40_000 in it })
        val fixture = Fixture(store, baseline, television, lighting, power, capabilities)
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
                { assertEquals("登録テストが赤外線送信を試みました。", 0, fixture.sendAttempts.get()) },
                {
                    // Remove only this test's UUIDs from the latest document, preserving user edits.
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

    private fun openActivity(learning: Boolean) = instrumentation.startActivitySync(
        (if (learning) InfraredRemotesActivity.learningIntent(instrumentation.targetContext)
        else InfraredRemotesActivity.operationIntent(instrumentation.targetContext))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    ) as InfraredRemotesActivity

    private fun assertOnlyDeviceButtons(activity: Activity, device: IrRemoteDevice) = onMain {
        val sends = sendButtons(activity)
        val expected = device.actions.map { "${device.name}の${it.name}をスマホから送信" }
        val actual = sends.map { it.contentDescription.toString() }
        if (device.remoteModelId == RemoteModel.SONY_RMF_TX400J.id) {
            // The model follows the physical handset's placement and short visual labels. Binding
            // is still to every saved action; exact photo placement has its own layout QA test.
            assertEquals(expected.size, actual.size)
            assertEquals(expected.toSet(), actual.toSet())
        } else {
            assertEquals(expected, actual)
            assertEquals(device.actions.map { it.name }, sends.map { it.text.toString() })
        }
    }

    private fun selectDevice(activity: Activity, device: IrRemoteDevice) {
        onMain {
            val choice = deviceSpinner(activity)
            choice.setSelection((0 until choice.count).single {
                choice.getItemAtPosition(it).toString() == "${device.name}（${device.category}）"
            })
        }
        instrumentation.waitForIdleSync()
        waitUntil("機器の選択が切り替わりませんでした。") {
            onMain { deviceSpinner(activity).selectedItem.toString() == "${device.name}（${device.category}）" }
        }
    }
    private fun selectMethod(activity: Activity, label: String) {
        onMain {
            val choice = methodSpinner(activity)
            choice.setSelection((0 until choice.count).single { choice.getItemAtPosition(it).toString() == label })
        }
        instrumentation.waitForIdleSync()
    }
    private fun openRegistrationDialog(activity: Activity) {
        onMain { val add = button(activity, ADD_BUTTON); assertTrue(add.isEnabled && add.isShown); assertTrue(add.performClick()) }
        instrumentation.waitForIdleSync()
    }
    private fun commitRegistration(activity: Activity) {
        onMain { assertTrue(popupViews(activity).filterIsInstance<Button>().single { it.text.toString() == "登録" }.performClick()) }
        instrumentation.waitForIdleSync()
    }
    private fun closeRegistrationDialog(activity: Activity) {
        onMain { closeRegistrationDialogOnMain(activity) }
        instrumentation.waitForIdleSync()
    }
    private fun closeRegistrationDialogOnMain(activity: Activity) {
        popupViews(activity).filterIsInstance<Button>().firstOrNull {
            it.text.toString() == "キャンセル" && it.isShown
        }?.performClick()
    }
    private fun deviceSpinner(activity: Activity) = views(activity.window.decorView).filterIsInstance<Spinner>()
        .single { it.contentDescription?.toString() == "操作する機器" }
    private fun methodSpinner(activity: Activity) = views(activity.window.decorView).filterIsInstance<Spinner>()
        .single { it.contentDescription?.toString() == "ボタンの登録方法" }
    private fun button(activity: Activity, label: String) = views(activity.window.decorView).filterIsInstance<Button>()
        .single { it.text.toString() == label }
    private fun sendButtons(activity: Activity) = views(activity.window.decorView).filterIsInstance<Button>()
        .filter { it.contentDescription?.toString()?.endsWith("をスマホから送信") == true }
    private fun visibleText(activity: Activity, label: String) = views(activity.window.decorView).filterIsInstance<TextView>()
        .any { it.isShown && it.text.toString() == label }
    private fun popupSpinner(activity: Activity, description: String) = popupViews(activity).filterIsInstance<Spinner>()
        .single { it.contentDescription?.toString() == description }
    private fun popupViews(activity: Activity) = WindowInspector.getGlobalWindowViews()
        .filterNot { it === activity.window.decorView }.flatMap(::views)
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
        const val CARD_TITLE = "SONYテレビ（RMF-TX400J系）のボタンを登録"
        const val ADD_BUTTON = "SONYテレビの互換ボタンを登録"
        const val COMPAT_METHOD = "対応リモコンから登録（Remo不要）"
        const val LEARN_METHOD = "Remoで学習して登録"
        const val OPERATION_DESCRIPTION = "登録するSONYテレビの操作"
        const val BATCH = "赤外線ボタンをまとめて登録（56種類）"
    }
}
