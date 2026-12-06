package io.github.ninbyo02.lami.skills.motion

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class DeviceMotionTest {
    private fun samples(x: Double = 0.0, y: Double = 0.0, z: Double = 9.81) =
        (0..60).map { AccelerationSample(it * 20L, x, y, z) }

    @Test fun explicitRequestsRouteButProgrammingAndExplanationsDoNot() {
        listOf("ラミ、今スマホは水平？", "スマホの傾きを教えて", "今、端末が傾いているか確認して").forEach {
            assertEquals(it, DeviceMotionRequest.LEVEL, deviceMotionRequest(it))
        }
        assertEquals(DeviceMotionRequest.STABILITY, deviceMotionRequest("スマホが揺れていないか確認して"))
        assertEquals(DeviceMotionRequest.GUIDE, deviceMotionRequest("水平になるまで教えて"))
        listOf("水平器モードを開始して", "スマホを水平器として使いたい", "水平器モード", "スマホの傾きを5秒おきに教えて", "水平を継続して測定して").forEach {
            assertEquals(it, DeviceMotionRequest.METER, deviceMotionRequest(it))
        }
        listOf("水平線を描いて", "加速度センサーの仕組みを教えて", "傾きセンサーを実装して", "スマホの傾きを測るHTMLプログラムを書いて", "スマホの傾きを確認しないで", "スマホの傾きを測定しなくていい", "スマホの傾きを測定するスキルを作って", "今日の予定を教えて", "水平器の使い方を教えて", "水平器モードを追加して", "水平器モードを停止して", "水平器モードは使わない", "スマホの傾きを連続測定しないで").forEach {
            assertNull(it, deviceMotionRequest(it))
        }
    }

    @Test fun meterFeedbackUsesChosenToleranceAndNeverClaimsLevelWhileShaking() {
        val angle = Math.toRadians(0.75)
        val reading = analyzeDeviceMotion(samples(x = 9.81 * sin(angle), z = 9.81 * cos(angle)), 1_200)!!
        assertTrue(reading.isLevel(1.0))
        assertFalse(reading.isLevel(0.5))
        assertTrue(reading.meterFeedback(1.0).contains("水平を保っています"))
        assertTrue(reading.meterFeedback(0.5).contains("右"))
        assertFalse(reading.report(0.5).contains("ほぼ水平"))
        val shaking = reading.copy(stability = DeviceStability.SLIGHT)
        assertFalse(shaking.isLevel(2.0))
        assertTrue(shaking.meterFeedback(2.0).contains("静止してください"))
    }

    @Test fun spokenIntervalRequestsUseOnlySupportedUnambiguousValues() {
        assertEquals(3, requestedLevelMeterIntervalSeconds("スマホの傾きを３秒ごとに教えて"))
        assertEquals(10, requestedLevelMeterIntervalSeconds("10 秒おきに教えて"))
        assertNull(requestedLevelMeterIntervalSeconds("13秒ごとに教えて"))
        assertNull(requestedLevelMeterIntervalSeconds("0.5秒ごとに教えて"))
    }

    @Test fun actualGravityAnglesAndScreenRelativeDirectionsArePreserved() {
        val angle = Math.toRadians(15.0)
        val flat = analyzeDeviceMotion(samples(), 1_200)!!
        assertTrue(flat.level)
        val rightRaised = analyzeDeviceMotion(samples(x = 9.81 * sin(angle), z = 9.81 * cos(angle)), 1_200)!!
        assertEquals(15.0, rightRaised.rightEdgeDegrees, 0.001)
        assertEquals(15.0, rightRaised.tiltDegrees, 0.001)
        assertTrue(rightRaised.guidance().contains("右側を少し下げ"))
        val rotated = analyzeDeviceMotion(samples(x = 9.81 * sin(angle), z = 9.81 * cos(angle)), 1_200, 1)!!
        assertEquals(-15.0, rotated.topEdgeDegrees, 0.001)
        assertTrue(rotated.guidance().contains("下側を少し下げ"))
        val upsideDown = analyzeDeviceMotion(samples(z = -9.81), 1_200)!!
        assertFalse(upsideDown.level)
        assertTrue(upsideDown.guidance().contains("画面を上"))
    }

    @Test fun shakingAndUnreliableAccelerationNeverClaimLevel() {
        val shaking = analyzeDeviceMotion(samples().mapIndexed { i, s -> s.copy(x = if (i % 2 == 0) 2.0 else -2.0) }, 1_200)!!
        assertEquals(DeviceStability.STRONG, shaking.stability)
        assertFalse(shaking.reliableTilt)
        assertFalse(shaking.level)
        val accelerating = analyzeDeviceMotion(samples(z = 20.0), 1_200)!!
        assertFalse(accelerating.reliableTilt)
        assertFalse(accelerating.level)
    }

    @Test fun missingStaleDuplicateAndInvalidEventsCannotBecomeMeasurements() {
        assertNull(analyzeDeviceMotion(emptyList(), 1_200))
        assertNull(analyzeDeviceMotion(samples().take(10), 1_200))
        assertNull(analyzeDeviceMotion(samples(), 3_000))
        assertNull(analyzeDeviceMotion(samples().map { it.copy(atMs = 1000) }, 1_200))
        assertNull(analyzeDeviceMotion(samples(x = Double.NaN), 1_200))
        assertNull(analyzeDeviceMotion(samples(z = 0.0), 1_200))
    }
}
