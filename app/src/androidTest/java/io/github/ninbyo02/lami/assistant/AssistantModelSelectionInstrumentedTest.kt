package io.github.ninbyo02.lami.assistant

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.geniex.resolveLocalChatModelPath
import io.github.ninbyo02.lami.ui.screens.home.resolveConfiguredGenieXRoute
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in routing snapshot only: no settings changes, model initialization or messages. */
class AssistantModelSelectionInstrumentedTest {
    @Test(timeout = 30_000)
    fun reportsTheConfiguredModelAndAvailableRuntime(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("assistantModelAudit") == "true")
        val context = instrumentation.targetContext
        val settings = SettingsPreferences(context).localModelRoutingSettingsFlow.first()
        val capabilities = readGenieXDeviceCapabilities(context)
        val route = resolveConfiguredGenieXRoute(settings, capabilities, automaticLiteRtNpu = true)
        val path = resolveLocalChatModelPath(route, true, settings.npuModelPath, settings.genericModelPath)
        val report = JSONObject().put("geniex_selection", settings.genieX.hasSelection)
            .put("selected_engine", settings.selectedEngine?.name ?: JSONObject.NULL)
            .put("preferred_backend", settings.preferredBackend.name)
            .put("inference_target", settings.inferenceTarget.name)
            .put("cpu", capabilities.cpu).put("gpu", capabilities.gpu).put("npu", capabilities.npu)
            .put("model_name", route?.model?.displayName ?: JSONObject.NULL)
            .put("compute", route?.compute?.name ?: JSONObject.NULL)
            .put("composer_path_present", path != null)
            .put("model_file_readable", path?.let { File(it).isFile && File(it).canRead() } ?: false)
        instrumentation.sendStatus(0, Bundle().apply { putString("assistant_model_selection", report.toString()) })
    }
}
