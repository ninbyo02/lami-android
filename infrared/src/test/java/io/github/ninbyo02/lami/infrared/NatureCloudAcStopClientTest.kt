package io.github.ninbyo02.lami.infrared

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NatureCloudAcStopClientTest {
    @Test
    fun prepareReadsOnlyAndSingleStopKeepsPresetFields() {
        val fixture = Fixture()
        val stop = fixture.client.prepareStop(TOKEN, "room-ac")
        assertEquals(listOf("GET"), fixture.calls.map { it.method })
        assertEquals("https://api.nature.global/1/appliances", fixture.calls.single().url.toString())

        stop()

        val post = fixture.calls.last()
        assertEquals(listOf("GET", "POST"), fixture.calls.map { it.method })
        assertEquals("https://api.nature.global/1/appliances/room-ac/aircon_settings", post.url.toString())
        assertTrue(fixture.calls.all { it.header("Authorization") == "Bearer $TOKEN" })
        val body = requireNotNull(post.body)
        assertTrue(body.isOneShot())
        assertEquals("application/x-www-form-urlencoded", body.contentType().toString())
        val form = Buffer().also(body::writeTo).readUtf8()
        assertEquals("temperature=27&temperature_unit=c&operation_mode=warm&air_volume=&" +
            "air_direction=auto&air_direction_h=left&button=power-off", form)
        assertThrows(NatureCloudAcStopException::class.java) { stop() }
        assertEquals(2, fixture.calls.size)
    }

    @Test
    fun excludesOtherAppliancesAndScopesStopToTheExactBoundPreset() {
        val fixture = Fixture()
        val listed = fixture.client.listAirConditioners(TOKEN)
        assertEquals(listOf(NatureCloudAirConditioner("room-ac", "寝室のエアコン", "寝室のRemo")), listed)
        for (notAnAirConditioner in listOf("room-tv", "missing")) {
            assertThrows(NatureCloudAcStopException::class.java) {
                fixture.client.prepareStop(TOKEN, notAnAirConditioner)
            }
        }
        assertThrows(NatureCloudAcStopException::class.java) {
            fixture.client.prepareStop(TOKEN, "../appliances")
        }
        assertEquals(listOf("GET", "GET", "GET"), fixture.calls.map { it.method })
    }

    @Test
    fun malformedOrUnauthorizedPresetNeverSendsAndDoesNotExposeResponse() {
        val malformed = Fixture(getBody = APPLIANCES.replace("\"dirh\":\"left\"", "\"dirh\":42"))
        assertThrows(NatureCloudAcStopException::class.java) { malformed.client.prepareStop(TOKEN, "room-ac") }
        assertEquals(listOf("GET"), malformed.calls.map { it.method })

        val unauthorized = Fixture(getStatus = 401, getBody = "private response $TOKEN")
        val failure = assertThrows(NatureCloudAcStopException::class.java) {
            unauthorized.client.prepareStop(TOKEN, "room-ac")
        }
        assertEquals(401, failure.httpStatus)
        assertFalse(failure.toString().contains(TOKEN))
        assertNull(failure.cause)
        assertEquals(listOf("GET"), unauthorized.calls.map { it.method })

        val oversized = Fixture(getBody = "x".repeat(1024 * 1024 + 1))
        assertThrows(NatureCloudAcStopException::class.java) { oversized.client.listAirConditioners(TOKEN) }
        assertEquals(1, oversized.calls.size)
    }

    @Test
    fun mapsAllSupportedModesAndExactFanOptionsWithoutUsingLocalWaveforms() {
        data class Case(val mode: ToshibaAcMode, val fan: ToshibaAcFan, val wireMode: String, val volume: String)
        val cases = listOf(
            Case(ToshibaAcMode.COOL, ToshibaAcFan.QUIET, "cool", "1"),
            Case(ToshibaAcMode.COOL, ToshibaAcFan.LOW, "cool", "2"),
            Case(ToshibaAcMode.HEAT, ToshibaAcFan.MEDIUM, "warm", "3"),
            Case(ToshibaAcMode.HEAT, ToshibaAcFan.HIGH, "warm", "4"),
            Case(ToshibaAcMode.FAN, ToshibaAcFan.POWERFUL, "blow", "5"),
            Case(ToshibaAcMode.FAN, ToshibaAcFan.AUTO, "blow", "auto"),
            Case(ToshibaAcMode.DRY, ToshibaAcFan.AUTO, "dry", ""),
            Case(ToshibaAcMode.AUTO, ToshibaAcFan.AUTO, "auto", ""),
        )
        for (case in cases) {
            val fixture = Fixture(getBody = APPLIANCES_WITH_RANGE)
            val temperature = if (case.mode == ToshibaAcMode.FAN) "" else "26"
            val state = ToshibaAcState(power = true, mode = case.mode, temperatureC = 26.0, fan = case.fan)
            val send = fixture.client.prepareState(TOKEN, "room-ac", state)
            assertEquals(listOf("GET"), fixture.calls.map { it.method })
            send()
            assertEquals("temperature=$temperature&temperature_unit=c&operation_mode=${case.wireMode}" +
                "&air_volume=${case.volume}&air_direction=&air_direction_h=&button=", fixture.postForm())
            assertThrows(NatureCloudAcStopException::class.java) { send() }
            assertEquals(listOf("GET", "POST"), fixture.calls.map { it.method })
        }
    }

    @Test
    fun preservesAdvertisedDirectionsAndExactFractionalTemperature() {
        val fixture = Fixture(getBody = APPLIANCES_WITH_RANGE
            .replace("\"26\",\"27\"", "\"26\",\"26.5\",\"27\"")
            .replace("\"dir\":[\"\"]", "\"dir\":[\"\",\"auto\"]")
            .replace("\"dirh\":[\"\"]", "\"dirh\":[\"\",\"left\"]"))
        fixture.client.prepareState(TOKEN, "room-ac", ToshibaAcState(power = true, temperatureC = 26.5))()
        assertEquals("temperature=26.5&temperature_unit=c&operation_mode=cool&air_volume=auto&" +
            "air_direction=auto&air_direction_h=left&button=", fixture.postForm())
    }

    @Test
    fun rejectsMissingPresetSettingsBeforeAnyPost() {
        val fixture = Fixture(getBody = APPLIANCES_WITH_RANGE)
        assertThrows(NatureCloudAcStopException::class.java) {
            fixture.client.prepareState(TOKEN, "room-ac", ToshibaAcState(power = true, temperatureC = 26.5))
        }
        assertThrows(NatureCloudAcStopException::class.java) {
            fixture.client.prepareState(TOKEN, "room-ac", ToshibaAcState(power = true, mode = ToshibaAcMode.DRY,
                fan = ToshibaAcFan.HIGH))
        }
        val fahrenheitFixture = Fixture(getBody = APPLIANCES_WITH_RANGE.replace("\"tempUnit\":\"c\"", "\"tempUnit\":\"f\""))
        assertThrows(NatureCloudAcStopException::class.java) {
            fahrenheitFixture.client.prepareState(TOKEN, "room-ac", ToshibaAcState(power = true))
        }
        assertEquals(listOf("GET", "GET"), fixture.calls.map { it.method })
        assertEquals(listOf("GET"), fahrenheitFixture.calls.map { it.method })
    }

    @Test
    fun sendsOnlyAdvertisedFixedButtonsUsingCurrentPresetSettings() {
        for ((button, wireButton) in listOf(
            NatureCloudAcFixedButton.SWING to "airdir-swing",
            NatureCloudAcFixedButton.TILT to "airdir-tilt",
        )) {
            val fixture = Fixture(getBody = APPLIANCES_WITH_RANGE)
            val send = fixture.client.prepareFixedButton(TOKEN, "room-ac", button)
            assertEquals(listOf("GET"), fixture.calls.map { it.method })
            send()
            assertEquals("temperature=27&temperature_unit=c&operation_mode=warm&air_volume=&" +
                "air_direction=auto&air_direction_h=left&button=$wireButton", fixture.postForm())
            assertThrows(NatureCloudAcStopException::class.java) { send() }
            assertEquals(listOf("GET", "POST"), fixture.calls.map { it.method })

            val unsupported = Fixture(getBody = APPLIANCES_WITH_RANGE.replace("\"$wireButton\",", ""))
            assertThrows(NatureCloudAcStopException::class.java) { unsupported.client.prepareFixedButton(TOKEN, "room-ac", button) }
            assertEquals(listOf("GET"), unsupported.calls.map { it.method })
        }
    }

    private class Fixture(getStatus: Int = 200, getBody: String = APPLIANCES) {
        val calls = mutableListOf<Request>()
        val client = NatureCloudAcStopClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            calls += request
            val isGet = request.method == "GET"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (isGet) getStatus else 200).message("Test response")
                .body((if (isGet) getBody else "{}").toResponseBody()).build()
        }.build())

        fun postForm(): String {
            val body = requireNotNull(calls.single { it.method == "POST" }.body)
            assertTrue(body.isOneShot())
            return Buffer().also(body::writeTo).readUtf8()
        }
    }

    private companion object {
        const val TOKEN = "test-token.not-a-credential"
        const val APPLIANCES = """
            [
              {"type":"AC","id":"room-ac","nickname":"寝室のエアコン",
                "aircon":{},"device":{"id":"room-remo","name":"寝室のRemo"},
                "settings":{"temp":"27","temp_unit":"c","mode":"warm","vol":"","dir":"auto","dirh":"left"}},
              {"type":"TV","id":"room-tv","device":{"id":"room-remo"}}
            ]
        """

        val APPLIANCES_WITH_RANGE = APPLIANCES.replace("\"aircon\":{}", """
            "aircon":{"tempUnit":"c","range":{
              "modes":{
                "cool":{"temp":["16","26","27","30"],"vol":["1","2","3","4","5","auto"],"dir":[""],"dirh":[""]},
                "warm":{"temp":["16","26","27","30"],"vol":["1","2","3","4","5","auto"],"dir":[""],"dirh":[""]},
                "blow":{"temp":[""],"vol":["1","2","3","4","5","auto"],"dir":[""],"dirh":[""]},
                "auto":{"temp":["16","26","27","30"],"vol":[""],"dir":[""],"dirh":[""]},
                "dry":{"temp":["16","26","27","30"],"vol":[""],"dir":[""],"dirh":[""]}
              },
              "fixedButtons":["airdir-swing","airdir-tilt","power-off"],"extras":[]
            }}
        """.trimIndent())
    }
}
