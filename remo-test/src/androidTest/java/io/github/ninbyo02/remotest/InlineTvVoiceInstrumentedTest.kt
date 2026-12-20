package io.github.ninbyo02.remotest

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.SONY_TV_OPERATIONS
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.atv.AtvConnection
import io.github.ninbyo02.lami.infrared.atv.AtvConnectionStore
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
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real remote views; all transport, capture, permission, cue and IR boundaries are fake. */
@RunWith(AndroidJUnit4::class)
class InlineTvVoiceInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun modeledAndGenericRemotesKeepTheSameMicrophoneAndLayoutThroughoutOneUtterance() = withFixture { f ->
        for (modeled in listOf(true, false)) {
            f.setModel(modeled)
            val activity = f.open()
            val launched = monitorStarts()
            try {
                val microphone = onMain { voiceButton(activity) }
                showMicrophone(activity, microphone)
                val before = measuredBounds(microphone)
                val statusBefore = measuredBounds(onMain { statusView(activity) })
                val scrollBefore = measuredBounds(onMain { scrollView(activity) })
                onMain {
                    assertFalse("待機中にTV音声の状態バーが残っています。", statusView(activity).isShown)
                    assertFalse("待機中に操作状況が表示されています。", views(activity.window.decorView)
                        .single { it.tag == "remote-ui-status" }.isShown)
                }
                val transport = FakeInlineTvTransport(holdConnect = true, holdBegin = true, holdFinish = true)
                f.hooks.nextTransports.add(transport)
                onMain { microphone.performClick() }
                assertTrue(transport.connectEntered.await(2, TimeUnit.SECONDS))
                waitUntil("準備中に取り消せません。") { onMain { microphone.text.toString() == CANCEL && microphone.isEnabled && statusView(activity).isShown } }
                assertTrue(f.hooks.sources.isEmpty())
                assertFalse("音声の準備前に合図が鳴りました。", f.hooks.readyCues.get() > 0)
                assertSame(microphone, onMain { voiceButton(activity) })
                assertEquals(before, measuredBounds(microphone))
                assertEquals(statusBefore, measuredBounds(onMain { statusView(activity) }))
                assertEquals("接続中のoverlayで操作領域が縮みました。", scrollBefore, measuredBounds(onMain { scrollView(activity) }))
                assertTrue(onMain { statusView(activity).isShown })
                assertTrue(onMain { sendButtons(activity).all { !it.isEnabled } })
                transport.connectRelease.countDown()
                assertTrue(transport.beginEntered.await(2, TimeUnit.SECONDS))
                assertTrue(f.hooks.sources.isEmpty())
                transport.beginRelease.countDown()
                waitUntil("リモコン画面内で録音が始まりません。") { f.hooks.sources.singleOrNull()?.started?.get() == true }
                val source = f.hooks.sources.single()
                waitUntil("話す合図が表示されません。") { status(activity).contains("話してください") && f.hooks.readyCues.get() == 1 }
                waitUntil("発話が成立しません。") { source.reads.get() >= 15 }
                assertEquals(before, measuredBounds(microphone))
                assertEquals(statusBefore, measuredBounds(onMain { statusView(activity) }))
                assertEquals("録音中のoverlayで操作領域が縮みました。", scrollBefore, measuredBounds(onMain { scrollView(activity) }))
                assertTrue(onMain { statusView(activity).isShown })
                screenshot(activity, microphone, "inline-tv-${if (modeled) "model" else "generic"}-listening.png")
                source.silence.set(true)
                assertTrue(transport.finishEntered.await(3, TimeUnit.SECONDS))
                waitUntil("TVの処理待ちが表示されません。") { status(activity).contains("処理") }
                assertTrue(source.closed.get())
                assertTrue(onMain { microphone.isEnabled && microphone.text.toString() == CANCEL })
                assertSame(microphone, onMain { voiceButton(activity) })
                assertEquals(before, measuredBounds(microphone))
                assertEquals(statusBefore, measuredBounds(onMain { statusView(activity) }))
                assertEquals("TV処理中のoverlayで操作領域が縮みました。", scrollBefore, measuredBounds(onMain { scrollView(activity) }))
                assertTrue(onMain { statusView(activity).isShown })
                screenshot(activity, microphone, "inline-tv-${if (modeled) "model" else "generic"}-processing.png")
                transport.finishRelease.countDown()
                waitUntil("処理後に音声ボタンへ戻りません。") { transport.closed.get() && idle(activity) }
                assertSame(microphone, onMain { voiceButton(activity) })
                assertEquals(before, measuredBounds(microphone))
                assertEquals(statusBefore, measuredBounds(onMain { statusView(activity) }))
                waitUntil("完了した音声の状態表示が残り続けます。") { onMain { !statusView(activity).isShown } }
                assertEquals("完了表示を閉じると操作領域が動きました。", scrollBefore, measuredBounds(onMain { scrollView(activity) }))
                assertTrue(onMain { sendButtons(activity).all { it.isEnabled } })
                assertTrue(transport.audio.isNotEmpty())
                assertTrue(transport.audio.all { it.size == 20 * 1024 })
                assertEquals(1, transport.beginCalls.get())
                assertEquals(1, transport.endCalls.get())
                assertTrue("TVマイクで別画面を開きました。", launched.first.isEmpty())
                assertTrue(f.sent.isEmpty())
                if (modeled) {
                    val help = onMain { views(activity.window.decorView).filterIsInstance<Button>()
                        .single { it.tag == "remote-help-toggle" } }
                    onMain {
                        val scroll = scrollView(activity)
                        // Move focus off the microphone so a later layout cannot restore its
                        // position, then clamp to the actual end of the full handset content.
                        help.requestFocus()
                        scroll.fullScroll(View.FOCUS_DOWN)
                        scroll.scrollTo(0, scroll.getChildAt(0).bottom)
                    }
                    screenshot(activity, help, "tv-remote-lower-idle.png")
                }
            } finally { instrumentation.removeMonitor(launched.second); f.finish(); f.hooks.clearObservations() }
        }
        f.assertPreserved()
    }

    @Test
    fun theSameButtonCancelsPreparationCaptureAndProcessingAndFailuresRestoreIt() = withFixture { f ->
        val activity = f.open()
        for (phase in listOf("connecting", "listening", "processing")) {
            val transport = FakeInlineTvTransport(holdConnect = phase == "connecting", holdFinish = phase == "processing")
            f.hooks.nextTransports.add(transport)
            val sourceIndex = f.hooks.sources.size
            onMain { voiceButton(activity).performClick() }
            assertTrue(transport.connectEntered.await(2, TimeUnit.SECONDS))
            if (phase != "connecting") {
                waitUntil("取消前に録音が始まりません。") {
                    f.hooks.sources.size == sourceIndex + 1 &&
                        f.hooks.sources[sourceIndex].let { it.started.get() && !it.closed.get() } && transport.isVoiceActive
                }
                val source = f.hooks.sources[sourceIndex]
                if (phase == "processing") {
                    waitUntil("終話前の発話が成立しません。") { source.reads.get() >= 15 }
                    source.silence.set(true)
                    assertTrue(transport.finishEntered.await(3, TimeUnit.SECONDS))
                    waitUntil("処理中の表示になりません。") { status(activity).contains("処理") }
                    assertTrue(source.closed.get())
                }
            }
            onMain {
                assertEquals(CANCEL, voiceButton(activity).text.toString())
                assertTrue(voiceButton(activity).isEnabled)
                voiceButton(activity).performClick()
            }
            waitUntil("$phase の取消が完了しません。") { transport.closed.get() && idle(activity) }
            assertEquals(0, transport.endCalls.get())
            assertTrue(f.hooks.sources.all { it.closed.get() })
            val calls = f.hooks.transportRequests.get()
            onMain { activity.onWindowFocusChanged(false); activity.onWindowFocusChanged(true) }
            instrumentation.waitForIdleSync()
            assertEquals("フォーカス復帰だけで再開しました。", calls, f.hooks.transportRequests.get())
            assertEquals(0, transport.audioAfterClose.get())
        }
        val failure = FakeInlineTvTransport(failBegin = true)
        f.hooks.nextTransports.add(failure)
        val sourceCount = f.hooks.sources.size
        onMain { voiceButton(activity).performClick() }
        waitUntil("失敗時に音声ボタンへ戻りません。") { failure.closed.get() && idle(activity) }
        assertTrue(status(activity).contains("試験"))
        assertEquals(sourceCount, f.hooks.sources.size)
        assertTrue(f.sent.isEmpty())
        f.assertPreserved()
    }

    @Test
    fun selectionPauseAndRecreationCancelTheCurrentSessionWithoutRestartingOrLateUiUpdates() = withFixture { f ->
        var activity = f.open()
        val pending = FakeInlineTvTransport(holdConnect = true)
        f.hooks.nextTransports.add(pending)
        onMain { voiceButton(activity).performClick() }
        assertTrue(pending.connectEntered.await(2, TimeUnit.SECONDS))
        select(activity, f.other)
        waitUntil("機器切替で準備を中止しません。") { pending.closed.get() }
        assertTrue(f.hooks.sources.isEmpty())
        assertFalse(onMain { voiceButton(activity).text.toString() == CANCEL })
        pending.connectRelease.countDown()
        instrumentation.waitForIdleSync()
        assertFalse(onMain { voiceButton(activity).text.toString() == CANCEL })

        select(activity, f.television)
        val externalSelection = FakeInlineTvTransport(holdBegin = true)
        f.hooks.nextTransports.add(externalSelection)
        onMain { voiceButton(activity).performClick() }
        assertTrue(externalSelection.beginEntered.await(2, TimeUnit.SECONDS))
        onMain { check(f.preferences.edit().putString(SELECTION_KEY, f.other.id).commit()) }
        waitUntil("外部の選択変更で音声準備が止まりません。") { externalSelection.closed.get() }
        assertTrue(f.hooks.sources.isEmpty())
        externalSelection.beginRelease.countDown()
        onMain { check(f.preferences.edit().putString(SELECTION_KEY, f.television.id).commit()) }
        select(activity, f.television)
        val listening = FakeInlineTvTransport()
        f.hooks.nextTransports.add(listening)
        val sourceIndex = f.hooks.sources.size
        onMain { voiceButton(activity).performClick() }
        waitUntil("離脱前に録音が始まりません。") {
            f.hooks.sources.size == sourceIndex + 1 &&
                f.hooks.sources[sourceIndex].let { it.started.get() && !it.closed.get() } && listening.isVoiceActive
        }
        val listeningSource = f.hooks.sources[sourceIndex]
        onMain { lifecycle(activity, "onPause") }
        waitUntil("画面離脱でマイクと接続が止まりません。") { listening.closed.get() && listeningSource.closed.get() }
        val requests = f.hooks.transportRequests.get()
        onMain { lifecycle(activity, "onResume"); activity.onWindowFocusChanged(true) }
        instrumentation.waitForIdleSync()
        assertEquals(requests, f.hooks.transportRequests.get())
        assertTrue(idle(activity))

        val beforeRecreate = FakeInlineTvTransport(holdBegin = true)
        f.hooks.nextTransports.add(beforeRecreate)
        onMain { voiceButton(activity).performClick() }
        assertTrue(beforeRecreate.beginEntered.await(2, TimeUnit.SECONDS))
        activity = f.recreate(activity)
        waitUntil("再作成時に古い接続が止まりません。") { beforeRecreate.closed.get() }
        assertEquals(requests + 1, f.hooks.transportRequests.get())
        assertTrue(idle(activity))
        beforeRecreate.beginRelease.countDown()
        instrumentation.waitForIdleSync()
        assertTrue(idle(activity))
        assertEquals(1, f.hooks.sources.size)
        assertTrue(f.sent.isEmpty())
        f.assertPreserved()
    }

    @Test
    fun permissionContinuationBelongsToOneMicrophoneGestureAndCancellationConsumesIt() = withFixture { f ->
        f.hooks.permission.set(false)
        val activity = f.open()
        val launched = monitorStarts()
        try {
            onMain { voiceButton(activity).performClick() }
            waitUntil("マイクの明示操作から許可を要求しません。") { f.hooks.permissionRequests.get() == 1 }
            assertEquals(0, f.hooks.transportRequests.get())
            assertTrue(f.hooks.sources.isEmpty())
            val transport = FakeInlineTvTransport(holdBegin = true)
            f.hooks.nextTransports.add(transport)
            f.hooks.permission.set(true)
            onMain { microphonePermissionResult(activity, true) }
            assertTrue(transport.beginEntered.await(2, TimeUnit.SECONDS))
            assertTrue(f.hooks.sources.isEmpty())
            onMain { voiceButton(activity).performClick() }
            waitUntil("許可後の準備を取り消せません。") { transport.closed.get() && idle(activity) }
            onMain { microphonePermissionResult(activity, true); activity.onWindowFocusChanged(true) }
            instrumentation.waitForIdleSync()
            assertEquals("許可結果を重ねて処理し再開しました。", 1, f.hooks.transportRequests.get())

            f.hooks.permission.set(false)
            onMain { voiceButton(activity).performClick() }
            waitUntil("次のマイク操作で許可を要求しません。") { f.hooks.permissionRequests.get() == 2 }
            onMain { microphonePermissionResult(activity, false) }
            val nextOperation = Any()
            val coordinator = io.github.ninbyo02.lami.infrared.RemoteControlCoordinator.shared
            try {
                assertTrue("許可拒否後も音声入力の占有が残っています。", coordinator.tryBeginExclusiveSession(nextOperation))
            } finally { coordinator.endExclusiveSession(nextOperation) }
            f.hooks.permission.set(true)
            onMain { microphonePermissionResult(activity, true); lifecycle(activity, "onResume"); activity.onWindowFocusChanged(true) }
            instrumentation.waitForIdleSync()
            assertEquals("拒否済みの要求を再開しました。", 1, f.hooks.transportRequests.get())
            assertTrue(f.hooks.sources.isEmpty())
            assertTrue(launched.first.isEmpty())
            assertTrue(f.sent.isEmpty())
            f.assertPreserved()
        } finally { instrumentation.removeMonitor(launched.second) }
    }

    @Test
    fun missingPairingRemainsOnTheRemoteAndDoesNotRequestCaptureOrAnActivity() = withFixture(paired = false) { f ->
        val activity = f.open()
        val launched = monitorStarts()
        try {
            onMain { voiceButton(activity).performClick() }
            instrumentation.waitForIdleSync()
            assertTrue(status(activity).contains("ペア"))
            assertEquals(0, f.hooks.transportRequests.get())
            assertEquals(0, f.hooks.permissionRequests.get())
            assertTrue(f.hooks.sources.isEmpty())
            assertTrue(launched.first.isEmpty())
            assertTrue(idle(activity))
            assertTrue(f.sent.isEmpty())
            f.assertPreserved()
        } finally { instrumentation.removeMonitor(launched.second) }
    }

    private inner class Fixture(val television: IrRemoteDevice, val other: IrRemoteDevice, val baseline: List<IrRemoteDevice>) {
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val connections = AtvConnectionStore(context)
        val hooks = InlineVoiceTestDoubles(television.id)
        val sent = CopyOnWriteArrayList<RemoSignal>()
        var expectedTv = television
        private var current: InfraredRemotesActivity? = null
        private val connectionBaseline = context.getSharedPreferences(AtvConnectionStore.PREFERENCES_NAME, Context.MODE_PRIVATE).all.toMap()
        fun setModel(modeled: Boolean) {
            expectedTv = television.copy(remoteModelId = if (modeled) RemoteModel.SONY_RMF_TX400J.id else null)
            val current = store.load()
            store.save(current.map { if (it.id == television.id) expectedTv else it }, expected = current)
        }
        private fun callback(created: (InfraredRemotesActivity) -> Unit = {}) = ActivityLifecycleCallback { next, stage ->
            if (next is InfraredRemotesActivity && stage == Stage.CREATED) {
                hooks.install(next)
                set(next, "transmitSignal", { signal: RemoSignal -> sent.add(signal.copy(data = signal.data.toList())); Unit })
                created(next)
            }
        }
        fun open(): InfraredRemotesActivity {
            val callback = callback()
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            val activity = try { instrumentation.startActivitySync(InfraredRemotesActivity.operationIntent(context)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity }
                finally { monitor.removeLifecycleCallback(callback) }
            current = activity
            instrumentation.waitForIdleSync()
            waitUntil("リモコン画面が表示されません。") { activity.hasWindowFocus() && onMain { voiceButton(activity).width > 0 } }
            return activity
        }
        fun recreate(previous: InfraredRemotesActivity): InfraredRemotesActivity {
            val next = AtomicReference<InfraredRemotesActivity>()
            val callback = callback { if (it !== previous) next.set(it) }
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(callback)
            try {
                onMain { previous.recreate() }
                waitUntil("リモコンを再作成できません。") { next.get()?.hasWindowFocus() == true }
                return checkNotNull(next.get()).also { current = it }
            } finally { monitor.removeLifecycleCallback(callback) }
        }
        fun finish() { current?.let { onMain { it.finish() } }; current = null; instrumentation.waitForIdleSync() }
        fun assertPreserved() {
            val latest = store.load()
            assertEquals(expectedTv, latest.single { it.id == television.id })
            assertEquals(other, latest.single { it.id == other.id })
            assertEquals(baseline, latest.filterNot { it.id in setOf(television.id, other.id) })
            val prefs = context.getSharedPreferences(AtvConnectionStore.PREFERENCES_NAME, Context.MODE_PRIVATE).all
            connectionBaseline.forEach { (key, value) -> assertEquals(value, prefs[key]) }
        }
    }

    private fun withFixture(paired: Boolean = true, block: (Fixture) -> Unit) {
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val baseline = store.load()
        val hadSelection = preferences.contains(SELECTION_KEY)
        val originalSelection = preferences.getString(SELECTION_KEY, null)
        val tv = IrRemoteDevice(UUID.randomUUID().toString(), "画面内音声テストTV", "テレビ", SONY_TV_OPERATIONS.map {
            IrRemoteAction(UUID.randomUUID().toString(), it.displayName, sonyTvSignal(it))
        }, RemoteModel.SONY_RMF_TX400J.id)
        val other = IrRemoteDevice(UUID.randomUUID().toString(), "画面内音声テスト照明", "照明", listOf(
            IrRemoteAction(UUID.randomUUID().toString(), "電源", sonyTvSignal(SonyTvOperation.POWER))))
        val f = Fixture(tv, other, baseline)
        try {
            store.save(baseline + tv + other, expected = baseline)
            check(preferences.edit().putString(SELECTION_KEY, tv.id).commit())
            if (paired) f.connections.save(tv.id, AtvConnection("127.0.0.1", "a".repeat(64)))
            block(f)
        } finally {
            f.finish()
            f.connections.remove(tv.id)
            val current = store.load()
            store.save(current.filterNot { it.id in setOf(tv.id, other.id) }, expected = current)
            val editor = preferences.edit()
            if (hadSelection) editor.putString(SELECTION_KEY, originalSelection) else editor.remove(SELECTION_KEY)
            check(editor.commit())
        }
    }

    private fun monitorStarts(): Pair<MutableList<Intent>, Instrumentation.ActivityMonitor> {
        val launches = CopyOnWriteArrayList<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                launches.add(Intent(intent))
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        return launches to monitor
    }
    private fun idle(activity: Activity) = onMain { voiceButton(activity).isEnabled && voiceButton(activity).text.toString() != CANCEL }
    private fun status(activity: Activity) = onMain { statusView(activity).text.toString() }
    private fun statusView(activity: Activity) = views(activity.window.decorView).filterIsInstance<TextView>()
        .single { it.contentDescription?.toString() == "TV音声入力の状況" }
    @Suppress("UNCHECKED_CAST")
    private fun voiceButton(activity: Activity) = (InfraredRemotesActivity::class.java.getDeclaredField("voiceButtons")
        .apply { isAccessible = true }.get(activity) as List<Button>).single()
    private fun sendButtons(activity: Activity) = views(activity.window.decorView).filterIsInstance<Button>()
        .filter { it.contentDescription?.toString()?.endsWith("をスマホから送信") == true }
    private fun select(activity: Activity, device: IrRemoteDevice) {
        onMain {
            val choice = views(activity.window.decorView).filterIsInstance<Spinner>()
                .single { it.contentDescription?.toString() == "操作する機器" }
            choice.setSelection((0 until choice.count).single { choice.getItemAtPosition(it).toString() == "${device.name}（${device.category}）" })
        }
        instrumentation.waitForIdleSync()
        waitUntil("機器選択が切り替わりません。") { onMain {
            views(activity.window.decorView).filterIsInstance<Spinner>().single {
                it.contentDescription?.toString() == "操作する機器"
            }.selectedItem.toString() == "${device.name}（${device.category}）"
        } }
    }
    private fun lifecycle(activity: Activity, name: String) = InfraredRemotesActivity::class.java.getDeclaredMethod(name)
        .apply { isAccessible = true }.invoke(activity)
    private fun microphonePermissionResult(activity: InfraredRemotesActivity, granted: Boolean) = activity.onRequestPermissionsResult(
        505, arrayOf(Manifest.permission.RECORD_AUDIO), intArrayOf(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED))
    private data class Bounds(val x: Int, val y: Int, val width: Int, val height: Int)
    private fun measuredBounds(view: View): Bounds = onMain {
        val point = IntArray(2).also(view::getLocationInWindow)
        Bounds(point[0], point[1], view.width, view.height)
    }
    private fun scrollView(activity: Activity) = views(activity.window.decorView).filterIsInstance<ScrollView>().single()
    private fun showMicrophone(activity: Activity, microphone: View) {
        onMain {
            val scroll = views(activity.window.decorView).filterIsInstance<ScrollView>().single()
            val mic = IntArray(2).also(microphone::getLocationInWindow)
            val top = IntArray(2).also(scroll::getLocationInWindow)
            if (mic[1] < top[1] || mic[1] + microphone.height > top[1] + scroll.height)
                scroll.scrollTo(0, (scroll.scrollY + mic[1] - top[1] - scroll.height / 3).coerceAtLeast(0))
        }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(60)
    }
    private fun screenshot(activity: Activity, microphone: View, name: String) {
        // These captures do not change the scroll position while testing state transitions.
        val frames = CountDownLatch(1)
        onMain { activity.window.decorView.postOnAnimation { activity.window.decorView.postOnAnimation { frames.countDown() } } }
        assertTrue(frames.await(2, TimeUnit.SECONDS)); instrumentation.waitForIdleSync()
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { image.recycle() }
    }
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (!condition()) { if (SystemClock.elapsedRealtime() >= deadline) fail(message); SystemClock.sleep(10) }
    }
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }
    private companion object { const val SELECTION_KEY = "selected_device_id"; const val CANCEL = "取り消す" }
}

/** Shared native fixtures for both the inline behavior and existing physical-layout regressions. */
internal class InlineVoiceTestDoubles(private val allowedDeviceId: String) {
    val permission = AtomicBoolean(true)
    val permissionRequests = AtomicInteger()
    val transportRequests = AtomicInteger()
    val readyCues = AtomicInteger()
    val sources = CopyOnWriteArrayList<FakeInlineTvSource>()
    val nextTransports = LinkedBlockingQueue<FakeInlineTvTransport>()
    fun install(activity: InfraredRemotesActivity) {
        set(activity, "inlineVoicePermission", { permission.get() } as () -> Boolean)
        set(activity, "inlineVoiceReadinessCue", { readyCues.incrementAndGet(); Unit } as () -> Unit)
        set(activity, "inlineVoiceRequestPermission", { permissionRequests.incrementAndGet(); Unit } as () -> Unit)
        val transport: (String) -> AtvVoiceTransport = { deviceId ->
            check(deviceId == allowedDeviceId)
            transportRequests.incrementAndGet()
            nextTransports.poll() ?: error("No fake inline transport was supplied.")
        }
        set(activity, "inlineVoiceTransportFactory", transport)
        set(activity, "inlineVoiceSourceFactory", { FakeInlineTvSource().also { sources.add(it) } } as () -> AtvVoiceSource)
    }
    fun clearObservations() { sources.clear(); readyCues.set(0); transportRequests.set(0) }
}

internal class FakeInlineTvTransport(
    holdConnect: Boolean = false,
    holdBegin: Boolean = false,
    holdFinish: Boolean = false,
    private val failBegin: Boolean = false,
) : AtvVoiceTransport {
    val closed = AtomicBoolean(false)
    private val active = AtomicBoolean(false)
    val connectEntered = CountDownLatch(1); val beginEntered = CountDownLatch(1); val finishEntered = CountDownLatch(1)
    val connectRelease = CountDownLatch(if (holdConnect) 1 else 0)
    val beginRelease = CountDownLatch(if (holdBegin) 1 else 0)
    val finishRelease = CountDownLatch(if (holdFinish) 1 else 0)
    val beginCalls = AtomicInteger(); val endCalls = AtomicInteger(); val audioAfterClose = AtomicInteger()
    val audio = CopyOnWriteArrayList<ByteArray>()
    override val isVoiceActive: Boolean get() = active.get() && !closed.get()
    override fun connect() { connectEntered.countDown(); check(connectRelease.await(5, TimeUnit.SECONDS)); checkOpen() }
    override fun beginVoice() {
        beginCalls.incrementAndGet(); beginEntered.countDown()
        check(beginRelease.await(5, TimeUnit.SECONDS)); checkOpen()
        if (failBegin) throw IOException("音声入力の試験エラーです。")
        active.set(true)
    }
    override fun sendAudio(pcm: ByteArray) = synchronized(this) {
        if (!isVoiceActive) { audioAfterClose.incrementAndGet(); throw IOException("QA closed") }
        audio.add(pcm.copyOf()); Unit
    }
    override fun endVoice() { if (active.getAndSet(false) && !closed.get()) endCalls.incrementAndGet() }
    override fun finishVoice() {
        finishEntered.countDown(); check(finishRelease.await(5, TimeUnit.SECONDS)); checkOpen(); endVoice()
    }
    override fun close() = synchronized(this) {
        closed.set(true); active.set(false)
        connectRelease.countDown(); beginRelease.countDown(); finishRelease.countDown()
    }
    private fun checkOpen() { if (closed.get()) throw IOException("QA closed") }
}

internal class FakeInlineTvSource : AtvVoiceSource {
    val started = AtomicBoolean(false); val stopped = AtomicBoolean(false); val closed = AtomicBoolean(false)
    val silence = AtomicBoolean(false); val reads = AtomicInteger()
    override fun start() { check(!stopped.get()); started.set(true) }
    override fun read(buffer: ByteArray): Int {
        if (stopped.get()) return 0
        SystemClock.sleep(20)
        if (stopped.get()) return 0
        val count = minOf(320, buffer.size)
        val amplitude = if (silence.get()) 0 else 2000
        for (offset in 0 until count step 2) {
            buffer[offset] = (amplitude and 255).toByte(); buffer[offset + 1] = (amplitude shr 8).toByte()
        }
        reads.incrementAndGet(); return count
    }
    override fun stop() { stopped.set(true) }
    override fun close() { stop(); closed.set(true) }
}

private fun set(activity: InfraredRemotesActivity, name: String, value: Any) = InfraredRemotesActivity::class.java
    .getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
