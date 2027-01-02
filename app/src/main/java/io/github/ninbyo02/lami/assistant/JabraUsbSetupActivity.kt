package io.github.ninbyo02.lami.assistant

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.Handler
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Explicit opt-in UI for the verified Jabra USB button bridge. */
class JabraUsbSetupActivity : Activity() {
    private val usbManager by lazy { getSystemService(UsbManager::class.java) }
    private lateinit var status: TextView
    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button
    private var device: UsbDevice? = null
    private var permissionPending = false
    private var receiverRegistered = false
    private val handler = Handler(android.os.Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            if (!isDestroyed) {
                updateStatus(if (permissionPending) "Waiting for USB permission"
                    else JabraUsbButtonService.statusText)
                handler.postDelayed(this, 1000)
            }
        }
    }
    private val permissionAction get() = "$packageName.JABRA_USB_PERMISSION"
    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != permissionAction) return
            val target = device ?: return
            permissionPending = false
            if (usbManager.hasPermission(target)) startButtons()
            else updateStatus("USB permission denied")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AssistantPackagePolicy.enabled(packageName, io.github.ninbyo02.lami.BuildConfig.DEBUG)) {
            finish()
            return
        }
        val spacing = (24 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(spacing, spacing, spacing, spacing)
        }
        layout.addView(ImageView(this).apply {
            setImageDrawable(packageManager.getApplicationIcon(applicationInfo))
            contentDescription = "LAMI"
        }, LinearLayout.LayoutParams(spacing * 3, spacing * 3))
        layout.addView(TextView(this).apply {
            text = "Jabra Evolve2 40 SE"
            textSize = 24f
            gravity = Gravity.CENTER
        })
        status = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, spacing, 0, spacing)
        }
        layout.addView(status)
        layout.addView(TextView(this).apply {
            text = "対応機種：Jabra Evolve2 40 SE。USB利用を許可し、待機を開始すると中央ボタンまたは音量−の長押しで呼び出せます。音楽・通話中は通常の操作を優先します。"
        })
        connectButton = Button(this).apply {
            text = "ボタン待機を開始"
            setOnClickListener { connect() }
        }
        layout.addView(connectButton)
        disconnectButton = Button(this).apply {
            text = "ボタン待機を停止"
            setOnClickListener {
                startService(Intent(this@JabraUsbSetupActivity, JabraUsbButtonService::class.java)
                    .setAction(JabraUsbButtonService.ACTION_STOP))
                updateStatus("Stopping")
            }
        }
        layout.addView(disconnectButton)
        setContentView(layout)
        updateStatus(JabraUsbButtonService.statusText)
        registerReceiver(permissionReceiver, IntentFilter(permissionAction), RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    private fun connect() {
        if (!AssistantSystemSettings.isSelected(this)) {
            updateStatus("先に標準アシスタントにLAMIを設定してください")
            AssistantSystemSettings.open(this)
            return
        }
        val target = usbManager.deviceList.values.firstOrNull {
            isJabraAssistDevice(it.vendorId, it.productId)
        } ?: run {
            updateStatus("Jabra not connected")
            return
        }
        device = target
        if (usbManager.hasPermission(target)) startButtons()
        else {
            permissionPending = true
            updateStatus("Waiting for USB permission")
            usbManager.requestPermission(
                target,
                PendingIntent.getBroadcast(this, 1,
                    Intent(permissionAction).setPackage(packageName),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        }
    }

    private fun startButtons() {
        startForegroundService(Intent(this, JabraUsbButtonService::class.java)
            .setAction(JabraUsbButtonService.ACTION_START))
        updateStatus("Connecting")
    }

    private fun updateStatus(value: String) {
        val target = usbManager.deviceList.values.firstOrNull {
            isJabraAssistDevice(it.vendorId, it.productId)
        }
        val usbStatus = if (target == null) "USB未接続" else
            "USB接続済み：${target.productName ?: "Jabra"}"
        val buttonStatus = when (value) {
            "Connected" -> "ボタン待機中"
            "Connecting" -> "ボタン待機を開始しています"
            JabraUsbButtonService.STATUS_PAUSED_FOR_AUDIO -> "音声モードが戻るまでボタン待機を一時停止中"
            "Stopping" -> "ボタン待機を停止しています"
            "Waiting for USB permission" -> "USB利用許可を待っています"
            "USB permission denied" -> "USB利用が許可されませんでした"
            "Jabra not connected", "Disconnected" -> "ボタン待機は停止中"
            else -> value
        }
        val centerStatus = if (value.startsWith("Connected")) {
            if (JabraUsbButtonService.centerMusicReserved) "\n中央ボタン：音楽操作"
            else "\n中央ボタン：LAMI起動"
        } else ""
        status.text = "$usbStatus\n$buttonStatus$centerStatus"
        val waiting = value.startsWith("Connected") || value == "Connecting" ||
            value == JabraUsbButtonService.STATUS_PAUSED_FOR_AUDIO
        connectButton.isEnabled = target != null && !waiting && !permissionPending
        disconnectButton.isEnabled = waiting || value == "Stopping"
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
        handler.removeCallbacks(refresh)
        if (receiverRegistered) unregisterReceiver(permissionReceiver)
        super.onDestroy()
    }
}
