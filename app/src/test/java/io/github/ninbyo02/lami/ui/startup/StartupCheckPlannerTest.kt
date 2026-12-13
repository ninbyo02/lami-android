package io.github.ninbyo02.lami.ui.startup

import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class StartupCheckPlannerTest {
    @Test
    fun `selected Yasakani profile supplies the splash title even with a legacy OpenAI setting`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val settings = SettingsPreferences(context)
        val previousRouting = settings.localModelRoutingSettingsFlow.first()
        val endpoints = AppDatabase.getDatabase(context).baseUrlDao()
        val url = "http://192.168.1.50:8765/v1"
        val endpointId = endpoints.insert(
            BaseUrl(url = url, isActive = true, provider = RemoteProvider.YASAKANI.storageValue),
        ).toInt()
        try {
            settings.saveInferenceTarget(InferenceTarget.SERVER)
            settings.saveRemoteProvider(RemoteProvider.OPENAI_COMPATIBLE)

            val plan = loadStartupCheckPlan(context, settings, url)

            assertEquals("YASAKANI", plan.title)
            assertEquals(listOf(StartupBackend.SET to true), plan.rows)
        } finally {
            endpoints.deleteById(endpointId)
            settings.saveInferenceTarget(previousRouting.inferenceTarget)
            settings.saveRemoteProvider(previousRouting.remoteProvider)
        }
    }
}
