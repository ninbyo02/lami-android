package io.github.ninbyo02.remotest

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.text.InputType
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import io.github.ninbyo02.lami.infrared.InfraredRemotesActivity

/** Standalone Local API probe; no LAMI, cloud, or account initialization is needed. */
class RemoTestActivity : Activity() {
    private val preferences by lazy { getSharedPreferences("remo_test", MODE_PRIVATE) }
    private val store by lazy { RemoSignalStore(preferences) }
    private val diagnostics by lazy { RemoDiagnostics(this) }
    private val worker = Executors.newSingleThreadExecutor()
    private val savedSignals = mutableListOf<SavedRemoSignal>()
    private val logs = ArrayDeque<String>()
    private val actionButtons = mutableListOf<Button>()
    private val savedActionButtons = mutableListOf<Button>()
    private var currentSignal: RemoSignal? = null
    private var busy = false
    private var storageAvailable = true

    private lateinit var hostInput: EditText
    private lateinit var nameInput: EditText
    private lateinit var statusView: TextView
    private lateinit var signalInfoView: TextView
    private lateinit var jsonView: TextView
    private lateinit var logView: TextView
    private lateinit var savedList: LinearLayout
    private lateinit var saveButton: Button
    private lateinit var currentSendButton: Button
    private lateinit var copyButton: Button
    private lateinit var shortPressInput: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        worker.execute { runCatching { diagnostics.cleanupReceiveDiagnostics() } }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setBackgroundColor(Color.rgb(244, 247, 246))
        }
        val content = column().apply { setPadding(dp(20), dp(24), dp(20), dp(28)) }
        scroll.addView(content)
        setContentView(scroll)
        applyInsets(scroll)

        @Suppress("DEPRECATION")
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        content.addView(text("Nature Remo · v$version", 15, ACCENT, true))
        content.addView(text("赤外線テスト", 28, TEXT, true))
        content.addView(text("Remoとスマホを同じWi-Fiに接続してください。USBはRemoへの給電に使います。", 15))
        card(content, "リモコン操作") { panel ->
            panel.addView(button("登録した機器を操作（スマホから直接送信）") {
                startActivity(InfraredRemotesActivity.operationIntent(this))
            })
        }
        card(content, "機器の登録・学習") { panel ->
            panel.addView(button("機器・ボタンを登録、学習する") {
                startActivity(InfraredRemotesActivity.learningIntent(this))
            })
        }

        card(content, "1  接続先") { panel ->
            panel.addView(text("RemoのIPアドレス", 14, TEXT, true))
            hostInput = EditText(this).apply {
                id = View.generateViewId()
                hint = "例: 192.168.1.50"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                setSingleLine(true)
                setText(savedInstanceState?.getString("host") ?: preferences.getString("host", ""))
                contentDescription = "RemoのIPアドレス"
            }
            panel.addView(hostInput)
            panel.addView(text("IPはルーターの接続端末一覧などで確認できます。ホスト名・ポート番号も指定できます。", 13, MUTED))
            statusView = text("接続先を入力し、下のボタンで受信を試してください。", 14)
                .apply {
                    // Keep every control below this card in place while status messages change.
                    setLines(3)
                    // Japanese/Latin fallback fonts can change measured line metrics per message.
                    height = lineHeight * 3 + compoundPaddingTop + compoundPaddingBottom
                    ellipsize = TextUtils.TruncateAt.END
                }
            panel.addView(statusView)
        }

        card(content, "2  リモコンの信号を受信") { panel ->
            panel.addView(text("元のリモコンをRemoに向けてボタンを短く押してから、「受信データを取得」を押してください。", 15))
            panel.addView(button("受信データを取得") { receiveSignal() })
            panel.addView(text("Remoが直近に受信した信号を読みます。新しい信号が届いていないと、前回と同じデータが返ることがあります。", 13, MUTED))
            signalInfoView = text("受信データはまだありません。", 14, TEXT, true)
            panel.addView(signalInfoView)
            jsonView = text("", 12).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                maxHeight = dp(180)
                isVerticalScrollBarEnabled = true
                movementMethod = android.text.method.ScrollingMovementMethod()
            }
            panel.addView(jsonView)
            nameInput = EditText(this).apply {
                id = View.generateViewId()
                hint = "保存名（例: 照明 電源）"
                setSingleLine(true)
                setText(savedInstanceState?.getString("name").orEmpty())
                contentDescription = "信号の保存名"
            }
            panel.addView(nameInput)
            saveButton = button("名前を付けて保存") { saveCurrentSignal() }
            panel.addView(saveButton)
            shortPressInput = CheckBox(this).apply {
                text = "短押しで送信（音量ボタン向け）"
                isChecked = preferences.getBoolean("short_press_playback", true)
                setTextColor(TEXT)
                setOnCheckedChangeListener { _, checked ->
                    preferences.edit().putBoolean("short_press_playback", checked).apply()
                    if (::savedList.isInitialized) renderSavedSignals()
                }
            }
            panel.addView(shortPressInput)
            panel.addView(text("学習した信号に長押しの繰り返しがある場合、送信時だけ短くします。保存した信号の送信にも適用します。", 13, MUTED))
            currentSendButton = button("この信号を送信") { currentSignal?.let { sendSignal(it, "受信した信号") } }
            panel.addView(currentSendButton)
            copyButton = button("JSONをコピー") {
                currentSignal?.let { signal ->
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("Nature Remo IR", signal.prettyJson))
                    report("受信データのJSONをコピーしました。")
                }
            }
            panel.addView(copyButton)
            panel.addView(text("送信ボタンを押すと、実際に家電へ赤外線を送ります。", 13, MUTED))
        }

        card(content, "3  保存した信号") { panel ->
            panel.addView(text("保存データはこのアプリ内に残り、次回起動時にも使えます。", 13, MUTED))
            savedList = column()
            panel.addView(savedList)
        }

        card(content, "通信ログ") { panel ->
            panel.addView(text("長い内容は、この枠の中をスクロールして確認できます。", 13, MUTED))
            logView = text("", 12).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                movementMethod = android.text.method.ScrollingMovementMethod()
                isVerticalScrollBarEnabled = true
                keepLogGesturesInside(this)
            }
            panel.addView(logView, LinearLayout.LayoutParams(-1, dp(200)))
        }

        try {
            savedSignals.addAll(store.load())
        } catch (error: Exception) {
            storageAvailable = false
            report("保存データを読み込めません。元データは保持しています。${error.message.orEmpty()}", true)
        }
        savedInstanceState?.getString("signal")?.let { json ->
            runCatching { RemoSignal.parse(json) }.getOrNull()?.let { showSignal(it) }
        }
        renderSavedSignals()
        updateButtons()

        hostInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentSignal = null
                signalInfoView.text = "接続先を変更しました。受信データを取得してください。"
                jsonView.text = ""
                preferences.edit().putString("host", s.toString().trim()).apply()
                updateButtons()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun receiveSignal() {
        var response: RemoHttpResponse? = null
        val client = clientOrReport { response = it } ?: return
        currentSignal = null
        signalInfoView.text = "取得中…"
        jsonView.text = ""
        runRequest("受信データを取得中…", {
            runCatching { diagnostics.recordReceiveAttempt() }
            val signal = try {
                client.receive()
            } catch (error: Exception) {
                runCatching { diagnostics.recordReceiveFailure(error, response) }
                throw error
            }
            runCatching { diagnostics.recordReceiveResult(signal, response) }
            signal
        }) { signal ->
            if (signal == null) {
                signalInfoView.text = "受信データはありません。"
                report("信号がありません。リモコンをRemoに向けて押し、もう一度取得してください。")
            } else {
                showSignal(signal)
                report("受信データを取得しました。${signal.frequencyKhz} kHz / ${signal.pulseCount}区間")
            }
        }
    }

    private fun sendSignal(signal: RemoSignal, label: String) {
        val client = clientOrReport() ?: return
        val playback = playbackSignal(signal)
        val mode = if (playback != signal) "（短押し）" else ""
        runRequest("「$label」$mode を送信中…", { client.send(playback) }) {
            report("「$label」$mode を送信しました。家電の反応を確認してください。")
        }
    }

    private fun playbackSignal(signal: RemoSignal): RemoSignal =
        if (shortPressInput.isChecked) RemoSignalPlayback.singlePress(signal) else signal

    private fun clientOrReport(onResponse: ((RemoHttpResponse) -> Unit)? = null): RemoLocalClient? = try {
        val host = hostInput.text.toString().trim()
        RemoLocalClient(host, onResponse).also {
            preferences.edit().putString("host", host).apply()
        }
    } catch (error: Exception) {
        report(error.message ?: "RemoのIPアドレスを確認してください。", true)
        null
    }

    private fun <T> runRequest(message: String, request: () -> T, onSuccess: (T) -> Unit) {
        if (busy) return
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(hostInput.windowToken, 0)
        busy = true
        updateButtons()
        report(message)
        worker.execute {
            val result = runCatching(request)
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                busy = false
                result.fold(
                    onSuccess = onSuccess,
                    onFailure = { error ->
                        if (currentSignal == null) {
                            signalInfoView.text = if (error is RemoException && error.kind == RemoErrorKind.INVALID_RESPONSE)
                                "受信したデータを表示できませんでした。" else "受信データを取得できませんでした。"
                        }
                        report(error.message ?: "通信に失敗しました。", true)
                    },
                )
                updateButtons()
            }
        }
    }

    private fun showSignal(signal: RemoSignal) {
        currentSignal = signal
        signalInfoView.text = "${signal.frequencyKhz} kHz  ·  ${signal.pulseCount}区間"
        jsonView.text = signal.prettyJson
    }

    private fun saveCurrentSignal() {
        val signal = currentSignal ?: return
        val name = nameInput.text.toString().trim()
        if (name.isEmpty()) {
            nameInput.error = "保存名を入力してください。"
            nameInput.requestFocus()
            return
        }
        val entry = SavedRemoSignal(UUID.randomUUID().toString(), name, signal)
        val updated = savedSignals + entry
        try {
            store.save(updated)
            savedSignals.add(entry)
            renderSavedSignals()
            report("「$name」を保存しました。")
        } catch (error: Exception) {
            report("保存に失敗しました。${error.message.orEmpty()}", true)
        }
    }

    private fun renderSavedSignals() {
        savedList.removeAllViews()
        actionButtons.removeAll(savedActionButtons.toSet())
        savedActionButtons.clear()
        if (!storageAvailable) {
            savedList.addView(text("保存データの読み込みエラーです。通信・受信データのコピーは利用できます。", 14, ERROR))
        } else if (savedSignals.isEmpty()) {
            savedList.addView(text("保存した信号はまだありません。", 14, MUTED))
        }
        savedSignals.forEach { entry ->
            val row = column().apply { setPadding(0, dp(10), 0, dp(10)) }
            row.addView(text(entry.name, 16, TEXT, true))
            row.addView(text("${entry.signal.frequencyKhz} kHz / ${entry.signal.pulseCount}区間", 12, MUTED))
            val playback = playbackSignal(entry.signal)
            if (playback != entry.signal) {
                val durationMs = playback.data.sumOf { it.toLong() } / 1_000
                row.addView(text("短押しで送信（約 ${durationMs} ms）", 13, ACCENT))
            } else {
                row.addView(text("学習した長さで送信", 13, MUTED))
            }
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val send = button("送信") { sendSignal(entry.signal, entry.name) }
            val delete = button("削除") { deleteSignal(entry) }
            savedActionButtons.addAll(listOf(send, delete))
            actions.addView(send, LinearLayout.LayoutParams(0, -2, 1f))
            actions.addView(delete, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(actions)
            savedList.addView(row)
        }
        updateButtons()
    }

    private fun deleteSignal(entry: SavedRemoSignal) {
        val updated = savedSignals.filterNot { it.id == entry.id }
        try {
            store.save(updated)
            savedSignals.removeAll { it.id == entry.id }
            renderSavedSignals()
            report("「${entry.name}」を削除しました。")
        } catch (error: Exception) {
            report("削除内容を保存できませんでした。${error.message.orEmpty()}", true)
        }
    }

    private fun updateButtons() {
        actionButtons.forEach { it.isEnabled = !busy }
        hostInput.isEnabled = !busy
        nameInput.isEnabled = !busy
        shortPressInput.isEnabled = !busy
        saveButton.isEnabled = !busy && currentSignal != null && storageAvailable
        currentSendButton.isEnabled = !busy && currentSignal != null
        copyButton.isEnabled = !busy && currentSignal != null
    }

    private fun report(message: String, error: Boolean = false) {
        statusView.text = message
        statusView.contentDescription = message
        statusView.setTextColor(if (error) ERROR else TEXT)
        if (error) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        val time = SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(Date())
        logs.addFirst("$time  $message")
        while (logs.size > 12) logs.removeLast()
        if (::logView.isInitialized) {
            logView.text = logs.joinToString("\n\n")
            logView.scrollTo(0, 0)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("host", hostInput.text.toString())
        outState.putString("name", nameInput.text.toString())
        currentSignal?.let { outState.putString("signal", it.toJson()) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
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

    private fun card(parent: LinearLayout, title: String, populate: (LinearLayout) -> Unit) {
        val panel = column().apply {
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16).toFloat()
            }
        }
        panel.addView(text(title, 18, TEXT, true))
        populate(panel)
        parent.addView(panel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    @SuppressLint("ClickableViewAccessibility") // Clicks and text selection stay with TextView.
    private fun keepLogGesturesInside(log: TextView) {
        log.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.parent.requestDisallowInterceptTouchEvent(
                    view.canScrollVertically(-1) || view.canScrollVertically(1),
                )
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.parent.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
    }

    private fun text(value: String, size: Int, color: Int = TEXT, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        setPadding(0, dp(5), 0, dp(5))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        minHeight = dp(48)
        setTextColor(ACCENT)
        setOnClickListener { action() }
        actionButtons.add(this)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        val TEXT = Color.rgb(28, 48, 45)
        val MUTED = Color.rgb(91, 109, 105)
        val ACCENT = Color.rgb(20, 121, 107)
        val ERROR = Color.rgb(174, 40, 40)
    }
}
