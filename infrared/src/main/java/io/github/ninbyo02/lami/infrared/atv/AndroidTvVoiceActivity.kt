package io.github.ninbyo02.lami.infrared.atv

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import java.io.IOException
import java.util.concurrent.Executors

/** TV-displayed-code pairing and one-phrase audio. This never sends an infrared or REST command. */
class AndroidTvVoiceActivity : Activity() {
    private val preferences by lazy { getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, MODE_PRIVATE) }
    private val devices by lazy { InfraredRemoteStore(preferences) }
    private val connections by lazy { AtvConnectionStore(this) }
    private val identities by lazy { AtvIdentityStore(this) }
    private val worker = Executors.newSingleThreadExecutor()
    private val pairingLock = Any()
    private var pairingGeneration = 0
    private var pairingSession: AtvPairing? = null
    private var pairingBusy = false
    private var pairingReady = false
    private var voiceController: AtvVoiceController? = null
    private var voiceGeneration = 0
    private var voiceRequested = false
    private var voiceCancelled = false
    private var resumed = false
    private var autoStartPending = false
    private var resumeAfterAutoPermission = false
    private var voiceFailed = false
    private var cueGenerator: ToneGenerator? = null
    private lateinit var status: TextView
    private lateinit var address: EditText
    private lateinit var code: EditText
    private lateinit var pairStart: Button
    private lateinit var pairFinish: Button
    private lateinit var pairCancel: Button
    private lateinit var speak: Button
    private lateinit var allowMicrophone: Button
    private lateinit var openPairing: Button
    private var target: IrRemoteDevice? = null
    private val deviceId by lazy { intent.getStringExtra(EXTRA_DEVICE_ID).orEmpty() }
    private val pairingScreen by lazy { intent.getBooleanExtra(EXTRA_PAIRING, false) }

    // Private seams let native tests exercise the exact UI without a real TV or microphone.
    private var identityProvider: () -> AtvClientIdentity = { identities.get() }
    private var pairingFactory: (String, AtvClientIdentity) -> AtvPairing = { host, identity -> AtvPairingSession(host, identity) }
    private var transportFactory: (AtvConnection, AtvClientIdentity) -> AtvVoiceTransport = { connection, identity ->
        AtvRemoteVoiceClient(connection, identity)
    }
    private var sourceFactory: () -> AtvVoiceSource = { AndroidMicrophoneSource() }
    private var microphonePermission: () -> Boolean = { checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }
    private var readinessCue: () -> Unit = { playReadinessCue() }
    private var requestMicrophonePermission: () -> Unit = {
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE_PERMISSION)
    }

    private val stopDeadline = Runnable { stopTalking(true) }
    private val releaseCue = Runnable { stopReadinessCue() }
    private val autoStartVoice = Runnable { consumeAutoStart() }
    private val selectionListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "selected_device_id" || key == InfraredRemoteStore.STORAGE_KEY) {
            if (!validTarget()) {
                cancelPairing()
                stopTalking(false)
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        target = readTarget()
        if (target == null) { finish(); return }
        // Only a fresh, explicit microphone gesture can start this screen automatically.
        // A restored screen, pairing screen or later resume never creates a new utterance.
        autoStartPending = savedInstanceState == null && !pairingScreen && intent.getBooleanExtra(EXTRA_AUTO_START, false)
        val body = column().apply { setPadding(dp(20), dp(20), dp(20), dp(28)) }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(244, 247, 246)); isFillViewport = true; addView(body)
        }
        setContentView(scroll)
        applyInsets(scroll)
        body.addView(button("戻る") { finish() })
        body.addView(label(if (pairingScreen) "Android TVとペア設定" else "TVの音声入力", 26, true))
        body.addView(label("対象：「${target!!.name}」", 17, true))
        status = label("", 14).apply {
            minLines = if (pairingScreen) 3 else 5
            maxLines = if (pairingScreen) 8 else 5
            contentDescription = "Android TV音声入力の状況"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(status)
        if (pairingScreen) buildPairing(body) else buildVoice(body)
        preferences.registerOnSharedPreferenceChangeListener(selectionListener)
        updateEnabled()
    }

    private fun buildPairing(body: LinearLayout) {
        body.addView(label("TVとスマホを同じネットワークに接続し、TVの電源を入れてください。TV画面に表示されるコードで、このスマホを登録します。事前共有キーは使いません。", 15))
        address = EditText(this).apply {
            hint = "TVのIPアドレス"; contentDescription = "Android TVのIPアドレス"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            val saved = runCatching { connections.get(deviceId) }.getOrNull()?.host
            val hint = preferences.getString("tv_text_host_hint_$deviceId", "").orEmpty()
            setText(saved ?: (Uri.parse(hint).host ?: hint))
        }
        body.addView(address)
        pairStart = button("TVに認証コードを表示") { startPairing() }
        body.addView(pairStart)
        code = EditText(this).apply {
            hint = "TV画面の6桁コード"; contentDescription = "TV画面のペア設定コード"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setSingleLine(true); filters = arrayOf(InputFilter.LengthFilter(6)); isSaveEnabled = false
        }
        body.addView(code)
        pairFinish = button("このコードでペア設定") { finishPairing() }
        body.addView(pairFinish)
        pairCancel = button("ペア設定を中止") { cancelPairing(); showStatus("ペア設定を中止しました。"); updateEnabled() }
        body.addView(pairCancel)
        showStatus("TVのIPアドレスを確認し、認証コードを表示してください。")
    }

    private fun buildVoice(body: LinearLayout) {
        body.addView(label("準備完了の音が鳴ってから話してください。スマホのマイク音声をTVへ渡し、話し終わると自動で録音を停止します。もう一度話すときは「TVに話す」を押してください。", 15))
        allowMicrophone = button("マイクの利用を許可") {
            // A standalone permission change does not authorize a new voice session.
            resumeAfterAutoPermission = false
            requestMicrophonePermission()
        }
        body.addView(allowMicrophone)
        speak = button("TVに話す") {
            // Keep repeated clicks bound to the same session until its UI cleanup completes.
            if (voiceController != null) stopTalking(false) else startTalking()
        }.apply {
            contentDescription = "TVに話す"
            minHeight = dp(88)
        }
        // Button's normal click handles touch, Enter/DPAD and accessibility consistently. Add
        // Space as a desktop-keyboard click, without making key release end the utterance.
        speak.setOnKeyListener { view, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_SPACE) false
            else {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled && view.isEnabled) view.performClick()
                true
            }
        }
        body.addView(speak)
        body.addView(label("1回の音声入力は最大30秒です。TVの状態やアプリによって、音声検索・音声操作の対応が異なります。", 13))
        openPairing = button("Android TVとのペア設定を開く") {
            clearAutoStart()
            resumeAfterAutoPermission = false
            stopTalking(false)
            startActivity(pairingIntent(this, deviceId))
        }
        body.addView(openPairing)
        showStatus(if (connection() == null) "まずAndroid TVとのペア設定を行ってください。"
            else if (autoStartPending) "TVの音声入力を準備しています…"
            else "ペア設定済みです。「TVに話す」を押すと音声入力を開始します。")
    }

    private fun startPairing() {
        if (!resumed || pairingBusy || !validTarget()) return
        val host = try { normalizeAtvHost(address.text.toString()) } catch (error: Exception) {
            address.error = error.message; return
        }
        cancelPairing()
        val token = synchronized(pairingLock) { ++pairingGeneration }
        pairingBusy = true; pairingReady = false; code.text.clear()
        showStatus("TVに認証コードを表示しています…"); updateEnabled()
        worker.execute {
            val result = runCatching {
                val session = pairingFactory(host, identityProvider())
                val accepted = synchronized(pairingLock) {
                    if (token != pairingGeneration) false else { pairingSession = session; true }
                }
                if (!accepted) { session.close(); throw IOException("ペア設定を中止しました。") }
                session.start()
                session
            }
            runOnUiThread {
                if (token != synchronized(pairingLock) { pairingGeneration } || isDestroyed || isFinishing) return@runOnUiThread
                pairingBusy = false
                result.fold({
                    pairingReady = true
                    showStatus("TV画面に表示された6桁のコードを入力してください。")
                    code.requestFocus()
                }, { error -> cancelPairing(); showStatus(error.message ?: "TVとのペア設定を開始できませんでした。") })
                updateEnabled()
            }
        }
    }

    private fun finishPairing() {
        if (!resumed || pairingBusy || !pairingReady || !validTarget()) return
        val pin = code.text.toString().trim()
        if (!pin.matches(Regex("[0-9a-fA-F]{6}"))) { code.error = "TV画面の6桁のコードを入力してください。"; return }
        val (token, session) = synchronized(pairingLock) { pairingGeneration to pairingSession }
        if (session == null) return
        pairingBusy = true; showStatus("TVとペア設定しています…"); updateEnabled()
        worker.execute {
            val result = runCatching {
                val paired = session.finish(pin)
                synchronized(pairingLock) {
                    if (token != pairingGeneration || !validTarget()) throw IOException("対象が変わったため、接続設定は保存していません。")
                    connections.save(deviceId, paired)
                }
            }
            runOnUiThread {
                if (token != synchronized(pairingLock) { pairingGeneration } || isDestroyed || isFinishing) return@runOnUiThread
                pairingBusy = false
                result.fold({
                    cancelPairing(); code.text.clear()
                    showStatus("Android TVとのペア設定を保存しました。戻って「TVの音声入力」を利用できます。")
                }, { error ->
                    if (error !is AtvPairingCodeException) cancelPairing()
                    showStatus(error.message ?: "ペア設定に失敗しました。コードの表示からやり直してください。")
                })
                updateEnabled()
            }
        }
    }

    private fun cancelPairing() {
        val old = synchronized(pairingLock) {
            ++pairingGeneration
            pairingSession.also { pairingSession = null }
        }
        runCatching { old?.close() }
        pairingBusy = false; pairingReady = false
    }

    private fun startTalking() {
        if (pairingScreen || !resumed || !hasWindowFocus() || voiceController != null || !validTarget()) return
        if (!microphonePermission()) { showStatus("まずマイクの利用を許可してください。"); updateEnabled(); return }
        val expected = connection() ?: run { showStatus("まずAndroid TVとのペア設定を行ってください。"); return }
        val token = ++voiceGeneration
        voiceRequested = true; voiceCancelled = false; voiceFailed = false
        lateinit var controller: AtvVoiceController
        controller = AtvVoiceController(
            transportFactory = {
                if (!validTarget() || connections.get(deviceId) != expected) throw IOException("TVの接続先が変わりました。音声入力を開始し直してください。")
                transportFactory(expected, identityProvider())
            },
            sourceFactory = { sourceFactory() },
            onStartingVoice = { runOnUiThread {
                if (voiceGeneration == token && voiceController === controller && controller.isBusy &&
                    !controller.isListening && !controller.isProcessing && resumed && voiceRequested &&
                    !isDestroyed && !isFinishing) {
                    showStatus("TVに接続しました。音声入力を準備しています…")
                }
            } },
            onListening = { runOnUiThread {
                if (voiceGeneration == token && controller.isListening && resumed && voiceRequested && !isDestroyed) {
                    showStatus("話してください。話し終わると自動で停止します。")
                    readinessCue()
                    window.decorView.removeCallbacks(stopDeadline)
                    window.decorView.postDelayed(stopDeadline, 30_000)
                }
            } },
            onFailure = { error -> runOnUiThread {
                if (voiceGeneration == token && !isDestroyed) {
                    voiceFailed = true
                    showStatus(error.message ?: "TVの音声入力を利用できませんでした。")
                }
            } },
            onStopped = { runOnUiThread {
                controller.close()
                if (voiceGeneration == token && !isDestroyed) {
                    voiceRequested = false
                    if (voiceController === controller) voiceController = null
                    stopReadinessCue()
                    window.decorView.removeCallbacks(stopDeadline)
                    if (!voiceFailed) showStatus(if (voiceCancelled) "音声入力を取り消しました。"
                        else "音声入力を終了しました。TVの画面を確認してください。")
                    updateEnabled()
                }
            } },
            onProcessing = { runOnUiThread {
                if (voiceGeneration == token && controller.isBusy && voiceRequested && resumed && !isDestroyed) {
                    window.decorView.removeCallbacks(stopDeadline)
                    stopReadinessCue()
                    showStatus("TVで音声を処理しています…")
                    updateEnabled()
                }
            } },
        )
        voiceController = controller
        showStatus("TVに接続しています…")
        if (!controller.start()) voiceRequested = false
        window.decorView.removeCallbacks(stopDeadline)
        updateEnabled()
    }

    private fun consumeAutoStart() {
        if (!autoStartPending || pairingScreen || !resumed || !hasWindowFocus() || !validTarget()) return
        clearAutoStart()
        if (voiceController != null) return
        if (connection() == null) { showStatus("まずAndroid TVとのペア設定を行ってください。"); return }
        if (!microphonePermission()) {
            // Continue only the explicit remote-microphone gesture, once, after its permission
            // result. Manual permission requests and returns from Settings do not start capture.
            resumeAfterAutoPermission = true
            showStatus("TVに話すため、マイクの利用を許可してください。")
            requestMicrophonePermission()
            return
        }
        startTalking()
    }

    private fun clearAutoStart() {
        autoStartPending = false
        intent.removeExtra(EXTRA_AUTO_START)
        window.decorView.removeCallbacks(autoStartVoice)
    }

    private fun scheduleAutoStart() {
        if (autoStartPending) {
            window.decorView.removeCallbacks(autoStartVoice)
            window.decorView.post(autoStartVoice)
        }
    }

    private fun stopTalking(finishUtterance: Boolean) {
        if (pairingScreen) return
        if (!finishUtterance && voiceController?.isBusy == true) {
            voiceRequested = false
            voiceCancelled = true
            showStatus("音声入力を取り消しています…")
        }
        stopReadinessCue()
        window.decorView.removeCallbacks(stopDeadline)
        voiceController?.stop(finishUtterance)
        updateEnabled()
    }

    private fun connection(): AtvConnection? = try { connections.get(deviceId) } catch (error: Exception) {
        showStatus(error.message ?: "接続設定を確認してください。"); null
    }

    private fun readTarget(): IrRemoteDevice? = runCatching {
        if (preferences.getString("selected_device_id", deviceId) != deviceId) null
        else devices.load().singleOrNull { it.id == deviceId && it.category == "テレビ" }
    }.getOrNull()
    private fun validTarget() = readTarget() != null && !isFinishing && !isDestroyed

    private fun updateEnabled() {
        if (!::status.isInitialized) return
        if (pairingScreen && ::pairStart.isInitialized) {
            address.isEnabled = !pairingBusy && !pairingReady
            pairStart.isEnabled = !pairingBusy
            code.isEnabled = pairingReady && !pairingBusy
            pairFinish.isEnabled = pairingReady && !pairingBusy
            pairCancel.isEnabled = pairingReady || pairingBusy
        } else if (::speak.isInitialized) {
            allowMicrophone.visibility = if (microphonePermission()) View.GONE else View.VISIBLE
            val busy = voiceController != null
            speak.text = if (busy) "取り消す" else "TVに話す"
            speak.contentDescription = speak.text
            speak.isEnabled = busy || (microphonePermission() && connection() != null)
            openPairing.isEnabled = !busy
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == MICROPHONE_PERMISSION) {
            val continueExplicitRequest = resumeAfterAutoPermission
            resumeAfterAutoPermission = false
            showStatus(if (microphonePermission()) "マイクを利用できます。「TVに話す」を押してから話してください。"
                else "マイクの利用が許可されていません。端末のアプリ設定からマイクを許可できます。")
            updateEnabled()
            if (continueExplicitRequest && microphonePermission() && validTarget()) {
                autoStartPending = true
                scheduleAutoStart()
            }
        }
    }

    override fun onResume() {
        super.onResume(); resumed = true
        if (!validTarget()) { finish(); return }
        updateEnabled()
        scheduleAutoStart()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && !pairingScreen) stopTalking(false)
        if (hasFocus) scheduleAutoStart()
    }
    override fun onPause() {
        resumed = false
        clearAutoStart()
        cancelPairing(); stopTalking(false)
        super.onPause()
    }
    override fun onUserLeaveHint() {
        clearAutoStart()
        // requestPermissions can itself launch a translucent Activity and produce this hint.
        // A real departure is handled in onStop; the permission result alone cannot bypass
        // the resumed/focused checks before an explicit request continues.
        super.onUserLeaveHint()
    }
    override fun onStop() {
        clearAutoStart()
        resumeAfterAutoPermission = false
        super.onStop()
    }
    override fun onDestroy() {
        clearAutoStart(); resumeAfterAutoPermission = false
        cancelPairing(); stopReadinessCue(); voiceController?.close()
        preferences.unregisterOnSharedPreferenceChangeListener(selectionListener)
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun playReadinessCue() {
        stopReadinessCue()
        runCatching {
            ToneGenerator(AudioManager.STREAM_MUSIC, 55).also {
                cueGenerator = it
                it.startTone(ToneGenerator.TONE_PROP_BEEP, 80)
                window.decorView.postDelayed(releaseCue, 160)
            }
        }.onFailure { stopReadinessCue() }
    }

    private fun stopReadinessCue() {
        window.decorView.removeCallbacks(releaseCue)
        cueGenerator?.let { cueGenerator = null; runCatching { it.stopTone() }; runCatching { it.release() } }
    }

    private fun showStatus(value: String) { if (::status.isInitialized) status.text = value }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun label(value: String, size: Int = 15, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size.toFloat(); setTextColor(Color.rgb(28, 48, 45)); setPadding(0, dp(7), 0, dp(7))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun button(value: String, click: () -> Unit) = Button(this).apply {
        text = value; isAllCaps = false; minHeight = dp(48); setTextColor(Color.rgb(20, 121, 107))
        setOnClickListener { click() }
        background = GradientDrawable().apply { setColor(Color.rgb(230, 240, 237)); cornerRadius = dp(12).toFloat() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(5), 0, dp(5)) }
    }
    private fun applyInsets(view: View) {
        view.setOnApplyWindowInsetsListener { target, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                target.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            } else {
                @Suppress("DEPRECATION")
                target.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        view.requestApplyInsets()
    }

    companion object {
        private const val EXTRA_DEVICE_ID = "io.github.ninbyo02.lami.infrared.ATV_DEVICE_ID"
        private const val EXTRA_PAIRING = "io.github.ninbyo02.lami.infrared.ATV_PAIRING"
        private const val EXTRA_AUTO_START = "io.github.ninbyo02.lami.infrared.ATV_AUTO_START"
        private const val MICROPHONE_PERMISSION = 504
        fun voiceIntent(context: Context, deviceId: String, autoStart: Boolean = false) = Intent(context, AndroidTvVoiceActivity::class.java)
            .putExtra(EXTRA_DEVICE_ID, deviceId)
            .putExtra(EXTRA_AUTO_START, autoStart)
        fun pairingIntent(context: Context, deviceId: String) = voiceIntent(context, deviceId).putExtra(EXTRA_PAIRING, true)
    }
}
