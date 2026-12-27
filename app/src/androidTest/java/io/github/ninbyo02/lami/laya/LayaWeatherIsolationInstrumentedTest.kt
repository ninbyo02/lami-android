package io.github.ninbyo02.lami.laya

import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in on SM8750 with both private models, weather observe mode and session reuse enabled. */
class LayaWeatherIsolationInstrumentedTest {
    @Test
    fun weatherAndRouterClassifyInSeparateProcesses() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("layaWeatherIsolation") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(LayaWeatherTrialMode.OBSERVE, LayaChatTrial.weatherMode(context))
        val flags = PackageManager.ComponentInfoFlags.of(0)
        val router = context.packageManager.getServiceInfo(ComponentName(context, LayaDecisionService::class.java), flags)
        val weather = context.packageManager.getServiceInfo(ComponentName(context, LayaWeatherDecisionService::class.java), flags)
        assertNotEquals(router.processName, weather.processName)
        assertFalse(router.exported)
        assertFalse(weather.exported)

        withContext(Dispatchers.Main) {
            checkNotNull(LayaChatTrial.retainRouterRuntime(context)).use {
                checkNotNull(LayaChatTrial.retainWeatherRuntime(context)).use {
                    val request = "日本語で短い自己紹介を書いてください"
                    val forecast = "明日の東京の天気を教えて"
                    assertNotNull(LayaChatTrial.classify(context, request))
                    assertEquals(true, LayaChatTrial.classifyWeather(context, forecast))

                    val routerResult = async { LayaChatTrial.classify(context, request) }
                    val weatherResult = async { LayaChatTrial.classifyWeather(context, forecast) }
                    assertEquals(true, weatherResult.await())
                    assertNotNull(routerResult.await())
                }
            }
        }
    }
}
