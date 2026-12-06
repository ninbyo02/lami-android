package io.github.ninbyo02.lami.infrared

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/** A stable native handset view. It requests settings; it never transmits or claims reception. */
internal class ToshibaAcRemoteView(
    context: Context,
    private val onRequest: (ToshibaAcState, Boolean) -> Unit,
    private val onSwing: () -> Unit = {},
    private val onDirection: (ToshibaAcDirection) -> Unit = {},
    private val onTimerSelection: (ToshibaAcTimerSelection) -> Unit = {},
    private val onTimerSend: () -> Unit = {},
    private val onTimerCancel: () -> Unit = {},
    val natureCloudLinked: Boolean = false,
    private val onTilt: () -> Unit = {},
) : LinearLayout(context) {
    private val ui = RemoteUiStyle(context)
    private val uiColors = ui.colors
    private var shownState = ToshibaAcState()
    private var controlsEnabled = true
    private var localIrAvailable = true
    private val controls = mutableListOf<Button>()
    private val modeControls = mutableMapOf<ToshibaAcMode, Button>()
    private lateinit var temperatureUp: Button
    private lateinit var temperatureDown: Button
    private lateinit var fanControl: Button
    private lateinit var modeValue: TextView
    private lateinit var temperatureValue: TextView
    private lateinit var fanValue: TextView
    private lateinit var lastSentValue: TextView
    private lateinit var swingControl: Button
    private lateinit var swingProblem: TextView
    private var swingAvailable = false
    private var swingBindingProblem: String? = null
    private var auxiliary = ToshibaAcAuxSavedState()
    private var auxiliaryStorageProblem: String? = null
    private lateinit var directionControl: Button
    private lateinit var timerOnControl: Button
    private lateinit var timerOffControl: Button
    private lateinit var timerSendControl: Button
    private lateinit var timerCancelControl: Button
    private lateinit var timerClearControl: Button
    private lateinit var timerSelectionValue: TextView
    private lateinit var auxiliaryLastSentValue: TextView
    private lateinit var auxiliaryProblemValue: TextView
    private lateinit var detailsPanel: LinearLayout
    private lateinit var detailsToggle: Button
    private lateinit var operationWarning: Button

    init {
        orientation = VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        tag = "toshiba-rg10j5-layout"
        contentDescription = "東芝エアコンのリモコン配置"

        val body = column().apply {
            setPadding(dp(16), dp(18), dp(16), dp(20))
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(244, 243, 228), Color.rgb(251, 250, 239), Color.rgb(238, 238, 220))).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.rgb(204, 204, 183))
            }
        }
        addView(body, LayoutParams(-1, -2))
        body.addView(caption("TOSHIBA", 20f, true).apply {
            gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(12))
        })

        val lcd = column().apply {
            tag = "ac-settings-display"
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(216, 229, 214)); cornerRadius = dp(9).toFloat()
                setStroke(dp(1), Color.rgb(118, 138, 120))
            }
        }
        lcd.addView(caption("送る設定", 12f).apply { tag = "ac-settings-title" })
        modeValue = caption("", 17f, true).apply { tag = "ac-settings-mode"; setLines(1) }
        temperatureValue = caption("", 43f).apply {
            tag = "ac-settings-temperature"; setLines(1); gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(2))
        }
        fanValue = caption("", 14f).apply { tag = "ac-settings-fan"; setLines(1) }
        lcd.addView(modeValue); lcd.addView(temperatureValue); lcd.addView(fanValue)
        body.addView(lcd, LayoutParams(-1, -2))
        body.addView(caption(if (natureCloudLinked) "Nature Remo · 16〜30℃・1℃刻み"
            else "互換操作：17.0〜30.0℃・0.5℃刻み", 12f).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(5), 0, dp(13))
        })

        val modes = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        listOf(
            ToshibaAcMode.COOL to Color.rgb(210, 228, 232),
            ToshibaAcMode.DRY to Color.rgb(220, 231, 183),
            ToshibaAcMode.HEAT to Color.rgb(241, 221, 155),
        ).forEach { (mode, color) ->
            val control = modeButton(mode, color)
            modes.addView(control, LayoutParams(0, dp(58), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        }
        body.addView(modes, LayoutParams(-1, -2))

        val pad = column().apply {
            tag = "ac-direction-pad"
            setPadding(dp(5), dp(6), dp(5), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(227, 226, 193))
                setStroke(dp(1), Color.rgb(182, 181, 147))
            }
        }
        temperatureUp = key("▲ 温度", "TEMP_UP") {
            stepTemperature(increase = true)?.let { request(shownState.copy(temperatureC = it), shownState.power) }
        }.apply { contentDescription = if (natureCloudLinked) "設定温度を1段階上げる" else "設定温度を0.5℃上げる" }
        temperatureDown = key("温度 ▼", "TEMP_DOWN") {
            stepTemperature(increase = false)?.let { request(shownState.copy(temperatureC = it), shownState.power) }
        }.apply { contentDescription = if (natureCloudLinked) "設定温度を1段階下げる" else "設定温度を0.5℃下げる" }
        pad.addView(temperatureUp, LayoutParams(dp(96), dp(48)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val middle = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        middle.addView(modeButton(ToshibaAcMode.FAN), LayoutParams(0, dp(54), 1f))
        middle.addView(key("停止", "STOP", Color.rgb(239, 234, 190)) {
            request(shownState.copy(power = false), true)
        }.apply { contentDescription = "エアコンを停止" }, LayoutParams(0, dp(72), 1.3f).apply {
            setMargins(dp(3), 0, dp(3), 0)
        })
        middle.addView(modeButton(ToshibaAcMode.AUTO), LayoutParams(0, dp(54), 1f))
        pad.addView(middle, LayoutParams(-1, -2))
        pad.addView(temperatureDown, LayoutParams(dp(96), dp(48)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        body.addView(pad, LayoutParams(-1, -2).apply { setMargins(dp(9), dp(13), dp(9), dp(14)) })

        val lower = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        swingControl = key("スイング\n学習が必要", "SWING") {
            if (controlsEnabled && swingAvailable) onSwing()
        }.apply { controls.remove(this); isEnabled = false; contentDescription = "スイング（学習が必要）" }
        lower.addView(swingControl, LayoutParams(0, dp(60), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        directionControl = key("風向", "DIRECTION") {
            if (natureCloudLinked) {
                if (controlsEnabled) onTilt()
            } else if (auxiliaryControlsEnabled()) onDirection(nextToshibaAcDirection(auxiliary.direction))
        }
        lower.addView(directionControl, LayoutParams(0, dp(60), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        fanControl = key("風量", "FAN_SPEED") {
            if (shownState.mode == ToshibaAcMode.AUTO || shownState.mode == ToshibaAcMode.DRY) return@key
            val next = fanOrder[(fanOrder.indexOf(shownState.fan) + 1) % fanOrder.size]
            request(shownState.copy(fan = next), shownState.power)
        }.apply {
            contentDescription = "エアコンの風量を切り替える"
            tooltipText = "押すたびに風量を切り替えます"
        }
        lower.addView(fanControl, LayoutParams(0, dp(60), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        body.addView(lower, LayoutParams(-1, -2))
        val timers = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        timerOnControl = key("入タイマー", "TIMER_ON") {
            if (auxiliaryControlsEnabled()) onTimerSelection(auxiliary.timerSelection.copy(
                onMinutes = nextToshibaAcTimerMinutes(auxiliary.timerSelection.onMinutes)))
        }
        timerOffControl = key("切タイマー", "TIMER_OFF") {
            if (auxiliaryControlsEnabled()) onTimerSelection(auxiliary.timerSelection.copy(
                offMinutes = nextToshibaAcTimerMinutes(auxiliary.timerSelection.offMinutes)))
        }
        timerCancelControl = key("とりけし", "TIMER_CANCEL") {
            if (auxiliaryControlsEnabled() && shownState.power) onTimerCancel()
        }.apply { contentDescription = "本体へ予約取消を送信（運転中のみ）" }
        listOf(timerOnControl, timerOffControl, timerCancelControl).forEach { control ->
            timers.addView(control, LayoutParams(0, dp(58), 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        }
        body.addView(timers, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        timerSelectionValue = fixedCaption("", "ac-aux-timer-selection", 3)
        body.addView(timerSelectionValue, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        timerSendControl = key("選んだ予約を送信", "TIMER_SEND") {
            if (canSendTimer()) onTimerSend()
        }.apply { contentDescription = "選んだ入・切予約を本体へ1回送信" }
        body.addView(timerSendControl, LayoutParams(-1, dp(50)))
        timerClearControl = key("時間選択をクリア", "TIMER_CLEAR") {
            if (auxiliaryControlsEnabled() && hasTimerSelection()) onTimerSelection(ToshibaAcTimerSelection())
        }.apply { contentDescription = "時間の選択だけをクリア（本体へ送信しません）" }
        body.addView(timerClearControl, LayoutParams(-1, dp(48)).apply { topMargin = dp(5) })
        body.addView(caption("エアコン", 15f).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(16), 0, 0)
        })

        operationWarning = ui.quiet(ui.button("補助操作の理由を見る") { showOperationWarning() }).apply {
            tag = "ac-operation-warning"; visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(operationWarning, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        detailsPanel = column().apply {
            tag = "ac-details-panel"; visibility = View.GONE
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(uiColors.surfaceContainer); cornerRadius = dp(12).toFloat()
            }
        }
        detailsToggle = ui.quiet(ui.button("履歴・使い方") {
            // Only an explicit user action changes disclosure. Sending and history updates do not.
            val open = detailsPanel.visibility != View.VISIBLE
            detailsPanel.visibility = if (open) View.VISIBLE else View.GONE
            updateDetailsToggle(open)
        }).apply { tag = "ac-details-toggle" }
        updateDetailsToggle(false)
        addView(detailsToggle, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        addView(detailsPanel, LayoutParams(-1, -2))
        if (natureCloudLinked) {
            detailsPanel.addView(outerCaption("風向ボタンは上下の風向を切り替えます。予約と予約取消はNature RemoのLAN接続から互換赤外線信号を送ります。", 13f))
        } else {
            detailsPanel.addView(ui.text("互換リモコン", 16, true))
            detailsPanel.addView(outerCaption("温度は0.5℃刻みで操作できます。風向・予約は互換対応で動作未確認です。表示はLAMIで選んだ値です。", 13f))
        }
        lastSentValue = outerCaption("", 12f).apply {
            tag = "ac-last-sent-settings"
            setPadding(0, dp(9), 0, dp(3))
        }
        detailsPanel.addView(lastSentValue, LayoutParams(-1, -2))
        swingProblem = outerCaption("", 12f).apply {
            tag = "ac-swing-problem"; visibility = View.GONE
            setPadding(0, dp(3), 0, dp(3))
        }
        detailsPanel.addView(swingProblem, LayoutParams(-1, -2))
        auxiliaryLastSentValue = outerCaption("", 12f).apply { tag = "ac-aux-last-sent" }
        detailsPanel.addView(auxiliaryLastSentValue, LayoutParams(-1, -2))
        auxiliaryProblemValue = outerCaption("", 12f).apply { tag = "ac-aux-problem" }
        detailsPanel.addView(auxiliaryProblemValue, LayoutParams(-1, -2))
        detailsPanel.addView(outerCaption("表示はLAMIで選んだ設定です。元のリモコンや本体で変更した状態は読み取れません。停止中の温度・風量変更は設定だけを変更します。", 12f).apply {
            tag = "ac-state-guidance"
        })
        val temperatureGuidance = if (natureCloudLinked)
            "0.5℃単位の設定を引き継いだ場合は、温度ボタンで整数の温度を選んでください。"
        else "16℃設定は追加学習が必要です。"
        detailsPanel.addView(outerCaption("${temperatureGuidance}自動・除湿の風量は自動です。", 12f).apply {
            tag = "ac-temperature-guidance"
            setPadding(0, dp(6), 0, dp(2))
        })
        showState(shownState, null)
    }

    fun showState(state: ToshibaAcState, lastSent: ToshibaAcState?) {
        shownState = state
        modeValue.text = modeLabel(state.mode) + if (state.power) " · 運転設定" else " · 運転前の設定"
        temperatureValue.text = if (state.mode == ToshibaAcMode.FAN) "—" else temperatureLabel(state.temperatureC)
        fanValue.text = "風量：" + fanLabel(state.fan)
        lastSentValue.text = "最後の送信設定（受信未確認）\n" +
            (lastSent?.let(::stateLabel) ?: "設定一式の送信記録はありません。")
        lastSentValue.contentDescription = lastSentValue.text
        modeControls.forEach { (mode, button) -> button.isSelected = state.power && state.mode == mode }
        updateAuxiliaryText()
        updateEnabled()
    }

    fun showAuxiliary(saved: ToshibaAcAuxSavedState, problem: String? = null) {
        auxiliary = saved
        auxiliaryStorageProblem = problem
        updateAuxiliaryText()
        updateEnabled()
    }

    fun setControlsEnabled(enabled: Boolean, localIrAvailable: Boolean) {
        controlsEnabled = enabled
        if (this.localIrAvailable != localIrAvailable) {
            this.localIrAvailable = localIrAvailable
            updateAuxiliaryText()
        }
        updateEnabled()
    }

    fun showSwingBinding(actionName: String?, available: Boolean, problem: String? = null) {
        swingAvailable = natureCloudLinked || (actionName != null && available)
        swingBindingProblem = problem.takeUnless { natureCloudLinked }
        if (natureCloudLinked) {
            swingControl.text = "スイング"
            swingControl.contentDescription = "風向スイングを切り替える"
            swingProblem.text = "スイングの開始・停止状態は読み取れません。"
            swingProblem.visibility = View.VISIBLE
            updateEnabled()
            return
        }
        swingControl.text = if (actionName == null) "スイング\n学習が必要" else "スイング"
        swingControl.contentDescription = if (actionName == null) "スイング（学習が必要）"
            else "学習した「$actionName」をスイングボタンから送信"
        // Keep normal gestures; the explicit warning/details controls explain disabled bindings.
        swingControl.tooltipText = if (swingAvailable) null else problem
        swingProblem.text = problem?.let { "スイングを送信できません：$it" }
            ?: actionName?.let { "学習信号「$it」を使います。開始・停止の状態は読み取れません。" }.orEmpty()
        swingProblem.visibility = if (swingProblem.text.isEmpty()) View.GONE else View.VISIBLE
        swingProblem.setTextColor(if (problem == null) uiColors.onSurfaceVariant else uiColors.error)
        updateOperationWarning()
        updateEnabled()
    }

    private fun updateEnabled() {
        controls.forEach { it.isEnabled = controlsEnabled }
        if (::swingControl.isInitialized) swingControl.isEnabled = controlsEnabled && swingAvailable
        if (::temperatureUp.isInitialized) {
            temperatureUp.isEnabled = controlsEnabled && stepTemperature(increase = true) != null
            temperatureDown.isEnabled = controlsEnabled && stepTemperature(increase = false) != null
            fanControl.isEnabled = controlsEnabled && shownState.mode !in listOf(ToshibaAcMode.AUTO, ToshibaAcMode.DRY)
        }
        if (::directionControl.isInitialized) {
            directionControl.isEnabled = if (natureCloudLinked) controlsEnabled else auxiliaryControlsEnabled()
            timerOnControl.isEnabled = auxiliaryControlsEnabled()
            timerOffControl.isEnabled = auxiliaryControlsEnabled()
            timerSendControl.isEnabled = canSendTimer()
            timerCancelControl.isEnabled = auxiliaryControlsEnabled() && shownState.power
            timerClearControl.isEnabled = auxiliaryControlsEnabled() && hasTimerSelection()
        }
    }

    private fun stepTemperature(increase: Boolean): Double? {
        if (shownState.mode == ToshibaAcMode.FAN) return null
        val current = shownState.temperatureC
        val next = if (natureCloudLinked) {
            if (increase) floor(current) + 1 else ceil(current) - 1
        } else if (increase) {
            (current + 0.5).coerceAtLeast(17.0)
        } else current - 0.5
        val minimum = if (natureCloudLinked) 16.0 else 17.0
        return next.takeIf { it in minimum..30.0 }
    }

    private fun auxiliaryControlsEnabled(): Boolean = controlsEnabled && localIrAvailable && auxiliaryStorageProblem == null
    private fun hasTimerSelection(): Boolean = auxiliary.timerSelection.onMinutes != null || auxiliary.timerSelection.offMinutes != null
    private fun canSendTimer(): Boolean = auxiliaryControlsEnabled() && hasTimerSelection() &&
        (auxiliary.timerSelection.onMinutes != null || shownState.power)

    private fun updateAuxiliaryText() {
        if (!::timerSelectionValue.isInitialized) return
        directionControl.text = if (natureCloudLinked) "風向\n切替" else "風向\n選択：${auxiliary.direction?.label ?: "未選択"}"
        directionControl.contentDescription = if (natureCloudLinked) "上下の風向を切り替える"
        else "風向の選択：${auxiliary.direction?.label ?: "未選択"}。押すたび次の風向を1回送信します。実位置は読み取りません。"
        timerOnControl.text = "入タイマー\n${timerLabel(auxiliary.timerSelection.onMinutes)}"
        timerOffControl.text = "切タイマー\n${timerLabel(auxiliary.timerSelection.offMinutes)}"
        timerOnControl.contentDescription = "入タイマーの選択：${timerLabel(auxiliary.timerSelection.onMinutes)}。押すたび時間を進めます。このボタンでは送信しません。"
        timerOffControl.contentDescription = "切タイマーの選択：${timerLabel(auxiliary.timerSelection.offMinutes)}。押すたび時間を進めます。このボタンでは送信しません。"
        timerSelectionValue.text = "送信する時間の選択\n入：${timerLabel(auxiliary.timerSelection.onMinutes)} / 切：${timerLabel(auxiliary.timerSelection.offMinutes)}\n0.5〜10時間は0.5刻み、11〜24時間は1時間刻み"
        timerSelectionValue.contentDescription = timerSelectionValue.text
        auxiliaryLastSentValue.text = "最後の補助操作送信（受信未確認）\n${auxiliary.lastSentLabel ?: "送信記録はありません。"}"
        auxiliaryLastSentValue.contentDescription = auxiliaryLastSentValue.text
        val problem = auxiliaryProblem()
        auxiliaryProblemValue.text = problem ?: if (!shownState.power)
            "停止中の切予約だけの送信・予約取消は追加学習が必要です。入予約を含む選択は送信できます。時間選択のクリアでは本体へ送信しません。"
            else "予約は本体へ赤外線で送信します。予約の成立・残り時間は読み取りません。時間選択のクリアでは本体の予約を取り消しません。"
        auxiliaryProblemValue.setTextColor(if (problem == null) uiColors.onSurfaceVariant else uiColors.error)
        auxiliaryProblemValue.contentDescription = auxiliaryProblemValue.text
        updateOperationWarning()
    }

    private fun updateDetailsToggle(open: Boolean) {
        detailsToggle.text = if (open) "履歴・使い方を閉じる" else "履歴・使い方"
        detailsToggle.contentDescription = if (open) "履歴・使い方を閉じる" else "履歴・使い方を開く"
    }

    private fun updateOperationWarning() {
        if (!::operationWarning.isInitialized) return
        val auxiliaryProblem = auxiliaryProblem()
        val summary = when {
            auxiliaryProblem != null && swingBindingProblem != null -> "一部の補助操作を送信できません（理由を見る）"
            auxiliaryProblem != null -> "${auxiliaryOperationLabel()}を送信できません（理由を見る）"
            swingBindingProblem != null -> "スイングを送信できません（理由を見る）"
            else -> null
        }
        if (summary != null && operationWarning.text.toString() != summary) operationWarning.text = summary
        operationWarning.contentDescription = summary ?: "補助操作の状態"
        operationWarning.visibility = if (summary == null) View.GONE else View.VISIBLE
    }

    private fun showOperationWarning() {
        val messages = listOfNotNull(
            swingBindingProblem?.let { "スイング：${it.ifBlank { "信号と送信設定を確認してください。" }}" },
            auxiliaryProblem()?.let { "${auxiliaryOperationLabel()}：${it.ifBlank { "保存した設定を確認してください。" }}" },
        )
        if (messages.isEmpty()) return
        AlertDialog.Builder(context).setTitle("補助操作の確認")
            .setMessage(messages.joinToString("\n\n"))
            .setPositiveButton("閉じる", null).show()
    }

    private fun auxiliaryOperationLabel(): String = if (natureCloudLinked) "予約" else "風向・予約"

    private fun auxiliaryProblem(): String? = auxiliaryStorageProblem ?: if (natureCloudLinked && !localIrAvailable)
        "予約を送るには、送信元設定でNature RemoのLAN接続先を登録してください。" else null

    private fun request(next: ToshibaAcState, transmit: Boolean) {
        if (controlsEnabled) onRequest(next, transmit)
    }

    private fun modeButton(mode: ToshibaAcMode, color: Int = Color.rgb(244, 243, 228)): Button =
        key(modeLabel(mode), mode.name, color) {
            val fan = if (mode == ToshibaAcMode.AUTO || mode == ToshibaAcMode.DRY) ToshibaAcFan.AUTO else shownState.fan
            request(shownState.copy(power = true, mode = mode, fan = fan), true)
        }.also { modeControls[mode] = it; it.contentDescription = "エアコンの" + modeLabel(mode) + "を開始" }

    private fun key(label: String, id: String, color: Int = Color.rgb(246, 245, 231), onClick: () -> Unit): Button =
        Button(context).apply {
            text = label; tag = "ac-operation:$id"; isAllCaps = false
            minWidth = 0; minimumWidth = 0; minHeight = dp(48); minimumHeight = dp(48)
            gravity = Gravity.CENTER; setPadding(dp(2), dp(2), dp(2), dp(2))
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(Color.rgb(153, 154, 139), Color.rgb(46, 59, 48))))
            backgroundTintList = null
            fun shape(fill: Int, selected: Boolean = false) = GradientDrawable().apply {
                setColor(fill); cornerRadius = dp(26).toFloat()
                setStroke(dp(if (selected) 2 else 1), if (selected) Color.rgb(61, 103, 74) else Color.rgb(180, 183, 160))
            }
            background = StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), shape(Color.rgb(232, 233, 216)))
                addState(intArrayOf(android.R.attr.state_pressed), shape(Color.rgb(199, 216, 191)))
                addState(intArrayOf(android.R.attr.state_selected), shape(color, true))
                addState(intArrayOf(), shape(color))
            }
            setAutoSizeTextTypeUniformWithConfiguration(11, 17, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            setOnClickListener { onClick() }
            controls.add(this)
        }

    private fun caption(value: String, size: Float, bold: Boolean = false) = TextView(context).apply {
        text = value; textSize = size; setTextColor(Color.rgb(45, 60, 49))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun outerCaption(value: String, size: Float) = ui.text(value, size.toInt()).apply {
        setTextColor(uiColors.onSurfaceVariant)
    }

    private fun fixedCaption(value: String, id: String, lines: Int) = caption(value, 12f).apply {
        tag = id; setLines(lines); setPadding(0, dp(6), 0, dp(4))
        height = lineHeight * (lines + 1) + compoundPaddingTop + compoundPaddingBottom
    }

    private fun column() = LinearLayout(context).apply { orientation = VERTICAL }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun stateLabel(state: ToshibaAcState): String = if (!state.power) "停止" else
        modeLabel(state.mode) + (if (state.mode == ToshibaAcMode.FAN) "" else " · ${temperatureLabel(state.temperatureC)}") + " · 風量" + fanLabel(state.fan)

    private fun temperatureLabel(temperatureC: Double): String = String.format(Locale.ROOT, "%.1f℃", temperatureC)
    private fun timerLabel(minutes: Int?): String = minutes?.let { String.format(Locale.ROOT, "%.1f時間後", it / 60.0) } ?: "未選択"

    private fun modeLabel(mode: ToshibaAcMode): String = when (mode) {
        ToshibaAcMode.COOL -> "冷房"
        ToshibaAcMode.DRY -> "除湿"
        ToshibaAcMode.HEAT -> "暖房"
        ToshibaAcMode.AUTO -> "自動"
        ToshibaAcMode.FAN -> "送風"
    }

    private fun fanLabel(fan: ToshibaAcFan): String =
        if (natureCloudLinked) fan.natureCloudLevel?.let { "${it}段階目" } ?: fan.label else fan.label

    private companion object {
        val fanOrder = listOf(ToshibaAcFan.AUTO, ToshibaAcFan.QUIET, ToshibaAcFan.LOW,
            ToshibaAcFan.MEDIUM, ToshibaAcFan.HIGH, ToshibaAcFan.POWERFUL)
    }
}
