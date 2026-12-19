package io.github.ninbyo02.lami.ui.screens.home

import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class CurrentLocationTest {
    @Test fun routesTheActualGpsQuestionsWithoutAChatModelOrApplianceCatalog() {
        for (text in listOf("今の場所は分かりますか", "GPSで今の場所は分かりますか。", "今どこ？", "ここどこ？", "ここはどこですか", "ここは何処ですか", "此処は何所ですか", "私の現在地を教えて", "現在位置を教えて", "現在地", "GPSで現在地を取得して", "AndroidのGPS情報から今の場所を特定したいです", "where am I?")) {
            val policy = RemoteControlConversationPolicy()
            assertTrue(text, isCurrentLocationRequest(text))
            assertTrue(text, policy.canRouteWithoutChatModel(text, emptyList()))
            val expected = if (text.contains("GPS", ignoreCase = true)) RemoteControlConversationRoute.GpsLocation else RemoteControlConversationRoute.CurrentLocation
            assertEquals(text, expected, policy.route(text, emptyList(), nowMs = 1))
            assertEquals(RemoteControlConversationRoute.Chat, policy.route(text, emptyList(), hasAttachments = true, nowMs = 1))
        }
    }

    @Test fun doesNotFetchLocationForExplanationsOtherPeopleQuotationsWeatherOrMixedCommands() {
        for (text in listOf("ここ", "GPSの仕組みを教えて", "現在地の天気を教えて", "友人の現在地を教えて", "今どこ？を英語にして", "「ここどこ？」という質問", "現在地をメールで送って", "現在地を教えて。照明も消して", "今の場所で暖房をつけて", "東京はどこですか")) {
            assertFalse(text, isCurrentLocationRequest(text))
        }
    }

    @Test fun explicitGpsInformationRequestsUseTheSatelliteRouteAndRejectNetworkSubstitution() {
        for (text in listOf("GPS情報も取得出来ますか", "GPS情報を教えて", "GPSの座標を教えて", "GPSで測位して", "GPSのみで現在地を教えて")) {
            val policy = RemoteControlConversationPolicy()
            assertTrue(text, isGpsLocationRequest(text)); assertTrue(policy.canRouteWithoutChatModel(text, emptyList()))
            assertEquals(RemoteControlConversationRoute.GpsLocation, policy.route(text, emptyList(), nowMs = 1))
        }
        for (text in listOf("今どこ？", "GPSの仕組みを教えて", "GPS情報をメールで送って", "友人のGPS情報を教えて", "「GPS情報を教えて」を翻訳して")) assertFalse(text, isGpsLocationRequest(text))
        val network = CurrentLocationFix(1.0, 2.0, 13f, 1_795_921_200_000, 100, "network", false)
        assertTrue(acceptsCurrentLocationFix(network, false)); assertFalse(acceptsCurrentLocationFix(network, true))
        assertFalse(acceptsCurrentLocationFix(network.copy(provider = "fused"), true))
        assertTrue(acceptsCurrentLocationFix(network.copy(provider = "gps"), true))
    }

    @Test fun showsTheMeasuredFixAccuracyTimeAndCoordinatesAndKeepsCoordinatesOutOfSpeech() {
        val fix = CurrentLocationFix(12.345678, -45.678901, 18.3f, 1_795_921_200_000, 300, "gps", false)
        val reply = currentLocationReply(fix, "検査県検査市", ZoneId.of("Asia/Tokyo"))
        assertTrue(reply.success)
        assertTrue(reply.message.contains("検査県検査市付近"))
        assertTrue(reply.message.contains("19メートル"))
        assertTrue(reply.message.contains("12.345678")); assertTrue(reply.message.contains("-45.678901"))
        assertTrue(reply.message.contains("取得時刻：")); assertTrue(reply.message.contains("測位：GPS"))
        assertEquals("12.345678,-45.678901", currentLocationMapQuery(reply.message))
        val speech = currentLocationSpeech(reply.message)
        assertTrue(speech.contains("検査県検査市")); assertTrue(speech.contains("19メートル"))
        assertFalse(speech.contains("緯度")); assertFalse(speech.contains("2026年"))
    }

    @Test fun missingAddressStillReturnsTheActualCoordinatesAndApproximatePermissionIsLabelled() {
        val fix = CurrentLocationFix(1.25, 2.5, 2_000f, 1_795_921_200_000, 100, "network", true)
        val reply = currentLocationReply(fix, null)
        assertTrue(reply.success)
        assertTrue(reply.message.contains("住所は確認できません"))
        assertTrue(reply.message.contains("おおよその位置情報"))
        assertTrue(reply.message.contains("1.250000")); assertFalse(reply.message.contains("Nature Remo"))
        assertEquals("1.250000,2.500000", currentLocationMapQuery(reply.message))
    }

    @Test fun mapQueryRequiresBothSavedCoordinatesWithinRange() {
        for (message in listOf(
            "緯度：12.000000",
            "緯度：90.000001\n経度：0.000000",
            "緯度：0.000000\n経度：-180.000001",
            "緯度：12.000000\n経度：23.000000&api=0",
        )) {
            assertNull(currentLocationMapQuery(message))
        }
        assertEquals("-90.000000,180.000000", currentLocationMapQuery("緯度：-90.000000\n経度：180.000000"))
    }

    @Test fun bothGpsAndNetworkAccuracyAreSpokenAsCompleteSentencesWhileTheDisplayStaysExact() {
        for (provider in listOf("gps", "network")) for (meters in listOf(1, 5, 13, 16, 25, 33, 100, 2000)) {
            val reply = currentLocationReply(CurrentLocationFix(1.0, 2.0, meters.toFloat(), 1_795_921_200_000, 100, provider, false), "検査市")
            assertTrue(reply.message.contains("推定精度：半径約${meters}メートル"))
            val speech = currentLocationSpeech(reply.message)
            assertTrue(speech, speech.contains("推定精度は、半径およそ${meters}メートルです。"))
            assertFalse(speech.contains("推定精度："))
            assertFalse(speech.contains("取得時刻") || speech.contains("緯度") || speech.contains("経度"))
        }
        assertEquals("住所は確認できませんでした。\n推定精度は不明です。",
            currentLocationSpeech("住所は確認できませんでした。\n推定精度：不明\n取得時刻：2026年11月29日\n緯度：1.0"))
    }

    @Test fun recentCachedLocationsAreExplicitlyDatedAndStaleOrInvalidFixesAreRejected() {
        val fix = CurrentLocationFix(1.0, 2.0, 15f, 1_795_921_200_000, 60_000, "gps", false, cached = true)
        val reply = currentLocationReply(fix, "検査市")
        assertTrue(reply.success); assertTrue(reply.message.startsWith("直近に取得した場所"))
        assertTrue(reply.message.contains("60秒前"))
        for (bad in listOf(fix.copy(ageMs = 120_001), fix.copy(ageMs = -1), fix.copy(latitude = Double.NaN),
            fix.copy(longitude = 181.0), fix.copy(accuracyMeters = Float.NaN))) {
            val failure = currentLocationReply(bad, "検査市")
            assertFalse(failure.success); assertFalse(failure.message.contains("検査市"))
        }
    }
}
