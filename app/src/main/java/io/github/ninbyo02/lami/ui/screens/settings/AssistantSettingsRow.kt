package io.github.ninbyo02.lami.ui.screens.settings

import android.Manifest
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.ninbyo02.lami.assistant.AssistantSystemSettings
import io.github.ninbyo02.lami.assistant.BluetoothAssistSetupActivity
import io.github.ninbyo02.lami.assistant.JabraUsbSetupActivity
import io.github.ninbyo02.lami.assistant.PioneerBluetoothConnection
import io.github.ninbyo02.lami.assistant.PioneerPairingState
import kotlinx.coroutines.delay

@Composable
internal fun AssistantSettingsRow() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var selected by remember { mutableStateOf(AssistantSystemSettings.isSelected(context)) }
    var showManualSelection by rememberSaveable { mutableStateOf(false) }
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        selected = AssistantSystemSettings.isSelected(context)
        showManualSelection = !selected
    }
    fun openAndroidSettings() {
        if (!AssistantSystemSettings.openSettings { settingsLauncher.launch(it) }) {
            Toast.makeText(context, "端末の設定からデジタルアシスタントアプリを開いてください", Toast.LENGTH_LONG).show()
        }
    }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) selected = AssistantSystemSettings.isSelected(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Column {
        if (selected) {
            SettingsActionRowItem(
                headline = "標準アシスタント設定済み",
                supporting = "LAMIが選択されています",
                leadingIcon = Icons.Filled.Mic,
                modifier = Modifier.testTag("assistant-settings"),
                action = {
                    Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                },
                onRowClick = null,
            )
            HorizontalDivider(Modifier.padding(horizontal = 12.dp))
            SettingsNavRowItem(
                headline = "画面アクセスの設定",
                supporting = "Androidで画面のテキストとスクリーンショットの利用を許可",
                leadingIcon = Icons.Filled.Visibility,
                testTag = "assistant-screen-access-settings",
                onClick = ::openAndroidSettings,
            )
        } else {
            SettingsNavRowItem(
                headline = "標準アシスタントに設定",
                supporting = "確認画面でLAMIを選択します",
                leadingIcon = Icons.Filled.Mic,
                testTag = "assistant-settings",
                onClick = {
                    if (!AssistantSystemSettings.requestSelection(context) { settingsLauncher.launch(it) }) {
                        Toast.makeText(context, "端末の設定から標準のアシスタントを選択してください", Toast.LENGTH_LONG).show()
                    }
                },
            )
            if (showManualSelection) {
                SettingsNavRowItem(
                    headline = "Androidの設定から選択",
                    supporting = null,
                    leadingIcon = Icons.Filled.Mic,
                    testTag = "assistant-manual-settings",
                    onClick = ::openAndroidSettings,
                )
            }
        }
    }
}

@Composable
internal fun BluetoothHeadsetSettingsRow() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var status by remember(context) { mutableStateOf(PioneerBluetoothConnection.read(context)) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status = PioneerBluetoothConnection.read(context)
        if (!granted) Toast.makeText(context, "近くのデバイスの許可はAndroidのアプリ設定から変更できます", Toast.LENGTH_LONG).show()
    }
    // Refresh from Android while Settings is visible, including when returning
    // from the system pairing screen or when either audio profile reconnects.
    LaunchedEffect(context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                status = PioneerBluetoothConnection.read(context)
                delay(1_000)
            }
        }
    }
    Column {
        SettingsNavRowItem(
            headline = "ヘッドセットから呼び出す（Bluetooth）",
            supporting = "Pioneer SE-MS7BT",
            leadingIcon = Icons.Filled.Bluetooth,
            testTag = "bluetooth-assistant-settings",
            onClick = { context.startActivity(Intent(context, BluetoothAssistSetupActivity::class.java)) },
        )
        Column(modifier = Modifier.padding(start = 50.dp, end = 12.dp, bottom = 4.dp)) {
            Text(
                text = status.pairing.label,
                color = if (status.pairing == PioneerPairingState.PAIRED) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("bluetooth-pairing-status"),
            )
            Text(status.connectionLabel, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("bluetooth-profile-status"))
            if (status.pairing == PioneerPairingState.PERMISSION_REQUIRED) {
                TextButton(onClick = { permission.launch(Manifest.permission.BLUETOOTH_CONNECT) }) {
                    Text("状態確認を許可")
                }
            } else {
                status.guidance?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            Row {
                TextButton(onClick = { PioneerBluetoothConnection.openSettings(context) },
                    modifier = Modifier.testTag("bluetooth-pair-or-connect")) {
                    Text(status.settingsAction)
                }
                TextButton(onClick = { PioneerBluetoothConnection.openMicrophoneCheck(context) },
                    modifier = Modifier.testTag("bluetooth-microphone-check")) {
                    Text("マイク確認")
                }
            }
        }
    }
}

@Composable
internal fun UsbHeadsetSettingsRow() {
    val context = LocalContext.current
    SettingsNavRowItem(
        headline = "ヘッドセットから呼び出す（USB）",
        supporting = "Jabra Evolve2 40 SE・接続と許可後に有効",
        leadingIcon = Icons.Filled.Usb,
        testTag = "usb-assistant-settings",
        onClick = { context.startActivity(Intent(context, JabraUsbSetupActivity::class.java)) },
    )
}
