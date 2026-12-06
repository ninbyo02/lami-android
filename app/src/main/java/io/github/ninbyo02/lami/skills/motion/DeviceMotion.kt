package io.github.ninbyo02.lami.skills.motion

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

enum class DeviceMotionRequest { LEVEL, STABILITY, GUIDE, METER }

data class DeviceLevelMeterOptions(val speechIntervalSeconds: Int = 5, val toleranceDegrees: Double = 1.0) {
    init {
        require(speechIntervalSeconds in listOf(3, 5, 10))
        require(toleranceDegrees in listOf(0.5, 1.0, 2.0))
    }
}

fun requestedLevelMeterIntervalSeconds(prompt: String): Int? {
    val text = Normalizer.normalize(prompt, Normalizer.Form.NFKC).replace(Regex("\\s"), "")
    return Regex("(?<![0-9.])(3|5|10)秒(?:ごと|おき|間隔)").find(text)?.groupValues?.get(1)?.toInt()
}

/** Only explicit requests to measure this phone; descriptions of software remain ordinary chat. */
fun deviceMotionRequest(prompt: String): DeviceMotionRequest? {
    val text = Normalizer.normalize(prompt, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(Regex("[\\s、。？！?!]"), "")
    if (text.length > 180 || Regex("実装|コード|プログラム|html|javascript|(?:アプリ|スキル|機能).*(?:作|開発|追加|設計)|センサー.*(?:方法|仕組み|種類|使い方)|測定しな|測らな|確認しな|測定.*不要").containsMatchIn(text)) return null
    val phone = Regex("スマホ|スマートフォン|端末|携帯|加速度センサー").containsMatchIn(text)
    val meter = text.contains("水平器")
    val continuous = Regex("継続|連続|ずっと|定期的|[0-9]+秒(?:ごと|おき)").containsMatchIn(text)
    if ((meter || continuous) && Regex("停止|終了|中止|止めて|やめて|使わな|追加|設計|改善|仕組み|使い方|説明|意見|とは|って何").containsMatchIn(text)) return null
    if (meter && (text.endsWith("水平器") || text.endsWith("水平器モード") || Regex("開始|起動|使|測定|測って|オン|にして").containsMatchIn(text))) return DeviceMotionRequest.METER
    if (continuous && Regex("水平|傾き|揺れ").containsMatchIn(text) &&
        Regex("測定|測って|確認|教えて|案内|チェック").containsMatchIn(text)) return DeviceMotionRequest.METER
    if (Regex("水平になるまで(?:教えて|案内|ガイド)|水平(?:調整|合わせ).*(?:して|開始|手伝|ガイド)|水平.*(?:ガイド|案内)して").containsMatchIn(text)) return DeviceMotionRequest.GUIDE
    val ask = Regex("確認|測って|測定|調べて|教えて|チェック|検知|水平(?:か|ですか|かな|なの|になってる|になっている|$)").containsMatchIn(text)
    if (!ask) return null
    if (phone && Regex("揺れ|揺れて|ゆれ|振動|静止|安定").containsMatchIn(text)) return DeviceMotionRequest.STABILITY
    if ((phone || text.startsWith("今") || text.startsWith("ラミ")) && Regex("水平|傾き|傾いて").containsMatchIn(text)) return DeviceMotionRequest.LEVEL
    return null
}

data class AccelerationSample(val atMs: Long, val x: Double, val y: Double, val z: Double)
enum class DeviceStability(val label: String) { STILL("静止"), SLIGHT("少し揺れています"), STRONG("大きく揺れています") }

data class DeviceMotionReading(
    val sampleCount: Int,
    val spanMs: Long,
    val rightEdgeDegrees: Double,
    val topEdgeDegrees: Double,
    val tiltDegrees: Double,
    val screenUp: Boolean,
    val accelerationRms: Double,
    val gravityMagnitude: Double,
    val stability: DeviceStability,
) {
    val reliableTilt: Boolean get() = stability != DeviceStability.STRONG && gravityMagnitude in 7.0..13.0
    val level: Boolean get() = isLevel()
    fun isLevel(toleranceDegrees: Double = 2.0): Boolean = reliableTilt && screenUp && tiltDegrees <= toleranceDegrees && stability == DeviceStability.STILL

    fun guidance(toleranceDegrees: Double = 2.0): String = when {
        !reliableTilt || stability != DeviceStability.STILL -> "端末を動かさず、揺れが収まるまで待ってください。"
        !screenUp -> "画面を上に向けてください。"
        isLevel(toleranceDegrees) -> "ほぼ水平です。そのまま少し静止してください。"
        abs(rightEdgeDegrees) >= abs(topEdgeDegrees) -> if (rightEdgeDegrees > 0) "画面の右側を少し下げてください。" else "画面の左側を少し下げてください。"
        else -> if (topEdgeDegrees > 0) "画面の上側を少し下げてください。" else "画面の下側を少し下げてください。"
    }

    fun angles(): String = "左右 ${format(abs(rightEdgeDegrees))}°（${if (rightEdgeDegrees >= 0) "右" else "左"}側が高い）\n前後 ${format(abs(topEdgeDegrees))}°（${if (topEdgeDegrees >= 0) "上" else "下"}側が高い）"

    /** Short enough for recurring speech; the screen always shows both axes. */
    fun meterFeedback(toleranceDegrees: Double): String = when {
        stability != DeviceStability.STILL -> "揺れています。端末を静止してください。"
        !reliableTilt -> "傾きを確認できません。端末を静止してください。"
        !screenUp -> "画面を上に向けてください。"
        isLevel(toleranceDegrees) -> "ほぼ水平を保っています。"
        abs(rightEdgeDegrees) >= abs(topEdgeDegrees) -> "${if (rightEdgeDegrees > 0) "右" else "左"}が${format(abs(rightEdgeDegrees))}度高いです。"
        else -> "画面の${if (topEdgeDegrees > 0) "上" else "下"}側が${format(abs(topEdgeDegrees))}度高いです。"
    }

    fun report(toleranceDegrees: Double = 2.0): String = buildString {
        append("端末の傾き・揺れ確認（加速度センサーの実測）\n")
        if (reliableTilt) {
            append(if (isLevel(toleranceDegrees)) "ほぼ水平です（目安${format(toleranceDegrees)}°以内）。\n" else "水平から ${format(tiltDegrees)}° 傾いています。\n")
            append(angles()).append('\n')
            append(if (screenUp) "画面は上向きです。\n" else "画面は下向きです。\n")
        } else append("動きが大きいため、傾きの判定は保留です。静止して測り直してください。\n")
        append("揺れ：${stability.label}\n")
        append("${sampleCount}サンプル・${format(spanMs / 1000.0)}秒、揺れの大きさ ${format(accelerationRms, 2)} m/s²。\n")
        append("現在の測定時間内の状態です。水平の判定は目安です。")
    }

    fun speech(): String = if (!reliableTilt) "揺れが大きいため、傾きはまだ判断できません。端末を静止して測り直してください。" else
        (if (level) "ほぼ水平です。" else "水平から${format(tiltDegrees)}度傾いています。${guidance()}") + "揺れは、${stability.label}。"
}

private fun format(value: Double, digits: Int = 1) = String.format(Locale.JAPAN, "%.${digits}f", value)

/** displayQuarterTurns is the current screen rotation, not a calibration offset. */
fun analyzeDeviceMotion(samples: List<AccelerationSample>, nowMs: Long, displayQuarterTurns: Int = 0): DeviceMotionReading? {
    val valid = samples.filter { it.atMs in (nowMs - 1_200)..nowMs && it.x.isFinite() && it.y.isFinite() && it.z.isFinite() }
        .distinctBy { it.atMs }.sortedBy { it.atMs }
    if (valid.size < 20 || valid.last().atMs < nowMs - 750 || valid.last().atMs - valid.first().atMs < 400) return null
    val rawX = valid.map { it.x }.average()
    val rawY = valid.map { it.y }.average()
    val z = valid.map { it.z }.average()
    val (x, y) = when (Math.floorMod(displayQuarterTurns, 4)) {
        1 -> rawY to -rawX
        2 -> -rawX to -rawY
        3 -> -rawY to rawX
        else -> rawX to rawY
    }
    val magnitude = sqrt(x * x + y * y + z * z)
    if (!magnitude.isFinite() || magnitude < 0.1) return null
    val rms = sqrt(valid.map { (it.x - rawX) * (it.x - rawX) + (it.y - rawY) * (it.y - rawY) + (it.z - z) * (it.z - z) }.average())
    val stability = when { rms <= 0.18 -> DeviceStability.STILL; rms <= 0.65 -> DeviceStability.SLIGHT; else -> DeviceStability.STRONG }
    return DeviceMotionReading(valid.size, valid.last().atMs - valid.first().atMs,
        Math.toDegrees(atan2(x, hypot(y, z))), Math.toDegrees(atan2(y, hypot(x, z))),
        Math.toDegrees(acos((abs(z) / magnitude).coerceIn(0.0, 1.0))), z >= 0, rms, magnitude, stability)
}

interface DeviceAccelerationSource : AutoCloseable {
    /** Returns false when absent or registration failed. Callbacks must run on the caller's main thread. */
    fun start(onSample: (AccelerationSample) -> Unit): Boolean
}
