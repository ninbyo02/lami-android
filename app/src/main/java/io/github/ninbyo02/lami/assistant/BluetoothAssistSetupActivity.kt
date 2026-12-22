package io.github.ninbyo02.lami.assistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowInsetsController
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView

class BluetoothAssistSetupActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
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
            text = "対応機種：Pioneer SE-MS7BT\n待機をオンにすると確認音が鳴り、再生ボタンの短押しで音声入力の確認画面を開きます。音声入力を開始すると認識結果を自動送信します。通知からもこの画面を開けます。音楽・通話・切断時は待機を終了します。"
            textSize = 16f
            gravity = Gravity.CENTER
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
            setOnClickListener { AssistantLauncher.launchAssist(this@BluetoothAssistSetupActivity) }
        })
        if (io.github.ninbyo02.lami.BuildConfig.DEBUG) {
            layout.addView(Button(this).apply {
                text = "マイク確認"
                setOnClickListener {
                    startActivity(Intent().setClassName(packageName,
                        "io.github.ninbyo02.lami.assistant.BluetoothMicSetupActivity"))
                }
            })
        }
        setContentView(ScrollView(this).apply { addView(layout) })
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
            .setPositiveButton("開始") { _, _ -> AssistantLauncher.launchAssist(this) }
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
        updating = true
        toggle.isChecked = BluetoothAssistStandbyService.standbyRunning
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
