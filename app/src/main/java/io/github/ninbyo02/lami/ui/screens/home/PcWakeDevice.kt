package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.github.ninbyo02.lami.laya.*
import io.github.ninbyo02.lami.memory.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** A separate, opt-in, single LAN PC registration. Never derived from a model or server URL. */
internal data class PcWakeRegistration(val name: String, val mac: String, val revision: String) {
    fun proposal(raw: String): LayaDeviceProposal? =
        if (!isPcWakeCommand(raw) || normalizePcMac(mac) != mac || revision.isBlank()) null
        else LayaDeviceProposal(raw, LayaDeviceCapability.PC_WAKE,
            LayaDeviceTarget(LayaDeviceKind.PC, "registered-pc", revision))
}

internal fun normalizePcMac(value: String): String? {
    val mac = value.trim().uppercase(Locale.ROOT).replace('-', ':')
    if (!Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}").matches(mac)) return null
    val bytes = mac.split(':').map { it.toInt(16) }
    if (bytes.all { it == 0 } || bytes[0] and 1 != 0) return null
    return mac
}

internal fun pcWakePacket(mac: String): ByteArray? {
    val address = normalizePcMac(mac)?.split(':')?.map { it.toInt(16).toByte() } ?: return null
    return ByteArray(102) { index -> if (index < 6) 0xff.toByte() else address[(index - 6) % 6] }
}

internal class PcWakeStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("laya_pc_wake", Context.MODE_PRIVATE)
    fun read(): PcWakeRegistration? = synchronized(lock) {
        val name = prefs.getString("name", null) ?: return@synchronized null
        val mac = normalizePcMac(prefs.getString("mac", null).orEmpty()) ?: return@synchronized null
        val revision = prefs.getString("revision", null)?.takeIf(String::isNotBlank) ?: return@synchronized null
        PcWakeRegistration(name, mac, revision)
    }
    fun register(name: String, mac: String): Boolean = synchronized(lock) {
        val label = name.trim()
        val normalized = normalizePcMac(mac) ?: return@synchronized false
        if (label.length !in 1..48 || label.any { it.isISOControl() }) return@synchronized false
        prefs.edit().putString("name", label).putString("mac", normalized)
            .putString("revision", UUID.randomUUID().toString()).commit()
    }
    fun clear(): Boolean = synchronized(lock) { prefs.edit().clear().commit() }

    /** Keep configuration replacement/revocation serialized with the one-shot dispatch. */
    fun dispatch(raw: String, expected: PcWakeRegistration, isCurrent: () -> Boolean,
        send: (ByteArray, () -> Boolean) -> PcWakeOutcome): PcWakeOutcome = synchronized(lock) {
        val proposal = expected.proposal(raw) ?: return@synchronized PcWakeOutcome.STALE
        val current = { read()?.takeIf { it == expected }?.proposal(raw) }
        val valid = { LayaDeviceGate.allowsDirect(proposal, current(), isCurrent) }
        if (!valid()) return@synchronized PcWakeOutcome.STALE
        val packet = pcWakePacket(expected.mac) ?: return@synchronized PcWakeOutcome.STALE
        send(packet, valid)
    }

    companion object { private val lock = Any() }
}

internal enum class PcWakeOutcome { SENT, NO_WIFI, STALE, FAILED }

/** No DNS, arbitrary IP/port, cellular, VPN, retries, shutdown, or remote model. */
internal fun sendPcWakeOnWifi(context: Context, packet: ByteArray, valid: () -> Boolean): PcWakeOutcome {
    if (!valid()) return PcWakeOutcome.STALE
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return PcWakeOutcome.NO_WIFI
    val network = manager.activeNetwork ?: return PcWakeOutcome.NO_WIFI
    val caps = manager.getNetworkCapabilities(network) ?: return PcWakeOutcome.NO_WIFI
    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        return PcWakeOutcome.NO_WIFI
    return try {
        DatagramSocket().use { socket ->
            network.bindSocket(socket)
            socket.broadcast = true
            // Recheck ownership, registration and selected Wi-Fi immediately before a single send.
            if (!valid() || manager.activeNetwork != network) return PcWakeOutcome.STALE
            val fresh = manager.getNetworkCapabilities(network)
            if (fresh?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true ||
                fresh.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return PcWakeOutcome.NO_WIFI
            socket.send(DatagramPacket(packet, packet.size, InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1)), 9))
            PcWakeOutcome.SENT
        }
    } catch (_: Exception) { PcWakeOutcome.FAILED }
}

internal fun pcWakeReply(outcome: PcWakeOutcome, name: String): String = when (outcome) {
    PcWakeOutcome.SENT -> "「$name」に起動信号を1回送信しました。PCが起動したかどうかは未確認です。"
    PcWakeOutcome.NO_WIFI -> "Wi-Fiのローカルネットワークに接続してください。起動信号は送信していません。"
    PcWakeOutcome.STALE -> "PCの登録または依頼が変わったため、起動信号は送信していません。"
    PcWakeOutcome.FAILED -> "PCの起動信号の送信結果を確認できませんでした。自動再送はしていません。"
}

internal sealed interface LayaLocalDeviceCommand {
    data class Phone(val command: DeviceFlashlightCommand) : LayaLocalDeviceCommand
    data class WakePc(val raw: String) : LayaLocalDeviceCommand
    data class ManageMemory(val draft: IntentMemoryDraft) : LayaLocalDeviceCommand
    data class ReviewContext(val reply: String) : LayaLocalDeviceCommand
    data class ReviewMemory(val raw: String, val voice: Boolean, val review: IntentMemoryReview) : LayaLocalDeviceCommand
}

internal fun layaLocalDeviceCommand(raw: String): LayaLocalDeviceCommand? =
    deviceFlashlightCommand(raw)?.let { LayaLocalDeviceCommand.Phone(it) }
        ?: if (isPcWakeCommand(raw)) LayaLocalDeviceCommand.WakePc(raw) else null

internal fun intentMemoryRevision(context: Context, target: IntentMemoryTarget): String? = when (target) {
    IntentMemoryTarget.PC_WAKE -> PcWakeStore(context).read()?.revision
    IntentMemoryTarget.PHONE_LED_ON, IntentMemoryTarget.PHONE_LED_OFF -> INTENT_MEMORY_PHONE_REVISION
}

/** Canonical operation parser wins. Learned expressions only get a local, no-send review. */
internal fun personalDeviceCommand(context: Context, raw: String, voice: Boolean,
    working: IntentWorkingContext? = null, turn: IntentWorkingContext.Turn? = null): LayaLocalDeviceCommand? {
    layaLocalDeviceCommand(raw)?.let { return it }
    if (LayaIntentResolver.unsupportedCompoundRead(raw))
        return LayaLocalDeviceCommand.ReviewContext("複合依頼の全操作を確認できません。予定・推論状態を別々の明示指示で確認してください。操作はしていません。")
    val manager = AndroidMemoryManager.get(context)
    val revision: (IntentMemoryTarget) -> String? = { intentMemoryRevision(context, it) }
    manager.draft(raw, INTENT_MEMORY_LOCAL_PROFILE, revision)?.let { return LayaLocalDeviceCommand.ManageMemory(it) }
    // Deictic commands always require current working evidence, even if an old exact
    // voice correction happens to contain the same words. A durable record is not context.
    val reply = working?.contextualReview(turn, raw, revision) ?: unsupportedIntentContext(raw)
    if (reply != null) return LayaLocalDeviceCommand.ReviewContext(reply)
    return manager.review(raw, voice, INTENT_MEMORY_LOCAL_PROFILE, revision)?.let {
        LayaLocalDeviceCommand.ReviewMemory(raw, voice, it)
    }
}

internal val LayaLocalDeviceCommand.privateMemoryReview: Boolean get() =
    this is LayaLocalDeviceCommand.ReviewMemory || this is LayaLocalDeviceCommand.ManageMemory ||
        this is LayaLocalDeviceCommand.ReviewContext

internal const val INTENT_MEMORY_HISTORY_PROMPT = "個人記憶の意図確認（端末内）"


internal suspend fun runLayaLocalDevice(
    context: Context, command: LayaLocalDeviceCommand, classify: suspend (String) -> LayaDecision?,
    onMemoryDraft: ((IntentMemoryDraft) -> Unit)? = null,
    onPhoneObservation: ((PhoneLedObservation) -> Unit)? = null,
    isCurrent: () -> Boolean,
): String? = when (command) {
    is LayaLocalDeviceCommand.ManageMemory -> if (!isCurrent()) null else {
        if (command.draft == IntentMemoryDraft.Rejected)
            "個人記憶の候補を作れませんでした。記憶設定で対象・重複・登録状態を確認してください。操作はしていません。"
        else if (onMemoryDraft == null)
            "個人記憶の変更はチャット入力欄または記憶設定で内容を確認してください。保存も機器操作もしていません。"
        else {
            onMemoryDraft(command.draft)
            "個人記憶の変更候補を用意しました。確認画面で承認するまで保存しません。機器操作はしていません。"
        }
    }
    is LayaLocalDeviceCommand.ReviewContext -> if (isCurrent()) command.reply else null
    is LayaLocalDeviceCommand.ReviewMemory -> {
        if (!isCurrent()) null else {
            val current = AndroidMemoryManager.get(context).review(command.raw, command.voice, INTENT_MEMORY_LOCAL_PROFILE) {
                intentMemoryRevision(context, it)
            }
            if (!isCurrent()) null
            else if (current != null && current == command.review) current.reply()
            else IntentMemoryReview.AmbiguousOrStale.reply()
        }
    }
    is LayaLocalDeviceCommand.Phone -> {
        var dispatch: FlashlightDispatch? = null
        val reply = runDeviceFlashlight(command.command, classify, isCurrent) {
            setDeviceFlashlight(context, it).also { receipt -> dispatch = receipt }.reply
        }
        if (reply != null && onPhoneObservation != null) dispatch?.let {
            observeDispatchedFlashlight(it, command.command.enabled, isCurrent)?.let(onPhoneObservation)
        }
        reply
    }
    is LayaLocalDeviceCommand.WakePc -> {
        if (!isCurrent()) null
        else {
            val store = PcWakeStore(context)
            val registration = store.read()
            if (registration == null) "サーバー設定の「PC起動（Wake-on-LAN）」で対象PCを登録してください。起動信号は送信していません。"
            else {
                val owner = currentCoroutineContext()[Job]
                // Do not discard a send receipt because cancellation happened after the packet.
                // The original job and conversation are checked again before the actual send.
                val outcome = withContext(NonCancellable) {
                    withContext(Dispatchers.IO) {
                        store.dispatch(command.raw, registration, { owner?.isActive != false && isCurrent() }) { packet, valid ->
                            sendPcWakeOnWifi(context, packet, valid)
                        }
                    }
                }
                pcWakeReply(outcome, registration.name)
            }
        }
    }
}
