package io.github.ninbyo02.lami

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.assistant.IntegratedAssistantRequests
import io.github.ninbyo02.lami.navigation.Routes
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityNavigationInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var controller: NavHostController

    @Before
    @After
    fun clearAssistantRequests() {
        IntegratedAssistantRequests.cancelLatest()
    }

    @Test
    fun launcherAndLatestAssistantWinOverSavedSettingsBeforeGraphInstallation() {
        val navigation = MainActivityNavigation(initialRoutePending = true)
        val graphReady = mutableStateOf(false)
        var restoreRead = false
        showNavigation(navigation, graphReady) {
            restoreRead = true
            Routes.SETTINGS
        }

        var latestId = 0L
        compose.runOnIdle {
            navigation.requestLauncherChat()
            IntegratedAssistantRequests.request(autoSubmit = false)
            navigation.requestLauncherChat()
            latestId = IntegratedAssistantRequests.request(autoSubmit = true).id
            assertNull(IntegratedAssistantRequests.state.value.captureDestinationId)
            assertTrue(navigation.initialRoutePending)
            assertTrue(navigation.launcherChatPending)
            graphReady.value = true
        }

        awaitAssistantDestination(latestId)
        compose.runOnIdle {
            assertFalse(restoreRead)
            assertFalse(navigation.initialRoutePending)
            assertFalse(navigation.launcherChatPending)
            assertEquals(Routes.CHAT_ROOT, controller.currentDestination?.route)
            assertTrue(IntegratedAssistantRequests.state.value.pending!!.autoSubmit)
        }
    }

    @Test
    fun launcherCancelsAnInProgressChatRestoration() {
        val navigation = MainActivityNavigation(initialRoutePending = true)
        val reading = CompletableDeferred<Unit>()
        val savedRoute = CompletableDeferred<String>()
        val readFinished = CompletableDeferred<Unit>()
        showNavigation(navigation) {
            reading.complete(Unit)
            try {
                savedRoute.await()
            } finally {
                readFinished.complete(Unit)
            }
        }

        compose.waitUntil(5_000) { reading.isCompleted }
        compose.runOnIdle { navigation.requestLauncherChat() }
        awaitNavigationConsumed(navigation)
        assertTrue("The suspended restoration must have been cancelled", readFinished.isCompleted)
        savedRoute.complete(Routes.chat(42))

        assertResumedRoute(Routes.CHAT_ROOT)
        compose.runOnIdle {
            assertFalse(navigation.initialRoutePending)
            assertFalse(navigation.launcherChatPending)
        }
    }

    @Test
    fun assistantAndLauncherInterruptRestorationAndKeepDestinationReady() {
        val navigation = MainActivityNavigation(initialRoutePending = true)
        val reading = CompletableDeferred<Unit>()
        val savedRoute = CompletableDeferred<String>()
        val readFinished = CompletableDeferred<Unit>()
        showNavigation(navigation) {
            reading.complete(Unit)
            try {
                savedRoute.await()
            } finally {
                readFinished.complete(Unit)
            }
        }
        compose.waitUntil(5_000) { reading.isCompleted }

        var requestId = 0L
        compose.runOnIdle {
            requestId = IntegratedAssistantRequests.request(autoSubmit = false).id
            navigation.requestLauncherChat()
        }
        awaitAssistantDestination(requestId)
        assertTrue("The suspended restoration must have been cancelled", readFinished.isCompleted)
        savedRoute.complete(Routes.chat(42))
        assertResumedRoute(Routes.CHAT_ROOT)
        compose.runOnIdle {
            assertEquals(controller.currentBackStackEntry?.id, IntegratedAssistantRequests.state.value.captureDestinationId)
            assertFalse(navigation.initialRoutePending)
            assertFalse(navigation.launcherChatPending)
        }
    }

    @Test
    fun warmLauncherAndAssistantReturnToTheSameRestoredChatWithoutReplayingRequests() {
        val navigation = MainActivityNavigation(initialRoutePending = true)
        showNavigation(navigation) { Routes.chat(42) }
        awaitNavigationConsumed(navigation)
        assertResumedRoute(Routes.CHAT_WITH_ID_ROUTE)

        var chatEntryId = ""
        compose.runOnIdle {
            val chat = checkNotNull(controller.currentBackStackEntry)
            assertEquals(42, chat.arguments?.getInt(Routes.CHAT_ID_ARG_ROUTE))
            chatEntryId = chat.id
            controller.navigate(Routes.SETTINGS)
        }
        assertResumedRoute(Routes.SETTINGS)

        var requestId = 0L
        compose.runOnIdle {
            navigation.requestLauncherChat()
            requestId = IntegratedAssistantRequests.request(autoSubmit = false).id
        }
        awaitAssistantDestination(requestId)
        compose.runOnIdle {
            assertEquals(chatEntryId, controller.currentBackStackEntry?.id)
            assertEquals(requestId, IntegratedAssistantRequests.claim(requestId, chatEntryId)?.id)
            navigation.requestLauncherChat()
        }
        awaitNavigationConsumed(navigation)
        compose.runOnIdle {
            assertEquals(chatEntryId, controller.currentBackStackEntry?.id)
            assertTrue(IntegratedAssistantRequests.finish(requestId))
            controller.navigate(Routes.SETTINGS)
        }
        assertResumedRoute(Routes.SETTINGS)

        compose.runOnIdle { navigation.requestLauncherChat() }
        awaitNavigationConsumed(navigation)
        assertResumedRoute(Routes.CHAT_WITH_ID_ROUTE)
        compose.runOnIdle { assertEquals(chatEntryId, controller.currentBackStackEntry?.id) }
    }

    @Test
    fun launcherQueuedBeforeRecreationSuppressesRestorationInReplacementActivity() {
        val original = MainActivityNavigation(initialRoutePending = true)
        original.requestLauncherChat()
        val replacement = MainActivityNavigation(original.initialRoutePending, original.launcherChatPending)
        showNavigation(replacement) { Routes.chat(42) }
        awaitNavigationConsumed(replacement)
        assertResumedRoute(Routes.CHAT_ROOT)
    }

    private fun showNavigation(
        navigation: MainActivityNavigation,
        graphReady: State<Boolean> = mutableStateOf(true),
        loadLastRoute: suspend () -> String?,
    ) {
        compose.setContent {
            val nav = rememberNavController()
            SideEffect { controller = nav }
            LaunchedEffect(nav) { navigation.collectRequests(nav, loadLastRoute) }
            if (graphReady.value) {
                NavHost(navController = nav, startDestination = Routes.CHAT_ROOT) {
                    composable(Routes.CHAT_ROOT) { Text("Chat") }
                    composable(
                        route = Routes.CHAT_WITH_ID_ROUTE,
                        arguments = listOf(navArgument(Routes.CHAT_ID_ARG_ROUTE) { type = NavType.IntType }),
                    ) { Text("Saved chat") }
                    composable(Routes.SETTINGS) { Text("Settings") }
                }
            }
        }
    }

    private fun awaitNavigationConsumed(navigation: MainActivityNavigation) {
        compose.waitUntil(10_000) {
            compose.runOnIdle { !navigation.initialRoutePending && !navigation.launcherChatPending }
        }
    }

    private fun awaitAssistantDestination(requestId: Long) {
        compose.waitUntil(10_000) {
            IntegratedAssistantRequests.state.value.let { it.pending?.id == requestId && it.captureDestinationId != null }
        }
        compose.runOnIdle {
            val entry = checkNotNull(controller.currentBackStackEntry)
            assertEquals(entry.id, IntegratedAssistantRequests.state.value.captureDestinationId)
            assertEquals(Lifecycle.State.RESUMED, entry.lifecycle.currentState)
        }
    }

    private fun assertResumedRoute(route: String) {
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                controller.currentBackStackEntry?.let {
                    it.destination.route == route && it.lifecycle.currentState == Lifecycle.State.RESUMED
                } == true
            }
        }
    }
}
