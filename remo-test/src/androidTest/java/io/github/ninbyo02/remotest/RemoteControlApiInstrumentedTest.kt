package io.github.ninbyo02.remotest

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android stores, fake-only IR ports. This suite never opens Remo, TV, or microphone I/O. */
@RunWith(AndroidJUnit4::class)
class RemoteControlApiInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun dynamicCatalogSavedSignalSemanticsAndIdempotentPressesKeepExplicitDeviceBoundaries() = withFixture { f ->
        val api = f.api()
        val initial = api.catalog()
        assertEquals(RemoteControlStatus.OK, initial.status)
        val unknown = initial.devices.single { it.id == f.generic.id }
        assertEquals("fixture-unknown-${f.generic.id}", unknown.remoteModelId)
        val temperatureUp = unknown.actions.single { it.id == f.generic.actions.first().id }
        assertEquals("温度UP", temperatureUp.name)
        assertEquals(RemoteControlSemanticKind.UNKNOWN, temperatureUp.semantic.kind)
        assertNull("名前だけで相対温度操作を作りました。", temperatureUp.semantic.acState)
        assertEquals(temperatureUp.name, temperatureUp.displayName)
        assertEquals(unknown.revision, temperatureUp.deviceRevision)
        assertFalse(unknown.supportsAcState)

        val added = IrRemoteDevice(id(), "後から追加した未知の家電", "その他",
            listOf(IrRemoteAction(id(), "新規の保存操作", f.raw, IrPlaybackMode.ORIGINAL)), "another-unknown-model")
        f.add(added)
        assertEquals("API生成時の機器一覧に固定されました。", added.name,
            api.catalog().devices.single { it.id == added.id }.name)
        assertEquals(0, f.sender.calls.get())

        val cross = api.press(f.generic.id, f.ac.actions.first().id, requestId(), unknown.revision)
        assertFalse(cross.emitted)
        assertFalse(cross.ok)
        assertEquals(0, f.sender.calls.get())
        val request = requestId()
        val first = api.press(f.generic.id, temperatureUp.id, request, unknown.revision)
        assertTrue(first.ok && first.emitted)
        assertFalse(first.applianceStateConfirmed)
        assertEquals(listOf(f.raw), f.sender.signals.toList())
        val duplicate = f.api().press(f.generic.id, temperatureUp.id, request, unknown.revision)
        assertTrue(duplicate.replayed)
        assertEquals("同requestIdで保存信号を再送しました。", 1, f.sender.calls.get())
        val conflict = api.press(f.generic.id, f.generic.actions[1].id, request, unknown.revision)
        assertEquals(RemoteControlStatus.CONFLICT, conflict.status)
        assertFalse(conflict.emitted)
        val issuedAt = SystemClock.elapsedRealtime()
        val laterApi = f.api(RemoteControlCoordinator { issuedAt + 16 * 60 * 1000L })
        val expired = laterApi.press(f.generic.id, temperatureUp.id,
            newRemoteControlRequestId(issuedAt), unknown.revision)
        assertEquals(RemoteControlStatus.REJECTED, expired.status)
        assertFalse(expired.emitted)
        assertEquals(1, f.sender.calls.get())
        assertEquals(f.generic, f.current(f.generic.id))
        f.assertPreserved()
    }

    @Test
    fun typedHalfDegreeSettingsPersistPhoneHistoryAndFailedRequestsNeverRetry() = withFixture { f ->
        val api = f.api()
        val device = api.catalog().devices.single { it.id == f.ac.id }
        assertTrue(device.supportsAcState)
        val fixed = device.actions.single { it.id == f.fixed.id }
        assertEquals(RemoteControlSemanticKind.FIXED_STATE, fixed.semantic.kind)
        assertEquals(f.fixedState, fixed.semantic.acState)
        val desired = ToshibaAcState(true, ToshibaAcMode.COOL, 26.5, ToshibaAcFan.AUTO)
        val request = requestId()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        f.sender.entered.set(entered); f.sender.gate.set(gate)
        val pending = f.submit { api.setAcState(f.ac.id, desired, request, device.revision) }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        val inFlightDuplicate = api.setAcState(f.ac.id, desired, request, device.revision)
        assertEquals(RemoteControlStatus.INDETERMINATE, inFlightDuplicate.status)
        assertTrue(inFlightDuplicate.replayed)
        assertEquals("処理中の同requestIdを再送しました。", 1, f.sender.calls.get())
        gate.countDown()
        val result = pending.get(4, TimeUnit.SECONDS)
        f.sender.entered.set(null); f.sender.gate.set(null)
        assertTrue(result.ok && result.emitted)
        assertFalse(result.applianceStateConfirmed)
        assertEquals(toshibaAcSignal(desired), f.sender.signals.single())
        assertEquals(ToshibaAcSavedState(desired, desired), f.states.get(f.ac.id))
        api.setAcState(f.ac.id, desired, request, device.revision)
        assertEquals("状態設定の再送を抑止できません。", 1, f.sender.calls.get())

        val failureRequest = requestId()
        f.sender.failNext.set(true)
        val failed = api.setAcState(f.ac.id, desired.copy(temperatureC = 27.0), failureRequest, device.revision)
        assertFalse(failed.ok)
        assertFalse(failed.applianceStateConfirmed)
        assertEquals("失敗した送信を成功履歴にしました。", desired, f.states.get(f.ac.id).lastSent)
        val calls = f.sender.calls.get()
        val replay = f.api().setAcState(f.ac.id, desired.copy(temperatureC = 27.0), failureRequest, device.revision)
        assertTrue(replay.replayed)
        assertEquals(calls, f.sender.calls.get())
        assertEquals(desired, f.states.get(f.ac.id).lastSent)
        assertEquals(ToshibaAcAuxSavedState(), f.auxiliary.get(f.ac.id))
        f.assertPreserved()
    }

    @Test
    fun staleCatalogWaitingTargetChangesAndCancellationRejectBeforeAnyTransmission() = withFixture { f ->
        val api = f.api()
        val original = f.current(f.generic.id)
        val revision = api.catalog().devices.single { it.id == original.id }.revision
        val changed = original.copy(actions = original.actions.mapIndexed { index, action ->
            if (index == 0) action.copy(signal = action.signal.copy(data = listOf(9000, 4500, 560, 1690, 560))) else action
        })
        f.replace(changed)
        val stale = api.press(original.id, original.actions[0].id, requestId(), revision)
        assertEquals(RemoteControlStatus.CONFLICT, stale.status)
        assertFalse(stale.emitted)
        assertEquals(0, f.sender.calls.get())
        f.replace(original)

        val loaded = CountDownLatch(1)
        f.afterLoad.set { loaded.countDown() }
        val delayed = synchronized(f.coordinator.transmissionLock) {
            val request = f.submit { api.press(original.id, original.actions[0].id, requestId(), revision) }
            assertTrue("APIの最初の対象読込を確認できません。", loaded.await(3, TimeUnit.SECONDS))
            f.replace(changed)
            request
        }
        val altered = delayed.get(4, TimeUnit.SECONDS)
        assertFalse(altered.ok || altered.emitted)
        assertEquals("lock待機中に置換した信号を送信しました。", 0, f.sender.calls.get())
        f.replace(original)

        val loadedForCancel = CountDownLatch(1)
        f.afterLoad.set { loadedForCancel.countDown() }
        val cancelled = synchronized(f.coordinator.transmissionLock) {
            val request = f.submit { api.press(original.id, original.actions[0].id, requestId(), revision) }
            assertTrue(loadedForCancel.await(3, TimeUnit.SECONDS))
            f.requestValid.set(false)
            request
        }
        val cancellation = cancelled.get(4, TimeUnit.SECONDS)
        assertFalse(cancellation.ok || cancellation.emitted)
        assertEquals("取消後の待機要求を送信しました。", 0, f.sender.calls.get())
        f.requestValid.set(true)
        assertTrue(api.press(original.id, original.actions[0].id, requestId(), revision).ok)
        assertEquals(1, f.sender.calls.get())
        f.assertPreserved()
    }

    @Test
    fun activityApiAndExclusiveHoldOrVoiceSessionsUseTheSameFakeOnlyArbiter() = withFixture { f ->
        val shared = RemoteControlCoordinator.shared
        val api = f.api(shared)
        val activity = f.open()
        val first = f.generic.actions.first()
        val revision = remoteControlDeviceRevision(f.generic)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        f.sender.entered.set(entered); f.sender.gate.set(gate)
        onMain { actionButton(activity, first).performClick() }
        assertTrue("UIから共通APIへの模擬送信が始まりません。", entered.await(3, TimeUnit.SECONDS))
        val other = api.press(f.generic.id, f.generic.actions[1].id, requestId(), revision)
        assertEquals(RemoteControlStatus.BUSY, other.status)
        assertFalse(other.emitted)
        val probe = Any()
        val probeAcquired = shared.tryBeginExclusiveSession(probe)
        if (probeAcquired) shared.endExclusiveSession(probe)
        assertFalse("UI送信中に長押し/音声の占有を開始しました。", probeAcquired)
        gate.countDown()
        waitUntil("UIの模擬送信が終了しません。") { f.sender.active.get() == 0 && !onMain { activityBusy(activity) } }
        f.sender.entered.set(null); f.sender.gate.set(null)
        assertEquals(1, f.sender.calls.get())
        assertEquals(f.raw, f.sender.signals.single())

        // Both long press and TV voice use this exact session mechanism. No transport/source starts.
        repeat(2) {
            val owner = Any()
            f.acquire(shared, owner)
            val blocked = api.press(f.generic.id, first.id, requestId(), revision)
            assertEquals(RemoteControlStatus.BUSY, blocked.status)
            onMain { actionButton(activity, first).performClick() }
            waitUntil("占有中のUI要求が終了しません。") { !onMain { activityBusy(activity) } }
            assertEquals("占有中に別入口から赤外線を送りました。", 1, f.sender.calls.get())
            f.release(shared, owner)
        }
        assertTrue(api.press(f.generic.id, first.id, requestId(), revision).ok)
        assertEquals(2, f.sender.calls.get())
        assertEquals(1, f.sender.maxConcurrent.get())
        f.assertPreserved()
    }

    private class FakeSender {
        val calls = AtomicInteger(); val active = AtomicInteger(); val maxConcurrent = AtomicInteger()
        val signals = CopyOnWriteArrayList<RemoSignal>()
        val entered = AtomicReference<CountDownLatch?>(null)
        val gate = AtomicReference<CountDownLatch?>(null)
        val failNext = AtomicBoolean(false)
        fun send(signal: RemoSignal) {
            calls.incrementAndGet()
            val concurrent = active.incrementAndGet()
            maxConcurrent.updateAndGet { maxOf(it, concurrent) }
            try {
                entered.get()?.countDown()
                check(gate.get()?.await(4, TimeUnit.SECONDS) != false)
                if (failNext.getAndSet(false)) throw IOException("fixture-only transmitter failure")
                signals += signal.copy(data = signal.data.toList())
            } finally { active.decrementAndGet() }
        }
    }

    private inner class Fixture(val context: Context) {
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val statePreferences = context.getSharedPreferences(ToshibaAcStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val auxPreferences = context.getSharedPreferences(ToshibaAcAuxStateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val states = ToshibaAcStateStore(context)
        val auxiliary = ToshibaAcAuxStateStore(context)
        val baseline = store.load()
        val mainBefore = statePreferences.all.toMap()
        val auxiliaryBefore = auxPreferences.all.toMap()
        val ordinaryBefore = preferences.all - InfraredRemoteStore.STORAGE_KEY - SELECTION_KEY
        val hadSelection = preferences.contains(SELECTION_KEY)
        val selection = preferences.getString(SELECTION_KEY, null)
        val raw = RemoSignal("us", 38, listOf(9000, 4500, 560, 560, 560, 1690, 560))
        val generic = IrRemoteDevice(id(), "API未知機器 ${id()}", "その他", listOf(
            IrRemoteAction(id(), "温度UP", raw, IrPlaybackMode.ORIGINAL),
            IrRemoteAction(id(), "別の保存操作", raw.copy(data = listOf(9000, 4500, 560, 1690, 560)), IrPlaybackMode.ORIGINAL),
        )).let { it.copy(remoteModelId = "fixture-unknown-${it.id}") }
        val fixedState = ToshibaAcState(true, ToshibaAcMode.HEAT, 22.0, ToshibaAcFan.LOW)
        val fixed = IrRemoteAction(id(), "温度UP（過去の固定信号）", toshibaAcSignal(fixedState), IrPlaybackMode.ORIGINAL)
        val ac = IrRemoteDevice(id(), "API半度AC ${id()}", "エアコン", listOf(fixed), RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val ids = mutableSetOf(generic.id, ac.id)
        val sender = FakeSender()
        val capabilities = PhoneIrCapabilities(true, listOf(38_000..38_000, 40_000..40_000))
        val requestValid = AtomicBoolean(true)
        val afterLoad = AtomicReference<(() -> Unit)?>(null)
        val coordinator = RemoteControlCoordinator()
        val executor = Executors.newCachedThreadPool()
        val futures = mutableListOf<Future<RemoteControlResult>>()
        val owners = mutableListOf<Pair<RemoteControlCoordinator, Any>>()
        var activity: InfraredRemotesActivity? = null

        fun api(arbiter: RemoteControlCoordinator = coordinator) = RemoteControlApi(RemoteControlPorts(
            loadDevices = { store.load().also { afterLoad.getAndSet(null)?.invoke() } },
            capabilities = { capabilities }, transmit = sender::send,
            loadAcState = states::get, saveAcState = states::save,
            loadAcAuxState = auxiliary::get, saveAcAuxState = auxiliary::save,
            isRequestValid = requestValid::get,
        ), arbiter)
        fun current(deviceId: String) = store.load().single { it.id == deviceId }
        fun add(device: IrRemoteDevice) {
            ids += device.id
            val current = store.load()
            store.save(current + device, expected = current)
        }
        fun replace(device: IrRemoteDevice) {
            val current = store.load()
            store.save(current.map { if (it.id == device.id) device else it }, expected = current)
        }
        fun submit(work: () -> RemoteControlResult): Future<RemoteControlResult> =
            executor.submit<RemoteControlResult> { work() }.also { futures += it }
        fun acquire(arbiter: RemoteControlCoordinator, owner: Any) {
            assertTrue(arbiter.tryBeginExclusiveSession(owner)); owners += arbiter to owner
        }
        fun release(arbiter: RemoteControlCoordinator, owner: Any) {
            arbiter.endExclusiveSession(owner); owners.removeAll { it.first === arbiter && it.second === owner }
        }
        fun open(): InfraredRemotesActivity {
            val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
            val callback = ActivityLifecycleCallback { created, stage ->
                if (created is InfraredRemotesActivity && stage == Stage.CREATED) {
                    fun field(name: String, value: Any) = InfraredRemotesActivity::class.java.getDeclaredField(name).apply {
                        isAccessible = true; set(created, value)
                    }
                    val fake: (RemoSignal) -> Unit = sender::send
                    field("transmitSignal", fake)
                    field("phoneCapabilities", capabilities); field("emitterAvailable", true)
                    InfraredRemotesActivity::class.java.getDeclaredMethod("updateEnabled").apply { isAccessible = true }.invoke(created)
                }
            }
            lifecycle.addLifecycleCallback(callback)
            val opened = try {
                instrumentation.startActivitySync(InfraredRemotesActivity.operationIntent(context)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity
            } finally { lifecycle.removeLifecycleCallback(callback) }
            activity = opened; instrumentation.waitForIdleSync()
            waitUntil("API試験の操作画面を表示できません。") { onMain { opened.hasWindowFocus() && actionButton(opened, generic.actions.first()).width > 0 } }
            return opened
        }
        fun assertPreserved() {
            assertEquals(baseline, store.load().filterNot { it.id in ids })
            assertEquals(ordinaryBefore, preferences.all - InfraredRemoteStore.STORAGE_KEY - SELECTION_KEY)
            assertEquals(mainBefore, statePreferences.all.filterKeys { it !in ids })
            assertEquals(auxiliaryBefore, auxPreferences.all.filterKeys { it !in ids })
            assertEquals("APIがUIの選択先を変更しました。", generic.id, preferences.getString(SELECTION_KEY, null))
        }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val f = Fixture(instrumentation.targetContext)
        var failure: Throwable? = null
        try {
            f.store.save(f.baseline + f.generic + f.ac, expected = f.baseline)
            check(f.preferences.edit().putString(SELECTION_KEY, f.generic.id).commit())
            test(f)
        } catch (error: Throwable) { failure = error; throw error }
        finally {
            val cleanups = listOf<() -> Unit>(
                { f.requestValid.set(false); f.sender.gate.get()?.countDown(); f.owners.toList().forEach { f.release(it.first, it.second) }
                    f.activity?.let { onMain { it.finish() } }; instrumentation.waitForIdleSync()
                    f.executor.shutdownNow(); check(f.executor.awaitTermination(5, TimeUnit.SECONDS))
                    waitUntil("API模擬送信が終了しません。") { f.sender.active.get() == 0 } },
                { val current = f.store.load(); val remaining = current.filterNot { it.id in f.ids }; if (remaining != current) f.store.save(remaining, expected = current) },
                { if (f.preferences.getString(SELECTION_KEY, null) in f.ids) {
                    val editor = f.preferences.edit(); if (f.hadSelection) editor.putString(SELECTION_KEY, f.selection) else editor.remove(SELECTION_KEY)
                    check(editor.commit())
                } },
                { check(f.statePreferences.edit().apply { f.ids.forEach(::remove) }.commit()); assertEquals(f.mainBefore, f.statePreferences.all) },
                { check(f.auxPreferences.edit().apply { f.ids.forEach(::remove) }.commit()); assertEquals(f.auxiliaryBefore, f.auxPreferences.all) },
            )
            var cleanupFailure: Throwable? = null
            cleanups.forEach { runCatching(it).exceptionOrNull()?.let { error ->
                if (cleanupFailure == null) cleanupFailure = error else cleanupFailure?.addSuppressed(error)
            } }
            cleanupFailure?.let { if (failure == null) throw it else failure?.addSuppressed(it) }
        }
    }

    private fun actionButton(activity: InfraredRemotesActivity, action: IrRemoteAction): Button =
        views(activity.window.decorView).filterIsInstance<Button>().single { it.tag == "remote-action:${action.id}" }
    private fun activityBusy(activity: InfraredRemotesActivity): Boolean = InfraredRemotesActivity::class.java
        .getDeclaredField("busy").apply { isAccessible = true }.getBoolean(activity)
    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup)
        (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (!condition()) { if (SystemClock.elapsedRealtime() >= deadline) fail(message); SystemClock.sleep(15) }
    }
    private fun <T> onMain(work: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return work()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(work) }
        return checkNotNull(result).getOrThrow()
    }
    private fun id(): String = UUID.randomUUID().toString()
    private fun requestId(): String = newRemoteControlRequestId()
    private companion object { const val SELECTION_KEY = "selected_device_id" }
}
