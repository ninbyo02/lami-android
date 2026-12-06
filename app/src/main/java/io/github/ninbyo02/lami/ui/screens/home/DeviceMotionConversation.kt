package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.ninbyo02.lami.skills.motion.AccelerationSample
import io.github.ninbyo02.lami.skills.motion.DeviceAccelerationSource
import io.github.ninbyo02.lami.skills.motion.DeviceLevelMeterOptions
import io.github.ninbyo02.lami.skills.motion.DeviceLevelCenterTracker
import io.github.ninbyo02.lami.skills.motion.LEVEL_CENTER_ARRIVAL
import io.github.ninbyo02.lami.skills.motion.DeviceMotionReading
import io.github.ninbyo02.lami.skills.motion.DeviceMotionRequest
import io.github.ninbyo02.lami.skills.motion.DeviceStability
import io.github.ninbyo02.lami.skills.motion.analyzeDeviceMotion
import io.github.ninbyo02.lami.skills.motion.requestedLevelMeterIntervalSeconds
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DeviceMotionMessagePorts(
    val user: suspend (Int, String) -> Unit,
    val start: suspend (Int, String) -> Int,
    val finish: suspend (Int, String) -> Unit,
    val speak: suspend (Int, String, () -> Boolean) -> Boolean,
    val stopSpeech: () -> Unit = {},
    val speechBusy: () -> Boolean = { false },
)

internal data class DeviceMotionSession(
    val request: DeviceMotionRequest,
    val reading: DeviceMotionReading? = null,
    val remainingSeconds: Int? = when (request) { DeviceMotionRequest.METER -> null; DeviceMotionRequest.GUIDE -> 30; else -> 3 },
    val elapsedSeconds: Long = 0,
    val centered: Boolean = false,
)

/** Sensor ownership is independent of the model/backend. Every terminal path unregisters it. */
internal class DeviceMotionConversation(
    private val scope: CoroutineScope,
    private val newSource: () -> DeviceAccelerationSource,
    private val messages: DeviceMotionMessagePorts,
    private val displayRotation: () -> Int,
    private val foreground: () -> Boolean,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) : AutoCloseable {
    var pending by mutableStateOf<DeviceMotionSession?>(null)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    var meterOptions by mutableStateOf(DeviceLevelMeterOptions())
        private set
    val active: Boolean get() = pending != null
    private var source: DeviceAccelerationSource? = null
    private var stopReason: String? = null
    private var closed = false

    fun submit(chatId: Int, prompt: String, request: DeviceMotionRequest): Boolean {
        if (closed || active || !foreground()) return false
        if (request == DeviceMotionRequest.METER) requestedLevelMeterIntervalSeconds(prompt)?.let { setSpeechInterval(it) }
        stopReason = null
        failure = null
        pending = DeviceMotionSession(request)
        scope.launch {
            var rowId: Int? = null
            var reading: DeviceMotionReading? = null
            var outcome = "測定を完了できませんでした。もう一度試してください。"
            var speakResult = false
            var startedAt: Long? = null
            var lastReadingAt: Long? = null
            val samples = ArrayDeque<AccelerationSample>()
            try {
                withContext(NonCancellable) {
                    messages.user(chatId, prompt)
                    rowId = messages.start(chatId, when (request) {
                        DeviceMotionRequest.METER -> "水平器モードを開始します。調整中は${meterOptions.speechIntervalSeconds}秒ごとに案内し、中心に合った後は静かに見守ります。画面を上に向けてください。"
                        DeviceMotionRequest.GUIDE -> "端末の水平調整を開始します。画面を上に向けてください。最大30秒で終了します。"
                        else -> "端末の傾き・揺れを約3秒間測定しています。端末を静止してください。"
                    })
                }
                if (stopReason == null && foreground() && !closed) {
                    val meter = newSource()
                    source = meter
                    val started = now()
                    startedAt = started
                    if (!meter.start { sample ->
                        if (stopReason == null && !closed) {
                            samples.addLast(sample)
                            while (samples.size > 150) samples.removeFirst()
                        }
                    }) {
                        outcome = "端末の加速度センサーを利用できません。測定値は取得できていません。"
                        speakResult = true
                    } else {
                        var levelSince: Long? = null
                        var lastSpeechAt = started - 4_000
                        var lastInstruction: String? = null
                        var lastRotation = displayRotation()
                        var lastValidAt = started
                        var interval = meterOptions.speechIntervalSeconds
                        var nextFeedbackAt = started + interval * 1_000L
                        val centerTracker = DeviceLevelCenterTracker()
                        while (stopReason == null && !closed && foreground()) {
                            delay(100)
                            if (stopReason != null || closed || !foreground()) break
                            val time = now()
                            val rotation = displayRotation()
                            if (rotation != lastRotation) { levelSince = null; lastRotation = rotation; centerTracker.invalidate() }
                            reading = analyzeDeviceMotion(samples.toList(), time, rotation)
                            if (request == DeviceMotionRequest.METER) centerTracker.update(reading, time)
                            val elapsed = time - started
                            if (reading != null) {
                                lastValidAt = time
                                lastReadingAt = samples.filter { it.atMs <= time }.maxOfOrNull { it.atMs }
                            }
                            val limit = when (request) { DeviceMotionRequest.METER -> null; DeviceMotionRequest.GUIDE -> 30_000L; else -> 2_500L }
                            pending = DeviceMotionSession(request, reading,
                                limit?.let { ((it - elapsed + 999) / 1000).coerceAtLeast(0).toInt() }, elapsed / 1_000, centerTracker.centered)
                            if (request == DeviceMotionRequest.METER) {
                                if (time - lastValidAt >= 5_000) {
                                    outcome = "十分な測定値が5秒間届かなかったため、水平器モードを終了しました。水平の判定はできていません。端末を静止して、もう一度開始してください。"
                                    speakResult = true
                                    break
                                }
                                val options = meterOptions
                                if (options.speechIntervalSeconds != interval) {
                                    interval = options.speechIntervalSeconds
                                    nextFeedbackAt = time + interval * 1_000L
                                }
                                val arrival = centerTracker.arrivalPending
                                if (arrival || time >= nextFeedbackAt) {
                                    // Missed/busy slots are dropped, never queued or replayed later.
                                    if (time >= nextFeedbackAt) nextFeedbackAt = time + interval * 1_000L
                                    if ((arrival || !centerTracker.centered) && !messages.speechBusy()) {
                                        val feedback = when {
                                            arrival -> LEVEL_CENTER_ARRIVAL
                                            else -> reading?.meterFeedback(options.toleranceDegrees)
                                                ?: "測定値を確認できません。端末を静止してください。"
                                        }
                                        // An arrival is spoken once, including after a busy voice becomes free.
                                        // Any loss of the confirmed center cancels the pending announcement.
                                        val centerMessage = arrival || centerTracker.centered
                                        val delivered = rowId?.let { id -> runCatching {
                                            messages.speak(id, feedback) {
                                                val current = !closed && stopReason == null && foreground() &&
                                                    !messages.speechBusy() && now() - time <= 750
                                                current && (!centerMessage || analyzeDeviceMotion(samples.toList(), now(), displayRotation())?.let {
                                                    it.isLevel(0.2) && it.stability == DeviceStability.STILL
                                                } == true)
                                            }
                                        }.getOrDefault(true) } ?: true
                                        if (arrival && delivered) {
                                            centerTracker.acknowledgeArrival()
                                            nextFeedbackAt = now() + interval * 1_000L
                                        }
                                    }
                                }
                            }
                            if (reading == null) levelSince = null
                            if (request == DeviceMotionRequest.GUIDE && reading != null) {
                                if (reading.level) {
                                    if (levelSince == null) levelSince = time
                                    if (time - levelSince >= 1_000) {
                                        outcome = "水平になりました。測定を終了しました。\n\n${reading.report()}"
                                        speakResult = true
                                        break
                                    }
                                } else levelSince = null
                                val instruction = reading.guidance()
                                if (instruction != lastInstruction && time - lastSpeechAt >= 4_000) {
                                    // Direction changes are throttled; repeated identical instructions stay silent.
                                    rowId?.let { id -> runCatching { messages.speak(id, instruction) {
                                        !closed && stopReason == null && foreground() && now() - time <= 750
                                    } } }
                                    lastInstruction = instruction
                                    lastSpeechAt = time
                                }
                            }
                            if (limit != null && elapsed >= limit) {
                                outcome = if (reading == null) "加速度センサーから十分な測定値が届きませんでした。端末を静止してもう一度試してください。水平・静止の判定はできていません。" else
                                    (if (request == DeviceMotionRequest.GUIDE) "30秒が経過したため水平調整を終了しました。\n\n" else "") + reading.report()
                                speakResult = true
                                break
                            }
                        }
                    }
                }
                if (stopReason != null || closed || !foreground()) {
                    outcome = stopReason ?: "画面を離れたため測定を終了しました。"
                    if (request == DeviceMotionRequest.METER) {
                        outcome += if (reading != null && lastReadingAt?.let { now() - it <= 750 } == true)
                            "\n\n${reading.report(meterOptions.toleranceDegrees)}" else "\n終了時点の測定値は確認できません。"
                    }
                    speakResult = false
                }
            } catch (cancelled: CancellationException) {
                outcome = stopReason ?: "測定を中止しました。"
                throw cancelled
            } catch (_: Exception) {
                outcome = "端末の傾き・揺れを測定できませんでした。もう一度試してください。測定結果は確認できていません。"
                speakResult = true
            } finally {
                source?.close()
                source = null
                val measuredAt = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("uuuu/MM/dd HH:mm:ss XXX"))
                // Navigation may cancel the screen scope; resolve the saved measuring row as well.
                withContext(NonCancellable) {
                    try {
                        val meterDetails = if (request == DeviceMotionRequest.METER) startedAt?.let { start ->
                            "\n水平器モード：${(now() - start) / 1_000}秒、音声間隔${meterOptions.speechIntervalSeconds}秒、水平の目安${meterOptions.toleranceDegrees}°以内。"
                        }.orEmpty() else ""
                        rowId?.let { messages.finish(it, "$outcome$meterDetails\n\n測定日時：$measuredAt") }
                        if (rowId == null) failure = "測定を開始できませんでした。もう一度送信してください。"
                    } catch (_: Exception) { failure = "測定結果をチャットに保存できませんでした。もう一度送信してください。" }
                }
                if (speakResult && failure == null && !closed && stopReason == null && foreground() &&
                    (request != DeviceMotionRequest.METER || !messages.speechBusy())) {
                    val speech = if (reading != null && outcome.contains("実測"))
                        (if (request == DeviceMotionRequest.GUIDE) "水平調整を終了しました。" else "") + reading.speech() else outcome
                    rowId?.let { id -> runCatching { messages.speak(id, speech) {
                        !closed && stopReason == null && foreground() &&
                            (request != DeviceMotionRequest.METER || !messages.speechBusy())
                    } } }
                }
                pending = null
            }
        }
        return true
    }

    fun stop(reason: String = "測定を停止しました。") {
        if (!active) return
        stopReason = reason
        source?.close()
        messages.stopSpeech()
    }

    fun setSpeechInterval(seconds: Int) { meterOptions = meterOptions.copy(speechIntervalSeconds = seconds) }
    fun setLevelTolerance(degrees: Double) { meterOptions = meterOptions.copy(toleranceDegrees = degrees) }
    fun dismissFailure() { failure = null }
    override fun close() { closed = true; stop("画面を離れたため測定を終了しました。") }
}
