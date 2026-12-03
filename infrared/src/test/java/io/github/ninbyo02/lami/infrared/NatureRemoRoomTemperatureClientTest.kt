package io.github.ninbyo02.lami.infrared

import java.time.Instant
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class NatureRemoRoomTemperatureClientTest {
    @Test fun readsTheExactLinkedRemoInsteadOfTheFirstDeviceOrTheAcSetpoint() {
        val f = Fixture()
        assertEquals(listOf(NatureRemoRoomTemperature("寝室", 24.7, Instant.parse(TIME))), f.client.roomTemperatures(TOKEN, setOf("ac-1")))
        assertEquals(listOf("/1/appliances", "/1/devices"), f.requests.map { it.url.encodedPath })
        assertTrue(f.requests.all { it.method == "GET" && it.header("Authorization") == "Bearer $TOKEN" })
        assertTrue(f.requests.all { it.cacheControl.noCache && it.cacheControl.noStore })
    }

    @Test fun multipleLinkedAppliancesOnTheSameRemoReadTheSensorOnlyOnce() {
        val f = Fixture(appliances = APPLIANCES.dropLast(1) + "," + AC.replace("ac-1", "ac-2") + "]")
        assertEquals(1, f.client.roomTemperatures(TOKEN, setOf("ac-1", "ac-2")).size)
        assertEquals(2, f.requests.size)
    }

    @Test fun missingLinkOrSensorNeverUsesAnotherRoomsTemperature() {
        val missing = Fixture()
        assertThrows(NatureCloudAcStopException::class.java) { missing.client.roomTemperatures(TOKEN, setOf("unknown")) }
        assertEquals(1, missing.requests.size)
        for (devices in listOf("[]", DEVICES.replace("\"te\"", "\"hu\""), DEVICES.replace("remo-1", "remo-2"))) {
            val f = Fixture(devices = devices)
            assertThrows(NatureCloudAcStopException::class.java) { f.client.roomTemperatures(TOKEN, setOf("ac-1")) }
            assertTrue(f.requests.all { it.method == "GET" })
        }
    }

    @Test fun rejectsDuplicateIdsInvalidSensorValuesAndMalformedTimes() {
        val room = """{"id":"remo-1","name":"寝室","newest_events":{"te":{"val":24.7,"created_at":"$TIME"}}}"""
        for (devices in listOf("[$room,$room]", DEVICES.replace("24.7", "\"24.7\""),
            DEVICES.replace("24.7", "null"), DEVICES.replace(TIME, "invalid"), DEVICES + "trailing")) {
            val f = Fixture(devices = devices)
            assertThrows(NatureCloudAcStopException::class.java) { f.client.roomTemperatures(TOKEN, setOf("ac-1")) }
            assertEquals(2, f.requests.size)
        }
    }

    @Test fun authenticationAndRateErrorsRemainSafeAndNeverPostOrRetry() {
        for (status in listOf(401, 403, 429, 500)) {
            val f = Fixture(devicesStatus = status, devices = "private body $TOKEN")
            val error = assertThrows(NatureCloudAcStopException::class.java) { f.client.roomTemperatures(TOKEN, setOf("ac-1")) }
            assertEquals(status, error.httpStatus)
            assertFalse(error.toString().contains(TOKEN)); assertNull(error.cause)
            assertEquals(2, f.requests.size)
            assertTrue(f.requests.all { it.method == "GET" })
        }
    }

    private class Fixture(appliances: String = APPLIANCES, devices: String = DEVICES, devicesStatus: Int = 200) {
        val requests = mutableListOf<Request>()
        val client = NatureCloudAcStopClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); requests += request
            check(request.method == "GET")
            val appliance = request.url.encodedPath == "/1/appliances"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
                .code(if (appliance) 200 else devicesStatus).body((if (appliance) appliances else devices).toResponseBody()).build()
        }.build())
    }
    private companion object {
        const val TOKEN = "test-room-temperature-token"
        const val TIME = "2026-11-28T12:40:00Z"
        const val AC = """{"id":"ac-1","type":"AC","aircon":{},"device":{"id":"remo-1"},"settings":{"temp":"30"}}"""
        const val APPLIANCES = "[$AC]"
        const val DEVICES = """[{"id":"unrelated","name":"別室","newest_events":{"te":{"val":12.0,"created_at":"$TIME"}}},{"id":"remo-1","name":"寝室","newest_events":{"te":{"val":24.7,"created_at":"$TIME"}}}]"""
    }
}
