package io.github.ninbyo02.lami.sesame

import java.util.Locale
import java.util.UUID

internal enum class SesameLockState {
    LOCKED,
    UNLOCKED,
    MOVED,
    UNKNOWN,
}

internal enum class SesameAction(val command: Int) {
    LOCK(82),
    UNLOCK(83),
}

internal data class SesameSnapshot(
    val lockState: SesameLockState,
    val batteryPercent: Int?,
    val batteryVoltage: Double?,
    val observedAtMs: Long?,
    val receivedAtMs: Long,
    val wifiConnected: Boolean? = null,
    val serverDateMs: Long? = null,
) {
    val serverClockOffsetMs: Long?
        get() = serverDateMs
            ?.takeIf { it >= 0 && receivedAtMs >= 0 }
            ?.minus(receivedAtMs)
            ?.takeIf { it in -MAX_CLOCK_SKEW_MS..MAX_CLOCK_SKEW_MS }

    /** The HTTPS Date header corroborates a recent observation when the handset clock is slow. */
    fun observationTime(nowMs: Long): Long? {
        if (receivedAtMs !in 0L..nowMs) return null
        val observed = observedAtMs?.takeIf { it >= 0 } ?: return null
        val date = serverDateMs?.takeIf { serverClockOffsetMs != null }
        return observed.takeIf {
            if (date == null) it <= nowMs
            else it - date < 1_000L && it - nowMs <= MAX_CLOCK_SKEW_MS
        }
    }

    fun isCurrent(nowMs: Long): Boolean = isFresh(nowMs) && observationTime(nowMs) != null

    /** A fetched cloud shadow is fresh only when its device timestamp is also recent. */
    fun isFresh(nowMs: Long, maxAgeMs: Long = 60_000): Boolean {
        if (nowMs < 0 || maxAgeMs < 0) return false
        fun isRecent(value: Long): Boolean {
            if (value < 0) return false
            return if (value > nowMs) value - nowMs <= MAX_CLOCK_SKEW_MS
                else nowMs - value <= maxAgeMs
        }
        return observedAtMs?.let(::isRecent) == true && isRecent(receivedAtMs)
    }

    private companion object {
        const val MAX_CLOCK_SKEW_MS = 5_000L
    }
}

internal data class SesameRegistration(
    val name: String,
    val deviceId: String,
    val revision: String,
    val canOperate: Boolean,
)

/** Credentials remain inside the Android integration and never belong in tool results. */
internal class SesameConfig(
    val name: String,
    val deviceId: String,
    val apiKey: String,
    val secretKey: String = "",
    val revision: String = UUID.randomUUID().toString(),
) {
    fun registration(): SesameRegistration = SesameRegistration(
        name = name.trim(),
        deviceId = normalizeSesameDeviceId(deviceId) ?: deviceId.trim(),
        revision = revision,
        canOperate = secretKey.trim().matches(SESAME_SECRET_PATTERN),
    )

    override fun toString(): String = "SesameConfig(credentials=<redacted>)"
}

internal interface SesameConfigStore {
    fun load(): SesameConfig?
    fun save(config: SesameConfig)
    fun clear()
}

internal interface SesameApi {
    suspend fun getStatus(config: SesameConfig): SesameSnapshot

    /** HTTP acceptance only. Callers must independently confirm the resulting device state. */
    suspend fun sendCommand(config: SesameConfig, action: SesameAction)
}

/** Does not retain a cause, URL, response body, or request headers containing credentials. */
internal class SesameApiException(val userMessage: String) : Exception(userMessage)

private val SESAME_UUID_PATTERN =
    Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private val SESAME_SECRET_PATTERN = Regex("[0-9a-fA-F]{32}")

internal fun normalizeSesameDeviceId(value: String): String? =
    value.trim().takeIf { it.matches(SESAME_UUID_PATTERN) }?.uppercase(Locale.ROOT)

internal fun validateSesameConfig(config: SesameConfig): String? {
    if (config.name.trim().isEmpty() || config.name.trim().length > 80 ||
        config.name.any { it.isISOControl() }) {
        return "セサミの名前は改行を含まない1〜80文字で入力してください。"
    }
    if (normalizeSesameDeviceId(config.deviceId) == null) {
        return "セサミ本体のUUIDを正しい形式で入力してください。"
    }
    val apiKey = config.apiKey.trim()
    if (apiKey.isEmpty() || apiKey.length > 512 || apiKey.any { it.code !in 0x21..0x7e }) {
        return "APIキーを確認してください。空白や改行は含められません。"
    }
    val secret = config.secretKey.trim()
    if (secret.isNotEmpty() && !secret.matches(SESAME_SECRET_PATTERN)) {
        return "シークレットキーは32桁の16進数で入力してください。状態確認だけなら空欄にできます。"
    }
    if (config.revision.isBlank() || config.revision.length > 128 ||
        config.revision.any { it.isISOControl() }) {
        return "セサミの登録情報を保存し直してください。"
    }
    return null
}
