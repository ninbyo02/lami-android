package io.github.ninbyo02.lami.infrared

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.View
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import io.github.ninbyo02.remotest.RemoDiagnostics
import io.github.ninbyo02.remotest.RemoErrorKind
import io.github.ninbyo02.remotest.RemoException
import io.github.ninbyo02.remotest.RemoHttpResponse
import io.github.ninbyo02.remotest.RemoLocalClient
import io.github.ninbyo02.remotest.RemoSignal
import io.github.ninbyo02.remotest.RemoSignalReceiver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** Collects original AC setting samples, with explicit registration of verified swing samples. No transmitter is called. */
class AcSettingLearningActivity : Activity() {
    private val ui by lazy { RemoteUiStyle(this) }
    private val preferences by lazy { getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, MODE_PRIVATE) }
    private val devices by lazy { InfraredRemoteStore(preferences) }
    private val samples by lazy { AcSettingLearningStore(this) }
    private val diagnostics by lazy { RemoDiagnostics(this) }
    private val worker = Executors.newSingleThreadExecutor()
    private val deviceId by lazy { intent.getStringExtra(EXTRA_DEVICE_ID).orEmpty() }
    private var target: IrRemoteDevice? = null
    private var session: AcSettingLearningSession? = null
    private var mode = AcLearningMode.TEMPERATURE
    private var selectedTimerMinutes: Int? = null
    private var readable = true
    private var rendering = false
    private var renderedSteps = emptyList<String>()
    private var shownCaptureId: String? = null
    private var lastReceiveDetails: String? = null
    private var swingPlanEligible = false
    private var waiting = false
    private var generation = 0L
    private var cancellation: AtomicBoolean? = null
    private var future: Future<*>? = null
    private var endpoint: String? = null
    @Volatile private var resumed = false
    // The production limit is 20 seconds; native tests can shorten their loopback timeout.
    private var receiveTimeoutMillis = 20_000L
    private var swingCapabilities: () -> PhoneIrCapabilities = { PhoneInfraredSender(this).capabilities() }
    private lateinit var modeChoice: Spinner
    private lateinit var timerChoice: Spinner
    private lateinit var timerLabel: TextView
    private lateinit var stepChoice: Spinner
    private lateinit var pressedChoice: Spinner
    private lateinit var pressedLabel: TextView
    private lateinit var host: EditText
    private lateinit var progress: TextView
    private lateinit var condition: TextView
    private lateinit var instructions: TextView
    private lateinit var diagnosis: TextView
    private lateinit var status: TextView
    private lateinit var receive: Button
    private lateinit var cancel: Button
    private lateinit var confirm: Button
    private lateinit var details: Button
    private lateinit var sameSignal: CheckBox
    private lateinit var historyButton: Button
    private lateinit var history: TextView
    private lateinit var registerSwing: Button
    private lateinit var swingRegistrationInfo: TextView
    private lateinit var timerGroup: LinearLayout
    private lateinit var reviewCard: LinearLayout
    private lateinit var recognizedCondition: TextView
    private lateinit var stageConditions: TextView
    private lateinit var stageReceive: TextView
    private lateinit var stageConfirm: TextView
    private lateinit var connectionSettings: LinearLayout
    private lateinit var connectionToggle: Button

    private val targetListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "selected_device_id" || key == InfraredRemoteStore.STORAGE_KEY) {
            runOnUiThread {
                if (!validTarget()) {
                    cancelReception("対象の機器が変わったため、取得を取り消しました。")
                    finish()
                } else if (::registerSwing.isInitialized) {
                    renderSwingRegistration()
                    updateControls()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        RemoteUiStyle.prepare(this)
        super.onCreate(savedInstanceState)
        RemoteUiStyle.applyWindow(this)
        target = readTarget()
        if (target == null) { finish(); return }
        mode = savedInstanceState?.getString("mode")?.let { name ->
            runCatching { AcLearningMode.valueOf(name) }.getOrNull()
        } ?: AcLearningMode.TEMPERATURE
        selectedTimerMinutes = savedInstanceState?.getInt("timer_minutes", 0)?.takeIf { it in AC_LEARNING_TIMER_MINUTES }
        lastReceiveDetails = savedInstanceState?.getString("receive_details")
        val content = column().apply { setPadding(dp(16), dp(8), dp(16), dp(20)) }
        val scroll = ScrollView(this).apply {
            isFillViewport = true; isVerticalScrollBarEnabled = false; addView(content)
        }
        val screen = column().apply {
            tag = "ac-setting-learning-screen"
            setBackgroundColor(ui.colors.background)
            addView(ui.topBar("エアコンの設定を学習") { finish() }, LinearLayout.LayoutParams(-1, dp(48)))
            addView(text("対象 · ${target!!.name}", 13, true).apply {
                tag = "ac-learning-device"
                setTextColor(ui.colors.onSurfaceVariant)
                setPadding(dp(20), dp(2), dp(20), dp(8))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val stages = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(10))
        }
        stageConditions = stage("1  条件", "ac-learning-stage-conditions")
        stageReceive = stage("2  取得", "ac-learning-stage-receive")
        stageConfirm = stage("3  確認・保存", "ac-learning-stage-confirm")
        listOf(stageConditions, stageReceive, stageConfirm).forEach {
            stages.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        }
        content.addView(stages)
        progress = text("", 13, true).apply { tag = "ac-learning-progress"; setTextColor(ui.colors.onSurfaceVariant) }
        content.addView(progress)

        val guidance = ui.card(content, "条件を合わせる") {}.apply { tag = "ac-learning-guidance" }
        val selectors = LinearLayout(this).apply { gravity = Gravity.TOP }
        val modeGroup = column()
        modeGroup.addView(text("学習する項目", 12, true).apply { setTextColor(ui.colors.onSurfaceVariant) })
        modeChoice = Spinner(this).apply {
            tag = "ac-learning-mode"; contentDescription = "収集するエアコン設定"
            adapter = adapter(AcLearningMode.values().map(::ModeItem))
            setSelection(AcLearningMode.values().indexOf(mode))
        }
        ui.styleSpinner(modeChoice)
        modeGroup.addView(modeChoice)
        selectors.addView(modeGroup, LinearLayout.LayoutParams(0, -2, 1.1f))
        timerGroup = column().apply { setPadding(dp(8), 0, 0, 0) }
        timerLabel = text("予約までの時間", 12, true).apply {
            tag = "ac-learning-timer-label"; setTextColor(ui.colors.onSurfaceVariant)
        }
        timerChoice = Spinner(this).apply {
            tag = "ac-learning-timer"; contentDescription = "収集するタイマーの予約時間"
            adapter = adapter(AC_LEARNING_TIMER_MINUTES.map(::TimerItem))
            setSelection(AC_LEARNING_TIMER_MINUTES.indexOf(selectedTimerMinutes ?: DEFAULT_AC_LEARNING_TIMER_MINUTES).coerceAtLeast(0))
        }
        ui.styleSpinner(timerChoice)
        timerGroup.addView(timerLabel); timerGroup.addView(timerChoice)
        selectors.addView(timerGroup, LinearLayout.LayoutParams(0, -2, 1f))
        guidance.addView(selectors)
        guidance.addView(text("回数・条件", 12, true).apply { setTextColor(ui.colors.onSurfaceVariant); setPadding(0, dp(12), 0, dp(4)) })
        stepChoice = Spinner(this).apply {
            tag = "ac-learning-step"; contentDescription = "取得する条件"
        }
        ui.styleSpinner(stepChoice)
        guidance.addView(stepChoice)
        condition = text("", 17, true).apply {
            tag = "ac-learning-condition"; setPadding(0, dp(16), 0, dp(4))
            setTextColor(ui.colors.primary)
        }
        instructions = text("", 14).apply { tag = "ac-learning-instructions" }
        guidance.addView(condition)
        guidance.addView(text("元リモコンを、学習用Remoに向けて操作してください。", 12).apply { setTextColor(ui.colors.onSurfaceVariant) })
        guidance.addView(instructions)
        pressedLabel = text("最後に押したボタン", 12, true).apply {
            setTextColor(ui.colors.onSurfaceVariant); setPadding(0, dp(12), 0, dp(4))
        }
        guidance.addView(pressedLabel)
        pressedChoice = Spinner(this).apply {
            tag = "ac-learning-pressed-button"; contentDescription = "最後に押したボタン"
            adapter = adapter(PRESSED_BUTTONS)
            setSelection(savedInstanceState?.getInt("pressed_button", PRESSED_BUTTONS.lastIndex) ?: PRESSED_BUTTONS.lastIndex)
        }
        ui.styleSpinner(pressedChoice)
        guidance.addView(pressedChoice)

        connectionToggle = ui.quiet(button("接続設定を開く") { toggleConnectionSettings() }).apply {
            tag = "ac-learning-connection-toggle"
        }
        content.addView(connectionToggle)
        connectionSettings = column().apply {
            tag = "ac-learning-connection-settings"; visibility = View.GONE
            setPadding(dp(4), 0, dp(4), dp(12))
        }
        connectionSettings.addView(text("学習用Remoの接続先", 13, true))
        connectionSettings.addView(text("スマホと同じWi-Fiに接続したRemoを指定します。", 12).apply { setTextColor(ui.colors.onSurfaceVariant) })
        host = EditText(this).apply {
            tag = "ac-learning-host"; contentDescription = "学習用RemoのIPアドレス"
            hint = "例：192.168.1.50"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(savedInstanceState?.getString("host") ?: preferences.getString("host",
                getSharedPreferences("remo_test", MODE_PRIVATE).getString("host", "")))
        }
        ui.styleField(host)
        connectionSettings.addView(host)
        content.addView(connectionSettings)

        reviewCard = ui.card(content, "取得内容を確認") {}.apply { tag = "ac-learning-review" }
        receive = button("この状態を取得") { startReception() }.apply { tag = "ac-learning-receive" }
        cancel = button("取得を取り消す") { cancelReception() }.apply { tag = "ac-learning-cancel" }
        diagnosis = text("まだ取得していません。", 14).apply {
            tag = "ac-learning-diagnosis"
            setOnClickListener { showCaptureDetails() }
        }
        reviewCard.addView(diagnosis)
        recognizedCondition = text("", 14).apply { tag = "ac-learning-recognized-condition"; visibility = View.GONE }
        reviewCard.addView(recognizedCondition)
        sameSignal = CheckBox(this).apply {
            tag = "ac-learning-same-buffer-confirm"
            text = "元リモコンの表示と押したボタンを確認しました"
            textSize = 14f; minHeight = dp(56)
            setTextColor(ui.colors.onSurface)
            buttonTintList = ColorStateList.valueOf(ui.colors.primary)
            setOnCheckedChangeListener { _, _ -> updateControls() }
        }
        reviewCard.addView(sameSignal)
        confirm = button("保存して次へ") { confirmCapture() }.apply { tag = "ac-learning-confirm" }
        details = ui.quiet(button("詳しい診断") { showCaptureDetails() }).apply { tag = "ac-learning-details" }
        reviewCard.addView(details)
        reviewCard.addView(text("元のデータは自動で残ります。表示条件を確認してから保存してください。取得だけで目的の操作や家電の反応を確認したことにはなりません。", 12).apply {
            setTextColor(ui.colors.onSurfaceVariant)
        })
        registerSwing = button("収集したスイングを操作に登録") { prepareSwingRegistration() }.apply {
            tag = "ac-learning-register-swing"
        }
        swingRegistrationInfo = text("", 13).apply { tag = "ac-learning-swing-registration-info"; setTextColor(ui.colors.onSurfaceVariant) }
        reviewCard.addView(registerSwing); reviewCard.addView(swingRegistrationInfo)
        history = text("", 12).apply { tag = "ac-learning-history"; visibility = View.GONE; setTextColor(ui.colors.onSurfaceVariant) }
        historyButton = ui.quiet(button("取得履歴を表示") {
            history.visibility = if (history.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }).apply { tag = "ac-learning-history-toggle" }
        reviewCard.addView(historyButton); reviewCard.addView(history)

        screen.addView(View(this).apply { setBackgroundColor(ui.colors.outlineVariant) }, LinearLayout.LayoutParams(-1, dp(1)))
        val footer = column().apply {
            tag = "ac-learning-actions"; setBackgroundColor(ui.colors.surface)
            setPadding(dp(16), dp(6), dp(16), dp(12))
        }
        status = text("元リモコンを案内の条件に合わせてから取得してください。", 13).apply {
            tag = "ac-learning-status"; contentDescription = "エアコン学習の状況"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setLines(3); ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), dp(2), dp(4), dp(8))
            setOnClickListener {
                if (!waiting) AlertDialog.Builder(this@AcSettingLearningActivity).setTitle("学習の状況")
                    .setMessage(text).setPositiveButton("閉じる", null).show()
            }
        }
        footer.addView(status)
        val actions = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        actions.addView(receive, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(0, 0, dp(4), 0) })
        actions.addView(confirm, LinearLayout.LayoutParams(0, -2, 1.3f).apply { setMargins(dp(4), 0, 0, 0) })
        actions.addView(cancel, LinearLayout.LayoutParams(0, -2, 1f))
        footer.addView(actions)
        screen.addView(footer, LinearLayout.LayoutParams(-1, -2))
        setContentView(screen)
        applyInsets(screen)
        modeChoice.onItemSelectedListener = selectionListener {
            val next = (modeChoice.selectedItem as? ModeItem)?.mode ?: return@selectionListener
            if (!rendering && next != mode) {
                cancelReception(); mode = next; selectedTimerMinutes = null; renderedSteps = emptyList()
                renderSwingRegistration(); loadSession(); showSelectedCondition()
            }
        }
        timerChoice.onItemSelectedListener = selectionListener {
            if (rendering || !isTimerMode(mode)) return@selectionListener
            val next = (timerChoice.selectedItem as? TimerItem)?.minutes ?: return@selectionListener
            if (next != selectedTimerMinutes) {
                cancelReception(); selectedTimerMinutes = next; renderedSteps = emptyList(); loadSession(); showSelectedCondition()
            }
        }
        stepChoice.onItemSelectedListener = selectionListener {
            if (rendering) return@selectionListener
            val next = (stepChoice.selectedItem as? StepItem)?.step ?: return@selectionListener
            val current = session ?: return@selectionListener
            if (next.id != current.currentStepId) {
                cancelReception()
                runCatching { samples.selectStep(current, next.id) }.fold({ session = it; renderSession(); showSelectedCondition() }, ::storageFailure)
            }
        }
        preferences.registerOnSharedPreferenceChangeListener(targetListener)
        loadSession()
    }

    private fun loadSession() {
        if (!validTarget()) { finish(); return }
        runCatching { samples.loadOrCreate(deviceId, target!!.remoteModelId, mode,
            if (isTimerMode(mode)) selectedTimerMinutes else null) }.fold({
            session = it; selectedTimerMinutes = it.timerMinutes; readable = true; renderSession()
        }, ::storageFailure)
    }

    private fun showSelectedCondition() {
        if (!readable) return
        val current = session ?: return
        lastReceiveDetails = null
        showStatus("${stepChoiceLabel(current.currentStep)}を選びました。元のリモコンを案内に合わせてから取得してください。")
    }

    private fun renderSession() {
        val current = session ?: return
        rendering = true
        val timerVisible = isTimerMode(mode)
        timerGroup.visibility = if (timerVisible) View.VISIBLE else View.GONE
        timerLabel.visibility = if (timerVisible) View.VISIBLE else View.GONE
        timerChoice.visibility = if (timerVisible) View.VISIBLE else View.GONE
        if (timerVisible) timerChoice.setSelection(AC_LEARNING_TIMER_MINUTES.indexOf(current.timerMinutes ?: DEFAULT_AC_LEARNING_TIMER_MINUTES).coerceAtLeast(0))
        if (renderedSteps != current.steps.map { it.id }) {
            stepChoice.adapter = adapter(current.steps.map(::StepItem))
            renderedSteps = current.steps.map { it.id }
        }
        stepChoice.setSelection(current.steps.indexOfFirst { it.id == current.currentStepId }.coerceAtLeast(0))
        rendering = false
        val step = current.currentStep
        progress.text = "収集済み ${current.acceptedCaptureIds.size} / ${current.steps.size}件" +
            if (current.isComplete) "\n資料の収集完了・送信対応は未確認です。" else "\n確認してから次の条件へ進みます。"
        condition.text = stepConditionLabel(step)
        instructions.text = stepInstructions(step)
        pressedChoice.visibility = if (mode == AcLearningMode.TEMPERATURE) View.VISIBLE else View.GONE
        pressedLabel.text = if (mode == AcLearningMode.TEMPERATURE) "最後に押したボタン" else "最後に押したボタン：${step.pressedButton}"
        val capture = current.captureForStep(step.id)
        if (shownCaptureId != capture?.id) { sameSignal.isChecked = false; shownCaptureId = capture?.id }
        sameSignal.visibility = if (capture?.quality?.sameAsPreviousResponse == true) View.VISIBLE else View.GONE
        diagnosis.text = if (capture == null) "まだ取得していません。元リモコンの表示を確認してください。" else buildString {
            when {
                capture.quality.blockers.isNotEmpty() -> append("取り直しが必要です。\n").append(capture.quality.blockers.joinToString("\n"))
                capture.confirmed -> append("収集済みの資料です。取り直しても、以前の記録は残ります。")
                capture.quality.sameAsPreviousResponse -> append("前回と同じ信号です。古いデータが残っている可能性があります。元リモコンの表示と押したボタンを確認してください。")
                else -> append("信号を記録しました。元リモコンの表示が指定条件と合っているか確認してください。")
            }
            append("\n最後に押したボタン：").append(capture.pressedButton)
            if (capture.quality.warnings.isNotEmpty() && !capture.quality.sameAsPreviousResponse) append("\n注意があります。「詳しい診断」を確認してください。")
        }
        diagnosis.setTextColor(if (capture?.quality?.blockers?.isNotEmpty() == true) ui.colors.error else ui.colors.onSurface)
        diagnosis.contentDescription = diagnosis.text
        showRecognizedCondition(capture, step)
        historyButton.text = "取得履歴を表示（${current.captures.size}件）"
        history.text = current.captures.takeLast(12).asReversed().joinToString("\n") { sample ->
            val label = sample.condition?.label ?: current.steps.singleOrNull { it.id == sample.stepId }?.label.orEmpty()
            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(sample.receivedAtEpochMillis)) +
                "  " + label + " · 押下：" + sample.pressedButton + " · " + when {
                    sample.quality.blockers.isNotEmpty() -> "再取得が必要"
                    sample.confirmed -> "確認済み"
                    else -> "確認前"
                }
        }.ifEmpty { "まだ取得履歴はありません。" }
        renderSwingRegistration()
        updateControls()
    }

    /** Uses only the existing exact-profile identifier; unfamiliar captured timings stay unknown. */
    private fun showRecognizedCondition(capture: AcLearningCapture?, step: AcLearningStep) {
        val decoded = capture?.let { runCatching { identifyToshibaAcState(it.signal) }.getOrNull() }
        if (decoded == null) {
            recognizedCondition.visibility = if (capture == null) View.GONE else View.VISIBLE
            recognizedCondition.text = if (capture == null) "" else "信号内の設定は判別できません。指定条件は元リモコンの表示で確認してください。"
            recognizedCondition.setTextColor(ui.colors.onSurfaceVariant)
            return
        }
        val actual = if (!decoded.power) "停止" else buildString {
            append(decoded.mode.label)
            if (decoded.mode != ToshibaAcMode.FAN) append(" ").append(String.format(Locale.ROOT, "%.1f℃", decoded.temperatureC))
            append("・風量").append(decoded.fan.label)
        }
        val expected = if (step.mode == AcLearningMode.TEMPERATURE) {
            ToshibaAcState(true, ToshibaAcMode.COOL, requireNotNull(step.temperatureHalfDegrees) / 2.0, ToshibaAcFan.AUTO)
        } else null
        val mismatch = expected != null && decoded != expected
        recognizedCondition.text = buildString {
            append("判別した運転設定：").append(actual)
            if (mismatch) append("\n指定の冷房 ").append(step.temperatureLabel).append("・風量自動と異なります。元リモコンを確認して取り直してください。")
            else if (expected != null) append("\n信号内の設定は指定条件と一致します。家電の反応は未確認です。")
            else append("\nこの判別では、風向や予約時間・取消の内容までは確認できません。指定条件は元リモコンの表示で確認してください。")
        }
        recognizedCondition.setTextColor(if (mismatch) ui.colors.error else ui.colors.onSurfaceVariant)
        recognizedCondition.visibility = View.VISIBLE
    }

    private fun renderSwingRegistration() {
        if (!::registerSwing.isInitialized) return
        swingPlanEligible = false
        val current = session
        val device = readTarget()
        val visible = mode == AcLearningMode.SWING && device?.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id
        registerSwing.visibility = if (visible) View.VISIBLE else View.GONE
        swingRegistrationInfo.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible || current == null || device == null) return
        val checkedPlan = if (current.isComplete) runCatching { planAcCollectedSwingRegistration(device, current) } else null
        swingPlanEligible = checkedPlan?.isSuccess == true
        val bound = boundToshibaAcSwingAction(device)
        val representative = current.steps.mapNotNull { current.acceptedCaptureForStep(it.id) }
            .maxByOrNull { it.receivedAtEpochMillis }
        val alreadyRegistered = bound != null && representative != null && bound.signal == representative.signal &&
            bound.playbackMode == IrPlaybackMode.ORIGINAL && bound.transmitFrequencyKhz == null
        swingRegistrationInfo.text = when {
            current.isComplete && !swingPlanEligible -> "この資料は操作への登録条件を満たしません。\n" + checkedPlan?.exceptionOrNull()?.message.orEmpty()
            alreadyRegistered -> "収集した信号を操作へ登録済みです。\n割り当て：「${bound!!.name}」"
            current.isComplete -> "確認済みの2件から、操作画面のスイングへ登録できます。家電の反応は未確認です。"
            else -> "スイングを2回取得して確認すると、操作への登録を選べます。"
        }
    }

    private fun stepConditionLabel(step: AcLearningStep): String = when (step.mode) {
        AcLearningMode.TEMPERATURE, AcLearningMode.SWING -> step.label
        AcLearningMode.DIRECTION -> "風向（${step.repeatIndex}回目）\n冷房26.0℃・風量自動・運転中"
        AcLearningMode.TIMER_ON -> "入タイマー ${step.timerLabel}後（${step.repeatIndex}回目）\n停止中・冷房26.0℃・風量自動"
        AcLearningMode.TIMER_OFF -> "切タイマー ${step.timerLabel}後（${step.repeatIndex}回目）\n運転中・冷房26.0℃・風量自動"
        AcLearningMode.TIMER_CANCEL -> {
            val timer = if (step.prerequisite == AcLearningPrerequisite.ON_TIMER_SET) "入" else "切"
            "とりけし：${timer}予約 ${step.timerLabel}（${step.repeatIndex}回目）\n冷房26.0℃・風量自動"
        }
    }

    private fun stepInstructions(step: AcLearningStep): String = when (step.mode) {
        AcLearningMode.TEMPERATURE -> "冷房・風量自動・タイマーなしで、指定温度にしてください。表示を確認して「この状態を取得」を押します。2巡とも最後に押すボタンを揃えてください（例：26.0℃は25.5℃から▲）。"
        AcLearningMode.SWING -> "元リモコンをRemoに向け、スイングを短く1回押してから取得します。2回目も同じボタンを押してください。開始・停止の状態は読み取れません。"
        else -> step.guide
    }

    private fun prepareSwingRegistration() {
        if (waiting || !readable || !resumed || !validTarget() || mode != AcLearningMode.SWING) return
        val shown = session ?: return
        try {
            val current = requireNotNull(readTarget()) { "登録先の機器を確認してください。" }
            val collected = samples.load(deviceId, AcLearningMode.SWING)
            require(collected == shown) { "収集資料が更新されました。画面を開き直して確認してください。" }
            val plan = planAcCollectedSwingRegistration(current, shown)
            phonePlaybackSignal(plan.action, swingCapabilities())
            val bound = boundToshibaAcSwingAction(current)
            val message = buildString {
                append("登録先：「").append(current.name).append("」")
                append("\n操作名：「").append(plan.action.name).append("」")
                append("\n原信号：").append(plan.action.signal.frequencyKhz).append(" kHz・")
                    .append(plan.action.signal.pulseCount).append("区間")
                append(if (plan.added) "\n確認済みの原波形を、新しい学習ボタンとしてコピーします。" else "\n同じ原波形の登録済み学習ボタンを再利用します。")
                append("\n\n以前に保存した信号と収集履歴は、そのまま残します。")
                append("\n操作画面のスイングへの割り当てを変更します。")
                bound?.let { append("\n現在の割り当て：「").append(it.name).append("」") }
                append("\n\n登録だけでは赤外線を送信しません。スイングの開始・停止状態は読み取れません。家電の反応は操作時に確認してください。")
            }
            AlertDialog.Builder(this).setTitle("スイングを操作に登録").setMessage(message)
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("登録") { _, _ -> commitSwingRegistration(current, shown, plan) }.show()
        } catch (error: Exception) {
            showStatus(error.message ?: "スイングの登録条件を確認できませんでした。", true)
        }
    }

    private fun commitSwingRegistration(
        preparedDevice: IrRemoteDevice,
        preparedSession: AcSettingLearningSession,
        plan: AcCollectedSwingRegistrationPlan,
    ) {
        try {
            require(!waiting && readable && resumed && mode == AcLearningMode.SWING && validTarget()) {
                "画面か対象が変わったため、登録しませんでした。"
            }
            val before = devices.load()
            require(before.singleOrNull { it.id == deviceId } == preparedDevice &&
                samples.load(deviceId, AcLearningMode.SWING) == preparedSession && session == preparedSession) {
                "機器か収集資料が更新されました。内容を確認して登録し直してください。"
            }
            phonePlaybackSignal(plan.action, swingCapabilities())
            val updated = before.map { if (it.id == deviceId) plan.device else it }
            InfraredRemoteJson.encode(updated)
            require(devices.load() == before && samples.load(deviceId, AcLearningMode.SWING) == preparedSession && validTarget()) {
                "保存前に登録内容が変わったため、登録しませんでした。"
            }
            if (updated != before) devices.save(updated)
            check(devices.load() == updated) { "登録結果を読み直せませんでした。保存内容を確認してください。" }
            renderSwingRegistration()
            updateControls()
            showStatus("操作画面のスイングに「${plan.action.name}」を登録しました。登録しただけで、送信はしていません。")
        } catch (error: Exception) {
            showStatus(error.message ?: "スイングを登録できませんでした。", true)
        }
    }

    private fun startReception() {
        if (waiting || !resumed || !hasWindowFocus() || !readable || !validTarget()) return
        val expected = session ?: return
        // The Remo buffer is shared by collection modes. Compare against the latest sample for
        // this device, including after a mode switch or Activity restart, without claiming freshness.
        val previousSignal = try {
            samples.loadAll(deviceId).flatMap { it.captures }.maxByOrNull { it.receivedAtEpochMillis }?.signal
        } catch (error: Exception) { storageFailure(error); return }
        var response: RemoHttpResponse? = null
        var recovery: String? = null
        val client = try { RemoLocalClient(host.text.toString()) { received ->
            recovery = null; response = received; runCatching { diagnostics.recordResponse(received) }
        } } catch (error: Exception) { showStatus(error.message.orEmpty(), true); return }
        val pressed = if (mode == AcLearningMode.TEMPERATURE) pressedChoice.selectedItem.toString() else expected.currentStep.pressedButton
        val waitingInstruction = if (isTimerMode(mode)) "元リモコンの表示の点滅が終わるまで待ってください。" else "元のリモコンを短く押してください。"
        val request = ++generation
        val stopped = AtomicBoolean(false)
        cancellation = stopped; endpoint = client.endpoint; waiting = true
        lastReceiveDetails = "今回の取得条件：${expected.currentStep.label}\n接続先：${client.endpoint}\n受信を待っています。"
        runCatching { diagnostics.recordReceiveAttempt(client.endpoint) }
        showStatus("受信待ちです。$waitingInstruction")
        updateControls()
        future = worker.submit {
            val result = runCatching {
                RemoSignalReceiver.awaitSignal(receive = { client.receive() }, timeoutMillis = receiveTimeoutMillis,
                    isCancelled = { stopped.get() || !resumed || !validTarget() },
                    onWaiting = { elapsed -> runOnUiThread {
                        if (request == generation && waiting) {
                            val remaining = ((receiveTimeoutMillis - elapsed).coerceAtLeast(0) + 999) / 1000
                            showStatus("${recovery ?: "受信待ち"}：残り約${remaining}秒。$waitingInstruction")
                        }
                    } }, retryTransientFailures = true, onRecoverableError = { error ->
                        recovery = if (error.kind == RemoErrorKind.INVALID_RESPONSE) "Remoに接続済み・信号を再確認中" else "通信を再確認中"
                    })
            }
            runOnUiThread {
                if (request != generation || !waiting || isFinishing || isDestroyed) return@runOnUiThread
                waiting = false; cancellation = null; future = null; endpoint = null
                if (!validTarget() || !resumed) { finish(); return@runOnUiThread }
                result.fold({ signal ->
                    runCatching { diagnostics.recordReceiveResult(client.endpoint, signal, response) }
                    if (signal == null) {
                        lastReceiveDetails = receiveDetails(expected.currentStep.label, client.endpoint, response,
                            "待機時間内に信号を確認できませんでした。")
                        showStatus("信号を確認できませんでした。元のリモコンを短く押して、もう一度取得してください。", true)
                        updateControls()
                    } else {
                        lastReceiveDetails = receiveDetails(expected.currentStep.label, client.endpoint, response,
                            "${signal.frequencyKhz} kHz・${signal.pulseCount}区間を取得しました。資料の保存を確認しています。")
                        runCatching { samples.saveDraft(expected, signal, client.endpoint, pressed, previousSignal) }.fold({
                            lastReceiveDetails = null; session = it; renderSession()
                            val captured = it.captureForStep(expected.currentStepId)
                            showStatus(if (captured?.quality?.blockers?.isNotEmpty() == true)
                                "取得内容を記録しましたが、確認済みにはできません。取り直してください。"
                                else "取得内容を記録しました。表示と診断を確認してから、次へ進んでください。",
                                captured?.quality?.blockers?.isNotEmpty() == true)
                        }, ::storageFailure)
                    }
                }, { error ->
                    lastReceiveDetails = receiveDetails(expected.currentStep.label, client.endpoint, response,
                        "今回の取得は完了していません。以前の資料はそのまま残っています。\n\n${error.message.orEmpty()}", error)
                    runCatching { diagnostics.recordReceiveFailure(client.endpoint, error, response) }
                    if (error is RemoException && error.kind == RemoErrorKind.INVALID_RESPONSE)
                        runCatching { diagnostics.recordFailure(error) }
                    showStatus(error.message ?: "受信データを取得できませんでした。", true)
                    updateControls()
                })
            }
        }
    }

    private fun confirmCapture() {
        if (waiting || !readable || !resumed || !validTarget()) return
        val current = session ?: return
        val capture = current.captureForStep(current.currentStepId) ?: return
        if (capture.confirmed || !capture.quality.canConfirm ||
            (capture.quality.sameAsPreviousResponse && !sameSignal.isChecked)) return
        runCatching { samples.confirm(current, capture.id, sameSignal.isChecked) }.fold({
            session = it; renderSession()
            showStatus(if (it.isComplete) "資料の収集が完了しました。送信対応や家電の動作は未確認です。"
                else "次は${stepChoiceLabel(it.currentStep)}です。元リモコンを設定して「この状態を取得」を押してください。")
        }, ::storageFailure)
    }

    private fun showCaptureDetails() {
        val current = session
        val capture = current?.captureForStep(current.currentStepId)
        val capturedDetails = capture?.let {
            buildString {
                append(it.condition?.label ?: current?.steps?.singleOrNull { step -> step.id == it.stepId }?.label ?: "記録済みの資料")
                current?.steps?.singleOrNull { step -> step.id == it.stepId }?.let { step ->
                    append("\n手順：").append(stepInstructions(step))
                }
                append("\n押したボタン：").append(it.pressedButton)
                append("\n取得日時：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(it.receivedAtEpochMillis)))
                append("\n接続先：").append(it.endpoint)
                append("\n信号：").append(it.signal.frequencyKhz).append(" kHz / ").append(it.signal.pulseCount).append("区間")
                if (it.quality.blockers.isNotEmpty()) append("\n\n取り直しが必要：\n").append(it.quality.blockers.joinToString("\n"))
                if (it.quality.warnings.isNotEmpty()) append("\n\n確認事項：\n").append(it.quality.warnings.joinToString("\n"))
                append("\n\n取得した周波数と波形は、そのまま資料に残しています。Remoのバッファには古い信号が残る場合があります。")
            }
        } ?: "この条件はまだ取得していません。"
        val message = lastReceiveDetails?.let { "$it\n\n--- 記録済みの資料 ---\n$capturedDetails" } ?: capturedDetails
        AlertDialog.Builder(this).setTitle("取得内容の診断").setMessage(message).setPositiveButton("閉じる", null).show()
    }

    private fun receiveDetails(condition: String, address: String, response: RemoHttpResponse?, message: String, error: Throwable? = null): String = buildString {
        append("今回の取得条件：").append(condition)
        append("\n接続先：").append(address)
        append("\n\n").append(message)
        error?.let {
            append("\nエラー：").append((it as? RemoException)?.kind?.name ?: it.javaClass.simpleName)
            it.cause?.message?.let { cause -> append("\n原因：").append(cause) }
        }
        val failedResponse = (error as? RemoException)?.response
        (failedResponse ?: response)?.let {
            append(if (error != null && failedResponse == null) "\n\n確認中に最後に届いた応答（通信エラーそのものの応答ではありません）" else "\n\nHTTP応答")
            append("\nHTTP ").append(it.statusCode).append("・").append(it.receivedBytes).append(" byte")
            append("\nServer：").append(it.server ?: "不明")
            if (it.body.isNotBlank()) append("\n応答の先頭：\n").append(it.body.take(1_024))
        }
    }

    private fun cancelReception(message: String = "取得を取り消しました。記録済みの資料は残っています。") {
        if (!waiting) return
        generation++; cancellation?.set(true); future?.cancel(true)
        endpoint?.let { runCatching { diagnostics.recordReceiveFailure(it, InterruptedException(message)) } }
        endpoint = null; cancellation = null; future = null; waiting = false
        lastReceiveDetails = message + "\n新しい資料は追加していません。"
        showStatus(message); updateControls()
    }

    private fun storageFailure(error: Throwable) {
        readable = false
        lastReceiveDetails = "資料の読み込み・保存に失敗しました。\n${error.message.orEmpty()}\n\n" + lastReceiveDetails.orEmpty()
        showStatus(error.message ?: "資料を保存できませんでした。前の記録は保持しています。", true)
        updateControls()
    }

    private fun updateControls() {
        if (!::receive.isInitialized) return
        val enabled = !waiting && readable && resumed && validTarget()
        modeChoice.isEnabled = !waiting
        timerChoice.isEnabled = !waiting
        stepChoice.isEnabled = enabled
        pressedChoice.isEnabled = enabled
        host.isEnabled = !waiting
        receive.isEnabled = enabled
        cancel.isEnabled = waiting
        val capture = session?.let { it.captureForStep(it.currentStepId) }
        confirm.isEnabled = enabled && capture != null && !capture.confirmed && capture.quality.canConfirm &&
            (!capture.quality.sameAsPreviousResponse || sameSignal.isChecked)
        sameSignal.isEnabled = enabled && capture?.quality?.sameAsPreviousResponse == true
        details.isEnabled = !waiting && (capture != null || lastReceiveDetails != null)
        historyButton.isEnabled = !waiting && session != null
        registerSwing.isEnabled = enabled && swingPlanEligible
        connectionToggle.isEnabled = !waiting
        val unconfirmed = capture != null && !capture.confirmed
        val reviewable = unconfirmed && capture?.quality?.canConfirm == true
        receive.visibility = if (waiting) View.GONE else View.VISIBLE
        confirm.visibility = if (!waiting && reviewable) View.VISIBLE else View.GONE
        cancel.visibility = if (waiting) View.VISIBLE else View.GONE
        receive.text = if (unconfirmed) "取り直す" else "この状態を取得"
        receive.contentDescription = receive.text
        if (reviewable) ui.secondary(receive) else ui.primary(receive)
        ui.primary(confirm)
        ui.primary(cancel)
        reviewCard.visibility = if (capture != null || lastReceiveDetails != null || session?.captures?.isNotEmpty() == true) View.VISIBLE else View.GONE
        val active = when { waiting -> 2; capture != null -> 3; else -> 1 }
        listOf(stageConditions, stageReceive, stageConfirm).forEachIndexed { index, view ->
            val selected = index + 1 == active
            view.setTextColor(if (selected) ui.colors.onPrimaryContainer else ui.colors.onSurfaceVariant)
            view.background = GradientDrawable().apply {
                setColor(if (selected) ui.colors.primaryContainer else ui.colors.surface)
                cornerRadius = dp(12).toFloat()
            }
            view.isSelected = selected
            view.contentDescription = "${view.text}" + if (selected) "、現在の段階" else ""
        }
    }

    private fun toggleConnectionSettings() {
        val open = connectionSettings.visibility != View.VISIBLE
        connectionSettings.visibility = if (open) View.VISIBLE else View.GONE
        connectionToggle.text = if (open) "接続設定を閉じる" else "接続設定を開く"
        connectionToggle.contentDescription = connectionToggle.text
    }

    private fun readTarget(): IrRemoteDevice? = runCatching {
        if (deviceId.isBlank() || preferences.getString("selected_device_id", null) != deviceId) null
        else devices.load().singleOrNull { it.id == deviceId && it.category == "エアコン" }
    }.getOrNull()

    private fun validTarget(): Boolean {
        val original = target ?: return false
        val current = readTarget() ?: return false
        return !isFinishing && !isDestroyed && current.remoteModelId == original.remoteModelId
    }

    override fun onResume() {
        super.onResume(); resumed = true
        if (!validTarget()) { finish(); return }
        if (::receive.isInitialized) loadSession()
    }

    override fun onPause() {
        resumed = false; cancelReception("画面を離れたため、取得を取り消しました。")
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) cancelReception("画面を離れたため、取得を取り消しました。")
    }

    override fun onStop() { cancelReception(); super.onStop() }

    override fun onDestroy() {
        cancelReception()
        preferences.unregisterOnSharedPreferenceChangeListener(targetListener)
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("mode", mode.name)
        selectedTimerMinutes?.let { outState.putInt("timer_minutes", it) }
        outState.putString("receive_details", lastReceiveDetails)
        if (::host.isInitialized) outState.putString("host", host.text.toString())
        if (::pressedChoice.isInitialized) outState.putInt("pressed_button", pressedChoice.selectedItemPosition)
        super.onSaveInstanceState(outState)
    }

    private fun showStatus(message: String, error: Boolean = false) {
        if (!::status.isInitialized) return
        status.text = message
        status.contentDescription = "エアコン学習の状況：$message"
        status.setTextColor(if (error) ui.colors.error else ui.colors.onSurfaceVariant)
    }

    private fun <T> adapter(items: List<T>) = object : ArrayAdapter<T>(this@AcSettingLearningActivity, android.R.layout.simple_spinner_item, items) {
        init { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            super.getView(position, convertView, parent).also { (it as? TextView)?.apply {
                setTextColor(ui.colors.onSurface); textSize = 14f
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, dp(4))
            } }
        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
            super.getDropDownView(position, convertView, parent).also { (it as? TextView)?.apply {
                setTextColor(ui.colors.onSurface); setBackgroundColor(ui.colors.surface)
                textSize = 14f; minHeight = dp(48); maxLines = 3
            } }
    }

    private fun selectionListener(selected: () -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { selected() }
    }

    private fun text(value: String, size: Int = 14, bold: Boolean = false) = ui.text(value, size, bold)
    private fun button(value: String, action: () -> Unit) = ui.button(value, action).apply {
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(5), 0, dp(5)) }
    }
    private fun stage(value: String, viewTag: String): TextView = text(value, 12, true).apply {
        tag = viewTag; gravity = Gravity.CENTER; minHeight = dp(40)
        setPadding(dp(3), dp(7), dp(3), dp(7))
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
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

    private data class ModeItem(val mode: AcLearningMode) {
        override fun toString() = when (mode) {
            AcLearningMode.TEMPERATURE -> "温度設定を学習"
            AcLearningMode.SWING -> "スイングを学習"
            AcLearningMode.DIRECTION -> "風向を学習"
            AcLearningMode.TIMER_ON -> "入タイマーを学習"
            AcLearningMode.TIMER_OFF -> "切タイマーを学習"
            AcLearningMode.TIMER_CANCEL -> "とりけしを学習"
        }
    }
    private data class TimerItem(val minutes: Int) { override fun toString() = timerTimeLabel(minutes) }
    private data class StepItem(val step: AcLearningStep) { override fun toString() = stepChoiceLabel(step) }
    companion object {
        private const val EXTRA_DEVICE_ID = "io.github.ninbyo02.lami.infrared.AC_SETTING_LEARNING_DEVICE_ID"
        private val PRESSED_BUTTONS = listOf("温度▲", "温度▼", "冷房", "不明（温度ボタン）")
        private fun stepChoiceLabel(step: AcLearningStep): String = when (step.mode) {
            AcLearningMode.TEMPERATURE -> "冷房 ${step.temperatureLabel}（${step.repeatIndex}回目）"
            AcLearningMode.SWING -> "スイング（${step.repeatIndex}回目）"
            AcLearningMode.DIRECTION -> "風向（${step.repeatIndex}回目）"
            AcLearningMode.TIMER_ON -> "入タイマー ${step.timerLabel}（${step.repeatIndex}回目）"
            AcLearningMode.TIMER_OFF -> "切タイマー ${step.timerLabel}（${step.repeatIndex}回目）"
            AcLearningMode.TIMER_CANCEL -> {
                val timer = if (step.prerequisite == AcLearningPrerequisite.ON_TIMER_SET) "入" else "切"
                "${timer}予約${step.timerLabel}の取消（${step.repeatIndex}回目）"
            }
        }
        private fun isTimerMode(mode: AcLearningMode): Boolean = mode.requiresTimerMinutes
        private fun timerTimeLabel(minutes: Int): String = "${minutes / 60}.${if (minutes % 60 == 0) 0 else 5}時間後"
        fun learningIntent(context: Context, deviceId: String): Intent = RemoteUiStyle.inherit(
            Intent(context, AcSettingLearningActivity::class.java).putExtra(EXTRA_DEVICE_ID, deviceId), context)
    }
}
