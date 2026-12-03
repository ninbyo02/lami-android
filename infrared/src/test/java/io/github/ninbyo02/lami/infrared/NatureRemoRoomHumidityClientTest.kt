package io.github.ninbyo02.lami.infrared

import java.time.Instant
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class NatureRemoRoomHumidityClientTest {
    @Test fun readsHumidityAndItsOwnEventTimeFromTheExactlyLinkedRemo() {
        val f = Fixture()
        assertEquals(listOf(NatureRemoRoomHumidity("寝室", 54.0, Instant.parse(HUMIDITY_TIME))), f.client.roomHumidities(TOKEN, setOf("ac-1")))
        assertEquals(listOf("/1/appliances", "/1/devices"), f.requests.map { it.url.encodedPath })
        assertTrue(f.requests.all { it.method == "GET" && it.header("Authorization") == "Bearer $TOKEN" && it.cacheControl.noCache && it.cacheControl.noStore })
    }

    @Test fun missingHumidityNeverBecomesZeroOrUsesTemperatureOrAnotherRoom() {
        for (devices in listOf("[]", DEVICES.replace("\"hu\"", "\"missing\""), DEVICES.replace("remo-1", "remo-2"))) {
            val f = Fixture(devices = devices)
            val failure = assertThrows(NatureCloudAcStopException::class.java) { f.client.roomHumidities(TOKEN, setOf("ac-1")) }
            assertFalse(failure.toString().contains(TOKEN))
            assertTrue(f.requests.all { it.method == "GET" })
        }
    }

    @Test fun validatesHumidityRangeTypeAndTimestampWhileKeepingValidBoundaryValues() {
        for (value in listOf("-1", "101", "null", "\"54\"", "1e999")) {
            val f = Fixture(devices = DEVICES.replace("54", value))
            assertThrows(NatureCloudAcStopException::class.java) { f.client.roomHumidities(TOKEN, setOf("ac-1")) }
        }
        for (value in listOf(0.0, 54.5, 100.0)) {
            val f = Fixture(devices = DEVICES.replace("54", value.toString()))
            assertEquals(value, f.client.roomHumidities(TOKEN, setOf("ac-1")).single().relativeHumidity, 0.0)
        }
        val badTime = Fixture(devices = DEVICES.replace(HUMIDITY_TIME, "not-a-time"))
        assertThrows(NatureCloudAcStopException::class.java) { badTime.client.roomHumidities(TOKEN, setOf("ac-1")) }
    }

    @Test fun deduplicatesBoundRemoAndNeverRetriesAuthorizationOrRateFailures() {
        val dedup = Fixture(appliances = "[$AC," + AC.replace("ac-1", "ac-2") + "]")
        assertEquals(1, dedup.client.roomHumidities(TOKEN, setOf("ac-1", "ac-2")).size)
        assertEquals(2, dedup.requests.size)
        for (status in listOf(401, 403, 429, 500)) {
            val f = Fixture(status = status)
            val failure = assertThrows(NatureCloudAcStopException::class.java) { f.client.roomHumidities(TOKEN, setOf("ac-1")) }
            assertEquals(status, failure.httpStatus); assertEquals(2, f.requests.size)
            assertTrue(f.requests.all { it.method == "GET" })
        }
    }

    private class Fixture(appliances: String = "[$AC]", devices: String = DEVICES, status: Int = 200) {
        val requests = mutableListOf<Request>()
        val client = NatureCloudAcStopClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); requests += request; check(request.method == "GET")
            val appliance = request.url.encodedPath == "/1/appliances"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
                .code(if (appliance) 200 else status).body((if (appliance) appliances else devices).toResponseBody()).build()
        }.build())
    }
    private companion object {
        const val TOKEN = "test-humidity-token"
        const val HUMIDITY_TIME = "2026-11-28T12:35:00Z"
        const val AC = """{"id":"ac-1","type":"AC","aircon":{},"device":{"id":"remo-1"}}"""
        const val DEVICES = """[{"id":"unrelated","newest_events":{"hu":{"val":99,"created_at":"$HUMIDITY_TIME"}}},{"id":"remo-1","name":"寝室","newest_events":{"te":{"val":24.7,"created_at":"2026-11-28T12:40:00Z"},"hu":{"val":54,"created_at":"$HUMIDITY_TIME"}}}]"""
    }
}
