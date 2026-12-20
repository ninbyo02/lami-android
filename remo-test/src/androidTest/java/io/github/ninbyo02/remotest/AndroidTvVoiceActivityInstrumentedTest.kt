package io.github.ninbyo02.remotest

import android.app.Activity
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.atv.AndroidTvVoiceActivity
import io.github.ninbyo02.lami.infrared.atv.AtvClientIdentity
import io.github.ninbyo02.lami.infrared.atv.AtvConnection
import io.github.ninbyo02.lami.infrared.atv.AtvConnectionStore
import io.github.ninbyo02.lami.infrared.atv.AtvIdentityStore
import io.github.ninbyo02.lami.infrared.atv.AtvPairing
import io.github.ninbyo02.lami.infrared.atv.AtvVoiceSource
import io.github.ninbyo02.lami.infrared.atv.AtvVoiceTransport
import io.github.ninbyo02.lami.infrared.sonyTvSignal
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real Activity and installation identity; fake TV/pairing/audio only. Never grants mic permission. */
@RunWith(AndroidJUnit4::class)
class AndroidTvVoiceActivityInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun explicitPairingSavesOnlyItsTargetAndLateCancelledFinishesCannotSave() = withFixture(paired = false) { f ->
        val successful = FakePairing(f.connection)
        f.nextPairings.add(successful)
        var activity = f.open(pairing = true)
        startPairing(activity)
        waitUntil("TVのペア設定コードを入力できません。") { onMain { button(activity, PAIR_FINISH).isEnabled } }
        onMain {
            input(activity, "TV画面のペア設定コード").setText("ABCDEF")
            assertTrue(button(activity, PAIR_FINISH).performClick())
        }
        waitUntil("ペア設定結果が保存されませんでした。") { f.connections.get(f.television.id) == f.connection }
        assertEquals(1, successful.startCalls.get()); assertEquals(1, successful.finishCalls.get())
        assertEquals("ABCDEF", successful.receivedCode)
        f.assertOtherSettingsPreserved()
        screenshot(activity, "atv-pairing-pane.png")
        f.finish()

        f.connections.remove(f.television.id)
        val late = FakePairing(f.connection, holdFinish = true)
        f.nextPairings.add(late)
        activity = f.open(pairing = true)
        startPairing(activity)
        waitUntil("ペア設定待機になりません。") { onMain { button(activity, PAIR_FINISH).isEnabled } }
        onMain {
            input(activity, "TV画面のペア設定コード").setText("ABCDEF")
            assertTrue(button(activity, PAIR_FINISH).performClick())
        }
        assertTrue(late.finishEntered.await(2, TimeUnit.SECONDS))
        onMain { assertTrue(button(activity, "ペア設定を中止").performClick()) }
        assertTrue(late.finishReturned.await(2, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
        assertNull("中止後に届いたペア設定が保存されました。", f.connections.get(f.television.id))
        assertTrue(late.closed.get())

        val differentTarget = FakePairing(f.connection, holdFinish = true)
        f.nextPairings.add(differentTarget)
        startPairing(activity)
        waitUntil("再度のペア設定待機になりません。") { onMain { button(activity, PAIR_FINISH).isEnabled } }
        onMain {
            input(activity, "TV画面のペア設定コード").setText("ABCDEF")
            button(activity, PAIR_FINISH).performClick()
        }
        assertTrue(differentTarget.finishEntered.await(2, TimeUnit.SECONDS))
        onMain { check(f.preferences.edit().putString(SELECTION_KEY, f.other.id).commit()) }
        assertTrue(differentTarget.finishReturned.await(2, TimeUnit.SECONDS))
        waitUntil("対象変更でペア設定画面が終了しません。") { activity.isFinishing || activity.isDestroyed }
        assertNull("別機器に切り替えた後、古い認証結果が保存されました。", f.connections.get(f.television.id))
        f.assertOtherSettingsPreserved()
    }

    @Test
    fun oneTapWaitsForTvThenSpeechSilenceStopsTheMicrophoneBeforeTvProcessing() = withFixture { f ->
        val activity = f.open()
        screenshot(activity, "atv-one-phrase-ready.png")
        val cancelledBeforeReady = FakeTransport(holdConnect = true)
        f.nextTransports.add(cancelledBeforeReady)
        tap(activity)
        assertTrue(cancelledBeforeReady.connectEntered.await(2, TimeUnit.SECONDS))
        assertTrue("TVの準備前にマイクが作られました。", f.sources.isEmpty())
        assertEquals("TVに接続しています…", status(activity))
        assertEquals("取り消す", onMain { speak(activity).text.toString() })
        click(activity)
        waitUntil("準備中の取消で接続が中止されません。") { cancelledBeforeReady.closed.get() && idle(activity) }
        cancelledBeforeReady.connectRelease.countDown()
        SystemClock.sleep(80)
        assertTrue(f.sources.isEmpty())
        assertEquals(0, cancelledBeforeReady.beginCalls.get())
        assertEquals(0, f.readyCues.get())

        val transport = FakeTransport(holdConnect = true, holdBegin = true, holdFinish = true)
        f.nextTransports.add(transport)
        tap(activity)
        assertTrue(transport.connectEntered.await(2, TimeUnit.SECONDS))
        assertTrue(f.sources.isEmpty())
        transport.connectRelease.countDown()
        assertTrue(transport.beginEntered.await(2, TimeUnit.SECONDS))
        waitUntil("接続後の音声準備中が表示されません。") {
            status(activity) == "TVに接続しました。音声入力を準備しています…"
        }
        assertTrue("TVが音声入力を受け付ける前に録音しました。", f.sources.isEmpty())
        assertEquals("音声準備中に録音開始の合図が鳴りました。", 0, f.readyCues.get())
        transport.beginRelease.countDown()
        waitUntil("準備後に偽マイクの録音が始まりません。") { f.sources.singleOrNull()?.started?.get() == true }
        waitUntil("録音準備完了が表示されません。") { status(activity).contains("話してください") && f.readyCues.get() == 1 }
        // ACTION_UP completed the original click. Touch cancellation outside a subsequent
        // activation does not cancel a one-tap session or act like a held microphone release.
        dispatch(activity, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL)
        assertFalse(transport.closed.get())
        waitUntil("音声が送信されません。") { transport.audio.isNotEmpty() }
        val source = f.sources.single()
        screenshot(activity, "atv-one-phrase-listening.png")
        source.silence.set(true)
        assertTrue("話し終わってもTV処理へ移りません。", transport.finishEntered.await(3, TimeUnit.SECONDS))
        waitUntil("TV処理中の状況が表示されません。") { status(activity) == "TVで音声を処理しています…" }
        assertTrue(source.stopped.get())
        assertTrue("TV処理中もマイクが開いています。", source.closed.get())
        assertEquals("取り消す", onMain { speak(activity).text.toString() })
        assertTrue(enabled(activity))
        screenshot(activity, "atv-one-phrase-processing.png")
        transport.finishRelease.countDown()
        waitUntil("TV処理後も音声入力が終了しません。") { transport.closed.get() && idle(activity) }
        assertEquals(1, transport.connectCalls.get()); assertEquals(1, transport.beginCalls.get())
        assertEquals(1, transport.finishCalls.get())
        assertEquals(1, transport.endCalls.get())
        assertTrue(transport.audio.isNotEmpty())
        assertTrue(transport.audio.all { it.size == 20 * 1024 })
        val endedCount = transport.audio.size
        SystemClock.sleep(100)
        assertEquals("終了後に音声が再送されました。", endedCount, transport.audio.size)
        assertEquals(0, transport.audioAfterClose.get())
        assertEquals(2, f.transports.size)
        f.assertOtherSettingsPreserved()
    }

    @Test
    fun cancellationFocusLeavingAndPermissionDenialNeverRestartCapture() = withFixture { f ->
        var activity = f.open()
        f.permission.set(false)
        onMain {
            refresh(activity)
            assertFalse(speak(activity).isEnabled)
            assertTrue(button(activity, "マイクの利用を許可").isShown)
            // Deliberate direct activation checks the Activity's permission guard as well.
            speak(activity).performClick()
        }
        SystemClock.sleep(80)
        assertTrue(f.sources.isEmpty()); assertTrue(f.transports.isEmpty())
        f.permission.set(true)
        onMain {
            activity.onRequestPermissionsResult(504, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(PackageManager.PERMISSION_GRANTED))
        }
        SystemClock.sleep(80)
        assertTrue("権限の許可だけで録音が始まりました。", f.sources.isEmpty())
        assertTrue(f.transports.isEmpty())

        for (cancel in listOf("tap", "keyboard", "focus", "processing")) {
            val transport = FakeTransport()
            f.nextTransports.add(transport)
            if (cancel == "keyboard") keyboardClick(activity) else click(activity)
            waitUntil("偽録音が開始しません。") { f.sources.lastOrNull()?.started?.get() == true && transport.isVoiceActive }
            val source = f.sources.last()
            when (cancel) {
                "tap" -> onMain {
                    // Repeated accessibility/click activations cancel the same busy session.
                    speak(activity).performClick(); speak(activity).performClick()
                }
                "keyboard" -> keyboardClick(activity)
                "focus" -> onMain { activity.onWindowFocusChanged(false) }
                "processing" -> {
                    transport.holdFinish.set(true)
                    waitUntil("発話を検出する前に無音へ切り替わりました。") { source.reads.get() >= 20 }
                    source.silence.set(true)
                    assertTrue(transport.finishEntered.await(3, TimeUnit.SECONDS))
                    waitUntil("取消前にTV処理中になりません。") { status(activity) == "TVで音声を処理しています…" }
                    onMain { speak(activity).performClick(); speak(activity).performClick() }
                }
            }
            waitUntil("$cancel で録音と接続が止まりません。") { source.closed.get() && transport.closed.get() && idle(activity) }
            onMain { activity.onWindowFocusChanged(true) }
            val calls = transport.audio.size
            SystemClock.sleep(70)
            assertEquals("$cancel 後に音声送信が再開しました。", calls, transport.audio.size)
            assertEquals(0, transport.endCalls.get()) // Cancellation discards rather than completes.
            assertEquals(0, transport.audioAfterClose.get())
        }

        val selectionTransport = FakeTransport()
        f.nextTransports.add(selectionTransport)
        click(activity)
        waitUntil("対象変更前に偽録音が始まりません。") { selectionTransport.isVoiceActive && f.sources.last().started.get() }
        val selectionSource = f.sources.last()
        onMain { check(f.preferences.edit().putString(SELECTION_KEY, f.other.id).commit()) }
        waitUntil("機器変更で録音が停止しません。") { selectionSource.closed.get() && selectionTransport.closed.get() }
        waitUntil("機器変更で音声画面が終了しません。") { activity.isFinishing || activity.isDestroyed }
        f.finish()
        onMain { check(f.preferences.edit().putString(SELECTION_KEY, f.television.id).commit()) }
        activity = f.open()
        val finishTransport = FakeTransport()
        f.nextTransports.add(finishTransport)
        click(activity)
        waitUntil("画面終了前に偽録音が始まりません。") { finishTransport.isVoiceActive && f.sources.last().started.get() }
        val finishSource = f.sources.last()
        f.finish()
        waitUntil("画面終了で録音が停止しません。") { finishSource.closed.get() && finishTransport.closed.get() }
        f.assertOtherSettingsPreserved()
    }

    @Test
    fun directMicrophoneEntryStartsOnceAndFocusOrRecreationCannotReplayItsGesture() = withFixture { f ->
        val transport = FakeTransport(holdConnect = true, holdBegin = true)
        f.nextTransports.add(transport)
        var activity = f.open(autoStart = true)
        assertTrue("リモコンからの起動だけで接続を開始しません。", transport.connectEntered.await(2, TimeUnit.SECONDS))
        assertTrue(f.sources.isEmpty())
        assertEquals(1, f.transportRequests.get())
        onMain { activity.onWindowFocusChanged(true); activity.onWindowFocusChanged(true) }
        assertEquals(1, transport.connectCalls.get())
        transport.connectRelease.countDown()
        assertTrue(transport.beginEntered.await(2, TimeUnit.SECONDS))
        assertTrue("TVの開始前に録音しました。", f.sources.isEmpty())
        assertEquals(0, f.readyCues.get())
        transport.beginRelease.countDown()
        waitUntil("直接起動後に偽マイクが開始しません。") { f.sources.singleOrNull()?.started?.get() == true }
        waitUntil("直接起動後の合図が鳴りません。") { f.readyCues.get() == 1 }
        click(activity)
        waitUntil("直接起動の取消が完了しません。") { transport.closed.get() && idle(activity) }
        onMain { activity.onWindowFocusChanged(false); activity.onWindowFocusChanged(true) }
        instrumentation.waitForIdleSync()
        assertEquals(1, f.transportRequests.get())

        activity = f.recreate(activity)
        SystemClock.sleep(100)
        assertEquals("画面の再作成だけで音声入力が再開しました。", 1, f.transportRequests.get())
        assertEquals(1, f.sources.size)
        assertEquals(1, f.readyCues.get())
        assertTrue(idle(activity))
        f.assertOtherSettingsPreserved()
    }

    @Test
    fun permissionResultContinuesOnlyTheExplicitDirectEntryOnceAndLeavingOrDenialConsumesIt() = withFixture { f ->
        f.permission.set(false)
        var activity = f.open(autoStart = true)
        waitUntil("直接起動でマイク許可を要求しません。") { f.permissionRequests.get() == 1 }
        assertEquals(0, f.transportRequests.get())
        assertTrue(f.sources.isEmpty())
        val transport = FakeTransport()
        f.nextTransports.add(transport)
        // A translucent permission Activity may cause a leave hint and pause without stopping
        // this screen. Preserve the explicit request, but never start while it is paused.
        onMain { lifecycle(activity, "onUserLeaveHint"); lifecycle(activity, "onPause") }
        f.permission.set(true)
        onMain { microphoneResult(activity, granted = true) }
        instrumentation.waitForIdleSync()
        assertEquals("許可結果だけで非表示中に音声入力を開始しました。", 0, f.transportRequests.get())
        onMain { lifecycle(activity, "onResume"); activity.onWindowFocusChanged(true) }
        waitUntil("直接要求の許可後に音声入力を開始しません。") { f.sources.singleOrNull()?.started?.get() == true }
        click(activity)
        waitUntil("許可後の取消が完了しません。") { transport.closed.get() && idle(activity) }
        onMain { microphoneResult(activity, granted = true); activity.onWindowFocusChanged(true) }
        instrumentation.waitForIdleSync()
        assertEquals("同じ許可結果を再処理して音声を開始しました。", 1, f.transportRequests.get())
        f.finish()

        f.permission.set(false)
        activity = f.open(autoStart = true)
        waitUntil("次の直接起動でマイク許可を要求しません。") { f.permissionRequests.get() == 2 }
        onMain { microphoneResult(activity, granted = false) }
        f.permission.set(true)
        onMain { microphoneResult(activity, granted = true); activity.onWindowFocusChanged(true) }
        instrumentation.waitForIdleSync()
        assertEquals("拒否済みの要求が後の許可で復活しました。", 1, f.transportRequests.get())
        f.finish()

        f.permission.set(false)
        activity = f.open(autoStart = true)
        waitUntil("離脱ケースでマイク許可を要求しません。") { f.permissionRequests.get() == 3 }
        onMain { lifecycle(activity, "onUserLeaveHint"); lifecycle(activity, "onPause"); lifecycle(activity, "onStop") }
        f.permission.set(true)
        onMain { microphoneResult(activity, granted = true); lifecycle(activity, "onResume"); activity.onWindowFocusChanged(true) }
        instrumentation.waitForIdleSync()
        assertEquals("離脱した要求が許可結果で復活しました。", 1, f.transportRequests.get())
        assertEquals(1, f.sources.size)
        f.assertOtherSettingsPreserved()
    }

    @Test
    fun missingPairingConsumesDirectEntryAndNeitherPairingNorLaterResumeStartsAudio() = withFixture(paired = false) { f ->
        var activity = f.open(autoStart = true)
        waitUntil("未登録の直接起動でペア設定案内が表示されません。") { status(activity).contains("まずAndroid TVとのペア設定") }
        assertEquals(0, f.transportRequests.get())
        assertEquals(0, f.permissionRequests.get())
        assertTrue(f.sources.isEmpty())
        f.connections.save(f.television.id, f.connection)
        onMain { lifecycle(activity, "onResume"); activity.onWindowFocusChanged(true) }
        instrumentation.waitForIdleSync()
        assertEquals("ペア登録後の再開だけで音声入力が始まりました。", 0, f.transportRequests.get())
        f.finish()

        activity = f.open(pairing = true, autoStart = true)
        instrumentation.waitForIdleSync()
        assertEquals("ペア設定画面で音声入力が始まりました。", 0, f.transportRequests.get())
        assertTrue(f.sources.isEmpty())
        f.assertOtherSettingsPreserved()
    }

    private inner class Fixture(
        val television: IrRemoteDevice,
        val other: IrRemoteDevice,
        val baseline: List<IrRemoteDevice>,
        val connectionBaseline: Map<String, *>,
    ) {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val connections = AtvConnectionStore(target)
        val connection = AtvConnection("127.0.0.1", "a".repeat(64))
        val permission = AtomicBoolean(true)
        val permissionRequests = AtomicInteger()
        val transportRequests = AtomicInteger()
        val readyCues = AtomicInteger()
        val sources = CopyOnWriteArrayList<FakeSource>()
        val transports = CopyOnWriteArrayList<FakeTransport>()
        val nextTransports = LinkedBlockingQueue<FakeTransport>()
        val nextPairings = LinkedBlockingQueue<FakePairing>()
        private var activity: AndroidTvVoiceActivity? = null
        private val identity by lazy { AtvIdentityStore(target).get() }
        fun open(pairing: Boolean = false, autoStart: Boolean = false): AndroidTvVoiceActivity {
            val intent = if (pairing) AndroidTvVoiceActivity.pairingIntent(target, television.id)
                else AndroidTvVoiceActivity.voiceIntent(target, television.id, autoStart)
            val callback = fixtureCallback()
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            val opened = try {
                instrumentation.startActivitySync(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as AndroidTvVoiceActivity
            } finally { monitor.removeLifecycleCallback(callback) }
            activity = opened
            instrumentation.waitForIdleSync()
            waitUntil("音声画面がフォーカスを取得しません。") { opened.hasWindowFocus() && !opened.isFinishing }
            return opened
        }
        fun recreate(previous: AndroidTvVoiceActivity): AndroidTvVoiceActivity {
            val recreated = java.util.concurrent.atomic.AtomicReference<AndroidTvVoiceActivity>()
            val callback = fixtureCallback { next -> if (next !== previous) recreated.set(next) }
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            try {
                onMain { previous.recreate() }
                waitUntil("音声画面を再作成できません。") { recreated.get()?.hasWindowFocus() == true }
                return checkNotNull(recreated.get()).also { activity = it }
            } finally { monitor.removeLifecycleCallback(callback) }
        }
        private fun fixtureCallback(onCreated: (AndroidTvVoiceActivity) -> Unit = {}) = ActivityLifecycleCallback { next, stage ->
            if (next is AndroidTvVoiceActivity && stage == Stage.CREATED) {
                installFakes(next)
                onCreated(next)
            }
        }
        private fun installFakes(opened: AndroidTvVoiceActivity) {
            // CREATED is after onCreate but before onResume/focus: direct entry can never
            // race the real client, permission dialog, cue or microphone factory.
            set(opened, "identityProvider", { identity } as () -> AtvClientIdentity)
            set(opened, "microphonePermission", { permission.get() } as () -> Boolean)
            set(opened, "requestMicrophonePermission", { permissionRequests.incrementAndGet(); Unit } as () -> Unit)
            set(opened, "readinessCue", { readyCues.incrementAndGet(); Unit } as () -> Unit)
            val pair: (String, AtvClientIdentity) -> AtvPairing = { host, _ ->
                check(host == "127.0.0.1")
                nextPairings.poll() ?: error("A fake pairing must be supplied")
            }
            set(opened, "pairingFactory", pair)
            val transport: (AtvConnection, AtvClientIdentity) -> AtvVoiceTransport = { config, _ ->
                check(config == connection)
                transportRequests.incrementAndGet()
                (nextTransports.poll() ?: error("A fake TV transport must be supplied")).also { transports.add(it) }
            }
            set(opened, "transportFactory", transport)
            set(opened, "sourceFactory", { FakeSource().also { sources.add(it) } } as () -> AtvVoiceSource)
            refresh(opened)
        }
        fun finish() {
            activity?.let { opened -> onMain { opened.finish() } }
            activity = null
            instrumentation.waitForIdleSync()
        }
        fun assertOtherSettingsPreserved() {
            val latest = store.load()
            assertEquals(television, latest.single { it.id == television.id })
            assertEquals(other, latest.single { it.id == other.id })
            baseline.forEach { original -> assertEquals(original, latest.single { it.id == original.id }) }
            val currentConnections = target.getSharedPreferences(AtvConnectionStore.PREFERENCES_NAME, Context.MODE_PRIVATE).all
            connectionBaseline.forEach { (key, value) -> assertEquals(value, currentConnections[key]) }
            assertTrue(transports.all { it.audioAfterClose.get() == 0 })
        }
    }

    private fun withFixture(paired: Boolean = true, test: (Fixture) -> Unit) {
        val target = instrumentation.targetContext
        val preferences = target.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val baseline = store.load()
        val connectionPreferences = target.getSharedPreferences(AtvConnectionStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val connectionBaseline = connectionPreferences.all.toMap()
        val originalSelection = preferences.getString(SELECTION_KEY, null)
        val hadSelection = preferences.contains(SELECTION_KEY)
        val tv = IrRemoteDevice(UUID.randomUUID().toString(), "Android TV音声テスト", "テレビ",
            listOf(IrRemoteAction(UUID.randomUUID().toString(), "電源", sonyTvSignal(SonyTvOperation.POWER))),
            RemoteModel.SONY_RMF_TX400J.id)
        val other = IrRemoteDevice(UUID.randomUUID().toString(), "別の音声テストTV", "テレビ")
        val ids = setOf(tv.id, other.id)
        val fixture = Fixture(tv, other, baseline, connectionBaseline)
        var failure: Throwable? = null
        try {
            store.save(baseline + tv + other, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, tv.id).commit())
            if (paired) fixture.connections.save(tv.id, fixture.connection)
            test(fixture)
        } catch (error: Throwable) {
            failure = error; throw error
        } finally {
            val cleanup = listOf<() -> Unit>(
                { fixture.finish() },
                { fixture.connections.remove(tv.id); fixture.connections.remove(other.id) },
                { store.load().let { current -> if (current.any { it.id in ids }) store.save(current.filterNot { it.id in ids }, expected = current) } },
                {
                    if (preferences.getString(SELECTION_KEY, null) in ids) {
                        val edit = preferences.edit()
                        if (hadSelection) edit.putString(SELECTION_KEY, originalSelection) else edit.remove(SELECTION_KEY)
                        check(edit.commit())
                    }
                },
                { assertEquals(connectionBaseline, connectionPreferences.all) },
            )
            var cleanupFailure: Throwable? = null
            cleanup.forEach { action -> runCatching(action).exceptionOrNull()?.let { error ->
                if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
            } }
            cleanupFailure?.let { error -> if (failure == null) throw error else failure!!.addSuppressed(error) }
        }
    }

    private class FakePairing(val result: AtvConnection, holdFinish: Boolean = false) : AtvPairing {
        val startCalls = AtomicInteger(); val finishCalls = AtomicInteger()
        val finishEntered = CountDownLatch(1); val finishReturned = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        private val finishRelease = CountDownLatch(if (holdFinish) 1 else 0)
        @Volatile var receivedCode: String? = null
        override fun start() { startCalls.incrementAndGet() }
        override fun finish(code: String): AtvConnection {
            finishCalls.incrementAndGet(); receivedCode = code; finishEntered.countDown()
            check(finishRelease.await(3, TimeUnit.SECONDS))
            finishReturned.countDown()
            // Intentionally return even after close to exercise the Activity's stale-token guard.
            return result
        }
        override fun close() { closed.set(true); finishRelease.countDown() }
    }

    private class FakeTransport(holdConnect: Boolean = false, holdBegin: Boolean = false, holdFinish: Boolean = false) : AtvVoiceTransport {
        val connectCalls = AtomicInteger(); val beginCalls = AtomicInteger(); val endCalls = AtomicInteger(); val finishCalls = AtomicInteger()
        val connectEntered = CountDownLatch(1); val beginEntered = CountDownLatch(1); val finishEntered = CountDownLatch(1)
        val connectRelease = CountDownLatch(if (holdConnect) 1 else 0)
        val beginRelease = CountDownLatch(if (holdBegin) 1 else 0)
        val holdFinish = AtomicBoolean(holdFinish)
        val finishRelease = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        private val active = AtomicBoolean(false)
        val audio = CopyOnWriteArrayList<ByteArray>()
        val audioAfterClose = AtomicInteger()
        override val isVoiceActive: Boolean get() = active.get() && !closed.get()
        override fun connect() {
            connectCalls.incrementAndGet(); connectEntered.countDown()
            check(connectRelease.await(3, TimeUnit.SECONDS)); if (closed.get()) throw IOException("QA closed")
        }
        override fun beginVoice() {
            beginCalls.incrementAndGet(); beginEntered.countDown()
            check(beginRelease.await(3, TimeUnit.SECONDS)); if (closed.get()) throw IOException("QA closed")
            active.set(true)
        }
        override fun sendAudio(pcm: ByteArray) {
            if (!isVoiceActive) { audioAfterClose.incrementAndGet(); throw IOException("QA closed") }
            audio.add(pcm.copyOf())
        }
        override fun endVoice() { if (active.getAndSet(false) && !closed.get()) endCalls.incrementAndGet() }
        override fun finishVoice() {
            finishCalls.incrementAndGet(); finishEntered.countDown()
            if (holdFinish.get()) check(finishRelease.await(5, TimeUnit.SECONDS))
            if (closed.get()) throw IOException("QA closed")
            endVoice()
        }
        override fun close() { closed.set(true); active.set(false); connectRelease.countDown(); beginRelease.countDown(); finishRelease.countDown() }
    }

    private class FakeSource : AtvVoiceSource {
        val started = AtomicBoolean(false); val stopped = AtomicBoolean(false); val closed = AtomicBoolean(false)
        val silence = AtomicBoolean(false)
        val reads = AtomicInteger()
        override fun start() { if (stopped.get()) throw IOException("QA stopped"); started.set(true) }
        override fun read(buffer: ByteArray): Int {
            if (stopped.get()) return 0
            SystemClock.sleep(20)
            if (stopped.get()) return 0
            val count = minOf(320, buffer.size)
            val amplitude = if (silence.get()) 0 else 2000
            for (offset in 0 until count step 2) {
                buffer[offset] = (amplitude and 255).toByte()
                buffer[offset + 1] = (amplitude shr 8).toByte()
            }
            reads.incrementAndGet()
            return count
        }
        override fun stop() { stopped.set(true) }
        override fun close() { stop(); closed.set(true) }
    }

    private fun startPairing(activity: Activity) {
        onMain { input(activity, "Android TVのIPアドレス").setText("127.0.0.1"); button(activity, PAIR_START).performClick() }
        instrumentation.waitForIdleSync()
    }
    private fun microphoneResult(activity: AndroidTvVoiceActivity, granted: Boolean) = activity.onRequestPermissionsResult(
        504, arrayOf(Manifest.permission.RECORD_AUDIO),
        intArrayOf(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED),
    )
    private fun lifecycle(activity: AndroidTvVoiceActivity, name: String) = AndroidTvVoiceActivity::class.java
        .getDeclaredMethod(name).apply { isAccessible = true }.invoke(activity)
    private fun speak(activity: Activity) = views(activity.window.decorView).filterIsInstance<Button>()
        .single { it.text.toString() == SPEAK || it.text.toString() == CANCEL }
    private fun enabled(activity: Activity) = onMain { speak(activity).isEnabled }
    private fun idle(activity: Activity) = onMain { speak(activity).isEnabled && speak(activity).text.toString() == SPEAK }
    private fun status(activity: Activity) = onMain { views(activity.window.decorView).filterIsInstance<TextView>()
        .single { it.contentDescription?.toString() == "Android TV音声入力の状況" }.text.toString() }
    private fun click(activity: Activity) = onMain { speak(activity).performClick() }
    private fun keyboardClick(activity: Activity) = onMain {
        val key = speak(activity)
        key.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE))
        key.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE))
    }
    private fun tap(activity: Activity) { val down = touchDown(activity); release(activity, down) }
    private fun touchDown(activity: Activity): Long = SystemClock.uptimeMillis().also { dispatch(activity, it, MotionEvent.ACTION_DOWN) }
    private fun release(activity: Activity, down: Long) = dispatch(activity, down, MotionEvent.ACTION_UP)
    private fun dispatch(activity: Activity, down: Long, action: Int, x: Float? = null, y: Float? = null) = onMain {
        val target = speak(activity)
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
            x ?: target.width / 2f, y ?: target.height / 2f, 0)
        try { target.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    private fun refresh(activity: Activity) = AndroidTvVoiceActivity::class.java.getDeclaredMethod("updateEnabled").apply {
        isAccessible = true; invoke(activity)
    }
    private fun set(activity: Activity, name: String, value: Any) = AndroidTvVoiceActivity::class.java.getDeclaredField(name).apply {
        isAccessible = true; set(activity, value)
    }
    private fun button(activity: Activity, label: String) = views(activity.window.decorView).filterIsInstance<Button>()
        .single { it.text.toString() == label }
    private fun input(activity: Activity, description: String) = views(activity.window.decorView).filterIsInstance<EditText>()
        .single { it.contentDescription?.toString() == description }
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun screenshot(activity: Activity, name: String) {
        onMain {
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
        }
        instrumentation.waitForIdleSync()
        // Idle means queued work is done; wait for presentation too, so status screenshots
        // cannot capture the preceding listening frame after switching to processing.
        val rendered = CountDownLatch(1)
        onMain {
            activity.window.decorView.postOnAnimation {
                activity.window.decorView.postOnAnimation { rendered.countDown() }
            }
        }
        check(rendered.await(2, TimeUnit.SECONDS)) { "The voice pane did not render." }
        instrumentation.waitForIdleSync()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("Could not capture voice pane")
        val directory = if (name.startsWith("atv-one-phrase-")) instrumentation.targetContext.getExternalFilesDir(null)
            ?: error("Could not find the voice screenshot directory") else instrumentation.targetContext.cacheDir
        try { File(directory, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun waitUntil(message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (!predicate()) { if (SystemClock.uptimeMillis() >= deadline) fail(message); SystemClock.sleep(10) }
    }
    private companion object {
        const val SELECTION_KEY = "selected_device_id"
        const val PAIR_START = "TVに認証コードを表示"
        const val PAIR_FINISH = "このコードでペア設定"
        const val SPEAK = "TVに話す"
        const val CANCEL = "取り消す"
    }
}
