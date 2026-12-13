package io.github.ninbyo02.lami.ui.screens.home

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in offline comparator. Reads staged cases/predictions; all sending and storage ports are fake. */
@RunWith(AndroidJUnit4::class)
class LayaApplianceAbInstrumentedTest {
    @Test fun compareCurrentRoutingAndExecutorWithFrozenLayaPredictions() = runBlocking {
        assumeTrue("Opt in with -e layaApplianceAb true",
            InstrumentationRegistry.getArguments().getString("layaApplianceAb") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.filesDir, "laya-appliance-ab")
        check(File(root, "quantized-predictions.json").isFile) { "Stage the actual PC HTP predictions first" }
        LayaApplianceAbEvaluation(context, root,
            "Android API 35 x86_64 emulator / ART; model inference is replayed, not measured here").evaluate()
    }
}
