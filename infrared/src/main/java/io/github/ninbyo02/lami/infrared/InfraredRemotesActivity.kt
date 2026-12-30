package io.github.ninbyo02.lami.infrared

import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.AudioManager
import android.media.ToneGenerator
import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import android.net.Uri
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.util.TypedValue
import android.view.Gravity
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.widget.PopupMenu
import io.github.ninbyo02.lami.infrared.atv.AndroidTvVoiceActivity
import io.github.ninbyo02.lami.infrared.atv.AtvConnectionStore
import io.github.ninbyo02.lami.infrared.atv.AtvConnection
import io.github.ninbyo02.lami.infrared.atv.AtvIdentityStore
import io.github.ninbyo02.lami.infrared.atv.AtvRemoteVoiceClient
import io.github.ninbyo02.lami.infrared.atv.AtvVoiceSource
import io.github.ninbyo02.lami.infrared.atv.AtvVoiceTransport
import io.github.ninbyo02.lami.infrared.atv.AndroidMicrophoneSource
import io.github.ninbyo02.lami.infrared.atv.InlineTvVoiceSession
import io.github.ninbyo02.lami.infrared.atv.InlineTvVoiceState
import io.github.ninbyo02.lami.infrared.atv.InlineTvVoicePhase
import io.github.ninbyo02.lami.infrared.atv.InlineTvVoiceOutcome
import java.io.IOException
import io.github.ninbyo02.remotest.RemoDiagnostics
import io.github.ninbyo02.remotest.RemoErrorKind
import io.github.ninbyo02.remotest.RemoException
import io.github.ninbyo02.remotest.RemoLocalClient
import io.github.ninbyo02.remotest.RemoSignal
import io.github.ninbyo02.remotest.RemoSignalPlayback
import io.github.ninbyo02.remotest.RemoSignalStore
import io.github.ninbyo02.remotest.RemoSignalReceiver
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** Shared by LAMI and the standalone learning app. Playback uses the explicitly selected source. */
open class InfraredRemotesActivity : Activity() {
    protected open val remoteVoiceInput: RemoteVoiceInput? = null

    private val ui by lazy { RemoteUiStyle(this) }
    private val preferences by lazy { getSharedPreferences("lami_infrared", MODE_PRIVATE) }
    private val store by lazy { InfraredRemoteStore(preferences) }
    private val chatPermissions by lazy { RemoteChatPermissionStore(this) }
    private val diagnostics by lazy { RemoDiagnostics(this) }
    private val transmitRouter by lazy { InfraredTransmitRouter(this) }
    private val cloudAcProvider by lazy { androidNatureCloudAcProvider(this) }
    private var transmitSnapshot: InfraredTransmitSnapshot? = null
    private val routedTransmission = ThreadLocal<InfraredTransmitSnapshot>()
    @Volatile private var holdingTarget: HoldTarget? = null
    private var sourceRefreshPending = false
    private lateinit var transmitSourceInfo: TextView
    private var transmitGuidance: TextView? = null
    private lateinit var transmitProblem: TextView
    private var transmitCarrierInfo: TextView? = null
    private val tvConnections by lazy { SonyTvConnectionStore(this) }
    private val inlineTvConnections by lazy { AtvConnectionStore(this) }
    private val inlineConnectionPreferences by lazy { getSharedPreferences(AtvConnectionStore.PREFERENCES_NAME, MODE_PRIVATE) }
    private val worker = Executors.newSingleThreadExecutor()
    private val controlCoordinator = RemoteControlCoordinator.shared
    private val transmitLock = controlCoordinator.transmissionLock
    private val holdSessionOwner = Any()
    private val voiceSessionOwner = Any()
    // A private seam keeps instrumentation checks optical-output-free; production uses the router.
    private var transmitSignal: (RemoSignal) -> Unit = { signal ->
        transmitRouter.send(signal, routedTransmission.get() ?: throw IOException("送信元を確認できません。もう一度操作してください。"))
    }
    private lateinit var holdController: InfraredHoldController
    private val repeatButtons = mutableListOf<Button>()
    private var holdingButton: Button? = null
    private var holdFailure: String? = null
    private val buttons = mutableListOf<Button>()
    private val rowButtons = mutableListOf<Button>()
    private val sendButtons = mutableListOf<Button>()
    private val natureCloudSendButtons = mutableSetOf<Button>()
    private val unavailableModelButtons = mutableSetOf<Button>()
    private val toshibaAcStates by lazy { ToshibaAcStateStore(this) }
    private val toshibaAcAuxStates by lazy { ToshibaAcAuxStateStore(this) }
    private var toshibaAcView: ToshibaAcRemoteView? = null
    private var toshibaAcDeviceId: String? = null
    private var toshibaAcStateReadable = true
    private var toshibaAcAuxReadable = true
    private var shownToshibaAcState: ToshibaAcSavedState? = null
    private var shownToshibaAcAux: ToshibaAcAuxSavedState? = null
    private val voiceButtons = mutableListOf<Button>()
    private var voiceRequestDeviceId: String? = null
    private var voiceRequestMode: String? = null
    private var pendingVoiceResult: Triple<String, String, String>? = null
    private var pendingConfirmedAction: Pair<String, IrRemoteAction>? = null
    private var lamiVoiceButton: Button? = null
    private var lamiVoiceRequest: LamiVoiceRequest? = null
    private var lamiVoicePermissionRequest: LamiVoiceRequest? = null
    private var chatPermissionDialog: AlertDialog? = null
    private var pendingChatPermissionOperation: (() -> Unit)? = null
    @Volatile private var operationResumed = false
    @Volatile private var inlineVoiceFocused = false
    private var devices = emptyList<IrRemoteDevice>()
    @Volatile private var selectedId: String? = null
    private var captured: RemoSignal? = null
    private var busy = false
    private var storageAvailable = true
    private var emitterAvailable = false
    private val isLearningScreen by lazy { intent.getStringExtra(EXTRA_SCREEN) == SCREEN_LEARNING }
    private var hasResumed = false
    private var renderingSelection = false
    private var requestGeneration = 0
    private var requestFuture: Future<*>? = null
    private var waitingForSignal = false
    private var learningCancellation: AtomicBoolean? = null
    private var lastReceiveDetail: String? = null
    private var activeReceiveEndpoint: String? = null
    private lateinit var phoneCapabilities: PhoneIrCapabilities
    private lateinit var status: TextView
    private var errorToast: Toast? = null
    private var operationStatusHide: Runnable? = null
    private var inlineStatusHide: Runnable? = null
    private var inlineStatusShown = false
    private var noticeDeviceId: String? = null
    private var lightingConfigurationButton: Button? = null
    private lateinit var deviceChoice: Spinner
    private lateinit var deviceName: EditText
    private lateinit var category: Spinner
    private lateinit var actionList: LinearLayout
    private lateinit var selectedActionsInfo: TextView
    private lateinit var registrationTarget: TextView
    private lateinit var host: EditText
    private lateinit var actionName: EditText
    private lateinit var signalInfo: TextView
    private lateinit var shortPress: CheckBox
    private lateinit var learnButton: Button
    private lateinit var cancelLearnButton: Button
    private lateinit var receiveDetailsButton: Button
    private lateinit var saveButton: Button
    private lateinit var renameButton: Button
    private lateinit var deleteButton: Button
    private lateinit var exportButton: Button
    private lateinit var importButton: Button
    private var compatibilityCard: View? = null
    private lateinit var compatibilityButton: Button
    private var sonyCompatibilityCard: View? = null
    private lateinit var sonyCompatibilityButton: Button
    private var toshibaAcCard: View? = null
    private lateinit var toshibaAcRegisterButton: Button
    private var acSettingLearningCard: View? = null
    private lateinit var acSettingLearningButton: Button
    private var toshibaSwingCard: View? = null
    private lateinit var toshibaSwingChoice: Spinner
    private lateinit var toshibaSwingInfo: TextView
    private lateinit var toshibaSwingAssign: Button
    private lateinit var toshibaSwingRemove: Button
    private var tvTextConnectionCard: View? = null
    private lateinit var tvTextConnectionButton: Button
    private var atvPairingCard: View? = null
    private lateinit var atvPairingButton: Button
    private lateinit var registrationMethodChoice: Spinner
    private lateinit var registrationDiagnosis: TextView
    private var learningCard: View? = null
    private var learningStep = 1
    private lateinit var learningProgress: TextView
    private lateinit var learningPrepare: LinearLayout
    private lateinit var learningReceive: LinearLayout
    private lateinit var learningReview: LinearLayout
    private lateinit var learningReviewSummary: TextView
    private lateinit var learningNext: Button
    private lateinit var learningEdit: Button
    private lateinit var learningRetake: Button
    private lateinit var learningActions: LinearLayout
    private lateinit var learningTechnical: LinearLayout
    private var deviceManagement: LinearLayout? = null
    private var bodyScroll: ScrollView? = null
    private var newDeviceForm: View? = null
    private var registrationMethod = RegistrationMethod.COMPATIBLE
    private var methodDeviceId: String? = null
    private var restoredMethod: RegistrationMethod? = null
    private var renderingMethod = false
    private var inlineVoiceSession: InlineTvVoiceSession? = null
    @Volatile private var inlineVoiceExpectedId: String? = null
    @Volatile private var inlineVoiceExpectedConnection: AtvConnection? = null
    private var inlinePermissionDeviceId: String? = null
    private var inlinePermissionReadyDeviceId: String? = null
    private lateinit var inlineVoiceStatus: TextView
    private val inlineVoiceButtonStyles = java.util.IdentityHashMap<Button, InlineVoiceButtonStyle>()
    private var inlineVoiceCue: ToneGenerator? = null
    private var inlineVoiceDeadline: Runnable? = null
    private var inlineVoiceEpoch = 0L
    private val inlineReleaseCue = Runnable { stopInlineVoiceCue() }
    // Factories are looked up at use time; native tests replace them before any microphone gesture.
    private var inlineVoiceTransportFactory: (String) -> AtvVoiceTransport = { id ->
        val connection = inlineVoiceExpectedConnection
            ?: throw IOException("TVの接続設定を確認してください。")
        if (!isInlineVoiceTargetValid(id)) throw IOException("対象が変わったため音声入力を中止しました。")
        AtvRemoteVoiceClient(connection, AtvIdentityStore(this).get())
    }
    private var inlineVoiceSourceFactory: () -> AtvVoiceSource = { AndroidMicrophoneSource() }
    private var inlineVoicePermission: () -> Boolean = {
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    private var inlineVoiceReadinessCue: () -> Unit = { playInlineVoiceCue() }
    private var inlineVoiceRequestPermission: () -> Unit = {
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), INLINE_TV_MIC_PERMISSION)
    }
    private val inlinePreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (prefs === inlineConnectionPreferences || key == null || key == "selected_device_id" || key == InfraredRemoteStore.STORAGE_KEY) {
            runOnUiThread {
                val id = inlineVoiceExpectedId
                if (id != null && !inlineVoiceTargetMatches(id)) cancelInlineVoice()
                if (prefs === preferences && holdingTarget != null && holdController.isActive) {
                    holdFailure = HOLD_TARGET_CHANGED
                    report(HOLD_TARGET_CHANGED, true)
                    cancelRepeatInteraction()
                }
                if (prefs === preferences && lamiVoiceRequest?.let { !lamiVoiceTargetMatches(it) } == true) {
                    cancelLamiVoice()
                }
            }
        }
    }

    private data class InlineVoiceButtonStyle(
        val label: CharSequence, val description: CharSequence?, val colors: ColorStateList,
        val tint: ColorStateList?, val minHeight: Int, val minimumHeight: Int,
    )

    private data class HoldTarget(
        val deviceId: String,
        val action: IrRemoteAction,
        val snapshot: InfraredTransmitSnapshot,
        val registration: String,
    )

    private class LamiVoiceRequest(
        val device: IrRemoteDevice,
        val api: RemoteControlApi,
        val snapshot: InfraredTransmitSnapshot,
        val revision: String,
    ) {
        var started = false
        var capture: AutoCloseable? = null
        var dialog: AlertDialog? = null
        var afterDialog: (() -> Unit)? = null
        var transcript: String? = null

        fun feedback(message: String): String = transcript?.let { "聞き取り「$it」\n$message" } ?: message
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        RemoteUiStyle.prepare(this)
        super.onCreate(savedInstanceState)
        RemoteUiStyle.applyWindow(this)
        learningStep = savedInstanceState?.getInt("learning_ui_step", 1)?.coerceIn(1, 3) ?: 1
        restoredMethod = savedInstanceState?.getString("registration_method")?.let {
            runCatching { RegistrationMethod.valueOf(it) }.getOrNull()
        }
        voiceRequestDeviceId = savedInstanceState?.getString("voice_request_device_id")
        voiceRequestMode = savedInstanceState?.getString("voice_request_mode")
        val content = column().apply {
            setPadding(dp(16), dp(8), dp(16), dp(24))
            isFocusableInTouchMode = true
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(ui.colors.background)
            addView(content)
        }
        bodyScroll = scroll
        val operationLayer = FrameLayout(this).apply {
            tag = "operation-status-overlay"
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
        }
        if (!isLearningScreen && remoteVoiceInput != null) {
            lamiVoiceButton = ui.quiet(ui.button(LAMI_VOICE_LABEL, ::startLamiVoiceInput)).apply {
                tag = "remote-lami-voice"
                minWidth = dp(112)
                setSingleLine(true)
            }
        }
        val screen = column().apply {
            tag = "remote-ui-screen"
            setBackgroundColor(ui.colors.background)
            addView(ui.topBar(if (isLearningScreen) "機器の登録・学習" else "リモコン操作", lamiVoiceButton) { finish() })
            addView(operationLayer, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        inlineVoiceStatus = text("", 14).apply {
            tag = "tv-inline-voice-status"
            contentDescription = "TV音声入力の状況"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(20), dp(8), dp(20), dp(8))
            setLines(2)
            height = lineHeight * 2 + compoundPaddingTop + compoundPaddingBottom
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.INVISIBLE
            background = GradientDrawable().apply { setColor(ui.colors.primaryContainer); cornerRadius = dp(12).toFloat() }
        }
        if (!isLearningScreen) operationLayer.addView(inlineVoiceStatus, FrameLayout.LayoutParams(-1,
            -2, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(8)) })
        setContentView(screen)
        applyInsets(screen)
        if (isLearningScreen) {
            content.addView(text("機器と登録方法を選んで、必要なボタンを追加します。", 14))
        } else {
            transmitGuidance = text("", 13).apply { tag = "infrared-transmit-guidance" }
            content.addView(transmitGuidance)
        }
        transmitSourceInfo = text("", 13).apply { tag = "infrared-transmit-source"; setTextColor(ui.colors.onSurfaceVariant) }
        transmitProblem = text("", 13).apply { tag = "infrared-transmit-problem" }
        content.addView(transmitSourceInfo)
        content.addView(transmitProblem)
        if (!isLearningScreen) content.addView(ui.quiet(button("送信元を変更", ::chooseTransmitSource))
            .apply { tag = "infrared-transmit-source-change" })
        refreshTransmitRoute()
        status = text(if (isLearningScreen) "登録先の機器を選ぶか、新しい機器を追加してください。" else "", 14).apply {
            tag = "remote-ui-status"
            setLines(2)
            // Keep status height stable; tap for the full message when it is longer.
            if (isLearningScreen) height = lineHeight * 3 + compoundPaddingTop + compoundPaddingBottom
            setPadding(dp(16), dp(6), dp(16), dp(6))
            ellipsize = TextUtils.TruncateAt.END
            contentDescription = text
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            if (!isLearningScreen) visibility = View.INVISIBLE
            setOnClickListener {
                AlertDialog.Builder(this@InfraredRemotesActivity)
                    .setTitle("操作状況").setMessage(text).setPositiveButton("閉じる", null).show()
            }
        }
        holdController = InfraredHoldController(
            transmit = { signal -> transmitSerially(signal) },
            onFailure = { error -> runOnUiThread {
                if (!isDestroyed && holdingButton != null) {
                    holdFailure = error.message ?: "連続送信に失敗しました。"
                    report(holdFailure.orEmpty(), true)
                }
            } },
            onStopped = {
                controlCoordinator.endExclusiveSession(holdSessionOwner)
                runOnUiThread {
                    if (!isDestroyed && holdingButton != null) {
                        val name = holdingTarget?.action?.name.orEmpty()
                        holdingButton?.apply { isPressed = false; parent?.requestDisallowInterceptTouchEvent(false) }
                        holdingButton = null
                        holdingTarget = null
                        busy = false
                        if (holdFailure == null) report("「" + name + "」の連続操作を停止しました。")
                        holdFailure = null
                        applyTransmitRefresh()
                        updateEnabled()
                    }
                }
            },
        )

        card(content, if (isLearningScreen) "1  登録・編集する機器を選択" else "操作する機器を選択") { panel ->
            deviceChoice = Spinner(this).apply { contentDescription = "操作する機器"; ui.styleSpinner(this) }
            panel.addView(deviceChoice)
            deviceChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (renderingSelection) return
                    // Read the current adapter item: callbacks from an earlier adapter may arrive late.
                    val next = (parent?.selectedItem as? DeviceChoiceItem)?.deviceId
                    if (next != selectedId) {
                        cancelLamiVoice()
                        cancelInlineVoice()
                        cancelRepeatInteraction()
                        selectedId = next
                        rememberSelection()
                        captured = null
                        learningStep = 1
                        if (isLearningScreen) {
                            signalInfo.text = "登録する信号をRemoから取得してください。"
                            registrationDiagnosis.text = "取得した信号の保存・送信可否をここに表示します。"
                        }
                        renderActions()
                    }
                }
            }
            if (isLearningScreen) {
                val management = column().apply { tag = "remote-device-management"; visibility = View.GONE }
                deviceManagement = management
                panel.addView(ui.quiet(button("機器を管理") {
                    management.visibility = if (management.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }).apply { tag = "remote-device-management-toggle" })
                renameButton = button("選択した機器の名前・種類を変更") { renameDevice() }
                management.addView(renameButton)
                management.addView(button("新しい機器を追加") {
                    newDeviceForm?.let { it.visibility = if (it.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
                })
                val form = column().apply { visibility = View.GONE }
                newDeviceForm = form
                deviceName = edit("新しい機器名（例: リビング照明）", "新しい機器名")
                form.addView(deviceName)
                form.addView(text("新しい機器の種類", 13))
                category = Spinner(this).apply {
                    adapter = adapter(CATEGORIES)
                    contentDescription = "新しい機器の種類"
                }
                form.addView(category)
                form.addView(button("機器を登録") { addDevice() })
                management.addView(form)
                deleteButton = button("選択した機器を削除") { deleteDevice() }
                management.addView(ui.quiet(deleteButton))
                panel.addView(management)
            }
        }
        if (!isLearningScreen) addActionManagementCard(content)
        if (isLearningScreen) {
            acSettingLearningCard = card(content, "エアコンの設定を順番に学習") { panel ->
                panel.addView(text("条件に合わせて順番に収集します。途中から再開できます。", 13))
                acSettingLearningButton = button("エアコンの設定を学習") {
                    selectedDevice()?.takeIf { it.category == "エアコン" }?.let { device ->
                        startActivity(AcSettingLearningActivity.learningIntent(this, device.id))
                    }
                }.apply { tag = "ac-setting-learning-open" }
                panel.addView(acSettingLearningButton)
            }
            card(content, "2  ボタンの登録方法") { panel ->
                registrationMethodChoice = Spinner(this).apply { contentDescription = "ボタンの登録方法"; ui.styleSpinner(this) }
                panel.addView(registrationMethodChoice)
                panel.addView(text("対応リモコンからの登録はRemo不要です。", 13))
                registrationMethodChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        if (renderingMethod) return
                        val method = (parent?.selectedItem as? RegistrationMethodItem)?.method ?: return
                        if (registrationMethod != method) {
                            registrationMethod = method
                            captured = null
                            learningStep = 1
                            signalInfo.text = "登録する信号をRemoから取得してください。"
                            registrationDiagnosis.text = "取得した信号の保存・送信可否をここに表示します。"
                            updateEnabled()
                        }
                    }
                }
            }
            compatibilityCard = card(content, "Panasonic照明（HK9488系）のボタンを登録") { panel ->
                panel.addView(text("全灯・点灯／普段・消灯・常夜灯・明るい・暗い・おやすみ30分をまとめて登録、または1つずつ選んで登録できます。", 14))
                panel.addView(text("登録済みの互換ボタンからチャンネルと周波数を引き継ぎます。同じ操作の重複追加や、既存ボタンの上書きはしません。", 13))
                panel.addView(text("HK9488系で全灯の動作例があります。登録した機器での反応は操作ごとに確認してください。", 13))
                compatibilityButton = button("互換ボタンを登録") { addCompatibleButtons() }
                panel.addView(compatibilityButton)
            }
            sonyCompatibilityCard = card(content, "SONYテレビ（RMF-TX400J系）のボタンを登録") { panel ->
                panel.addView(text("RMF-TX400Jの赤外線56ボタンをまとめて、または1つずつ登録できます。他メーカーのテレビには使えません。", 14))
                panel.addView(text("音声検索はBluetooth通信のため対象外です。通常の操作は40 kHzの赤外線で送ります。公開実測に基づく互換信号なので、テレビでの反応は操作ごとに確認してください。", 13))
                panel.addView(text("型番と実物の配置を登録します。同じ操作は再利用し、元のボタンを保持します。スマホを送信元にした場合のみ、音量・チャンネル・方向キーを長押しで連続操作できます。", 13))
                sonyCompatibilityButton = button("SONYテレビの互換ボタンを登録") { addSonyTvButtons() }
                panel.addView(sonyCompatibilityButton)
            }
            toshibaAcCard = card(content, "東芝エアコン（RG10J5(B3H)/BGJ）の互換リモコン") { panel ->
                panel.addView(text("RAS-G251Mと付属リモコンRG10J5(B3H)/BGJ向けの互換リモコンです。この機器で基本運転と学習したスイングの動作例があります。0.5℃刻みは取得した26.5℃の信号を基に対応しています。", 14))
                panel.addView(text("温度は17.0～30.0℃・0.5℃刻み。風向5段階と予約にも互換対応しています。スイングは学習した信号を使います。", 13))
                toshibaAcRegisterButton = button("東芝エアコンの互換リモコンを登録") { addToshibaAcButtons() }
                panel.addView(toshibaAcRegisterButton)
            }
            val deviceSettings = column().apply { tag = "remote-device-settings"; visibility = View.GONE }
            lightingConfigurationButton = button("照明のチャンネル設定") { showLightingConfigurationDialog() }.apply {
                tag = "lighting-channel-settings-open"
            }.also { deviceSettings.addView(it) }
            toshibaSwingCard = card(deviceSettings, "学習したスイングの割り当て") { panel ->
                panel.addView(text("このエアコンに学習した信号を、操作画面のスイングに割り当てます。元の信号と送信設定は変えません。開始・停止の状態は自動判定しません。", 13))
                toshibaSwingInfo = text("", 13).apply { tag = "ac-swing-binding-info" }
                panel.addView(toshibaSwingInfo)
                toshibaSwingChoice = Spinner(this).apply { contentDescription = "学習したスイング" }
                panel.addView(toshibaSwingChoice)
                toshibaSwingAssign = button("スイングに割り当てる") {
                    val id = (toshibaSwingChoice.selectedItem as? SwingChoiceItem)?.actionId
                    if (id == null) report("割り当てる学習信号を選んでください。", true)
                    else assignToshibaSwing(id)
                }
                toshibaSwingRemove = button("スイングの割り当てを解除") { assignToshibaSwing(null) }
                panel.addView(toshibaSwingAssign); panel.addView(toshibaSwingRemove)
            }
            atvPairingCard = card(deviceSettings, "Android TVの音声入力（Wi-Fi）") { panel ->
                panel.addView(text("スマホのマイク音声をAndroid TVへ渡し、TV側の音声入力で認識します。同じネットワークでTV画面に表示されるコードを入力してペア設定してください。", 14))
                panel.addView(text("事前共有キーは不要です。音声の対応はTVのAndroid TV Remote Serviceで確認します。", 13))
                atvPairingButton = button("Android TVとペア設定") {
                    selectedDevice()?.let { startActivity(AndroidTvVoiceActivity.pairingIntent(this, it.id)) }
                }
                panel.addView(atvPairingButton)
            }
            tvTextConnectionCard = card(deviceSettings, "TVの文字入力（Wi-Fi）") { panel ->
                panel.addView(text("スマホで話した言葉を、SONYテレビで開いている検索欄に入力できます。TVとスマホを同じWi-Fiに接続し、TVのIPコントロールを設定してください。", 14))
                panel.addView(text("赤外線の操作とは別の接続です。TVのマイクやGoogleアシスタントへ音声そのものを送る機能ではありません。", 13))
                tvTextConnectionButton = button("TV文字入力の接続設定") { configureTvTextConnection() }
                panel.addView(tvTextConnectionButton)
            }
            learningCard = card(content, "Remoで新しいボタンを学習") { panel ->
                registrationTarget = text("", 15, true).apply { contentDescription = "ボタンの登録先" }
                panel.addView(registrationTarget)
                learningProgress = text("", 14, true).apply {
                    tag = "remote-learning-progress"; setTextColor(ui.colors.primary)
                }
                panel.addView(learningProgress)
                panel.addView(text("学習にはLocal API対応のNature Remoが必要です。", 13))
                val connection = column().apply { tag = "remote-learning-connection-settings"; visibility = View.GONE }
                panel.addView(ui.quiet(button("接続設定") {
                    connection.visibility = if (connection.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }).apply { tag = "remote-learning-connection-toggle" })
                host = edit("RemoのIPアドレス（例: 192.168.1.50）", "学習用RemoのIPアドレス").apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    setText(savedInstanceState?.getString("host") ?: preferences.getString("host",
                        getSharedPreferences("remo_test", MODE_PRIVATE).getString("host", "")))
                }
                connection.addView(host)
                connection.addView(text("Remoとスマホを同じWi-Fiにつなぎます。Local API非対応の機種では学習できません。", 13))
                connection.addView(ui.quiet(button("対応するRemoの機種を確認（公式）") {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://developer.nature.global/")))
                }))
                panel.addView(connection)

                learningPrepare = column().apply { tag = "remote-learning-prepare" }
                learningPrepare.addView(text("保存するボタン名", 16, true))
                actionName = edit("例: 電源・音量アップ・風量", "登録するボタン名").apply {
                    setText(savedInstanceState?.getString("action_name").orEmpty())
                }
                learningPrepare.addView(actionName)
                learningPrepare.addView(text("元のリモコンで押すボタンの名前を入力します。", 13))
                panel.addView(learningPrepare)

                learningReceive = column().apply { tag = "remote-learning-receive-step" }
                learningReceive.addView(text("元のリモコンをRemoに向けて、ボタンを短く押してください。", 16, true))
                learningReceive.addView(text("「信号を取得」で読み取ります。受信待ちは最大約20秒です。", 14))
                signalInfo = text("登録する信号をRemoから取得してください。", 14).apply {
                    setLines(2); height = lineHeight * 3 + compoundPaddingTop + compoundPaddingBottom
                    ellipsize = TextUtils.TruncateAt.END
                }
                learningReceive.addView(signalInfo)
                panel.addView(learningReceive)

                learningReview = column().apply { tag = "remote-learning-review" }
                learningReviewSummary = text("", 16, true).apply { tag = "remote-learning-summary" }
                learningReview.addView(learningReviewSummary)
                learningEdit = ui.quiet(button("登録内容を編集") { learningStep = 1; updateLearningFlow() })
                learningRetake = ui.quiet(button("取り直す") { learningStep = 2; updateLearningFlow() })
                learningReview.addView(learningEdit); learningReview.addView(learningRetake)
                learningTechnical = column().apply { tag = "remote-learning-technical"; visibility = View.GONE }
                learningReview.addView(ui.quiet(button("信号と送信設定の詳細") {
                    learningTechnical.visibility = if (learningTechnical.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }).apply { tag = "remote-learning-technical-toggle" })
                registrationDiagnosis = text("取得した信号の保存・送信可否をここに表示します。", 13).apply {
                    contentDescription = "取得した信号の詳細"
                    setOnClickListener {
                        AlertDialog.Builder(this@InfraredRemotesActivity).setTitle("取得内容の確認")
                            .setMessage(text).setPositiveButton("閉じる", null).show()
                    }
                }
                learningTechnical.addView(registrationDiagnosis)
                shortPress = CheckBox(this).apply {
                    text = "短押しで送信"
                    isChecked = savedInstanceState?.getBoolean("short_press", true) ?: true
                    setTextColor(ui.colors.onSurface)
                    minHeight = dp(48)
                }
                shortPress.setOnCheckedChangeListener { _, _ ->
                    captured?.let { updateRegistrationDiagnosis(it) }
                    updateLearningFlow()
                }
                learningTechnical.addView(shortPress)
                learningTechnical.addView(text("対応する繰り返し信号だけを短く送ります。元の学習データは保存します。", 13))
                learningReview.addView(learningTechnical)
                panel.addView(learningReview)

                lastReceiveDetail = runCatching { diagnostics.readLatestReceiveAttempt()?.let(::savedReceiveDetail) }.getOrNull()
                receiveDetailsButton = ui.quiet(button("受信の詳しい状況") {
                    AlertDialog.Builder(this).setTitle("受信の詳しい状況")
                        .setMessage(lastReceiveDetail ?: "まだ信号を取得していません。")
                        .setPositiveButton("閉じる", null).show()
                }).apply { tag = "remote-learning-details" }
                panel.addView(receiveDetailsButton)

                learningActions = column().apply {
                    tag = "remote-learning-actions"; setPadding(dp(16), dp(4), dp(16), dp(4))
                    setBackgroundColor(ui.colors.surface); minimumHeight = dp(64)
                }
                learningNext = ui.primary(button("次へ：信号を取得") {
                    if (actionName.text.toString().isBlank()) { actionName.error = "ボタン名を入力してください。" }
                    else {
                        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                            .hideSoftInputFromWindow(actionName.windowToken, 0)
                        actionName.clearFocus()
                        learningStep = if (captured == null) 2 else 3
                        updateLearningFlow()
                        report(if (captured == null) "元のリモコンをRemoへ向けて、登録するボタンを短く押してください。"
                            else "取得した信号と登録名を確認して保存してください。")
                    }
                }).apply { tag = "remote-learning-next" }
                learnButton = ui.primary(button("信号を取得") { learningStep = 2; learnSignal() })
                    .apply { tag = "remote-learning-receive" }
                cancelLearnButton = ui.secondary(button("受信待ちを中止") { cancelSignalReception() })
                    .apply { tag = "remote-learning-cancel" }
                saveButton = ui.primary(button("選択した機器にボタンを登録") { saveAction() })
                    .apply { tag = "remote-learning-save" }
                listOf(learningNext, learnButton, cancelLearnButton, saveButton).forEach {
                    learningActions.addView(it, LinearLayout.LayoutParams(-1, dp(52)))
                }
            }
            card(content, "機器の接続・割り当て") { panel ->
                panel.addView(ui.quiet(button("接続・割り当て設定を開く") {
                    deviceSettings.visibility = if (deviceSettings.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }).apply { tag = "remote-device-settings-toggle" })
                panel.addView(deviceSettings)
            }
            addActionManagementCard(content)
            card(content, "詳細・データ管理") { panel ->
                val details = column().apply { visibility = View.GONE }
                panel.addView(button("詳細・データ管理を表示") {
                    details.visibility = if (details.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                })
                card(details, "送信元の対応周波数") { panel ->
                    panel.addView(text(carrierFrequencyDescription(), 15, true).apply {
                        contentDescription = "選択した送信元の対応周波数"
                        transmitCarrierInfo = this
                    })
                    panel.addView(text("搬送周波数が一致していても、信号の方式や内容が家電に合う必要があります。送信元の条件を確認してください。", 13))
                }
                card(details, "データの持ち出し・取り込み") { panel ->
                    panel.addView(text("別のLAMI端末でも使えるよう、機器とボタンをJSONファイルに保存できます。取り込みでは既存の登録を残します。", 13))
                    exportButton = button("ファイルに書き出す") { exportFile() }
                    importButton = button("ファイルから取り込む") { importFile() }
                    panel.addView(exportButton)
                    panel.addView(importButton)
                }
                panel.addView(details)
            }
        }
        if (isLearningScreen) screen.addView(learningActions, LinearLayout.LayoutParams(-1, -2))
        if (isLearningScreen) screen.addView(status, LinearLayout.LayoutParams(-1, -2))
        else operationLayer.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            setMargins(dp(12), 0, dp(12), dp(8))
        })
        if (!isLearningScreen) operationLayer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // Reserve scrollable clearance once measured, including large fonts. Showing a notice
            // never resizes the viewport or covers the final control when scrolled to the end.
            val clearance = maxOf(status.measuredHeight, inlineVoiceStatus.measuredHeight) + dp(16)
            if (content.paddingBottom != clearance) content.setPadding(dp(16), dp(8), dp(16), clearance)
        }
        try {
            devices = store.load()
            if (!preferences.contains(InfraredRemoteStore.STORAGE_KEY)) {
                val legacy = RemoSignalStore(getSharedPreferences("remo_test", MODE_PRIVATE)).load()
                if (legacy.isNotEmpty()) {
                    val imported = importLegacySignals(emptyList(), legacy)
                    try {
                        store.save(imported, expected = null)
                        devices = imported
                        report("以前の保存信号を「未分類」に取り込みました。機器の名前・種類を変更できます。")
                    } catch (conflict: InfraredRemoteStore.ConflictException) {
                        devices = conflict.currentDevices
                    }
                }
            }
        } catch (error: Exception) {
            storageAvailable = false
            report("保存データを読み込めません。元データは保持しています。" + error.message.orEmpty(), true)
        }
        val requestedId = if (isLearningScreen) null else intent.getStringExtra(EXTRA_OPERATION_DEVICE_ID)
        if (savedInstanceState == null && requestedId != null && devices.none { it.id == requestedId }) {
            Toast.makeText(this, "対象の機器が見つかりません。リモコンの登録を確認してください。", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        selectedId = (savedInstanceState?.getString("device_id") ?: requestedId
            ?: preferences.getString("selected_device_id", null))?.takeIf { id -> devices.any { it.id == id } }
            ?: devices.firstOrNull()?.id
        captured = if (isLearningScreen) savedInstanceState?.getString("signal")?.let { runCatching { RemoSignal.parse(it) }.getOrNull() } else null
        captured?.let { showSignal(it) }
        renderDevices()
        content.requestFocus()
        if (isLearningScreen) host.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun afterTextChanged(s: Editable?) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                captured = null
                learningStep = 1
                signalInfo.text = "接続先を変更しました。信号を取得してください。"
                registrationDiagnosis.text = "接続先を変更したため、新しい信号を取得してください。"
                preferences.edit().putString("host", s.toString().trim()).apply()
                updateEnabled()
            }
        })
        if (isLearningScreen) actionName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { updateLearningFlow() }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        preferences.registerOnSharedPreferenceChangeListener(inlinePreferenceListener)
        inlineConnectionPreferences.registerOnSharedPreferenceChangeListener(inlinePreferenceListener)
    }

    private fun addActionManagementCard(content: LinearLayout) {
        card(content, if (isLearningScreen) "登録したボタンの管理" else "操作ボタン") { panel ->
            selectedActionsInfo = text("", 15, true).apply { contentDescription = "表示中の機器とボタン数" }
            panel.addView(selectedActionsInfo)
            actionList = column()
            panel.addView(actionList)
        }
    }

    private fun updateLearningFlow() {
        if (!isLearningScreen || !::learningActions.isInitialized) return
        val learning = registrationMethod == RegistrationMethod.LEARN
        learningActions.visibility = if (learning) View.VISIBLE else View.GONE
        if (learningStep == 3 && captured == null) learningStep = 1
        learningPrepare.visibility = if (learningStep == 1) View.VISIBLE else View.GONE
        learningReceive.visibility = if (learningStep == 2) View.VISIBLE else View.GONE
        learningReview.visibility = if (learningStep == 3) View.VISIBLE else View.GONE
        learningProgress.text = when (learningStep) {
            1 -> "1 登録内容  ›  2 取得  ›  3 確認・保存"
            2 -> "登録内容 ✓  ›  2 信号を取得  ›  3 確認・保存"
            else -> "登録内容 ✓  ›  取得 ✓  ›  3 確認・保存"
        }
        learningNext.visibility = if (learningStep == 1) View.VISIBLE else View.GONE
        learnButton.visibility = if (learningStep == 2 && !waitingForSignal) View.VISIBLE else View.GONE
        cancelLearnButton.visibility = if (learningStep == 2 && waitingForSignal) View.VISIBLE else View.GONE
        saveButton.visibility = if (learningStep == 3) View.VISIBLE else View.GONE
        learningNext.text = if (captured == null) "次へ：信号を取得" else "取得内容を確認"
        learningNext.contentDescription = learningNext.text
        learningNext.isEnabled = !busy && storageAvailable && selectedDevice() != null && actionName.text.toString().isNotBlank()
        learningEdit.isEnabled = !busy
        learningRetake.isEnabled = !busy
        receiveDetailsButton.visibility = if (learningStep != 1 || lastReceiveDetail != null) View.VISIBLE else View.GONE
        val signal = captured
        learningReviewSummary.text = if (signal == null) "信号を取得すると、ここで確認できます。" else {
            val candidate = IrRemoteAction("review", "学習した信号", signal,
                if (shortPress.isChecked) IrPlaybackMode.SHORT_PRESS else IrPlaybackMode.ORIGINAL)
            val captureProblem = selectedDevice()?.let { learnedToshibaCaptureProblem(it, candidate) }
            val longOn = signal.data.withIndex().any { it.index % 2 == 0 && it.value >= 20_000 }
            val mixed = inspectPanasonicLightingCapture(signal)?.hasMixedCommands == true
            val playback = runCatching { prepareSelectedTransmission(candidate) }
            val warning = captureProblem ?: when {
                longOn -> "長い赤外線ON区間があります。元のボタンを短く押して、取り直すことをおすすめします。"
                mixed -> "異なる操作コードを含みます。目的のボタンか確認し、必要なら取り直してください。"
                playback.isFailure -> "選択した送信元では設定の確認が必要です。詳細を確認してください。"
                else -> null
            }
            learningReviewSummary.setTextColor(if (warning == null) ui.colors.onSurface else ui.colors.error)
            "「${actionName.text.toString().trim()}」の信号を取得しました。\n" +
                (warning?.let { "要確認：$it" }
                    ?: "${transmitSourceLabel()}送信の入力条件を満たします。元のリモコンで押したボタンを確認して保存してください。")
        }
        if (selectedDevice() == null) {
            deviceManagement?.visibility = View.VISIBLE
            newDeviceForm?.visibility = View.VISIBLE
        }
    }

    private fun renderRegistrationMethods() {
        if (!isLearningScreen) return
        val methods = when (selectedDevice()?.category) {
            "照明" -> listOf(RegistrationMethod.COMPATIBLE, RegistrationMethod.LEARN)
            // A television category alone does not identify its manufacturer.
            "テレビ" -> listOf(RegistrationMethod.LEARN, RegistrationMethod.COMPATIBLE)
            "エアコン" -> listOf(RegistrationMethod.LEARN, RegistrationMethod.COMPATIBLE)
            else -> listOf(RegistrationMethod.LEARN)
        }
        if (methodDeviceId != selectedId) {
            registrationMethod = if (methodDeviceId == null) restoredMethod?.takeIf { it in methods } ?: methods.first()
                else methods.first()
            restoredMethod = null
            methodDeviceId = selectedId
        }
        if (registrationMethod !in methods) registrationMethod = methods.first()
        renderingMethod = true
        registrationMethodChoice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item,
            methods.map(::RegistrationMethodItem)).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        registrationMethodChoice.setSelection(methods.indexOf(registrationMethod))
        renderingMethod = false
    }

    private fun selectedDevice() = devices.firstOrNull { it.id == selectedId }

    private fun rememberSelection() {
        preferences.edit().apply {
            val id = selectedId
            if (id == null) remove("selected_device_id") else putString("selected_device_id", id)
        }.apply()
    }

    private fun addDevice() {
        val name = deviceName.text.toString().trim()
        if (name.isEmpty()) { deviceName.error = "機器名を入力してください。"; return }
        val device = IrRemoteDevice(UUID.randomUUID().toString(), name, category.selectedItem.toString())
        if (persist(devices + device)) {
            selectedId = device.id
            deviceName.text.clear()
            newDeviceForm?.visibility = View.GONE
            captured = null
            signalInfo.text = "登録する信号をRemoから取得してください。"
            registrationDiagnosis.text = "取得した信号の保存・送信可否をここに表示します。"
            renderDevices()
            report("「" + name + "」を登録しました。次にボタンを登録してください。")
        }
    }

    private fun renameDevice() {
        val device = selectedDevice() ?: return
        val name = edit("機器名", "変更する機器名").apply { setText(device.name) }
        val kind = Spinner(this).apply {
            adapter = adapter(CATEGORIES)
            setSelection(CATEGORIES.indexOf(device.category).coerceAtLeast(0))
        }
        val models = listOf(null to "型番指定なし（ボタン一覧）") +
            RemoteModel.values().map { it.id to "${it.manufacturer} ${it.modelName}" } +
            listOfNotNull(device.remoteModelId?.takeIf { remoteModel(it) == null }?.let {
                it to "未対応の型番（${it.take(60)}）"
            })
        val model = Spinner(this).apply {
            adapter = adapter(models.map { it.second })
            contentDescription = "リモコンの型番"
            setSelection(models.indexOfFirst { it.first == device.remoteModelId }.coerceAtLeast(0))
        }
        val body = column().apply {
            setPadding(dp(20), 0, dp(20), 0); addView(name); addView(kind)
            addView(text("リモコンの型番と配置", 14, true)); addView(model)
            addView(text("型番を変えても登録した信号は変わりません。未登録のボタンは操作画面で無効になります。", 13))
        }
        val dialog = AlertDialog.Builder(this).setTitle("機器の名前・種類")
            .setView(body).setNegativeButton("キャンセル", null).setPositiveButton("保存", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val updatedName = name.text.toString().trim()
                if (updatedName.isEmpty()) { name.error = "機器名を入力してください。" }
                else if (remoteModel(models[model.selectedItemPosition].first)?.category?.let { it != kind.selectedItem.toString() } == true) {
                    report("機器の種類とリモコンの型番を合わせてください。", true)
                } else if (persist(devices.map { if (it.id == device.id) it.copy(name = updatedName,
                        category = kind.selectedItem.toString(), remoteModelId = models[model.selectedItemPosition].first) else it })) {
                    renderDevices()
                    report("機器の名前・種類を変更しました。")
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun deleteDevice() {
        val device = selectedDevice() ?: return
        AlertDialog.Builder(this).setTitle("「" + device.name + "」を削除")
            .setMessage("この機器と登録したボタンを削除します。")
            .setNegativeButton("キャンセル", null).setPositiveButton("削除") { _, _ ->
                if (persist(devices.filterNot { it.id == device.id })) {
                    runCatching { tvConnections.remove(device.id) }.onFailure { report(it.message.orEmpty(), true) }
                    runCatching { AtvConnectionStore(this).remove(device.id) }.onFailure { report(it.message.orEmpty(), true) }
                    preferences.edit().remove("tv_text_host_hint_" + device.id).apply()
                    selectedId = devices.firstOrNull()?.id
                    captured = null
                    signalInfo.text = "登録する信号をRemoから取得してください。"
                    renderDevices()
                    report("機器を削除しました。")
                }
            }.show()
    }

    private fun addCompatibleButtons() {
        val device = selectedDevice() ?: return
        if (busy || !storageAvailable || device.category != "照明") return
        val carriers = listOf(38, 36).filter { khz ->
            emitterAvailable && phoneCapabilities.carrierRangesHz.any { khz * 1_000 in it }
        }
        if (carriers.isEmpty()) {
            report("選択した送信元では、互換信号の36／38 kHzを利用できません。", true)
            return
        }
        val previous = preferredPanasonicLightingSettings(device.actions)
        val choices = listOf<PanasonicLightingOperation?>(null) + PanasonicLightingOperation.values().toList()
        val operation = Spinner(this).apply {
            adapter = adapter(choices.map { it?.label ?: "日常操作をまとめて登録（7種類）" })
            contentDescription = "登録する照明の操作"
        }
        val channel = Spinner(this).apply {
            adapter = adapter(listOf("CH1", "CH2", "CH3"))
            contentDescription = "互換信号のチャンネル"
            setSelection((previous?.channel ?: 1) - 1)
        }
        val carrier = Spinner(this).apply {
            adapter = adapter(carriers.map { "$it kHz" })
            contentDescription = "互換信号の送信周波数"
            setSelection(carriers.indexOf(previous?.frequencyKhz).coerceAtLeast(0))
        }
        val configurationNotice = text("チャンネル確定は、照明本体の受信チャンネルを変更する設定用の操作です。通常7操作のまとめ登録には含めません。", 14, true).apply { visibility = View.GONE }
        operation.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                configurationNotice.visibility = if (choices[position]?.isConfiguration == true) View.VISIBLE else View.GONE
            }
        }
        val body = column().apply {
            setPadding(dp(20), 0, dp(20), dp(12))
            addView(text("登録先：「" + device.name + "」", 16, true))
            addView(text("公開実測に基づく互換信号を登録します。対応状況は機器によって異なるため、操作ごとに反応を確認してください。登録だけでは赤外線を送りません。", 14))
            addView(operation)
            addView(configurationNotice)
            addView(text("元のリモコンと同じチャンネルを選んでください。選択だけでは照明本体の設定を変えません。", 13))
            addView(channel)
            previous?.let { addView(text("登録済みの互換ボタンからCH" + it.channel + "・" + it.frequencyKhz + " kHzを引き継いでいます。", 13)) }
            addView(carrier)
            addView(text("明るい・暗いは短押しで1回操作します。スマホを送信元にした場合のみ長押しで連続操作でき、離すと停止します。おやすみ30分は同じボタンで設定／解除が切り替わります。", 13))
        }
        val dialog = AlertDialog.Builder(this).setTitle("Panasonic照明のボタンを登録")
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("キャンセル", null).setPositiveButton("登録", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val latest = try { store.load() } catch (error: Exception) { report(error.message.orEmpty(), true); return@setOnClickListener }
                val current = latest.firstOrNull { it.id == device.id && it.category == "照明" }
                if (selectedId != device.id || current == null) {
                    report("登録先の機器が変更されました。機器を選び直してください。", true)
                    return@setOnClickListener
                }
                val requested = choices[operation.selectedItemPosition]?.let(::listOf) ?: PANASONIC_LIGHTING_DAILY_OPERATIONS
                val result = try { appendPanasonicLightingActions(current.actions, requested,
                    channel.selectedItemPosition + 1, carriers[carrier.selectedItemPosition]) }
                    catch (error: Exception) { report(error.message.orEmpty(), true); return@setOnClickListener }
                devices = latest
                    val updated = latest.map { if (it.id == device.id) it.copy(actions = result.actions,
                        remoteModelId = RemoteModel.PANASONIC_HK9488.id) else it }
                    if (updated == latest || persist(updated)) {
                    renderActions()
                    report("互換ボタンを" + result.addedCount + "件追加しました。登録済みの" + result.skippedCount + "件は保持しています。")
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun addSonyTvButtons() {
        val device = selectedDevice() ?: return
        if (busy || !storageAvailable || device.category != "テレビ") return
        val choices = listOf<SonyTvOperation?>(null) + SONY_TV_OPERATIONS
        val operation = Spinner(this).apply {
            adapter = adapter(choices.map { it?.displayName ?: "赤外線ボタンをまとめて登録（56種類）" })
            contentDescription = "登録するSONYテレビの操作"
        }
        val body = column().apply {
            setPadding(dp(20), 0, dp(20), dp(12))
            addView(text("登録先：「" + device.name + "」", 16, true))
            addView(text("SONY RMF-TX400J系の互換ボタンを登録します。元のボタンは残し、信号から同じ操作と確認できるものは再利用します。登録だけでは赤外線を送りません。", 14))
            addView(operation)
            addView(text("音声検索はBluetoothのため登録できません。テレビや接続機器、利用中のアプリによって使える操作は異なります。", 13))
            addView(text("送信周波数は40 kHzです。音量・チャンネル・方向キーは短押しで1回操作します。スマホを送信元にした場合のみ長押しで連続操作でき、離すと停止します。", 13))
            if (!emitterAvailable || phoneCapabilities.carrierRangesHz.none { 40_000 in it }) {
                addView(text("選択した送信元では40 kHzの送信を利用できません。送信元の設定を確認してください。登録したデータは保持されます。", 13, true))
            }
        }
        val dialog = AlertDialog.Builder(this).setTitle("SONYテレビのボタンを登録")
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("キャンセル", null).setPositiveButton("登録", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val latest = try { store.load() } catch (error: Exception) {
                    report(error.message.orEmpty(), true); return@setOnClickListener
                }
                val current = latest.firstOrNull { it.id == device.id && it.category == "テレビ" }
                if (selectedId != device.id || current == null) {
                    report("登録先の機器が変更されました。機器を選び直してください。", true)
                    return@setOnClickListener
                }
                val requested = choices[operation.selectedItemPosition]?.let(::listOf) ?: SONY_TV_OPERATIONS
                val result = try { appendSonyTvActions(current.actions, requested) } catch (error: Exception) {
                    report(error.message.orEmpty(), true); return@setOnClickListener
                }
                devices = latest
                val updated = latest.map { if (it.id == device.id) it.copy(actions = result.actions,
                    remoteModelId = RemoteModel.SONY_RMF_TX400J.id) else it }
                if (updated == latest || persist(updated)) {
                    renderActions()
                    report("SONYテレビの互換ボタンを" + result.addedCount + "件追加しました。登録済みの" + result.skippedCount + "件は保持しています。")
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun learnSignal() {
        if (busy) return
        var lastResponse: io.github.ninbyo02.remotest.RemoHttpResponse? = null
        var lastRecoverableError: io.github.ninbyo02.remotest.RemoException? = null
        val client = try {
            val address = host.text.toString().trim()
            RemoLocalClient(address) { response ->
                lastRecoverableError = null
                lastResponse = response
                diagnostics.recordResponse(response)
            }.also {
                preferences.edit().putString("host", address).apply()
            }
        } catch (error: Exception) { report(error.message.orEmpty(), true); return }
        captured = null
        val cancellation = AtomicBoolean(false)
        learningCancellation = cancellation
        activeReceiveEndpoint = client.endpoint
        runCatching { diagnostics.recordReceiveAttempt(client.endpoint) }
        waitingForSignal = true
        signalInfo.text = "受信待ち：残り約20秒"
        registrationDiagnosis.text = "元の赤外線リモコンから取得する信号を確認しています。"
        lastReceiveDetail = "接続先：" + client.endpoint + "\n\n約20秒間、受信データを確認します。元のリモコンをRemoに向けて短く押してください。"
        runRequest("受信待ちです。元のリモコンをRemoに向けて短く押してください。", {
            RemoSignalReceiver.awaitSignal(
                receive = { client.receive() },
                isCancelled = { cancellation.get() },
                onWaiting = { elapsed ->
                    val recovery = lastRecoverableError
                    runOnUiThread {
                        if (learningCancellation === cancellation && waitingForSignal && !isDestroyed && !isFinishing) {
                            val seconds = ((20_000 - elapsed).coerceAtLeast(0) + 999) / 1000
                            val stage = when (recovery?.kind) {
                                io.github.ninbyo02.remotest.RemoErrorKind.TIMEOUT,
                                io.github.ninbyo02.remotest.RemoErrorKind.CONNECTION -> "通信を再確認中"
                                io.github.ninbyo02.remotest.RemoErrorKind.INVALID_RESPONSE -> "Remoに接続済み・信号を再確認中"
                                else -> "受信待ち"
                            }
                            signalInfo.text = "$stage：残り約${seconds}秒"
                        }
                    }
                },
                retryTransientFailures = true,
                onRecoverableError = { error -> lastRecoverableError = error },
            )
        }, onFailure = { error ->
            activeReceiveEndpoint = null
            runCatching { diagnostics.recordReceiveFailure(client.endpoint, error, lastResponse) }
            signalInfo.text = "受信データを取得できませんでした。"
            val message = error.message ?: "受信データを取得できませんでした。"
            registrationDiagnosis.text = message + "\n保存済みの信号は変更していません。"
            lastReceiveDetail = receiveDetail(client.endpoint, lastResponse,
                message + "\n\n" + error.message.orEmpty())
            report(message, true)
        }) { signal ->
            activeReceiveEndpoint = null
            runCatching { diagnostics.recordReceiveResult(client.endpoint, signal, lastResponse) }
            if (signal == null) {
                signalInfo.text = "約20秒待ちましたが、信号を確認できませんでした。"
                registrationDiagnosis.text = "保存する新しい信号はありません。元のリモコンを確認してください。"
                lastReceiveDetail = receiveDetail(client.endpoint, lastResponse,
                    "約20秒間、受信データを確認できませんでした。\n\n" +
                        "・元の赤外線リモコンをRemoに向けて短く押してください。\n" +
                        "・リモコンの電池、Remoとの距離や向き、同じWi-FiとIPアドレスを確認してください。\n" +
                        "・無線式やBluetooth式のリモコンは学習できません。\n\n" +
                        "HTTP 404だけで、未受信や非対応機種だと断定することはできません。")
                report("信号を確認できませんでした。学習欄の「受信の詳しい状況」を確認し、もう一度お試しください。")
            } else {
                showSignal(signal)
                lastReceiveDetail = receiveDetail(client.endpoint, lastResponse,
                    "信号を取得しました。Remoが最後に受信した信号です。新しいボタンを押す前の信号が残る場合もあるため、目的の操作か確認して登録してください。")
                report("信号を取得しました。ボタン名を入力して登録してください。")
            }
        }
    }

    private fun addToshibaAcButtons() {
        val device = selectedDevice() ?: return
        if (busy || !isLearningScreen || !storageAvailable || device.category != "エアコン") return
        AlertDialog.Builder(this).setTitle("東芝エアコンの互換リモコンを登録")
            .setMessage("登録先：「${device.name}」\nRG10J5(B3H)/BGJの配置と、停止・冷房26℃・暖房22℃・除湿26℃・自動26℃・送風の6操作を登録します。元の信号は残します。\n\n公開実測に基づく試験用の信号です。登録だけでは送信しません。")
            .setNegativeButton("キャンセル", null).setPositiveButton("登録") { _, _ ->
                val latest = try { store.load() } catch (error: Exception) { report(error.message.orEmpty(), true); return@setPositiveButton }
                val current = latest.singleOrNull { it.id == device.id && it.category == "エアコン" }
                if (selectedId != device.id || current == null) {
                    report("登録先が変わりました。機器を選び直してください。", true); return@setPositiveButton
                }
                val added = try { appendToshibaAcActions(current.actions) } catch (error: Exception) {
                    report(error.message.orEmpty(), true); return@setPositiveButton
                }
                devices = latest
                val updated = latest.map { if (it.id == device.id) it.copy(actions = added.actions,
                    remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id) else it }
                if (updated == latest || persist(updated)) {
                    renderActions()
                    report("東芝エアコンの配置を登録しました。${added.addedCount}操作を追加し、既存の${added.skippedCount}操作を再利用しました。")
                }
            }.show()
    }

    private fun refreshTransmitRoute(): Boolean {
        val previous = transmitSnapshot
        val previousCapabilities = if (::phoneCapabilities.isInitialized) phoneCapabilities else null
        val snapshot = runCatching { transmitRouter.snapshot() }
        transmitSnapshot = snapshot.getOrNull()
        phoneCapabilities = snapshot.fold({ transmitRouter.capabilities(it) }, {
            PhoneIrCapabilities(false, emptyList(), it.message ?: "赤外線の送信元を読み取れません。設定を確認してください。")
        })
        emitterAvailable = phoneCapabilities.hasEmitter && phoneCapabilities.problem == null && phoneCapabilities.carrierRangesHz.isNotEmpty()
        if (::transmitSourceInfo.isInitialized) transmitSourceInfo.text = "赤外線の送信元：" + transmitSourceLabel()
        transmitGuidance?.text = when (transmitSnapshot?.source) {
            InfraredTransmitSource.NATURE_REMO -> "Nature Remoから送信します。長押しの連続操作は利用できません。"
            InfraredTransmitSource.PHONE -> "スマホの赤外線送信部を家電へ向けてください。"
            null -> "赤外線の送信元を設定で確認してください。"
        }
        if (::transmitProblem.isInitialized) {
            transmitProblem.text = if (emitterAvailable) "" else phoneCapabilities.problem
                ?: "選択した送信元では送信できません。学習・登録は利用できます。"
            transmitProblem.visibility = if (emitterAvailable) View.GONE else View.VISIBLE
        }
        transmitCarrierInfo?.text = carrierFrequencyDescription()
        val changed = previous != transmitSnapshot || previousCapabilities != phoneCapabilities
        if (changed) sourceRefreshPending = true
        return changed
    }

    private fun transmitSourceLabel(): String = when (transmitSnapshot?.source) {
        InfraredTransmitSource.PHONE -> "スマホ"
        InfraredTransmitSource.NATURE_REMO -> "Nature Remo"
        null -> "設定を確認してください"
    }

    private fun chooseTransmitSource() {
        if (busy || lamiVoiceRequest != null || !operationResumed) return
        val settings = InfraredTransmitSettingsStore(this)
        val current = try { settings.load() } catch (error: IOException) {
            report(error.message.orEmpty(), true)
            return
        }
        val phone = PhoneInfraredSender(this).capabilities()
        val choices = InfraredTransmitSource.entries.filter { option ->
            option == current.source || when (option) {
                InfraredTransmitSource.PHONE -> phone.hasEmitter && phone.carrierRangesHz.isNotEmpty()
                InfraredTransmitSource.NATURE_REMO -> current.remoHost.isNotBlank()
            }
        }
        if (choices.size < 2) {
            report("別の送信元を利用できません。スマホの赤外線機能またはRemoの接続先を確認してください。", true)
            return
        }
        val labels = choices.map {
            if (it == InfraredTransmitSource.PHONE) "スマホの赤外線" else "Nature Remo"
        }.toTypedArray()
        var selection = choices.indexOf(current.source)
        AlertDialog.Builder(this)
            .setTitle("送信元の変更（アプリ共通）")
            .setSingleChoiceItems(labels, selection) { _, index -> selection = index }
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("変更する") { _, _ ->
                val chosen = choices[selection]
                if (chosen != current.source) runRequest("送信元を変更中…", {
                    synchronized(transmitLock) {
                        settings.save(current.copy(source = chosen), expected = current)
                    }
                }) {
                    refreshTransmitRoute()
                    report("送信元を${labels[selection]}に変更しました。")
                }
            }.show()
    }

    private fun prepareSelectedTransmission(action: IrRemoteAction, snapshot: InfraredTransmitSnapshot? = transmitSnapshot): RemoSignal =
        transmitRouter.prepare(action, snapshot ?: throw IOException("赤外線の送信元を確認してください。"))

    private fun operationSnapshot(): InfraredTransmitSnapshot? {
        val displayed = transmitSnapshot
        val latest = runCatching { transmitRouter.snapshot() }.getOrNull()
        if (displayed == null || latest != displayed) {
            refreshTransmitRoute()
            applyTransmitRefresh()
            report("赤外線の送信元が変わったか、設定を確認できないため送信していません。表示を確認してもう一度操作してください。", true)
            return null
        }
        return displayed
    }

    private fun applyTransmitRefresh() {
        if (!sourceRefreshPending || busy || !::actionList.isInitialized) return
        sourceRefreshPending = false
        renderActions()
        if (isLearningScreen) captured?.let(::updateRegistrationDiagnosis)
    }

    /** The private native-test seam replaces transport only; source validation still always runs. */
    private fun transmitUsingSnapshot(signal: RemoSignal, snapshot: InfraredTransmitSnapshot) {
        if (transmitRouter.snapshot() != snapshot) throw IOException("送信元の設定が変更されたため、送信していません。")
        routedTransmission.set(snapshot)
        try { transmitSignal(signal) } finally { routedTransmission.remove() }
    }

    /** Shares the same validation, state transitions and at-most-once execution as LAMI tools. */
    private fun operationApi(expected: IrRemoteDevice): RemoteControlApi = RemoteControlApi(RemoteControlPorts(
        loadDevices = store::load,
        capabilities = { phoneCapabilities },
        transmit = { _ -> throw IOException("送信元を指定して送信してください。") },
        loadAcState = toshibaAcStates::get,
        saveAcState = toshibaAcStates::save,
        loadAcAuxState = toshibaAcAuxStates::get,
        saveAcAuxState = toshibaAcAuxStates::save,
        isRequestValid = {
            operationResumed && inlineVoiceFocused && !isFinishing && !isDestroyed &&
                !isLearningScreen && storageAvailable && selectedId == expected.id &&
                preferences.getString("selected_device_id", null) == expected.id &&
                runCatching { store.load().singleOrNull { it.id == expected.id } == expected }.getOrDefault(false)
        },
        transmitSnapshot = transmitRouter::snapshot,
        transmitRouted = { snapshot, signal -> transmitUsingSnapshot(signal, snapshot) },
        cloudAc = cloudAcProvider,
        prepareRemo = transmitRouter::prepareRemo,
    ))

    private fun reportControlResult(device: IrRemoteDevice, result: RemoteControlResult, permissionNotice: String? = null) {
        refreshToshibaAcState(device)
        val details = listOfNotNull(result.message, result.stateWarning, result.historyWarning, permissionNotice)
        report(details.distinct().filter { it.isNotBlank() }.joinToString("\n"),
            !result.ok || result.historyWarning != null)
    }

    private fun requestToshibaAc(
        device: IrRemoteDevice,
        requested: ToshibaAcState,
        transmit: Boolean,
        natureCloudLinked: Boolean,
    ) {
        if (!canRequestToshibaAc(device)) return
        val state = try { normalizeToshibaAcState(requested) } catch (error: Exception) {
            report(error.message ?: "エアコンの設定を確認してください。", true); return
        }
        val snapshot = operationSnapshot() ?: return
        val api = operationApi(device)
        if (!verifyToshibaAcRoute(api, device, snapshot, natureCloudLinked)) return
        if (!transmit) {
            val owner = Any()
            if (!controlCoordinator.tryBeginExclusiveSession(owner)) {
                report("別のリモコン操作が進行中です。操作が終わってからお試しください。", true); return
            }
            try {
                val saved = toshibaAcStates.get(device.id).copy(desired = state)
                toshibaAcStates.save(device.id, saved)
                showToshibaAcState(device.id, saved)
                report("送る設定を保存しました。運転ボタンを押すと送信します。")
            } catch (error: Exception) { report(error.message.orEmpty(), true) }
            finally { controlCoordinator.endExclusiveSession(owner) }
            return
        }
        val revision = operationRevision(api, device, snapshot) ?: return
        runRemoteOperation(device, snapshot, revision, "「${device.name}」へ設定を送信中…") { requestId ->
            api.setAcState(device.id, state, requestId, expectedRevision = revision)
        }
    }

    private fun verifyToshibaAcRoute(
        api: RemoteControlApi,
        device: IrRemoteDevice,
        snapshot: InfraredTransmitSnapshot,
        displayedCloudLink: Boolean,
    ): Boolean {
        val linked = try { api.isNatureCloudLinked(device, snapshot) } catch (_: Exception) {
            report("Nature Homeの連携設定を読み取れませんでした。家電リモコンの設定を確認してください。", true)
            return false
        }
        if (linked == displayedCloudLink) return true
        renderActions()
        report("Nature Homeの連携設定が変わりました。表示を確認して、もう一度操作してください。", true)
        return false
    }

    private fun requestToshibaAcFixedButton(device: IrRemoteDevice, button: NatureCloudAcFixedButton) {
        if (!canRequestToshibaAc(device)) return
        val snapshot = operationSnapshot() ?: return
        val api = operationApi(device)
        if (!verifyToshibaAcRoute(api, device, snapshot, displayedCloudLink = true)) return
        val revision = operationRevision(api, device, snapshot) ?: return
        runRemoteOperation(device, snapshot, revision, "「${device.name}」へ${button.label}を送信中…") { requestId ->
            api.sendAcFixedButton(device.id, button, requestId, expectedRevision = revision)
        }
    }

    private fun currentToshibaAcTarget(expected: IrRemoteDevice): Boolean = runCatching {
        selectedId == expected.id && preferences.getString("selected_device_id", null) == expected.id &&
            expected.category == "エアコン" && expected.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id &&
            store.load().singleOrNull { it.id == expected.id } == expected
    }.getOrDefault(false)

    private fun canRequestToshibaAc(device: IrRemoteDevice): Boolean =
        !isLearningScreen && !busy && lamiVoiceRequest == null && !hasInlineVoiceWork() && storageAvailable && toshibaAcStateReadable &&
            operationResumed && hasWindowFocus() && !isFinishing && !isDestroyed && currentToshibaAcTarget(device)

    private fun canRequestToshibaAux(device: IrRemoteDevice): Boolean =
        canRequestToshibaAc(device) && toshibaAcAuxReadable && toshibaAcLocalIrAvailable()

    private fun toshibaAcLocalIrAvailable(): Boolean = emitterAvailable && phoneCapabilities.carrierRangesHz.any { 38_000 in it }

    private fun toshibaAcNatureCloudLinked(device: IrRemoteDevice): Boolean = runCatching {
        transmitSnapshot?.let { operationApi(device).isNatureCloudLinked(device, it) } == true
    }.getOrDefault(false)

    private fun showToshibaAcState(deviceId: String, state: ToshibaAcSavedState) {
        if (toshibaAcDeviceId != deviceId) return
        shownToshibaAcState = state
        toshibaAcView?.showState(state.desired, state.lastSent)
    }

    private fun showToshibaAcAux(deviceId: String, state: ToshibaAcAuxSavedState) {
        if (toshibaAcDeviceId != deviceId) return
        shownToshibaAcAux = state
        toshibaAcView?.showAuxiliary(state)
    }

    private fun refreshToshibaAcState(device: IrRemoteDevice) {
        if (toshibaAcDeviceId != device.id) return
        val base = runCatching { toshibaAcStates.get(device.id) }
        val auxiliary = runCatching { toshibaAcAuxStates.get(device.id) }
        toshibaAcStateReadable = base.isSuccess
        toshibaAcAuxReadable = auxiliary.isSuccess
        shownToshibaAcState = base.getOrNull()
        shownToshibaAcAux = auxiliary.getOrNull()
        val state = base.getOrDefault(ToshibaAcSavedState(ToshibaAcState()))
        toshibaAcView?.showState(state.desired, state.lastSent)
        toshibaAcView?.showAuxiliary(auxiliary.getOrDefault(ToshibaAcAuxSavedState()), auxiliary.exceptionOrNull()?.message)
    }

    private fun currentToshibaAuxSettings(device: IrRemoteDevice): Pair<ToshibaAcSavedState, ToshibaAcAuxSavedState> {
        val base = toshibaAcStates.get(device.id)
        val auxiliary = toshibaAcAuxStates.get(device.id)
        if (base != shownToshibaAcState || auxiliary != shownToshibaAcAux) {
            refreshToshibaAcState(device)
            updateEnabled()
            throw IOException("設定が別の画面で変更されました。最新の表示を確認して、もう一度操作してください。")
        }
        return base to auxiliary
    }

    private fun saveToshibaAuxSelection(
        device: IrRemoteDevice,
        update: (ToshibaAcAuxSavedState) -> ToshibaAcAuxSavedState,
    ): Pair<ToshibaAcSavedState, ToshibaAcAuxSavedState> {
        val (base, updated) = withManualControl {
            val (base, auxiliary) = currentToshibaAuxSettings(device)
            val updated = update(auxiliary)
            toshibaAcAuxStates.save(device.id, updated)
            base to updated
        }
        showToshibaAcAux(device.id, updated)
        return base to updated
    }

    private fun editToshibaAcTimers(device: IrRemoteDevice, selection: ToshibaAcTimerSelection) {
        if (!canRequestToshibaAux(device)) return
        try {
            saveToshibaAuxSelection(device) { it.copy(timerSelection = selection) }
            report("予約する時間を選択しました。「選んだ予約を送信」で本体へ送ります。")
        } catch (error: Exception) { report(error.message.orEmpty(), true) }
    }

    private fun requestToshibaDirection(device: IrRemoteDevice, direction: ToshibaAcDirection) {
        if (!canRequestToshibaAux(device)) return
        val snapshot = operationSnapshot() ?: return
        if (!verifyToshibaAcRoute(operationApi(device), device, snapshot, displayedCloudLink = false)) return
        try {
            val signal = toshibaAcDirectionSignal(direction)
            val (base, updated) = saveToshibaAuxSelection(device) { it.copy(direction = direction) }
            sendToshibaAux(device, base, updated, signal, "風向：${direction.label}", cancelTimers = false)
        } catch (error: Exception) { report(error.message.orEmpty(), true) }
    }

    private fun requestToshibaTimers(device: IrRemoteDevice, cancel: Boolean) {
        if (!canRequestToshibaAux(device)) return
        try {
            val (base, auxiliary) = currentToshibaAuxSettings(device)
            val selection = if (cancel) ToshibaAcTimerSelection() else auxiliary.timerSelection
            require(cancel || selection.onMinutes != null || selection.offMinutes != null) { "予約する時間を選んでください。" }
            val signal = toshibaAcTimerSignal(base.desired, selection)
            fun hours(minutes: Int?): String = minutes?.let { acLearningTimerLabel(it) + "後" } ?: "なし"
            val operation = if (cancel) "予約取消" else "入 ${hours(selection.onMinutes)}・切 ${hours(selection.offMinutes)}"
            val state = normalizeToshibaAcState(base.desired)
            val label = "$operation / ${state.mode.label}・${state.temperatureC}℃・風量${state.fan.label}"
            sendToshibaAux(device, base, auxiliary, signal, label, cancelTimers = cancel)
        } catch (error: Exception) { report(error.message.orEmpty(), true) }
    }

    /** One explicit IR request. Auxiliary settings never imply the appliance's actual state. */
    private fun sendToshibaAux(
        device: IrRemoteDevice,
        base: ToshibaAcSavedState,
        auxiliary: ToshibaAcAuxSavedState,
        original: RemoSignal,
        label: String,
        cancelTimers: Boolean,
    ) {
        val snapshot = operationSnapshot() ?: return
        val signal = try { prepareSelectedTransmission(IrRemoteAction("preview-aux", label, original,
            IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.TOSHIBA_AC_COMPATIBLE), snapshot) }
            catch (error: Exception) { report(error.message.orEmpty(), true); return }
        runRequest("「${device.name}」へ$label を送信中…", {
            withManualTransmission {
                if (!operationResumed || !inlineVoiceFocused || !currentToshibaAcTarget(device) ||
                    toshibaAcStates.get(device.id) != base || toshibaAcAuxStates.get(device.id) != auxiliary)
                    throw IOException("対象・設定・画面が変わったため、補助操作を送信しませんでした。")
                transmitUsingSnapshot(signal, snapshot)
                // Commit the history before the API can send the next operation.
                runCatching { saveToshibaAuxHistory(device, base, auxiliary, label, cancelTimers) }.isSuccess
            }
        }) { historySaved ->
            if (currentToshibaAcTarget(device)) refreshToshibaAcState(device)
            report(if (historySaved) "補助操作の送信処理が完了しました。本体の反応・予約表示を確認してください。"
                else "送信処理は完了しましたが、履歴を保存できませんでした。", !historySaved)
        }
    }

    private fun saveToshibaAuxHistory(
        device: IrRemoteDevice,
        base: ToshibaAcSavedState,
        auxiliary: ToshibaAcAuxSavedState,
        label: String,
        cancelTimers: Boolean,
    ) {
        // Share the device store's monitor so removal cannot race the target check and save.
        synchronized(preferences) {
            if (!currentToshibaAcTarget(device)) return
            val latest = toshibaAcAuxStates.get(device.id)
            val timerSelection = if (cancelTimers && latest.timerSelection == auxiliary.timerSelection)
                ToshibaAcTimerSelection() else latest.timerSelection
            toshibaAcAuxStates.save(device.id, latest.copy(timerSelection = timerSelection, lastSentLabel = label))
            if (cancelTimers) {
                val current = toshibaAcStates.get(device.id)
                toshibaAcStates.save(device.id, current.copy(lastSent = base.desired))
            }
        }
    }

    private data class SwingChoiceItem(val actionId: String?, val label: String) {
        override fun toString() = label
    }

    private fun swingPlaybackProblem(action: IrRemoteAction): String? {
        val problems = mutableListOf<String>()
        toshibaAcSwingCaptureProblem(action)?.let { problems.add(it) }
        runCatching { prepareSelectedTransmission(action) }.exceptionOrNull()?.let {
            problems.add(it.message.orEmpty())
        }
        return problems.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun learnedToshibaCaptureProblem(device: IrRemoteDevice, action: IrRemoteAction): String? =
        if (device.category == "エアコン" && device.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id &&
            action.signalSource == IrSignalSource.LEARNED) toshibaAcSwingCaptureProblem(action) else null

    private fun assignToshibaSwing(actionId: String?) {
        val selected = selectedDevice() ?: return
        if (busy || !isLearningScreen || !storageAvailable) return
        val latest = try { store.load() } catch (error: Exception) { report(error.message.orEmpty(), true); return }
        val current = latest.singleOrNull { it.id == selected.id }
        if (current == null || preferences.getString("selected_device_id", null) != selected.id) {
            report("選択した機器が変わりました。選び直してください。", true); return
        }
        val updated = try { bindToshibaAcSwing(current, actionId) } catch (error: Exception) {
            report(error.message.orEmpty(), true); return
        }
        devices = latest
        if (updated == current || persist(latest.map { if (it.id == current.id) updated else it })) {
            renderActions()
            val problem = boundToshibaAcSwingAction(updated)?.let(::swingPlaybackProblem)
            report(if (actionId == null) "スイングの割り当てを解除しました。学習信号は残しています。"
                else if (problem == null) "スイングに学習信号を割り当てました。登録だけでは送信しません。"
                else "割り当てを保存しましたが、この信号は送信できません。$problem", problem != null)
        }
    }

    private fun renderSwingAssignment() {
        if (!isLearningScreen || !::toshibaSwingChoice.isInitialized) return
        val device = selectedDevice()
        val choices = listOf(SwingChoiceItem(null, "割り当てなし")) +
            device?.actions.orEmpty().filter { it.signalSource == IrSignalSource.LEARNED }
                .map { SwingChoiceItem(it.id, it.name) }
        toshibaSwingChoice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, choices).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        toshibaSwingChoice.setSelection(choices.indexOfFirst { it.actionId == device?.acSwingActionId }.coerceAtLeast(0))
        val bound = device?.let(::boundToshibaAcSwingAction)
        toshibaSwingInfo.text = bound?.let { "割り当て：「${it.name}」\n" +
            (swingPlaybackProblem(it) ?: "学習した信号を1回送ります。スイングの開始・停止状態は読み取りません。") }
            ?: "未割り当てです。下のRemo学習で信号を登録してから選んでください。"
    }

    private fun requestToshibaSwing(expected: IrRemoteDevice, actionId: String) {
        if (isLearningScreen || busy || hasInlineVoiceWork() || !operationResumed || !hasWindowFocus() ||
            isFinishing || isDestroyed || !currentToshibaAcTarget(expected)) return
        val snapshot = operationSnapshot() ?: return
        if (!verifyToshibaAcRoute(operationApi(expected), expected, snapshot, displayedCloudLink = false)) return
        val action = boundToshibaAcSwingAction(expected)?.takeIf { it.id == actionId } ?: return
        swingPlaybackProblem(action)?.let { report(it, true); return }
        sendAction(action, offerChatPermission = false)
    }

    private fun renderToshibaAc(device: IrRemoteDevice) {
        toshibaAcDeviceId = device.id
        val saved = runCatching { toshibaAcStates.get(device.id) }
        val auxiliary = runCatching { toshibaAcAuxStates.get(device.id) }
        toshibaAcStateReadable = saved.isSuccess
        toshibaAcAuxReadable = auxiliary.isSuccess
        shownToshibaAcState = saved.getOrNull()
        shownToshibaAcAux = auxiliary.getOrNull()
        val bound = boundToshibaAcSwingAction(device)
        val natureCloudLinked = toshibaAcNatureCloudLinked(device)
        val view = ToshibaAcRemoteView(this,
            onRequest = { state, transmit -> requestToshibaAc(device, state, transmit, natureCloudLinked) },
            onSwing = {
                if (natureCloudLinked) requestToshibaAcFixedButton(device, NatureCloudAcFixedButton.SWING)
                else bound?.let { requestToshibaSwing(device, it.id) }
            },
            onDirection = { requestToshibaDirection(device, it) },
            onTimerSelection = { editToshibaAcTimers(device, it) },
            onTimerSend = { requestToshibaTimers(device, cancel = false) },
            onTimerCancel = { requestToshibaTimers(device, cancel = true) },
            natureCloudLinked = natureCloudLinked,
            onTilt = { requestToshibaAcFixedButton(device, NatureCloudAcFixedButton.TILT) })
        toshibaAcView = view
        val state = saved.getOrDefault(ToshibaAcSavedState(ToshibaAcState()))
        view.showState(state.desired, state.lastSent)
        view.showAuxiliary(auxiliary.getOrDefault(ToshibaAcAuxSavedState()), auxiliary.exceptionOrNull()?.message)
        val swingProblem = bound?.takeUnless { natureCloudLinked }?.let(::swingPlaybackProblem)
        view.showSwingBinding(bound?.name, bound != null && swingProblem == null, swingProblem)
        actionList.addView(view)
        if (!natureCloudLinked && phoneCapabilities.carrierRangesHz.none { 38_000 in it })
            actionList.addView(text("選択した送信元では互換リモコンの38 kHzを送信できません。送信元の設定を確認してください。", 13))
        saved.exceptionOrNull()?.let { actionList.addView(text(it.message.orEmpty(), 13)) }
    }

    private fun savedReceiveDetail(saved: org.json.JSONObject): String = buildString {
        append("前回の受信確認\n日時：")
        append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(saved.optLong("recorded_at_ms"))))
        append("\n接続先：").append(saved.optString("endpoint"))
        append("\n結果：").append(when (saved.optString("outcome")) {
            "started" -> "終了結果は記録されていません"
            "success" -> "信号を取得（新しいボタンの信号かは未確認）"
            "no_signal" -> "待機時間内に信号なし"
            "cancelled" -> "取り消し"
            else -> "取得できませんでした"
        })
        if (!saved.isNull("http_status")) append("\nHTTP：").append(saved.optInt("http_status"))
        if (!saved.isNull("server")) append("\nServer：").append(saved.optString("server"))
        if (!saved.isNull("error_kind")) append("\n種別：").append(saved.optString("error_kind"))
        if (!saved.isNull("error_message")) append("\n\n").append(saved.optString("error_message"))
        if (!saved.isNull("cause_message")) append("\n原因：").append(saved.optString("cause_message"))
        if (!saved.isNull("body")) append("\n\n応答の先頭：\n").append(saved.optString("body").take(1_024))
        saved.optJSONObject("last_http_response")?.let { previous ->
            append("\n\n通信エラーより前の最後の応答：HTTP ").append(previous.optInt("http_status"))
            if (!previous.isNull("server")) append("\nServer：").append(previous.optString("server"))
            if (!previous.isNull("body")) append("\n応答の先頭：\n").append(previous.optString("body").take(1_024))
        }
    }

    private fun receiveDetail(
        endpoint: String,
        response: io.github.ninbyo02.remotest.RemoHttpResponse?,
        message: String,
    ): String = buildString {
        append(message)
        append("\n\n接続先：").append(endpoint)
        response?.let {
            append("\n最後の応答：HTTP ").append(it.statusCode)
            append("\nServer：").append(it.server ?: "不明")
            append("\n応答サイズ：").append(it.receivedBytes).append(" byte")
            if (it.body.isNotBlank()) append("\n\n応答の先頭：\n").append(it.body.take(1_024))
        }
    }

    private fun cancelSignalReception(message: String = "受信待ちを中止しました。") {
        if (!waitingForSignal) return
        requestGeneration++
        learningCancellation?.set(true)
        activeReceiveEndpoint?.let { endpoint ->
            runCatching { diagnostics.recordReceiveFailure(endpoint, InterruptedException(message)) }
        }
        activeReceiveEndpoint = null
        requestFuture?.cancel(true)
        requestFuture = null
        waitingForSignal = false
        learningCancellation = null
        busy = false
        captured = null
        signalInfo.text = message
        registrationDiagnosis.text = "受信待ちを中止しました。新しい信号は登録していません。"
        lastReceiveDetail = message + "\n新しい信号は登録していません。"
        report(message)
        updateEnabled()
    }

    private fun showSignal(signal: RemoSignal) {
        captured = signal
        learningStep = 3
        signalInfo.text = signal.frequencyKhz.toString() + " kHz / " + signal.pulseCount + "区間"
        updateRegistrationDiagnosis(signal)
    }

    private fun updateRegistrationDiagnosis(signal: RemoSignal) {
        val candidate = IrRemoteAction("preview", "取得内容", signal,
            if (shortPress.isChecked) IrPlaybackMode.SHORT_PRESS else IrPlaybackMode.ORIGINAL)
        val playback = runCatching { prepareSelectedTransmission(candidate) }
        registrationDiagnosis.text = buildString {
            append("保存できます。")
            append(playback.fold({ "${transmitSourceLabel()}送信の入力条件を満たします。家電の動作は未確認です。" },
                { "選択した送信元ではこのまま送信できません：" + it.message.orEmpty() }))
            inspectPanasonicLightingCapture(signal)?.let { capture ->
                append("\n").append(capture.description())
                if (capture.hasMixedCommands) append("\n異なる操作コードが含まれています。目的のボタンか確認してください。")
            }
            if (signal.data.withIndex().any { it.index % 2 == 0 && it.value >= 20_000 }) {
                append("\n長い赤外線ON区間を含みます。入力条件を満たしても正しく動かない場合があります。")
            }
        }
        registrationDiagnosis.contentDescription = registrationDiagnosis.text
    }

    private fun saveAction() {
        val device = selectedDevice() ?: return
        val signal = captured ?: return
        val name = actionName.text.toString().trim()
        if (name.isEmpty() || device.actions.any { it.name == name }) {
            val message = if (name.isEmpty()) "ボタン名を入力してください。"
                else "同じ名前のボタンがあります。別の名前を指定してください。"
            learningStep = 1
            updateLearningFlow()
            actionName.error = message
            learningCard?.let { bodyScroll?.smoothScrollTo(0, it.top) }
            report(message, true)
            return
        }
        val mode = if (shortPress.isChecked) IrPlaybackMode.SHORT_PRESS else IrPlaybackMode.ORIGINAL
        val action = IrRemoteAction(UUID.randomUUID().toString(), name, signal, mode)
        if (persist(devices.map { if (it.id == device.id) it.copy(actions = it.actions + action) else it })) {
            captured = null
            learningStep = 1
            actionName.text.clear()
            signalInfo.text = "次のボタンを登録するには、元のリモコンを押して信号を取得してください。"
            registrationDiagnosis.text = "保存しました。別のボタンを登録する前に、新しい信号を取得してください。"
            renderActions()
            report("「" + device.name + "」に「" + name + "」を登録しました。")
        }
    }

    private fun transmitSerially(signal: RemoSignal) {
        synchronized(transmitLock) {
            if (!holdController.isActive) return
            val target = holdingTarget ?: throw IOException("連続操作の対象を確認できません。")
            val current = isHoldTargetCurrent(target)
            // A frame may have been accepted by the controller before it acquired transmitLock.
            if (!holdController.isActive) return
            if (!current) throw IOException(HOLD_TARGET_CHANGED)
            transmitUsingSnapshot(signal, target.snapshot)
        }
    }

    private fun <T> withManualTransmission(work: () -> T): T =
        withManualControl { synchronized(transmitLock, work) }

    private fun <T> withManualControl(work: () -> T): T {
        val owner = Any()
        if (!controlCoordinator.tryBeginExclusiveSession(owner))
            throw IOException("別のリモコン操作が進行中です。操作が終わってからお試しください。")
        try { return work() }
        finally { controlCoordinator.endExclusiveSession(owner) }
    }

    private fun sendAction(action: IrRemoteAction, offerChatPermission: Boolean = true) {
        if (busy || lamiVoiceRequest != null || hasInlineVoiceWork() || isLearningScreen || !hasWindowFocus() || isFinishing) return
        val device = selectedDevice() ?: return
        val current = runCatching { preferences.getString("selected_device_id", null) == device.id &&
            store.load().singleOrNull { it.id == device.id }?.actions?.singleOrNull { it.id == action.id } == action }.getOrDefault(false)
        if (!current) { report("登録内容か対象が変わったため、送信しませんでした。", true); return }
        val snapshot = operationSnapshot() ?: return
        val api = operationApi(device)
        val revision = operationRevision(api, device, snapshot) ?: return
        runRemoteOperation(device, snapshot, revision, "「${device.name} / ${action.name}」を${transmitSourceLabel()}から送信中…",
            actionId = action.id, offerChatPermission = offerChatPermission) { requestId ->
            api.press(device.id, action.id, requestId, expectedRevision = revision)
        }
    }

    private fun runRemoteOperation(
        device: IrRemoteDevice,
        snapshot: InfraredTransmitSnapshot,
        revision: String,
        message: String,
        actionId: String? = null,
        offerChatPermission: Boolean = true,
        send: (String) -> RemoteControlResult,
    ) {
        if (chatPermissionDialog != null || pendingChatPermissionOperation != null) return
        val canOffer = offerChatPermission && intent.getBooleanExtra(EXTRA_OFFER_CHAT_PERMISSION, false) &&
            runCatching {
                chatPermissions.mode(device.id, revision) == null &&
                    operationApi(device).catalog(snapshot).devices.singleOrNull { it.id == device.id && it.revision == revision }
                        ?.let { info ->
                            if (actionId == null) info.typedAcCapabilities?.canSend == true
                            else info.actions.singleOrNull { it.id == actionId }
                                ?.let { it.canSend && isDailyRemoteChatAction(info, it) } == true
                        } == true
            }.getOrDefault(false)
        fun execute(choice: RemoteChatPermissionMode?) {
            val requestId = newRemoteControlRequestId()
            runRequest(message, {
                val result = send(requestId)
                val notice = if (choice != null && result.ok && result.emitted) {
                    saveChatPermissionAfterSend(device, snapshot, revision, choice)
                } else null
                result to notice
            }) { (result, notice) -> reportControlResult(device, result, notice) }
        }
        if (!canOffer) {
            execute(null)
            return
        }

        fun choose(mode: RemoteChatPermissionMode) {
            pendingChatPermissionOperation = { execute(mode) }
        }
        chatPermissionDialog = AlertDialog.Builder(this)
            .setTitle("「${device.name}」のチャット操作")
            .setMessage("押した操作を1回送信します。このリモコンの日常操作を、チャットから指示したときの確認方法を選べます。")
            .setPositiveButton("操作してチャットも許可") { _, _ -> choose(RemoteChatPermissionMode.DAILY) }
            .setNegativeButton("操作してチャットは毎回確認") { _, _ -> choose(RemoteChatPermissionMode.CONFIRM) }
            .setNeutralButton("キャンセル", null)
            .create().also { dialog ->
                dialog.setOnDismissListener {
                    if (chatPermissionDialog === dialog) chatPermissionDialog = null
                    window.decorView.post(::consumeChatPermissionOperation)
                }
                dialog.show()
            }
    }

    private fun consumeChatPermissionOperation() {
        if (!operationResumed || !hasWindowFocus() || !inlineVoiceFocused || chatPermissionDialog != null ||
            isFinishing || isDestroyed) return
        val send = pendingChatPermissionOperation ?: return
        pendingChatPermissionOperation = null
        if (!hasInlineVoiceWork() && lamiVoiceRequest == null) send()
    }

    private fun saveChatPermissionAfterSend(
        device: IrRemoteDevice,
        snapshot: InfraredTransmitSnapshot,
        revision: String,
        mode: RemoteChatPermissionMode,
    ): String? {
        val saved = runCatching {
            synchronized(transmitLock) {
                store.load().singleOrNull { it.id == device.id } == device &&
                    transmitRouter.snapshot() == snapshot && operationApi(device).deviceRevision(device, snapshot) == revision &&
                    chatPermissions.setIfCurrent(device.id, revision, null, mode)
            }
        }.getOrDefault(false)
        return when {
            !saved -> "チャットの操作許可を保存できませんでした。設定で確認してください。"
            mode == RemoteChatPermissionMode.DAILY -> "このリモコンの日常操作をチャットでも許可しました。"
            else -> null
        }
    }

    private fun operationRevision(api: RemoteControlApi, device: IrRemoteDevice, snapshot: InfraredTransmitSnapshot): String? =
        try { api.deviceRevision(device, snapshot) }
        catch (_: Exception) {
            report("送信条件を読み取れませんでした。家電リモコンの設定を確認してください。", true)
            null
        }

    private fun remoteKeyButton(device: IrRemoteDevice, key: RemoteLayoutKey, action: IrRemoteAction?): Button {
        if (key is RemoteLayoutKey.Panasonic) return lightingKeyButton(device, key, action)
        val voice = key == RemoteLayoutKey.VoiceInput
        val operation = (key as? RemoteLayoutKey.Sony)?.operation
        val control = when {
            voice -> button(if (remoteVoiceInput != null) "テレビに\n話す" else "音声\n入力") { startRemoteVoiceInput() }.also {
                it.contentDescription = if (remoteVoiceInput != null) "テレビに話す" else "スマホで音声入力"
                voiceButtons.add(it); rowButtons.add(it)
            }
            action != null -> button((key as RemoteLayoutKey.Sony).label) { sendAction(action) }.also {
                it.contentDescription = device.name + "の" + action.name + "を${transmitSourceLabel()}から送信"
                sendButtons.add(it); rowButtons.add(it)
                if (supportsContinuousAction(action)) bindContinuousButton(it, action)
            }
            else -> Button(this).apply {
                text = (key as RemoteLayoutKey.Sony).label
                isEnabled = false
                contentDescription = operation?.displayName + "（未登録）"
            }
        }
        val backgroundColor = when (operation) {
            SonyTvOperation.POWER -> Color.rgb(29, 164, 83)
            SonyTvOperation.BLUE -> Color.rgb(55, 119, 201)
            SonyTvOperation.RED -> Color.rgb(184, 54, 60)
            SonyTvOperation.GREEN -> Color.rgb(34, 132, 68)
            SonyTvOperation.YELLOW -> Color.rgb(238, 194, 53)
            SonyTvOperation.HULU, SonyTvOperation.NETFLIX, SonyTvOperation.U_NEXT,
            SonyTvOperation.ABEMA, SonyTvOperation.YOUTUBE, SonyTvOperation.APPS -> Color.rgb(245, 246, 233)
            SonyTvOperation.TV -> Color.rgb(143, 196, 226)
            else -> if (voice) Color.rgb(242, 244, 237) else Color.rgb(54, 61, 66)
        }
        val foreground = when (operation) {
            SonyTvOperation.HULU -> Color.rgb(53, 120, 29)
            SonyTvOperation.NETFLIX -> Color.rgb(179, 31, 40)
            SonyTvOperation.U_NEXT -> Color.rgb(12, 110, 140)
            SonyTvOperation.ABEMA, SonyTvOperation.YOUTUBE, SonyTvOperation.APPS,
            SonyTvOperation.YELLOW, SonyTvOperation.TV -> Color.rgb(28, 35, 40)
            else -> if (voice) Color.rgb(26, 62, 72) else Color.WHITE
        }
        fun shape(color: Int) = GradientDrawable().apply {
            setColor(color); cornerRadius = dp(if (voice || operation == SonyTvOperation.CONFIRM) 32 else 14).toFloat()
            setStroke(dp(1), Color.rgb(101, 111, 118))
        }
        control.apply {
            isAllCaps = false
            minWidth = 0; minimumWidth = 0; minHeight = dp(48); minimumHeight = dp(48)
            gravity = Gravity.CENTER
            setPadding(dp(3), dp(2), dp(3), dp(2))
            setTextColor(foreground)
            setTypeface(typeface, Typeface.BOLD)
            background = StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), shape(Color.rgb(66, 71, 74)))
                addState(intArrayOf(android.R.attr.state_pressed), shape(Color.rgb(112, 133, 144)))
                addState(intArrayOf(), shape(backgroundColor))
            }
            val number = operation in listOf(SonyTvOperation.NUMBER_1, SonyTvOperation.NUMBER_2,
                SonyTvOperation.NUMBER_3, SonyTvOperation.NUMBER_4, SonyTvOperation.NUMBER_5,
                SonyTvOperation.NUMBER_6, SonyTvOperation.NUMBER_7, SonyTvOperation.NUMBER_8,
                SonyTvOperation.NUMBER_9, SonyTvOperation.NUMBER_10, SonyTvOperation.NUMBER_11, SonyTvOperation.NUMBER_12)
            setAutoSizeTextTypeUniformWithConfiguration(if (number) 20 else 12, if (number) 26 else 17, 1, TypedValue.COMPLEX_UNIT_SP)
            tag = operation?.let { "remote-operation:" + it.name } ?: "remote-voice-input"
        }
        return control
    }

    private fun lightingKeyButton(
        device: IrRemoteDevice,
        key: RemoteLayoutKey.Panasonic,
        action: IrRemoteAction?,
    ): Button {
        val operation = key.operation
        val available = action != null && runCatching { prepareSelectedTransmission(action) }.isSuccess
        val control = if (action == null) Button(this).apply {
            text = key.label
            isEnabled = false
            contentDescription = operation.label + "（未登録）"
        } else button(key.label) {
            if (selectedId == device.id && selectedDevice()?.actions?.any { it == action } == true) sendAction(action)
        }.also {
            it.contentDescription = device.name + "の" + action.name + "を${transmitSourceLabel()}から送信"
            sendButtons.add(it); rowButtons.add(it)
            if (available && supportsContinuousAction(action)) bindContinuousButton(it, action)
        }
        val rocker = operation == PanasonicLightingOperation.BRIGHTER || operation == PanasonicLightingOperation.DIMMER
        fun shape(color: Int) = GradientDrawable().apply {
            setColor(color)
            if (rocker || operation.isConfiguration) cornerRadius = dp(9).toFloat()
            else shape = GradientDrawable.OVAL
            setStroke(dp(1), Color.rgb(176, 172, 150))
        }
        control.apply {
            tag = "remote-lighting-operation:" + operation.name
            isAllCaps = false
            minWidth = 0; minimumWidth = 0; minHeight = dp(48); minimumHeight = dp(48)
            gravity = Gravity.CENTER
            setPadding(dp(3), dp(2), dp(3), dp(2))
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(Color.rgb(146, 143, 127), Color.rgb(53, 52, 43))))
            backgroundTintList = null
            background = StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), shape(Color.rgb(226, 224, 210)))
                addState(intArrayOf(android.R.attr.state_pressed), shape(Color.rgb(208, 205, 184)))
                addState(intArrayOf(), shape(if (operation == PanasonicLightingOperation.PREFERRED_ON)
                    Color.rgb(244, 186, 66) else Color.rgb(248, 247, 236)))
            }
            setAutoSizeTextTypeUniformWithConfiguration(12,
                if (operation == PanasonicLightingOperation.PREFERRED_ON) 20 else 17, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        if (!available) unavailableModelButtons.add(control)
        return control
    }

    private fun lightingConfigurationActions(device: IrRemoteDevice): List<IrRemoteAction> =
        if (device.category != "照明") emptyList() else device.actions.filter {
            it.signalSource == IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE &&
                identifyPanasonicLightingPreset(it.signal)?.operation == PanasonicLightingOperation.CHANNEL_CONFIRM
        }

    private fun showLightingConfigurationDialog() {
        val device = selectedDevice() ?: return
        if (!isLearningScreen || busy || !storageAvailable) return
        val actions = lightingConfigurationActions(device)
        if (actions.isEmpty()) { report("チャンネル確定の信号がありません。互換ボタンを登録してください。", true); return }
        val body = column().apply {
            tag = "lighting-channel-settings"
            setPadding(dp(20), dp(8), dp(20), dp(12))
        }
        preferredPanasonicLightingSettings(device.actions)?.let {
            body.addView(text("現在の送信チャンネル：CH${it.channel}", 14, true))
        }
        body.addView(text("チャンネル確定は照明本体の受信設定を変更します。通常の点灯・消灯には不要です。元のリモコンと同じCHの設定信号を選んでください。", 13))
        val dialog = AlertDialog.Builder(this).setTitle("照明のチャンネル設定")
            .setView(ScrollView(this).apply { addView(body) }).setNegativeButton("閉じる", null).create()
        actions.forEach { action ->
            val preset = identifyPanasonicLightingPreset(action.signal)!!
            body.addView(ui.button("CH${preset.channel}の設定信号を送る") {
                dialog.dismiss()
                sendLightingConfigurationAction(device, action)
            }.apply {
                tag = "lighting-configuration-send:${action.id}"
                contentDescription = "${device.name}の${action.name}を${transmitSourceLabel()}から送信"
                isEnabled = emitterAvailable && runCatching { prepareSelectedTransmission(action) }.isSuccess
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        dialog.show()
    }

    private fun sendLightingConfigurationAction(device: IrRemoteDevice, action: IrRemoteAction) {
        if (!isLearningScreen || busy || !storageAvailable || !emitterAvailable || !operationResumed ||
            isFinishing || isDestroyed || selectedDevice()?.id != device.id) return
        val preset = identifyPanasonicLightingPreset(action.signal) ?: return
        if (action.signalSource != IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE ||
            preset.operation != PanasonicLightingOperation.CHANNEL_CONFIRM) return
        val snapshot = operationSnapshot() ?: return
        runRequest("照明の設定信号を送信中…", work = {
            withManualTransmission {
                check(operationResumed && !isFinishing && !isDestroyed && selectedId == device.id &&
                    preferences.getString("selected_device_id", null) == device.id &&
                    store.load().singleOrNull { it.id == device.id } == device &&
                    lightingConfigurationActions(device).any { it == action }) {
                    "機器や登録内容が変わったため、設定信号は送信していません。"
                }
                transmitUsingSnapshot(prepareSelectedTransmission(action, snapshot), snapshot)
            }
        }) { report("CH${preset.channel}の設定信号を送信しました。照明の反応を確認してください。") }
    }

    private fun startLamiVoiceInput() {
        if (lamiVoiceRequest != null) {
            cancelLamiVoice()
            report("音声入力を取り消しました。")
            return
        }
        if (remoteVoiceInput == null || busy || hasInlineVoiceWork() || voiceRequestDeviceId != null ||
            !operationResumed || !hasWindowFocus() || isFinishing || !storageAvailable) return
        val device = selectedDevice() ?: return
        val snapshot = operationSnapshot() ?: return
        val api = operationApi(device)
        val revision = operationRevision(api, device, snapshot) ?: return
        val request = LamiVoiceRequest(device, api, snapshot, revision)
        if (!lamiVoiceTargetMatches(request) || lamiVoicePermissionRequest != null) return
        cancelRepeatInteraction()
        clearOperationNotices()
        lamiVoiceRequest = request
        updateEnabled()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            lamiVoicePermissionRequest = request
            try {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), LAMI_REMOTE_MIC_PERMISSION)
            } catch (_: RuntimeException) {
                lamiVoicePermissionRequest = null
                cancelLamiVoice()
                report("マイクの許可画面を開けませんでした。", true)
            }
        } else resumeLamiVoiceInput()
    }

    private fun lamiVoiceTargetMatches(request: LamiVoiceRequest): Boolean = runCatching {
        val device = request.device
        selectedId == device.id && preferences.getString("selected_device_id", null) == device.id &&
            store.load().singleOrNull { it.id == device.id } == device &&
            transmitRouter.snapshot() == request.snapshot &&
            request.api.deviceRevision(device, request.snapshot) == request.revision
    }.getOrDefault(false)

    private fun resumeLamiVoiceInput() {
        val request = lamiVoiceRequest ?: return
        if (!operationResumed || !hasWindowFocus() || isFinishing || isDestroyed ||
            lamiVoicePermissionRequest === request || request.dialog != null) return
        if (!lamiVoiceTargetMatches(request)) {
            cancelLamiVoice()
            report("機器または送信先が変わったため、音声操作を中止しました。", true)
            return
        }
        request.afterDialog?.let { confirmed ->
            request.afterDialog = null
            confirmed()
            return
        }
        if (request.started) return
        val input = remoteVoiceInput ?: return
        request.started = true
        report("マイクを準備しています…")
        try {
            request.capture = input.listen(
                hints = remoteVoiceHints(request.device),
                onStatus = { message -> runOnUiThread { if (lamiVoiceRequest === request) report(message) } },
                onResult = { result -> window.decorView.post { finishLamiVoiceCapture(request, result, input) } },
            )
        } catch (_: RuntimeException) {
            cancelLamiVoice()
            report("端末内の音声認識を開始できませんでした。", true)
        }
    }

    private fun finishLamiVoiceCapture(request: LamiVoiceRequest, result: RemoteSpeechResult, input: RemoteVoiceInput) {
        if (lamiVoiceRequest !== request || request.capture == null) return
        request.capture?.close()
        request.capture = null
        if (!operationResumed || !hasWindowFocus() || isFinishing || !lamiVoiceTargetMatches(request)) {
            cancelLamiVoice()
            return
        }
        if (result is RemoteSpeechResult.Failed) {
            cancelLamiVoice()
            report(result.message, true)
            return
        }
        val text = (result as RemoteSpeechResult.Transcript).text
        request.transcript = text.replace(Regex("\\s+"), " ").trim().take(100)
        runRequest(request.feedback("「${request.device.name}」の操作を確認中…"), {
            val catalog = request.api.catalog(request.snapshot)
            val target = catalog.devices.singleOrNull { it.id == request.device.id && it.revision == request.revision }
            when {
                !catalog.ok -> RemoteVoicePlan.Reply(catalog.message)
                target == null -> RemoteVoicePlan.Reply("対象の登録内容が変わりました。もう一度指示してください。")
                else -> input.resolve(text, target, catalog.devices)
            }
        }, onFailure = {
            if (lamiVoiceRequest === request) {
                cancelLamiVoice()
                report(request.feedback("音声で指定した操作を確認できませんでした。"), true)
            }
        }) { plan ->
            if (lamiVoiceRequest !== request) return@runRequest
            if (!operationResumed || !hasWindowFocus() || !lamiVoiceTargetMatches(request)) {
                cancelLamiVoice()
                return@runRequest
            }
            when (plan) {
                is RemoteVoicePlan.Send -> confirmLamiVoiceSend(request, plan)
                is RemoteVoicePlan.Reply -> {
                    cancelLamiVoice()
                    report(request.feedback(plan.message), true)
                }
                null -> resolveRegisteredLamiVoiceAction(request, text)
            }
        }
    }

    private fun resolveRegisteredLamiVoiceAction(request: LamiVoiceRequest, text: String) {
        val device = request.device
        fun use(action: IrRemoteAction, notice: String?) = confirmLamiVoiceSend(
            request, RemoteVoicePlan.Send("${device.name} / ${action.name}", notice) { api, requestId ->
                api.press(device.id, action.id, requestId, expectedRevision = request.revision)
            },
        )
        when (val resolution = resolveRemoteVoiceCommand(text, device)) {
            is RemoteVoiceResolution.Match -> {
                val action = device.actions.singleOrNull { it.id == resolution.actionId }
                if (action != null) use(action, resolution.notice)
                else {
                    cancelLamiVoice()
                    report(request.feedback("送信するボタンを1つに特定できませんでした。"), true)
                }
            }
            is RemoteVoiceResolution.Ambiguous -> {
                val choices = device.actions.filter { it.id in resolution.actionIds }
                val dialog = AlertDialog.Builder(this).setTitle("送信するボタンを選択")
                    .setItems(choices.map { it.name }.toTypedArray()) { _, index ->
                        request.afterDialog = { use(choices[index], resolution.notice) }
                    }.setNegativeButton("キャンセル", null).create()
                showLamiVoiceDialog(request, dialog)
            }
            is RemoteVoiceResolution.Unsupported -> {
                cancelLamiVoice()
                report(request.feedback(resolution.message), true)
            }
        }
    }

    private fun confirmLamiVoiceSend(request: LamiVoiceRequest, plan: RemoteVoicePlan.Send) {
        fun send() {
            if (lamiVoiceRequest !== request) return
            cancelLamiVoice()
            if (!operationResumed || !hasWindowFocus() || !lamiVoiceTargetMatches(request)) return
            runRemoteOperation(request.device, request.snapshot, request.revision,
                request.feedback("「${plan.description}」を実行中…"), offerChatPermission = false) { requestId ->
                val result = plan.execute(request.api, requestId)
                result.copy(message = request.feedback(result.message))
            }
        }
        val notice = plan.notice
        if (notice == null) send()
        else {
            val dialog = AlertDialog.Builder(this).setTitle(LAMI_VOICE_LABEL)
                .setMessage(request.feedback("${plan.description}\n\n$notice"))
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("1回送信") { _, _ -> request.afterDialog = ::send }
                .create()
            showLamiVoiceDialog(request, dialog)
        }
    }

    private fun showLamiVoiceDialog(request: LamiVoiceRequest, dialog: AlertDialog) {
        report("")
        request.dialog = dialog
        dialog.setOnDismissListener {
            if (lamiVoiceRequest === request) {
                request.dialog = null
                if (request.afterDialog == null) cancelLamiVoice()
                else window.decorView.post(::resumeLamiVoiceInput)
            }
        }
        dialog.show()
    }

    private fun cancelLamiVoice() {
        val request = lamiVoiceRequest ?: return
        lamiVoiceRequest = null
        request.capture?.close()
        request.dialog?.dismiss()
        report("")
        updateEnabled()
    }

    private fun startRemoteVoiceInput() {
        // The same control always remains available to cancel its own pending/session work.
        if (hasInlineVoiceWork()) {
            if (inlineVoiceExpectedId == selectedId) cancelInlineVoice()
            return
        }
        if (busy || lamiVoiceRequest != null || isLearningScreen || !storageAvailable || voiceRequestDeviceId != null ||
            !operationResumed || !hasWindowFocus() || isFinishing || isDestroyed) return
        val device = selectedDevice() ?: return
        if (preferences.getString("selected_device_id", device.id) != device.id) return
        if (device.category == "テレビ") {
            cancelRepeatInteraction()
            val connection = try { inlineTvConnections.get(device.id) } catch (error: Exception) {
                showInlineVoiceStatus(error.message ?: "TVのペア設定を確認してください。", true)
                return
            }
            if (connection == null) {
                showInlineVoiceStatus("「機器の登録・学習」でAndroid TVとペア設定してください。", true)
                return
            }
            if (!controlCoordinator.tryBeginExclusiveSession(voiceSessionOwner)) {
                showInlineVoiceStatus("別のリモコン操作が進行中です。操作が終わってからお試しください。", true)
                return
            }
            inlineVoiceExpectedId = device.id
            inlineVoiceExpectedConnection = connection
            if (!inlineVoicePermission()) {
                inlinePermissionDeviceId = device.id
                showInlineVoiceStatus("TVに話すため、マイクの利用を許可してください。")
                updateEnabled()
                inlineVoiceRequestPermission()
            } else beginInlineVoice(device.id)
        } else {
            beginVoiceInput(device.id, VOICE_COMMAND)
        }
    }

    private fun hasInlineVoiceWork(): Boolean = inlineVoiceSession?.isBusy == true ||
        inlinePermissionDeviceId != null || inlinePermissionReadyDeviceId != null

    /** This guard is also read by the capture worker; it never reads or changes a View. */
    private fun inlineVoiceTargetMatches(id: String): Boolean = runCatching {
        !isLearningScreen && selectedId == id &&
            preferences.getString("selected_device_id", null) == id &&
            store.load().singleOrNull { it.id == id }?.category == "テレビ" &&
            inlineVoiceExpectedId == id && inlineVoiceExpectedConnection != null &&
            inlineTvConnections.get(id) == inlineVoiceExpectedConnection
    }.getOrDefault(false)

    private fun isInlineVoiceTargetValid(id: String): Boolean = operationResumed && inlineVoiceFocused &&
        !isFinishing && !isDestroyed && inlineVoicePermission() && inlineVoiceTargetMatches(id)

    private fun beginInlineVoice(id: String) {
        if (!isInlineVoiceTargetValid(id) || inlineVoiceSession?.isBusy == true) {
            cancelInlineVoice()
            return
        }
        inlinePermissionDeviceId = null
        inlinePermissionReadyDeviceId = null
        inlineVoiceEpoch++
        val session = inlineVoiceSession ?: InlineTvVoiceSession(
            transportFactory = { target -> inlineVoiceTransportFactory(target) },
            sourceFactory = { inlineVoiceSourceFactory() },
            isTargetValid = { target -> isInlineVoiceTargetValid(target) },
            dispatch = { callback -> runOnUiThread { callback() } },
            onState = { state -> onInlineVoiceState(state) },
            onReleased = { controlCoordinator.endExclusiveSession(voiceSessionOwner) },
        ).also { inlineVoiceSession = it }
        if (!session.start(id)) {
            if (!session.isBusy && session.state.outcome != InlineTvVoiceOutcome.FAILED) {
                controlCoordinator.endExclusiveSession(voiceSessionOwner)
                inlineVoiceExpectedId = null
                inlineVoiceExpectedConnection = null
                showInlineVoiceStatus("TVの音声入力を開始できませんでした。もう一度お試しください。", true)
            }
            updateEnabled()
        }
    }

    private fun onInlineVoiceState(state: InlineTvVoiceState) {
        if (state.phase == InlineTvVoicePhase.IDLE) controlCoordinator.endExclusiveSession(voiceSessionOwner)
        if (isDestroyed || isFinishing) return
        val sameTarget = state.deviceId == selectedId
        if (state.phase != InlineTvVoicePhase.LISTENING) stopInlineVoiceCue()
        if (state.phase != InlineTvVoicePhase.LISTENING) clearInlineVoiceDeadline()
        when (state.phase) {
            InlineTvVoicePhase.CONNECTING -> showInlineVoiceStatus("TVに接続しています…")
            InlineTvVoicePhase.PREPARING -> showInlineVoiceStatus("TVに接続しました。音声入力を準備しています…")
            InlineTvVoicePhase.LISTENING -> if (sameTarget && isInlineVoiceTargetValid(state.deviceId!!)) {
                clearInlineVoiceDeadline()
                showInlineVoiceStatus("話してください。話し終わると自動で停止します。")
                inlineVoiceReadinessCue()
                val epoch = inlineVoiceEpoch
                val target = state.deviceId
                inlineVoiceDeadline = Runnable {
                    if (inlineVoiceEpoch == epoch && inlineVoiceSession?.deviceId == target)
                        inlineVoiceSession?.finish()
                }.also { window.decorView.postDelayed(it, 30_000) }
            }
            InlineTvVoicePhase.PROCESSING -> showInlineVoiceStatus("TVで音声を処理しています…")
            InlineTvVoicePhase.STOPPING -> showInlineVoiceStatus("音声入力を取り消しています…")
            InlineTvVoicePhase.IDLE -> {
                inlineVoiceExpectedId = null
                inlineVoiceExpectedConnection = null
                if (sameTarget) when (state.outcome) {
                    InlineTvVoiceOutcome.FAILED -> showInlineVoiceStatus(
                        state.failure?.message ?: "TVの音声入力を利用できませんでした。", true)
                    InlineTvVoiceOutcome.CANCELLED -> showInlineVoiceStatus("音声入力を取り消しました。")
                    InlineTvVoiceOutcome.COMPLETED -> showInlineVoiceStatus("音声入力を終了しました。TVの画面を確認してください。")
                    InlineTvVoiceOutcome.NONE -> showInlineVoiceStatus("")
                } else showInlineVoiceStatus("")
            }
        }
        updateEnabled()
    }

    private fun cancelInlineVoice() {
        inlinePermissionDeviceId = null
        inlinePermissionReadyDeviceId = null
        inlineVoiceEpoch++
        clearInlineVoiceDeadline()
        stopInlineVoiceCue()
        val hadSession = inlineVoiceSession?.isBusy == true
        inlineVoiceSession?.cancel()
        if (!hadSession) {
            controlCoordinator.endExclusiveSession(voiceSessionOwner)
            val pending = inlineVoiceExpectedId != null
            inlineVoiceExpectedId = null
            inlineVoiceExpectedConnection = null
            if (pending) showInlineVoiceStatus("音声入力を取り消しました。")
        }
        if (::deviceChoice.isInitialized) updateEnabled()
    }

    private fun consumeInlineVoicePermission() {
        val id = inlinePermissionReadyDeviceId ?: return
        if (!operationResumed || !inlineVoiceFocused) return
        inlinePermissionReadyDeviceId = null
        beginInlineVoice(id)
    }

    private fun clearInlineVoiceDeadline() {
        inlineVoiceDeadline?.let { window.decorView.removeCallbacks(it) }
        inlineVoiceDeadline = null
    }

    private fun showInlineVoiceStatus(message: String, error: Boolean = false) {
        if (!::inlineVoiceStatus.isInitialized) return
        inlineStatusHide?.let { window.decorView.removeCallbacks(it) }
        inlineStatusHide = null
        inlineStatusShown = message.isNotBlank()
        inlineVoiceStatus.text = message
        inlineVoiceStatus.setTextColor(if (error) ui.colors.error else ui.colors.onSurface)
        if (Build.VERSION.SDK_INT >= 30) inlineVoiceStatus.stateDescription = message
        else inlineVoiceStatus.contentDescription = "TV音声入力の状況：$message"
        inlineVoiceStatus.visibility = if (!isLearningScreen && selectedDevice()?.category == "テレビ" && inlineStatusShown)
            View.VISIBLE else View.INVISIBLE
        if (inlineVoiceStatus.visibility == View.VISIBLE && ::status.isInitialized) status.visibility = View.INVISIBLE
        if (inlineStatusShown && !hasInlineVoiceWork()) {
            inlineStatusHide = Runnable {
                if (!hasInlineVoiceWork()) {
                    inlineStatusShown = false
                    inlineVoiceStatus.visibility = View.INVISIBLE
                }
                inlineStatusHide = null
            }.also { window.decorView.postDelayed(it, noticeDuration(error)) }
        }
    }

    private fun updateInlineVoiceControls() {
        if (!::inlineVoiceStatus.isInitialized) return
        val television = !isLearningScreen && selectedDevice()?.category == "テレビ"
        inlineVoiceStatus.visibility = if (television && inlineStatusShown) View.VISIBLE else View.INVISIBLE
        val work = hasInlineVoiceWork()
        if ((work || inlineVoiceStatus.visibility == View.VISIBLE) && !isLearningScreen && ::status.isInitialized)
            status.visibility = View.INVISIBLE
        val activeHere = work && inlineVoiceExpectedId == selectedId
        voiceButtons.forEach { control ->
            val original = inlineVoiceButtonStyles.getOrPut(control) {
                InlineVoiceButtonStyle(control.text, control.contentDescription, control.textColors,
                    control.backgroundTintList, control.minHeight, control.minimumHeight)
            }
            if (activeHere) {
                control.minHeight = maxOf(original.minHeight, control.height)
                control.minimumHeight = maxOf(original.minimumHeight, control.height)
                control.text = "取り消す"
                control.contentDescription = "TV音声入力を取り消す"
                control.backgroundTintList = ColorStateList.valueOf(Color.rgb(166, 57, 56))
                control.setTextColor(Color.WHITE)
                control.isEnabled = true
            } else {
                control.text = original.label
                control.contentDescription = original.description
                control.backgroundTintList = original.tint
                control.setTextColor(original.colors)
                control.minHeight = original.minHeight
                control.minimumHeight = original.minimumHeight
                control.isEnabled = !work && !busy && lamiVoiceRequest == null && storageAvailable &&
                    selectedDevice() != null && voiceRequestDeviceId == null
            }
        }
    }

    private fun playInlineVoiceCue() {
        stopInlineVoiceCue()
        runCatching {
            ToneGenerator(AudioManager.STREAM_MUSIC, 55).also {
                inlineVoiceCue = it
                it.startTone(ToneGenerator.TONE_PROP_BEEP, 80)
                window.decorView.postDelayed(inlineReleaseCue, 160)
            }
        }.onFailure { stopInlineVoiceCue() }
    }

    private fun stopInlineVoiceCue() {
        window.decorView.removeCallbacks(inlineReleaseCue)
        inlineVoiceCue?.let {
            inlineVoiceCue = null
            runCatching { it.stopTone() }
            runCatching { it.release() }
        }
    }

    @Suppress("DEPRECATION")
    private fun beginVoiceInput(deviceId: String, mode: String) {
        if (busy || selectedId != deviceId || voiceRequestDeviceId != null) return
        if (mode == VOICE_TV_TEXT && !hasTvTextConnection(deviceId)) return
        cancelRepeatInteraction()
        voiceRequestDeviceId = deviceId
        voiceRequestMode = mode
        updateEnabled()
        try {
            startActivityForResult(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PROMPT, if (mode == VOICE_COMMAND) "例：音量を下げて、番組表、照明をつけて"
                    else "TVの検索欄に入力する言葉を話してください")
            }, VOICE_INPUT)
        } catch (_: ActivityNotFoundException) {
            voiceRequestDeviceId = null; voiceRequestMode = null; updateEnabled()
            window.decorView.post { showTypedVoiceInput(deviceId, mode) }
        } catch (_: SecurityException) {
            voiceRequestDeviceId = null; voiceRequestMode = null; updateEnabled()
            report("端末の音声入力を開始できませんでした。端末の音声入力設定を確認してください。", true)
        }
    }

    private fun showTypedVoiceInput(deviceId: String, mode: String) {
        if (selectedId != deviceId || isFinishing) return
        val input = edit("操作する言葉を入力", "リモコンへの指示")
        AlertDialog.Builder(this).setTitle("音声入力の代わりに文字で操作")
            .setMessage("端末の音声入力アプリを利用できません。キーボードのマイクや文字入力を利用できます。")
            .setView(input).setNegativeButton("閉じる", null)
            .setPositiveButton("操作する") { _, _ ->
                pendingVoiceResult = Triple(input.text.toString(), deviceId, mode)
                window.decorView.post { consumePendingVoice() }
            }.show()
    }

    private fun consumePendingVoice() {
        if (!operationResumed || !hasWindowFocus() || busy || isFinishing || isDestroyed) return
        pendingVoiceResult?.let { pending ->
            pendingVoiceResult = null
            handleVoiceText(pending.first, pending.second, pending.third)
        }
        pendingConfirmedAction?.let { pending ->
            pendingConfirmedAction = null
            dispatchVoiceAction(pending.first, pending.second)
        }
    }

    /** The only recognition-result entry: single-use Activity results enter with their saved target. */
    private fun handleVoiceText(value: String, deviceId: String, mode: String) {
        if (isLearningScreen || busy || selectedId != deviceId || !storageAvailable || isFinishing) return
        val latest = try { store.load() } catch (error: Exception) { report(error.message.orEmpty(), true); return }
        if (preferences.getString("selected_device_id", deviceId) != deviceId) {
            report("機器の選択が変わったため、音声入力を中止しました。"); return
        }
        val device = latest.singleOrNull { it.id == deviceId } ?: return
        if (devices != latest) { devices = latest; renderActions() }
        if (mode == VOICE_TV_TEXT) { showTvTextPreview(device, value); return }
        if (mode != VOICE_COMMAND) return
        when (val resolution = resolveRemoteVoiceCommand(value, device)) {
            is RemoteVoiceResolution.Unsupported -> report(resolution.message, true)
            is RemoteVoiceResolution.Match -> {
                val action = device.actions.singleOrNull { it.id == resolution.actionId } ?: return
                if (resolution.notice != null) {
                    AlertDialog.Builder(this).setTitle("音声で操作")
                        .setMessage(resolution.description + "\n\n" + resolution.notice)
                        .setNegativeButton("キャンセル", null).setPositiveButton("1回送信") { _, _ ->
                            pendingConfirmedAction = deviceId to action
                            window.decorView.post { consumePendingVoice() }
                        }.show()
                } else dispatchVoiceAction(deviceId, action)
            }
            is RemoteVoiceResolution.Ambiguous -> {
                val choices = resolution.actionIds.mapNotNull { id -> device.actions.singleOrNull { it.id == id } }
                AlertDialog.Builder(this).setTitle("送信するボタンを選択")
                    .setItems(choices.map { it.name }.toTypedArray()) { _, index ->
                        pendingConfirmedAction = deviceId to choices[index]
                        window.decorView.post { consumePendingVoice() }
                    }.setNegativeButton("キャンセル", null).show()
            }
        }
    }

    private fun dispatchVoiceAction(deviceId: String, expected: IrRemoteAction) {
        if (!operationResumed || !hasWindowFocus() || busy || selectedId != deviceId || isFinishing) return
        val device = try { store.load().singleOrNull { it.id == deviceId } } catch (error: Exception) {
            report(error.message.orEmpty(), true); return
        } ?: return
        if (device.actions.singleOrNull { it.id == expected.id } != expected ||
            preferences.getString("selected_device_id", deviceId) != deviceId) {
            report("登録内容が変わったため、音声操作を中止しました。もう一度指定してください。", true); return
        }
        sendAction(expected, offerChatPermission = false)
    }

    private fun hasTvTextConnection(deviceId: String): Boolean {
        val connected = try { tvConnections.get(deviceId) != null } catch (error: Exception) {
            report(error.message.orEmpty(), true); return false
        }
        if (!connected) AlertDialog.Builder(this).setTitle("TV文字入力の接続が必要です")
            .setMessage("「機器の登録・学習」でテレビを選び、「TV文字入力の接続設定」にTVのIPアドレスと事前共有キーを入力してください。赤外線の操作は今までどおり利用できます。")
            .setPositiveButton("閉じる", null).show()
        return connected
    }

    private fun showTvTextPreview(device: IrRemoteDevice, recognized: String) {
        if (device.category != "テレビ" || device.remoteModelId != RemoteModel.SONY_RMF_TX400J.id ||
            !hasTvTextConnection(device.id)) return
        if (recognized.length > 1024) { report("入力する文字は1024文字以内にしてください。", true); return }
        val expectedConnection = try { tvConnections.get(device.id) } catch (error: Exception) {
            report(error.message.orEmpty(), true); return
        } ?: return
        val input = edit("TVの検索欄へ入力する文字", "TVへ入力する文字").apply { setText(recognized) }
        val body = column().apply {
            setPadding(dp(20), 0, dp(20), 0)
            addView(text("TVの検索欄を選び、キーボードを表示してから入力してください。送信後の検索実行はTVの決定ボタンで操作できます。", 14))
            addView(input)
        }
        val dialog = AlertDialog.Builder(this).setTitle("TVに文字を入力").setView(body)
            .setNegativeButton("キャンセル", null).setPositiveButton("TVへ入力", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text.toString()
                if (value.isBlank()) { input.error = "入力する文字を指定してください。"; return@setOnClickListener }
                if (selectedId != device.id || busy || preferences.getString("selected_device_id", device.id) != device.id) {
                    report("機器の選択が変わったため、文字入力を中止しました。")
                    dialog.dismiss(); return@setOnClickListener
                }
                val connection = try { tvConnections.get(device.id) } catch (error: Exception) {
                    report(error.message.orEmpty(), true); return@setOnClickListener
                } ?: return@setOnClickListener
                val currentDevice = try { store.load().singleOrNull { it.id == device.id } } catch (error: Exception) {
                    report(error.message.orEmpty(), true); return@setOnClickListener
                }
                if (currentDevice?.remoteModelId != RemoteModel.SONY_RMF_TX400J.id || currentDevice.category != "テレビ" ||
                    connection != expectedConnection) {
                    report("TVの接続先か登録内容が変わりました。もう一度入力してください。", true)
                    dialog.dismiss(); return@setOnClickListener
                }
                dialog.dismiss()
                runRequest("TVの検索欄に文字を入力中…", { SonyTvTextClient(connection).sendText(value) }) {
                    report("TVが文字入力を受け付けました。検索欄を確認してください。")
                }
            }
        }
        dialog.show()
    }

    private fun configureTvTextConnection() {
        val device = selectedDevice() ?: return
        if (!isLearningScreen || busy || device.remoteModelId != RemoteModel.SONY_RMF_TX400J.id) return
        val existing = try { tvConnections.get(device.id) } catch (error: Exception) {
            report(error.message.orEmpty(), true); null
        }
        val address = edit("TVのIPアドレス", "文字入力するTVのIPアドレス").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(existing?.host ?: preferences.getString("tv_text_host_hint_" + device.id, ""))
        }
        val key = edit("TVに設定した事前共有キー", "TVの事前共有キー").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(existing?.preSharedKey.orEmpty())
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val body = column().apply {
            setPadding(dp(20), 0, dp(20), dp(12))
            addView(text("TVと同じWi-Fiで利用します。TVの「IPコントロール」で事前共有キー認証を有効にし、同じキーを入力してください。", 14))
            addView(address); addView(key)
            addView(text("キーはこのアプリ内で暗号化して保存し、リモコンの書き出しデータには含めません。接続確認は文字入力APIの対応を調べます。", 13))
        }
        val dialog = AlertDialog.Builder(this).setTitle("TV文字入力の接続設定").setView(body)
            .setNegativeButton("キャンセル", null).setNeutralButton("接続確認", null).setPositiveButton("保存", null).create()
        dialog.setOnShowListener {
            fun connection(): SonyTvConnection? = try { SonyTvConnection(address.text.toString(), key.text.toString()) }
                catch (error: Exception) { address.error = error.message; null }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val candidate = connection() ?: return@setOnClickListener
                if (busy || selectedId != device.id) return@setOnClickListener
                runRequest("TVの文字入力対応を確認中…", { SonyTvTextClient(candidate).checkTextInputSupport() }) {
                    report("TVの文字入力APIを確認しました。認証と検索欄への入力は、実際の文字入力で確認します。")
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val candidate = connection() ?: return@setOnClickListener
                try {
                    if (busy || selectedId != device.id || store.load().none { it.id == device.id &&
                            it.remoteModelId == RemoteModel.SONY_RMF_TX400J.id }) return@setOnClickListener
                    tvConnections.save(device.id, candidate)
                    report("TV文字入力の接続先を保存しました。TVの音声入力とは別の接続設定です。")
                    dialog.dismiss()
                } catch (error: Exception) { report(error.message.orEmpty(), true) }
            }
        }
        dialog.show()
    }

    private fun supportsContinuousAction(action: IrRemoteAction): Boolean =
        transmitSnapshot?.source == InfraredTransmitSource.PHONE && ((action.signalSource == IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE &&
            identifyPanasonicLightingPreset(action.signal)?.operation?.isRepeatable == true) ||
            supportsSonyTvContinuousAction(action))

    private fun captureHoldTarget(action: IrRemoteAction, snapshot: InfraredTransmitSnapshot): HoldTarget? = runCatching {
        synchronized(preferences) {
            val device = selectedDevice() ?: return@synchronized null
            val registration = preferences.getString(InfraredRemoteStore.STORAGE_KEY, null) ?: return@synchronized null
            val registered = InfraredRemoteJson.decode(registration).singleOrNull { it.id == device.id }
            if (registered != device || device.actions.singleOrNull { it.id == action.id } != action ||
                preferences.getString("selected_device_id", null) != device.id) return@synchronized null
            HoldTarget(device.id, action, snapshot, registration)
        }
    }.getOrNull()

    // Compare the exact validated document so Sony's 45 ms repeats need not reparse every stored signal.
    private fun isHoldTargetCurrent(target: HoldTarget): Boolean = runCatching {
        synchronized(preferences) {
            selectedId == target.deviceId && preferences.getString("selected_device_id", null) == target.deviceId &&
                preferences.getString(InfraredRemoteStore.STORAGE_KEY, null) == target.registration
        }
    }.getOrDefault(false)

    private fun startContinuousAction(button: Button, action: IrRemoteAction): Boolean {
        if (isLearningScreen || busy || lamiVoiceRequest != null || hasInlineVoiceWork() || !hasWindowFocus() ||
            isFinishing || !button.isEnabled || !button.isPressed ||
            !storageAvailable || !emitterAvailable || !supportsContinuousAction(action)) return false
        val snapshot = operationSnapshot() ?: return true
        if (snapshot.source != InfraredTransmitSource.PHONE) return false
        val target = captureHoldTarget(action, snapshot)
        if (target == null) {
            report(HOLD_TARGET_CHANGED, true)
            return true
        }
        val sonyPlan = try { sonyTvHoldPlan(target.action, phoneCapabilities) }
            catch (error: Exception) { report(error.message.orEmpty(), true); return true }
        val signal = try { sonyPlan?.initialSignal ?: prepareSelectedTransmission(target.action, target.snapshot) }
            catch (error: Exception) { report(error.message.orEmpty(), true); return true }
        if (!controlCoordinator.tryBeginExclusiveSession(holdSessionOwner)) {
            report("別のリモコン操作が進行中です。操作が終わってからお試しください。", true)
            return false
        }
        busy = true
        holdingButton = button
        holdingTarget = target
        holdFailure = null
        button.parent?.requestDisallowInterceptTouchEvent(true)
        updateEnabled()
        report("「" + action.name + "」を連続操作中です。指を離すと停止します。")
        if (!holdController.start(signal, sonyPlan?.repeatSignal ?: signal, sonyPlan?.repeatPauseMillis ?: 100L)) {
            controlCoordinator.endExclusiveSession(holdSessionOwner)
            button.parent?.requestDisallowInterceptTouchEvent(false)
            holdingButton = null
            holdingTarget = null
            busy = false
            updateEnabled()
            return false
        }
        return true
    }

    private fun stopContinuousAction() {
        holdingButton?.apply {
            isPressed = false
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        if (::holdController.isInitialized) holdController.stop()
        // Keep busy and the held-button identity until the in-flight frame has drained.
        // onStopped releases them; clearing here could overlap with a normal click's worker.
    }

    private fun cancelRepeatInteraction() {
        repeatButtons.forEach { button ->
            button.cancelLongPress()
            val now = SystemClock.uptimeMillis()
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
            try { button.onTouchEvent(cancel) } finally { cancel.recycle() }
            button.isPressed = false
            button.parent?.requestDisallowInterceptTouchEvent(false)
        }
        stopContinuousAction()
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun bindContinuousButton(button: Button, action: IrRemoteAction) {
        var gestureCancelled = false
        repeatButtons.add(button)
        button.setOnLongClickListener { startContinuousAction(button, action) }
        button.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_UP &&
                keyCode in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_SPACE) &&
                holdingButton === button) stopContinuousAction()
            false
        }
        button.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) gestureCancelled = false
            val outside = event.actionMasked == MotionEvent.ACTION_MOVE &&
                (event.x < 0f || event.y < 0f || event.x >= view.width || event.y >= view.height)
            if (outside || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN || event.pointerCount > 1) {
                gestureCancelled = true
                button.cancelLongPress()
                val cancel = MotionEvent.obtain(event).apply { this.action = MotionEvent.ACTION_CANCEL }
                try { button.onTouchEvent(cancel) } finally { cancel.recycle() }
                if (holdingButton === button) stopContinuousAction()
                true
            } else if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (holdingButton === button) stopContinuousAction()
                // A normal Button handles short clicks and suppresses the release click after a
                // consumed framework long click. Only a previously cancelled gesture is consumed.
                gestureCancelled
            } else gestureCancelled
        }
    }

    private fun renderDevices() {
        renderingSelection = true
        if (devices.none { it.id == selectedId }) selectedId = devices.firstOrNull()?.id
        val choices = if (devices.isEmpty()) listOf(DeviceChoiceItem(null, "登録された機器はありません"))
            else devices.map { DeviceChoiceItem(it.id, it.name + "（" + it.category + "）") }
        deviceChoice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, choices).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val index = devices.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
        deviceChoice.setSelection(index)
        rememberSelection()
        renderingSelection = false
        renderActions()
    }

    private fun renderActions() {
        sourceRefreshPending = false
        cancelRepeatInteraction()
        repeatButtons.clear()
        buttons.removeAll(rowButtons.toSet())
        rowButtons.clear()
        sendButtons.clear()
        natureCloudSendButtons.clear()
        unavailableModelButtons.clear()
        toshibaAcView = null
        toshibaAcDeviceId = null
        toshibaAcStateReadable = true
        toshibaAcAuxReadable = true
        shownToshibaAcState = null
        shownToshibaAcAux = null
        voiceButtons.clear()
        inlineVoiceButtonStyles.clear()
        actionList.removeAllViews()
        renderRegistrationMethods()
        renderSwingAssignment()
        val device = selectedDevice()
        if (noticeDeviceId != null && noticeDeviceId != device?.id) clearOperationNotices()
        noticeDeviceId = device?.id
        selectedActionsInfo.tag = null
        selectedActionsInfo.text = if (device == null) "操作する機器を選択してください。"
            else "「" + device.name + "」のボタン（" + device.actions.size + "件）"
        selectedActionsInfo.contentDescription = selectedActionsInfo.text
        val layout = device?.let { remoteLayout(it.remoteModelId)?.takeIf { layout -> layout.model.category == it.category } }
        if (device != null && layout != null && !isLearningScreen) {
            selectedActionsInfo.text = "${layout.model.manufacturer} ${layout.model.modelName} · ${device.actions.size}ボタン"
        }
        if (isLearningScreen) {
            registrationTarget.text = if (device == null) "登録先の機器が選択されていません。"
                else "登録先：「" + device.name + "」"
            registrationTarget.contentDescription = registrationTarget.text
        }
        if (device == null) actionList.addView(text(if (isLearningScreen)
            "上で新しい機器を追加してください。" else "まだ機器がありません。「機器の登録・学習」で登録してください。", 14))
        else if (device.actions.isEmpty()) actionList.addView(text("「" + device.name + "」にはまだボタンがありません。" +
            if (isLearningScreen) "上の登録方法を選んで追加してください。" else "「機器の登録・学習」でボタンを登録してください。", 14))
        val laidOut = HashSet<String>()
        if (device != null && !isLearningScreen) {
            if (device.category == "エアコン" && device.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id) {
                renderToshibaAc(device)
                if (toshibaAcView?.natureCloudLinked == true) {
                    selectedActionsInfo.text = "TOSHIBA RG10J5(B3H)/BGJ · Nature Home連携"
                } else {
                    selectedActionsInfo.text = "TOSHIBA RG10J5(B3H)/BGJ · 互換リモコン"
                    boundToshibaAcSwingAction(device)?.let { laidOut.add(it.id) }
                }
            } else if (layout != null) {
                val lightingBindings = if (layout.model == RemoteModel.PANASONIC_HK9488)
                    panasonicLightingLayoutBindings(device) else emptyMap()
                actionList.addView(modelRemoteView(this, layout) { key ->
                    val action = when (key) {
                        is RemoteLayoutKey.Sony -> device.actions.firstOrNull { identifySonyTvAction(it) == key.operation }
                        is RemoteLayoutKey.Panasonic -> lightingBindings[key.operation]
                        RemoteLayoutKey.VoiceInput -> null
                    }
                    action?.let { laidOut.add(it.id) }
                    remoteKeyButton(device, key, action)
                })
                if (layout.model == RemoteModel.PANASONIC_HK9488) {
                    val channel = preferredPanasonicLightingSettings(device.actions)?.channel
                    selectedActionsInfo.text = "Panasonic HK9488 · ${channel?.let { "CH$it" } ?: "CH未設定"}"
                    selectedActionsInfo.tag = "lighting-current-channel"
                    if (remoteVoiceInput == null) {
                        val voice = button("音声で操作") { startRemoteVoiceInput() }
                            .apply { contentDescription = "スマホで音声入力" }
                        voiceButtons.add(voice); rowButtons.add(voice); actionList.addView(voice)
                    }
                    laidOut.addAll(lightingConfigurationActions(device).map { it.id })
                    addRemoteHelp((if (transmitSnapshot?.source == InfraredTransmitSource.PHONE)
                        "明るい・暗いは、短押しで1回、長押しで連続操作。離すと停止します。"
                        else "選択した送信元では1回ずつ操作します。長押しの連続送信は利用できません。") +
                        "おやすみ30分は、同じボタンで設定・解除を切り替えます。\n\nチャンネルの変更は「機器の登録・学習」の「接続・割り当て設定」から行えます。")
                    if (PANASONIC_LIGHTING_DAILY_OPERATIONS.any { it !in lightingBindings }) {
                        actionList.addView(text("未登録の位置は操作できません。「機器の登録・学習」でHK9488のボタンを登録してください。学習したボタンや別チャンネルのボタンは下の追加欄に残ります。", 12))
                    }
                } else {
                    addRemoteHelp((if (transmitSnapshot?.source == InfraredTransmitSource.PHONE)
                        "音量・チャンネル・方向キーは長押しで連続操作。離すと停止します。"
                        else "選択した送信元では1回ずつ操作します。長押しの連続送信は利用できません。") +
                        "\n\nマイクを押すとTVに話せます。音声入力中は同じボタンで取り消せます。")
                }
                if (laidOut.size < device.actions.size) actionList.addView(text("追加のボタン", 17, true))
            } else if (device.category == "テレビ" || remoteVoiceInput == null) {
                val label = when {
                    device.category != "テレビ" -> "音声で操作"
                    remoteVoiceInput != null -> "テレビに話す"
                    else -> "TVの音声入力"
                }
                val voice = button(label) {
                    startRemoteVoiceInput()
                }.apply { if (remoteVoiceInput == null) contentDescription = "スマホで音声入力" }
                voiceButtons.add(voice); rowButtons.add(voice); actionList.addView(voice)
            }
        }
        if (device != null) {
            val remaining = device.actions.filterNot { it.id in laidOut }
            if (isLearningScreen) remaining.forEach { action -> addManagedAction(device, action) }
            else if (device.category == "エアコン" && device.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id && remaining.isNotEmpty()) {
                val panel = column().apply { tag = "remote-saved-actions-panel"; visibility = View.GONE }
                val toggle = ui.quiet(button("保存した操作（${remaining.size}件）") {
                    cancelRepeatInteraction()
                    panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }).apply { tag = "remote-saved-actions-toggle" }
                rowButtons.add(toggle); actionList.addView(toggle); actionList.addView(panel)
                addGenericActionGrid(device, remaining, panel)
            } else addGenericActionGrid(device, remaining)
        }
        selectedActionsInfo.contentDescription = selectedActionsInfo.text
        updateEnabled()
    }

    private fun addRemoteHelp(instructions: String) {
        val panel = column().apply { tag = "remote-help-panel"; visibility = View.GONE }
        panel.addView(text(instructions, 13).apply { setTextColor(ui.colors.onSurfaceVariant) })
        val toggle = ui.quiet(button("使い方") {
            panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }).apply { tag = "remote-help-toggle" }
        rowButtons.add(toggle); actionList.addView(toggle); actionList.addView(panel)
    }

    private fun addManagedAction(device: IrRemoteDevice, action: IrRemoteAction) {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val labels = column()
        labels.addView(text(action.name, 16, true))
        val captureProblem = learnedToshibaCaptureProblem(device, action)
        val available = runCatching {
            require(captureProblem == null)
            prepareSelectedTransmission(action)
        }.isSuccess
        labels.addView(text(when {
            captureProblem != null -> "再学習が必要"
            available -> "${transmitSourceLabel()}送信可"
            else -> "送信条件を確認"
        }, 13).apply {
            setTextColor(ui.colors.onSurfaceVariant)
        })
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        val menu = ui.quiet(button("⋮") {}).apply {
            tag = "remote-action-menu:${action.id}"
            contentDescription = "${action.name}のメニュー"
            textSize = 22f; setPadding(0, 0, 0, 0)
            setOnClickListener { showActionMenu(this, device, action) }
        }
        row.addView(menu, LinearLayout.LayoutParams(dp(48), dp(48)))
        rowButtons.add(menu)
        actionList.addView(row)
    }

    private fun addGenericActionGrid(device: IrRemoteDevice, actions: List<IrRemoteAction>, parent: LinearLayout = actionList) {
        if (actions.isEmpty()) return
        val grid = column().apply { tag = "remote-action-grid" }
        parent.addView(grid)
        val fallbackWidth = minOf(resources.displayMetrics.widthPixels,
            (resources.configuration.screenWidthDp * resources.displayMetrics.density).toInt()) - dp(64)
        val availableWidth = actionList.width.takeIf { it > 0 } ?: fallbackWidth
        val shortWidth = (availableWidth - dp(8)) / 2
        val cloudOnlySendable = transmitSnapshot?.takeIf { !emitterAvailable && toshibaAcView?.natureCloudLinked == true }
            ?.let { operationApi(device).catalog(it).devices.singleOrNull { entry -> entry.id == device.id } }
            ?.actions.orEmpty().filter { it.canSend }.mapTo(mutableSetOf()) { it.id }
        val problems = mutableListOf<Pair<IrRemoteAction, String>>()
        var pending: LinearLayout? = null
        actions.forEach { action ->
            val cell = column()
            val captureProblem = learnedToshibaCaptureProblem(device, action)
            val usesCloudOnly = action.id in cloudOnlySendable
            val playbackProblem = if (usesCloudOnly) null else runCatching {
                require(captureProblem == null) { captureProblem.orEmpty() }
                prepareSelectedTransmission(action)
            }.exceptionOrNull()
            val label = learnedToshibaAcDisplayLabel(device, action) ?: action.name
            val send = button(label) { sendAction(action) }.apply {
                tag = "remote-action:${action.id}"
                contentDescription = device.name + "の" + label + "を${transmitSourceLabel()}から送信"
                minHeight = dp(56); minimumHeight = dp(56)
                setSingleLine(false); maxLines = Int.MAX_VALUE; ellipsize = null
            }
            cell.addView(send, LinearLayout.LayoutParams(-1, -2))
            if (supportsContinuousAction(action)) {
                bindContinuousButton(send, action)
                cell.addView(text("長押しで連続操作", 12))
            }
            sendButtons.add(send); rowButtons.add(send)
            if (usesCloudOnly) natureCloudSendButtons.add(send)
            if (captureProblem != null) unavailableModelButtons.add(send)
            if (action.signalSource == IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE &&
                identifyPanasonicLightingPreset(action.signal)?.operation?.isConfiguration == true) {
                cell.addView(text("照明のチャンネル設定", 12))
            }
            playbackProblem?.let { error ->
                problems.add(action to (captureProblem ?: error.message?.takeIf { it.isNotBlank() }
                    ?: "送信条件を確認できませんでした。"))
                val summary = if (captureProblem != null) "再学習が必要" else "送信条件を確認"
                cell.addView(text(summary, 13).apply {
                    tag = "remote-action-status:${action.id}"
                    gravity = Gravity.CENTER
                    setTextColor(ui.colors.onSurfaceVariant)
                    contentDescription = "${action.name}：$summary。下の「理由と対処を見る」で確認できます。"
                })
            }
            if (inspectPanasonicLightingCapture(action.signal)?.hasMixedCommands == true)
                cell.addView(text("異なる操作コードを含みます。取得内容を確認してください。", 12))
            val wide = send.paint.measureText(label) + dp(32) > shortWidth
            if (wide) {
                pending?.takeIf { it.childCount == 1 }?.addView(View(this),
                    LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(8) })
                pending = null
                grid.addView(cell, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            } else {
                val row = pending ?: LinearLayout(this).also {
                    grid.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
                    pending = it
                }
                row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (row.childCount > 0) marginStart = dp(8)
                })
                if (row.childCount == 2) pending = null
            }
        }
        // Keep the last short action at a column width, rather than stretching its button.
        pending?.takeIf { it.childCount == 1 }?.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(8) })
        if (problems.isNotEmpty()) {
            val details = ui.quiet(button("理由と対処を見る（${problems.size}件）") {
                val explanation = problems.groupBy({ it.second }, { it.first.name }).entries.joinToString("\n\n") { (reason, names) ->
                    "対象：${names.joinToString("、")}\n$reason"
                }
                AlertDialog.Builder(this).setTitle("ボタンの確認")
                    .setMessage("機器：${device.name}\n\n$explanation\n\n設定の確認や再学習は「機器の登録・学習」で行えます。")
                    .setPositiveButton("閉じる", null).show()
            }).apply {
                tag = "remote-action-problems"
                contentDescription = "確認が必要なボタン${problems.size}件の理由と対処を見る"
            }
            rowButtons.add(details)
            parent.addView(details, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
    }

    private fun showActionMenu(anchor: View, device: IrRemoteDevice, action: IrRemoteAction) {
        if (!isLearningScreen || busy || !storageAvailable) return
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "名前を変更")
            menu.add(0, 2, 1, "別の信号を追加学習")
            menu.add(0, 3, 2, "送信設定")
            menu.add(0, 4, 3, "信号の詳細")
            menu.add(0, 5, 4, "削除")
            setOnMenuItemClickListener { item ->
                if (busy || selectedDevice()?.id != device.id ||
                    runCatching { store.load().singleOrNull { it.id == device.id } == device }.getOrDefault(false).not())
                    return@setOnMenuItemClickListener true
                when (item.itemId) {
                    1 -> renameAction(device, action)
                    2 -> {
                        registrationMethod = RegistrationMethod.LEARN
                        renderRegistrationMethods()
                        captured = null; learningStep = 1
                        val base = action.name.take(40) + "（追加）"
                        var name = base; var suffix = 2
                        while (device.actions.any { it.name == name }) { name = "$base $suffix"; suffix++ }
                        actionName.setText(name)
                        updateEnabled()
                        learningCard?.let { bodyScroll?.smoothScrollTo(0, it.top) }
                        report("元の「${action.name}」は残し、新しい信号を別のボタンとして追加します。")
                    }
                    3 -> configureAction(device, action)
                    4 -> showActionDetails(action)
                    5 -> AlertDialog.Builder(this@InfraredRemotesActivity).setTitle("ボタンを削除")
                        .setMessage("「${action.name}」を削除しますか？")
                        .setNegativeButton("キャンセル", null).setPositiveButton("削除") { _, _ ->
                            if (persist(devices.map { if (it.id == device.id) it.copy(
                                    actions = it.actions.filterNot { saved -> saved.id == action.id },
                                    acSwingActionId = it.acSwingActionId?.takeUnless { id -> id == action.id }) else it })) renderActions()
                        }.show()
                }
                true
            }
            show()
        }
    }

    private fun renameAction(device: IrRemoteDevice, action: IrRemoteAction) {
        val name = edit("ボタン名", "変更するボタン名").apply { setText(action.name) }
        AlertDialog.Builder(this).setTitle("ボタン名").setView(name)
            .setNegativeButton("キャンセル", null).setPositiveButton("保存") { _, _ ->
                val value = name.text.toString().trim()
                if (value.isBlank() || device.actions.any { it.id != action.id && it.name == value }) {
                    report("重複しないボタン名を入力してください。", true); return@setPositiveButton
                }
                if (persist(devices.map { if (it.id == device.id) it.copy(actions = it.actions.map { old ->
                        if (old.id == action.id) old.copy(name = value) else old }) else it })) renderActions()
            }.show()
    }

    private fun showActionDetails(action: IrRemoteAction) {
        val playback = runCatching { prepareSelectedTransmission(action) }
        val detail = buildString {
            append(action.name).append("\n")
            append(if (action.signalSource == IrSignalSource.LEARNED) "学習した信号" else "互換信号")
            append(" · ").append(action.signal.frequencyKhz).append(" kHz\n")
            append(playback.fold({ "送信 ${it.frequencyKhz} kHz · " + if (action.playbackMode == IrPlaybackMode.SHORT_PRESS) "短押し" else "元の長さ" },
                { "選択した送信元では送信不可：${it.message.orEmpty()}" }))
            inspectPanasonicLightingCapture(action.signal)?.let { append("\n\n").append(it.description()) }
            append("\n\n元の周波数・波形は保持しています。家電の反応は操作して確認してください。")
        }
        AlertDialog.Builder(this).setTitle("信号の詳細").setMessage(detail).setPositiveButton("閉じる", null).show()
    }

    private fun configureAction(device: IrRemoteDevice, action: IrRemoteAction) {
        val supported = (30..80).filter { khz -> phoneCapabilities.carrierRangesHz.any { khz * 1000 in it } }
        val choices = (listOf<Int?>(null) + supported + listOfNotNull(action.transmitFrequencyKhz)).distinct()
        val labels = choices.map { khz ->
            if (khz == null) {
                if (action.signalSource != IrSignalSource.LEARNED) "自動（登録した互換信号の周波数）"
                else "自動（学習値／判別できた方式）"
            }
            else khz.toString() + " kHz" + when {
                khz !in supported -> "（選択した送信元は非対応）"
                else -> ""
            }
        }
        val frequency = Spinner(this).apply {
            adapter = adapter(labels)
            contentDescription = "送信周波数"
            setSelection(choices.indexOf(action.transmitFrequencyKhz).coerceAtLeast(0))
        }
        val short = CheckBox(this).apply {
            text = "短押しで送信（音量などの連続操作向け）"
            isChecked = action.playbackMode == IrPlaybackMode.SHORT_PRESS
        }
        val body = column().apply {
            setPadding(dp(20), 0, dp(20), 0)
            addView(text("元の信号は " + action.signal.frequencyKhz + " kHz です。元データを残したまま、送信する周波数と長さを変更できます。", 14))
            addView(text("自動では、判別できたSony方式は標準の40 kHzを使います。その他は学習値を使います。家電の反応を確認して調整してください。", 13))
            if (action.signalSource == IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE) {
                addView(text("公開実測に基づき生成した互換信号です。Remoで学習したデータではありません。この照明での動作は家電の反応で確認してください。", 13))
            } else if (action.signalSource == IrSignalSource.SONY_TV_COMPATIBLE) {
                addView(text("公開実測に基づくSONYテレビ互換信号です。通常は40 kHzで送信します。このテレビでの動作は操作ごとに反応を確認してください。", 13))
            } else if (action.signalSource == IrSignalSource.TOSHIBA_AC_COMPATIBLE) {
                addView(text("東芝G-Mシリーズの公開実測に基づく互換信号です。温度・モード・風量をまとめて送ります。元の長さと38 kHzを保って使い、実際の反応を確認してください。", 13))
            } else if (inspectPanasonicLightingCapture(action.signal) != null) {
                addView(text("Panasonic照明形式として解析できました。周波数の変更だけでは、受信波形や操作コードの問題は解消しません。互換信号を別ボタンとして登録する方法も利用できます。", 13))
            }
            inspectPanasonicLightingCapture(action.signal)?.let { capture ->
                addView(text(capture.description(), 13))
                if (capture.hasMixedCommands) addView(text("異なる操作コードの信号を含むため、内容と順序を保って送ります。意図したボタンか確認してください。", 13))
            }
            addView(frequency)
            addView(short)
        }
        AlertDialog.Builder(this).setTitle("「" + action.name + "」の送信設定").setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("キャンセル", null).setPositiveButton("保存") { _, _ ->
                val updated = action.copy(
                    playbackMode = if (short.isChecked) IrPlaybackMode.SHORT_PRESS else IrPlaybackMode.ORIGINAL,
                    transmitFrequencyKhz = choices[frequency.selectedItemPosition],
                )
                if (persist(devices.map { if (it.id == device.id)
                    it.copy(actions = it.actions.map { saved -> if (saved.id == action.id) updated else saved }) else it })) {
                    renderActions()
                    report("送信設定を保存しました。「リモコン操作」で家電の反応を確認してください。")
                }
            }.show()
    }

    private fun persist(updated: List<IrRemoteDevice>): Boolean = try {
        check(storageAvailable) { "保存データの読み込みエラーを解消してください。" }
        val removedAc = devices.filter { prior -> prior.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id &&
            updated.none { it.id == prior.id && it.category == "エアコン" && it.remoteModelId == prior.remoteModelId }
        }
        try {
            store.save(updated, expected = devices)
        } catch (conflict: InfraredRemoteStore.ConflictException) {
            captured = null
            if (isLearningScreen) {
                signalInfo.text = "登録内容が変更されました。必要な信号を再取得してください。"
                registrationDiagnosis.text = "最新の登録内容を表示しました。前の取得データは登録対象から外しています。"
            }
            devices = conflict.currentDevices
            selectedId = preferences.getString("selected_device_id", selectedId)
            renderDevices()
            throw IOException("別の画面で登録内容が変更されました。最新の内容を表示したので、もう一度操作してください。", conflict)
        }
        devices = updated
        var cleanupFailed = false
        removedAc.forEach { prior ->
            runCatching { toshibaAcStates.remove(prior.id) }.onFailure { cleanupFailed = true }
            runCatching { toshibaAcAuxStates.remove(prior.id) }.onFailure { cleanupFailed = true }
        }
        if (cleanupFailed) Toast.makeText(this, "機器の変更は保存しましたが、一部のエアコン設定を削除できませんでした。", Toast.LENGTH_LONG).show()
        true
    } catch (error: Exception) { report("登録を保存できません。" + error.message.orEmpty(), true); false }

    private fun <T> runRequest(
        message: String,
        work: () -> T,
        onFailure: (Throwable) -> Unit = { report(it.message ?: "操作に失敗しました。", true) },
        success: (T) -> Unit,
    ) {
        if (busy) return
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow((currentFocus ?: status).windowToken, 0)
        busy = true
        val generation = ++requestGeneration
        updateEnabled()
        report(message)
        requestFuture = worker.submit {
            val result = runCatching(work).onFailure { error ->
                if (error is RemoException && error.kind == RemoErrorKind.INVALID_RESPONSE) {
                    runCatching { diagnostics.recordFailure(error) }
                }
            }
            runOnUiThread {
                if (generation != requestGeneration || isDestroyed || isFinishing) return@runOnUiThread
                requestFuture = null
                busy = false
                waitingForSignal = false
                learningCancellation = null
                result.fold(success, onFailure)
                applyTransmitRefresh()
                updateEnabled()
            }
        }
    }

    private fun updateEnabled() {
        val inlineVoiceBusy = hasInlineVoiceWork()
        val lamiVoiceBusy = lamiVoiceRequest != null
        val canOperate = !busy && !inlineVoiceBusy && !lamiVoiceBusy && storageAvailable
        buttons.forEach {
            // Never temporarily disable the pressed control: doing so cancels Android's gesture.
            it.isEnabled = it === holdingButton || canOperate
        }
        deviceChoice.isEnabled = !busy && devices.isNotEmpty()
        sendButtons.forEach {
            it.isEnabled = it === holdingButton || canOperate &&
                (emitterAvailable || it in natureCloudSendButtons)
        }
        unavailableModelButtons.forEach { it.isEnabled = false }
        toshibaAcView?.let { view ->
            val localIrAvailable = toshibaAcLocalIrAvailable()
            view.setControlsEnabled(
                canOperate && toshibaAcStateReadable && (view.natureCloudLinked || localIrAvailable),
                localIrAvailable,
            )
        }
        lamiVoiceButton?.apply {
            text = if (lamiVoiceBusy) "取り消す" else LAMI_VOICE_LABEL
            contentDescription = if (lamiVoiceBusy) "LAMIへの音声入力を取り消す" else LAMI_VOICE_LABEL
            isEnabled = lamiVoiceBusy || canOperate && selectedDevice() != null && voiceRequestDeviceId == null
        }
        updateInlineVoiceControls()
        if (!isLearningScreen || !::saveButton.isInitialized) return
        host.isEnabled = !busy
        actionName.isEnabled = !busy
        deviceName.isEnabled = !busy && storageAvailable
        category.isEnabled = !busy && storageAvailable
        shortPress.isEnabled = !busy
        renameButton.isEnabled = !busy && storageAvailable && selectedDevice() != null
        deleteButton.isEnabled = renameButton.isEnabled
        val hasTarget = !busy && storageAvailable && selectedDevice() != null
        lightingConfigurationButton?.apply {
            val lighting = selectedDevice()?.takeIf { it.category == "照明" }
            visibility = if (lighting != null) View.VISIBLE else View.GONE
            isEnabled = hasTarget && lighting != null && lightingConfigurationActions(lighting).isNotEmpty()
        }
        val acLearningTarget = selectedDevice()?.category == "エアコン"
        acSettingLearningCard?.visibility = if (acLearningTarget) View.VISIBLE else View.GONE
        acSettingLearningButton.isEnabled = hasTarget && acLearningTarget
        registrationMethodChoice.isEnabled = hasTarget
        val learning = registrationMethod == RegistrationMethod.LEARN
        learningCard?.visibility = if (learning) View.VISIBLE else View.GONE
        learnButton.isEnabled = hasTarget && learning && host.text.toString().isNotBlank()
        cancelLearnButton.isEnabled = busy && waitingForSignal
        receiveDetailsButton.isEnabled = !busy && lastReceiveDetail != null
        saveButton.isEnabled = hasTarget && learning && captured != null
        compatibilityCard?.visibility = if (!learning && selectedDevice()?.category == "照明") View.VISIBLE else View.GONE
        compatibilityButton.isEnabled = hasTarget && !learning && selectedDevice()?.category == "照明" && emitterAvailable &&
            phoneCapabilities.carrierRangesHz.any { 36_000 in it || 38_000 in it }
        sonyCompatibilityCard?.visibility = if (!learning && selectedDevice()?.category == "テレビ") View.VISIBLE else View.GONE
        sonyCompatibilityButton.isEnabled = hasTarget && !learning && selectedDevice()?.category == "テレビ"
        toshibaAcCard?.visibility = if (!learning && selectedDevice()?.category == "エアコン") View.VISIBLE else View.GONE
        toshibaAcRegisterButton.isEnabled = hasTarget && !learning && selectedDevice()?.category == "エアコン"
        val swingTarget = selectedDevice()?.let { it.category == "エアコン" &&
            it.remoteModelId == RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id } == true
        toshibaSwingCard?.visibility = if (swingTarget) View.VISIBLE else View.GONE
        toshibaSwingChoice.isEnabled = hasTarget && swingTarget
        toshibaSwingAssign.isEnabled = hasTarget && swingTarget && toshibaSwingChoice.count > 1
        toshibaSwingRemove.isEnabled = hasTarget && swingTarget && selectedDevice()?.acSwingActionId != null
        tvTextConnectionCard?.visibility = if (selectedDevice()?.remoteModelId == RemoteModel.SONY_RMF_TX400J.id &&
            selectedDevice()?.category == "テレビ") View.VISIBLE else View.GONE
        tvTextConnectionButton.isEnabled = hasTarget && selectedDevice()?.remoteModelId == RemoteModel.SONY_RMF_TX400J.id
        atvPairingCard?.visibility = if (selectedDevice()?.category == "テレビ") View.VISIBLE else View.GONE
        atvPairingButton.isEnabled = hasTarget && selectedDevice()?.category == "テレビ"
        updateLearningFlow()
        exportButton.isEnabled = !busy && storageAvailable && devices.isNotEmpty()
        importButton.isEnabled = !busy && storageAvailable
    }

    private fun carrierFrequencyDescription(): String {
        if (!emitterAvailable) return phoneCapabilities.problem ?: "対応周波数を確認できません。"
        if (transmitSnapshot?.source == InfraredTransmitSource.NATURE_REMO)
            return "30〜80 kHz（Nature Remoへ送る信号の条件。家電の動作は未確認）"
        fun khz(hz: Int) = java.math.BigDecimal(hz).movePointLeft(3).stripTrailingZeros().toPlainString()
        val ranges = phoneCapabilities.carrierRangesHz.joinToString(" / ") {
            if (it.first == it.last) khz(it.first) else khz(it.first) + "〜" + khz(it.last)
        }
        return ranges + " kHz（Androidが報告した値）"
    }

    private fun exportFile() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "lami-infrared-remotes.json")
        }, EXPORT)
    }

    private fun importFile() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
        }, IMPORT)
    }

    @Deprecated("Platform callback retained for API 26 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VOICE_INPUT) {
            val deviceId = voiceRequestDeviceId
            val mode = voiceRequestMode
            voiceRequestDeviceId = null; voiceRequestMode = null
            updateEnabled()
            if (resultCode != RESULT_OK || deviceId == null || mode == null) {
                report("音声入力を終了しました。"); return
            }
            val words = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
            if (words.isNullOrEmpty()) { report("言葉を認識できませんでした。もう一度お試しください。"); return }
            pendingVoiceResult = Triple(words, deviceId, mode)
            window.decorView.post { consumePendingVoice() }
            return
        }
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            EXPORT -> {
                val json = try { InfraredRemoteJson.encode(devices) } catch (error: Exception) { report(error.message.orEmpty(), true); return }
                runRequest("ファイルに書き出し中…", {
                    checkNotNull(contentResolver.openOutputStream(uri, "wt")) { "ファイルを開けません。" }
                        .use { it.write(json.toByteArray(Charsets.UTF_8)) }
                }) { report("機器とボタンを書き出しました。") }
            }
            IMPORT -> runRequest("ファイルを読み込み中…", {
                val json = checkNotNull(contentResolver.openInputStream(uri)) { "ファイルを開けません。" }.use {
                    val bytes = it.readBytesLimited(512 * 1024)
                    bytes.toString(Charsets.UTF_8)
                }
                InfraredRemoteJson.decode(json)
            }) { imported ->
                val merged = runCatching { mergeImported(devices, imported) }
                merged.fold({ if (persist(it)) { selectedId = selectedId ?: devices.firstOrNull()?.id; renderDevices(); report("機器とボタンを取り込みました。") } },
                    { report(it.message.orEmpty(), true) })
            }
        }
    }

    private fun mergeImported(existing: List<IrRemoteDevice>, imported: List<IrRemoteDevice>): List<IrRemoteDevice> =
        mergeImportedRemoteDevices(existing, imported)

    private fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            require(output.size() + count <= limit) { "取り込みファイルが大きすぎます（上限512 KiB）。" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun report(message: String, error: Boolean = false) {
        errorToast?.cancel()
        errorToast = null
        status.text = message
        status.contentDescription = message
        status.setTextColor(if (error) ui.colors.error else ui.colors.onSurface)
        if (!isLearningScreen) {
            operationStatusHide?.let { window.decorView.removeCallbacks(it) }
            backgroundForOperationStatus(error)
            status.visibility = if (!hasInlineVoiceWork() && !inlineStatusShown && message.isNotBlank()) View.VISIBLE else View.INVISIBLE
            val hide = object : Runnable {
                override fun run() {
                    if (!isDestroyed && (busy || holdingButton != null || lamiVoiceRequest != null))
                        window.decorView.postDelayed(this, 500)
                    else { status.visibility = View.INVISIBLE; operationStatusHide = null }
                }
            }
            operationStatusHide = hide
            window.decorView.postDelayed(hide, noticeDuration(error))
        }
        if (isLearningScreen && error && hasWindowFocus() && !isFinishing && !isDestroyed) {
            errorToast = Toast.makeText(this, message, Toast.LENGTH_LONG).also { it.show() }
        }
    }

    private fun backgroundForOperationStatus(error: Boolean) {
        status.background = GradientDrawable().apply {
            setColor(if (error) ui.colors.errorContainer else ui.colors.surfaceContainer)
            cornerRadius = dp(12).toFloat()
        }
        status.setTextColor(if (error) ui.colors.onErrorContainer else ui.colors.onSurface)
    }

    private fun noticeDuration(error: Boolean): Long {
        val duration = if (error) 7_000 else 3_000
        val accessibility = getSystemService(ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return if (Build.VERSION.SDK_INT >= 29 && accessibility != null)
            maxOf(duration, accessibility.getRecommendedTimeoutMillis(duration,
                AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS)).toLong()
        else duration.toLong()
    }

    private fun clearOperationNotices() {
        operationStatusHide?.let { window.decorView.removeCallbacks(it) }
        inlineStatusHide?.let { window.decorView.removeCallbacks(it) }
        operationStatusHide = null; inlineStatusHide = null
        inlineStatusShown = false
        if (!isLearningScreen && ::status.isInitialized) status.visibility = View.INVISIBLE
        if (::inlineVoiceStatus.isInitialized) inlineVoiceStatus.visibility = View.INVISIBLE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        voiceRequestDeviceId?.let { outState.putString("voice_request_device_id", it) }
        voiceRequestMode?.let { outState.putString("voice_request_mode", it) }
        outState.putString("device_id", selectedId)
        if (isLearningScreen) {
            outState.putString("registration_method", registrationMethod.name)
            outState.putString("host", host.text.toString())
            outState.putString("action_name", actionName.text.toString())
            outState.putBoolean("short_press", shortPress.isChecked)
            captured?.let { outState.putString("signal", it.toJson()) }
        }
        outState.putInt("learning_ui_step", learningStep)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        operationResumed = true
        refreshTransmitRoute()
        if (hasResumed && !busy) {
            try {
                val updated = store.load()
                val nextId = preferences.getString("selected_device_id", null)
                    ?.takeIf { id -> updated.any { it.id == id } } ?: updated.firstOrNull()?.id
                val changed = updated != devices || selectedId != nextId
                storageAvailable = true
                if (changed) {
                    devices = updated
                    selectedId = nextId
                    captured = null
                    if (isLearningScreen) {
                        signalInfo.text = "登録する信号をRemoから取得してください。"
                        registrationDiagnosis.text = "取得した信号の保存・送信可否をここに表示します。"
                    }
                    renderDevices()
                } else if (toshibaAcView?.let { view ->
                    selectedDevice()?.let(::toshibaAcNatureCloudLinked) != view.natureCloudLinked
                } == true) {
                    renderActions()
                } else {
                    selectedDevice()?.let(::refreshToshibaAcState)
                    updateEnabled()
                }
            } catch (error: Exception) {
                storageAvailable = false
                report("保存データを読み込めません。元データは保持しています。" + error.message.orEmpty(), true)
                updateEnabled()
            }
        }
        applyTransmitRefresh()
        hasResumed = true
        window.decorView.post { consumePendingVoice() }
        window.decorView.post { consumeInlineVoicePermission() }
        window.decorView.post { resumeLamiVoiceInput() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        inlineVoiceFocused = hasFocus
        if (!hasFocus) {
            cancelRepeatInteraction()
            // Permission UI may temporarily take focus. Its explicit continuation is retained;
            // an already running voice session always stops immediately.
            if (inlineVoiceSession?.isBusy == true) cancelInlineVoice()
            val voice = lamiVoiceRequest
            if (voice != null && voice.started && voice.dialog == null && voice.afterDialog == null) cancelLamiVoice()
        } else {
            consumeChatPermissionOperation()
            consumePendingVoice()
            consumeInlineVoicePermission()
            resumeLamiVoiceInput()
        }
    }

    override fun onPause() {
        operationResumed = false
        inlineVoiceFocused = false
        if (inlineVoiceSession?.isBusy == true) cancelInlineVoice()
        if (lamiVoiceRequest !== lamiVoicePermissionRequest) cancelLamiVoice()
        pendingConfirmedAction = null
        pendingVoiceResult = null
        pendingChatPermissionOperation = null
        chatPermissionDialog?.dismiss()
        chatPermissionDialog = null
        cancelRepeatInteraction()
        super.onPause()
    }

    override fun onStop() {
        cancelLamiVoice()
        cancelInlineVoice()
        cancelRepeatInteraction()
        cancelSignalReception("画面を離れたため、受信待ちを中止しました。")
        super.onStop()
    }

    override fun onDestroy() {
        cancelLamiVoice()
        lamiVoicePermissionRequest = null
        cancelInlineVoice()
        inlineVoiceSession?.close()
        preferences.unregisterOnSharedPreferenceChangeListener(inlinePreferenceListener)
        inlineConnectionPreferences.unregisterOnSharedPreferenceChangeListener(inlinePreferenceListener)
        cancelRepeatInteraction()
        cancelSignalReception()
        clearOperationNotices()
        errorToast?.cancel()
        errorToast = null
        if (::holdController.isInitialized) holdController.close()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == LAMI_REMOTE_MIC_PERMISSION) {
            val request = lamiVoicePermissionRequest
            lamiVoicePermissionRequest = null
            if (request == null || lamiVoiceRequest !== request) return
            val index = permissions.indexOf(Manifest.permission.RECORD_AUDIO)
            if (results.getOrNull(index) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                resumeLamiVoiceInput()
            } else {
                cancelLamiVoice()
                report("LAMIに話すにはマイクの許可が必要です。", true)
            }
            return
        }
        if (requestCode != INLINE_TV_MIC_PERMISSION) return
        val id = inlinePermissionDeviceId ?: return
        inlinePermissionDeviceId = null
        val index = permissions.indexOf(Manifest.permission.RECORD_AUDIO)
        val granted = index >= 0 && results.getOrNull(index) == PackageManager.PERMISSION_GRANTED && inlineVoicePermission()
        if (granted && inlineVoiceTargetMatches(id)) {
            inlinePermissionReadyDeviceId = id
            consumeInlineVoicePermission()
        } else {
            controlCoordinator.endExclusiveSession(voiceSessionOwner)
            inlinePermissionReadyDeviceId = null
            inlineVoiceExpectedId = null
            inlineVoiceExpectedConnection = null
            showInlineVoiceStatus("マイクの利用が許可されていません。音声入力をもう一度押して設定を確認してください。", true)
        }
        updateEnabled()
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

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun adapter(items: List<String>) = ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
        setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
    }
    private fun edit(hintText: String, description: String) = EditText(this).apply {
        id = View.generateViewId()
        hint = hintText
        contentDescription = description
        setSingleLine(true)
        ui.styleField(this)
    }
    private fun text(value: String, size: Int = 14, bold: Boolean = false) = ui.text(value, size, bold)
    private fun button(label: String, action: () -> Unit) = ui.button(label, action).also { buttons.add(it) }
    private fun card(parent: LinearLayout, title: String, populate: (LinearLayout) -> Unit): LinearLayout =
        ui.card(parent, title, populate)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private enum class RegistrationMethod { COMPATIBLE, LEARN }
    private data class RegistrationMethodItem(val method: RegistrationMethod) {
        override fun toString() = when (method) {
            RegistrationMethod.COMPATIBLE -> "対応リモコンから登録（Remo不要）"
            RegistrationMethod.LEARN -> "Remoで学習して登録"
        }
    }
    private data class DeviceChoiceItem(val deviceId: String?, val label: String) {
        override fun toString() = label
    }
    companion object {
        private const val EXTRA_SCREEN = "io.github.ninbyo02.lami.infrared.SCREEN"
        private const val EXTRA_OFFER_CHAT_PERMISSION = "io.github.ninbyo02.lami.infrared.OFFER_CHAT_PERMISSION"
        private const val EXTRA_OPERATION_DEVICE_ID = "io.github.ninbyo02.lami.infrared.OPERATION_DEVICE_ID"
        private const val SCREEN_LEARNING = "learning"

        fun operationIntent(context: Context, offerChatPermission: Boolean = false, deviceId: String? = null): Intent = RemoteUiStyle.inherit(
            Intent(context, InfraredRemotesActivity::class.java).putExtra(EXTRA_OFFER_CHAT_PERMISSION, offerChatPermission)
                .putExtra(EXTRA_OPERATION_DEVICE_ID, deviceId), context,
        )

        fun learningIntent(context: Context): Intent = RemoteUiStyle.inherit(Intent(context, InfraredRemotesActivity::class.java)
            .putExtra(EXTRA_SCREEN, SCREEN_LEARNING), context)

        private const val EXPORT = 501
        private const val IMPORT = 502
        private const val VOICE_INPUT = 503
        private const val INLINE_TV_MIC_PERMISSION = 505
        private const val LAMI_REMOTE_MIC_PERMISSION = 506
        private const val LAMI_VOICE_LABEL = "LAMIに話す"
        private const val HOLD_TARGET_CHANGED = "登録内容か対象が変わったため、連続送信を中止しました。"
        private const val VOICE_COMMAND = "command"
        private const val VOICE_TV_TEXT = "tv_text"
        private val CATEGORIES = listOf("テレビ", "照明", "エアコン", "扇風機", "オーディオ", "その他")
    }
}
