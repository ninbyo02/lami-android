package io.github.ninbyo02.lami.ui.screens.home

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveConversationRestartInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun showTestActivity() {
        compose.activity.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
            compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    @Test fun cancelledLiveReplyEnablesTheActualStartItemAsSoonAsCleanupFinishes() {
        val coordinator = LocalImageRunCoordinator()
        val lease = requireNotNull(coordinator.begin(Any(), 1, "model", "NPU"))
        val finishWrite = CompletableDeferred<Unit>()
        var opened = 0
        lateinit var scope: CoroutineScope
        lateinit var job: Job
        compose.setContent {
            scope = rememberCoroutineScope()
            val run by coordinator.state.collectAsState()
            MaterialTheme {
                LiveConversationStartItem(available = true, ready = !run.busy,
                    cleanupFailed = run.phase == LocalImageRunPhase.RELEASE_FAILED, onStart = { opened++ })
            }
        }
        try {
            compose.runOnIdle {
                job = scope.launch(start = CoroutineStart.LAZY) {
                    assertTrue(lease.claimCompletion())
                    lease.persistTerminal { finishWrite.await() }
                }
                lease.bindJob(job)
                job.start()
            }
            compose.waitUntil(5_000) { coordinator.state.value.phase == LocalImageRunPhase.FINALIZING }
            compose.runOnIdle { job.cancel() }
            compose.onNodeWithTag("chat-live-conversation-open").assertIsNotEnabled()
            compose.onNodeWithText("前の処理が終わると会話を開始できます。").assertIsDisplayed()
            finishWrite.complete(Unit)
            compose.waitUntil(5_000) { !coordinator.state.value.busy }
            compose.onNodeWithTag("chat-live-conversation-open").assertIsEnabled().performClick()
            compose.runOnIdle { assertEquals(1, opened) }
        } finally {
            finishWrite.complete(Unit)
        }
    }
}
