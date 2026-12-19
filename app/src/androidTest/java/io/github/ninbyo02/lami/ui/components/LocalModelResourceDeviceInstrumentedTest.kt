package io.github.ninbyo02.lami.ui.components

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GENIEX_CONTEXT_TOKENS
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelDocument
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelImport
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelSlot
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Tests the actual import, model service, and resource observer in an isolated validation app. */
class LocalModelResourceDeviceInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun reportsAvailableDeviceMemoryWithoutLoadingAModel() {
        val observed = AtomicReference(LocalDeviceResources())
        compose.setContent {
            MaterialTheme {
                val resources = rememberLocalDeviceResources(null).value
                SideEffect { observed.set(resources) }
                Text("Device memory validation")
            }
        }
        compose.waitUntil(10_000) { observed.get().totalRamBytes != null }
        val memory = observed.get()
        val total = checkNotNull(memory.totalRamBytes)
        assertTrue(total > 0)
        assertTrue(checkNotNull(memory.availableRamBytes) in 0..total)
        assertNull(memory.loadedContext)
    }

    @Test
    fun importsGemmaKQuantAndObservesActualNpuResidency() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e reconcileNpuImport true", args.getString("reconcileNpuImport") == "true")
        val context = compose.activity.applicationContext
        val name = requireNotNull(args.getString("reconcileModelFile"))
        val sha256 = requireNotNull(args.getString("reconcileModelSha256"))
        require(name == File(name).name && name.endsWith(".gguf"))
        require(sha256.matches(Regex("[0-9a-f]{64}")))
        val fixture = context.filesDir.resolve("reconcile-fixtures/$name")
        check(fixture.isFile)
        val prefs = SettingsPreferences(context)
        var copied = 0L
        withTimeout(180_000) {
            LocalModelImport.register(context, prefs, LocalModelSlot.NpuPreview,
                listOf(LocalModelDocument(Uri.fromFile(fixture), name, fixture.length()))) { copied = it }
        }
        val path = context.filesDir.resolve("local_models/geniex/$sha256.gguf").absolutePath
        val model = prefs.genieXModelsFlow.first().getValue(path)
        assertEquals(path, LocalModelSlot.NpuPreview.filePathFlow(prefs).first())
        assertEquals(fixture.length(), File(path).length())
        assertEquals(fixture.length(), copied)
        assertTrue(model.canRequestNpu && readGenieXDeviceCapabilities(context).npu)

        val observed = AtomicReference(LocalDeviceResources())
        var displayedPath by mutableStateOf(path)
        compose.setContent {
            MaterialTheme {
                val resources = rememberLocalDeviceResources(displayedPath).value
                SideEffect { observed.set(resources) }
                Text("NPU context validation")
            }
        }
        compose.waitUntil(10_000) { observed.get().totalRamBytes != null }
        assertNull(observed.get().loadedContext)

        val route = GenieXRoute(model, ComputeTarget.NPU)
        val client = GenieXClient(context)
        val lease = withContext(Dispatchers.Main.immediate) { client.bindResidentText(route) }
        try {
            val reply = withTimeout(90_000) {
                client.generateLiveReplyTraced(route, listOf(GenieXTurn("user", "日本語で短い挨拶を返してください。")), {}, onToken = {})
            }
            assertEquals(ComputeTarget.NPU, reply.compute)
            assertTrue(reply.text.isNotBlank())
            compose.waitUntil(15_000) { observed.get().loadedContext?.limitTokens == GENIEX_CONTEXT_TOKENS }
            compose.runOnIdle { displayedPath = "$path.other.gguf" }
            compose.waitUntil(10_000) { observed.get().loadedContext == null }
            compose.runOnIdle { displayedPath = path }
            compose.waitUntil(10_000) { observed.get().loadedContext?.limitTokens == GENIEX_CONTEXT_TOKENS }
        } finally {
            withContext(Dispatchers.Main.immediate) { lease.close() }
        }
        compose.waitUntil(30_000) { observed.get().loadedContext == null }
    }

    @Test
    fun readsLiveYasakaniMemoryAndContext() = runBlocking<Unit> {
        assumeTrue("Pass -e reconcileYasakaniHealth true",
            InstrumentationRegistry.getArguments().getString("reconcileYasakaniHealth") == "true")
        val context = compose.activity.applicationContext
        val config = JSONObject(context.filesDir.resolve("reconcile-fixtures/yasakani-health.json").readText())
        val url = config.getString("baseUrl")
        val response = readYasakaniGpuStatus(url, StrataConnectionSettings(url, config.getString("testKey")))
        assertNotNull(response)
        val status = checkNotNull(response)
        assertTrue(status.totalBytes > 0 && status.usedBytes in 0..status.totalBytes)
        assertTrue(status.contextLimit > 0)
        status.activeContext?.let { assertTrue(it in 1..status.contextLimit) }
    }
}
