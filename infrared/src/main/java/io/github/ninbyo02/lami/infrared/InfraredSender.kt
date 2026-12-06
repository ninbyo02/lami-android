package io.github.ninbyo02.lami.infrared

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.ConsumerIrManager
import io.github.ninbyo02.remotest.RemoSignal
import java.io.IOException
import java.util.Collections

data class PhoneIrCapabilities(
    val hasEmitter: Boolean,
    val carrierRangesHz: List<IntRange>,
    val problem: String? = null,
)

class PhoneIrException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Sends from the phone's built-in emitter. Learning and short-press selection belong to callers.
 * [send] blocks until Android finishes transmitting; invoke it on a worker thread.
 */
class PhoneInfraredSender(context: Context) {
    private val context = context.applicationContext ?: context

    fun capabilities(): PhoneIrCapabilities = try {
        readCapabilities(context.getSystemService(ConsumerIrManager::class.java))
    } catch (error: RuntimeException) {
        PhoneIrCapabilities(false, emptyList(), capabilityProblem(error))
    }

    @Throws(PhoneIrException::class)
    fun send(signal: RemoSignal) {
        try {
            val manager = context.getSystemService(ConsumerIrManager::class.java)
            val plan = preparePhoneIrTransmission(signal, readCapabilities(manager))
            // preparePhoneIrTransmission rejects an absent emitter before reaching this point.
            val emitter = manager ?: throw PhoneIrException(NO_EMITTER)
            emitter.transmit(plan.carrierFrequencyHz, plan.patternMicroseconds.toIntArray())
        } catch (error: PhoneIrException) {
            throw error
        } catch (error: SecurityException) {
            throw PhoneIrException(PERMISSION_PROBLEM, error)
        } catch (error: UnsupportedOperationException) {
            throw PhoneIrException(NO_EMITTER, error)
        } catch (error: IllegalArgumentException) {
            throw PhoneIrException("スマホがこの赤外線信号を受け付けませんでした。周波数と信号の長さを確認してください。", error)
        } catch (error: RuntimeException) {
            throw PhoneIrException("スマホの赤外線送信でエラーが発生しました。端末の赤外線機能を確認してください。", error)
        }
    }

    private fun readCapabilities(manager: ConsumerIrManager?): PhoneIrCapabilities {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_CONSUMER_IR) ||
            manager == null || !manager.hasIrEmitter()
        ) {
            return PhoneIrCapabilities(false, emptyList(), NO_EMITTER)
        }
        return try {
            val ranges = manager.carrierFrequencies
            if (ranges.isNullOrEmpty() || ranges.any { it.minFrequency <= 0 || it.maxFrequency < it.minFrequency }) {
                PhoneIrCapabilities(true, emptyList(), UNKNOWN_FREQUENCIES)
            } else {
                PhoneIrCapabilities(true, ranges.map { it.minFrequency..it.maxFrequency })
            }
        } catch (error: RuntimeException) {
            PhoneIrCapabilities(true, emptyList(), capabilityProblem(error))
        }
    }

    private fun capabilityProblem(error: RuntimeException): String = when (error) {
        is SecurityException -> PERMISSION_PROBLEM
        is UnsupportedOperationException -> NO_EMITTER
        else -> "スマホの赤外線機能を確認できませんでした。端末の赤外線機能を確認してください。"
    }

    private companion object {
        const val NO_EMITTER = "このスマホには、アプリから利用できる赤外線送信機能がありません。"
        const val PERMISSION_PROBLEM = "赤外線送信の権限がアプリに付与されていません。"
        const val UNKNOWN_FREQUENCIES = "スマホの対応する赤外線周波数を取得できませんでした。"
    }
}

/** A defensive snapshot: neither validation nor Android transmission changes the saved waveform. */
internal data class PhoneIrTransmission(
    val carrierFrequencyHz: Int,
    val patternMicroseconds: List<Int>,
    val durationMicroseconds: Long,
)

/**
 * Android takes hertz and positive alternating ON/OFF intervals in microseconds.
 * Internal zero-duration intervals are losslessly folded into the adjacent same-phase runs.
 * Their original phase matters: deleting a single zero would invert every following interval.
 * No positive interval is removed or repaired, including suspicious capture overflow marks.
 * https://developer.android.com/reference/android/hardware/ConsumerIrManager#transmit(int,int[])
 */
@Throws(PhoneIrException::class)
internal fun preparePhoneIrTransmission(
    signal: RemoSignal,
    capabilities: PhoneIrCapabilities,
): PhoneIrTransmission {
    if (!capabilities.hasEmitter) {
        throw PhoneIrException(capabilities.problem ?: "このスマホには、アプリから利用できる赤外線送信機能がありません。")
    }
    if (capabilities.problem != null) throw PhoneIrException(capabilities.problem)
    if (capabilities.carrierRangesHz.isEmpty() ||
        capabilities.carrierRangesHz.any { it.first <= 0 || it.isEmpty() }
    ) {
        throw PhoneIrException("スマホの対応する赤外線周波数を取得できませんでした。")
    }

    val carrierHz = signal.frequencyKhz * 1_000
    if (capabilities.carrierRangesHz.none { carrierHz in it }) {
        throw PhoneIrException("このスマホは、学習した信号の周波数（${signal.frequencyKhz} kHz）に対応していません。")
    }

    val captured = ArrayList(signal.data)
    if (captured.isEmpty()) throw PhoneIrException("送信する赤外線信号がありません。")
    if (captured.first() == 0 || captured.last() == 0 || captured.any { it < 0 }) {
        throw PhoneIrException("信号の先頭・末尾に 0、または負の時間区間が含まれるため、スマホから直接送信できません。Remo でもう一度学習してください。")
    }
    val pattern = ArrayList<Int>(captured.size)
    var previousPhase = -1
    captured.forEachIndexed { index, interval ->
        if (interval == 0) return@forEachIndexed
        val phase = index % 2
        if (previousPhase == phase) {
            val combined = pattern.last().toLong() + interval.toLong()
            if (combined > Int.MAX_VALUE) {
                throw PhoneIrException("信号の時間区間が長すぎるため、スマホから直接送信できません。2 秒未満になるよう、元のリモコンを短く押して学習してください。")
            }
            pattern[pattern.lastIndex] = combined.toInt()
        } else {
            pattern.add(interval)
            previousPhase = phase
        }
    }
    val duration = pattern.sumOf { it.toLong() }
    if (duration >= 2_000_000L) {
        throw PhoneIrException("信号が長いため、スマホから直接送信できません。2 秒未満になるよう、元のリモコンを短く押して学習してください。")
    }
    return PhoneIrTransmission(carrierHz, Collections.unmodifiableList(pattern), duration)
}
