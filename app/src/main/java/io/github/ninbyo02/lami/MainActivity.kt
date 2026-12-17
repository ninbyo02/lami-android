package io.github.ninbyo02.lami

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Intent
import io.github.ninbyo02.lami.assistant.IntegratedAssistantRequests
import io.github.ninbyo02.lami.assistant.EXTRA_ASSISTANT_AUTO_SUBMIT
import io.github.ninbyo02.lami.assistant.EXTRA_ASSISTANT_SHOW_WHEN_LOCKED
import io.github.ninbyo02.lami.assistant.EXTRA_ASSISTANT_START_LISTENING

import android.content.pm.ActivityInfo
import android.os.Bundle
import android.util.Log
import io.github.ninbyo02.lami.tts.LamiExecuTorchModelLoader
import io.github.ninbyo02.lami.tts.LamiExecuTorchForwardProbe
import io.github.ninbyo02.lami.tts.LamiExecuTorchCodePredictorProbe
import io.github.ninbyo02.lami.tts.LamiSpeechDecoderAudioProbe
import io.github.ninbyo02.lami.tts.LamiNeuralModelBundle
import io.github.ninbyo02.lami.tts.LamiLight5GpuStartupPreload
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
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.repository.BaseUrlRepository
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.navigation.Routes
import io.github.ninbyo02.lami.navigation.SettingsRoute
import io.github.ninbyo02.lami.spaces.SpaceStore
import io.github.ninbyo02.lami.task.TaskRuntime
import io.github.ninbyo02.lami.task.readTaskRuntimeStatus
import io.github.ninbyo02.lami.ui.screens.home.Home
import io.github.ninbyo02.lami.ui.screens.home.LocalInferenceEngineHolder
import io.github.ninbyo02.lami.ui.screens.settings.About
import io.github.ninbyo02.lami.ui.screens.settings.ScreenOrientationMode
import io.github.ninbyo02.lami.ui.screens.settings.SettingsData
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.migrateLegacyCodexConnection
import io.github.ninbyo02.lami.ui.screens.settings.ServerProfiles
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
import io.github.ninbyo02.lami.ui.startup.loadStartupCheckPlan
import io.github.ninbyo02.lami.ui.theme.OllamaTheme
import io.github.ninbyo02.lami.util.RuntimeFlags
import io.github.ninbyo02.lami.viewmodels.OllamaViewModel
import io.github.ninbyo02.lami.viewmodels.OllamaViewModelFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var viewModel: OllamaViewModel
    private lateinit var taskRuntime: TaskRuntime
    private val taskVisibilityOwner = Any()
    private var launcherChatRequestId by mutableStateOf(0L)
    internal val light5GpuStartupPreload = LamiLight5GpuStartupPreload()
    private val heldEngineLifecycleBridge by lazy {
        HeldEngineLifecycleBridge(holder = LocalInferenceEngineHolder.getInstance(applicationContext))
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) acceptAssistantIntent(intent)
        val neuralTtsProbeRequested = intent.getBooleanExtra("lami_neural_tts_main_load_probe", false)
        if (neuralTtsProbeRequested) {
            val probeFile = applicationContext.filesDir.resolve("neural_tts_probe.txt")
            probeFile.writeText("probe_on_create requested=true\n")
            val probe: (String) -> Unit = { line ->
                probeFile.appendText("${System.currentTimeMillis()} $line\n")
            }
            val model = LamiNeuralModelBundle.managed(applicationContext).root.resolve("stateless-28-int4-cache64.pte")
            probe("probe_model exists=${model.isFile} bytes=${model.length()} path=${model.absolutePath}")
            runCatching {
                probe("probe_module_load=start")
                LamiExecuTorchModelLoader().use { loader ->
                    loader.loadMainTalker(model)
                    check(loader.isMainTalkerLoaded)
                    probe("probe_module_load=loaded")
                }
            }.onSuccess {
                probe("main_pte_load_probe=success bytes=${model.length()}")
                runCatching { LamiExecuTorchForwardProbe.run(model) }
                    .onSuccess { probe("main_pte_forward_probe $it") }
                    .onFailure { probe("main_pte_forward_probe=failure class=${it.javaClass.name} message=${it.message.orEmpty()}") }
                val cpModel = LamiNeuralModelBundle.managed(applicationContext).root.resolve("cp-stateless-fp32-cache32.pte")
                probe("cp_probe_model exists=${cpModel.isFile} bytes=${cpModel.length()}")
                if (cpModel.isFile) {
                    runCatching { LamiExecuTorchCodePredictorProbe.run(cpModel) }
                        .onSuccess { probe("cp_pte_forward_probe $it") }
                        .onFailure { probe("cp_pte_forward_probe=failure class=${it.javaClass.name} message=${it.message.orEmpty()}") }
                }
                val decoderModel = LamiNeuralModelBundle.managed(applicationContext).root.resolve("speech-decoder-fp32-et14.pte")
                probe("decoder_probe_model exists=${decoderModel.isFile} bytes=${decoderModel.length()}")
                if (decoderModel.isFile) {
                    runCatching { LamiSpeechDecoderAudioProbe.run(decoderModel) }
                        .onSuccess { probe("decoder_audio_probe $it") }
                        .onFailure { probe("decoder_audio_probe=failure class=${it.javaClass.name} message=${it.message.orEmpty()}") }
                }
            }
                .onFailure { throwable ->
                    probe("main_pte_load_probe=failure class=${throwable.javaClass.name} message=${throwable.message.orEmpty()}")
                    probeFile.appendText(throwable.stackTraceToString() + "\n")
                }
        }
        // Initialize Database & Repository
        val database = ChatDatabase.Companion.getDatabase(applicationContext)
        val repository = ChatRepository(database, SpaceStore.get(applicationContext)::chatsWithDrafts)
        val baseUrlDataBase = AppDatabase.getDatabase(this) // 'this' is the Application context
        val modelPreferenceRepository = ModelPreferenceRepository(baseUrlDataBase.modelPreferenceDao())
        val baseUrlRepository = BaseUrlRepository(baseUrlDataBase.baseUrlDao())
        val settingsPreferences = SettingsPreferences(applicationContext)
        taskRuntime = TaskRuntime.get(applicationContext, database) { settingsPreferences.readTaskRuntimeStatus() }
        val serverProfiles = ServerProfiles(baseUrlDataBase)

        val initializationState = runBlocking {
            migrateLegacyCodexConnection(baseUrlDataBase, settingsPreferences)
            serverProfiles.importLegacy(settingsPreferences.legacyServerSettings())
            RetrofitClient.initialize(baseUrlRepository, modelPreferenceRepository)
        }
        val resolvedBaseUrl = initializationState.baseUrl.trimEnd('/')
        baseUrlRepository.updateActiveBaseUrl(resolvedBaseUrl)
        val (initialSelectedModel, initialChatLamiAvatarSizeDp) = runBlocking {
            val selectedModel = resolvedBaseUrl.takeIf { it.isNotBlank() }?.let { baseUrl ->
                modelPreferenceRepository.getSelectedModel(baseUrl)
            }
            selectedModel to settingsPreferences.chatLamiAvatarSizeDpFlow.first()
        }

        // Initialize ViewModel with Factory
        val factory = OllamaViewModelFactory(
            repository,
            modelPreferenceRepository,
            settingsPreferences,
            initialSelectedModel,
            baseUrlRepository.activeBaseUrl,
            initialChatLamiAvatarSizeDp = initialChatLamiAvatarSizeDp,
        )
        viewModel = ViewModelProvider(this, factory)[OllamaViewModel::class.java]
        lifecycleScope.launch { serverProfiles.recognizeLegacyYasakaniConnections() }

        lifecycleScope.launch {
            // アプリ初回起動時に per-state JSON を必ず初期化する
            settingsPreferences.ensurePerStateAnimationJsonsInitialized()
        }

        val shouldRestoreLastRoute = savedInstanceState == null
        if (shouldRestoreLastRoute) prepareStartupVoice(settingsPreferences)

        setContent {
            var showStartupSplash by remember { mutableStateOf(savedInstanceState == null) }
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
                // UIテスト時は復元ナビゲーションを無効化して常にCHAT_ROOTから開始する
                if (RuntimeFlags.isUiTestRuntime()) return@LaunchedEffect
                // 回転などでActivity再生成時にlastRouteがSettingsだと意図せずSettingsへ遷移するため、
                // savedInstanceStateがある場合は復元ナビゲーションをスキップして現在画面の復元を優先する
                if (!shouldRestoreLastRoute || IntegratedAssistantRequests.state.value.isBusy) return@LaunchedEffect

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
                    if (IntegratedAssistantRequests.state.value.isBusy) return@LaunchedEffect
                    navController.navigate(targetRoute) {
                        launchSingleTop = true
                        // ベースを固定して復元時のBackStack重複を防ぐ
                        popUpTo(Routes.CHAT_ROOT) { inclusive = false }
                    }
                }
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
        if (!request.getBooleanExtra(EXTRA_ASSISTANT_START_LISTENING, false)) return
        val autoSubmit = request.getBooleanExtra(EXTRA_ASSISTANT_AUTO_SUBMIT, false)
        val showWhenLocked = request.getBooleanExtra(EXTRA_ASSISTANT_SHOW_WHEN_LOCKED, false)
        // Consume before handing off; recreation must not replay a microphone request.
        request.removeExtra(EXTRA_ASSISTANT_START_LISTENING)
        request.removeExtra(EXTRA_ASSISTANT_AUTO_SUBMIT)
        request.removeExtra(EXTRA_ASSISTANT_SHOW_WHEN_LOCKED)
        setShowWhenLocked(showWhenLocked)
        setTurnScreenOn(showWhenLocked)
        IntegratedAssistantRequests.request(autoSubmit)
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

    override fun onStart() {
        super.onStart()
        taskRuntime.onVisible(taskVisibilityOwner)
        heldEngineLifecycleBridge.onStart(scope = lifecycleScope)
    }

    override fun onStop() {
        taskRuntime.onHidden(taskVisibilityOwner)
        setShowWhenLocked(false)
        setTurnScreenOn(false)
        if (!isChangingConfigurations) {
            IntegratedAssistantRequests.cancelLatest()
        }
        heldEngineLifecycleBridge.onStop(scope = lifecycleScope)
        super.onStop()
    }

    override fun onDestroy() {
        if (::taskRuntime.isInitialized) taskRuntime.onHidden(taskVisibilityOwner)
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
