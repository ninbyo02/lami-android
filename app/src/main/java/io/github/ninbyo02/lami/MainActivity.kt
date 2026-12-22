package io.github.ninbyo02.lami

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Intent
import io.github.ninbyo02.lami.assistant.AssistantLauncher
import io.github.ninbyo02.lami.assistant.IntegratedAssistantRequests

import android.content.pm.ActivityInfo
import android.os.Bundle
import android.util.Log
import io.github.ninbyo02.lami.tts.LamiLight5GpuStartupPreload
import io.github.ninbyo02.lami.tts.NeuralTtsStartupDiagnostics
import io.github.ninbyo02.lami.tts.LamiSupertonicGpuBundle
import io.github.ninbyo02.lami.tts.LocalLight5GpuStartupPreload
import io.github.ninbyo02.lami.tts.resolveSupertonicChatModel
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.ninbyo02.lami.navigation.Routes
import io.github.ninbyo02.lami.navigation.SettingsRoute
import io.github.ninbyo02.lami.ui.screens.home.Home
import io.github.ninbyo02.lami.ui.screens.home.LocalInferenceEngineHolder
import io.github.ninbyo02.lami.ui.screens.settings.About
import io.github.ninbyo02.lami.ui.screens.settings.ScreenOrientationMode
import io.github.ninbyo02.lami.ui.screens.settings.SettingsData
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.ServerSettingsScreen
import io.github.ninbyo02.lami.ui.screens.settings.Settings
import io.github.ninbyo02.lami.ui.screens.settings.NoticeScreen
import io.github.ninbyo02.lami.ui.screens.settings.LocalBaseModelScreen
import io.github.ninbyo02.lami.ui.screens.settings.LocalGenericFallbackModelScreen
import io.github.ninbyo02.lami.ui.screens.settings.SpriteSettingsScreen
import io.github.ninbyo02.lami.ui.screens.spriteeditor.SpriteEditorScreen
import io.github.ninbyo02.lami.ui.screens.task.TaskCenterRoute
import io.github.ninbyo02.lami.ui.common.LocalAppSnackbarHostState
import io.github.ninbyo02.lami.ui.common.ProjectSnackbar
import io.github.ninbyo02.lami.ui.common.TopAppBarHeight
import io.github.ninbyo02.lami.ui.startup.StartupBackendSplash
import io.github.ninbyo02.lami.ui.startup.StartupPreparationSplash
import io.github.ninbyo02.lami.ui.startup.loadStartupCheckPlan
import io.github.ninbyo02.lami.ui.theme.OllamaTheme
import io.github.ninbyo02.lami.util.RuntimeFlags
import io.github.ninbyo02.lami.viewmodels.OllamaViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private sealed interface StartupState {
        data object Preparing : StartupState
        data class Ready(val startup: MainActivityStartup, val viewModel: OllamaViewModel) : StartupState
        data object Failed : StartupState
    }

    private var startupState by mutableStateOf<StartupState>(StartupState.Preparing)
    private val readyTaskRuntime get() = (startupState as? StartupState.Ready)?.startup?.taskRuntime
    private var initialRoutePending = false
    private val taskVisibilityOwner = Any()
    private var launcherChatRequestId by mutableStateOf(0L)
    internal val light5GpuStartupPreload = LamiLight5GpuStartupPreload()
    private val heldEngineLifecycleBridge by lazy {
        HeldEngineLifecycleBridge(holder = LocalInferenceEngineHolder.getInstance(applicationContext))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialRoutePending = savedInstanceState == null || savedInstanceState.getBoolean(STARTUP_ROUTE_PENDING)
        val shouldRestoreLastRoute = initialRoutePending
        setContent {
            when (val state = startupState) {
                is StartupState.Ready -> MainContent(state, shouldRestoreLastRoute)
                else -> OllamaTheme(darkTheme = true, dynamicColor = false) {
                    StartupPreparationSplash(failed = state == StartupState.Failed) {
                        if (startupState == StartupState.Failed) initializeStartup(shouldRestoreLastRoute)
                    }
                }
            }
        }
        acceptAssistantIntent(intent)
        NeuralTtsStartupDiagnostics.start(this, savedInstanceState)
        initializeStartup(shouldRestoreLastRoute)
    }

    private fun initializeStartup(shouldRestoreLastRoute: Boolean) {
        startupState = StartupState.Preparing
        lifecycleScope.launch {
            val state = try {
                val startup = loadMainActivityStartup(applicationContext)
                val viewModel = ViewModelProvider(this@MainActivity, startup.viewModelFactory)[OllamaViewModel::class.java]
                StartupState.Ready(startup, viewModel)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                reportStartupFailure(failure)
                StartupState.Failed
            } catch (failure: LinkageError) {
                reportStartupFailure(failure)
                StartupState.Failed
            }
            if (state is StartupState.Ready) {
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    state.startup.taskRuntime.onVisible(taskVisibilityOwner)
                }
                startupState = state
                startBackgroundInitialization(state.startup)
                if (shouldRestoreLastRoute) prepareStartupVoice(state.startup.settingsPreferences)
            } else {
                IntegratedAssistantRequests.cancelLatest()
                startupState = state
            }
        }
    }

    private fun reportStartupFailure(failure: Throwable) {
        if (BuildConfig.DEBUG) Log.e("LamiStartup", "App initialization failed", failure)
        else Log.e("LamiStartup", "App initialization failed (${failure.javaClass.simpleName})")
    }

    private fun startBackgroundInitialization(startup: MainActivityStartup) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                startup.serverProfiles.recognizeLegacyYasakaniConnections()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("LamiStartup", "Server recognition failed (${failure.javaClass.simpleName})")
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            // アプリ初回起動時に per-state JSON を必ず初期化する
            startup.settingsPreferences.ensurePerStateAnimationJsonsInitialized().onFailure { failure ->
                if (failure is CancellationException) throw failure
                Log.w("LamiStartup", "Sprite initialization failed (${failure.javaClass.simpleName})")
            }
        }
    }

    @Composable
    @Suppress("DEPRECATION")
    private fun MainContent(state: StartupState.Ready, shouldRestoreLastRoute: Boolean) {
        with(state.startup) {
            val viewModel = state.viewModel
            var showStartupSplash by remember { mutableStateOf(shouldRestoreLastRoute) }
            val settingsData by settingsPreferences.settingsData.collectAsState(initial = SettingsData())
            LaunchedEffect(settingsData.screenOrientationMode) {
                requestedOrientation = when (settingsData.screenOrientationMode) {
                    ScreenOrientationMode.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    ScreenOrientationMode.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    ScreenOrientationMode.AUTO -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
            // Initialise navigation
            val navController = rememberNavController()
            val assistantRequests by IntegratedAssistantRequests.state.collectAsState()
            LaunchedEffect(showStartupSplash, launcherChatRequestId) {
                if (showStartupSplash || launcherChatRequestId == 0L) return@LaunchedEffect
                navController.currentBackStackEntryFlow.first()
                if (IntegratedAssistantRequests.state.value.isBusy) return@LaunchedEffect
                navController.returnToChat()
            }
            LaunchedEffect(showStartupSplash, assistantRequests.latestId) {
                val request = assistantRequests.pending ?: return@LaunchedEffect
                if (showStartupSplash) return@LaunchedEffect
                navController.currentBackStackEntryFlow.first()
                navController.returnToChat()
                val destination = navController.currentBackStackEntry ?: return@LaunchedEffect
                val settled = combine(destination.lifecycle.currentStateFlow, navController.currentBackStackEntryFlow) { state, top ->
                    when {
                        top.id != destination.id || state == Lifecycle.State.DESTROYED -> false
                        state == Lifecycle.State.RESUMED -> true
                        else -> null
                    }
                }.first { it != null }
                if (settled == true) IntegratedAssistantRequests.markDestinationReady(request.id, destination.id)
                else IntegratedAssistantRequests.cancelIfInFlight(request.id)
            }
            LaunchedEffect(showStartupSplash) {
                // The splash branch does not compose NavHost yet. Navigating before the
                // graph is installed crashes NavController during cold start.
                if (showStartupSplash) return@LaunchedEffect
                // UIテスト時や、すでにNavHostが作られたActivityの再生成時は復元ナビゲーションを行わない。
                if (RuntimeFlags.isUiTestRuntime() || !shouldRestoreLastRoute || IntegratedAssistantRequests.state.value.isBusy) {
                    initialRoutePending = false
                    return@LaunchedEffect
                }

                val restored = settingsPreferences.lastRoute.first()
                val allowedRoutes = setOf(
                    Routes.HOME,
                    Routes.CHAT_ROOT,
                    Routes.SETTINGS,
                    Routes.ABOUT,
                    Routes.NOTICE,
                    SettingsRoute.LocalBaseModel.route,
                    SettingsRoute.LocalGenericFallbackModel.route,
                    SettingsRoute.SpriteSettings.route,
                    SettingsRoute.SpriteEditor.route
                )
                val targetRoute = resolveStartRoute(restored = restored, allowed = allowedRoutes)
                // NavHost生成後に必要な場合のみ遷移して復元する。
                // showStartupSplash=false と NavHost の graph install は同一 frame 内で競合し得るため、
                // 初期 back stack が生成されるまで待ってから navigate する。
                if (targetRoute != Routes.CHAT_ROOT) {
                    navController.currentBackStackEntryFlow.first()
                    if (IntegratedAssistantRequests.state.value.isBusy) {
                        initialRoutePending = false
                        return@LaunchedEffect
                    }
                    navController.navigate(targetRoute) {
                        launchSingleTop = true
                        // ベースを固定して復元時のBackStack重複を防ぐ
                        popUpTo(Routes.CHAT_ROOT) { inclusive = false }
                    }
                }
                initialRoutePending = false
            }
            Crossfade(targetState = showStartupSplash, label = "startup-to-app") { showSplash ->
                if (showSplash) {
                    OllamaTheme(dynamicColor = false) {
                        StartupBackendSplash(
                            loadPlan = { loadStartupCheckPlan(applicationContext, settingsPreferences, resolvedBaseUrl) },
                            onFinished = { showStartupSplash = false },
                        )
                    }
                } else OllamaTheme(dynamicColor = settingsData.useDynamicColor) {
                val view = LocalView.current
                val colorScheme = MaterialTheme.colorScheme
                SideEffect {
                    window.statusBarColor = colorScheme.background.toArgb()
                    WindowInsetsControllerCompat(window, view).isAppearanceLightStatusBars = !colorScheme.background.isDark()
                }
                val appSnackbarHostState = remember { SnackbarHostState() }
                CompositionLocalProvider(
                    LocalAppSnackbarHostState provides appSnackbarHostState,
                    LocalLight5GpuStartupPreload provides light5GpuStartupPreload,
                ) {
                    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                        Box(modifier = Modifier.fillMaxSize()) {
                            Column(
                                modifier = Modifier
                                    // 全体：ScaffoldのinnerPaddingを適用しコンテンツ被りを防止
                                    .padding(innerPadding)
                                    .fillMaxSize()
                            ) {
                                NavHost(
                                    navController = navController,
                                    startDestination = Routes.CHAT_ROOT,
                                    enterTransition = {
                                        if (isChatSwitch()) EnterTransition.None else fadeIn(tween(700))
                                    },
                                    exitTransition = {
                                        if (isChatSwitch()) ExitTransition.None else fadeOut(tween(700))
                                    },
                                ) {
                                        composable(Routes.HOME) {
                                            Home(navController, viewModel, taskRuntime = taskRuntime)
                                        }
                                        composable(route = Routes.CHAT_ROOT) {
                                            Home(navController, viewModel, chatId = null, taskRuntime = taskRuntime)
                                        }
                                        composable(
                                            route = Routes.CHAT_WITH_ID_ROUTE,
                                            arguments = listOf(navArgument(Routes.CHAT_ID_ARG_ROUTE) { type = NavType.IntType })
                                        ) { backStackEntry ->
                                            val chatId = backStackEntry.arguments?.getInt(Routes.CHAT_ID_ARG_ROUTE)
                                            Home(navController, viewModel, chatId, taskRuntime)
                                        }
                                        composable(
                                            route = Routes.TASKS_WITH_CHAT_ROUTE,
                                            arguments = listOf(
                                                navArgument(Routes.CHAT_ID_ARG_ROUTE) {
                                                    type = NavType.IntType
                                                    defaultValue = 0
                                                },
                                                navArgument(Routes.TASK_ID_ARG) {
                                                    type = NavType.StringType
                                                    nullable = true
                                                    defaultValue = null
                                                },
                                            ),
                                        ) { entry ->
                                            TaskCenterRoute(
                                                runtime = taskRuntime,
                                                chatId = entry.arguments?.getInt(Routes.CHAT_ID_ARG_ROUTE)?.takeIf { it > 0 },
                                                initialTaskId = entry.arguments?.getString(Routes.TASK_ID_ARG),
                                                onBack = { navController.popBackStack() },
                                                onOpenChat = { id ->
                                                    navController.navigate(Routes.chat(id)) { launchSingleTop = true }
                                                },
                                            )
                                        }
                                        composable(
                                            route = "${Routes.SETTINGS}?localModelFocus={localModelFocus}",
                                            arguments = listOf(navArgument("localModelFocus") {
                                                type = NavType.StringType
                                                nullable = true
                                                defaultValue = null
                                            }),
                                        ) { settingsBackStackEntry ->
                                            Settings(
                                                navgationController = navController,
                                                settingsBackStackEntry = settingsBackStackEntry,
                                                initialChatLamiAvatarSizeDp =
                                                    viewModel.chatLamiAvatarSizeDp.value ?: initialChatLamiAvatarSizeDp,
                                            )
                                        }
                                        composable(Routes.ABOUT) {
                                            About(navController, viewModel)
                                        }
                                        composable(Routes.NOTICE) {
                                            NoticeScreen(navController)
                                        }
                                        composable(SettingsRoute.LocalBaseModel.route) {
                                            LocalBaseModelScreen(navController)
                                        }
                                        composable(SettingsRoute.LocalGenericFallbackModel.route) {
                                            LocalGenericFallbackModelScreen(navController)
                                        }
                                        composable(SettingsRoute.ServerSettings.route) {
                                            ServerSettingsScreen(navController, viewModel::hasActiveRemoteRequest)
                                        }
                                        composable(SettingsRoute.SpriteSettings.route) {
                                            SpriteSettingsScreen(navController)
                                        }
                                        composable(SettingsRoute.SpriteEditor.route) {
                                            SpriteEditorScreen(navController)
                                        }
                                }
                            }
                            SnackbarHost(
                                hostState = appSnackbarHostState,
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    // 上：ステータスバー回避のため最小限の top padding
                                    .statusBarsPadding()
                                    // 上：TopAppBar回避のため最小限の top padding、左右：スナックバーの余白
                                    .padding(top = TopAppBarHeight + 8.dp, start = 16.dp, end = 16.dp)
                                    .widthIn(max = 560.dp),
                                snackbar = { data ->
                                    val isError = data.visuals.actionLabel == "ERROR"
                                    val textMaxLines = if (isError) 4 else 2
                                    val containerColor = MaterialTheme.colorScheme.inverseSurface
                                    val contentColor = MaterialTheme.colorScheme.inverseOnSurface
                                    ProjectSnackbar(
                                        message = data.visuals.message,
                                        containerColor = containerColor,
                                        contentColor = contentColor,
                                        maxLines = textMaxLines,
                                    )
                                }
                            )
                        }
                    }
                }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptAssistantIntent(intent)
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            launcherChatRequestId++
        }
    }

    private fun acceptAssistantIntent(request: Intent) {
        val launch = AssistantLauncher.consumeLaunch(this, request) ?: return
        val wake = launch.wakeDetection
        if (wake != null) IntegratedAssistantRequests.requestFromWakeWord(wake)
        else IntegratedAssistantRequests.request(launch.autoSubmit)
    }

    private fun prepareStartupVoice(preferences: SettingsPreferences) {
        lifecycleScope.launch {
            try {
                val eligible = preferences.serverLight5GpuStartupFlow
                if (!eligible.first()) return@launch
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    eligible.collectLatest { enabled ->
                        if (enabled) light5GpuStartupPreload.prepare {
                            withContext(Dispatchers.IO) {
                                val memory = ActivityManager.MemoryInfo()
                                getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
                                if (memory.lowMemory) return@withContext null
                                Log.i("LamiSupertonic", "light5_gpu_startup_preload=started")
                                resolveSupertonicChatModel(applicationContext, LamiSupertonicGpuBundle.MODEL_ID)
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("LamiSupertonic", "light5_gpu_startup_preload_failed", failure)
            } catch (failure: LinkageError) {
                Log.w("LamiSupertonic", "light5_gpu_startup_preload_failed", failure)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // A rotation while loading may occur before NavHost has a state to save.
        outState.putBoolean(STARTUP_ROUTE_PENDING, initialRoutePending)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        readyTaskRuntime?.onVisible(taskVisibilityOwner)
        heldEngineLifecycleBridge.onStart(scope = lifecycleScope)
    }

    override fun onStop() {
        readyTaskRuntime?.onHidden(taskVisibilityOwner)
        if (!isChangingConfigurations) {
            IntegratedAssistantRequests.cancelLatest()
        }
        heldEngineLifecycleBridge.onStop(scope = lifecycleScope)
        super.onStop()
    }

    override fun onDestroy() {
        readyTaskRuntime?.onHidden(taskVisibilityOwner)
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) light5GpuStartupPreload.release()
        heldEngineLifecycleBridge.onTrimMemory(scope = lifecycleScope, level = level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        light5GpuStartupPreload.release()
        heldEngineLifecycleBridge.onLowMemory(scope = lifecycleScope)
    }
}

private const val STARTUP_ROUTE_PENDING = "startup_route_pending"

private val chatDestinationRoutes = setOf(Routes.HOME, Routes.CHAT_ROOT, Routes.CHAT_WITH_ID_ROUTE)

private fun NavController.returnToChat() {
    // A chat below Settings already owns the conversation and draft.
    while (currentDestination?.route !in chatDestinationRoutes) {
        if (!popBackStack()) {
            navigate(Routes.CHAT_ROOT) { launchSingleTop = true }
            return
        }
    }
}

private fun AnimatedContentTransitionScope<NavBackStackEntry>.isChatSwitch(): Boolean =
    initialState.destination.route in chatDestinationRoutes &&
        targetState.destination.route in chatDestinationRoutes


private fun androidx.compose.ui.graphics.Color.isDark(): Boolean {
    return ((red * 0.299f) + (green * 0.587f) + (blue * 0.114f)) < 0.5f
}

internal fun resolveStartRoute(
    restored: String?,
    allowed: Set<String>
): String {
    if (restored == null) return Routes.CHAT_ROOT
    val chatId = restored.takeIf { it.startsWith("${Routes.CHAT}/") }
        ?.removePrefix("${Routes.CHAT}/")?.toIntOrNull()?.takeIf { it > 0 }
    val isChat = restored == Routes.HOME || restored == Routes.CHAT_ROOT || chatId != null
    return if (isChat && (restored in allowed || chatId != null)) restored else Routes.CHAT_ROOT
}
