package io.github.ninbyo02.lami.ui.screens.home

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LayaApplianceAbHostTest {
    @Test fun evaluateCurrentLiveAppliancePipeline() = runBlocking {
        LayaApplianceAbEvaluation(RuntimeEnvironment.getApplication(),
            File(checkNotNull(System.getProperty("lami.ab.directory"))),
            "JVM/Robolectric; not Android device timing").evaluate()
    }
}
