package io.github.ninbyo02.remotest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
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
import io.github.ninbyo02.lami.infrared.AcSettingLearningStore
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.RemoteUiPalette
import io.github.ninbyo02.lami.infrared.RemoteUiStyle
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real native screens and loopback GET only. IR is forbidden before the first UI gesture. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class RemoteUiInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val signal = RemoSignal("us", 38, listOf(9_000, 4_500, 560, 560, 560, 1_690, 560))

    @Test
    fun longNamedGenericButtonsFitANarrowTwoColumnGridAndUseTheInjectedLightAndDarkPalettes() = withFixture { f ->
        listOf(false, true).forEach { dark ->
            val palette = palette(dark)
            val activity = f.open(palette = palette)
            onMain { activity.window.setLayout((320 * activity.resources.displayMetrics.density).toInt(), ViewGroup.LayoutParams.MATCH_PARENT) }
            frames(activity)
            onMain {
                assertPalette(activity, palette)
                val grid = tagged<ViewGroup>(activity, "remote-action-grid")
                assertTrue("320dpの検証幅が反映されません。", grid.width <= 320 * activity.resources.displayMetrics.density + 1)
                val buttons = f.generic.actions.map { tagged<Button>(activity, "remote-action:${it.id}") }
                val minimum = 48 * activity.resources.displayMetrics.density - 1
                buttons.forEachIndexed { index, button ->
                    assertTrue("操作名が空白になりました。", button.text.isNotBlank())
                    assertEquals(f.generic.actions[index].name, button.text.toString())
                    assertEquals("${f.generic.name}の${f.generic.actions[index].name}をスマホから送信", button.contentDescription.toString())
                    assertTrue("操作領域が48dp未満です。", button.width >= minimum && button.height >= minimum)
                    assertTrue("長い操作名のレイアウトがありません。", button.layout != null && button.layout.lineCount > 0)
                    val buttonRect = rect(button); val gridRect = rect(grid)
                    assertTrue("操作領域がグリッドの横へはみ出しました。", buttonRect.left >= gridRect.left && buttonRect.right <= gridRect.right)
                }
                val first = rect(buttons[0]); val longName = rect(buttons[1]); val gridBounds = rect(grid)
                assertTrue("単独の短名ボタンが全幅に伸びました。", first.width() <= gridBounds.width() / 2 + 1)
                assertTrue("長名ボタンが前の行と重なっています。", longName.top >= first.bottom)
                assertEquals("長名ボタンの左端が揃いません。", gridBounds.left, longName.left)
                assertEquals("長名ボタンが全幅になりません。", gridBounds.right, longName.right)
                assertTrue("後続の短名が2列に並びません。", rect(buttons[2]).top == rect(buttons[3]).top && rect(buttons[2]).left < rect(buttons[3]).left)
                assertTrue("長名の次の行が重なっています。", rect(buttons[2]).top >= longName.bottom)
            }
            screenshot(activity, "remote-ui-generic-${if (dark) "dark" else "light"}.png")
            assertEquals(0, f.infraredCalls.get())
            f.finish()
        }
        f.assertOriginalDevices()
    }

    @Test
    fun operationStatusAppearsTemporarilyAboveTheUnchangedRemoteInsteadOfReservingAFooter() = withFixture { f ->
        val activity = f.open(palette = palette(false))
        frames(activity)
        val scroll = onMain { views(activity.window.decorView).filterIsInstance<ScrollView>().single() }
        val scrollBefore = onMain { rect(scroll) }
        val gridBefore = onMain { rect(tagged(activity, "remote-action-grid")) }
        onMain {
            assertFalse("操作前から状態フッターが表示されています。", tagged<View>(activity, "remote-ui-status").isShown)
            assertFalse("TV以外で音声状態バーが表示されています。", tagged<View>(activity, "tv-inline-voice-status").isShown)
            assertEquals("非表示の状態欄が操作領域を占有しています。", rect(tagged(activity, "operation-status-overlay")), rect(scroll))
        }
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val sent = CopyOnWriteArrayList<RemoSignal>()
        try {
            onMain {
                val transmitter: (RemoSignal) -> Unit = { signal ->
                    f.infraredCalls.incrementAndGet()
                    sent.add(signal.copy(data = signal.data.toList()))
                    entered.countDown()
                    check(gate.await(5, TimeUnit.SECONDS)) { "The fake transmitter was not released." }
                }
                InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal")
                    .apply { isAccessible = true }.set(activity, transmitter)
                visibleClick(activity, "remote-action:${f.generic.actions.first().id}")
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            frames(activity)
            onMain {
                assertTrue("送信中の操作状況が見えません。", tagged<View>(activity, "remote-ui-status").isShown)
                assertTrue(tagged<View>(activity, "operation-status-overlay").isShown)
                assertEquals("送信状況の表示で操作領域が縮みました。", scrollBefore, rect(scroll))
                assertEquals("送信状況の表示でボタンが動きました。", gridBefore, rect(tagged(activity, "remote-action-grid")))
            }
            gate.countDown()
            waitUntil("mock送信後に操作できません。") { onMain { button(activity, "remote-action:${f.generic.actions.first().id}").isEnabled } }
            waitUntil("完了状況が表示されたままです。") { onMain { !tagged<View>(activity, "remote-ui-status").isShown } }
            onMain {
                assertEquals(scrollBefore, rect(scroll))
                assertEquals(gridBefore, rect(tagged(activity, "remote-action-grid")))
            }
            assertEquals(listOf(f.generic.actions.first().signal), sent.toList())
            assertEquals("単発の操作を繰り返しました。", 1, f.infraredCalls.get())
            assertNull(f.server.requests.poll(100, TimeUnit.MILLISECONDS))
            f.assertOriginalDevices()
        } finally { gate.countDown() }
    }

    @Test
    fun genericLearningKeepsItsPrimaryFooterStableWhileCancellingAndShowsFailureDetailsWithoutACapture() = withFixture { f ->
        val activity = f.open(learning = true, palette = palette(true))
        prepareGeneric(activity, f)
        val footerBefore = onMain { rect(tagged(activity, "remote-learning-actions")) }
        val gate = CountDownLatch(1)
        f.server.enqueue(Response(200, signal.toJson(), gate, allowDisconnect = true))
        onMain { visibleClick(activity, "remote-learning-receive") }
        f.server.nextGet()
        onMain {
            assertTrue(button(activity, "remote-learning-cancel").isShown)
            assertFalse(button(activity, "remote-learning-save").isShown)
            assertEquals(footerBefore, rect(tagged(activity, "remote-learning-actions")))
            visibleClick(activity, "remote-learning-cancel")
        }
        gate.countDown(); f.server.awaitIdle(); settle()
        onMain {
            assertTrue(button(activity, "remote-learning-receive").isShown)
            assertEquals(footerBefore, rect(tagged(activity, "remote-learning-actions")))
            assertFalse(button(activity, "remote-learning-save").isEnabled)
        }
        f.server.enqueue(Response(404, "not a Remo endpoint", serverHeader = "NativeUi/404"))
        onMain { visibleClick(activity, "remote-learning-receive") }
        f.server.nextGet()
        waitUntil("取得失敗後も診断を開けません。") { onMain { button(activity, "remote-learning-details").isShown && button(activity, "remote-learning-details").isEnabled && button(activity, "remote-learning-receive").isEnabled } }
        onMain { visibleClick(activity, "remote-learning-details") }
        instrumentation.waitForIdleSync()
        onMain {
            val close = popupButton("閉じる")
            val text = close.rootView.findViewById<TextView>(android.R.id.message).text.toString()
            assertTrue("HTTP404を診断に表示しません。", text.replace(" ", "").contains("HTTP404"))
            assertFalse("元の応答が診断に表示されています。", text.contains("not a Remo endpoint"))
            assertFalse("接続先が診断に表示されています。", text.contains(f.server.host))
            assertFalse("Serverヘッダが診断に表示されています。", text.contains("NativeUi/404"))
            close.performClick()
        }
        val latestFile = File(f.context.cacheDir, RemoDiagnostics.RECEIVE_ATTEMPT_FILE)
        val expired = JSONObject(latestFile.readText())
            .put("recorded_at_ms", System.currentTimeMillis() - TimeUnit.HOURS.toMillis(24))
        latestFile.writeText(expired.toString())
        onMain { visibleClick(activity, "remote-learning-details") }
        instrumentation.waitForIdleSync()
        onMain {
            val close = popupButton("閉じる")
            assertEquals("表示できる受信診断がありません。", close.rootView.findViewById<TextView>(android.R.id.message).text.toString())
            close.performClick()
        }
        assertFalse("期限切れの受信診断が残っています。", latestFile.exists())
        assertNull("不明な404を自動で再取得しました。", f.server.requests.poll(500, TimeUnit.MILLISECONDS))
        assertEquals(f.generic, f.store.load().single { it.id == f.generic.id })
        assertEquals(0, f.infraredCalls.get())
    }

    @Test
    fun visibleThreeStepLearningHidesTechnicalDetailsUntilRequestedAndRegistersWithoutAnyTransmission() = withFixture { f ->
        val activity = f.open(learning = true, palette = palette(false))
        onMain {
            assertPalette(activity, palette(false))
            assertTrue(button(activity, "remote-learning-next").isShown)
            assertFalse(button(activity, "remote-learning-receive").isShown)
            assertFalse(tagged<View>(activity, "remote-learning-connection-settings").isShown)
        }
        prepareGeneric(activity, f)
        f.server.enqueue(Response(200, signal.toJson()))
        onMain { visibleClick(activity, "remote-learning-receive") }
        f.server.nextGet()
        waitUntil("取得後の確認操作へ進みません。") { onMain { button(activity, "remote-learning-save").isShown && button(activity, "remote-learning-save").isEnabled } }
        onMain {
            assertFalse(tagged<View>(activity, "remote-learning-technical").isShown)
            assertTrue(button(activity, "remote-learning-technical-toggle").isShown)
            input(activity, "登録するボタン名").setText(f.generic.actions.first().name)
            visibleClick(activity, "remote-learning-save")
            assertTrue("重複した名前の修正欄を表示しません。", input(activity, "登録するボタン名").isShown)
            assertNotNull(input(activity, "登録するボタン名").error)
            assertEquals("取得内容を確認", button(activity, "remote-learning-next").contentDescription.toString())
            input(activity, "登録するボタン名").setText("UI検証用に学習した電源")
            visibleClick(activity, "remote-learning-next")
            assertTrue("名前だけ直すと取得済み信号を失いました。", button(activity, "remote-learning-save").isShown)
            assertPrimaryFill(button(activity, "remote-learning-save"), palette(false))
        }
        screenshot(activity, "remote-ui-learning-light.png")
        onMain {
            visibleClick(activity, "remote-learning-technical-toggle")
            assertTrue("必要時にも技術情報を表示できません。", tagged<View>(activity, "remote-learning-technical").isShown)
            visibleClick(activity, "remote-learning-save")
        }
        waitUntil("確認した信号を登録しません。") { f.store.load().single { it.id == f.generic.id }.actions.size == f.generic.actions.size + 1 }
        val updated = f.store.load().single { it.id == f.generic.id }
        assertEquals(f.generic.actions, updated.actions.take(f.generic.actions.size))
        assertEquals(signal, updated.actions.last().signal)
        assertEquals("UI検証用に学習した電源", updated.actions.last().name)
        assertEquals(0, f.infraredCalls.get())
        assertNull(f.server.requests.poll(200, TimeUnit.MILLISECONDS))
        f.assertNonFixtureDevices()
    }

    @Test
    fun theAcLearnerInheritsTheParentPaletteAndKeepsConnectionSettingsSecondaryToReviewAndConfirmation() = withFixture { f ->
        val parent = f.open(learning = true, palette = palette(true), device = f.ac)
        val monitor = instrumentation.addMonitor(AcSettingLearningActivity::class.java.name, null, false)
        val activity = try {
            onMain { visibleClick(parent, "ac-setting-learning-open") }
            checkNotNull(monitor.waitForActivityWithTimeout(5_000)) as AcSettingLearningActivity
        } finally { instrumentation.removeMonitor(monitor) }
        f.track(activity)
        instrumentation.waitForIdleSync()
        // A monitor can return the child before its window receives focus. Production correctly
        // ignores receive clicks without focus; wait for the same state a visible user can tap.
        waitUntil("AC学習画面の操作準備が整いません。") { onMain {
            activity.hasWindowFocus() && button(activity, "ac-learning-receive").isShown && button(activity, "ac-learning-receive").isEnabled
        } }
        frames(activity)
        onMain {
            assertPalette(activity, palette(true))
            assertFalse(tagged<View>(activity, "ac-learning-connection-settings").isShown)
        }
        reveal(activity, "ac-learning-connection-toggle")
        onMain {
            visibleClick(activity, "ac-learning-connection-toggle")
        }
        reveal(activity, "ac-learning-host")
        onMain {
            assertTrue(tagged<View>(activity, "ac-learning-host").isShown)
            tagged<EditText>(activity, "ac-learning-host").setText(f.server.host)
            assertEquals(f.server.host, tagged<EditText>(activity, "ac-learning-host").text.toString())
        }
        reveal(activity, "ac-learning-connection-toggle")
        onMain { visibleClick(activity, "ac-learning-connection-toggle") }
        frames(activity)
        waitUntil("接続設定を閉じた後に取得できません。") { onMain {
            activity.hasWindowFocus() && button(activity, "ac-learning-receive").isShown && button(activity, "ac-learning-receive").isEnabled
        } }
        val footerBefore = onMain { rect(tagged(activity, "ac-learning-actions")) }
        f.server.enqueue(Response(200, signal.toJson()))
        onMain {
            assertTrue(activity.hasWindowFocus())
            assertFalse(tagged<View>(activity, "ac-learning-connection-settings").isShown)
            assertEquals(f.server.host, tagged<EditText>(activity, "ac-learning-host").text.toString())
            visibleClick(activity, "ac-learning-receive")
            assertTrue("取得が開始されません。状況：${tagged<TextView>(activity, "ac-learning-status").text}", button(activity, "ac-learning-cancel").isShown)
        }
        f.server.nextGet()
        waitUntil("AC資料の確認ボタンが表示されません。") { onMain { button(activity, "ac-learning-confirm").isShown && button(activity, "ac-learning-confirm").isEnabled } }
        frames(activity)
        onMain {
            assertTrue(tagged<View>(activity, "ac-learning-review").isShown)
            assertFalse(button(activity, "ac-learning-cancel").isShown)
            assertTrue(tagged<TextView>(activity, "ac-learning-recognized-condition").text.contains("判別できません"))
            assertPrimaryFill(button(activity, "ac-learning-confirm"), palette(true))
            assertEquals("取得後にAC学習の主ボタンが動きました。", footerBefore, rect(tagged(activity, "ac-learning-actions")))
        }
        reveal(activity, "ac-learning-review", visibleStartDp = 240)
        screenshot(activity, "remote-ui-ac-learning-dark.png")
        onMain { visibleClick(activity, "ac-learning-confirm") }
        waitUntil("資料を明示確認しても次へ進みません。") { AcSettingLearningStore(f.context).load(f.ac.id, AcLearningMode.TEMPERATURE)?.acceptedCaptureIds?.size == 1 }
        frames(activity)
        onMain { assertEquals("保存後にAC学習の主ボタンが動きました。", footerBefore, rect(tagged(activity, "ac-learning-actions"))) }
        assertEquals(f.ac, f.store.load().single { it.id == f.ac.id })
        assertEquals(0, f.infraredCalls.get())
        f.assertNonFixtureDevices()
    }

    @Test
    fun repeatedInvalidAcCapturesKeepShortNeutralStatusesAndShareOneDetailedExplanation() = withFixture { f ->
        val badSignal = RemoSignal("us", 38, listOf(65_535, 500, 500))
        val badActions = listOf("スイング", "温度UP").map { name ->
            IrRemoteAction(UUID.randomUUID().toString(), name, badSignal, IrPlaybackMode.ORIGINAL)
        }
        val good = IrRemoteAction(UUID.randomUUID().toString(), "予備", signal, IrPlaybackMode.ORIGINAL)
        val updated = f.ac.copy(actions = badActions + good)
        val current = f.store.load()
        f.store.save(current.map { if (it.id == updated.id) updated else it }, expected = current)
        val savedDevices = f.store.load()
        val savedRaw = f.preferences.getString(InfraredRemoteStore.STORAGE_KEY, null)
        val reason = "学習信号に不自然に長い赤外線ON区間があります。元のリモコンを短く押して再取得してください。"

        listOf(false, true).forEach { dark ->
            val colors = palette(dark)
            val activity = f.open(palette = colors, device = updated)
            onMain {
                assertFalse("保存した操作が最初から展開されています。", tagged<View>(activity, "remote-saved-actions-panel").isShown)
                assertFalse("履歴・使い方が最初から展開されています。", tagged<View>(activity, "ac-details-panel").isShown)
                assertTrue(button(activity, "ac-details-toggle").isShown)
                assertEquals("保存した操作（3件）", button(activity, "remote-saved-actions-toggle").text.toString())
                assertFalse(tagged<View>(activity, "remote-ui-status").isShown)
            }
            reveal(activity, "remote-saved-actions-toggle")
            screenshot(activity, "remote-ui-ac-lower-closed-${if (dark) "dark" else "light"}.png")
            onMain { visibleClick(activity, "remote-saved-actions-toggle") }
            reveal(activity, "remote-action-grid")
            onMain {
                assertPalette(activity, colors)
                assertTrue(tagged<View>(activity, "remote-saved-actions-panel").isShown)
                badActions.forEach { action ->
                    assertFalse("不良な学習信号の送信が有効になりました。", button(activity, "remote-action:${action.id}").isEnabled)
                    val status = tagged<TextView>(activity, "remote-action-status:${action.id}")
                    assertTrue(status.isShown)
                    assertEquals("再学習が必要", status.text.toString())
                    assertEquals("短い状態表示が警告色になりました。", colors.onSurfaceVariant, status.currentTextColor)
                    assertEquals(13f, status.textSize / activity.resources.displayMetrics.scaledDensity, 0.1f)
                }
                assertTrue("正常な予備ボタンまで無効になりました。", button(activity, "remote-action:${good.id}").isEnabled)
                val inlineText = views(tagged<View>(activity, "remote-action-grid"))
                    .filterIsInstance<TextView>().joinToString("\n") { it.text.toString() }
                assertFalse("操作欄に長い診断が繰り返し表示されています。", inlineText.contains("長い赤外線ON区間"))
                val details = button(activity, "remote-action-problems")
                assertTrue(details.isShown && details.isEnabled)
                assertEquals("理由と対処を見る（2件）", details.text.toString())
            }
            reveal(activity, "remote-action-problems")
            screenshot(activity, "remote-ui-ac-problems-${if (dark) "dark" else "light"}.png")
            onMain { visibleClick(activity, "remote-action-problems") }
            instrumentation.waitForIdleSync()
            onMain {
                val details = popupTexts()
                assertTrue(details.contains("ボタンの確認"))
                badActions.forEach { action -> assertTrue("対象の操作名が診断から欠落しました。", details.contains(action.name)) }
                assertEquals("同じ原因が対象ボタンごとに重複表示されています。", 1, Regex(Regex.escape(reason)).findAll(details).count())
                assertTrue("再学習の場所が案内されません。", details.contains("機器の登録・学習"))
                popupButton("閉じる").performClick()
            }
            reveal(activity, "remote-saved-actions-toggle")
            onMain {
                visibleClick(activity, "remote-saved-actions-toggle")
                assertFalse(tagged<View>(activity, "remote-saved-actions-panel").isShown)
            }
            reveal(activity, "ac-details-toggle")
            onMain { visibleClick(activity, "ac-details-toggle") }
            reveal(activity, "ac-details-panel", visibleStartDp = 280)
            onMain {
                assertTrue("必要時に履歴・使い方を読めません。", tagged<View>(activity, "ac-details-panel").isShown)
                listOf("ac-last-sent-settings", "ac-aux-last-sent", "ac-aux-problem", "ac-state-guidance", "ac-temperature-guidance").forEach { tag ->
                    val detail = tagged<TextView>(activity, tag)
                    assertTrue("展開した補足文が非表示です：$tag", detail.isShown)
                    assertEquals("エアコンの補足文がテーマに合わず読めません：$tag", colors.onSurfaceVariant, detail.currentTextColor)
                }
                assertFalse("履歴を開くと保存操作まで開きました。", tagged<View>(activity, "remote-saved-actions-panel").isShown)
            }
            screenshot(activity, "remote-ui-ac-details-${if (dark) "dark" else "light"}.png")
            assertEquals("理由を見るだけで登録データが変わりました。", savedDevices, f.store.load())
            assertEquals(savedRaw, f.preferences.getString(InfraredRemoteStore.STORAGE_KEY, null))
            assertEquals(0, f.infraredCalls.get())
            assertNull("理由を見るだけでRemoへ接続しました。", f.server.requests.poll(100, TimeUnit.MILLISECONDS))
            f.assertNonFixtureDevices()
            f.finish()
        }
    }

    @Test
    fun staleDeviceEditKeepsAnotherDevicesChangeAndCanBeRetried() = withFixture { f ->
        val activity = f.open(learning = true, palette = palette(false))
        onMain {
            visibleClick(activity, "remote-device-management-toggle")
            views(activity.window.decorView).filterIsInstance<Button>()
                .single { it.text.toString() == "選択した機器の名前・種類を変更" }.performClick()
        }
        instrumentation.waitForIdleSync()
        val renamedGeneric = f.generic.copy(name = "変更したリモコン")
        onMain {
            WindowInspector.getGlobalWindowViews().flatMap(::views).filterIsInstance<EditText>()
                .single { it.contentDescription?.toString() == "変更する機器名" }.setText(renamedGeneric.name)
        }

        val changedAc = f.ac.copy(name = "別の画面で変更したエアコン")
        val before = f.store.load()
        f.store.save(before.map { if (it.id == changedAc.id) changedAc else it }, expected = before)
        instrumentation.waitForIdleSync()

        onMain { popupButton("保存").performClick() }
        instrumentation.waitForIdleSync()
        assertEquals(f.baseline + f.generic + changedAc, f.store.load())
        onMain {
            assertTrue(tagged<TextView>(activity, "remote-ui-status").text.contains("別の画面で登録内容が変更されました"))
            popupButton("保存").performClick()
        }
        instrumentation.waitForIdleSync()
        assertEquals(f.baseline + renamedGeneric + changedAc, f.store.load())
        assertEquals(0, f.infraredCalls.get())
    }

    private fun prepareGeneric(activity: Activity, f: Fixture) {
        onMain {
            input(activity, "登録するボタン名").setText("UI検証用に学習した電源")
            visibleClick(activity, "remote-learning-connection-toggle")
            input(activity, "学習用RemoのIPアドレス").setText(f.server.host)
            visibleClick(activity, "remote-learning-next")
        }
        instrumentation.waitForIdleSync()
        onMain { assertTrue(button(activity, "remote-learning-receive").isShown); assertTrue(button(activity, "remote-learning-receive").isEnabled) }
    }

    private inner class Fixture(val context: Context, val server: LoopbackServer, val baseline: List<IrRemoteDevice>, val generic: IrRemoteDevice, val ac: IrRemoteDevice) {
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences)
        val infraredCalls = AtomicInteger()
        private val activities = CopyOnWriteArrayList<Activity>()
        fun track(activity: Activity) { activities.add(activity) }
        fun open(learning: Boolean = false, palette: RemoteUiPalette, device: IrRemoteDevice = generic): InfraredRemotesActivity {
            check(preferences.edit().putString(SELECTION_KEY, device.id).commit())
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            val callback = ActivityLifecycleCallback { activity, stage ->
                if (activity is InfraredRemotesActivity && stage == Stage.CREATED) {
                    val forbidden: (RemoSignal) -> Unit = { infraredCalls.incrementAndGet(); error("Native UI tests must not emit infrared") }
                    InfraredRemotesActivity::class.java.getDeclaredField("transmitSignal").apply { isAccessible = true }.set(activity, forbidden)
                }
            }
            monitor.addLifecycleCallback(callback)
            val activity = try { instrumentation.startActivitySync(RemoteUiStyle.withPalette(
                if (learning) InfraredRemotesActivity.learningIntent(context) else InfraredRemotesActivity.operationIntent(context), palette)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as InfraredRemotesActivity }
                finally { monitor.removeLifecycleCallback(callback) }
            track(activity); instrumentation.waitForIdleSync()
            waitUntil("リモコン画面を表示できません。") { onMain { activity.hasWindowFocus() } }
            return activity
        }
        fun finish() { activities.reversed().forEach { activity -> onMain { if (!activity.isFinishing) activity.finish() } }; activities.clear(); instrumentation.waitForIdleSync() }
        fun assertOriginalDevices() { assertEquals(baseline + generic + ac, store.load()) }
        fun assertNonFixtureDevices() { assertEquals(baseline, store.load().filterNot { it.id == generic.id || it.id == ac.id }) }
    }

    private fun withFixture(test: (Fixture) -> Unit) = LoopbackServer().use { server ->
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val store = InfraredRemoteStore(preferences); val baseline = store.load()
        val hadSelection = preferences.contains(SELECTION_KEY); val selection = preferences.getString(SELECTION_KEY, null)
        val hadHost = preferences.contains("host"); val host = preferences.getString("host", null)
        val diagnostics = ReceiveDiagnosticSnapshot(context)
        val names = listOf("電源", "リビングの天井照明を普段の明るさで点灯する長い操作名", "入力切替", "音量を少し上げる", "ディスク再生", "停止", "常夜灯をとても暗い明るさに変更する追加の長い名前")
        val generic = IrRemoteDevice(UUID.randomUUID().toString(), "長い名前のあるリビング用リモコン", "その他", names.map {
            IrRemoteAction(UUID.randomUUID().toString(), it, signal, IrPlaybackMode.ORIGINAL)
        })
        val ac = IrRemoteDevice(UUID.randomUUID().toString(), "画面検証用のエアコン", "エアコン", remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val ids = setOf(generic.id, ac.id); val f = Fixture(context, server, baseline, generic, ac)
        var primaryFailure: Throwable? = null
        try { store.save(baseline + generic + ac, expected = baseline); test(f) }
        catch (error: Throwable) { primaryFailure = error; throw error }
        finally {
            val cleanup = listOf<() -> Unit>(
                { server.release(); f.finish(); server.awaitIdle(); settle() },
                { val current = store.load(); val remaining = current.filterNot { it.id in ids }; if (remaining != current) store.save(remaining, expected = current) },
                {
                    val sessions = AcSettingLearningStore(context)
                    val raw = context.getSharedPreferences(AcSettingLearningStore.PREFERENCES_NAME, Context.MODE_PRIVATE).getString(AcSettingLearningStore.STORAGE_KEY, null)
                    val others = raw?.let(AcSettingLearningJson::decode).orEmpty().filterNot { it.deviceId in ids }
                    ids.forEach(sessions::removeDeviceSessions)
                    val after = context.getSharedPreferences(AcSettingLearningStore.PREFERENCES_NAME, Context.MODE_PRIVATE).getString(AcSettingLearningStore.STORAGE_KEY, null)
                    assertEquals(others, after?.let(AcSettingLearningJson::decode).orEmpty())
                },
                {
                    val editor = preferences.edit()
                    if (preferences.getString(SELECTION_KEY, null) in ids) { if (hadSelection) editor.putString(SELECTION_KEY, selection) else editor.remove(SELECTION_KEY) }
                    if (preferences.getString("host", null) == server.host) { if (hadHost) editor.putString("host", host) else editor.remove("host") }
                    check(editor.commit())
                },
                diagnostics::restore,
            )
            var cleanupFailure: Throwable? = null
            cleanup.forEach { action -> runCatching(action).exceptionOrNull()?.let { error -> if (cleanupFailure == null) cleanupFailure = error else cleanupFailure?.addSuppressed(error) } }
            cleanupFailure?.let { if (primaryFailure == null) throw it else primaryFailure?.addSuppressed(it) }
        }
    }

    private data class Response(val status: Int, val body: String, val gate: CountDownLatch? = null, val allowDisconnect: Boolean = false, val serverHeader: String? = null)
    private inner class LoopbackServer : AutoCloseable {
        val requests = LinkedBlockingQueue<Map<String, String>>()
        private val responses = LinkedBlockingQueue<Response>(); private val all = CopyOnWriteArrayList<Response>()
        private val listener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val host = "127.0.0.1:${listener.localPort}"; val marker = "Remo/native-ui-${UUID.randomUUID()}"
        private val active = AtomicReference<Socket?>(); private val failure = AtomicReference<Throwable?>()
        private val thread = Thread({
            while (!listener.isClosed) try { listener.accept().use { socket ->
                active.set(socket)
                try {
                    socket.soTimeout = 2_000
                    val first = readLine(socket.getInputStream()).split(' ', limit = 3)
                    require(first.size == 3 && first[0] == "GET" && first[1] == "/messages")
                    val headers = mutableMapOf("method" to first[0], "path" to first[1])
                    while (true) { val line = readLine(socket.getInputStream()); if (line.isEmpty()) break; val colon = line.indexOf(':'); require(colon > 0); headers[line.substring(0, colon).lowercase(Locale.ROOT)] = line.substring(colon + 1).trim() }
                    requests.put(headers)
                    val response = checkNotNull(responses.poll(3, TimeUnit.SECONDS)); check(response.gate?.await(5, TimeUnit.SECONDS) != false)
                    val bytes = response.body.toByteArray(Charsets.UTF_8)
                    try { socket.getOutputStream().apply {
                        write(("HTTP/1.1 ${response.status} Fixture\r\nServer: ${response.serverHeader ?: marker}\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)); write(bytes); flush()
                    } } catch (error: IOException) { if (!response.allowDisconnect) throw error }
                } finally { active.compareAndSet(socket, null) }
            } } catch (error: Throwable) { if (!listener.isClosed) failure.set(error); break }
        }, "remote-ui-loopback").apply { isDaemon = true; start() }
        fun enqueue(response: Response) { all.add(response); responses.put(response) }
        fun nextGet() { val request = checkNotNull(requests.poll(5, TimeUnit.SECONDS)); assertEquals("GET", request["method"]); assertEquals("curl", request["x-requested-with"]) }
        fun release() { all.forEach { it.gate?.countDown() } }
        fun awaitIdle() { waitUntil("Loopback応答が完了しません。") { active.get() == null }; failure.get()?.let { throw AssertionError("Loopback failed", it) } }
        override fun close() { release(); listener.close(); active.get()?.close(); thread.interrupt(); thread.join(1_000); assertFalse(thread.isAlive); failure.get()?.let { throw AssertionError("Loopback failed", it) } }
        private fun readLine(input: InputStream): String { val text = StringBuilder(); while (true) { val next = input.read(); require(next >= 0 && text.length < 8_192); if (next == 10) return text.toString().removeSuffix("\r"); text.append(next.toChar()) } }
    }

    private fun assertPalette(activity: Activity, expected: RemoteUiPalette) {
        assertEquals(expected, RemoteUiStyle(activity).colors)
        val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        assertEquals("画面背景に主テーマの色が反映されません。", expected.background, background(root))
        assertTrue("上部バーがありません。", tagged<View>(activity, "remote-ui-top-bar").isShown)
        val title = tagged<TextView>(activity, "remote-ui-title")
        assertEquals(expected.onSurface, title.currentTextColor)
    }
    private fun background(view: View): Int = when (val background = view.background) { is ColorDrawable -> background.color; is GradientDrawable -> checkNotNull(background.color).defaultColor; else -> error("Unexpected native background") }
    private fun palette(dark: Boolean): RemoteUiPalette = if (dark) RemoteUiPalette(
        isDark = true, background = 0xFF141218.toInt(), surface = 0xFF141218.toInt(), surfaceContainer = 0xFF36343B.toInt(),
        onSurface = 0xFFE6E0E9.toInt(), onSurfaceVariant = 0xFFCAC4D0.toInt(), primary = 0xFFD0BCFF.toInt(), onPrimary = 0xFF381E72.toInt(),
        primaryContainer = 0xFF4F378B.toInt(), onPrimaryContainer = 0xFFEADDFF.toInt(), outline = 0xFF938F99.toInt(), outlineVariant = 0xFF49454F.toInt(),
        error = 0xFFF2B8B5.toInt(), onError = 0xFF601410.toInt(), errorContainer = 0xFF8C1D18.toInt(), onErrorContainer = 0xFFF9DEDC.toInt(),
    ) else RemoteUiPalette(
        isDark = false, background = Color.WHITE, surface = Color.WHITE, surfaceContainer = 0xFFE6E0E9.toInt(),
        onSurface = 0xFF1F1F1F.toInt(), onSurfaceVariant = 0xFF49454F.toInt(), primary = 0xFF6650A4.toInt(), onPrimary = Color.WHITE,
        primaryContainer = 0xFFEADDFF.toInt(), onPrimaryContainer = 0xFF21005D.toInt(), outline = 0xFF79747E.toInt(), outlineVariant = 0xFFCAC4D0.toInt(),
        error = 0xFFB3261E.toInt(), onError = Color.WHITE, errorContainer = 0xFFF9DEDC.toInt(), onErrorContainer = 0xFF410E0B.toInt(),
    )
    private fun assertPrimaryFill(button: Button, palette: RemoteUiPalette) {
        assertTrue("主ボタンが無効です。", button.isEnabled)
        val bitmap = Bitmap.createBitmap(button.width, button.height, Bitmap.Config.ARGB_8888)
        try {
            button.draw(Canvas(bitmap))
            assertEquals("有効な主ボタンの強調色が表示されません。", palette.primary,
                bitmap.getPixel(button.width / 2, (button.paddingTop / 2).coerceAtLeast(1)))
        } finally { bitmap.recycle() }
    }
    private fun frames(activity: Activity) { val frames = CountDownLatch(1); onMain { activity.window.decorView.postOnAnimation { activity.window.decorView.postOnAnimation { frames.countDown() } } }; assertTrue(frames.await(2, TimeUnit.SECONDS)); instrumentation.waitForIdleSync() }
    private fun screenshot(activity: Activity, name: String) { SystemClock.sleep(3_600); frames(activity); val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()); try { File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } } finally { bitmap.recycle() } }
    private fun reveal(activity: Activity, tag: String, visibleStartDp: Int? = null) {
        frames(activity)
        onMain {
            val view = tagged<View>(activity, tag)
            assertTrue("表示されていない内容は開けません：$tag", view.isShown)
            val height = visibleStartDp?.let { minOf(view.height, (it * activity.resources.displayMetrics.density).toInt()) } ?: view.height
            view.requestRectangleOnScreen(Rect(0, 0, view.width, height), true)
        }
        frames(activity)
        onMain { assertTrue("画面内へ表示できません：$tag", tagged<View>(activity, tag).getGlobalVisibleRect(Rect())) }
    }
    private fun rect(view: View): Rect = IntArray(2).also(view::getLocationOnScreen).let { Rect(it[0], it[1], it[0] + view.width, it[1] + view.height) }
    private fun visibleClick(activity: Activity, tag: String) { val control = button(activity, tag); assertTrue("非表示の操作です：$tag", control.isShown); assertTrue("無効の操作です：$tag", control.isEnabled); control.performClick() }
    private fun button(activity: Activity, tag: String) = tagged<Button>(activity, tag)
    private fun input(activity: Activity, description: String) = views(activity.window.decorView).filterIsInstance<EditText>().single { it.contentDescription?.toString() == description }
    @Suppress("UNCHECKED_CAST") private fun <T : View> tagged(activity: Activity, tag: String): T = views(activity.window.decorView).single { it.tag == tag } as T
    private fun popupTexts() = WindowInspector.getGlobalWindowViews().flatMap(::views).filterIsInstance<TextView>().joinToString("\n") { it.text.toString() }
    private fun popupButton(text: String) = WindowInspector.getGlobalWindowViews().flatMap(::views).filterIsInstance<Button>().single { it.text.toString() == text && it.isShown }
    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
    private fun settle() { instrumentation.waitForIdleSync(); SystemClock.sleep(180); instrumentation.waitForIdleSync() }
    private fun waitUntil(message: String, condition: () -> Boolean) { val end = SystemClock.elapsedRealtime() + 6_000; while (!condition()) { if (SystemClock.elapsedRealtime() >= end) fail(message); SystemClock.sleep(15) } }
    private fun <T> onMain(block: () -> T): T { if (Looper.myLooper() == Looper.getMainLooper()) return block(); var result: Result<T>? = null; instrumentation.runOnMainSync { result = runCatching(block) }; return checkNotNull(result).getOrThrow() }
    private companion object { const val SELECTION_KEY = "selected_device_id" }
}
