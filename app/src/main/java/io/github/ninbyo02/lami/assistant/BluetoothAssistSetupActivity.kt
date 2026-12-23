package io.github.ninbyo02.lami.assistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsetsController
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class BluetoothAssistSetupActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var pairingStatus: TextView
    private lateinit var profileStatus: TextView
    private lateinit var pairingGuidance: TextView
    private lateinit var pairingButton: Button
    private lateinit var permissionButton: Button
    private lateinit var toggle: Switch
    private lateinit var duration: Spinner
    private var updating = false
    private var notificationDenied = false
    private var confirmationDialog: AlertDialog? = null
    private val preferences by lazy { getSharedPreferences("bluetooth_standby", MODE_PRIVATE) }
    private val refresh = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AssistantPackagePolicy.enabled(packageName, io.github.ninbyo02.lami.BuildConfig.DEBUG)) {
            finish()
            return
        }
        val light = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        window.decorView.windowInsetsController?.setSystemBarsAppearance(
            if (light) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS else 0,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        val space = (24 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(space, space * 2, space, space)
        }
        layout.addView(ImageView(this).apply {
            setImageDrawable(packageManager.getApplicationIcon(applicationInfo))
            contentDescription = "LAMI"
        }, LinearLayout.LayoutParams(space * 3, space * 3).apply { gravity = Gravity.CENTER_HORIZONTAL })
        layout.addView(TextView(this).apply {
            text = "Bluetooth待機"
            textSize = 24f
            gravity = Gravity.CENTER
            setPadding(0, space, 0, space)
        })
        layout.addView(TextView(this).apply {
            text = "Pioneer SE-MS7BT"
            textSize = 16f
            gravity = Gravity.CENTER
        })
        pairingStatus = TextView(this).apply {
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, space / 2, 0, 0)
        }
        layout.addView(pairingStatus)
        profileStatus = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
        }
        layout.addView(profileStatus)
        pairingGuidance = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
        }
        layout.addView(pairingGuidance)
        permissionButton = Button(this).apply {
            text = "ペアリング状態の確認を許可"
            setOnClickListener { requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 52) }
        }
        layout.addView(permissionButton)
        pairingButton = Button(this).apply {
            setOnClickListener { PioneerBluetoothConnection.openSettings(this@BluetoothAssistSetupActivity) }
        }
        layout.addView(pairingButton)
        layout.addView(Button(this).apply {
            text = "マイク確認"
            setOnClickListener { PioneerBluetoothConnection.openMicrophoneCheck(this@BluetoothAssistSetupActivity) }
        })
        layout.addView(TextView(this).apply {
            text = "待機をオンにすると確認音が鳴り、再生ボタンの短押しで音声入力の確認画面を開きます。ボタン待機中のウェイクワードは本体マイクで検出します。確認後は設定したマイクで音声を認識し、自動送信します。音楽・通話・1分以上の切断時は待機を終了します。"
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, space, 0, 0)
        })
        status = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, space, 0, space)
        }
        status.minimumHeight = space * 4
        layout.addView(status, LinearLayout.LayoutParams(-1, -2))
        layout.addView(TextView(this).apply { text = "待機時間"; textSize = 16f })
        duration = Spinner(this).apply {
            adapter = ArrayAdapter(this@BluetoothAssistSetupActivity,
                android.R.layout.simple_spinner_dropdown_item, listOf("5分", "30分", "1時間"))
            val selected = preferences.getInt("minutes", BluetoothStandbyWindow.DEFAULT_MINUTES)
            setSelection(BluetoothStandbyWindow.durations.indexOf(selected).takeIf { it >= 0 } ?: 1)
        }
        layout.addView(duration, LinearLayout.LayoutParams(-1, space * 2))
        toggle = Switch(this).apply {
            text = "Bluetooth待機"
            textSize = 18f
            setPadding(0, space, 0, space)
            setOnCheckedChangeListener { _, checked ->
                if (!updating) {
                    if (checked) {
                        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 51)
                            update()
                        } else startStandby()
                    } else stopService(Intent(this@BluetoothAssistSetupActivity,
                        BluetoothAssistStandbyService::class.java))
                }
            }
        }
        layout.addView(toggle)
        layout.addView(Button(this).apply {
            text = "音声入力を開始"
            setOnClickListener {
                if (isAssistantInputUnlocked(this@BluetoothAssistSetupActivity)) {
                    AssistantLauncher.launchAssist(this@BluetoothAssistSetupActivity)
                }
            }
        })
        setContentView(ScrollView(this).apply { addView(layout) })
        update()
        showRequestedConfirmation(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::status.isInitialized) showRequestedConfirmation(intent)
    }

    private fun showRequestedConfirmation(intent: Intent) {
        if (!intent.getBooleanExtra(EXTRA_CONFIRM_VOICE_INPUT, false)) return
        intent.removeExtra(EXTRA_CONFIRM_VOICE_INPUT)
        showVoiceInputConfirmation()
    }

    private fun showVoiceInputConfirmation() {
        if (!isAssistantInputUnlocked(this) || confirmationDialog?.isShowing == true) return
        confirmationDialog = AlertDialog.Builder(this)
            .setTitle("音声入力を開始しますか？")
            .setMessage("開始するとマイクで音声を認識し、認識結果を自動送信します。")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("開始") { _, _ ->
                if (isAssistantInputUnlocked(this)) AssistantLauncher.launchAssist(this)
            }
            .show()
    }

    private fun startStandby() {
        if (!AssistantSystemSettings.isSelected(this)) {
            AssistantSystemSettings.open(this)
            update()
            return
        }
        notificationDenied = false
        val minutes = BluetoothStandbyWindow.durations[duration.selectedItemPosition]
        preferences.edit().putInt("minutes", minutes).apply()
        startForegroundService(Intent(this, BluetoothAssistStandbyService::class.java)
            .setAction(BluetoothAssistStandbyService.ACTION_START)
            .putExtra(BluetoothAssistStandbyService.EXTRA_MINUTES, minutes))
    }

    private fun update() {
        val connection = PioneerBluetoothConnection.read(this)
        pairingStatus.text = connection.pairing.label
        profileStatus.text = connection.connectionLabel
        pairingGuidance.text = connection.guidance.orEmpty()
        pairingGuidance.visibility = if (connection.guidance != null) View.VISIBLE else View.GONE
        permissionButton.visibility = if (connection.pairing == PioneerPairingState.PERMISSION_REQUIRED) View.VISIBLE else View.GONE
        pairingButton.text = connection.settingsAction
        updating = true
        toggle.isChecked = BluetoothAssistStandbyService.standbyRunning
        toggle.isEnabled = BluetoothAssistStandbyService.standbyRunning || connection.mediaConnected
        duration.isEnabled = !BluetoothAssistStandbyService.standbyRunning
        val seconds = BluetoothAssistStandbyService.remainingMillis / 1000
        status.text = (if (notificationDenied && !BluetoothAssistStandbyService.standbyRunning)
            "待機通知が許可されていません" else BluetoothAssistStandbyService.statusText) +
            if (BluetoothAssistStandbyService.standbyRunning) "\n残り ${seconds / 60}分${seconds % 60}秒" else ""
        updating = false
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 51) {
            notificationDenied = grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED
            if (!notificationDenied) startStandby()
            update()
        } else if (requestCode == 52) {
            if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "近くのデバイスの許可はAndroidのアプリ設定から変更できます", Toast.LENGTH_LONG).show()
            }
            update()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onDestroy() {
        confirmationDialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal const val EXTRA_CONFIRM_VOICE_INPUT = "confirm_voice_input"
    }
}
