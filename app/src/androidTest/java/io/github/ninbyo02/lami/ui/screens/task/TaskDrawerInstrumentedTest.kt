package io.github.ninbyo02.lami.ui.screens.task

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.task.AgentTask
import io.github.ninbyo02.lami.task.TaskControl
import io.github.ninbyo02.lami.task.TaskProject
import io.github.ninbyo02.lami.task.TaskSnapshot
import io.github.ninbyo02.lami.task.TaskState
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskDrawerInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun centerSwipeOpensRightDrawerAndItsTaskListScrolls() {
        val project = TaskProject("project", "端末の確認")
        val tasks = (1..12).map { snapshot("queued-$it", TaskState.QUEUED, project, 20L - it) } +
            snapshot("running-1", TaskState.RUNNING, project, 3) +
            snapshot("running-2", TaskState.RUNNING, project, 2) +
            snapshot("approval", TaskState.WAITING_APPROVAL, project, 1)
        var openedTask: String? = null
        render(tasks) { openedTask = it }

        compose.onNodeWithTag(CHAT).performTouchInput { swipeUp() }
        compose.onNodeWithTag("task_drawer").assertDoesNotExist()
        swipeChatRight(from = 0.35f)
        val drawer = compose.onNodeWithTag("task_drawer").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val chat = compose.onNodeWithTag(CHAT).fetchSemanticsNode().boundsInRoot
        assertTrue(drawer.left > chat.left && drawer.center.x > chat.center.x)
        compose.onNodeWithTag(HISTORY).assertDoesNotExist()

        val approval = compose.onNodeWithTag("task_summary_approval").fetchSemanticsNode().boundsInRoot
        val running = compose.onNodeWithTag("task_summary_running-1")
            .assertIsDisplayed()
            .assert(hasText("実行中"))
            .fetchSemanticsNode().boundsInRoot
        assertTrue(approval.top < running.top)
        compose.onNodeWithTag("task_summary_running-2").assertIsDisplayed().assert(hasText("実行中"))
        compose.onNodeWithTag("task_summary_queued-1").assertIsDisplayed().assert(hasText("開始待ち"))
        compose.onNodeWithTag("task_summary_queued-2").assertIsDisplayed().assert(hasText("開始待ち"))
        repeat(3) {
            compose.onNodeWithTag("task_drawer_list").performTouchInput { swipeUp(durationMillis = 350) }
        }
        compose.onNodeWithTag("task_summary_queued-11").assertIsDisplayed().assert(hasText("開始待ち"))
        compose.onNodeWithTag("task_summary_queued-12").assertIsDisplayed().assert(hasText("開始待ち")).performClick()
        compose.runOnIdle { assertEquals("queued-12", openedTask) }
    }

    @Test
    fun shorterSwipeAndSwipeStartingFartherRightBothOpenTasks() {
        render(emptyList()) {}
        val travel = 52 * compose.activity.resources.displayMetrics.density
        compose.onNodeWithTag(CHAT).performTouchInput {
            val start = Offset(width * 0.46f, height * 0.55f)
            swipe(start, start + Offset(travel, 0f))
        }
        compose.onNodeWithTag("task_drawer").assertIsDisplayed()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("task_drawer").assertDoesNotExist()

        swipeChatRight(from = 0.76f, to = 0.96f)
        compose.onNodeWithTag("task_drawer").assertIsDisplayed()

        swipeChatRight(from = 0.38f, to = 0.95f)
        compose.onNodeWithTag("task_drawer").assertDoesNotExist()
    }

    @Test
    fun taskDrawerFollowsBothOpeningDragsBeforeRelease() {
        render(emptyList()) {}
        val chat = compose.onNodeWithTag(CHAT)
        val panel = compose.onNodeWithTag("task_drawer")
        val travel = chat.fetchSemanticsNode().boundsInRoot.width * 0.14f

        for (direction in listOf(1f, -1f)) {
            chat.performTouchInput {
                val start = if (direction > 0f) 0.36f else 0.94f
                down(Offset(width * start, height * 0.55f))
                advanceEventTime(200)
                moveBy(Offset(travel * direction, 0f))
            }
            val firstLeft = panel.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left
            chat.performTouchInput {
                advanceEventTime(200)
                moveBy(Offset(travel * direction, 0f))
            }
            val secondLeft = panel.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left
            assertEquals(travel, firstLeft - secondLeft, 2f)

            chat.performTouchInput { up() }
            assertTrue(panel.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left < secondLeft)
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
            panel.assertDoesNotExist()
        }
    }

    @Test
    fun taskDrawerFollowsTheDragBackAndClosesOnShortRelease() {
        render(emptyList()) {}
        val chat = compose.onNodeWithTag(CHAT)
        val panel = compose.onNodeWithTag("task_drawer")
        val shortTravel = 24 * compose.activity.resources.displayMetrics.density
        chat.performTouchInput {
            down(Offset(width * 0.46f, height * 0.55f))
            advanceEventTime(200)
            moveBy(Offset(width * 0.22f, 0f))
        }
        val firstLeft = panel.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left
        chat.performTouchInput {
            advanceEventTime(200)
            moveTo(Offset(width * 0.46f + shortTravel, height * 0.55f))
        }
        assertTrue(panel.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left > firstLeft)
        chat.performTouchInput { up() }
        panel.assertDoesNotExist()
    }

    @Test
    fun fullyClosingDragCanReverseBeforeRelease() {
        render(emptyList()) {}
        val chat = compose.onNodeWithTag(CHAT)
        val panel = compose.onNodeWithTag("task_drawer")
        compose.onNodeWithTag(TASK_BUTTON).performClick()
        val openLeft = panel.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left
        chat.performTouchInput {
            down(Offset(openLeft * 0.65f, height * 0.55f))
            advanceEventTime(200)
            moveTo(Offset(width - 1f, height * 0.55f))
        }
        panel.assertIsNotDisplayed()

        chat.performTouchInput {
            advanceEventTime(200)
            moveTo(Offset(width * 0.25f, height * 0.55f))
        }
        panel.assertIsDisplayed()
        chat.performTouchInput { up() }
        panel.assertIsDisplayed()
    }

    @Test
    fun swipeInwardFromTheRightOpensTheDrawerAndCanScrollThroughPreviewCards() {
        render(emptyList(), previewControl = true) {}
        compose.onNodeWithTag(CHAT).performTouchInput {
            swipe(start = Offset(width * 0.94f, height * 0.55f), end = Offset(width * 0.46f, height * 0.55f))
        }
        compose.onNodeWithTag("task_drawer").assertIsDisplayed()
        compose.onNodeWithTag(HISTORY).assertDoesNotExist()

        val toggle = compose.onNodeWithTag("task_drawer_preview_toggle")
        toggle.performClick()
        compose.onNodeWithTag("task_drawer_preview_1").assertIsDisplayed()
        compose.onNodeWithTag("task_drawer_preview_2").assertIsDisplayed()
        compose.onAllNodesWithText(compose.activity.getString(R.string.task_drawer_preview_running)).assertCountEquals(2)
        compose.onNodeWithTag("task_drawer_preview_3").assertIsDisplayed()
        repeat(3) {
            compose.onNodeWithTag("task_drawer_list").performTouchInput { swipeUp(durationMillis = 350) }
        }
        compose.onNodeWithTag("task_drawer_preview_13").assertIsDisplayed()
        compose.onNodeWithTag("task_drawer_preview_14").assertIsDisplayed()
        toggle.performClick()
        compose.onNodeWithTag("task_drawer_preview_14").assertDoesNotExist()
    }

    @Test
    fun leftEdgeKeepsOpeningHistoryAndTaskButtonAndBackWork() {
        render(emptyList()) {}

        swipeChatRight(from = 0.10f)
        compose.onNodeWithTag(HISTORY).assertIsDisplayed().performClick()

        compose.onNodeWithTag(TASK_BUTTON).performClick()
        compose.onNodeWithTag("task_drawer").assertIsDisplayed()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("task_drawer").assertDoesNotExist()
    }

    private fun render(
        tasks: List<TaskSnapshot>,
        previewControl: Boolean = false,
        onOpenTask: (String) -> Unit,
    ) {
        compose.setContent {
            MaterialTheme {
                val history = rememberDrawerState(DrawerValue.Closed)
                val drawer = rememberTaskDrawerState()
                val scope = rememberCoroutineScope()
                val open: () -> Unit = { scope.launch { drawer.open() } }
                var previewVisible by remember { mutableStateOf(false) }
                ModalNavigationDrawer(
                    drawerState = history,
                    gesturesEnabled = !drawer.isVisible,
                    drawerContent = {
                        ModalDrawerSheet {
                            if (history.isOpen) {
                                TextButton(
                                    onClick = { scope.launch { history.close() } },
                                    modifier = Modifier.testTag(HISTORY),
                                ) { Text("Close history") }
                            }
                        }
                    },
                ) {
                    TaskDrawerHost(
                        state = drawer,
                        available = true,
                        swipeEnabled = !history.isOpen && history.targetValue == DrawerValue.Closed,
                        onDragStart = {},
                        drawerContent = {
                            TaskDrawerPanel(
                                tasks = tasks,
                                loadFailed = false,
                                onClose = { scope.launch { drawer.close() } },
                                onManage = {},
                                onOpenTask = onOpenTask,
                                previewVisible = previewVisible,
                                onPreviewVisibilityChange = if (previewControl) {
                                    { visible -> previewVisible = visible }
                                } else {
                                    null
                                },
                            )
                        },
                    ) {
                        LazyColumn(Modifier.fillMaxSize().testTag(CHAT)) {
                            items(30) { Text("Chat message $it", Modifier.padding(24.dp)) }
                        }
                        TextButton(
                            onClick = open,
                            modifier = Modifier.align(Alignment.TopEnd).testTag(TASK_BUTTON),
                        ) { Text("Tasks") }
                    }
                }
            }
        }
    }

    private fun swipeChatRight(from: Float, to: Float = 0.85f) {
        compose.onNodeWithTag(CHAT).performTouchInput {
            swipe(start = Offset(width * from, height * 0.55f), end = Offset(width * to, height * 0.55f))
        }
    }

    private fun snapshot(id: String, state: TaskState, project: TaskProject, updated: Long) = TaskSnapshot(
        task = AgentTask(
            id = id,
            title = id,
            originKey = id,
            planDigest = id,
            chatId = null,
            profileId = "local",
            policyRevision = 1,
            planRevision = 1,
            state = state,
            blockedReason = null,
            control = TaskControl.RUN,
            version = 1,
            runVersion = 1,
            finalMessageId = null,
            createdAtEpochMs = 0,
            updatedAtEpochMs = updated,
            projectId = project.id,
        ),
        steps = emptyList(),
        project = project,
    )

    private companion object {
        const val CHAT = "drawer_test_chat"
        const val HISTORY = "drawer_test_history"
        const val TASK_BUTTON = "drawer_test_button"
    }
}
