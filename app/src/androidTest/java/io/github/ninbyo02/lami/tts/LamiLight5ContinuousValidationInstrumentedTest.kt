package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/** A single foreground surface prevents screen handoffs between the remaining checks. */
class LamiLight5ContinuousValidationInstrumentedTest {
    @Test fun gpuBoundariesAndLiveWithoutScreenHandoffs() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e light5Continuous true", args.getString("light5Continuous") == "true")
        check(args.getString("light5ResidentMode") == "gpu")
        QwenBenchmarkForeground.withSharedForeground(instrumentation.targetContext) { foreground ->
            fun phase(name: String, label: String) {
                foreground.showProgress(label)
                Log.i("LamiLight5Final", "phase_start name=$name")
                instrumentation.sendStatus(0, Bundle().apply { putString("light5_suite_phase", name) })
            }
            phase("gpu", "1 / 3　GPU＋LLM NPUの連続会話")
            LamiLight5ResidentConversationInstrumentedTest().residentConversationAndInterruption()
            phase("playback", "2 / 3　短句・割り込み・CPU代替")
            LamiSupertonicGpuPlaybackInstrumentedTest().shortOpeningsAndFallbackKeepPlaybackFed()
            phase("live", "3 / 3　ライブ会話のCPU代替とGPU再生")
            LamiSupertonicGpuPlaybackInstrumentedTest().liveConversationUsesGpuStartupBuffer()
        }
    }
}
