package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettings
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun NatureRemoSettingsSection() {
    val settingsContext = LocalContext.current.applicationContext
    val transmitPrefs = remember(settingsContext) {
        settingsContext.getSharedPreferences(InfraredTransmitSettingsStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
    }
    var transmitRevision by remember(transmitPrefs) { mutableIntStateOf(0) }
    var transmission by remember(transmitPrefs) { mutableStateOf<Result<InfraredTransmitSettings>?>(null) }
    DisposableEffect(transmitPrefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> transmitRevision++ }
        transmitPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { transmitPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(transmitPrefs, transmitRevision) {
        transmission = withContext(Dispatchers.IO) { runCatching { InfraredTransmitSettingsStore(transmitPrefs).load() } }
    }

    val saved = transmission?.getOrNull()
    val sourceSummary = when {
        transmission?.isFailure == true -> "送信元の設定を確認"
        saved == null -> null
        saved.source == InfraredTransmitSource.NATURE_REMO && saved.remoHost.isBlank() -> "Nature Remoの接続先を設定"
        else -> "使用中：${saved.source.label()}"
    }
    var open by rememberSaveable { mutableStateOf(false) }
    Card {
        SettingsNavRowItem(
            headline = "送信元・接続設定",
            supporting = sourceSummary,
            leadingIcon = Icons.Filled.SwapHoriz,
            onClick = { open = true },
            testTag = "nature-remo-settings-entry",
        )
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("送信元・接続設定") },
            text = {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("nature-remo-settings"),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    InfraredTransmitSettingsSection(settingsContext = settingsContext)
                    NatureCloudAcDeviceSettings(settingsContext)
                    LocalRemoteDeviceSettings(settingsContext, saved)
                }
            },
            confirmButton = {
                TextButton(onClick = { open = false }, modifier = Modifier.testTag("nature-remo-settings-close")) {
                    Text("閉じる")
                }
            },
        )
    }
}

@Composable
private fun LocalRemoteDeviceSettings(context: Context, transmission: InfraredTransmitSettings?) {
    val devicePrefs = remember(context) {
        context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
    }
    var revision by remember(devicePrefs) { mutableIntStateOf(0) }
    var state by remember(devicePrefs) { mutableStateOf<Result<List<IrRemoteDevice>>?>(null) }
    DisposableEffect(devicePrefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        devicePrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { devicePrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(devicePrefs, revision) {
        state = withContext(Dispatchers.IO) {
            runCatching {
                InfraredRemoteStore(devicePrefs).load().filter { device ->
                    device.actions.isNotEmpty() && !supportsNatureCloudAcSetup(device)
                }
            }
        }
    }

    val devices = state?.getOrNull().orEmpty()
    if (state?.isFailure == true) {
        Text("登録済みリモコンを読み込めませんでした。", color = MaterialTheme.colorScheme.error)
    } else if (devices.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("登録済みの赤外線リモコン", style = MaterialTheme.typography.titleSmall)
            devices.forEach { device ->
                val route = when {
                    transmission == null -> "送信元を確認"
                    transmission.source == InfraredTransmitSource.PHONE -> transmission.source.label()
                    transmission.remoHost.isBlank() -> "Remoの接続先を設定"
                    else -> "Nature Remo（LAN）"
                }
                Card(Modifier.fillMaxWidth()) {
                    ListItem(
                        headlineContent = { Text(device.name) },
                        supportingContent = { Text(route) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.testTag("nature-remo-local-device-${device.id}"),
                    )
                }
            }
        }
    }
}
