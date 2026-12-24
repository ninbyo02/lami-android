package io.github.ninbyo02.lami.task

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.spaces.compileSandboxCodeModeTypeScript
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Requires a debug APK and API 34+; no external account, data, network, or device control. */
@RunWith(AndroidJUnit4::class)
class CodeModeIsolationInstrumentedTest {
    @Test
    fun realCompilerAndFreshIsolatedProcessProduceOnlyReviewedIds() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = "const n = 1 + 1; export default plan([...repeat(n, lami.runtimeStatus()), lami.confirmedNoop()]);"
        val review = CodeModeCoordinator.review(
            source,
            compile = { compileSandboxCodeModeTypeScript(context, it) },
            executeIsolated = { CodeModeSandbox.evaluate(context, it) },
        )
        assertEquals(
            listOf(TaskCapability.RUNTIME_STATUS, TaskCapability.RUNTIME_STATUS, TaskCapability.CONFIRMED_NOOP),
            review.plan.steps,
        )
        assertTrue(review.plan.descriptors(TaskPolicy()).last().requiresApproval)
    }
}
