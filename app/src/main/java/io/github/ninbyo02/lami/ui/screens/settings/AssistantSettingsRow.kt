package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Intent
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Usb
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ninbyo02.lami.assistant.AssistantSystemSettings
import io.github.ninbyo02.lami.assistant.BluetoothAssistSetupActivity
import io.github.ninbyo02.lami.assistant.JabraUsbSetupActivity

@Composable
internal fun AssistantSettingsRow() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var selected by remember { mutableStateOf(AssistantSystemSettings.isSelected(context)) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) selected = AssistantSystemSettings.isSelected(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    SettingsNavRowItem(
        headline = "標準アシスタントに設定",
        supporting = if (selected) "LAMIが選択されています" else "Androidの設定でLAMIを選択します",
        leadingIcon = Icons.Filled.Mic,
        testTag = "assistant-settings",
        onClick = {
            if (!AssistantSystemSettings.open(context)) {
                Toast.makeText(context, "端末の設定から標準のアシスタントを選択してください", Toast.LENGTH_LONG).show()
            }
        },
    )
}

@Composable
internal fun BluetoothHeadsetSettingsRow() {
    val context = LocalContext.current
    SettingsNavRowItem(
        headline = "ヘッドセットから呼び出す（Bluetooth）",
        supporting = "Pioneer SE-MS7BT・開始操作で有効（5〜60分）",
        leadingIcon = Icons.Filled.Bluetooth,
        testTag = "bluetooth-assistant-settings",
        onClick = { context.startActivity(Intent(context, BluetoothAssistSetupActivity::class.java)) },
    )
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
