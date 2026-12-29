package io.github.ninbyo02.lami.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.provider.Settings
import android.widget.Toast

internal enum class PioneerPairingState(val label: String) {
    PAIRED("ペアリング済み"),
    UNPAIRED("未ペアリング"),
    BLUETOOTH_OFF("Bluetoothがオフです"),
    PERMISSION_REQUIRED("ペアリング状態の確認に許可が必要です"),
    UNAVAILABLE("Bluetoothを利用できません"),
    UNKNOWN("ペアリング状態を取得できません"),
}

internal data class PioneerBluetoothStatus(
    val pairing: PioneerPairingState,
    val mediaConnected: Boolean = false,
    val microphoneConnected: Boolean = false,
) {
    val connectionLabel: String
        get() = "音声出力 ${if (mediaConnected) "接続済み" else "未接続"} / 通話音声 ${if (microphoneConnected) "接続済み" else "未接続"}"

    val settingsAction: String
        get() = when {
            pairing == PioneerPairingState.PAIRED && mediaConnected && microphoneConnected -> "Bluetooth設定"
            pairing == PioneerPairingState.PAIRED -> "接続設定"
            else -> "ペアリング・接続"
        }

    val guidance: String?
        get() = when {
            pairing == PioneerPairingState.UNPAIRED -> "ヘッドセットをペアリングモードにし、Bluetooth設定でSE-MS7BTを選択してください。"
            pairing == PioneerPairingState.BLUETOOTH_OFF -> "Bluetooth設定でBluetoothをオンにしてください。"
            pairing == PioneerPairingState.PAIRED && !mediaConnected && !microphoneConnected ->
                "ヘッドセットの電源を入れ、Bluetooth設定でSE-MS7BTに接続してください。"
            pairing == PioneerPairingState.PAIRED && !microphoneConnected -> "Bluetooth設定でSE-MS7BTの通話音声を有効にしてください。"
            pairing == PioneerPairingState.PAIRED && !mediaConnected -> "Bluetooth設定でSE-MS7BTのメディア音声を有効にしてください。"
            else -> null
        }
}

internal object PioneerBluetoothConnection {
    const val DEVICE_NAME = "SE-MS7BT"
    private val addressPattern = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")

    fun isPioneerName(name: String?): Boolean = name?.contains(DEVICE_NAME, ignoreCase = true) == true

    fun mediaOutputs(audio: AudioManager): List<AudioDeviceInfo> = runCatching {
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && isPioneerName(it.productName.toString())
        }
    }.getOrDefault(emptyList())

    fun mediaOutput(audio: AudioManager): AudioDeviceInfo? = mediaOutputs(audio).firstOrNull()

    fun communicationOutput(audio: AudioManager, media: AudioDeviceInfo): AudioDeviceInfo? = runCatching {
        selectScoDevice(audio.availableCommunicationDevices, knownAddress(media.address), allowUnidentified = true)
    }.getOrNull()

    fun microphoneInput(audio: AudioManager, communication: AudioDeviceInfo): AudioDeviceInfo? = runCatching {
        selectScoDevice(audio.getDevices(AudioManager.GET_DEVICES_INPUTS).toList(),
            knownAddress(communication.address), allowUnidentified = true)
    }.getOrNull()

    /** Audio ports can be recreated when Android switches between A2DP and SCO. */
    fun sameMediaDevice(first: AudioDeviceInfo, second: AudioDeviceInfo): Boolean {
        val firstAddress = knownAddress(first.address)
        val secondAddress = knownAddress(second.address)
        return if (firstAddress != null && secondAddress != null) firstAddress == secondAddress
        else first.id == second.id || first.productName.toString().equals(second.productName.toString(), ignoreCase = true)
    }

    internal fun selectScoDevice(
        devices: List<AudioDeviceInfo>,
        referenceAddress: String?,
        allowUnidentified: Boolean,
    ): AudioDeviceInfo? {
        val candidates = devices.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val address = knownAddress(referenceAddress)
        if (address != null) {
            candidates.firstOrNull { knownAddress(it.address) == address }?.let { return it }
        }
        // Some devices report a generic SCO port name/address. Only use an
        // unidentified port if there is a single, unambiguous candidate.
        val compatible = candidates.filter { candidate ->
            val candidateAddress = knownAddress(candidate.address)
            address == null || candidateAddress == null || candidateAddress == address
        }
        return compatible.singleOrNull { isPioneerName(it.productName.toString()) }
            ?: compatible.singleOrNull()?.takeIf { (allowUnidentified || isPioneerName(it.productName.toString())) && candidates.size == 1 }
    }

    @SuppressLint("MissingPermission") // Nearby devices is checked before reading any Bluetooth bonds.
    fun read(context: Context): PioneerBluetoothStatus {
        val audio = context.getSystemService(AudioManager::class.java)
        val media = audio?.let(::mediaOutput)
        val adapter = runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
        var bondedAddress: String? = null
        val pairing = when {
            adapter == null -> PioneerPairingState.UNAVAILABLE
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ->
                PioneerPairingState.PERMISSION_REQUIRED
            else -> try {
                if (!adapter.isEnabled) PioneerPairingState.BLUETOOTH_OFF
                else {
                    val mediaAddress = knownAddress(media?.address)
                    val devices = adapter.bondedDevices
                    val paired = devices.firstOrNull { mediaAddress != null && knownAddress(it.address) == mediaAddress }
                        ?: devices.firstOrNull { isPioneerName(it.name) }
                    bondedAddress = knownAddress(paired?.address)
                    if (paired != null) PioneerPairingState.PAIRED else PioneerPairingState.UNPAIRED
                }
            } catch (_: RuntimeException) {
                PioneerPairingState.UNKNOWN
            }
        }
        val communication = runCatching {
            selectScoDevice(audio?.availableCommunicationDevices.orEmpty(), knownAddress(media?.address) ?: bondedAddress,
                allowUnidentified = media != null)
        }.getOrNull()
        return PioneerBluetoothStatus(pairing, media != null, communication != null)
    }

    /** Android owns Bluetooth audio-profile pairing and reconnect on supported OS versions. */
    fun openSettings(context: Context) {
        if (!tryStart(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) &&
            !tryStart(context, Intent(Settings.ACTION_SETTINGS))) {
            Toast.makeText(context, "端末のBluetooth設定を開いてください", Toast.LENGTH_LONG).show()
        }
    }

    fun openMicrophoneCheck(context: Context) {
        if (!tryStart(context, Intent(context, BluetoothMicSetupActivity::class.java))) {
            Toast.makeText(context, "マイク確認を開けませんでした。アプリを更新してください。", Toast.LENGTH_LONG).show()
        }
    }

    private fun tryStart(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun knownAddress(value: String?): String? = value?.uppercase()?.takeIf {
        it.matches(addressPattern) && it != "00:00:00:00:00:00" && it != "02:00:00:00:00:00"
    }
}
